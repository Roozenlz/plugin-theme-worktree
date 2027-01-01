# Theme Worktree (`plugin-theme-worktree`)

在**单个 Halo 开发容器实例**内，通过多个 Git Worktree **并行预览与调试任意 Halo 主题**的开发辅助插件。

> **目标 Halo 版本**：`>= 2.28.0`（已在 `halohub/halo-pro:2.28.2` 实测通过）
> **仅限开发/测试环境使用**：请勿直接部署到生产站点。

---

## 核心特性

- **通用任意 Halo 主题**：不硬编码任何主题名，根据工作树内的 `theme.yaml`（`metadata.name`）自动归属对应主主题。
- **并行多分支同时预览**：配合 `<slug>.localhost:8090` 子域名，可在同一浏览器的多个标签页同时对比不同分支，互不串页、不污染缓存。
- **三种路由方式（按优先级）**：
  1. 请求头 `X-Halo-Worktree: <slug>`（最适合脚本 / Agent / curl 自动化验收）
  2. 子域名 `http://<slug>.localhost:8090/`（多标签页真并行）
  3. Cookie 切换 `http://localhost:8090/?__wt=<slug>`（写入 `HALO_WORKTREE` Cookie 后自动 `302` 清除参数；`?__wt=__clear__` 返回主主题）
- **无 `?preview-theme=` 干净 URL**：通过反射调用 `ThemeContext.builder()` 保持站内链接干净，点击跳转不丢状态；若未来 Halo 版本不兼容则自动降级回 `?preview-theme=<shadowThemeName>`。
- **零重复工作台**：影子主题覆盖层刻意**不挂载 `ui-plugin/`**，避免 Halo 后台出现多个重复的主题工作台；同时支持按请求拦截返回对应 worktree 的 `ui-plugin/dist/` 构建产物。
- **自动镜像主题配置**：默认实时将主主题的 `ConfigMap` 镜像给所有 `MIRROR` 模式的影子主题，也支持单个 worktree 切换为 `ISOLATED`（独立配置）模式。
- **只读保护源码**：Worktree 目录以 `:ro` 只读挂载进容器，所有重写文件和软链接均生成在 `/root/.halo2/themes/wt-*` 下，移除或停用插件时绝不会修改或删除你的工作树源码。
- **Shadow DOM 悬浮切换胶囊**：前台右下角提供轻量切换栏（可在设置中关闭），使用 Shadow DOM 完全隔离样式，展示当前 worktree 与路由来源（`MAIN` / `HEADER` / `SUBDOMAIN` / `COOKIE`）。

---

## 实现原理

### 1. 为什么不直接共用同一个 `Theme` CR？
在 Halo `v2.28.0` 源码中：
- `ThemeContext` 位于核心 `application` 模块，且其 Lombok `@Builder` 构造器为 package-private，跨 PF4J ClassLoader 无法继承重写 `equals`/`hashCode`。
- `TemplateEngineManager` 的模板引擎 LRU 缓存键仅按 `(name, active)` 区分（未暴露给插件共享上下文）。
- `ThemeFinderImpl.getByName(name)` 直接查数据库中的 `Theme` CR 获取 `${theme.config}`。

因此若多个 worktree 强行共用同一个 `metadata.name`，模板缓存与主题配置必然互相覆盖。

### 2. 「轻量影子覆盖层 + 请求级动态路由」架构

```mermaid
flowchart LR
  Host["宿主机 Worktree 目录\n(/path/to/worktrees)"] -->|":ro 只读挂载"| Container["容器 /root/worktrees"]
  Container -->|"软链接 templates/i18n/screenshot"| Overlay["/root/.halo2/themes/wt-<base>-<slug>\n(不含 ui-plugin/)"]
  Overlay -->|"重写 theme.yaml / settings.yaml / annotations.yaml"| Shadow["影子 Theme CR\n(label: worktree.roozen.top/managed=true)"]
  BaseCM["主主题 ConfigMap"] -->|"ConfigMapMirrorReconciler\n(MIRROR 模式)"| ShadowCM["影子 ConfigMap"]
  Req["HTTP 请求"] --> Filter["WorktreeRoutingWebFilter"]
  Filter -->|"1. Header\n2. Subdomain\n3. Cookie"| Resolve["解析目标 Worktree"]
  Resolve -->|"静态资源 / ui-plugin/dist"| Direct["直读 Worktree 文件\nCache-Control: no-store"]
  Resolve -->|"HTML 页面 + ModelConst.NO_CACHE"| Ctx["ThemeContextBridge 反射注入\n(失败自动降级 ?preview-theme=)"]
  Ctx --> Render["Halo Thymeleaf 渲染"]
  Render --> Footer["WorktreeSwitcherFooterProcessor\n(Shadow DOM 悬浮胶囊)"]
```

关键模块说明：

| 模块 | 文件 | 职责 |
| --- | --- | --- |
| 自定义模型 | `extension/ThemeWorktree.java` | 保存登记的 worktree 元数据、来源（`AUTO_SCAN`/`MANUAL`）、配置模式（`MIRROR`/`ISOLATED`）与状态 |
| 路径安全 | `core/WorktreePathSecurity.java` | 扫描根目录白名单校验、目录穿越防御、DNS 安全 `slug` 与影子名生成 |
| 元数据解析 | `core/WorktreeMetadataParser.java` | 使用 SnakeYAML `SafeConstructor` 解析 `theme.yaml`、检测 `templates/` 与 `ui-plugin/dist/main.js`、读取分支（兼容 Windows `.git` pointer 优雅回退） |
| 覆盖层管理 | `core/WorktreeOverlayManager.java` | 在 `/root/.halo2/themes/wt-*` 创建软链接与重写清单（**严禁软链 `ui-plugin/`**），删除时非跟随删除（不碰源目录） |
| 配置镜像 | `core/ConfigMapMirrorService.java` + `ConfigMapMirrorReconciler.java` | 监听主主题 `ConfigMap` 变化并自动复制到 `MIRROR` 模式影子 `ConfigMap`（绝不共用主主题 `settingName`/`configMapName`，防止删除影子主题时误删主配置） |
| 内存索引 | `core/WorktreeRegistry.java` | 线程安全 `O(1)` 路由索引，避免每次 HTTP 请求查询数据库 |
| 干净 URL 桥接 | `core/ThemeContextBridge.java` | 启动时反射校验 `run.halo.app.theme.ThemeContext.builder()` 是否可用；不可用或运行时异常自动降级到 `?preview-theme=` |
| 安全策略 | `core/WorktreeHostPolicy.java` | `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 默认免登放行，非本地域名默认 Fail-Closed（可按需开启管理员远程预览或配置额外白名单） |
| 路由过滤器 | `web/WorktreeRoutingWebFilter.java` | 实现 `AdditionalWebFilter`，处理 `?__wt=` 302 切换、优先级解析、直出 `templates/assets` 与 `ui-plugin/dist`、`ModelConst.NO_CACHE` 及 `ThemeContext` 注入 |
| 前台胶囊 | `web/WorktreeSwitcherFooterProcessor.java` | 实现 `TemplateFooterProcessor`，通过 Shadow DOM 注入切换栏 |
| 管理端点 | `endpoint/WorktreeConsoleEndpoint.java` | 暴露 `console.api.worktree.roozen.top/v1alpha1` 管理 API |
| 生命周期 | `ThemeWorktreePlugin.java` + `WorktreeStartupLifecycle.java` | 在 `BasePlugin.start()` 注册 Scheme **之后**延迟触发恢复与自动扫描；`stop()` 时对称停止定时任务、清理所有临时影子主题并注销 Scheme |

---

## 配合 Docker Halo 容器配置

### 1. 挂载开发插件目录与 Worktree 根目录（`docker-compose.yml`）

```yaml
services:
  halo:
    image: halohub/halo-pro:2.28.2
    container_name: halo-dev
    volumes:
      - ./data:/root/.halo2
      # 插件开发目录（与 application.yml 的 fixed-plugin-path 对应）
      - ./dev-plugin:/root/plugin
      # 宿主机 Worktree 父目录，强烈建议以 :ro 只读挂载
      - /path/to/worktrees:/root/worktrees:ro
    ports:
      - "8090:8090"
      - "127.0.0.1:5005:5005"
    environment:
      JAVA_TOOL_OPTIONS: "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005"
    command:
      - --halo.external-url=http://localhost:8090/
      - --spring.thymeleaf.cache=false
```

> 说明：
> - 若你使用其他工具或自定义原生 `git worktree` 目录，只需把该父目录同样以 `:ro` 挂载进容器，并在插件设置的「容器内扫描根目录」中追加即可。
> - `--spring.thymeleaf.cache=false` 可确保模板修改保存后刷新浏览器立即生效。

### 2. 开启插件目录开发模式（`data/application.yml`）

```yaml
halo:
  plugin:
    runtime-mode: development
    lib-directories:
      - build/dev-libs
    fixed-plugin-path:
      - /root/plugin/plugin-theme-worktree
```

### 3. 编译插件与启动容器

在插件目录 `plugin-theme-worktree` 下执行：

```powershell
# 编译 Java、构建 Console UI、同步 META-INF/plugin-components.idx、运行单元测试并打包
.\gradlew.bat classes test build --no-daemon

# 如需仅检查 UI 类型
Set-Location ui
pnpm run type-check
```

首次新增挂载或修改 `fixed-plugin-path` 后，在 `halo-dev`（`docker-compose.yml` 所在目录）下重建容器：

```powershell
docker compose up -d
```

后续仅重新编译插件代码时，重启容器或重载插件即可：

```powershell
docker restart halo-dev
```

确认启动成功的日志特征：

```text
ThemeContextBridge initialized: clean URL reflection is available.
Plugin plugin-theme-worktree started with state STARTED.
Theme Worktree startup initialization completed.
```

---

## 配合 Orca 并行开发工作流

Orca 的工作树根目录可在设置中自定义（例如 `/path/to/worktrees/<repo>/<worktree>`，底层仍为标准 `git worktree`）。

### 1. 确保主仓库与运行目录分离
- 用 Orca 打开的是**主题 Git 源码仓库**（例如 `/path/to/theme-demo`），而不是 Halo 运行时目录 `/path/to/halo-dev/data/themes/theme-demo`。

### 2. 并行创建多个 Worktree
可通过 Orca 桌面端或 CLI 创建多个分支工作树：

```powershell
orca worktree create --repo path:/path/to/theme-demo --name feat-hero --branch feat/hero
orca worktree create --repo path:/path/to/theme-demo --name fix-header --branch fix/header
```

（若使用原生 Git，也可将工作树放到已挂载的根目录下，例如 `git worktree add /path/to/worktrees/theme-demo-exp -b exp/layout`。）

### 3. 在各 Worktree 内独立构建
每个 worktree 独立维护自己的模板与资源构建进程：

```powershell
# 在 theme-demo 主题 worktree 内监听并生成 templates/**
pnpm dev
# 或一次性完整构建（含 ui-plugin/dist）
pnpm build
```

### 4. 在 Halo 中扫描并并行预览
1. 打开 Halo 后台「外观 → Worktree」（`/console/theme-worktree`），点击 **「扫描根目录」**（若开启了 `autoScanOnStart`，重启容器时也会自动扫描）。
2. 为每个分支打开独立标签页：
   - 主分支：`http://localhost:8090/`
   - 分支 A：`http://feat-hero.localhost:8090/`
   - 分支 B：`http://fix-header.localhost:8090/`
3. 自动化脚本 / Agent 验收时可直接带请求头访问（无需切域名或 Cookie）：
   ```powershell
   curl.exe -H "X-Halo-Worktree: feat-hero" http://localhost:8090/
   ```
4. 分支合并、删除对应 worktree 目录后，再次点击 **「扫描根目录」→「清理失效」**，插件会自动移除对应的记录与 `/root/.halo2/themes/wt-*` 影子目录。

---

## 使用方式

### 1. 后台管理页面
入口：**Halo Console → 外观 → Worktree**（`/console/theme-worktree`，权限 `plugin:theme-worktree:manage`）。

支持操作：
- **扫描根目录**：发现所有含 `theme.yaml` 且主主题已安装的目录，自动创建/更新影子主题或将已删除目录标记为 `MISSING`。
- **手动登记**：指定允许根目录内的某个绝对路径，自定义 `slug`、显示名、配置模式与 `ui-plugin` 拦截开关。
- **子域名打开 / Cookie 切换**：一键打开对应 `<slug>.localhost` 标签页或在 `localhost` 当前域写入 Cookie 切换。
- **同步配置**：手动将主主题 `ConfigMap` 立即镜像至该 worktree。
- **重载**：重建覆盖层软链接与重写后的 `theme.yaml`/`settings.yaml`/`annotations.yaml` 并通知 Halo 重载（修改 `settings.yaml` 字段定义后使用）。
- **编辑 / 移除 / 清理失效**：移除操作仅清理记录与临时影子主题，绝不影响源码目录。

### 2. 插件设置（原生 Setting 表单）
在「插件 → Theme Worktree → 设置」中配置：

- **基础设置 (`basic`)**：
  - `enabled`：总开关（关闭后暂停所有前台拦截与悬浮胶囊）
  - `scanRoots`：容器内扫描根目录列表及 `maxDepth`（默认 `/root/worktrees`，深度 `2`）
  - `autoScanOnStart`：启动时自动扫描（默认开启）
  - `autoScanIntervalSeconds`：定时扫描间隔（秒，默认 `0` 关闭，最小有效值 `5`）
  - `autoCleanupMissing`：扫描时自动清理缺失目录记录与影子主题（默认关闭）
- **路由与体验 (`routing`)**：
  - `enableSubdomainRouting`：启用 `<slug>.localhost` 子域名路由
  - `enableCookieRouting`：启用 `?__wt=<slug>` Cookie 路由
  - `enableHeaderRouting`：启用 `X-Halo-Worktree` 请求头路由
  - `enableCleanUrlReflection`：启用 `ThemeContext` 反射干净 URL
  - `enableUiPluginRouting`：按请求拦截并返回 worktree 的 `ui-plugin/dist/`
  - `enableFrontendWidget`：显示前台 Shadow DOM 悬浮切换胶囊
- **安全边界 (`security`)**：
  - `allowLocalhostAnonymous`：允许 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 免登预览（默认开启）
  - `allowRemoteAdminPreview`：允许非本地域名下管理员预览（默认关闭，Fail-Closed）
  - `extraAllowedHosts`：额外允许的 Host 白名单（每行一个，支持 `*.` 前缀通配）

### 3. 前台切换入口与优先级

| 优先级 | 方式 | 示例 | 备注 |
| --- | --- | --- | --- |
| 1（最高） | 请求头 | `X-Halo-Worktree: feat-hero` | 适合脚本、curl、自动化验收 |
| 2 | 子域名 | `http://feat-hero.localhost:8090/` | 浏览器多标签页天然隔离，推荐 |
| 3 | Cookie | `http://localhost:8090/?__wt=feat-hero` | 302 写入 `HALO_WORKTREE` 并清除参数；`?__wt=__clear__` 回到主主题 |

### 4. 管理 REST API（`console.api.worktree.roozen.top/v1alpha1`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/worktrees` | 查询全部已登记 worktree、已安装主主题列表、`themesRoot` 及 `cleanUrlAvailable` |
| `POST` | `/worktrees/scan` | 扫描配置根目录并协调记录与影子主题 |
| `POST` | `/worktrees` | 手动登记单个 worktree（必须位于 `scanRoots` 内） |
| `PUT` | `/worktrees/{name}` | 更新 `slug` / 显示名 / 配置模式 / 开关 |
| `DELETE` | `/worktrees/{name}` | 删除记录并清理对应影子主题 |
| `POST` | `/worktrees/{name}/reload` | 重建覆盖层并请求 Halo 重载该影子主题 |
| `POST` | `/worktrees/{name}/sync-config` | 从主主题手动镜像最新 `ConfigMap` |
| `POST` | `/worktrees/cleanup` | 批量清理 `MISSING` / `INVALID` 记录及其影子主题 |
| `POST` | `/worktrees/sync-config-all` | 将主主题配置批量镜像至所有已启用且就绪的 Worktree |
| `POST` | `/worktrees/reload-all` | 批量重建所有已启用 Worktree 的覆盖层并请求 Halo 重载 |

---

## 安全、隐私与开源说明

- **开源协议**：[MIT License](LICENSE)
- **数据与联网披露**：本插件仅服务于本地开发与测试环境，**无任何遥测、统计上报或外部出站 HTTP 请求**；不读取或存储任何明文密钥。
- **权限与 Fail-Closed**：所有管理接口受 `plugin:theme-worktree:manage` 权限保护；前台路由默认仅对 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 生效，非本地域名默认拒绝。
- **CI/CD 与应用市场**：GitHub Actions 已接入 `halo-sigs/reusable-workflows@v4`（`ci.yaml` / `cd.yaml`）；正式上架 Halo 官方应用市场后，在 `cd.yaml` 中补齐 `HALO_PAT` 与 `app-id` 并关闭 `skip-appstore-release` 即可自动发布。

---

## 限制与常见问题

1. **修改 `settings.yaml` 新增/删除配置项后未生效**：模板与静态资源改动刷新即生效，但表单 schema 变更后需点击对应条目的「重载」。
2. **后台主题列表会出现 `[WT]` 影子主题**：这是实现零配置覆盖与独立模板缓存的必要载体，插件停用或移除记录时会自动清理；其覆盖层不含 `ui-plugin/`，因此不会在后台菜单产生重复工作台。
3. **模板引擎 LRU 缓存上限为 5**：Halo 内置 `TemplateEngineManager` 默认缓存 5 个模板引擎实例；同时高频切换超过 5 个 worktree 时会自动按 LRU 重建，日常开发无明显感知。
4. **Windows `.git` pointer 文件**：Windows 下创建的 `git worktree` 其 `.git` 文件可能包含 `gitdir: D:/...`，Linux 容器无法直接读取该路径；插件会自动回退为目录名作为分支展示，不影响扫描与路由。
5. **非本地域名不触发路由**：出于安全考虑，默认仅对 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 生效。如需局域网真机测试，请在「安全边界 → 额外允许的 Host 白名单」中显式添加测试 IP 或域名。
6. **主题 `ui-plugin` 验证**：影子主题不挂载 `ui-plugin/`，当在 `<slug>.localhost:8090` 下访问 `/themes/<主主题>/ui-plugin/assets/**` 且该 worktree 存在 `ui-plugin/dist/` 时，过滤器会直接返回该 worktree 的构建产物（否则回退主主题）。
