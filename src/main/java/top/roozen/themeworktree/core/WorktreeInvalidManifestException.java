package top.roozen.themeworktree.core;

/**
 * Thrown when a worktree directory exists on disk but its theme manifest or templates layout is invalid
 * (for example missing theme.yaml/yml, corrupt YAML, dual-suffix conflict, or missing templates directory).
 */
public class WorktreeInvalidManifestException extends IllegalStateException {

    public WorktreeInvalidManifestException(String message) {
        super(message);
    }
}
