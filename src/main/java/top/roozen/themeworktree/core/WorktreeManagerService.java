package top.roozen.themeworktree.core;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.io.FileNotFoundException;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.Theme;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Slf4j
@Component
@RequiredArgsConstructor
public class WorktreeManagerService {

    private static final Duration IO_TIMEOUT = Duration.ofSeconds(20);

    private final ReactiveExtensionClient client;
    private final WorktreeSettingsService settingsService;
    private final WorktreeOverlayManager overlayManager;
    private final ConfigMapMirrorService mirrorService;
    private final WorktreeRegistry registry;
    private final WorktreeMetadataParser metadataParser = new WorktreeMetadataParser();
    private final AtomicBoolean scanning = new AtomicBoolean(false);

    public record ScanResult(int discovered, int created, int updated, int markedMissing, List<String> errors) {
    }

    public record BatchResult(int total, int succeeded, int unchanged, int failed, List<String> errors) {
        public BatchResult(int total, int succeeded, int failed, List<String> errors) {
            this(total, succeeded, 0, failed, errors);
        }
    }

    public record SyncConfigResult(String status, boolean updated, String message, ThemeWorktree worktree) {
    }

    public record BrowseEntry(
        String name,
        String path,
        boolean hasThemeYaml,
        String baseThemeName,
        boolean hasTemplates,
        boolean alreadyRegistered,
        boolean hasChildren
    ) {
    }

    public record BrowseResult(
        String currentPath,
        String rootPath,
        String parentPath,
        List<String> roots,
        List<BrowseEntry> entries
    ) {
    }

    public record RegisterRequest(
        String worktreePath,
        String slug,
        String displayName,
        String configMode,
        Boolean enabled,
        Boolean uiPluginOverride
    ) {
    }

    public record UpdateRequest(
        String slug,
        String displayName,
        String configMode,
        Boolean enabled,
        Boolean uiPluginOverride
    ) {
    }

    public boolean isScanning() {
        return scanning.get();
    }

    private static boolean isNotDeleted(Extension ext) {
        return ext != null && (ext.getMetadata() == null || ext.getMetadata().getDeletionTimestamp() == null);
    }

    public Mono<List<ThemeWorktree>> listAll() {
        return client.listAll(ThemeWorktree.class, ListOptions.builder().build(), Sort.by("metadata.name"))
            .filter(WorktreeManagerService::isNotDeleted)
            .collectList();
    }

    public Mono<List<String>> listBaseThemeNames() {
        return client.listAll(Theme.class, ListOptions.builder().build(), Sort.by("metadata.name"))
            .filter(WorktreeManagerService::isNotDeleted)
            .filter(t -> !WorktreeOverlayManager.isManagedShadow(t))
            .map(t -> t.getMetadata().getName())
            .collectList();
    }

    public Mono<Void> refreshRegistryAndRestoreShadows() {
        return Mono.zip(loadInstalledBaseThemes(), listAll())
            .flatMap(tuple -> {
                Map<String, Theme> baseThemes = tuple.getT1();
                List<ThemeWorktree> existing = tuple.getT2();
                trackBaseConfigMaps(baseThemes);
                return Flux.fromIterable(existing)
                    .flatMap(wt -> {
                        if (!wt.isEnabled()) {
                            return Mono.just(wt);
                        }
                        Theme baseTheme = baseThemes.get(wt.getSpec().getBaseThemeName());
                        if (baseTheme == null) {
                            var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                            String shadowToClean = status.getShadowThemeName();
                            if (status.getPhase() == ThemeWorktree.Phase.READY || StringUtils.isNotBlank(shadowToClean)) {
                                status.setShadowThemeName(null);
                                status.setShadowSettingName(null);
                                status.setShadowConfigMapName(null);
                                status.setPhase(ThemeWorktree.Phase.INVALID);
                                status.setMessage("站点未安装对应主主题: " + wt.getSpec().getBaseThemeName());
                                status.setLastSyncedAt(Instant.now());
                                wt.setStatus(status);
                                return overlayManager.cleanupShadowTheme(shadowToClean)
                                    .then(client.update(wt))
                                    .onErrorResume(e -> Mono.just(wt));
                            }
                            return Mono.just(wt);
                        }
                        return syncOneInternal(wt, baseTheme, false)
                            .onErrorResume(e -> {
                                log.warn("Failed to restore shadow for {}: {}", wt.getMetadata().getName(), e.getMessage());
                                return Mono.just(wt);
                            });
                    }, 2)
                    .collectList()
                    .flatMap(restored -> {
                        registry.replaceAll(restored);
                        return overlayManager.cleanupOrphanManagedShadows(collectActiveShadowThemeNames(restored))
                            .onErrorResume(e -> {
                                log.warn("Failed reconciling orphan shadow themes: {}", e.getMessage());
                                return Mono.just(0);
                            });
                    })
                    .then();
            });
    }

    public Mono<ScanResult> scanAllRoots() {
        if (!scanning.compareAndSet(false, true)) {
            return Mono.error(new IllegalStateException("扫描任务正在进行中，请稍后重试"));
        }
        return Mono.zip(settingsService.getSettings(), loadInstalledBaseThemes(), listAll())
            .flatMap(tuple -> {
                WorktreePluginSettings settings = tuple.getT1();
                Map<String, Theme> baseThemes = tuple.getT2();
                List<ThemeWorktree> existingList = tuple.getT3();
                trackBaseConfigMaps(baseThemes);
                Path themesRoot = overlayManager.getThemesRoot();

                boolean autoCleanupMissing = settings.getBasic().isAutoCleanupMissing();

                return Mono.fromCallable(() -> discoverDirectories(
                        settings.getBasic().effectiveScanRoots(),
                        baseThemes.keySet(),
                        themesRoot
                    ))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(IO_TIMEOUT)
                    .flatMap(discovered -> reconcileDiscovered(discovered, baseThemes, existingList, autoCleanupMissing));
            })
            .doOnTerminate(() -> scanning.set(false))
            .doOnCancel(() -> scanning.set(false))
            .doFinally(signal -> scanning.set(false));
    }

    private Mono<ScanResult> reconcileDiscovered(
        List<DiscoveredWorktree> discovered,
        Map<String, Theme> baseThemes,
        List<ThemeWorktree> existingList,
        boolean autoCleanupMissing
    ) {
        Map<String, ThemeWorktree> existingByPath = new HashMap<>();
        Set<String> usedSlugs = new HashSet<>();
        for (ThemeWorktree wt : existingList) {
            if (wt.getSpec() != null) {
                if (StringUtils.isNotBlank(wt.getSpec().getWorktreePath())) {
                    existingByPath.put(normalizePathString(wt.getSpec().getWorktreePath()), wt);
                }
                if (StringUtils.isNotBlank(wt.getSpec().getSlug())) {
                    usedSlugs.add(wt.getSpec().getSlug().toLowerCase());
                }
            }
        }

        Set<String> seenPaths = new HashSet<>();
        List<String> errors = new ArrayList<>();
        int[] counters = new int[3]; // [created, updated, markedMissing]

        Mono<Void> upsertChain = Flux.fromIterable(discovered)
            .concatMap(item -> {
                String normPath = normalizePathString(item.path().toString());
                seenPaths.add(normPath);
                Theme baseTheme = baseThemes.get(item.meta().baseThemeName());
                if (baseTheme == null) {
                    return Mono.empty();
                }

                ThemeWorktree existing = existingByPath.get(normPath);
                if (existing != null) {
                    existing.getSpec().setBranch(item.meta().branch());
                    existing.getSpec().setBaseThemeName(item.meta().baseThemeName());
                    if (StringUtils.isBlank(existing.getSpec().getDisplayName())) {
                        existing.getSpec().setDisplayName(item.meta().displayName());
                    }
                    counters[1]++;
                    // Respect disabled worktrees: update metadata only without resurrecting shadow themes
                    if (!existing.isEnabled()) {
                        var status = existing.getStatus() != null ? existing.getStatus() : new ThemeWorktree.Status();
                        status.setHasTemplates(item.meta().hasTemplates());
                        status.setHasUiPluginDist(item.meta().hasUiPluginDist());
                        status.setUiPluginDistModifiedAt(item.meta().uiPluginDistModifiedAt());
                        status.setLastSyncedAt(Instant.now());
                        if (StringUtils.isBlank(status.getMessage())) {
                            status.setMessage("已禁用");
                        }
                        existing.setStatus(status);
                        return client.update(existing)
                            .doOnNext(registry::upsert)
                            .onErrorResume(e -> {
                                errors.add(normPath + ": " + e.getMessage());
                                return Mono.empty();
                            })
                            .then();
                    }
                    return syncOneInternal(existing, baseTheme, false)
                        .doOnNext(registry::upsert)
                        .onErrorResume(e -> {
                            errors.add(normPath + ": " + e.getMessage());
                            return Mono.empty();
                        })
                        .then();
                }

                String slug = pickUniqueSlug(item.dirName(), item.meta().branch(), usedSlugs);
                usedSlugs.add(slug);
                String crName = WorktreePathSecurity.buildShadowThemeName(item.meta().baseThemeName(), slug);

                ThemeWorktree created = new ThemeWorktree();
                var meta = new Metadata();
                meta.setName(crName);
                created.setMetadata(meta);

                var spec = new ThemeWorktree.Spec();
                spec.setSlug(slug);
                spec.setBaseThemeName(item.meta().baseThemeName());
                spec.setWorktreePath(normPath);
                spec.setDisplayName(StringUtils.defaultIfBlank(item.meta().branch(), slug));
                spec.setBranch(item.meta().branch());
                spec.setSource(ThemeWorktree.Source.AUTO_SCAN);
                spec.setConfigMode(ThemeWorktree.ConfigMode.MIRROR);
                spec.setEnabled(true);
                spec.setUiPluginOverride(true);
                created.setSpec(spec);

                counters[0]++;
                return client.create(created)
                    .flatMap(saved -> syncOneInternal(saved, baseTheme, false))
                    .doOnNext(registry::upsert)
                    .onErrorResume(e -> {
                        errors.add(normPath + ": " + e.getMessage());
                        return Mono.empty();
                    })
                    .then();
            })
            .then();

        Mono<Void> markMissingChain = Flux.fromIterable(existingList)
            .concatMap(wt -> {
                String normPath = wt.getSpec() != null ? normalizePathString(wt.getSpec().getWorktreePath()) : "";
                if (seenPaths.contains(normPath)) {
                    return Mono.empty();
                }
                return Mono.fromCallable(() -> {
                        Path dir = Path.of(normPath);
                        if (!Files.isDirectory(dir)) {
                            return new Object[] { Boolean.FALSE, null };
                        }
                        return new Object[] { Boolean.TRUE, metadataParser.parseDetailed(dir) };
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(pair -> {
                        boolean exists = Boolean.TRUE.equals(pair[0]);
                        var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                        String shadowToClean = status.getShadowThemeName();
                        if (!exists) {
                            if (status.getPhase() == ThemeWorktree.Phase.MISSING) {
                                return Mono.empty();
                            }
                            counters[2]++;
                            if (autoCleanupMissing) {
                                return overlayManager.cleanupShadowTheme(shadowToClean)
                                    .then(client.delete(wt))
                                    .doOnSuccess(ignored -> registry.removeByName(wt.getMetadata().getName()))
                                    .then();
                            }
                            status.setShadowThemeName(null);
                            status.setShadowSettingName(null);
                            status.setShadowConfigMapName(null);
                            status.setPhase(ThemeWorktree.Phase.MISSING);
                            status.setMessage("目录已不存在: " + normPath);
                            status.setLastSyncedAt(Instant.now());
                            wt.setStatus(status);
                            return overlayManager.cleanupShadowTheme(shadowToClean)
                                .then(client.update(wt))
                                .doOnNext(registry::upsert)
                                .then();
                        }

                        WorktreeMetadataParser.ParseResult parseResult = (WorktreeMetadataParser.ParseResult) pair[1];
                        String invalidReason = null;
                        if (!parseResult.isValid()) {
                            invalidReason = StringUtils.defaultIfBlank(parseResult.errorMessage(), "主题清单无效");
                        } else if (!parseResult.metadata().hasTemplates()) {
                            invalidReason = "缺少 templates 目录";
                        } else if (!baseThemes.containsKey(parseResult.metadata().baseThemeName())) {
                            invalidReason = "站点未安装对应主主题: " + parseResult.metadata().baseThemeName();
                        }
                        if (invalidReason != null) {
                            if (status.getPhase() == ThemeWorktree.Phase.INVALID
                                && invalidReason.equals(status.getMessage())
                                && StringUtils.isBlank(shadowToClean)) {
                                return Mono.empty();
                            }
                            status.setShadowThemeName(null);
                            status.setShadowSettingName(null);
                            status.setShadowConfigMapName(null);
                            status.setPhase(ThemeWorktree.Phase.INVALID);
                            status.setMessage(invalidReason);
                            status.setLastSyncedAt(Instant.now());
                            wt.setStatus(status);
                            return overlayManager.cleanupShadowTheme(shadowToClean)
                                .then(client.update(wt))
                                .doOnNext(registry::upsert)
                                .then();
                        }

                        // Directory and manifest are valid but skipped by scanRoots discovery (e.g. maxDepth);
                        // verify shadow Theme CR still exists if enabled so external deletion is reconciled.
                        if (!wt.isEnabled()) {
                            return Mono.empty();
                        }
                        Theme baseTheme = baseThemes.get(parseResult.metadata().baseThemeName());
                        String expectedShadow = StringUtils.isNotBlank(shadowToClean)
                            ? shadowToClean
                            : WorktreePathSecurity.buildShadowThemeName(
                                parseResult.metadata().baseThemeName(), wt.getSpec().getSlug());
                        return client.fetch(Theme.class, expectedShadow)
                            .hasElement()
                            .flatMap(shadowExists -> {
                                if (Boolean.TRUE.equals(shadowExists)) {
                                    return Mono.empty();
                                }
                                return syncOneInternal(wt, baseTheme, false)
                                    .doOnNext(registry::upsert)
                                    .then();
                            });
                    });
            })
            .then();

        return upsertChain.then(markMissingChain)
            .then(listAll())
            .flatMap(currentList -> overlayManager.cleanupOrphanManagedShadows(collectActiveShadowThemeNames(currentList))
                .onErrorResume(e -> {
                    log.warn("Failed reconciling orphan shadow themes after scan: {}", e.getMessage());
                    return Mono.just(0);
                }))
            .then(Mono.fromSupplier(() ->
                new ScanResult(discovered.size(), counters[0], counters[1], counters[2], errors)));
    }

    public Mono<BrowseResult> browseDirectories(String requestedPath) {
        return Mono.zip(settingsService.getSettings(), listAll())
            .flatMap(tuple -> {
                List<WorktreePluginSettings.ScanRoot> scanRoots = tuple.getT1().getBasic().effectiveScanRoots();
                List<String> rootStrings = scanRoots.stream()
                    .filter(r -> r != null && StringUtils.isNotBlank(r.getPath()))
                    .map(r -> normalizePathString(r.getPath().trim()))
                    .distinct()
                    .toList();

                if (rootStrings.isEmpty()) {
                    return Mono.error(new IllegalArgumentException("未配置任何扫描根目录"));
                }

                Set<String> registeredPaths = tuple.getT2().stream()
                    .filter(w -> w.getSpec() != null && StringUtils.isNotBlank(w.getSpec().getWorktreePath()))
                    .map(w -> normalizePathString(w.getSpec().getWorktreePath()))
                    .collect(Collectors.toSet());

                Path themesRoot = overlayManager.getThemesRoot().toAbsolutePath().normalize();

                return Mono.fromCallable(() -> listBrowseEntries(requestedPath, scanRoots, rootStrings, registeredPaths, themesRoot))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(IO_TIMEOUT);
            });
    }

    private BrowseResult listBrowseEntries(
        String requestedPath,
        List<WorktreePluginSettings.ScanRoot> scanRoots,
        List<String> rootStrings,
        Set<String> registeredPaths,
        Path themesRoot
    ) throws IOException {
        Path currentDir;
        if (StringUtils.isBlank(requestedPath)) {
            String initialRoot = rootStrings.stream()
                .filter(r -> Files.isDirectory(Path.of(r)))
                .findFirst()
                .orElse(rootStrings.get(0));
            currentDir = Path.of(initialRoot).toAbsolutePath().normalize();
        } else {
            if (!WorktreePathSecurity.isWithinAllowedRoots(requestedPath, scanRoots)) {
                throw new IllegalArgumentException("路径不在允许的扫描根目录内");
            }
            currentDir = Path.of(requestedPath.trim()).toAbsolutePath().normalize();
        }

        String matchedRoot = rootStrings.stream()
            .filter(r -> currentDir.startsWith(Path.of(r).toAbsolutePath().normalize()))
            .findFirst()
            .orElse(rootStrings.get(0));
        Path rootPathObj = Path.of(matchedRoot).toAbsolutePath().normalize();
        String parentPath = currentDir.equals(rootPathObj) || currentDir.getParent() == null
            ? null
            : currentDir.getParent().toAbsolutePath().normalize().toString();

        if (!Files.isDirectory(currentDir)) {
            return new BrowseResult(currentDir.toString(), matchedRoot, parentPath, rootStrings, List.of());
        }

        List<BrowseEntry> entries = new ArrayList<>();
        try (var stream = Files.list(currentDir)) {
            List<Path> children = stream
                .filter(Files::isDirectory)
                .map(p -> p.toAbsolutePath().normalize())
                .filter(p -> !p.startsWith(themesRoot))
                .filter(p -> {
                    String name = p.getFileName() != null ? p.getFileName().toString() : "";
                    return !name.isEmpty()
                        && !name.startsWith(".")
                        && !name.equals("node_modules")
                        && !name.equals("build")
                        && !name.equals("dist")
                        && !name.equals("templates")
                        && !name.equals("ui-plugin");
                })
                .toList();

            for (Path child : children) {
                String name = child.getFileName().toString();
                var metaOpt = metadataParser.parse(child);
                boolean hasThemeYaml = metaOpt.isPresent();
                String baseThemeName = metaOpt.map(WorktreeMetadataParser.ThemeMetadata::baseThemeName).orElse(null);
                boolean hasTemplates = metaOpt.map(WorktreeMetadataParser.ThemeMetadata::hasTemplates).orElse(false);
                boolean alreadyRegistered = registeredPaths.contains(child.toString());
                boolean hasChildren = false;
                if (!hasThemeYaml) {
                    try (var sub = Files.list(child)) {
                        hasChildren = sub.filter(Files::isDirectory).anyMatch(p -> {
                            String sn = p.getFileName() != null ? p.getFileName().toString() : "";
                            return !sn.startsWith(".");
                        });
                    } catch (IOException ignored) {
                        hasChildren = false;
                    }
                }
                entries.add(new BrowseEntry(
                    name,
                    child.toString(),
                    hasThemeYaml,
                    baseThemeName,
                    hasTemplates,
                    alreadyRegistered,
                    hasChildren
                ));
            }
        }

        entries.sort((a, b) -> {
            if (a.hasThemeYaml() != b.hasThemeYaml()) {
                return a.hasThemeYaml() ? -1 : 1;
            }
            return a.name().compareToIgnoreCase(b.name());
        });

        return new BrowseResult(currentDir.toString(), matchedRoot, parentPath, rootStrings, entries);
    }

    public Mono<ThemeWorktree> registerManual(RegisterRequest req) {
        if (req == null || StringUtils.isBlank(req.worktreePath())) {
            return Mono.error(new IllegalArgumentException("worktreePath 不能为空"));
        }
        return Mono.zip(settingsService.getSettings(), loadInstalledBaseThemes(), listAll())
            .flatMap(tuple -> {
                WorktreePluginSettings settings = tuple.getT1();
                Map<String, Theme> baseThemes = tuple.getT2();
                List<ThemeWorktree> existingList = tuple.getT3();
                trackBaseConfigMaps(baseThemes);

                if (!WorktreePathSecurity.isWithinAllowedRoots(
                    req.worktreePath(), settings.getBasic().effectiveScanRoots())) {
                    return Mono.error(new IllegalArgumentException(
                        "路径不在允许的扫描根目录内，请先在插件设置中添加对应挂载目录"
                    ));
                }

                Path path;
                try {
                    path = Path.of(req.worktreePath().trim()).toAbsolutePath().normalize();
                } catch (InvalidPathException e) {
                    return Mono.error(new IllegalArgumentException("无效的目录路径: " + req.worktreePath()));
                }
                Path pathReal = tryRealPath(path);
                for (ThemeWorktree existing : existingList) {
                    if (existing.getSpec() == null || StringUtils.isBlank(existing.getSpec().getWorktreePath())) {
                        continue;
                    }
                    Path existingPath;
                    try {
                        existingPath = Path.of(existing.getSpec().getWorktreePath().trim()).toAbsolutePath().normalize();
                    } catch (InvalidPathException ignored) {
                        continue;
                    }
                    Path existingReal = tryRealPath(existingPath);
                    boolean samePath = existingPath.equals(path)
                        || (pathReal != null && existingReal != null && existingReal.equals(pathReal));
                    if (samePath) {
                        String existingSlug = StringUtils.defaultIfBlank(
                            existing.getSpec().getSlug(),
                            existing.getMetadata() != null ? existing.getMetadata().getName() : "unknown"
                        );
                        return Mono.error(new WorktreeConflictException(
                            "该目录已登记为 " + existingSlug + "，请勿重复登记"
                        ));
                    }
                }
                return Mono.fromCallable(() -> metadataParser.parseDetailed(path))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(parseResult -> {
                        if (!parseResult.isValid()) {
                            return Mono.error(new IllegalArgumentException(
                                StringUtils.defaultIfBlank(parseResult.errorMessage(), "该目录缺少有效的 theme.yaml 或 theme.yml")
                            ));
                        }
                        var meta = parseResult.metadata();
                        Theme baseTheme = baseThemes.get(meta.baseThemeName());
                        if (baseTheme == null) {
                            return Mono.error(new IllegalArgumentException(
                                "站点未安装对应主主题: " + meta.baseThemeName()
                            ));
                        }

                        Set<String> usedSlugs = existingList.stream()
                            .filter(w -> w.getSpec() != null && StringUtils.isNotBlank(w.getSpec().getSlug()))
                            .map(w -> w.getSpec().getSlug().toLowerCase())
                            .collect(Collectors.toSet());

                        String desiredSlug = StringUtils.isNotBlank(req.slug())
                            ? WorktreePathSecurity.sanitizeSlug(req.slug())
                            : pickUniqueSlug(path.getFileName().toString(), meta.branch(), usedSlugs);
                        if (usedSlugs.contains(desiredSlug)) {
                            return Mono.error(new WorktreeConflictException("slug 已被占用: " + desiredSlug));
                        }

                        String crName = WorktreePathSecurity.buildShadowThemeName(meta.baseThemeName(), desiredSlug);
                        ThemeWorktree wt = new ThemeWorktree();
                        var crMeta = new Metadata();
                        crMeta.setName(crName);
                        wt.setMetadata(crMeta);

                        boolean enabled = req.enabled() == null || req.enabled();
                        var spec = new ThemeWorktree.Spec();
                        spec.setSlug(desiredSlug);
                        spec.setBaseThemeName(meta.baseThemeName());
                        spec.setWorktreePath(path.toString());
                        spec.setDisplayName(StringUtils.defaultIfBlank(req.displayName(),
                            StringUtils.defaultIfBlank(meta.branch(), desiredSlug)));
                        spec.setBranch(meta.branch());
                        spec.setSource(ThemeWorktree.Source.MANUAL);
                        spec.setConfigMode(parseConfigMode(req.configMode()));
                        spec.setEnabled(enabled);
                        spec.setUiPluginOverride(req.uiPluginOverride() == null || req.uiPluginOverride());
                        wt.setSpec(spec);

                        if (!enabled) {
                            var status = new ThemeWorktree.Status();
                            status.setPhase(ThemeWorktree.Phase.PENDING);
                            status.setHasTemplates(meta.hasTemplates());
                            status.setHasUiPluginDist(meta.hasUiPluginDist());
                            status.setUiPluginDistModifiedAt(meta.uiPluginDistModifiedAt());
                            status.setMessage("已禁用");
                            status.setLastSyncedAt(Instant.now());
                            wt.setStatus(status);
                            return client.create(wt)
                                .onErrorMap(WorktreeManagerService::isNameConflictError, e ->
                                    new WorktreeConflictException("Worktree 名称或 slug 已被并发登记: " + desiredSlug))
                                .doOnNext(registry::upsert);
                        }

                        return client.create(wt)
                            .onErrorMap(WorktreeManagerService::isNameConflictError, e ->
                                new WorktreeConflictException("Worktree 名称或 slug 已被并发登记: " + desiredSlug))
                            .flatMap(saved -> syncOneInternal(saved, baseTheme, true))
                            .doOnNext(registry::upsert);
                    });
            });
    }

    public Mono<ThemeWorktree> update(String name, UpdateRequest req) {
        return client.fetch(ThemeWorktree.class, name)
            .filter(WorktreeManagerService::isNotDeleted)
            .flatMap(wt -> Mono.zip(loadInstalledBaseThemes(), listAll())
                .flatMap(tuple -> {
                    Map<String, Theme> baseThemes = tuple.getT1();
                    List<ThemeWorktree> all = tuple.getT2();
                    trackBaseConfigMaps(baseThemes);

                    String oldShadow = wt.getStatus() != null ? wt.getStatus().getShadowThemeName() : null;
                    boolean slugChanged = false;
                    if (req.slug() != null && StringUtils.isNotBlank(req.slug())) {
                        String nextSlug = WorktreePathSecurity.sanitizeSlug(req.slug());
                        if (!nextSlug.equalsIgnoreCase(wt.getSpec().getSlug())) {
                            boolean conflict = all.stream()
                                .filter(o -> !o.getMetadata().getName().equals(name))
                                .anyMatch(o -> o.getSpec() != null && nextSlug.equalsIgnoreCase(o.getSpec().getSlug()));
                            if (conflict) {
                                return Mono.error(new WorktreeConflictException("slug 已被占用: " + nextSlug));
                            }
                            wt.getSpec().setSlug(nextSlug);
                            slugChanged = true;
                        }
                    }
                    if (req.displayName() != null) {
                        wt.getSpec().setDisplayName(req.displayName().trim());
                    }
                    if (req.configMode() != null) {
                        wt.getSpec().setConfigMode(parseConfigMode(req.configMode()));
                    }
                    if (req.enabled() != null) {
                        wt.getSpec().setEnabled(req.enabled());
                    }
                    if (req.uiPluginOverride() != null) {
                        wt.getSpec().setUiPluginOverride(req.uiPluginOverride());
                    }

                    if (!wt.isEnabled()) {
                        var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                        status.setShadowThemeName(null);
                        status.setShadowSettingName(null);
                        status.setShadowConfigMapName(null);
                        status.setMessage("已禁用");
                        status.setLastSyncedAt(Instant.now());
                        wt.setStatus(status);
                        return overlayManager.cleanupShadowTheme(oldShadow)
                            .then(client.update(wt))
                            .doOnNext(registry::upsert);
                    }

                    Mono<Void> cleanupOld = slugChanged && StringUtils.isNotBlank(oldShadow)
                        ? overlayManager.cleanupShadowTheme(oldShadow)
                        : Mono.empty();

                    Theme baseTheme = baseThemes.get(wt.getSpec().getBaseThemeName());
                    if (baseTheme == null) {
                        return cleanupOld.then(client.update(wt)).doOnNext(registry::upsert);
                    }
                    return cleanupOld
                        .then(syncOneInternal(wt, baseTheme, slugChanged))
                        .doOnNext(registry::upsert);
                }));
    }

    public Mono<Boolean> delete(String name) {
        return client.fetch(ThemeWorktree.class, name)
            .filter(WorktreeManagerService::isNotDeleted)
            .flatMap(wt -> {
                String shadowName = wt.getStatus() != null ? wt.getStatus().getShadowThemeName() : null;
                return overlayManager.cleanupShadowTheme(shadowName)
                    .then(client.delete(wt))
                    .doOnSuccess(ignored -> registry.removeByName(name))
                    .thenReturn(true);
            })
            .defaultIfEmpty(false);
    }

    public Mono<ThemeWorktree> reload(String name) {
        return client.fetch(ThemeWorktree.class, name)
            .filter(WorktreeManagerService::isNotDeleted)
            .flatMap(wt -> loadInstalledBaseThemes()
                .flatMap(baseThemes -> {
                    trackBaseConfigMaps(baseThemes);
                    Theme baseTheme = baseThemes.get(wt.getSpec().getBaseThemeName());
                    if (baseTheme == null) {
                        return Mono.error(new IllegalStateException(
                            "未找到主主题: " + wt.getSpec().getBaseThemeName()
                        ));
                    }
                    return syncOneInternal(wt, baseTheme, true).doOnNext(registry::upsert);
                }));
    }

    public Mono<ThemeWorktree> syncConfig(String name) {
        return syncConfigDetailed(name).map(SyncConfigResult::worktree);
    }

    public Mono<SyncConfigResult> syncConfigDetailed(String name) {
        return client.fetch(ThemeWorktree.class, name)
            .filter(WorktreeManagerService::isNotDeleted)
            .flatMap(wt -> {
                if (wt.effectiveConfigMode() == ThemeWorktree.ConfigMode.ISOLATED) {
                    return Mono.error(new IllegalArgumentException(
                        "当前处于 ISOLATED（独立配置）模式，已拒绝覆盖影子配置；请先切回 MIRROR 模式"
                    ));
                }
                return mirrorService.mirrorBaseToShadowOutcome(wt)
                    .flatMap(outcome -> {
                        var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                        status.setMessage(outcome.message());
                        if (outcome.isFailed()) {
                            wt.setStatus(status);
                            return client.update(wt)
                                .doOnNext(registry::upsert)
                                .then(Mono.error(new IllegalStateException(outcome.message())));
                        }
                        if (outcome.isUpdated()) {
                            status.setLastConfigMirroredAt(Instant.now());
                        }
                        wt.setStatus(status);
                        return client.update(wt)
                            .doOnNext(registry::upsert)
                            .map(saved -> new SyncConfigResult(
                                outcome.status().name(),
                                outcome.isUpdated(),
                                outcome.message(),
                                saved
                            ));
                    });
            });
    }

    public Mono<Integer> cleanupMissing() {
        return listAll()
            .flatMapMany(Flux::fromIterable)
            .filter(wt -> wt.getStatus() != null
                && (wt.getStatus().getPhase() == ThemeWorktree.Phase.MISSING
                || wt.getStatus().getPhase() == ThemeWorktree.Phase.INVALID))
            .concatMap(wt -> delete(wt.getMetadata().getName()).map(removed -> removed ? 1 : 0))
            .reduce(0, Integer::sum);
    }

    public Mono<BatchResult> syncConfigAll() {
        return listAll()
            .flatMap(all -> {
                List<ThemeWorktree> targets = all.stream()
                    .filter(ThemeWorktree::isEnabled)
                    .filter(wt -> wt.effectiveConfigMode() == ThemeWorktree.ConfigMode.MIRROR)
                    .filter(wt -> wt.getStatus() != null && wt.getStatus().getPhase() == ThemeWorktree.Phase.READY)
                    .toList();
                int[] counts = new int[3]; // [succeeded, unchanged, failed]
                List<String> errors = new ArrayList<>();
                return Flux.fromIterable(targets)
                    .concatMap(wt -> syncConfigDetailed(wt.getMetadata().getName())
                        .doOnNext(res -> {
                            if (res.updated()) {
                                counts[0]++;
                            } else {
                                counts[1]++;
                            }
                        })
                        .onErrorResume(e -> {
                            counts[2]++;
                            errors.add(wt.getSpec().getSlug() + ": " + e.getMessage());
                            return Mono.empty();
                        }))
                    .then(Mono.fromSupplier(() ->
                        new BatchResult(targets.size(), counts[0], counts[1], counts[2], errors)));
            });
    }

    public Mono<BatchResult> reloadAll() {
        return Mono.zip(listAll(), loadInstalledBaseThemes())
            .flatMap(tuple -> {
                List<ThemeWorktree> all = tuple.getT1();
                Map<String, Theme> baseThemes = tuple.getT2();
                trackBaseConfigMaps(baseThemes);
                List<ThemeWorktree> targets = all.stream()
                    .filter(ThemeWorktree::isEnabled)
                    .filter(wt -> wt.getStatus() == null || wt.getStatus().getPhase() != ThemeWorktree.Phase.MISSING)
                    .toList();
                int[] counts = new int[2];
                List<String> errors = new ArrayList<>();
                return Flux.fromIterable(targets)
                    .concatMap(wt -> {
                        Theme baseTheme = baseThemes.get(wt.getSpec().getBaseThemeName());
                        if (baseTheme == null) {
                            counts[1]++;
                            errors.add(wt.getSpec().getSlug() + ": 未找到主主题 " + wt.getSpec().getBaseThemeName());
                            return Mono.empty();
                        }
                        return syncOneInternal(wt, baseTheme, true)
                            .doOnNext(updated -> {
                                registry.upsert(updated);
                                if (updated.getStatus() != null
                                    && updated.getStatus().getPhase() == ThemeWorktree.Phase.READY) {
                                    counts[0]++;
                                } else {
                                    counts[1]++;
                                    String msg = updated.getStatus() != null ? updated.getStatus().getMessage() : "未知错误";
                                    errors.add(wt.getSpec().getSlug() + ": " + msg);
                                }
                            })
                            .onErrorResume(e -> {
                                counts[1]++;
                                errors.add(wt.getSpec().getSlug() + ": " + e.getMessage());
                                return Mono.empty();
                            });
                    })
                    .then(Mono.fromSupplier(() -> new BatchResult(targets.size(), counts[0], counts[1], errors)));
            });
    }

    private Mono<ThemeWorktree> syncOneInternal(ThemeWorktree wt, Theme baseTheme, boolean requestReload) {
        return settingsService.getSettings()
            .flatMap(settings -> {
                List<WorktreePluginSettings.ScanRoot> scanRoots = settings.getBasic().effectiveScanRoots();
                String worktreePath = wt.getSpec() != null ? wt.getSpec().getWorktreePath() : null;
                if (!WorktreePathSecurity.isWithinAllowedRoots(worktreePath, scanRoots)) {
                    return Mono.error(new SecurityException(
                        "路径不在允许的扫描根目录内，已拒绝同步: " + StringUtils.defaultString(worktreePath)
                    ));
                }
                return overlayManager.ensureOverlayAndShadowTheme(wt, baseTheme, requestReload, scanRoots);
            })
            .flatMap(result -> {
                var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                status.setShadowThemeName(result.shadowThemeName());
                status.setShadowSettingName(result.shadowSettingName());
                status.setShadowConfigMapName(result.shadowConfigMapName());
                status.setHasTemplates(result.hasTemplates());
                status.setHasUiPluginDist(result.hasUiPluginDist());
                status.setUiPluginDistModifiedAt(result.uiPluginDistModifiedAt());
                status.setPhase(ThemeWorktree.Phase.READY);
                status.setMessage("就绪");
                status.setLastSyncedAt(Instant.now());
                wt.setStatus(status);

                if (baseTheme.getSpec() != null && baseTheme.getMetadata() != null) {
                    registry.trackBaseConfigMap(baseTheme.getSpec().getConfigMapName(), baseTheme.getMetadata().getName());
                }

                Mono<Void> mirrorStep = wt.effectiveConfigMode() == ThemeWorktree.ConfigMode.MIRROR
                    ? mirrorService.mirrorBaseToShadow(wt)
                        .doOnNext(ignored -> status.setLastConfigMirroredAt(Instant.now()))
                        .then()
                    : Mono.empty();

                return mirrorStep.then(client.update(wt));
            })
            .onErrorResume(e -> {
                var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
                if (e instanceof WorktreeInvalidManifestException) {
                    status.setShadowThemeName(null);
                    status.setShadowSettingName(null);
                    status.setShadowConfigMapName(null);
                    status.setPhase(ThemeWorktree.Phase.INVALID);
                } else if (e instanceof NoSuchFileException || e instanceof FileNotFoundException) {
                    status.setShadowThemeName(null);
                    status.setShadowSettingName(null);
                    status.setShadowConfigMapName(null);
                    status.setPhase(ThemeWorktree.Phase.MISSING);
                } else if (e instanceof SecurityException) {
                    status.setShadowThemeName(null);
                    status.setShadowSettingName(null);
                    status.setShadowConfigMapName(null);
                    status.setPhase(ThemeWorktree.Phase.ERROR);
                } else {
                    status.setPhase(ThemeWorktree.Phase.ERROR);
                }
                status.setMessage(e.getMessage());
                status.setLastSyncedAt(Instant.now());
                wt.setStatus(status);
                return client.update(wt);
            });
    }

    static boolean isNameConflictError(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 5) {
            if (cursor instanceof WorktreeConflictException
                || cursor instanceof DuplicateKeyException
                || cursor instanceof OptimisticLockingFailureException) {
                return true;
            }
            if (cursor instanceof ResponseStatusException rse && rse.getStatusCode().value() == 409) {
                return true;
            }
            String simpleName = cursor.getClass().getSimpleName();
            if ("DuplicateNameException".equals(simpleName)
                || "OptimisticLockingFailureException".equals(simpleName)) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private Set<String> collectActiveShadowThemeNames(List<ThemeWorktree> worktrees) {
        Set<String> active = new HashSet<>();
        if (worktrees == null) {
            return active;
        }
        for (ThemeWorktree wt : worktrees) {
            if (!isNotDeleted(wt) || !wt.isEnabled()) {
                continue;
            }
            if (wt.getStatus() != null && StringUtils.isNotBlank(wt.getStatus().getShadowThemeName())) {
                active.add(wt.getStatus().getShadowThemeName());
            }
            if (wt.getSpec() != null
                && StringUtils.isNotBlank(wt.getSpec().getBaseThemeName())
                && StringUtils.isNotBlank(wt.getSpec().getSlug())) {
                active.add(WorktreePathSecurity.buildShadowThemeName(
                    wt.getSpec().getBaseThemeName(), wt.getSpec().getSlug()));
            }
        }
        return active;
    }

    private static Path tryRealPath(Path path) {
        try {
            return Files.exists(path) ? path.toRealPath() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private void trackBaseConfigMaps(Map<String, Theme> baseThemes) {
        Map<String, Set<String>> mapping = new HashMap<>();
        for (Theme theme : baseThemes.values()) {
            if (theme == null || theme.getSpec() == null || theme.getMetadata() == null) {
                continue;
            }
            String cmName = theme.getSpec().getConfigMapName();
            String themeName = theme.getMetadata().getName();
            if (StringUtils.isNoneBlank(cmName, themeName)) {
                mapping.computeIfAbsent(cmName, k -> new HashSet<>()).add(themeName);
            }
        }
        registry.replaceTrackedBaseConfigMapMappings(mapping);
    }

    private Mono<Map<String, Theme>> loadInstalledBaseThemes() {
        return client.listAll(Theme.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(WorktreeManagerService::isNotDeleted)
            .filter(t -> !WorktreeOverlayManager.isManagedShadow(t))
            .collectMap(t -> t.getMetadata().getName(), t -> t, LinkedHashMap::new);
    }

    private record DiscoveredWorktree(Path path, String dirName, WorktreeMetadataParser.ThemeMetadata meta) {
    }

    private List<DiscoveredWorktree> discoverDirectories(
        List<WorktreePluginSettings.ScanRoot> scanRoots,
        Set<String> installedBaseThemes,
        Path themesRoot
    ) {
        List<DiscoveredWorktree> results = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        Path normalizedThemesRoot = themesRoot.toAbsolutePath().normalize();

        for (var rootCfg : scanRoots) {
            if (rootCfg == null || StringUtils.isBlank(rootCfg.getPath())) {
                continue;
            }
            Path root = Path.of(rootCfg.getPath().trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                continue;
            }
            int maxDepth = rootCfg.effectiveMaxDepth();
            try {
                Files.walkFileTree(root, Set.of(), maxDepth + 1, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        Path normDir = dir.toAbsolutePath().normalize();
                        if (normDir.equals(root)) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (normDir.startsWith(normalizedThemesRoot)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        String name = normDir.getFileName() != null ? normDir.getFileName().toString() : "";
                        if (name.startsWith(".") || name.equals("node_modules") || name.equals("build")
                            || name.equals("dist") || name.equals("templates")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        var metaOpt = metadataParser.parse(normDir);
                        if (metaOpt.isPresent()) {
                            var meta = metaOpt.get();
                            if (installedBaseThemes.contains(meta.baseThemeName()) && seen.add(normDir)) {
                                results.add(new DiscoveredWorktree(normDir, name, meta));
                            }
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                log.warn("Failed scanning root {}: {}", root, e.getMessage());
            }
        }
        return results;
    }

    private String pickUniqueSlug(String dirName, String branch, Set<String> usedSlugs) {
        String candidate = WorktreePathSecurity.sanitizeSlug(
            StringUtils.isNotBlank(dirName) ? dirName : branch
        );
        if (!usedSlugs.contains(candidate)) {
            return candidate;
        }
        int suffix = 2;
        while (usedSlugs.contains(candidate + "-" + suffix)) {
            suffix++;
        }
        return candidate + "-" + suffix;
    }

    private ThemeWorktree.ConfigMode parseConfigMode(String raw) {
        if (StringUtils.isBlank(raw)) {
            return ThemeWorktree.ConfigMode.MIRROR;
        }
        String normalized = raw.trim();
        if ("MIRROR".equalsIgnoreCase(normalized)) {
            return ThemeWorktree.ConfigMode.MIRROR;
        }
        if ("ISOLATED".equalsIgnoreCase(normalized)) {
            return ThemeWorktree.ConfigMode.ISOLATED;
        }
        throw new IllegalArgumentException("不支持的 configMode: " + raw + "，仅允许 MIRROR 或 ISOLATED");
    }

    private String normalizePathString(String raw) {
        return Path.of(raw).toAbsolutePath().normalize().toString();
    }
}
