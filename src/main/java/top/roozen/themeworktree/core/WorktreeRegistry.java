package top.roozen.themeworktree.core;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    private final Map<String, ResolvedWorktree> bySlug = new ConcurrentHashMap<>();
    private final Map<String, ResolvedWorktree> byShadowTheme = new ConcurrentHashMap<>();
    private final Map<String, ResolvedWorktree> byName = new ConcurrentHashMap<>();
    private final Set<String> trackedBaseConfigMaps = ConcurrentHashMap.newKeySet();

    public void replaceAll(Collection<ThemeWorktree> worktrees) {
        Map<String, ResolvedWorktree> nextBySlug = new ConcurrentHashMap<>();
        Map<String, ResolvedWorktree> nextByShadow = new ConcurrentHashMap<>();
        Map<String, ResolvedWorktree> nextByName = new ConcurrentHashMap<>();

        if (worktrees != null) {
            for (ThemeWorktree wt : worktrees) {
                ResolvedWorktree resolved = toResolved(wt);
                if (resolved == null) {
                    continue;
                }
                nextByName.put(resolved.name(), resolved);
                nextBySlug.put(resolved.slug().toLowerCase(), resolved);
                if (StringUtils.isNotBlank(resolved.shadowThemeName())) {
                    nextByShadow.put(resolved.shadowThemeName(), resolved);
                }
            }
        }

        bySlug.clear();
        bySlug.putAll(nextBySlug);
        byShadowTheme.clear();
        byShadowTheme.putAll(nextByShadow);
        byName.clear();
        byName.putAll(nextByName);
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

    public void trackBaseConfigMap(String configMapName) {
        if (StringUtils.isNotBlank(configMapName)) {
            trackedBaseConfigMaps.add(configMapName);
        }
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
        removeByName(resolved.name());
        byName.put(resolved.name(), resolved);
        bySlug.put(resolved.slug().toLowerCase(), resolved);
        if (StringUtils.isNotBlank(resolved.shadowThemeName())) {
            byShadowTheme.put(resolved.shadowThemeName(), resolved);
        }
    }

    public void removeByName(String name) {
        if (StringUtils.isBlank(name)) {
            return;
        }
        ResolvedWorktree removed = byName.remove(name);
        if (removed != null) {
            bySlug.remove(removed.slug().toLowerCase(), removed);
            if (StringUtils.isNotBlank(removed.shadowThemeName())) {
                byShadowTheme.remove(removed.shadowThemeName(), removed);
            }
        }
    }

    public Optional<ResolvedWorktree> findBySlug(String slug) {
        if (StringUtils.isBlank(slug)) {
            return Optional.empty();
        }
        return Optional.ofNullable(bySlug.get(slug.trim().toLowerCase()));
    }

    public boolean hasAnyRegistered() {
        return !byName.isEmpty();
    }

    public Optional<ResolvedWorktree> findRoutableBySlug(String slug) {
        return findBySlug(slug).filter(ResolvedWorktree::isRoutable);
    }

    public Optional<ResolvedWorktree> findByShadowThemeName(String shadowThemeName) {
        if (StringUtils.isBlank(shadowThemeName)) {
            return Optional.empty();
        }
        return Optional.ofNullable(byShadowTheme.get(shadowThemeName));
    }

    public List<ResolvedWorktree> listRoutable() {
        return byName.values().stream()
            .filter(ResolvedWorktree::isRoutable)
            .sorted(Comparator.comparing(ResolvedWorktree::slug))
            .toList();
    }

    public List<ResolvedWorktree> listByBaseTheme(String baseThemeName) {
        if (StringUtils.isBlank(baseThemeName)) {
            return List.of();
        }
        return byName.values().stream()
            .filter(wt -> baseThemeName.equals(wt.baseThemeName()))
            .toList();
    }

    public void clear() {
        bySlug.clear();
        byShadowTheme.clear();
        byName.clear();
        trackedBaseConfigMaps.clear();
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
