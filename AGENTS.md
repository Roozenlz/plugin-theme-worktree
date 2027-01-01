# AGENTS.md

全程使用中文回复。本仓库是面向 **Halo `>= 2.28.0`** 的本地开发辅助插件 `plugin-theme-worktree`（包名 `top.roozen.themeworktree`），用于在单个 Halo 容器实例内通过多 Git Worktree 并行预览与调试任意 Halo 主题。

## 上下文指针

| 场景 | 文档 / 权威源 |
| --- | --- |
| 实现原理、Docker 挂载、Orca 工作流、使用与 API | [README.md](README.md) |
| 版本变更与已修复问题 | [CHANGELOG.md](CHANGELOG.md) |
| Halo 2.28 插件开发契约与扩展点 | `https://docs.halo.run/developer-guide/plugin/index.md`、`https://docs.halo.run/llms.txt` |

## 架构不变量与硬性约束

- **源目录只读**：容器内 `/root/worktrees` 以 `:ro` 只读挂载。所有覆盖层目录、软链接与重写后的 `theme.yaml` / `settings.yaml` / `annotations.yaml` 仅写入 `/root/.halo2/themes/wt-*`，删除覆盖层必须使用非跟随删除（`deletePathNoFollow`），确保永不修改或删除源 worktree 文件。
- **零重复工作台**：覆盖层严禁软链 `ui-plugin/`（否则 Halo `ThemeReconciler` 会重复注册 Console 工作台）。`ui-plugin/dist/` 资源统一由 `WorktreeRoutingWebFilter` 按请求拦截直出，缺失时回退主主题。
- **隔离配置名**：影子主题必须使用独立的 `settingName` / `configMapName`（Halo 删除 Theme CR 时会连带删除其引用的 Setting 与 ConfigMap）。`MIRROR` 模式配置由 `ConfigMapMirrorReconciler` 自动单向镜像；删除影子主题前必须校验 `worktree.roozen.top/managed=true` 标签。
- **启动时序**：恢复与自动扫描必须由 `ThemeWorktreePlugin.start()` 在 `schemeManager.register(ThemeWorktree.class)` **之后**调用 `WorktreeStartupLifecycle.onPluginStarted()`（`stop()` 对称清理）。保持该调用链，不要改为 `SmartLifecycle`。
- **响应式与延迟求值**：
  - 静态资源存在性校验必须卸载到 `Schedulers.boundedElastic()` 并带超时，返回 `Optional<Path>`（严禁在 `Mono.fromCallable` 中返回 `null`）。
  - 流结束后汇总计数器或动态结果使用 `Mono.fromSupplier(...)`，避免 `thenReturn(...)` 在装配期提前捕获初始值。
- **可选反射降级**：`ThemeContextBridge` 反射调用 `run.halo.app.theme.ThemeContext.builder()` 保持可选；不可用或异常时自动降级到 `?preview-theme=<shadowThemeName>`。
- **安全边界**：所有手动登记与扫描路径通过 `WorktreePathSecurity` 校验白名单与穿越；资源路径先 `decodeRelativePath` 拒绝 `%00` / `..` / `\`；非 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 请求默认 Fail-Closed。
- **Console UI 样式与布局**：
  - 全部 CSS 严格包裹在 `@layer halo-plugins.plugin-theme-worktree` 内，复用 `--ui-color-*` 语义变量以兼容深浅色主题。
  - 页脚隐藏仅作用于本页：`main.main-content:has(.wt-page-root) > footer.main-content__footer`。
  - 图标统一使用 `~icons/tabler/*` SVG（不使用 emoji），所有交互元素带 `cursor: pointer`，动画遵循 `prefers-reduced-motion: reduce`。

## 本地开发与验证

- **UI 类型检查**：`cd ui && pnpm run type-check`
- **完整构建与单测**（含 `plugin-components.idx` 同步、UI 打包、JAR）：`.\gradlew.bat clean classes test build --no-daemon`
- **容器重载**：`docker restart halo-dev`（确认日志出现 `Plugin plugin-theme-worktree started with state STARTED.`、`Theme Worktree startup initialization completed.` 且无异常）。
- **CI 一致性**：`ui/pnpm-workspace.yaml` 使用 pnpm 10+ `allowBuilds`（仅放行 `esbuild`），工作流使用 `halo-sigs/reusable-workflows@v4`（`java-version: 21`, `node-version: "24"`, `pnpm-version: "10"`）。
- **开源协议**：MIT（[LICENSE](LICENSE)）。
