<script lang="ts" setup>
import {
  Toast,
  VButton,
  VDropdown,
  VDropdownItem,
  VModal,
  VSpace,
} from "@halo-dev/components";
import { computed, reactive, ref, watch } from "vue";
import IconCheck from "~icons/tabler/check";
import IconChevronDown from "~icons/tabler/chevron-down";
import IconChevronLeft from "~icons/tabler/chevron-left";
import IconChevronRight from "~icons/tabler/chevron-right";
import IconFolder from "~icons/tabler/folder";
import IconFolderOpen from "~icons/tabler/folder-open";
import IconLock from "~icons/tabler/lock";
import IconRefresh from "~icons/tabler/refresh";
import IconX from "~icons/tabler/x";
import {
  worktreeApi,
  type BrowseEntry,
  type BrowseResult,
  type ScanRootConfig,
  type ThemeWorktree,
} from "@/api/worktree";

const props = defineProps<{
  visible: boolean;
  editing?: ThemeWorktree | null;
  scanRoots?: ScanRootConfig[];
}>();

const emit = defineEmits<{
  (e: "close"): void;
  (e: "saved"): void;
}>();

const saving = ref(false);
const selectedRoot = ref("/root/worktrees");
const relativePath = ref("");
const browserOpen = ref(false);
const browsing = ref(false);
const browseError = ref("");
const browseData = ref<BrowseResult | null>(null);

const form = reactive({
  slug: "",
  displayName: "",
  configMode: "MIRROR" as "MIRROR" | "ISOLATED",
  enabled: true,
  uiPluginOverride: true,
});

function trimTrailingSlash(p: string): string {
  return p.trim().replace(/\\/g, "/").replace(/\/+$/, "");
}

const availableRoots = computed(() => {
  const list = (props.scanRoots || [])
    .map((r) => trimTrailingSlash(r.path || ""))
    .filter(Boolean);
  return list.length > 0 ? Array.from(new Set(list)) : ["/root/worktrees"];
});

function stripMatchingRoot(raw: string): { root?: string; rel: string } {
  const normalized = raw.trim().replace(/\\/g, "/");
  for (const root of availableRoots.value) {
    const prefix = `${root}/`;
    if (normalized.toLowerCase() === root.toLowerCase()) {
      return { root, rel: "" };
    }
    if (normalized.toLowerCase().startsWith(prefix.toLowerCase())) {
      return { root, rel: normalized.slice(prefix.length) };
    }
  }
  return { rel: normalized.replace(/^\/+/, "") };
}

function handleRelativeInput(event: Event) {
  const value = (event.target as HTMLInputElement).value;
  const parsed = stripMatchingRoot(value);
  if (parsed.root) {
    selectedRoot.value = parsed.root;
  }
  relativePath.value = parsed.rel;
}

const fullWorktreePath = computed(() => {
  if (props.editing) {
    return props.editing.spec.worktreePath || "";
  }
  const rel = relativePath.value.trim().replace(/\\/g, "/").replace(/^\/+/, "");
  const root = trimTrailingSlash(selectedRoot.value);
  if (!rel) return "";
  return `${root}/${rel}`;
});

function sanitizePreviewSlug(raw: string): string {
  const cleaned = raw
    .trim()
    .toLowerCase()
    .replace(/[_.\\/]+/g, "-")
    .replace(/[^a-z0-9-]+/g, "-")
    .replace(/-{2,}/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 40)
    .replace(/-+$/g, "");
  return cleaned || "your-slug";
}

const effectiveSlug = computed(() => {
  if (form.slug.trim()) return sanitizePreviewSlug(form.slug);
  const pathParts = fullWorktreePath.value.trim().replace(/\\/g, "/").split("/").filter(Boolean);
  if (pathParts.length > 0) return sanitizePreviewSlug(pathParts[pathParts.length - 1]);
  return "your-slug";
});

const previewSubdomainUrl = computed(() => {
  const port = window.location.port ? `:${window.location.port}` : "";
  return `${window.location.protocol}//${effectiveSlug.value}.localhost${port}/`;
});

const previewHeader = computed(() => `X-Halo-Worktree: ${effectiveSlug.value}`);

function handleModalVisibility(val: boolean) {
  if (!val) {
    emit("close");
  }
}

async function loadBrowse(targetPath?: string) {
  browsing.value = true;
  browseError.value = "";
  try {
    const { data } = await worktreeApi.browse(targetPath || selectedRoot.value);
    browseData.value = data;
  } catch (err: unknown) {
    browseError.value =
      (err as { response?: { data?: { message?: string } } })?.response?.data?.message ||
      "读取目录失败，请确认扫描根目录存在且可读";
  } finally {
    browsing.value = false;
  }
}

function toggleBrowser() {
  if (browserOpen.value) {
    browserOpen.value = false;
    return;
  }
  browserOpen.value = true;
  void loadBrowse(selectedRoot.value);
}

function switchRoot(root: string) {
  selectedRoot.value = root;
  if (browserOpen.value) {
    void loadBrowse(root);
  }
}

function selectDirectoryEntry(entry: BrowseEntry) {
  if (entry.alreadyRegistered) {
    Toast.info("该目录已登记，请直接在列表中编辑");
    return;
  }
  const parsed = stripMatchingRoot(entry.path);
  if (parsed.root) {
    selectedRoot.value = parsed.root;
  }
  relativePath.value = parsed.rel;
  if (!form.displayName.trim()) {
    form.displayName = entry.name;
  }
  browserOpen.value = false;
}

function handleBrowseRowClick(entry: BrowseEntry) {
  if (entry.hasThemeYaml) {
    selectDirectoryEntry(entry);
  } else {
    void loadBrowse(entry.path);
  }
}

watch(
  () => props.visible,
  (visible) => {
    if (!visible) {
      browserOpen.value = false;
      return;
    }
    selectedRoot.value = availableRoots.value[0];
    browseError.value = "";
    browseData.value = null;
    browserOpen.value = false;
    if (props.editing) {
      const parsed = stripMatchingRoot(props.editing.spec.worktreePath || "");
      if (parsed.root) selectedRoot.value = parsed.root;
      relativePath.value = parsed.rel;
      form.slug = props.editing.spec.slug || "";
      form.displayName = props.editing.spec.displayName || "";
      form.configMode = props.editing.spec.configMode || "MIRROR";
      form.enabled = props.editing.spec.enabled !== false;
      form.uiPluginOverride = props.editing.spec.uiPluginOverride !== false;
    } else {
      relativePath.value = "";
      form.slug = "";
      form.displayName = "";
      form.configMode = "MIRROR";
      form.enabled = true;
      form.uiPluginOverride = true;
    }
  },
  { immediate: true }
);

async function handleSubmit() {
  if (!props.editing && !relativePath.value.trim()) {
    Toast.warning("请输入或选择 Worktree 子目录路径");
    return;
  }
  saving.value = true;
  try {
    if (props.editing) {
      await worktreeApi.update(props.editing.metadata.name, {
        slug: form.slug.trim() || undefined,
        displayName: form.displayName.trim() || undefined,
        configMode: form.configMode,
        enabled: form.enabled,
        uiPluginOverride: form.uiPluginOverride,
      });
      Toast.success("Worktree 配置已更新");
    } else {
      await worktreeApi.register({
        worktreePath: fullWorktreePath.value,
        slug: form.slug.trim() || undefined,
        displayName: form.displayName.trim() || undefined,
        configMode: form.configMode,
        enabled: form.enabled,
        uiPluginOverride: form.uiPluginOverride,
      });
      Toast.success("Worktree 已登记并构建影子覆盖层");
    }
    emit("saved");
    emit("close");
  } catch (err: unknown) {
    const msg =
      (err as { response?: { data?: { message?: string } } })?.response?.data?.message ||
      "操作失败，请检查路径与日志";
    Toast.error(msg);
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <VModal
    :visible="visible"
    :width="600"
    :layer-closable="true"
    :title="editing ? '编辑 Worktree' : '手动登记 Worktree'"
    @update:visible="handleModalVisibility"
    @close="emit('close')"
  >
    <div class="wt-form">
      <!-- 路径选择 / 编辑模式只读展示 -->
      <div class="wt-field">
        <label class="wt-label" :for="editing ? undefined : 'wt-path-input'">
          {{ editing ? "Worktree 目录路径" : "Worktree 目录" }}
        </label>

        <div v-if="editing" class="wt-path-readonly">
          <IconLock class="wt-path-lock" />
          <span class="wt-mono">{{ editing.spec.worktreePath }}</span>
        </div>

        <template v-else>
          <div class="wt-path-composer">
            <VDropdown v-if="availableRoots.length > 1" placement="bottom-start">
              <button type="button" class="wt-path-prefix wt-path-prefix--btn wt-mono">
                <span>{{ selectedRoot }}/</span>
                <IconChevronDown class="wt-prefix-caret" />
              </button>
              <template #popper>
                <VDropdownItem
                  v-for="root in availableRoots"
                  :key="root"
                  checkable
                  :selected="selectedRoot === root"
                  @click="switchRoot(root)"
                >
                  <span class="wt-mono">{{ root }}/</span>
                </VDropdownItem>
              </template>
            </VDropdown>
            <span v-else class="wt-path-prefix wt-mono" :title="`${selectedRoot}/`">
              {{ selectedRoot }}/
            </span>

            <input
              id="wt-path-input"
              :value="relativePath"
              class="wt-composer-input wt-mono"
              type="text"
              placeholder="my-theme/feat-hero"
              @input="handleRelativeInput"
            />

            <button
              type="button"
              class="wt-browse-btn"
              :class="{ 'wt-browse-btn--active': browserOpen }"
              @click="toggleBrowser"
            >
              <IconFolderOpen v-if="browserOpen" />
              <IconFolder v-else />
              <span>浏览</span>
            </button>
          </div>

          <div class="wt-path-preview-line">
            <template v-if="fullWorktreePath">
              完整路径：<span class="wt-mono">{{ fullWorktreePath }}</span>
            </template>
            <template v-else>
              仅填写相对子路径，粘贴完整路径会自动去除前缀；或点击右侧「浏览」直接选择目录。
            </template>
          </div>

          <!-- 内联安全目录浏览器（兼容 Docker 与宿主机源码运行） -->
          <div v-if="browserOpen" class="wt-dir-browser">
            <div class="wt-dir-head">
              <button
                type="button"
                class="wt-dir-tool-btn"
                :disabled="!browseData?.parentPath || browsing"
                title="返回上级"
                @click="browseData?.parentPath && loadBrowse(browseData.parentPath)"
              >
                <IconChevronLeft />
              </button>
              <span class="wt-dir-current wt-mono" :title="browseData?.currentPath || selectedRoot">
                {{ browseData?.currentPath || selectedRoot }}
              </span>
              <button
                type="button"
                class="wt-dir-tool-btn"
                :disabled="browsing"
                title="刷新目录"
                @click="loadBrowse(browseData?.currentPath || selectedRoot)"
              >
                <IconRefresh />
              </button>
              <button
                type="button"
                class="wt-dir-tool-btn"
                title="收起目录浏览器"
                @click="browserOpen = false"
              >
                <IconX />
              </button>
            </div>

            <div v-if="browsing" class="wt-dir-empty">正在读取目录...</div>
            <div v-else-if="browseError" class="wt-dir-empty wt-dir-empty--error">{{ browseError }}</div>
            <div v-else-if="!browseData || browseData.entries.length === 0" class="wt-dir-empty">
              当前目录下没有可选的子目录（已自动忽略隐藏目录与构建缓存）
            </div>
            <ul v-else class="wt-dir-list">
              <li
                v-for="entry in browseData.entries"
                :key="entry.path"
                class="wt-dir-item"
                :class="{ 'wt-dir-item--disabled': entry.hasThemeYaml && entry.alreadyRegistered }"
                :aria-disabled="entry.hasThemeYaml && entry.alreadyRegistered ? 'true' : undefined"
                @click="handleBrowseRowClick(entry)"
              >
                <span class="wt-dir-icon" :class="{ 'wt-dir-icon--theme': entry.hasThemeYaml }">
                  <IconFolder />
                </span>
                <span class="wt-dir-name wt-mono">{{ entry.name }}</span>
                <div class="wt-dir-badges">
                  <span v-if="entry.hasThemeYaml && entry.baseThemeName" class="wt-dir-badge wt-dir-badge--theme">
                    {{ entry.baseThemeName }}
                  </span>
                  <span v-if="entry.hasThemeYaml && !entry.hasTemplates" class="wt-dir-badge wt-dir-badge--warn">
                    未构建
                  </span>
                  <span v-if="entry.alreadyRegistered" class="wt-dir-badge wt-dir-badge--muted">
                    已登记
                  </span>
                </div>
                <button
                  v-if="entry.hasThemeYaml"
                  type="button"
                  class="wt-dir-select-btn"
                  :disabled="entry.alreadyRegistered"
                  :title="entry.alreadyRegistered ? '该目录已登记，不能重复选择' : '选择该目录'"
                  @click.stop="selectDirectoryEntry(entry)"
                >
                  <IconCheck v-if="!entry.alreadyRegistered" />
                  {{ entry.alreadyRegistered ? "已登记" : "选择" }}
                </button>
                <IconChevronRight v-else class="wt-dir-chevron" />
              </li>
            </ul>
          </div>
        </template>
      </div>

      <!-- 双列：Slug 与显示名称 -->
      <div class="wt-field-grid-2">
        <div class="wt-field">
          <label class="wt-label" for="wt-slug-input">路由 Slug</label>
          <div class="wt-input-box">
            <input
              id="wt-slug-input"
              v-model="form.slug"
              class="wt-input-inner wt-mono"
              type="text"
              placeholder="留空自动生成"
            />
          </div>
        </div>

        <div class="wt-field">
          <label class="wt-label" for="wt-display-input">显示名称</label>
          <div class="wt-input-box">
            <input
              id="wt-display-input"
              v-model="form.displayName"
              class="wt-input-inner"
              type="text"
              placeholder="例如：feat/home-hero"
            />
          </div>
        </div>
      </div>

      <!-- 路由地址实时预览 -->
      <div class="wt-route-preview">
        <div class="wt-route-preview-row">
          <span class="wt-route-preview-key">子域名预览</span>
          <strong class="wt-mono">{{ previewSubdomainUrl }}</strong>
        </div>
        <div class="wt-route-preview-row">
          <span class="wt-route-preview-key">请求头</span>
          <span class="wt-mono wt-route-preview-muted">{{ previewHeader }}</span>
        </div>
      </div>

      <!-- 双列配置模式卡片 -->
      <div class="wt-field">
        <span class="wt-label">主题配置模式</span>
        <div class="wt-mode-picker" role="group" aria-label="主题配置模式">
          <button
            type="button"
            class="wt-mode-option"
            :class="{ 'wt-mode-option--active': form.configMode === 'MIRROR' }"
            :aria-pressed="form.configMode === 'MIRROR'"
            @click="form.configMode = 'MIRROR'"
          >
            <span class="wt-mode-option-title">镜像主主题（MIRROR）</span>
            <span class="wt-mode-option-desc">主主题改配置时自动同步到影子主题</span>
          </button>
          <button
            type="button"
            class="wt-mode-option"
            :class="{ 'wt-mode-option--active': form.configMode === 'ISOLATED' }"
            :aria-pressed="form.configMode === 'ISOLATED'"
            @click="form.configMode = 'ISOLATED'"
          >
            <span class="wt-mode-option-title">独立配置（ISOLATED）</span>
            <span class="wt-mode-option-desc">该分支单独测试主题设置，不影响主站</span>
          </button>
        </div>
      </div>

      <label class="wt-switch-card" for="wt-enabled-switch">
        <div class="wt-switch-card-text">
          <span class="wt-switch-card-title">启用 Worktree 路由</span>
          <span class="wt-switch-card-desc">关闭后阻止访问预览并清理临时影子主题，保留登记记录</span>
        </div>
        <input id="wt-enabled-switch" v-model="form.enabled" class="wt-switch" type="checkbox" />
      </label>

      <label class="wt-switch-card" for="wt-ui-switch">
        <div class="wt-switch-card-text">
          <span class="wt-switch-card-title">拦截 ui-plugin/dist 构建产物</span>
          <span class="wt-switch-card-desc">工作树存在 ui-plugin/dist 时优先返回，否则回退主主题</span>
        </div>
        <input id="wt-ui-switch" v-model="form.uiPluginOverride" class="wt-switch" type="checkbox" />
      </label>
    </div>

    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="saving" @click="handleSubmit">
          保存
        </VButton>
        <VButton @click="emit('close')">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
