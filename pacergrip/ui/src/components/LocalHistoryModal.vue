<script lang="ts">
export interface LocalHistorySnapshot {
  id: string;
  docKey: string;
  docTitle: string;
  content: string;
  createdAt: number;
  label?: string;
  source: 'auto' | 'save' | 'manual' | 'run';
  lineCount: number;
  charCount: number;
}

export interface LineDiffRow {
  kind: 'equal' | 'add' | 'del';
  oldLine: number | null;
  newLine: number | null;
  text: string;
}

const LOCAL_HISTORY_STORAGE_KEY = 'pacer.localHistorySnapshots.v1';
const MAX_SNAPSHOTS_PER_DOC = 40;
const MAX_TOTAL_SNAPSHOTS = 180;
const MAX_SNAPSHOT_CHARS = 120_000;

const memoryStore: Record<string, LocalHistorySnapshot[]> = {};

function readAllStoredSnapshots(): Record<string, LocalHistorySnapshot[]> {
  try {
    if (typeof localStorage === 'undefined') return { ...memoryStore };
    const raw = localStorage.getItem(LOCAL_HISTORY_STORAGE_KEY);
    if (!raw) return { ...memoryStore };
    const parsed = JSON.parse(raw) as Record<string, LocalHistorySnapshot[]>;
    if (!parsed || typeof parsed !== 'object') return { ...memoryStore };
    for (const [k, list] of Object.entries(parsed)) {
      if (Array.isArray(list)) {
        memoryStore[k] = list;
      }
    }
    return { ...memoryStore };
  } catch {
    return { ...memoryStore };
  }
}

function writeAllStoredSnapshots(data: Record<string, LocalHistorySnapshot[]>): void {
  // Keep global count bounded
  const all: LocalHistorySnapshot[] = [];
  for (const list of Object.values(data)) {
    all.push(...list);
  }
  if (all.length > MAX_TOTAL_SNAPSHOTS) {
    all.sort((a, b) => b.createdAt - a.createdAt);
    const keepIds = new Set(all.slice(0, MAX_TOTAL_SNAPSHOTS).map((x) => x.id));
    for (const key of Object.keys(data)) {
      data[key] = data[key].filter((item) => keepIds.has(item.id));
      if (data[key].length === 0) delete data[key];
    }
  }

  for (const k of Object.keys(memoryStore)) delete memoryStore[k];
  Object.assign(memoryStore, data);

  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(LOCAL_HISTORY_STORAGE_KEY, JSON.stringify(data));
    }
  } catch {
    // Quota exceeded: trim oldest half and retry once
    const flat: LocalHistorySnapshot[] = [];
    for (const list of Object.values(data)) flat.push(...list);
    flat.sort((a, b) => b.createdAt - a.createdAt);
    const trimmedMap: Record<string, LocalHistorySnapshot[]> = {};
    for (const snap of flat.slice(0, Math.max(20, Math.floor(flat.length / 2)))) {
      if (!trimmedMap[snap.docKey]) trimmedMap[snap.docKey] = [];
      trimmedMap[snap.docKey].push(snap);
    }
    try {
      localStorage.setItem(LOCAL_HISTORY_STORAGE_KEY, JSON.stringify(trimmedMap));
    } catch {
      // Keep in-memory store intact
    }
  }
}

export function listLocalHistorySnapshots(docKey: string): LocalHistorySnapshot[] {
  const all = readAllStoredSnapshots();
  return [...(all[docKey] ?? [])].sort((a, b) => b.createdAt - a.createdAt);
}

export function recordLocalHistorySnapshot(
  docKey: string,
  content: string,
  opts: {
    docTitle?: string;
    label?: string;
    source?: 'auto' | 'save' | 'manual' | 'run';
    maxPerDoc?: number;
  } = {},
): LocalHistorySnapshot | null {
  if (!docKey || content.length > MAX_SNAPSHOT_CHARS) return null;
  const all = readAllStoredSnapshots();
  const list = all[docKey] ? [...all[docKey]] : [];
  list.sort((a, b) => b.createdAt - a.createdAt);

  const label = opts.label?.trim() || undefined;
  const latest = list[0];
  if (latest && latest.content === content && !label) {
    return latest;
  }

  const snap: LocalHistorySnapshot = {
    id: `lh-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`,
    docKey,
    docTitle: opts.docTitle || docKey,
    content,
    createdAt: Date.now(),
    label,
    source: opts.source ?? 'auto',
    lineCount: content ? content.split(/\r?\n/).length : 0,
    charCount: content.length,
  };

  list.unshift(snap);
  all[docKey] = list.slice(0, opts.maxPerDoc ?? MAX_SNAPSHOTS_PER_DOC);
  writeAllStoredSnapshots(all);
  return snap;
}

export function updateLocalHistoryLabel(
  docKey: string,
  snapshotId: string,
  label: string,
): LocalHistorySnapshot[] {
  const all = readAllStoredSnapshots();
  const list = all[docKey] ? [...all[docKey]] : [];
  for (const item of list) {
    if (item.id === snapshotId) {
      item.label = label.trim() || undefined;
      break;
    }
  }
  all[docKey] = list;
  writeAllStoredSnapshots(all);
  return [...list].sort((a, b) => b.createdAt - a.createdAt);
}

export function deleteLocalHistorySnapshot(
  docKey: string,
  snapshotId: string,
): LocalHistorySnapshot[] {
  const all = readAllStoredSnapshots();
  const next = (all[docKey] ?? []).filter((item) => item.id !== snapshotId);
  if (next.length > 0) all[docKey] = next;
  else delete all[docKey];
  writeAllStoredSnapshots(all);
  return [...next].sort((a, b) => b.createdAt - a.createdAt);
}

/**
 * Computes line-level Myers/LCS diff between `oldText` and `newText` with graceful fallback for huge files.
 */
export function computeLineDiff(oldText: string, newText: string): LineDiffRow[] {
  const oldLines = oldText ? oldText.split(/\r?\n/) : [];
  const newLines = newText ? newText.split(/\r?\n/) : [];
  const m = oldLines.length;
  const n = newLines.length;

  // Trim shared prefix & suffix to speed up LCS dramatically
  let prefix = 0;
  while (prefix < m && prefix < n && oldLines[prefix] === newLines[prefix]) {
    prefix += 1;
  }
  let suffix = 0;
  while (
    suffix < m - prefix &&
    suffix < n - prefix &&
    oldLines[m - 1 - suffix] === newLines[n - 1 - suffix]
  ) {
    suffix += 1;
  }

  const rows: LineDiffRow[] = [];
  for (let i = 0; i < prefix; i += 1) {
    rows.push({ kind: 'equal', oldLine: i + 1, newLine: i + 1, text: oldLines[i] });
  }

  const midOld = oldLines.slice(prefix, m - suffix);
  const midNew = newLines.slice(prefix, n - suffix);
  const om = midOld.length;
  const nn = midNew.length;

  if (om * nn <= 200_000) {
    const dp: Int32Array[] = Array.from({ length: om + 1 }, () => new Int32Array(nn + 1));
    for (let i = om - 1; i >= 0; i -= 1) {
      for (let j = nn - 1; j >= 0; j -= 1) {
        if (midOld[i] === midNew[j]) {
          dp[i][j] = dp[i + 1][j + 1] + 1;
        } else {
          dp[i][j] = dp[i + 1][j] >= dp[i][j + 1] ? dp[i + 1][j] : dp[i][j + 1];
        }
      }
    }
    let i = 0;
    let j = 0;
    while (i < om || j < nn) {
      if (i < om && j < nn && midOld[i] === midNew[j]) {
        rows.push({
          kind: 'equal',
          oldLine: prefix + i + 1,
          newLine: prefix + j + 1,
          text: midOld[i],
        });
        i += 1;
        j += 1;
      } else if (j < nn && (i === om || dp[i][j + 1] >= dp[i + 1][j])) {
        rows.push({
          kind: 'add',
          oldLine: null,
          newLine: prefix + j + 1,
          text: midNew[j],
        });
        j += 1;
      } else {
        rows.push({
          kind: 'del',
          oldLine: prefix + i + 1,
          newLine: null,
          text: midOld[i],
        });
        i += 1;
      }
    }
  } else {
    for (let i = 0; i < om; i += 1) {
      rows.push({ kind: 'del', oldLine: prefix + i + 1, newLine: null, text: midOld[i] });
    }
    for (let j = 0; j < nn; j += 1) {
      rows.push({ kind: 'add', oldLine: null, newLine: prefix + j + 1, text: midNew[j] });
    }
  }

  for (let s = 0; s < suffix; s += 1) {
    const oi = m - suffix + s;
    const ni = n - suffix + s;
    rows.push({ kind: 'equal', oldLine: oi + 1, newLine: ni + 1, text: oldLines[oi] });
  }

  return rows;
}
</script>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';

const props = defineProps<{
  visible: boolean;
  docKey: string;
  docTitle?: string;
  currentContent: string;
  snapshots?: LocalHistorySnapshot[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'restore', content: string): void;
  (e: 'copy', content: string): void;
  (e: 'snapshot-saved', snapshot: LocalHistorySnapshot): void;
}>();

const internalSnapshots = ref<LocalHistorySnapshot[]>([]);
const selectedId = ref<string>('');
const filterQuery = ref('');
const newLabelText = ref('');
const compareMode = ref<'vs-current' | 'vs-prev' | 'raw'>('vs-current');
const editingLabelId = ref<string | null>(null);
const editingLabelDraft = ref('');
const copiedTip = ref(false);

const activeSnapshots = computed<LocalHistorySnapshot[]>(() => {
  const source = props.snapshots ? [...props.snapshots] : internalSnapshots.value;
  source.sort((a, b) => b.createdAt - a.createdAt);
  const q = filterQuery.value.trim().toLowerCase();
  if (!q) return source;
  return source.filter(
    (s) =>
      (s.label && s.label.toLowerCase().includes(q)) ||
      s.content.toLowerCase().includes(q) ||
      sourceLabel(s.source).toLowerCase().includes(q),
  );
});

const selectedSnapshot = computed<LocalHistorySnapshot | null>(() => {
  return activeSnapshots.value.find((s) => s.id === selectedId.value) ?? activeSnapshots.value[0] ?? null;
});

const previousSnapshot = computed<LocalHistorySnapshot | null>(() => {
  if (!selectedSnapshot.value) return null;
  const idx = activeSnapshots.value.findIndex((s) => s.id === selectedSnapshot.value!.id);
  if (idx < 0 || idx + 1 >= activeSnapshots.value.length) return null;
  return activeSnapshots.value[idx + 1];
});

const diffRows = computed<LineDiffRow[]>(() => {
  const snap = selectedSnapshot.value;
  if (!snap) return [];
  if (compareMode.value === 'raw') {
    return snap.content.split(/\r?\n/).map((line, idx) => ({
      kind: 'equal' as const,
      oldLine: idx + 1,
      newLine: idx + 1,
      text: line,
    }));
  }
  if (compareMode.value === 'vs-prev') {
    return computeLineDiff(previousSnapshot.value?.content ?? '', snap.content);
  }
  return computeLineDiff(snap.content, props.currentContent);
});

const diffStats = computed(() => {
  let added = 0;
  let removed = 0;
  for (const r of diffRows.value) {
    if (r.kind === 'add') added += 1;
    else if (r.kind === 'del') removed += 1;
  }
  return { added, removed };
});

function refreshFromStorage() {
  if (!props.docKey) {
    internalSnapshots.value = [];
    return;
  }
  internalSnapshots.value = listLocalHistorySnapshots(props.docKey);
  if (
    internalSnapshots.value.length > 0 &&
    !internalSnapshots.value.some((s) => s.id === selectedId.value)
  ) {
    selectedId.value = internalSnapshots.value[0].id;
  }
}

watch(
  () => [props.visible, props.docKey] as const,
  ([vis]) => {
    if (!vis) return;
    refreshFromStorage();
    editingLabelId.value = null;
    copiedTip.value = false;
  },
  { immediate: true },
);

function sourceLabel(src: LocalHistorySnapshot['source']): string {
  if (src === 'manual') return '标签快照';
  if (src === 'save') return '保存';
  if (src === 'run') return '执行前';
  return '自动';
}

function formatTime(ts: number): string {
  const d = new Date(ts);
  const pad = (n: number) => String(n).padStart(2, '0');
  const now = new Date();
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate();
  if (sameDay) {
    return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function handleSaveLabeledSnapshot() {
  if (!props.docKey) return;
  const label = newLabelText.value.trim() || `手动快照 ${formatTime(Date.now())}`;
  const snap = recordLocalHistorySnapshot(props.docKey, props.currentContent, {
    docTitle: props.docTitle || props.docKey,
    label,
    source: 'manual',
  });
  if (snap) {
    newLabelText.value = '';
    refreshFromStorage();
    selectedId.value = snap.id;
    emit('snapshot-saved', snap);
  }
}

function beginEditLabel(snap: LocalHistorySnapshot) {
  editingLabelId.value = snap.id;
  editingLabelDraft.value = snap.label || '';
}

function saveEditLabel(snap: LocalHistorySnapshot) {
  internalSnapshots.value = updateLocalHistoryLabel(props.docKey, snap.id, editingLabelDraft.value);
  editingLabelId.value = null;
}

function removeSnapshot(snap: LocalHistorySnapshot) {
  internalSnapshots.value = deleteLocalHistorySnapshot(props.docKey, snap.id);
  if (selectedId.value === snap.id) {
    selectedId.value = internalSnapshots.value[0]?.id ?? '';
  }
}

async function handleCopySnapshot() {
  const snap = selectedSnapshot.value;
  if (!snap) return;
  try {
    await navigator.clipboard?.writeText(snap.content);
  } catch {
    // Fallback to parent
  }
  copiedTip.value = true;
  emit('copy', snap.content);
  window.setTimeout(() => {
    copiedTip.value = false;
  }, 1500);
}

function handleRestoreSnapshot() {
  const snap = selectedSnapshot.value;
  if (!snap) return;
  // Save a safety snapshot of current content before restoring
  recordLocalHistorySnapshot(props.docKey, props.currentContent, {
    docTitle: props.docTitle || props.docKey,
    label: '恢复前自动备份',
    source: 'auto',
  });
  emit('restore', snap.content);
  emit('close');
}
</script>

<template>
  <div
    v-if="visible"
    class="lh-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label="本地编辑历史"
    @keydown.esc.prevent="emit('close')"
    @mousedown.self="emit('close')"
  >
    <div class="lh-modal">
      <header class="lh-header">
        <div class="lh-header-left">
          <span class="lh-title">本地编辑历史</span>
          <span class="lh-doc-pill" :title="docKey">{{ docTitle || docKey || '未命名脚本' }}</span>
          <span class="lh-count">{{ activeSnapshots.length }} 个版本</span>
        </div>
        <div class="lh-header-right">
          <div class="lh-label-creator">
            <input
              v-model="newLabelText"
              class="lh-input"
              placeholder="输入快照标签注释（如：上线前版本）..."
              maxlength="60"
              @keydown.enter.prevent="handleSaveLabeledSnapshot"
            />
            <button type="button" class="lh-btn lh-btn-primary" @click="handleSaveLabeledSnapshot">
              + 保存快照
            </button>
          </div>
          <button type="button" class="lh-close-btn" aria-label="关闭" @click="emit('close')">
            ×
          </button>
        </div>
      </header>

      <div class="lh-main">
        <!-- Left Timeline -->
        <aside class="lh-timeline">
          <div class="lh-search-box">
            <input
              v-model="filterQuery"
              class="lh-search-input"
              placeholder="搜索历史标签或 SQL 片段..."
            />
          </div>

          <div v-if="activeSnapshots.length === 0" class="lh-empty-list">
            暂无本地快照。编辑或点击右上角「+ 保存快照」即可记录版本时间轴。
          </div>

          <div v-else class="lh-list-scroll">
            <div
              v-for="snap in activeSnapshots"
              :key="snap.id"
              class="lh-item"
              :class="{ active: selectedSnapshot?.id === snap.id }"
              @click="selectedId = snap.id"
            >
              <div class="lh-item-top">
                <span class="lh-time">{{ formatTime(snap.createdAt) }}</span>
                <span class="lh-src-badge" :class="`is-${snap.source}`">
                  {{ sourceLabel(snap.source) }}
                </span>
              </div>

              <div v-if="editingLabelId === snap.id" class="lh-inline-edit" @click.stop>
                <input
                  v-model="editingLabelDraft"
                  class="lh-inline-input"
                  placeholder="标签说明..."
                  @keydown.enter.prevent="saveEditLabel(snap)"
                  @keydown.esc.prevent="editingLabelId = null"
                />
                <button type="button" class="lh-mini-btn" @click="saveEditLabel(snap)">保存</button>
              </div>
              <div v-else-if="snap.label" class="lh-item-label" :title="snap.label">
                {{ snap.label }}
              </div>

              <div class="lh-item-meta">
                <span>{{ snap.lineCount }} 行 · {{ snap.charCount }} 字符</span>
                <span class="lh-item-ops" @click.stop>
                  <button
                    type="button"
                    class="lh-mini-btn"
                    title="添加或修改标签注释"
                    @click="beginEditLabel(snap)"
                  >
                    标签
                  </button>
                  <button
                    type="button"
                    class="lh-mini-btn danger"
                    title="删除此快照"
                    @click="removeSnapshot(snap)"
                  >
                    删
                  </button>
                </span>
              </div>
            </div>
          </div>
        </aside>

        <!-- Right Diff Viewer -->
        <section class="lh-diff-pane">
          <div class="lh-diff-toolbar">
            <div class="lh-mode-tabs">
              <button
                type="button"
                class="lh-tab-btn"
                :class="{ active: compareMode === 'vs-current' }"
                @click="compareMode = 'vs-current'"
              >
                快照 → 当前编辑器
              </button>
              <button
                type="button"
                class="lh-tab-btn"
                :class="{ active: compareMode === 'vs-prev' }"
                @click="compareMode = 'vs-prev'"
              >
                相对上一版本变动
              </button>
              <button
                type="button"
                class="lh-tab-btn"
                :class="{ active: compareMode === 'raw' }"
                @click="compareMode = 'raw'"
              >
                纯快照源码
              </button>
            </div>
            <div v-if="selectedSnapshot && compareMode !== 'raw'" class="lh-diff-stats">
              <span class="lh-stat-add">+{{ diffStats.added }} 新增</span>
              <span class="lh-stat-del">-{{ diffStats.removed }} 删除</span>
            </div>
          </div>

          <div v-if="!selectedSnapshot" class="lh-empty-diff">
            选择左侧任意历史版本，即可逐行查看增删差异或一键恢复。
          </div>

          <div v-else class="lh-diff-scroll">
            <table class="lh-diff-table">
              <tbody>
                <tr
                  v-for="(row, idx) in diffRows"
                  :key="idx"
                  class="lh-diff-row"
                  :class="`is-${row.kind}`"
                >
                  <td class="lh-ln">{{ row.oldLine ?? '' }}</td>
                  <td class="lh-ln">{{ row.newLine ?? '' }}</td>
                  <td class="lh-sign">
                    {{ row.kind === 'add' ? '+' : row.kind === 'del' ? '-' : ' ' }}
                  </td>
                  <td class="lh-code">{{ row.text || ' ' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </div>

      <footer class="lh-footer">
        <span class="lh-footer-note">
          恢复版本前会自动为当前编辑器内容留存一份「恢复前自动备份」快照，随时可撤销。
        </span>
        <div class="lh-footer-actions">
          <button type="button" class="lh-btn" :disabled="!selectedSnapshot" @click="handleCopySnapshot">
            {{ copiedTip ? '已复制快照' : '复制到剪贴板' }}
          </button>
          <button
            type="button"
            class="lh-btn lh-btn-primary"
            :disabled="!selectedSnapshot"
            @click="handleRestoreSnapshot"
          >
            恢复此历史版本
          </button>
        </div>
      </footer>
    </div>
  </div>
</template>

<style scoped>
.lh-backdrop {
  position: fixed;
  inset: 0;
  z-index: 120;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(10, 14, 22, 0.48);
  padding: 18px;
}

.lh-modal {
  width: min(1040px, 95vw);
  height: min(720px, 88vh);
  display: flex;
  flex-direction: column;
  border-radius: 10px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-sheet);
  color: var(--text-primary);
  overflow: hidden;
}

.lh-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.lh-header-left,
.lh-header-right,
.lh-label-creator {
  display: flex;
  align-items: center;
  gap: 8px;
}

.lh-title {
  font-size: 14px;
  font-weight: 600;
}

.lh-doc-pill {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 2px 8px;
  border-radius: 5px;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.lh-count {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.lh-input {
  width: 230px;
  height: 28px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12px;
}

.lh-close-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 17px;
  cursor: pointer;
}

.lh-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.lh-main {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 290px minmax(0, 1fr);
}

.lh-timeline {
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.lh-search-box {
  padding: 8px;
  border-bottom: 1px solid var(--border);
}

.lh-search-input {
  width: 100%;
  height: 28px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12px;
}

.lh-list-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 6px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.lh-empty-list,
.lh-empty-diff {
  padding: 24px 16px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12.5px;
}

.lh-item {
  padding: 8px 10px;
  border-radius: 7px;
  border: 1px solid transparent;
  background: var(--bg-surface, var(--bg-island));
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.lh-item:hover {
  border-color: var(--border-control);
}

.lh-item.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.lh-item-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.lh-time {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
}

.lh-src-badge {
  font-size: 10.5px;
  padding: 0 6px;
  border-radius: 999px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.lh-src-badge.is-manual {
  background: var(--accent-soft);
  color: var(--accent);
}

.lh-src-badge.is-save {
  background: var(--dev-bg);
  color: var(--dev);
}

.lh-src-badge.is-run {
  background: var(--test-bg);
  color: var(--test);
}

.lh-item-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.lh-item-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-secondary);
}

.lh-item-ops {
  display: inline-flex;
  gap: 4px;
}

.lh-inline-edit {
  display: flex;
  gap: 4px;
}

.lh-inline-input {
  flex: 1;
  min-width: 0;
  height: 22px;
  padding: 0 6px;
  border-radius: 4px;
  border: 1px solid var(--accent);
  background: var(--bg-editor);
  color: var(--text-primary);
  font-size: 11.5px;
}

.lh-mini-btn {
  padding: 1px 6px;
  border-radius: 4px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  color: var(--text-secondary);
  font-size: 10.5px;
  cursor: pointer;
}

.lh-mini-btn:hover {
  color: var(--text-primary);
  border-color: var(--accent);
}

.lh-mini-btn.danger:hover {
  color: var(--prod);
  border-color: var(--prod);
}

.lh-diff-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--bg-editor);
}

.lh-diff-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised);
}

.lh-mode-tabs {
  display: inline-flex;
  gap: 4px;
}

.lh-tab-btn {
  padding: 4px 9px;
  border-radius: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
}

.lh-tab-btn.active {
  background: var(--bg-editor);
  border-color: var(--border-control);
  color: var(--text-primary);
  font-weight: 600;
}

.lh-diff-stats {
  display: inline-flex;
  gap: 8px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 600;
}

.lh-stat-add {
  color: var(--dev);
}

.lh-stat-del {
  color: var(--prod);
}

.lh-diff-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.lh-diff-table {
  width: 100%;
  border-collapse: collapse;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
}

.lh-diff-row.is-add {
  background: color-mix(in srgb, var(--dev) 14%, transparent);
}

.lh-diff-row.is-del {
  background: color-mix(in srgb, var(--prod) 14%, transparent);
}

.lh-ln {
  width: 40px;
  padding: 0 6px;
  text-align: right;
  color: var(--text-muted, var(--text-secondary));
  user-select: none;
  border-right: 1px solid var(--border-subtle, var(--border));
}

.lh-sign {
  width: 20px;
  text-align: center;
  font-weight: 700;
  user-select: none;
}

.lh-diff-row.is-add .lh-sign {
  color: var(--dev);
}

.lh-diff-row.is-del .lh-sign {
  color: var(--prod);
}

.lh-code {
  padding: 0 10px;
  white-space: pre;
  tab-size: 2;
}

.lh-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.lh-footer-note {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.lh-footer-actions {
  display: flex;
  gap: 8px;
}

.lh-btn {
  height: 28px;
  padding: 0 12px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
}

.lh-btn:hover:not(:disabled) {
  background: var(--bg-hover);
}

.lh-btn-primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 500;
}

.lh-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
</style>
