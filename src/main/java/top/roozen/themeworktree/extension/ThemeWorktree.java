package top.roozen.themeworktree.extension;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@Data
@ToString(callSuper = true)
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = "worktree.roozen.top",
    version = "v1alpha1",
    kind = "ThemeWorktree",
    plural = "themeworktrees",
    singular = "themeworktree"
)
public class ThemeWorktree extends AbstractExtension {

    public static final String MANAGED_LABEL = "worktree.roozen.top/managed";
    public static final String SLUG_LABEL = "worktree.roozen.top/slug";
    public static final String BASE_THEME_LABEL = "worktree.roozen.top/base-theme";

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    private Status status = new Status();

    @Data
    public static class Spec {
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String slug;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String baseThemeName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String worktreePath;

        private String displayName;

        private String branch;

        private Source source = Source.AUTO_SCAN;

        private ConfigMode configMode = ConfigMode.MIRROR;

        private Boolean enabled = Boolean.TRUE;

        private Boolean uiPluginOverride = Boolean.TRUE;
    }

    @Data
    public static class Status {
        private String shadowThemeName;

        private String shadowSettingName;

        private String shadowConfigMapName;

        private Phase phase = Phase.PENDING;

        private String message;

        private Boolean hasTemplates = Boolean.FALSE;

        private Boolean hasUiPluginDist = Boolean.FALSE;

        private Instant uiPluginDistModifiedAt;

        private Instant lastSyncedAt;

        private Instant lastConfigMirroredAt;
    }

    public enum Source {
        AUTO_SCAN,
        MANUAL
    }

    public enum ConfigMode {
        MIRROR,
        ISOLATED
    }

    public enum Phase {
        PENDING,
        READY,
        MISSING,
        INVALID,
        ERROR
    }

    public boolean isEnabled() {
        return spec != null && !Boolean.FALSE.equals(spec.getEnabled());
    }

    public boolean isUiPluginOverride() {
        return spec != null && !Boolean.FALSE.equals(spec.getUiPluginOverride());
    }

    public ConfigMode effectiveConfigMode() {
        return spec != null && spec.getConfigMode() != null ? spec.getConfigMode() : ConfigMode.MIRROR;
    }
}
