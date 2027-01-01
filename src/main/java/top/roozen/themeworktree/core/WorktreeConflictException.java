package top.roozen.themeworktree.core;

/**
 * Thrown when a worktree registration or slug operation conflicts with an existing non-deleted record.
 */
public class WorktreeConflictException extends IllegalStateException {

    public WorktreeConflictException(String message) {
        super(message);
    }
}
