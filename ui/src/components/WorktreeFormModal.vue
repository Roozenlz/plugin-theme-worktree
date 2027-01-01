<script lang="ts" setup>
import { Toast, VButton, VModal, VSpace } from "@halo-dev/components";
import { computed, reactive, ref, watch } from "vue";
import { worktreeApi, type ScanRootConfig, type ThemeWorktree } from "@/api/worktree";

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
const form = reactive({
  worktreePath: "",
  slug: "",
  displayName: "",
  configMode: "MIRROR" as "MIRROR" | "ISOLATED",
  enabled: true,
  uiPluginOverride: true,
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
  const pathParts = form.worktreePath.trim().replace(/\\/g, "/").split("/").filter(Boolean);
  if (pathParts.length > 0) return sanitizePreviewSlug(pathParts[pathParts.length - 1]);
  return "your-slug";
});

const previewSubdomainUrl = computed(() => {
  const port = window.location.port ? `:${window.location.port}` : "";
  return `${window.location.protocol}//${effectiveSlug.value}.localhost${port}/`;
});

const allowedRootsHint = computed(() => {
  if (!props.scanRoots || props.scanRoots.length === 0) return "/root/worktrees";
  return props.scanRoots.map((r) => r.path).join("、");
});

watch(
  () => props.visible,
  (visible) => {
    if (!visible) return;
    if (props.editing) {
      form.worktreePath = props.editing.spec.worktreePath || "";
      form.slug = props.editing.spec.slug || "";
      form.displayName = props.editing.spec.displayName || "";
      form.configMode = props.editing.spec.configMode || "MIRROR";
      form.enabled = props.editing.spec.enabled !== false;
      form.uiPluginOverride = props.editing.spec.uiPluginOverride !== false;
    } else {
      form.worktreePath = "";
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
  if (!props.editing && !form.worktreePath.trim()) {
    Toast.warning("请输入容器内的 worktree 路径");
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
        worktreePath: form.worktreePath.trim(),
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
    :width="540"
    :title="editing ? '编辑 Worktree' : '手动登记 Worktree'"
    @close="emit('close')"
  >
    <div class="wt-form">
      <div class="wt-field">
        <label class="wt-label" for="wt-path-input">容器内目录路径</label>
        <input
          id="wt-path-input"
          v-model="form.worktreePath"
          class="wt-input wt-mono"
          type="text"
          :disabled="Boolean(editing)"
          placeholder="/root/worktrees/theme-demo-feat-a"
        />
        <span class="wt-help">
          必须位于允许的扫描根目录内：<span class="wt-mono">{{ allowedRootsHint }}</span>
        </span>
      </div>

      <div class="wt-field">
        <label class="wt-label" for="wt-slug-input">路由 Slug</label>
        <input
          id="wt-slug-input"
          v-model="form.slug"
          class="wt-input wt-mono"
          type="text"
          placeholder="留空则自动根据目录名/分支生成"
        />
        <div class="wt-preview-strip">
          <span>预览子域名地址</span>
          <strong class="wt-mono">{{ previewSubdomainUrl }}</strong>
        </div>
      </div>

      <div class="wt-field">
        <label class="wt-label" for="wt-display-input">显示名称</label>
        <input
          id="wt-display-input"
          v-model="form.displayName"
          class="wt-input"
          type="text"
          placeholder="例如：feat/home-hero"
        />
      </div>

      <div class="wt-field">
        <label class="wt-label" for="wt-config-mode">主题配置模式</label>
        <select id="wt-config-mode" v-model="form.configMode" class="wt-select">
          <option value="MIRROR">镜像主主题配置（MIRROR）</option>
          <option value="ISOLATED">独立配置（ISOLATED）</option>
        </select>
        <span class="wt-help">
          MIRROR 会在主主题修改配置时自动镜像到影子主题；ISOLATED 允许该分支单独测试主题设置。
        </span>
      </div>

      <label class="wt-switch-card" for="wt-enabled-switch">
        <div class="wt-switch-card-text">
          <span class="wt-switch-card-title">启用 Worktree 路由</span>
          <span class="wt-switch-card-desc">关闭后立即清理对应临时影子主题，保留登记记录</span>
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
        <VButton type="primary" :loading="saving" @click="handleSubmit">
          保存
        </VButton>
        <VButton @click="emit('close')">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
