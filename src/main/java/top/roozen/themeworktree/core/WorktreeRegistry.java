package top.roozen.themeworktree.core;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import top.roozen.themeworktree.extension.ThemeWorktree;

@Component
public class WorktreeRegistry {

    public record ResolvedWorktree(
        String name,
        String slug,
        String displayName,
        String branch,
        String baseThemeName,
        String shadowThemeName,
        String shadowConfigMapName,
        Path worktreePath,
        String version,
        boolean enabled,
        boolean uiPluginOverride,
        boolean hasUiPluginDist,
        ThemeWorktree.ConfigMode configMode,
        ThemeWorktree.Phase phase
    ) {
        public boolean isRoutable() {
            return enabled
                && phase == ThemeWorktree.Phase.READY
                && StringUtils.isNotBlank(shadowThemeName)
                && worktreePath != null;
        }
    }

    private record IndexSnapshot(
        Map<String, ResolvedWorktree> bySlug,
        Map<String, ResolvedWorktree> byShadowTheme,
        Map<String, ResolvedWorktree> byName,
        List<ResolvedWorktree> routableList
    ) {
        static final IndexSnapshot EMPTY = new IndexSnapshot(Map.of(), Map.of(), Map.of(), List.of());
    }

    private final AtomicReference<IndexSnapshot> snapshotRef = new AtomicReference<>(IndexSnapshot.EMPTY);
    private final Set<String> trackedBaseConfigMaps = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<String>> baseConfigMapToThemes = new ConcurrentHashMap<>();

    public void replaceAll(Collection<ThemeWorktree> worktrees) {
        Map<String, ResolvedWorktree> nextByName = new HashMap<>();
        if (worktrees != null) {
            for (ThemeWorktree wt : worktrees) {
                ResolvedWorktree resolved = toResolved(wt);
                if (resolved != null) {
                    nextByName.put(resolved.name(), resolved);
                }
            }
        }
        snapshotRef.set(buildSnapshot(nextByName.values()));
    }

    public void replaceTrackedBaseConfigMaps(Collection<String> configMapNames) {
        trackedBaseConfigMaps.clear();
        if (configMapNames != null) {
            for (String name : configMapNames) {
                if (StringUtils.isNotBlank(name)) {
                    trackedBaseConfigMaps.add(name);
                }
            }
        }
    }

    public void replaceTrackedBaseConfigMapMappings(Map<String, Set<String>> mapping) {
        trackedBaseConfigMaps.clear();
        baseConfigMapToThemes.clear();
        if (mapping != null) {
            for (Map.Entry<String, Set<String>> entry : mapping.entrySet()) {
                String cmName = entry.getKey();
                if (StringUtils.isBlank(cmName)) {
                    continue;
                }
                trackedBaseConfigMaps.add(cmName);
                Set<String> themes = entry.getValue();
                if (themes != null && !themes.isEmpty()) {
                    Set<String> copy = ConcurrentHashMap.newKeySet();
                    themes.stream().filter(StringUtils::isNotBlank).forEach(copy::add);
                    baseConfigMapToThemes.put(cmName, copy);
                }
            }
        }
    }

    public void trackBaseConfigMap(String configMapName) {
        if (StringUtils.isNotBlank(configMapName)) {
            trackedBaseConfigMaps.add(configMapName);
        }
    }

    public void trackBaseConfigMap(String configMapName, String baseThemeName) {
        if (StringUtils.isNotBlank(configMapName)) {
            trackedBaseConfigMaps.add(configMapName);
            if (StringUtils.isNotBlank(baseThemeName)) {
                baseConfigMapToThemes.computeIfAbsent(configMapName, k -> ConcurrentHashMap.newKeySet())
                    .add(baseThemeName);
            }
        }
    }

    public Set<String> getBaseThemesForConfigMap(String configMapName) {
        if (StringUtils.isBlank(configMapName)) {
            return Set.of();
        }
        Set<String> themes = baseConfigMapToThemes.get(configMapName);
        return themes != null ? Set.copyOf(themes) : Set.of();
    }

    public boolean isTrackedBaseConfigMap(String configMapName) {
        if (StringUtils.isBlank(configMapName)) {
            return false;
        }
        return trackedBaseConfigMaps.contains(configMapName);
    }

    public boolean hasTrackedBaseConfigMaps() {
        return !trackedBaseConfigMaps.isEmpty();
    }

    public void upsert(ThemeWorktree wt) {
        ResolvedWorktree resolved = toResolved(wt);
        if (resolved == null) {
            return;
        }
        snapshotRef.updateAndGet(current -> {
            Map<String, ResolvedWorktree> nextByName = new HashMap<>(current.byName());
            nextByName.put(resolved.name(), resolved);
            return buildSnapshot(nextByName.values());
        });
    }

    public void removeByName(String name) {
        if (StringUtils.isBlank(name)) {
            return;
        }
        snapshotRef.updateAndGet(current -> {
            if (!current.byName().containsKey(name)) {
                return current;
            }
            Map<String, ResolvedWorktree> nextByName = new HashMap<>(current.byName());
            nextByName.remove(name);
            return buildSnapshot(nextByName.values());
        });
    }

    public Optional<ResolvedWorktree> findBySlug(String slug) {
        if (StringUtils.isBlank(slug)) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshotRef.get().bySlug().get(slug.trim().toLowerCase(Locale.ROOT)));
    }

    public boolean hasAnyRegistered() {
        return !snapshotRef.get().byName().isEmpty();
    }

    public Optional<ResolvedWorktree> findRoutableBySlug(String slug) {
        return findBySlug(slug).filter(ResolvedWorktree::isRoutable);
    }

    public Optional<ResolvedWorktree> findByShadowThemeName(String shadowThemeName) {
        if (StringUtils.isBlank(shadowThemeName)) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshotRef.get().byShadowTheme().get(shadowThemeName));
    }

    public List<ResolvedWorktree> listRoutable() {
        return snapshotRef.get().routableList();
    }

    public List<ResolvedWorktree> listByBaseTheme(String baseThemeName) {
        if (StringUtils.isBlank(baseThemeName)) {
            return List.of();
        }
        return snapshotRef.get().byName().values().stream()
            .filter(wt -> baseThemeName.equals(wt.baseThemeName()))
            .toList();
    }

    public void clear() {
        snapshotRef.set(IndexSnapshot.EMPTY);
        trackedBaseConfigMaps.clear();
        baseConfigMapToThemes.clear();
    }

    private static IndexSnapshot buildSnapshot(Collection<ResolvedWorktree> items) {
        if (items.isEmpty()) {
            return IndexSnapshot.EMPTY;
        }
        List<ResolvedWorktree> sortedByName = new ArrayList<>(items);
        sortedByName.sort(Comparator.comparing(ResolvedWorktree::name));

        Map<String, ResolvedWorktree> nextByName = new HashMap<>(sortedByName.size());
        Map<String, ResolvedWorktree> nextBySlug = new HashMap<>(sortedByName.size());
        Map<String, ResolvedWorktree> nextByShadow = new HashMap<>(sortedByName.size());
        List<ResolvedWorktree> routable = new ArrayList<>();

        for (ResolvedWorktree resolved : sortedByName) {
            nextByName.put(resolved.name(), resolved);
            nextBySlug.putIfAbsent(resolved.slug().toLowerCase(Locale.ROOT), resolved);
            if (StringUtils.isNotBlank(resolved.shadowThemeName())) {
                nextByShadow.putIfAbsent(resolved.shadowThemeName(), resolved);
            }
            if (resolved.isRoutable()) {
                routable.add(resolved);
            }
        }
        routable.sort(Comparator.comparing(ResolvedWorktree::slug));

        return new IndexSnapshot(
            Map.copyOf(nextBySlug),
            Map.copyOf(nextByShadow),
            Map.copyOf(nextByName),
            List.copyOf(routable)
        );
    }

    private ResolvedWorktree toResolved(ThemeWorktree wt) {
        if (wt == null || wt.getMetadata() == null || wt.getSpec() == null) {
            return null;
        }
        String name = wt.getMetadata().getName();
        String slug = wt.getSpec().getSlug();
        String worktreePathStr = wt.getSpec().getWorktreePath();
        if (StringUtils.isAnyBlank(name, slug, worktreePathStr)) {
            return null;
        }
        var status = wt.getStatus() != null ? wt.getStatus() : new ThemeWorktree.Status();
        String version = "wt-" + slug;
        return new ResolvedWorktree(
            name,
            slug,
            StringUtils.defaultIfBlank(wt.getSpec().getDisplayName(), slug),
            StringUtils.defaultIfBlank(wt.getSpec().getBranch(), slug),
            wt.getSpec().getBaseThemeName(),
            status.getShadowThemeName(),
            status.getShadowConfigMapName(),
            Path.of(worktreePathStr).toAbsolutePath().normalize(),
            version,
            wt.isEnabled(),
            wt.isUiPluginOverride(),
            Boolean.TRUE.equals(status.getHasUiPluginDist()),
            wt.effectiveConfigMode(),
            status.getPhase() != null ? status.getPhase() : ThemeWorktree.Phase.PENDING
        );
    }
}
