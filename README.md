# Theme Worktree (`plugin-theme-worktree`)

在**单个 Halo 开发实例**内，通过多个 Git Worktree **并行预览与调试任意 Halo 主题**的开发辅助插件（兼容 Orca 与原生 `git worktree`）。

> **目标 Halo 版本**：`>= 2.28.0`（已在 `halohub/halo-pro:2.28.2` 实测通过）
> **仅限开发/测试环境使用**：请勿直接部署到生产站点。

---

## 核心特性

- **通用任意 Halo 主题**：不硬编码任何主题名，根据工作树内 `theme.yaml` 的 `metadata.name` 自动归属对应主主题。
- **并行多分支同时预览**：配合 `<slug>.localhost:8090` 子域名，在同一浏览器的多个标签页同时对比不同分支，互不串页、不污染缓存。
- **三种路由方式（按优先级）**：
  1. 请求头 `X-Halo-Worktree: <slug>`（适合脚本 / Agent / curl 自动化验收）
  2. 子域名 `http://<slug>.localhost:8090/`（多标签页真并行）
  3. Cookie 切换 `http://localhost:8090/?__wt=<slug>`（写入 `HALO_WORKTREE` Cookie 后 `302` 清除参数；`?__wt=__clear__` 返回主主题）
- **无 `?preview-theme=` 干净 URL**：通过反射调用 `ThemeContext.builder()` 保持站内链接干净，点击跳转不丢状态；若未来 Halo 版本不兼容则自动降级回 `?preview-theme=<shadowThemeName>`。
- **零重复后台工作台**：影子主题覆盖层刻意**不挂载 `ui-plugin/`**，避免 Halo 后台出现多个重复的主题工作台；同时支持按请求拦截返回对应 worktree 的 `ui-plugin/dist/` 构建产物。
- **自动镜像主题配置**：默认实时将主主题的 `ConfigMap` 镜像给所有 `MIRROR` 模式的影子主题，也支持单个 worktree 切换为 `ISOLATED`（独立配置）模式。
- **只读保护源码**：Worktree 目录建议以 `:ro` 只读挂载，所有重写文件和软链接均生成在 Halo 工作目录的 `themes/wt-*` 下，停用或移除插件绝不会修改或删除你的工作树源码。
- **内置 AI Agent Skill 与持久化 CLI**：附带零依赖 `scripts/worktree.mjs`（支持类似 `halo-cli` 的 `auth login` 持久化登录），让 AI Agent 无需打开后台页面即可扫描、反查预览链接、重载与同步配置。
- **Shadow DOM 悬浮切换胶囊**：前台右下角提供轻量切换栏（可在设置中关闭），使用 Shadow DOM 完全隔离样式，展示当前 worktree 与路由来源（`MAIN` / `HEADER` / `SUBDOMAIN` / `COOKIE`）。

---

## 一键接入：给 AI Agent 的配置提示词

如果你正在使用 Claude Code、Codex、Cursor 或 Antigravity 等 AI 编码工具开发 Halo 主题，直接把下面这段提示词复制发给你的 Agent（在你的**主题仓库根目录**中打开对话），它会引导你完成整个 Worktree + Orca 开发工作流适配：

```markdown
请帮我为当前 Halo 主题仓库接入 `plugin-theme-worktree` 多 Worktree（含 Orca / 原生 `git worktree`）并行开发与验收工作流，参考仓库：https://github.com/Roozenlz/plugin-theme-worktree

请按以下步骤逐项检查并完成配置（需要我操作的步骤请给出明确命令或界面入口并等待我确认）：
1. **检查当前主题结构**：读取 `theme.yaml`、`.gitignore`、`package.json`（及可选的 `ui-plugin/`），确认：
   - 主主题名 `<baseThemeName>`（`metadata.name`）
   - 属于「构建型主题」（如 `theme-vite-starter` / `theme-astro-starter`，`templates/` 被忽略）还是「直写型主题」（如 `theme-starter`，`templates/` 受 Git 跟踪）
   - 本地构建命令（如 `pnpm install && pnpm build` / `pnpm dev`）
2. **核对我的本地 Halo 运行环境**：向我确认 Halo 访问地址（默认 `http://localhost:8090`）、运行方式（Docker / Docker Compose 还是宿主机直接运行 JAR/源码）、是否已关闭 Thymeleaf 缓存（`SPRING_THYMELEAF_CACHE=false` / `spring.thymeleaf.cache: false`），以及我存放 Orca 或原生 `git worktree` 的宿主机父目录路径。
   - 若使用 Docker，帮我补充只读挂载 `-v <宿主机 worktree 父目录>:/root/worktrees:ro`。
   - 若宿主机直接运行 Halo，提醒我在插件设置的「扫描根目录」中填写该宿主机路径。
3. **确认插件安装**：检查 Halo 实例是否已安装并启用 `plugin-theme-worktree`（`>= 2.28.0`）；若未安装，引导我从 Halo 应用市场搜索 `Theme Worktree` 安装（或从 GitHub Releases 下载 JAR 上传）。
4. **安装内置 Skill 与 CLI**：从 https://github.com/Roozenlz/plugin-theme-worktree 将 `skills/halo-theme-worktree/`（含 `SKILL.md` 与 `scripts/worktree.mjs`）完整复制到本主题的 `.agents/skills/halo-theme-worktree/`（如我使用其他技能目录，同步告知或复制）。
5. **完成一次持久化 CLI 登录**：引导我在 Halo 控制台创建一个具备 `plugin:theme-worktree:manage` 权限的个人令牌（PAT），然后执行：
   `echo "<PAT>" | node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth login --url <Halo地址> --token-stdin`
   并用 `node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth current --verify --json` 确认连通（切勿把令牌写入仓库或输出到日志）。
6. **写入项目 Agent 规则**：在本主题 `AGENTS.md`（如有 `CLAUDE.md` 保持 `@AGENTS.md` 引用）中加入简短上下文指针，要求后续在独立 worktree（`.git` 为文件）中工作的 Agent 先加载 `halo-theme-worktree` Skill，按其使用 `scripts/worktree.mjs` 完成构建登记（需要时）、获取 `http://<slug>.localhost:<port>/` 预览链接验收、以及在修改 `settings.yaml` / `theme.yaml` 后执行 `reload`。
7. **自检汇总**：输出本次新增/修改的文件、推荐的 Orca / `git worktree` 创建命令以及后续常用的一行验收命令。
```

---

## 安装插件（面向主题开发者）

### 方式一：从 Halo 应用市场安装（推荐）
1. 进入 Halo 控制台 → **应用市场**，搜索 **`Theme Worktree`**。
2. 点击安装并启用（要求 Halo `>= 2.28.0`）。

### 方式二：从 GitHub Releases 手动安装
1. 前往本仓库 [Releases](https://github.com/Roozenlz/plugin-theme-worktree/releases) 下载最新 `plugin-theme-worktree-*.jar`。
2. 进入 Halo 控制台 → **插件** → **安装** → 上传该 `.jar` 并启用。

> 若你想修改本插件源码或自行编译打包，请跳至文末「[参与插件开发与从源码构建](#参与插件开发与从源码构建)」。

---

## 配置本地 Halo 主题开发环境

参考 Halo 官方文档 [主题开发 · 准备工作](https://docs.halo.run/developer-guide/theme/prepare)，本地主题开发通常有两种 Halo 运行方式和两种主题目录结构。

### 前置条件
- 你的**主主题**已正常安装或挂载在 Halo 工作目录的 `themes/<theme-name>/` 下（且 `theme.yaml` 的 `metadata.name` 与目录名一致）。
- 已关闭 Thymeleaf 缓存，确保模板修改刷新即生效。

### 环境 A：Docker / Docker Compose 运行 Halo（推荐）

只需在你原本的 Halo 开发容器上**额外增加一条只读挂载**（将你存放 Orca 或原生 `git worktree` 的父目录挂载到容器 `/root/worktrees`）：

```bash
docker run -it -d \
  --name halo \
  -p 8090:8090 \
  -e SPRING_THYMELEAF_CACHE=false \
  -v ~/.halo2:/root/.halo2 \
  -v /path/to/worktrees:/root/worktrees:ro \
  halohub/halo:2.28
```

若使用 `docker-compose.yml`：

```yaml
services:
  halo:
    image: halohub/halo:2.28
    container_name: halo
    ports:
      - "8090:8090"
    environment:
      - SPRING_THYMELEAF_CACHE=false
    volumes:
      - ~/.halo2:/root/.halo2
      # 若主题源码不在 ~/.halo2/themes/ 内，可单独挂载主主题
      # - /path/to/my-theme:/root/.halo2/themes/my-theme
      # 额外挂载：宿主机 Worktree 父目录（强烈建议 :ro 只读）
      - /path/to/worktrees:/root/worktrees:ro
```

> 说明：
> - 挂载路径默认为 `/root/worktrees`，与插件默认 `scanRoots` 一致（默认 `maxDepth: 2`）。
> - 如果你有多个 worktree 根目录（例如同时用 Orca 目录和自定义目录），可追加多个 `-v /path/to/other:/root/other-worktrees:ro`，并在插件设置的「扫描根目录」中补充对应容器路径。

### 环境 B：宿主机直接运行 Halo（源码 / JAR）

1. 在 Halo 配置文件（`application.yaml`）中确保已关闭缓存：
   ```yaml
   spring:
     thymeleaf:
       cache: false
   ```
2. 无需 Docker 挂载；直接进入 Halo 控制台「**插件 → Theme Worktree → 设置 → 基础设置 → 扫描根目录**」，将默认 `/root/worktrees` 改为你宿主机上存放 worktree 的真实绝对路径（例如 `/home/user/worktrees` 或 `~/orca-worktrees`）。
3. **Windows 原生运行提示**：在 Windows 宿主机直接运行 Halo JAR 时，创建符号链接需要开启「开发者模式」或使用管理员终端；推荐优先使用 Docker 运行 Halo，可彻底避免跨平台软链接权限问题。

### 适配不同主题项目结构（对齐官方模板）

| 主题类型 | 官方代表模板 | `templates/` 状态 | 新建 Worktree 后操作 |
| --- | --- | --- | --- |
| **构建型主题** | `halo-dev/theme-vite-starter`、`halo-sigs/theme-astro-starter`、Vite/Tailwind 主题 | 通常在 `.gitignore` 中，新 worktree 初始缺失 | 先在 worktree 内执行安装与构建（如 `pnpm install && pnpm build` 或 `pnpm dev`）生成 `templates/`（及按需 `ui-plugin/dist/`），再扫描 |
| **直写型主题** | `halo-dev/theme-starter` | 直接受 Git 跟踪，开箱即有 | 无需构建，直接扫描即可就绪（`READY`） |

---

## 并行开发工作流（Orca / 原生 `git worktree`）

### 1. 创建多个并行 Worktree
默认扫描深度 `maxDepth: 2`，同时兼容两种常见目录布局：
- **Orca**（`<worktrees>/<repo>/<worktree>`，2 层目录）：
  ```bash
  orca worktree create --repo path:/path/to/my-theme --name feat-hero --branch feat/hero
  orca worktree create --repo path:/path/to/my-theme --name fix-header --branch fix/header
  ```
- **原生 Git**（`<worktrees>/<worktree>`，1 层目录）：
  ```bash
  git worktree add /path/to/worktrees/my-theme-feat-hero -b feat/hero
  git worktree add /path/to/worktrees/my-theme-fix-header -b fix/header
  ```

> 建议让 Orca / Git 管理你的**主题 Git 源码仓库**；若主仓库本身就在 `~/.halo2/themes/<theme-name>`，请确保主仓库目录与 `/path/to/worktrees` 分离（不要把 worktree 父目录套在 `themes/` 里面）。

### 2. 在 Worktree 内准备模板（仅构建型主题需要）
每个构建型 worktree 独立维护自己的 `templates/` 构建产出：

```bash
cd /path/to/worktrees/my-theme/feat-hero
pnpm install && pnpm dev    # 或 pnpm build（含 ui-plugin/dist）
```

### 3. 扫描并并行预览
1. 在 Halo 后台「**外观 → Worktree**」（`/console/theme-worktree`）点击 **「扫描根目录」**（或使用下方 CLI `worktree.mjs scan --json`）。
2. 为每个分支打开独立浏览器标签页，互不干扰：
   - 主分支：`http://localhost:8090/`
   - 分支 A：`http://feat-hero.localhost:8090/`
   - 分支 B：`http://fix-header.localhost:8090/`
3. 脚本 / curl 验收可直接附加请求头（无需切域名或 Cookie）：
   ```bash
   curl -H "X-Halo-Worktree: feat-hero" http://localhost:8090/
   ```

### 4. 合并后清理
删除对应的 worktree 目录后，在后台点击 **「扫描根目录」→「清理失效」**（或运行 `worktree.mjs cleanup --json`），插件会自动移除过期记录及 `themes/wt-*` 影子目录。

---

## 配合 AI Agent 使用（内置 Skill 与轻量 CLI）

本仓库内置通用的 Agent Skill [skills/halo-theme-worktree/SKILL.md](skills/halo-theme-worktree/SKILL.md) 及零依赖 Node.js (`>= 18`) CLI 脚本 [skills/halo-theme-worktree/scripts/worktree.mjs](skills/halo-theme-worktree/scripts/worktree.mjs)。

### 集成到任意主题仓库（两步）
1. 将本仓库 `skills/halo-theme-worktree/` 整个目录复制到目标主题的 `.agents/skills/halo-theme-worktree/`（或你所用 Agent 的技能目录）。
2. 在目标主题的 `AGENTS.md` 中添加一条上下文指针：
   ```markdown
   - **Worktree 并行开发**：若当前目录为独立 worktree（`.git` 为文件），先加载 `halo-theme-worktree` Skill，使用 `scripts/worktree.mjs` 完成登记、获取子域名预览链接与插件重载。
   ```

### 一次登录，持久使用（无需每次配环境变量）
CLI 采用与 `halo-cli` 类似的持久化 profile 机制，默认保存在本机用户配置目录（Linux/macOS `~/.config/halo-theme-worktree/config.json`，Windows `%APPDATA%\halo-theme-worktree\config.json`，文件权限 `0600`；也可通过 `HALO_WORKTREE_CONFIG` 自定义路径），同时支持环境变量（`HALO_TOKEN` / `HALO_COOKIE` / `HALO_USERNAME`+`HALO_PASSWORD`）临时覆盖：

```bash
# 推荐：使用 --token-stdin 登录并在线验证（不留痕于命令历史）
echo "<YOUR_PAT>" | node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth login --url http://localhost:8090 --token-stdin

# 也支持交互式输入（自动隐藏回显）或多实例 profile
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth login --profile dev --url http://localhost:8090
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth current --verify --json
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth profile list
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth profile use dev
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs auth logout
```

### 日常 Worktree 命令

```bash
# 识别当前目录对应的 worktree、phase 与预览 URL
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs current --json

# 扫描根目录并返回当前目录最新状态
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs scan --json

# 重载当前 worktree（修改 settings.yaml / theme.yaml / annotations.yaml 后）
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs reload --json

# 立即镜像主主题配置 / 切换为独立配置模式
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs sync --json
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs mode isolated --json

# 列出全部已登记 worktree / 清理失效记录
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs list --json
node .agents/skills/halo-theme-worktree/scripts/worktree.mjs cleanup --json
```

---

## 后台管理、设置与 API

### 1. 后台管理页面
入口：**Halo Console → 外观 → Worktree**（`/console/theme-worktree`，权限 `plugin:theme-worktree:manage`）。

支持操作：扫描根目录、手动登记、子域名打开 / Cookie 切换、同步配置、重载（重建覆盖层软链接与重写 YAML 并通知 Halo 重载）、编辑 / 启停 / 移除 / 清理失效、批量「全部同步」「全部重载」。

### 2. 插件设置（原生 Setting 表单）
在「**插件 → Theme Worktree → 设置**」中配置：

- **基础设置 (`basic`)**：
  - `enabled`：总开关（关闭后暂停所有前台拦截与悬浮胶囊）
  - `scanRoots`：扫描根目录列表及 `maxDepth`（默认 `/root/worktrees`，深度 `2`）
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
| 3 | Cookie | `http://localhost:8090/?__wt=feat-hero` | `302` 写入 `HALO_WORKTREE` 并清除参数；`?__wt=__clear__` 回到主主题 |

### 4. 管理 REST API（`console.api.worktree.roozen.top/v1alpha1`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/worktrees` | 查询全部已登记 worktree、已安装主主题列表、`themesRoot` 及 `cleanUrlAvailable` |
| `GET` | `/worktrees/browse` | 浏览 `scanRoots` 允许范围内的子目录并识别有效主题（供手动登记弹窗使用） |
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

## 实现原理

### 为什么不直接共用同一个 `Theme` CR？
在 Halo `v2.28.0` 源码中：
- `ThemeContext` 位于核心 `application` 模块，且其 Lombok `@Builder` 构造器为 package-private，跨 PF4J ClassLoader 无法继承重写 `equals`/`hashCode`。
- `TemplateEngineManager` 的模板引擎 LRU 缓存键仅按 `(name, active)` 区分（未暴露给插件共享上下文）。
- `ThemeFinderImpl.getByName(name)` 直接查数据库中的 `Theme` CR 获取 `${theme.config}`。

因此多个 worktree 若共用同一个 `metadata.name`，模板缓存与主题配置必然互相覆盖。本插件采用 **「轻量影子覆盖层 + 请求级动态路由」** 架构：

```mermaid
flowchart LR
  Host["宿主机 Worktree 目录\n(/path/to/worktrees)"] -->|":ro 只读挂载"| Container["Halo 可读路径\n(/root/worktrees 或宿主机路径)"]
  Container -->|"软链接 templates/i18n/screenshot"| Overlay["<halo-work-dir>/themes/wt-<base>-<slug>\n(不含 ui-plugin/)"]
  Overlay -->|"重写 theme.yaml / settings.yaml / annotations.yaml"| Shadow["影子 Theme CR\n(label: worktree.roozen.top/managed=true)"]
  BaseCM["主主题 ConfigMap"] -->|"ConfigMapMirrorReconciler\n(MIRROR 模式)"| ShadowCM["影子 ConfigMap"]
  Req["HTTP 请求"] --> Filter["WorktreeRoutingWebFilter"]
  Filter -->|"1. Header\n2. Subdomain\n3. Cookie"| Resolve["解析目标 Worktree"]
  Resolve -->|"静态资源 / ui-plugin/dist"| Direct["直读 Worktree 文件\nCache-Control: no-store"]
  Resolve -->|"HTML 页面 + ModelConst.NO_CACHE"| Ctx["ThemeContextBridge 反射注入\n(失败自动降级 ?preview-theme=)"]
  Ctx --> Render["Halo Thymeleaf 渲染"]
  Render --> Footer["WorktreeSwitcherFooterProcessor\n(Shadow DOM 悬浮胶囊)"]
```

| 模块 | 文件 | 职责 |
| --- | --- | --- |
| 自定义模型 | `extension/ThemeWorktree.java` | 保存登记的 worktree 元数据、来源（`AUTO_SCAN`/`MANUAL`）、配置模式（`MIRROR`/`ISOLATED`）与状态 |
| 路径安全 | `core/WorktreePathSecurity.java` | 扫描根目录白名单校验、目录穿越防御、DNS 安全 `slug` 与影子名生成 |
| 元数据解析 | `core/WorktreeMetadataParser.java` | SnakeYAML `SafeConstructor` 解析 `theme.yaml`、检测 `templates/` 与 `ui-plugin/dist/main.js`、读取分支 |
| 覆盖层管理 | `core/WorktreeOverlayManager.java` | 创建软链接与重写清单（**严禁软链 `ui-plugin/`**），非跟随删除（不碰源目录） |
| 配置镜像 | `core/ConfigMapMirrorService.java` + `ConfigMapMirrorReconciler.java` | 监听主主题 `ConfigMap` 变化并单向复制到 `MIRROR` 模式影子 `ConfigMap` |
| 内存索引 | `core/WorktreeRegistry.java` | 线程安全 `O(1)` 路由索引，避免每次 HTTP 请求查询数据库 |
| 干净 URL 桥接 | `core/ThemeContextBridge.java` | 启动时反射校验 `ThemeContext.builder()`；不可用或异常时自动降级到 `?preview-theme=` |
| 安全策略 | `core/WorktreeHostPolicy.java` | 本机 loopback 默认放行，非本地域名默认 Fail-Closed |
| 路由过滤器 | `web/WorktreeRoutingWebFilter.java` | `?__wt=` `302` 切换、优先级解析、直出资源与 `ui-plugin/dist`、`ModelConst.NO_CACHE` 及 `ThemeContext` 注入 |
| 前台胶囊 | `web/WorktreeSwitcherFooterProcessor.java` | 通过 Shadow DOM 注入切换栏 |
| 管理端点 | `endpoint/WorktreeConsoleEndpoint.java` | 暴露 `console.api.worktree.roozen.top/v1alpha1` 管理 API |
| 生命周期 | `ThemeWorktreePlugin.java` + `WorktreeStartupLifecycle.java` | `start()` 注册 Scheme 后延迟触发恢复与自动扫描；`stop()` 对称清理临时影子主题 |

---

## 限制与常见问题

1. **构建型主题扫描不到或状态非 `READY`**：多数现代主题（如 `theme-vite-starter`、`theme-astro-starter`）把 `templates/` 放在 `.gitignore` 中，新建 worktree 需先构建产出 `templates/` 后再扫描或重载。
2. **修改 `settings.yaml` 新增/删除配置项后未生效**：模板与静态资源改动刷新即生效，但表单 schema 变更后需点击对应条目的「重载」或运行 `worktree.mjs reload`。
3. **后台主题列表会出现 `[WT]` 影子主题**：这是实现零配置覆盖与独立模板缓存的必要载体，插件停用或移除记录时会自动清理；其覆盖层不含 `ui-plugin/`，不会产生重复工作台。
4. **模板引擎 LRU 缓存上限为 5**：Halo 内置 `TemplateEngineManager` 默认缓存 5 个模板引擎实例；同时高频切换超过 5 个 worktree 时会自动按 LRU 重建。
5. **Windows `.git` pointer 文件**：Windows 下创建的 `git worktree` 其 `.git` 文件可能包含宿主机盘符路径，Linux 容器无法直接读取该路径；插件会自动回退为目录名作为分支展示，不影响扫描与路由。
6. **非本地域名不触发路由**：默认仅对 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 生效。如需局域网真机测试，请在「安全边界 → 额外允许的 Host 白名单」中显式添加。
7. **主题 `ui-plugin` 验证**：影子主题不挂载 `ui-plugin/`，在 `<slug>.localhost:8090/console/` 下访问 `/themes/<主主题>/ui-plugin/assets/**` 且该 worktree 存在 `ui-plugin/dist/` 时，过滤器会直出该 worktree 的构建产物（否则回退主主题）。

---

## 参与插件开发与从源码构建

本节仅面向需要修改本插件源码的贡献者（普通主题开发者请直接从应用市场或 Releases 安装）。

### 1. 构建与单测

```bash
# 编译 Java、构建 Console UI、同步 META-INF/plugin-components.idx、运行单元测试并打包
./gradlew classes test build --no-daemon

# 仅检查 Console UI 类型
cd ui && pnpm run type-check
```

### 2. 挂载本地插件开发目录

在 `docker-compose.yml` 中增加插件开发目录挂载（可选开放 JDWP 端口 `5005`）：

```yaml
    volumes:
      - ./data:/root/.halo2
      - ./dev-plugin:/root/plugin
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

在 `data/application.yml` 中开启开发模式加载：

```yaml
halo:
  plugin:
    runtime-mode: development
    lib-directories:
      - build/dev-libs
    fixed-plugin-path:
      - /root/plugin/plugin-theme-worktree
```

首次新增挂载后重建容器，后续重编插件只需重启容器：

```bash
docker compose up -d
# 后续重启生效
docker restart halo-dev
```

启动成功日志特征：

```text
ThemeContextBridge initialized: clean URL reflection is available.
Plugin plugin-theme-worktree started with state STARTED.
Theme Worktree startup initialization completed.
```

---

## 安全、隐私与开源说明

- **开源协议**：[MIT License](LICENSE)
- **数据与联网披露**：本插件仅服务于本地开发与测试环境，**无任何遥测、统计上报或外部出站 HTTP 请求**；不读取或存储任何明文密钥。
- **权限与 Fail-Closed**：所有管理接口受 `plugin:theme-worktree:manage` 权限保护；前台路由默认仅对 `localhost` / `*.localhost` / `127.0.0.1` / `[::1]` 生效，非本地域名默认拒绝。
- **CI/CD 与应用市场**：GitHub Actions 已接入 `halo-sigs/reusable-workflows@v4`（`ci.yaml` / `cd.yaml`）；正式上架 Halo 官方应用市场后，在 `cd.yaml` 中补齐 `HALO_PAT` 与 `app-id` 并关闭 `skip-appstore-release` 即可自动发布。
