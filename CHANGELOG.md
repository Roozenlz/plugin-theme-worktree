# Changelog

All notable changes to `plugin-theme-worktree` will be documented in this file.

## [0.1.0] - 2027-01-01

### Added
- Switched license to **MIT** and updated GitHub Actions CI/CD to `halo-sigs/reusable-workflows@v4` (`java-version: 21`, `node-version: "24"`, `pnpm-version: "10"`), ready for Halo App Market submission.
- Added `autoCleanupMissing` setting to optionally remove missing worktree records and shadow themes during scans.
- Added batch endpoints `POST /worktrees/sync-config-all` and `POST /worktrees/reload-all` with matching toolbar actions in Console UI.
- Tracked `ui-plugin/dist/main.js` last-modified timestamp (`uiPluginDistModifiedAt`) and displayed build freshness in Console UI.
- Immediate settings cache invalidation when `plugin-theme-worktree-configmap` changes inside `ConfigMapMirrorReconciler`.
- Multi-worktree overlay manager (`WorktreeOverlayManager`) that symlinks `templates/`, `i18n/`, and `screenshot.*` from read-only mounted worktree directories while omitting `ui-plugin/` to prevent duplicate Console workbenches.
- Rewritten shadow `theme.yaml`, `settings.yaml`, and `annotations.yaml` manifests under `/root/.halo2/themes/wt-*` with isolated `Setting`/`ConfigMap` names.
- Automatic `ConfigMap` mirroring (`ConfigMapMirrorReconciler`) supporting `MIRROR` and `ISOLATED` modes per worktree.
- Priority request routing (`WorktreeRoutingWebFilter`): `X-Halo-Worktree` header > `<slug>.localhost` subdomain > `HALO_WORKTREE` cookie (`?__wt=<slug>` / `?__wt=__clear__`).
- Direct non-blocking worktree asset & `ui-plugin/dist` serving with URL decoding, directory traversal rejection, and `Cache-Control: no-store`.
- Clean URL reflection via `ThemeContextBridge` with automatic fallback to `?preview-theme=<shadowThemeName>`.
- Fail-closed `WorktreeHostPolicy` defaulting to loopback (`localhost` / `*.localhost` / `127.0.0.1` / `[::1]`).
- Shadow DOM floating switcher widget (`WorktreeSwitcherFooterProcessor`) with inline SVG iconography and quick copy-header action.
- Halo 2.28 Console management page (`/console/theme-worktree`) with runtime diagnostics, KPI filters, card/table views, live subdomain/curl copy helpers, and native settings integration.
- Custom vector plugin icon (`logo.svg`) and GitHub Actions CI/CD alignment (`pnpm 10`).

### Fixed
- Prevented startup race condition by triggering initialization after `SchemeManager.register(ThemeWorktree.class)` in `ThemeWorktreePlugin.start()`.
- Replaced `.formatted()` with literal token replacement in `WorktreeSwitcherFooterProcessor` to avoid CSS `%` format conversion errors.
- Offloaded static asset filesystem checks onto `Schedulers.boundedElastic()` with timeout.
- Ensured disabling a worktree removes its shadow theme and stays disabled across subsequent directory scans.
- Added scan concurrency guard (`409 Conflict`), proper `404` responses on missing resources, short-TTL settings cache, and tracked base ConfigMap fast-path.
