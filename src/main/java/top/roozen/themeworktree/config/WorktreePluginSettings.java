package top.roozen.themeworktree.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.Data;
import org.apache.commons.lang3.StringUtils;

@Data
public class WorktreePluginSettings {

    private Basic basic = new Basic();
    private Routing routing = new Routing();
    private Security security = new Security();

    public static WorktreePluginSettings defaults() {
        return new WorktreePluginSettings();
    }

    @Data
    public static class Basic {
        private Boolean enabled = Boolean.TRUE;
        private List<ScanRoot> scanRoots = new ArrayList<>(List.of(ScanRoot.defaultRoot()));
        private Boolean autoScanOnStart = Boolean.TRUE;
        private Integer autoScanIntervalSeconds = 0;
        private Boolean autoCleanupMissing = Boolean.FALSE;

        public boolean isEnabled() {
            return !Boolean.FALSE.equals(enabled);
        }

        public boolean isAutoScanOnStart() {
            return !Boolean.FALSE.equals(autoScanOnStart);
        }

        public boolean isAutoCleanupMissing() {
            return Boolean.TRUE.equals(autoCleanupMissing);
        }

        public int effectiveIntervalSeconds() {
            return autoScanIntervalSeconds == null ? 0 : Math.max(0, autoScanIntervalSeconds);
        }

        public List<ScanRoot> effectiveScanRoots() {
            if (scanRoots == null || scanRoots.isEmpty()) {
                return List.of(ScanRoot.defaultRoot());
            }
            return scanRoots.stream()
                .filter(root -> root != null && StringUtils.isNotBlank(root.getPath()))
                .toList();
        }
    }

    @Data
    public static class ScanRoot {
        private String path = "/root/worktrees";
        private Integer maxDepth = 2;

        public static ScanRoot defaultRoot() {
            var root = new ScanRoot();
            root.setPath("/root/worktrees");
            root.setMaxDepth(2);
            return root;
        }

        public int effectiveMaxDepth() {
            if (maxDepth == null) {
                return 2;
            }
            return Math.max(1, Math.min(5, maxDepth));
        }
    }

    @Data
    public static class Routing {
        private Boolean enableSubdomainRouting = Boolean.TRUE;
        private Boolean enableCookieRouting = Boolean.TRUE;
        private Boolean enableHeaderRouting = Boolean.TRUE;
        private Boolean enableCleanUrlReflection = Boolean.TRUE;
        private Boolean enableUiPluginRouting = Boolean.TRUE;
        private Boolean enableFrontendWidget = Boolean.TRUE;

        public boolean isSubdomainEnabled() {
            return !Boolean.FALSE.equals(enableSubdomainRouting);
        }

        public boolean isCookieEnabled() {
            return !Boolean.FALSE.equals(enableCookieRouting);
        }

        public boolean isHeaderEnabled() {
            return !Boolean.FALSE.equals(enableHeaderRouting);
        }

        public boolean isCleanUrlReflectionEnabled() {
            return !Boolean.FALSE.equals(enableCleanUrlReflection);
        }

        public boolean isUiPluginRoutingEnabled() {
            return !Boolean.FALSE.equals(enableUiPluginRouting);
        }

        public boolean isFrontendWidgetEnabled() {
            return !Boolean.FALSE.equals(enableFrontendWidget);
        }
    }

    @Data
    public static class Security {
        private Boolean allowLocalhostAnonymous = Boolean.TRUE;
        private Boolean allowRemoteAdminPreview = Boolean.FALSE;
        private String extraAllowedHosts = "";

        public boolean isAllowLocalhostAnonymous() {
            return !Boolean.FALSE.equals(allowLocalhostAnonymous);
        }

        public boolean isAllowRemoteAdminPreview() {
            return Boolean.TRUE.equals(allowRemoteAdminPreview);
        }

        public List<String> parsedExtraAllowedHosts() {
            if (StringUtils.isBlank(extraAllowedHosts)) {
                return List.of();
            }
            return Arrays.stream(extraAllowedHosts.split("\\r?\\n"))
                .map(String::trim)
                .filter(StringUtils::isNotBlank)
                .map(String::toLowerCase)
                .toList();
        }
    }
}
