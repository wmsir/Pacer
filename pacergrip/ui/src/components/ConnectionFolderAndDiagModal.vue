<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  exportRedactedDiagnosticBundle,
  type ConnectionProfile,
  type DiagnosticBundleExportResultDto,
} from '../api/ipc';
import { downloadTextFile } from '../utils/sqlTools';
import {
  ENV_RIBBON_COLORS,
  groupProfilesByFolderPath,
  loadConnectionColorRibbonMap,
  loadConnectionFolderMap,
  saveConnectionColorRibbon,
  saveConnectionFolderAssignment,
  type ConnectionFolderNode,
} from '../utils/zenithStudioTools';

export type ConnectionFolderDiagTab = 'folders' | 'diagnostic';

const props = defineProps<{
  visible: boolean;
  initialTab?: ConnectionFolderDiagTab;
  connections: ConnectionProfile[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'folders-updated'): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const activeTab = ref<ConnectionFolderDiagTab>('folders');
const folderDrafts = reactive<Record<string, string>>({});
const ribbonDrafts = reactive<Record<string, string>>({});
const batchFolderPath = ref('生产核心/交易库');
const selectedProfileIds = ref<Set<string>>(new Set());

const RIBBON_SWATCHES = [
  { label: '按环境默认', value: '' },
  { label: '生产红', value: ENV_RIBBON_COLORS.PROD },
  { label: '预发琥珀', value: ENV_RIBBON_COLORS.UAT },
  { label: '测试蓝', value: ENV_RIBBON_COLORS.TEST },
  { label: '开发绿', value: ENV_RIBBON_COLORS.DEV },
  { label: '紫罗兰', value: '#8b5cf6' },
  { label: '青碧', value: '#06b6d4' },
];

// Diagnostic bundle state
const diagIncludeErrors = ref(true);
const diagIncludeDrivers = ref(true);
const diagBusy = ref(false);
const diagError = ref('');
const diagResult = ref<DiagnosticBundleExportResultDto | null>(null);

function hydrateDrafts() {
  const fMap = loadConnectionFolderMap();
  const cMap = loadConnectionColorRibbonMap();
  for (const k of Object.keys(folderDrafts)) delete folderDrafts[k];
  for (const k of Object.keys(ribbonDrafts)) delete ribbonDrafts[k];
  for (const p of props.connections) {
    folderDrafts[p.id] = fMap[p.id] ?? p.resourceGroups?.[0] ?? '';
    ribbonDrafts[p.id] = cMap[p.id] ?? p.color ?? '';
  }
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    hydrateDrafts();
    selectedProfileIds.value = new Set();
  },
  { immediate: true },
);

const previewTree = computed(() =>
  groupProfilesByFolderPath(props.connections, folderDrafts, ribbonDrafts),
);

interface FlatFolderRow {
  path: string;
  name: string;
  depth: number;
  totalCount: number;
  envRibbonColor: string;
  profileNames: string[];
}

const flattenedPreviewFolders = computed<FlatFolderRow[]>(() => {
  const out: FlatFolderRow[] = [];
  function walk(nodes: ConnectionFolderNode[]) {
    for (const n of nodes) {
      out.push({
        path: n.path,
        name: n.name,
        depth: n.depth,
        totalCount: n.totalCount,
        envRibbonColor: n.envRibbonColor,
        profileNames: n.profiles.map((p) => p.name),
      });
      if (n.children.length > 0) walk(n.children);
    }
  }
  walk(previewTree.value.folders);
  return out;
});

function toggleProfileSelection(id: string) {
  const next = new Set(selectedProfileIds.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  selectedProfileIds.value = next;
}

function applyBatchFolder() {
  if (selectedProfileIds.value.size === 0) {
    emit('notify', '请先勾选至少一个连接实例', true);
    return;
  }
  for (const id of selectedProfileIds.value) {
    folderDrafts[id] = batchFolderPath.value.trim();
  }
  saveAllFolderChanges();
}

function saveSingleProfile(id: string) {
  saveConnectionFolderAssignment(id, folderDrafts[id] ?? '');
  saveConnectionColorRibbon(id, ribbonDrafts[id] ?? '');
  emit('folders-updated');
  emit('notify', '已更新连接目录与环境色标');
}

function saveAllFolderChanges() {
  for (const p of props.connections) {
    saveConnectionFolderAssignment(p.id, folderDrafts[p.id] ?? '');
    saveConnectionColorRibbon(p.id, ribbonDrafts[p.id] ?? '');
  }
  emit('folders-updated');
  emit('notify', `已保存全部 ${props.connections.length} 个连接的多级目录分组`);
}

async function generateDiagnosticBundle() {
  diagBusy.value = true;
  diagError.value = '';
  try {
    const res = await exportRedactedDiagnosticBundle({
      outputPath: null,
      includeRecentErrors: diagIncludeErrors.value,
      includeDriverStatus: diagIncludeDrivers.value,
    });
    diagResult.value = res;
    emit('notify', res.summary || `已生成脱敏诊断包（拦截脱敏 ${res.redactedSecretHits} 处）`);
  } catch (err) {
    diagError.value = String(err);
  } finally {
    diagBusy.value = false;
  }
}

function downloadDiagnosticBundle() {
  if (!diagResult.value?.bundleJson) return;
  const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-');
  downloadTextFile(
    `pacer-studio-${stamp}.pacer-diag`,
    diagResult.value.bundleJson,
    'application/json;charset=utf-8',
  );
  emit('notify', '已下载脱敏诊断包 (.pacer-diag)');
}

async function copyDiagnosticBundle() {
  if (!diagResult.value?.bundleJson) return;
  try {
    await navigator.clipboard.writeText(diagResult.value.bundleJson);
    emit('notify', '已复制脱敏诊断包 JSON');
  } catch {
    emit('notify', '复制失败', true);
  }
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div
      class="modal-card cfda-card"
      role="dialog"
      aria-modal="true"
      aria-label="多级连接目录分组与脱敏诊断包"
    >
      <div class="modal-header">
        <div class="cfda-head-left">
          <strong>多级连接目录整理 · 脱敏诊断包 (.pacer-diag)</strong>
          <div class="cfda-tabs">
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': activeTab === 'folders' }"
              @click="activeTab = 'folders'"
            >
              多级连接文件夹分组
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': activeTab === 'diagnostic' }"
              @click="activeTab = 'diagnostic'"
            >
              一键脱敏诊断包 (.pacer-diag)
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭弹窗" @click="emit('close')">
          ×
        </button>
      </div>

      <div class="cfda-body">
        <!-- Tab 1: Connection Folder Groups -->
        <template v-if="activeTab === 'folders'">
          <div class="cfda-batch-bar">
            <span class="cfda-hint">支持使用 <code>/</code> 划分任意层级目录（如 <code>生产核心/交易库</code>、<code>分析集群/BI只读</code>）：</span>
            <div class="cfda-row">
              <input
                v-model="batchFolderPath"
                class="field"
                style="width: 220px"
                placeholder="输入目录路径，如 生产核心/交易库"
              />
              <button
                type="button"
                class="btn btn-sm"
                :disabled="selectedProfileIds.size === 0"
                @click="applyBatchFolder"
              >
                批量归入已选 ({{ selectedProfileIds.size }})
              </button>
              <button type="button" class="btn btn-sm btn-primary" @click="saveAllFolderChanges">
                保存全部更改
              </button>
            </div>
          </div>

          <div class="cfda-split">
            <div class="cfda-table-pane">
              <table class="dg-grid">
                <thead>
                  <tr>
                    <th style="width: 30px" />
                    <th>连接名称</th>
                    <th>环境</th>
                    <th>多级目录路径 (/)</th>
                    <th>色带标记</th>
                    <th style="width: 68px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="p in connections" :key="p.id">
                    <td>
                      <input
                        type="checkbox"
                        :checked="selectedProfileIds.has(p.id)"
                        @change="toggleProfileSelection(p.id)"
                      />
                    </td>
                    <td><strong>{{ p.name }}</strong></td>
                    <td>
                      <span class="pill" :class="p.env === 'PROD' ? 'pill-prod' : 'pill-test'">
                        {{ p.env }}
                      </span>
                    </td>
                    <td>
                      <input
                        v-model="folderDrafts[p.id]"
                        class="field"
                        placeholder="留空则平铺在项目根级"
                      />
                    </td>
                    <td>
                      <select v-model="ribbonDrafts[p.id]" class="field">
                        <option v-for="sw in RIBBON_SWATCHES" :key="sw.label" :value="sw.value">
                          {{ sw.label }}
                        </option>
                      </select>
                    </td>
                    <td>
                      <button type="button" class="btn btn-sm" @click="saveSingleProfile(p.id)">
                        应用
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div class="cfda-preview-pane">
              <div class="cfda-preview-title">实时目录树预览 ({{ previewTree.allFolderPaths.length }} 个目录)</div>
              <div v-if="flattenedPreviewFolders.length === 0" class="cfda-empty">
                当前所有连接均位于项目根级，填入目录路径即可即时预览树形层级。
              </div>
              <div
                v-for="f in flattenedPreviewFolders"
                :key="f.path"
                class="cfda-folder-node"
                :style="{ paddingLeft: `${8 + f.depth * 14}px`, borderLeftColor: f.envRibbonColor }"
              >
                <div class="cfda-folder-head">
                  <strong>{{ f.name }}</strong>
                  <span class="pill pill-neutral">{{ f.totalCount }}</span>
                </div>
                <div v-if="f.profileNames.length > 0" class="cfda-folder-items">
                  {{ f.profileNames.join(' · ') }}
                </div>
              </div>
              <div v-if="previewTree.rootProfiles.length > 0" class="cfda-root-note">
                未分组根级连接：{{ previewTree.rootProfiles.length }} 个
              </div>
            </div>
          </div>
        </template>

        <!-- Tab 2: Redacted Diagnostic Bundle (.pacer-diag) -->
        <template v-else>
          <div class="cfda-diag-hero">
            <p>
              一键收集连接拓扑摘要、驱动加载状态与最近运行错误日志，<strong>自动全量擦除密码、私钥、Token、Bearer 与连接口令</strong>，仅导出可安全用于排障的 <code>.pacer-diag</code> 脱敏诊断包。
            </p>
            <div class="cfda-row">
              <label class="cfda-check">
                <input v-model="diagIncludeErrors" type="checkbox" />
                <span>包含近期脱敏错误日志</span>
              </label>
              <label class="cfda-check">
                <input v-model="diagIncludeDrivers" type="checkbox" />
                <span>包含本地驱动状态诊断</span>
              </label>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="diagBusy"
                @click="generateDiagnosticBundle"
              >
                {{ diagBusy ? '正在采集并脱敏...' : '一键生成脱敏诊断包' }}
              </button>
            </div>
          </div>

          <div v-if="diagError" class="cfda-err">{{ diagError }}</div>

          <div v-if="diagResult" class="cfda-diag-result">
            <div class="cfda-diag-stats">
              <span class="pill pill-dev">已脱敏敏感命中: {{ diagResult.redactedSecretHits }} 处</span>
              <span class="pill pill-neutral">纳管连接: {{ diagResult.connectionCount }}</span>
              <span class="pill pill-neutral">错误记录: {{ diagResult.recentErrorCount }}</span>
              <div class="cfda-row" style="margin-left: auto">
                <button type="button" class="btn btn-sm" @click="copyDiagnosticBundle">复制 JSON</button>
                <button type="button" class="btn btn-sm btn-primary" @click="downloadDiagnosticBundle">
                  下载 .pacer-diag 文件
                </button>
              </div>
            </div>
            <div class="cfda-hint">{{ diagResult.summary }}</div>
            <pre class="cfda-diag-pre">{{ diagResult.bundleJson }}</pre>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.cfda-card {
  width: min(940px, 95vw);
  max-height: 86vh;
  display: flex;
  flex-direction: column;
}

.cfda-head-left,
.cfda-tabs,
.cfda-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.cfda-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.cfda-batch-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}

.cfda-hint {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.cfda-split {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(240px, 1fr);
  gap: 10px;
  min-height: 300px;
}

.cfda-table-pane {
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 6px;
}

.cfda-preview-pane {
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-chrome);
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  overflow: auto;
}

.cfda-preview-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--text-secondary);
}

.cfda-folder-node {
  border-left: 3px solid var(--accent);
  background: var(--bg-editor);
  border-radius: 4px;
  padding: 5px 8px;
}

.cfda-folder-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
}

.cfda-folder-items {
  margin-top: 2px;
  font-size: 11px;
  color: var(--text-secondary);
}

.cfda-root-note,
.cfda-empty {
  font-size: 11.5px;
  color: var(--text-muted);
  padding: 8px 4px;
}

.cfda-diag-hero {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 12px;
}

.cfda-diag-hero p {
  margin: 0;
  line-height: 1.6;
}

.cfda-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
}

.cfda-err {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
}

.cfda-diag-result {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cfda-diag-stats {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.cfda-diag-pre {
  margin: 0;
  max-height: 300px;
  overflow: auto;
  padding: 10px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
