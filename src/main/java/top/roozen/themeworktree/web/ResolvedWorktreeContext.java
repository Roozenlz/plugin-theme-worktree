package top.roozen.themeworktree.web;

import top.roozen.themeworktree.core.WorktreeRegistry;

public record ResolvedWorktreeContext(
    WorktreeRegistry.ResolvedWorktree worktree,
    MatchSource source
) {
    public static final String EXCHANGE_ATTR = ResolvedWorktreeContext.class.getName();
    public static final String ALLOWED_ATTR = ResolvedWorktreeContext.class.getName() + ".ALLOWED";

    public enum MatchSource {
        HEADER,
        SUBDOMAIN,
        COOKIE
    }
}
