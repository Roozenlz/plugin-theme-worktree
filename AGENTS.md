# AGENTS.md

全程使用中文回复。本仓库是面向 **Halo `>= 2.28.0`** 的本地开发辅助插件 `plugin-theme-worktree`（包名 `top.roozen.themeworktree`），用于在单个 Halo 容器实例内通过多 Git Worktree 并行预览与调试任意 Halo 主题。

## 上下文指针

| 场景 | 文档 / 权威源 |
| --- | --- |
| 实现原理、Docker 挂载、Orca 工作流、配置与 REST API | [README.md](README.md) |
| 面向下游主题开发者的通用 Worktree 调试 Skill | [skills/halo-theme-worktree/SKILL.md](skills/halo-theme-worktree/SKILL.md) |
| 版本变更与已修复问题 | [CHANGELOG.md](CHANGELOG.md) |
| 修改扩展点、REST API 或 Console UI 契约前 | `https://docs.halo.run/developer-guide/plugin/index.md`、`https://docs.halo.run/llms.txt` |

## 架构不变量与硬性约束

- **源目录只读**：容器内 `/root/worktrees` 以 `:ro` 只读挂载。所有覆盖层目录、软链接与重写后的 `theme.yaml` / `settings.yaml` / `annotations.yaml` 仅写入 `/root/.halo2/themes/wt-*`，删除覆盖层使用非跟随删除（`deletePathNoFollow`），绝不修改或删除源 worktree 文件。
- **零重复工作台**：覆盖层仅软链 `templates`、`i18n` 与 `screenshot.*`，严禁软链 `ui-plugin/`（防止 Halo `ThemeReconciler` 重复注册 Console 工作台）。`ui-plugin/dist/` 资源统一由 `WorktreeRoutingWebFilter` 按请求拦截直出，缺失时回退主主题。
- **隔离配置名**：影子主题使用独立的 `settingName` / `configMapName`。Halo `ThemeReconciler` 删除 Theme CR 时仅级联删除其引用的 `Setting`、`AnnotationSetting` 与主题目录，**不会**删除 `ConfigMap`；因此影子 `ConfigMap` 由 `WorktreeOverlayManager` 在删除影子 Theme CR 后经双重校验（`wt-*` 前缀、排除所有非托管主题 `configMapName`、`managed=true` 标签或刚删除托管影子 Theme 声明的专属 `wt-*-config`）显式清理。`MIRROR` 模式由 `ConfigMapMirrorReconciler` 单向镜像，更新时补齐 `worktree.roozen.top/managed=true` 标签并对乐观锁冲突有界重试。
- **启动时序**：由 `ThemeWorktreePlugin.start()` 在 `schemeManager.register(ThemeWorktree.class)` **之后**触发 `WorktreeStartupLifecycle.onPluginStarted()`（`stop()` 对称清理），保持该显式调用链（不改为 `SmartLifecycle`）。
- **响应式与延迟求值**：
  - 静态资源存在性校验卸载到 `Schedulers.boundedElastic()` 并带超时，返回 `Optional<Path>`（不在 `Mono.fromCallable` 中返回 `null`）。
  - 流结束后汇总计数器或动态结果使用 `Mono.fromSupplier(...)`，避免 `thenReturn(...)` 在装配期提前捕获初始值。
- **可选反射降级**：`ThemeContextBridge` 对 `run.halo.app.theme.ThemeContext.builder()` 的反射调用保持可选，不可用或异常时自动降级到 `?preview-theme=<shadowThemeName>`。
- **安全边界**：登记与扫描路径通过 `WorktreePathSecurity` 校验白名单与穿越；资源路径先 `decodeRelativePath` 拒绝 `%00` / `..` / `\`；非 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 请求默认 Fail-Closed。
- **Console UI 样式与交互**：CSS 全部包裹在 `@layer halo-plugins.plugin-theme-worktree` 内，复用 `--ui-color-*` 变量以兼容深浅色主题；页脚隐藏限定于 `main.main-content:has(.wt-page-root) > footer.main-content__footer`；图标统一使用 `~icons/tabler/*` SVG，交互元素带 `cursor: pointer`，动画遵循 `prefers-reduced-motion: reduce`。
- **文档与 Skill 同步**：改动路由规则、覆盖层机制、管理 API 路径或权限时，同步更新 [README.md](README.md)、[skills/halo-theme-worktree/SKILL.md](skills/halo-theme-worktree/SKILL.md) 与 [skills/halo-theme-worktree/scripts/worktree.mjs](skills/halo-theme-worktree/scripts/worktree.mjs)。
- **公开仓库脱敏**：代码、测试、文档与 `skills/` 保持通用，统一使用占位符（如 `<baseThemeName>`、`/path/to/worktrees`），不写入特定主题名、其他插件名或本机私有路径。

## 本地验证流程与完成判据

按以下顺序验证改动（仅文档/`skills/` 改动可跳过构建，直接执行第 4 步）：

1. **UI 类型检查**：`cd ui; pnpm run type-check` → 0 错误。
2. **后端与全量构建**（含 `plugin-components.idx` 同步、UI 打包、单测与 JAR）：`.\gradlew.bat clean classes test build --no-daemon` → `BUILD SUCCESSFUL` 且全部测试通过。
3. **容器实跑验证**：`docker restart halo-dev` → 容器日志出现 `Plugin plugin-theme-worktree started with state STARTED.` 与 `Theme Worktree startup initialization completed.` 且无异常堆栈。
4. **公开卫生检查**：检索变更文件确认无特定主题名、其他插件名或本机私有路径泄露。

> **CI 一致性提醒**：`ui/pnpm-workspace.yaml` 使用 pnpm 10+ `allowBuilds`（仅放行 `esbuild`），工作流固定使用 `halo-sigs/reusable-workflows@v4`（`java-version: 21`, `node-version: "24"`, `pnpm-version: "10"`）；修改前端依赖或 Gradle 脚本时保持跨平台兼容（`gradlew` 保持 LF 与可执行权限）。
