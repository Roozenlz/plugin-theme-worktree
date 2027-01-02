<script lang="ts" setup>
import {
  Dialog,
  Toast,
  VButton,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VLoading,
  VPageHeader,
  VPageShell,
  VSpace,
  VStatusDot,
} from "@halo-dev/components";
import { computed, onMounted, ref } from "vue";
import logoUrl from "@/assets/logo.svg";
import IconAlertTriangle from "~icons/tabler/alert-triangle";
import IconCheck from "~icons/tabler/check";
import IconChevronDown from "~icons/tabler/chevron-down";
import IconCopy from "~icons/tabler/copy";
import IconExternalLink from "~icons/tabler/external-link";
import IconFolder from "~icons/tabler/folder";
import IconGitBranch from "~icons/tabler/git-branch";
import IconLayoutGrid from "~icons/tabler/layout-grid";
import IconList from "~icons/tabler/list";
import IconPencil from "~icons/tabler/pencil";
import IconPlus from "~icons/tabler/plus";
import IconRefresh from "~icons/tabler/refresh";
import IconSearch from "~icons/tabler/search";
import IconSettings from "~icons/tabler/settings";
import IconStack2 from "~icons/tabler/stack-2";
import IconTerminal2 from "~icons/tabler/terminal-2";
import IconTrash from "~icons/tabler/trash";
import IconX from "~icons/tabler/x";
import {
  worktreeApi,
  type RoutingSummary,
  type ScanRootConfig,
  type ThemeWorktree,
} from "@/api/worktree";
import WorktreeFormModal from "@/components/WorktreeFormModal.vue";

const loading = ref(false);
const scanning = ref(false);
const items = ref<ThemeWorktree[]>([]);
const baseThemes = ref<string[]>([]);
const themesRoot = ref("");
const cleanUrlAvailable = ref(false);
const pluginEnabled = ref(true);
const scanRoots = ref<ScanRootConfig[]>([]);
const routing = ref<RoutingSummary | null>(null);

const searchQuery = ref("");
const baseThemeFilter = ref("ALL");
const statusFilter = ref<"ALL" | "READY" | "ISOLATED" | "ISSUE">("ALL");
const viewMode = ref<"grid" | "table">("grid");

const togglingName = ref<string | null>(null);
const busyActionName = ref<string | null>(null);
const batchSyncing = ref(false);
const batchReloading = ref(false);
const modalVisible = ref(false);
const editingItem = ref<ThemeWorktree | null>(null);

const totalCount = computed(() => items.value.length);
const readyCount = computed(
  () => items.value.filter((i) => i.status?.phase === "READY" && i.spec.enabled !== false).length
);
const isolatedCount = computed(() => items.value.filter((i) => i.spec.configMode === "ISOLATED").length);
const issueCount = computed(
  () =>
    items.value.filter(
      (i) =>
        i.spec.enabled === false ||
        i.status?.phase === "MISSING" ||
        i.status?.phase === "INVALID" ||
        i.status?.phase === "ERROR"
    ).length
);
const missingCount = computed(
  () => items.value.filter((i) => i.status?.phase === "MISSING" || i.status?.phase === "INVALID").length
);

const scanRootsText = computed(() => {
  if (!scanRoots.value.length) return "/root/worktrees";
  return scanRoots.value.map((r) => r.path).join(", ");
});

const MAX_VISIBLE_THEME_PILLS = 6;

const themeCounts = computed(() => {
  const counts = new Map<string, number>();
  for (const item of items.value) {
    const name = item.spec.baseThemeName;
    if (!name) continue;
    counts.set(name, (counts.get(name) || 0) + 1);
  }
  return counts;
});

const activeThemeOptions = computed(() =>
  Array.from(themeCounts.value.entries())
    .map(([name, count]) => ({ name, count }))
    .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name))
);

const visibleThemePills = computed(() => {
  const pills = activeThemeOptions.value.slice(0, MAX_VISIBLE_THEME_PILLS);
  const selected = baseThemeFilter.value;
  if (selected !== "ALL" && !pills.some((p) => p.name === selected)) {
    pills.push({ name: selected, count: themeCounts.value.get(selected) || 0 });
  }
  return pills;
});

const overflowActiveThemes = computed(() => {
  const shown = new Set(visibleThemePills.value.map((p) => p.name));
  return activeThemeOptions.value.filter((opt) => !shown.has(opt.name));
});

const idleThemes = computed(() => {
  const shown = new Set(visibleThemePills.value.map((p) => p.name));
  return baseThemes.value
    .filter((name) => !themeCounts.value.has(name) && !shown.has(name))
    .sort((a, b) => a.localeCompare(b));
});

const overflowCount = computed(() => overflowActiveThemes.value.length + idleThemes.value.length);

const hasActiveFilters = computed(
  () =>
    Boolean(searchQuery.value.trim()) ||
    baseThemeFilter.value !== "ALL" ||
    statusFilter.value !== "ALL"
);

function toggleThemeFilter(themeName: string) {
  baseThemeFilter.value = baseThemeFilter.value === themeName ? "ALL" : themeName;
}

function selectThemeFilter(themeName: string) {
  baseThemeFilter.value = themeName;
}

function reconcileThemeFilter() {
  if (baseThemeFilter.value === "ALL") return;
  const hasItem = themeCounts.value.has(baseThemeFilter.value);
  const isInstalled = baseThemes.value.includes(baseThemeFilter.value);
  if (!hasItem && !isInstalled) {
    baseThemeFilter.value = "ALL";
  }
}

const filteredItems = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  return items.value.filter((item) => {
    if (baseThemeFilter.value !== "ALL" && item.spec.baseThemeName !== baseThemeFilter.value) {
      return false;
    }
    if (statusFilter.value === "READY") {
      if (!(item.status?.phase === "READY" && item.spec.enabled !== false)) return false;
    } else if (statusFilter.value === "ISOLATED") {
      if (item.spec.configMode !== "ISOLATED") return false;
    } else if (statusFilter.value === "ISSUE") {
      const isIssue =
        item.spec.enabled === false ||
        item.status?.phase === "MISSING" ||
        item.status?.phase === "INVALID" ||
        item.status?.phase === "ERROR";
      if (!isIssue) return false;
    }
    if (!q) return true;
    const haystack = [
      item.spec.slug,
      item.spec.displayName,
      item.spec.branch,
      item.spec.worktreePath,
      item.spec.baseThemeName,
      item.status?.shadowThemeName,
    ]
      .filter(Boolean)
      .join(" ")
      .toLowerCase();
    return haystack.includes(q);
  });
});

function errMessage(err: unknown, fallback: string): string {
  return (
    (err as { response?: { data?: { message?: string } } })?.response?.data?.message || fallback
  );
}

async function fetchList(silent = false) {
  if (!silent) loading.value = true;
  try {
    const { data } = await worktreeApi.list();
    items.value = data.items || [];
    baseThemes.value = data.baseThemes || [];
    themesRoot.value = data.themesRoot || "";
    cleanUrlAvailable.value = Boolean(data.cleanUrlAvailable);
    pluginEnabled.value = data.pluginEnabled !== false;
    scanRoots.value = data.scanRoots || [];
    routing.value = data.routing || null;
    reconcileThemeFilter();
  } catch (err) {
    Toast.error(errMessage(err, "加载 Worktree 列表失败"));
  } finally {
    if (!silent) loading.value = false;
  }
}

async function handleScan() {
  if (scanning.value) return;
  scanning.value = true;
  try {
    const { data } = await worktreeApi.scan();
    const summary = `扫描完成：发现 ${data.discovered}，新增 ${data.created}，更新 ${data.updated}，缺失 ${data.markedMissing}`;
    if (data.errors && data.errors.length > 0) {
      Toast.warning(`${summary}（${data.errors.length} 个错误）`);
    } else {
      Toast.success(summary);
    }
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "扫描失败，请查看 Halo 后端日志"));
  } finally {
    scanning.value = false;
  }
}

function openSettings() {
  window.open("/console/plugins/plugin-theme-worktree?tab=basic", "_self");
}

function handleOpenAdd() {
  editingItem.value = null;
  modalVisible.value = true;
}

function handleOpenEdit(item: ThemeWorktree) {
  editingItem.value = item;
  modalVisible.value = true;
}

function getSubdomainUrl(slug: string) {
  const port = window.location.port ? `:${window.location.port}` : "";
  return `${window.location.protocol}//${slug}.localhost${port}/`;
}

function getCookieSwitchUrl(slug: string) {
  const port = window.location.port ? `:${window.location.port}` : "";
  return `${window.location.protocol}//localhost${port}/?__wt=${encodeURIComponent(slug)}`;
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text);
    Toast.success(`已复制${label}`);
  } catch {
    Toast.warning("浏览器阻止了剪贴板访问，请手动复制");
  }
}

async function handleToggleEnabled(item: ThemeWorktree) {
  const nextEnabled = item.spec.enabled === false;
  togglingName.value = item.metadata.name;
  try {
    await worktreeApi.update(item.metadata.name, {
      configMode: item.spec.configMode || "MIRROR",
      enabled: nextEnabled,
      uiPluginOverride: item.spec.uiPluginOverride !== false,
    });
    Toast.success(nextEnabled ? `已启用 ${item.spec.slug}` : `已禁用 ${item.spec.slug} 并清理影子主题`);
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "切换状态失败"));
  } finally {
    togglingName.value = null;
  }
}

async function handleToggleConfigMode(item: ThemeWorktree) {
  const nextMode = item.spec.configMode === "ISOLATED" ? "MIRROR" : "ISOLATED";
  busyActionName.value = item.metadata.name;
  try {
    await worktreeApi.update(item.metadata.name, {
      configMode: nextMode,
      enabled: item.spec.enabled !== false,
      uiPluginOverride: item.spec.uiPluginOverride !== false,
    });
    Toast.success(
      nextMode === "MIRROR"
        ? `${item.spec.slug} 已切换为 MIRROR（跟随主主题配置）`
        : `${item.spec.slug} 已切换为 ISOLATED（独立配置）`
    );
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "切换配置模式失败"));
  } finally {
    busyActionName.value = null;
  }
}

async function handleReload(item: ThemeWorktree) {
  busyActionName.value = item.metadata.name;
  try {
    await worktreeApi.reload(item.metadata.name);
    Toast.success(`已重载 ${item.spec.slug}`);
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "重载失败"));
  } finally {
    busyActionName.value = null;
  }
}

async function handleSyncConfig(item: ThemeWorktree) {
  busyActionName.value = item.metadata.name;
  try {
    const { data } = await worktreeApi.syncConfig(item.metadata.name);
    if (data?.status === "UNCHANGED") {
      Toast.info(data.message || `${item.spec.slug} 配置与主主题一致（无需更新）`);
    } else if (data?.status === "FAILED") {
      Toast.error(data.message || "同步配置失败");
    } else {
      Toast.success(data?.message || `已从主主题同步配置到 ${item.spec.slug}`);
    }
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "同步配置失败"));
  } finally {
    busyActionName.value = null;
  }
}

async function handleSyncConfigAll() {
  if (batchSyncing.value) return;
  batchSyncing.value = true;
  try {
    const { data } = await worktreeApi.syncConfigAll();
    const parts = [`更新 ${data.succeeded}`];
    if ((data.unchanged ?? 0) > 0) {
      parts.push(`一致 ${data.unchanged}`);
    }
    if (data.failed > 0) {
      parts.push(`失败 ${data.failed}`);
    }
    const msg = `批量同步完成（共 ${data.total}）：${parts.join("，")}`;
    if (data.failed > 0) {
      const detail = data.errors?.[0] ? ` — ${data.errors[0]}` : "";
      if (data.succeeded === 0 && (data.unchanged ?? 0) === 0) {
        Toast.error(`${msg}${detail}`);
      } else {
        Toast.warning(`${msg}${detail}`);
      }
    } else if (data.succeeded === 0 && (data.unchanged ?? 0) > 0) {
      Toast.info(msg);
    } else {
      Toast.success(msg);
    }
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "批量同步失败"));
  } finally {
    batchSyncing.value = false;
  }
}

async function handleReloadAll() {
  if (batchReloading.value) return;
  batchReloading.value = true;
  try {
    const { data } = await worktreeApi.reloadAll();
    const msg = `批量重载完成：成功 ${data.succeeded}/${data.total}`;
    if (data.failed > 0) {
      Toast.warning(`${msg}，失败 ${data.failed}`);
    } else {
      Toast.success(msg);
    }
    await fetchList(true);
  } catch (err) {
    Toast.error(errMessage(err, "批量重载失败"));
  } finally {
    batchReloading.value = false;
  }
}

function formatShortTime(iso?: string): string {
  if (!iso) return "";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "";
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function handleDelete(item: ThemeWorktree) {
  Dialog.warning({
    title: "确认移除 Worktree",
    description: `将移除记录 "${item.spec.slug}" 并清理其临时影子主题，不会修改你的 worktree 源码目录。`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await worktreeApi.remove(item.metadata.name);
        items.value = items.value.filter((i) => i.metadata.name !== item.metadata.name);
        if (baseThemeFilter.value !== "ALL" && !themeCounts.value.has(baseThemeFilter.value)) {
          baseThemeFilter.value = "ALL";
        }
        Toast.success("已移除");
        await fetchList(true);
      } catch (err) {
        Toast.error(errMessage(err, "移除失败"));
      }
    },
  });
}

function handleCleanupMissing() {
  Dialog.warning({
    title: "清理失效记录",
    description: "移除所有目录已不存在或无效的 Worktree 记录及其影子主题。",
    confirmType: "danger",
    onConfirm: async () => {
      try {
        const { data } = await worktreeApi.cleanup();
        items.value = items.value.filter(
          (i) => i.status?.phase !== "MISSING" && i.status?.phase !== "INVALID"
        );
        if (baseThemeFilter.value !== "ALL" && !themeCounts.value.has(baseThemeFilter.value)) {
          baseThemeFilter.value = "ALL";
        }
        Toast.success(`已清理 ${data.removed} 条失效记录`);
        await fetchList(true);
      } catch (err) {
        Toast.error(errMessage(err, "清理失败"));
      }
    },
  });
}

function isRoutable(item: ThemeWorktree): boolean {
  return item.status?.phase === "READY" && item.spec.enabled !== false;
}

function statusState(item: ThemeWorktree): "success" | "warning" | "error" | "default" {
  const phase = item.status?.phase;
  if (phase === "READY" && item.spec.enabled !== false) return "success";
  if (item.spec.enabled === false) return "default";
  if (phase === "MISSING" || phase === "PENDING") return "warning";
  return "error";
}

function statusText(item: ThemeWorktree): string {
  if (item.spec.enabled === false) return "已禁用";
  const phase = item.status?.phase;
  if (phase === "READY") return "运行就绪";
  if (phase === "MISSING") return "目录缺失";
  if (phase === "INVALID") return "无效目录";
  if (phase === "ERROR") return "异常";
  return "等待同步";
}

function resetFilters() {
  searchQuery.value = "";
  baseThemeFilter.value = "ALL";
  statusFilter.value = "ALL";
}

onMounted(() => fetchList());
</script>

<template>
  <VPageShell>
    <VPageHeader title="Theme Worktree">
      <template #icon>
        <img :src="logoUrl" alt="Theme Worktree" class="wt-header-logo" />
      </template>
      <template #actions>
        <VSpace>
          <VButton @click="openSettings">
            <template #icon><IconSettings /></template>
            插件设置
          </VButton>
          <VButton v-if="missingCount > 0" type="danger" @click="handleCleanupMissing">
            <template #icon><IconTrash /></template>
            清理失效 ({{ missingCount }})
          </VButton>
          <VButton @click="handleOpenAdd">
            <template #icon><IconPlus /></template>
            手动登记
          </VButton>
          <VButton type="secondary" :loading="scanning" @click="handleScan">
            <template #icon><IconRefresh /></template>
            扫描根目录
          </VButton>
        </VSpace>
      </template>
    </VPageHeader>

    <div class="wt-page-root">
      <!-- 运行诊断条 -->
      <div class="wt-diag-bar">
        <div class="wt-diag-group">
          <span class="wt-status-pill" :class="pluginEnabled ? 'wt-status-pill--ok' : 'wt-status-pill--warn'">
            <span class="wt-status-dot" />
            {{ pluginEnabled ? "路由运行中" : "已暂停" }}
          </span>
          <span class="wt-status-pill" :class="cleanUrlAvailable ? 'wt-status-pill--info' : 'wt-status-pill--warn'">
            {{ cleanUrlAvailable ? "干净 URL · ThemeContext 反射" : "Query 回退 · ?preview-theme" }}
          </span>
        </div>

        <div class="wt-diag-group">
          <span class="wt-diag-meta" :title="scanRootsText">
            <IconFolder />
            <span>扫描源</span>
            <span class="wt-mono wt-diag-path">{{ scanRootsText }}</span>
          </span>
          <span v-if="themesRoot" class="wt-diag-meta" :title="themesRoot">
            <IconStack2 />
            <span>覆盖层</span>
            <span class="wt-mono wt-diag-path">{{ themesRoot }}</span>
          </span>
        </div>
      </div>

      <!-- KPI 交互筛选卡 -->
      <div class="wt-kpi-grid">
        <button
          type="button"
          class="wt-kpi-card"
          :class="{ 'wt-kpi-card--active': statusFilter === 'ALL' }"
          @click="statusFilter = 'ALL'"
        >
          <span class="wt-kpi-icon"><IconGitBranch /></span>
          <span class="wt-kpi-body">
            <span class="wt-kpi-label">全部 Worktree</span>
            <span class="wt-kpi-value">{{ totalCount }}</span>
          </span>
        </button>

        <button
          type="button"
          class="wt-kpi-card wt-kpi-card--success"
          :class="{ 'wt-kpi-card--active': statusFilter === 'READY' }"
          @click="statusFilter = 'READY'"
        >
          <span class="wt-kpi-icon"><IconCheck /></span>
          <span class="wt-kpi-body">
            <span class="wt-kpi-label">运行就绪</span>
            <span class="wt-kpi-value">{{ readyCount }}</span>
          </span>
        </button>

        <button
          type="button"
          class="wt-kpi-card wt-kpi-card--info"
          :class="{ 'wt-kpi-card--active': statusFilter === 'ISOLATED' }"
          @click="statusFilter = 'ISOLATED'"
        >
          <span class="wt-kpi-icon"><IconStack2 /></span>
          <span class="wt-kpi-body">
            <span class="wt-kpi-label">独立配置</span>
            <span class="wt-kpi-value">{{ isolatedCount }}</span>
          </span>
        </button>

        <button
          type="button"
          class="wt-kpi-card wt-kpi-card--warn"
          :class="{ 'wt-kpi-card--active': statusFilter === 'ISSUE' }"
          @click="statusFilter = 'ISSUE'"
        >
          <span class="wt-kpi-icon"><IconAlertTriangle /></span>
          <span class="wt-kpi-body">
            <span class="wt-kpi-label">禁用 / 异常</span>
            <span class="wt-kpi-value">{{ issueCount }}</span>
          </span>
        </button>
      </div>

      <!-- 工具栏 -->
      <div class="wt-toolbar">
        <div class="wt-toolbar-top">
          <div class="wt-search">
            <IconSearch class="wt-search-icon" />
            <input
              v-model="searchQuery"
              type="text"
              class="wt-search-input"
              placeholder="搜索 slug、分支名、路径或主主题..."
            />
            <button
              v-if="searchQuery"
              type="button"
              class="wt-search-clear"
              aria-label="清空搜索"
              @click="searchQuery = ''"
            >
              <IconX />
            </button>
          </div>

          <div class="wt-toolbar-controls">
            <div v-if="readyCount > 0" class="wt-batch-actions">
              <button
                type="button"
                class="wt-icon-btn"
                style="height: 36px; padding: 0 10px; font-size: 12px;"
                :disabled="batchSyncing"
                title="将主主题配置同步至所有就绪 Worktree"
                @click="handleSyncConfigAll"
              >
                <IconStack2 />
                {{ batchSyncing ? "同步中..." : "全部同步" }}
              </button>
              <button
                type="button"
                class="wt-icon-btn"
                style="height: 36px; padding: 0 10px; font-size: 12px;"
                :disabled="batchReloading"
                title="重建所有启用 Worktree 的覆盖层并重载"
                @click="handleReloadAll"
              >
                <IconRefresh />
                {{ batchReloading ? "重载中..." : "全部重载" }}
              </button>
            </div>

            <div class="wt-segment" role="group" aria-label="视图切换">
              <button
                type="button"
                class="wt-segment-btn"
                :class="{ 'wt-segment-btn--active': viewMode === 'grid' }"
                @click="viewMode = 'grid'"
              >
                <IconLayoutGrid />
                卡片
              </button>
              <button
                type="button"
                class="wt-segment-btn"
                :class="{ 'wt-segment-btn--active': viewMode === 'table' }"
                @click="viewMode = 'table'"
              >
                <IconList />
                表格
              </button>
            </div>
          </div>
        </div>

        <div v-if="items.length > 0 || baseThemeFilter !== 'ALL'" class="wt-theme-bar">
          <div class="wt-theme-chips" role="group" aria-label="按主主题筛选">
            <button
              type="button"
              class="wt-theme-chip"
              :class="{ 'wt-theme-chip--active': baseThemeFilter === 'ALL' }"
              :aria-pressed="baseThemeFilter === 'ALL'"
              @click="baseThemeFilter = 'ALL'"
            >
              <span>全部主题</span>
              <span class="wt-theme-chip-count">{{ totalCount }}</span>
            </button>

            <button
              v-for="opt in visibleThemePills"
              :key="opt.name"
              type="button"
              class="wt-theme-chip"
              :class="{ 'wt-theme-chip--active': baseThemeFilter === opt.name }"
              :aria-pressed="baseThemeFilter === opt.name"
              @click="toggleThemeFilter(opt.name)"
            >
              <span>{{ opt.name }}</span>
              <span class="wt-theme-chip-count">{{ opt.count }}</span>
            </button>

            <VDropdown v-if="overflowCount > 0" placement="bottom-start">
              <button type="button" class="wt-theme-chip wt-theme-chip--more">
                <span>更多主题 +{{ overflowCount }}</span>
                <IconChevronDown class="wt-theme-caret" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="opt in overflowActiveThemes"
                  :key="opt.name"
                  checkable
                  :selected="baseThemeFilter === opt.name"
                  @click="selectThemeFilter(opt.name)"
                >
                  <span class="wt-theme-menu-row">
                    <span>{{ opt.name }}</span>
                    <span class="wt-theme-menu-count">{{ opt.count }}</span>
                  </span>
                </VDropdownItem>
                <VDropdownDivider v-if="overflowActiveThemes.length > 0 && idleThemes.length > 0" />
                <VDropdownItem
                  v-for="themeName in idleThemes"
                  :key="themeName"
                  checkable
                  :selected="baseThemeFilter === themeName"
                  @click="selectThemeFilter(themeName)"
                >
                  <span class="wt-theme-menu-row wt-theme-menu-row--idle">
                    <span>{{ themeName }}</span>
                    <span class="wt-theme-menu-count">0</span>
                  </span>
                </VDropdownItem>
              </template>
            </VDropdown>
          </div>

          <button
            v-if="hasActiveFilters"
            type="button"
            class="wt-theme-reset-btn"
            @click="resetFilters"
          >
            重置筛选
          </button>
        </div>
      </div>

      <!-- 主内容区 -->
      <VLoading v-if="loading" />

      <div v-else-if="items.length === 0" class="wt-state-box">
        <img :src="logoUrl" alt="Theme Worktree" class="wt-state-logo" />
        <h3>暂无已登记的 Worktree</h3>
        <p>
          请确认 docker-compose.yml 已以只读模式挂载宿主机工作树目录到
          <span class="wt-mono">{{ scanRootsText }}</span>，然后点击「扫描根目录」或「手动登记」。
        </p>
        <VSpace>
          <VButton type="primary" :loading="scanning" @click="handleScan">扫描根目录</VButton>
          <VButton @click="handleOpenAdd">手动登记</VButton>
        </VSpace>
      </div>

      <div v-else-if="filteredItems.length === 0" class="wt-state-box">
        <h3>没有匹配的 Worktree</h3>
        <p>当前搜索或筛选条件下无结果。</p>
        <VButton @click="resetFilters">重置筛选</VButton>
      </div>

      <!-- 卡片视图 -->
      <div v-else-if="viewMode === 'grid'" class="wt-card-grid">
        <article
          v-for="item in filteredItems"
          :key="item.metadata.name"
          class="wt-card"
          :class="{ 'wt-card--disabled': item.spec.enabled === false }"
        >
          <div class="wt-card-head">
            <div class="wt-card-title-wrap">
              <div class="wt-card-title-row">
                <VStatusDot :state="statusState(item)" />
                <h3 class="wt-card-title" :title="item.spec.displayName || item.spec.slug">
                  {{ item.spec.displayName || item.spec.slug }}
                </h3>
              </div>
              <div class="wt-card-sub">
                <span class="wt-mono">{{ item.spec.slug }}</span>
                <span>·</span>
                <span>{{ item.spec.baseThemeName }}</span>
                <span v-if="item.status?.hasUiPluginDist">· ui-plugin</span>
                <span v-if="item.spec.source === 'MANUAL'">· 手动</span>
              </div>
            </div>

            <input
              type="checkbox"
              class="wt-switch"
              :checked="item.spec.enabled !== false"
              :disabled="togglingName === item.metadata.name"
              :aria-label="item.spec.enabled !== false ? '禁用路由' : '启用路由'"
              @change="handleToggleEnabled(item)"
            />
          </div>

          <div class="wt-url-box">
            <span class="wt-mono wt-url-text" :title="getSubdomainUrl(item.spec.slug)">
              {{ getSubdomainUrl(item.spec.slug) }}
            </span>
            <div class="wt-url-actions">
              <button
                type="button"
                class="wt-icon-btn"
                title="复制子域名地址"
                @click="copyText(getSubdomainUrl(item.spec.slug), '子域名地址')"
              >
                <IconCopy />
              </button>
              <button
                type="button"
                class="wt-icon-btn"
                title="复制请求头"
                @click="copyText(`X-Halo-Worktree: ${item.spec.slug}`, '请求头')"
              >
                <IconTerminal2 />
              </button>
            </div>
          </div>

          <div class="wt-meta-list">
            <div class="wt-meta-row">
              <span class="wt-meta-key">工作树目录</span>
              <span class="wt-meta-val wt-mono" :title="item.spec.worktreePath">
                {{ item.spec.worktreePath }}
              </span>
            </div>
            <div class="wt-meta-row">
              <span class="wt-meta-key">运行状态 / 分支</span>
              <span class="wt-meta-val">
                {{ statusText(item) }}<template v-if="item.spec.branch"> · {{ item.spec.branch }}</template>
              </span>
            </div>
            <div class="wt-meta-row">
              <span class="wt-meta-key">ui-plugin 产物</span>
              <span
                class="wt-dist-hint"
                :class="{ 'wt-dist-hint--ready': item.status?.hasUiPluginDist }"
              >
                <template v-if="item.status?.hasUiPluginDist">
                  已构建<template v-if="item.status?.uiPluginDistModifiedAt"> · {{ formatShortTime(item.status.uiPluginDistModifiedAt) }}</template>
                </template>
                <template v-else>未构建（回退主主题）</template>
              </span>
            </div>
            <div class="wt-meta-row">
              <span class="wt-meta-key">配置同步模式</span>
              <button
                type="button"
                class="wt-mode-btn"
                :class="{ 'wt-mode-btn--isolated': item.spec.configMode === 'ISOLATED' }"
                :disabled="busyActionName === item.metadata.name"
                title="点击切换 MIRROR / ISOLATED"
                @click="handleToggleConfigMode(item)"
              >
                {{ item.spec.configMode === "ISOLATED" ? "ISOLATED · 独立" : "MIRROR · 镜像" }}
              </button>
            </div>
          </div>

          <div v-if="item.status?.phase === 'ERROR' || item.status?.phase === 'MISSING'" class="wt-msg-error">
            {{ item.status?.message || statusText(item) }}
          </div>

          <div class="wt-card-foot">
            <div class="wt-card-foot-links">
              <a
                v-if="isRoutable(item)"
                class="wt-btn-contrast"
                :href="getSubdomainUrl(item.spec.slug)"
                target="_blank"
                rel="noopener"
              >
                <IconExternalLink />
                打开预览
              </a>
              <a
                v-if="isRoutable(item)"
                class="wt-link-plain"
                :href="getCookieSwitchUrl(item.spec.slug)"
                target="_blank"
                rel="noopener"
              >
                <VButton size="sm">Cookie 切换</VButton>
              </a>
            </div>

            <div class="wt-card-foot-ops">
              <button
                type="button"
                class="wt-icon-btn"
                title="同步主主题配置"
                :disabled="busyActionName === item.metadata.name"
                @click="handleSyncConfig(item)"
              >
                <IconStack2 />
              </button>
              <button
                type="button"
                class="wt-icon-btn"
                title="重载覆盖层"
                :disabled="busyActionName === item.metadata.name"
                @click="handleReload(item)"
              >
                <IconRefresh />
              </button>
              <button
                type="button"
                class="wt-icon-btn"
                title="编辑"
                @click="handleOpenEdit(item)"
              >
                <IconPencil />
              </button>
              <button
                type="button"
                class="wt-icon-btn"
                title="移除"
                @click="handleDelete(item)"
              >
                <IconTrash />
              </button>
            </div>
          </div>
        </article>
      </div>

      <!-- 紧凑表格视图 -->
      <div v-else class="wt-table-wrap">
        <table class="wt-table">
          <thead>
            <tr>
              <th>启用</th>
              <th>名称 / Slug</th>
              <th>主主题</th>
              <th>状态</th>
              <th>配置模式</th>
              <th>目录路径</th>
              <th class="wt-th-right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in filteredItems" :key="item.metadata.name">
              <td>
                <input
                  type="checkbox"
                  class="wt-switch"
                  :checked="item.spec.enabled !== false"
                  :disabled="togglingName === item.metadata.name"
                  :aria-label="item.spec.enabled !== false ? '禁用路由' : '启用路由'"
                  @change="handleToggleEnabled(item)"
                />
              </td>
              <td>
                <div><strong>{{ item.spec.displayName || item.spec.slug }}</strong></div>
                <div class="wt-mono" style="font-size: 11.5px; color: var(--ui-color-foreground-muted);">
                  {{ item.spec.slug }}
                </div>
              </td>
              <td>{{ item.spec.baseThemeName }}</td>
              <td>
                <VStatusDot :state="statusState(item)" :text="statusText(item)" />
                <div
                  v-if="item.status?.hasUiPluginDist && item.status?.uiPluginDistModifiedAt"
                  class="wt-dist-hint wt-dist-hint--ready"
                >
                  ui: {{ formatShortTime(item.status.uiPluginDistModifiedAt) }}
                </div>
              </td>
              <td>
                <button
                  type="button"
                  class="wt-mode-btn"
                  :class="{ 'wt-mode-btn--isolated': item.spec.configMode === 'ISOLATED' }"
                  @click="handleToggleConfigMode(item)"
                >
                  {{ item.spec.configMode || "MIRROR" }}
                </button>
              </td>
              <td>
                <div class="wt-table-path wt-mono" :title="item.spec.worktreePath">
                  {{ item.spec.worktreePath }}
                </div>
              </td>
              <td>
                <div class="wt-table-actions">
                  <a
                    v-if="isRoutable(item)"
                    class="wt-link-plain"
                    :href="getSubdomainUrl(item.spec.slug)"
                    target="_blank"
                    rel="noopener"
                  >
                    <VButton size="sm" type="secondary">预览</VButton>
                  </a>
                  <button
                    type="button"
                    class="wt-icon-btn"
                    title="复制请求头"
                    @click="copyText(`X-Halo-Worktree: ${item.spec.slug}`, '请求头')"
                  >
                    <IconTerminal2 />
                  </button>
                  <button type="button" class="wt-icon-btn" title="同步配置" @click="handleSyncConfig(item)">
                    <IconStack2 />
                  </button>
                  <button type="button" class="wt-icon-btn" title="重载" @click="handleReload(item)">
                    <IconRefresh />
                  </button>
                  <button type="button" class="wt-icon-btn" title="编辑" @click="handleOpenEdit(item)">
                    <IconPencil />
                  </button>
                  <button type="button" class="wt-icon-btn" title="移除" @click="handleDelete(item)">
                    <IconTrash />
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <WorktreeFormModal
      :visible="modalVisible"
      :editing="editingItem"
      :scan-roots="scanRoots"
      @close="modalVisible = false"
      @saved="fetchList(true)"
    />
  </VPageShell>
</template>
