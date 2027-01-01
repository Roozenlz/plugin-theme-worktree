package top.roozen.themeworktree.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import top.roozen.themeworktree.config.WorktreePluginSettings;

public final class WorktreePathSecurity {

    private static final int MAX_SLUG_LENGTH = 40;
    private static final int MAX_SHADOW_BASE_LENGTH = 20;
    private static final int MAX_SHADOW_THEME_NAME_LENGTH = 55;
    private static final int HASH_LENGTH = 8;
    private static final Pattern INVALID_SLUG_CHARS = Pattern.compile("[^a-z0-9-]+");
    private static final Pattern MULTI_HYPHENS = Pattern.compile("-{2,}");

    private WorktreePathSecurity() {
    }

    public static String sanitizeSlug(String raw) {
        String normalized = normalizeSlugChars(raw);
        if (normalized.length() > MAX_SLUG_LENGTH) {
            normalized = StringUtils.stripEnd(normalized.substring(0, MAX_SLUG_LENGTH), "-");
        }
        return StringUtils.isBlank(normalized) ? "wt" : normalized;
    }

    private static String normalizeSlugChars(String raw) {
        if (StringUtils.isBlank(raw)) {
            return "wt";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        normalized = normalized.replace('_', '-').replace('/', '-').replace('\\', '-').replace('.', '-');
        normalized = INVALID_SLUG_CHARS.matcher(normalized).replaceAll("-");
        normalized = MULTI_HYPHENS.matcher(normalized).replaceAll("-");
        normalized = StringUtils.strip(normalized, "-");
        return StringUtils.isBlank(normalized) ? "wt" : normalized;
    }

    /**
     * Build a DNS-safe shadow theme name capped at 55 chars so appending {@code -setting} (+8) or
     * {@code -config} (+7) stays within Kubernetes/Halo's 63-char limit. Short non-truncated names
     * keep the exact legacy output format; truncated/long names append an 8-char SHA-256 suffix
     * derived from the full normalized {@code base/slug} to avoid collisions.
     */
    public static String buildShadowThemeName(String baseThemeName, String slug) {
        String fullBase = normalizeSlugChars(baseThemeName);
        String fullSlug = normalizeSlugChars(slug);
        String safeSlug = sanitizeSlug(slug);
        boolean baseTruncated = fullBase.length() > MAX_SHADOW_BASE_LENGTH;
        boolean slugTruncated = fullSlug.length() > MAX_SLUG_LENGTH;
        String safeBase = baseTruncated
            ? StringUtils.stripEnd(fullBase.substring(0, MAX_SHADOW_BASE_LENGTH), "-")
            : fullBase;
        String combined = "wt-" + safeBase + "-" + safeSlug;
        if (!baseTruncated && !slugTruncated && combined.length() <= MAX_SHADOW_THEME_NAME_LENGTH) {
            return combined;
        }
        String hash = shortSha256Hex(fullBase + "/" + fullSlug, HASH_LENGTH);
        int maxPrefix = MAX_SHADOW_THEME_NAME_LENGTH - 1 - HASH_LENGTH;
        String prefix = combined.length() > maxPrefix
            ? StringUtils.stripEnd(combined.substring(0, maxPrefix), "-")
            : StringUtils.stripEnd(combined, "-");
        return prefix + "-" + hash;
    }

    private static String shortSha256Hex(String input, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes).substring(0, length);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static boolean isWithinAllowedRoots(String rawPath, List<WorktreePluginSettings.ScanRoot> scanRoots) {
        if (StringUtils.isBlank(rawPath) || rawPath.indexOf('\0') >= 0 || scanRoots == null || scanRoots.isEmpty()) {
            return false;
        }
        Path candidate;
        try {
            candidate = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return false;
        }
        Path candidateReal = tryRealPath(candidate);

        for (var root : scanRoots) {
            if (root == null || StringUtils.isBlank(root.getPath())) {
                continue;
            }
            try {
                Path rootPath = Path.of(root.getPath().trim()).toAbsolutePath().normalize();
                if (!candidate.startsWith(rootPath)) {
                    continue;
                }
                if (candidateReal != null && Files.exists(rootPath)) {
                    Path rootReal = tryRealPath(rootPath);
                    if (rootReal != null && !candidateReal.startsWith(rootReal)) {
                        continue;
                    }
                }
                return true;
            } catch (Exception ignored) {
                // Skip invalid root configuration
            }
        }
        return false;
    }

    public static Optional<Path> resolveSafeChild(Path rootDir, String relativePath) {
        if (rootDir == null || StringUtils.isBlank(relativePath) || relativePath.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        String cleaned = relativePath.replace('\\', '/');
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        if (StringUtils.isBlank(cleaned)) {
            return Optional.empty();
        }
        try {
            Path normalizedRoot = rootDir.toAbsolutePath().normalize();
            Path resolved = normalizedRoot.resolve(cleaned).normalize();
            if (!resolved.startsWith(normalizedRoot)) {
                return Optional.empty();
            }
            if (!Files.exists(resolved)) {
                return Optional.empty();
            }
            Path realRoot = normalizedRoot.toRealPath();
            Path realResolved = resolved.toRealPath();
            if (!realResolved.startsWith(realRoot)) {
                return Optional.empty();
            }
            return Optional.of(realResolved);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static Path tryRealPath(Path path) {
        try {
            return Files.exists(path) ? path.toRealPath() : null;
        } catch (IOException e) {
            return null;
        }
    }
}
