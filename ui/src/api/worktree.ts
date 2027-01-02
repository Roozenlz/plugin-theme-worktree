import { axiosInstance } from "@halo-dev/api-client";

export interface ThemeWorktreeSpec {
  slug: string;
  baseThemeName: string;
  worktreePath: string;
  displayName?: string;
  branch?: string;
  source?: "AUTO_SCAN" | "MANUAL";
  configMode?: "MIRROR" | "ISOLATED";
  enabled?: boolean;
  uiPluginOverride?: boolean;
}

export interface ThemeWorktreeStatus {
  shadowThemeName?: string;
  shadowSettingName?: string;
  shadowConfigMapName?: string;
  phase?: "PENDING" | "READY" | "MISSING" | "INVALID" | "ERROR";
  message?: string;
  hasTemplates?: boolean;
  hasUiPluginDist?: boolean;
  uiPluginDistModifiedAt?: string;
  lastSyncedAt?: string;
  lastConfigMirroredAt?: string;
}

export interface ThemeWorktree {
  apiVersion?: string;
  kind?: string;
  metadata: {
    name: string;
    labels?: Record<string, string>;
    annotations?: Record<string, string>;
  };
  spec: ThemeWorktreeSpec;
  status?: ThemeWorktreeStatus;
}

export interface ScanRootConfig {
  path: string;
  maxDepth: number;
}

export interface RoutingSummary {
  subdomain: boolean;
  cookie: boolean;
  header: boolean;
  uiPlugin: boolean;
  widget: boolean;
  cleanUrlReflection: boolean;
}

export interface WorktreeListResponse {
  items: ThemeWorktree[];
  baseThemes: string[];
  themesRoot: string;
  cleanUrlAvailable: boolean;
  pluginEnabled?: boolean;
  scanRoots?: ScanRootConfig[];
  routing?: RoutingSummary;
  scanning?: boolean;
}

export interface ScanResult {
  discovered: number;
  created: number;
  updated: number;
  markedMissing: number;
  errors: string[];
}

export interface BatchResult {
  total: number;
  succeeded: number;
  unchanged?: number;
  failed: number;
  errors: string[];
}

export interface SyncConfigResult {
  status: "UPDATED" | "UNCHANGED" | "FAILED";
  updated: boolean;
  message: string;
  worktree?: ThemeWorktree;
}

export interface BrowseEntry {
  name: string;
  path: string;
  hasThemeYaml: boolean;
  baseThemeName?: string | null;
  hasTemplates: boolean;
  alreadyRegistered: boolean;
  hasChildren: boolean;
}

export interface BrowseResult {
  currentPath: string;
  rootPath: string;
  parentPath?: string | null;
  roots: string[];
  entries: BrowseEntry[];
}

export interface RegisterWorktreePayload {
  worktreePath: string;
  slug?: string;
  displayName?: string;
  configMode: "MIRROR" | "ISOLATED";
  enabled: boolean;
  uiPluginOverride: boolean;
}

export interface UpdateWorktreePayload {
  slug?: string;
  displayName?: string;
  configMode: "MIRROR" | "ISOLATED";
  enabled: boolean;
  uiPluginOverride: boolean;
}

const BASE = "/apis/console.api.worktree.roozen.top/v1alpha1";

export const worktreeApi = {
  list: () => axiosInstance.get<WorktreeListResponse>(`${BASE}/worktrees`),
  browse: (path?: string) =>
    axiosInstance.get<BrowseResult>(`${BASE}/worktrees/browse`, {
      params: path ? { path } : undefined,
    }),
  scan: () => axiosInstance.post<ScanResult>(`${BASE}/worktrees/scan`),
  register: (payload: RegisterWorktreePayload) =>
    axiosInstance.post<ThemeWorktree>(`${BASE}/worktrees`, payload),
  update: (name: string, payload: UpdateWorktreePayload) =>
    axiosInstance.put<ThemeWorktree>(`${BASE}/worktrees/${encodeURIComponent(name)}`, payload),
  remove: (name: string) =>
    axiosInstance.delete(`${BASE}/worktrees/${encodeURIComponent(name)}`),
  reload: (name: string) =>
    axiosInstance.post<ThemeWorktree>(`${BASE}/worktrees/${encodeURIComponent(name)}/reload`),
  syncConfig: (name: string) =>
    axiosInstance.post<SyncConfigResult>(`${BASE}/worktrees/${encodeURIComponent(name)}/sync-config`),
  cleanup: () =>
    axiosInstance.post<{ removed: number }>(`${BASE}/worktrees/cleanup`),
  syncConfigAll: () =>
    axiosInstance.post<BatchResult>(`${BASE}/worktrees/sync-config-all`),
  reloadAll: () =>
    axiosInstance.post<BatchResult>(`${BASE}/worktrees/reload-all`),
};
