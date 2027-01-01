package top.roozen.themeworktree.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

public class WorktreeMetadataParser {

    public record ThemeMetadata(
        String baseThemeName,
        String displayName,
        String version,
        String settingName,
        String configMapName,
        String branch,
        boolean hasTemplates,
        boolean hasUiPluginDist,
        Instant uiPluginDistModifiedAt,
        boolean hasSettingsYaml,
        boolean hasAnnotationsYaml
    ) {
    }

    public Optional<ThemeMetadata> parse(Path worktreeDir) {
        if (worktreeDir == null || !Files.isDirectory(worktreeDir)) {
            return Optional.empty();
        }
        Path themeYaml = worktreeDir.resolve("theme.yaml");
        if (!Files.isRegularFile(themeYaml)) {
            return Optional.empty();
        }
        Map<String, Object> doc = readYamlMap(themeYaml);
        if (doc == null) {
            return Optional.empty();
        }

        Map<String, Object> metadata = asMap(doc.get("metadata"));
        Map<String, Object> spec = asMap(doc.get("spec"));
        String name = metadata != null ? asString(metadata.get("name")) : null;
        if (StringUtils.isBlank(name)) {
            return Optional.empty();
        }

        String displayName = spec != null ? asString(spec.get("displayName")) : null;
        if (StringUtils.isBlank(displayName)) {
            displayName = name;
        }
        String version = spec != null ? asString(spec.get("version")) : "0.0.0";
        if (StringUtils.isBlank(version)) {
            version = "0.0.0";
        }
        String settingName = spec != null ? asString(spec.get("settingName")) : null;
        String configMapName = spec != null ? asString(spec.get("configMapName")) : null;

        boolean hasTemplates = Files.isDirectory(worktreeDir.resolve("templates"));
        Path distMainJs = worktreeDir.resolve("ui-plugin").resolve("dist").resolve("main.js");
        boolean hasUiPluginDist = Files.isRegularFile(distMainJs);
        Instant uiPluginDistModifiedAt = null;
        if (hasUiPluginDist) {
            try {
                uiPluginDistModifiedAt = Files.getLastModifiedTime(distMainJs).toInstant();
            } catch (IOException ignored) {
                uiPluginDistModifiedAt = null;
            }
        }
        boolean hasSettingsYaml = Files.isRegularFile(worktreeDir.resolve("settings.yaml"));
        boolean hasAnnotationsYaml = Files.isRegularFile(worktreeDir.resolve("annotations.yaml"));
        String branch = detectBranchGracefully(worktreeDir);

        return Optional.of(new ThemeMetadata(
            name.trim(),
            displayName.trim(),
            version.trim(),
            StringUtils.trimToNull(settingName),
            StringUtils.trimToNull(configMapName),
            branch,
            hasTemplates,
            hasUiPluginDist,
            uiPluginDistModifiedAt,
            hasSettingsYaml,
            hasAnnotationsYaml
        ));
    }

    String detectBranchGracefully(Path worktreeDir) {
        String fallback = worktreeDir.getFileName() != null
            ? worktreeDir.getFileName().toString()
            : "unknown";
        Path dotGit = worktreeDir.resolve(".git");
        try {
            if (Files.isDirectory(dotGit)) {
                return readHeadFile(dotGit.resolve("HEAD")).orElse(fallback);
            }
            if (Files.isRegularFile(dotGit)) {
                String content = Files.readString(dotGit, StandardCharsets.UTF_8).trim();
                if (content.startsWith("gitdir:")) {
                    String rawTarget = content.substring("gitdir:".length()).trim();
                    // Windows host path (e.g. D:/...) is unreachable inside Linux container; fall back cleanly.
                    if (looksLikeWindowsAbsolutePath(rawTarget)) {
                        return fallback;
                    }
                    Path gitDir = Path.of(rawTarget);
                    if (!gitDir.isAbsolute()) {
                        gitDir = worktreeDir.resolve(gitDir).normalize();
                    }
                    return readHeadFile(gitDir.resolve("HEAD")).orElse(fallback);
                }
            }
        } catch (Exception ignored) {
            return fallback;
        }
        return fallback;
    }

    private Optional<String> readHeadFile(Path headFile) {
        if (!Files.isRegularFile(headFile)) {
            return Optional.empty();
        }
        try {
            String head = Files.readString(headFile, StandardCharsets.UTF_8).trim();
            if (head.startsWith("ref: refs/heads/")) {
                return Optional.of(head.substring("ref: refs/heads/".length()).trim());
            }
            if (head.startsWith("ref:")) {
                return Optional.of(head.substring("ref:".length()).trim());
            }
            if (head.length() >= 7) {
                return Optional.of("detached@" + head.substring(0, 7));
            }
        } catch (IOException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private boolean looksLikeWindowsAbsolutePath(String path) {
        return path.length() >= 3
            && Character.isLetter(path.charAt(0))
            && path.charAt(1) == ':'
            && (path.charAt(2) == '/' || path.charAt(2) == '\\');
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readYamlMap(Path file) {
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            Object parsed = yaml.load(content);
            if (parsed instanceof Map<?, ?> map) {
                return (Map<String, Object>) map;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return null;
    }

    private String asString(Object obj) {
        return obj == null ? null : String.valueOf(obj);
    }
}
