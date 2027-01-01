<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  formatResultCompareMarkdown,
  formatResultCompareTsv,
  type ResultCompareMode,
  type ResultCompareRowDiff,
  type ResultCompareRowStatus,
} from '../utils/gridPivotTools';
import { compareResultSetsWithTolerance } from '../utils/datagripWorkbenchTools';
import { downloadTextFile } from '../utils/sqlTools';

export interface CompareResultTabLike {
  id: string;
  title: string;
  profileName: string;
  dbName: string;
  primaryKeys: string[];
  columns: string[];
  rows: Record<string, unknown>[];
}

const props = defineProps<{
  visible: boolean;
  resultTabs: CompareResultTabLike[];
  activeTabId: string;
  initialLeftTabId?: string;
  initialRightTabId?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const leftTabId = ref('');
const rightTabId = ref('');
const compareMode = ref<ResultCompareMode>('key');
const selectedKeyCols = ref<string[]>([]);
const ignoredColumns = ref<string[]>([]);
const numericToleranceInput = ref<string>('0');
const onlyDiffs = ref(false);
const looseCompare = ref(true);
const searchText = ref('');
const maxRenderedRows = ref(300);

const leftTab = computed(
  () => props.resultTabs.find((t) => t.id === leftTabId.value) ?? props.resultTabs[0] ?? null,
);
const rightTab = computed(
  () => props.resultTabs.find((t) => t.id === rightTabId.value) ?? props.resultTabs[1] ?? props.resultTabs[0] ?? null,
);

const commonColumns = computed(() => {
  if (!leftTab.value || !rightTab.value) return [];
  const rSet = new Set(rightTab.value.columns);
  return leftTab.value.columns.filter((c) => rSet.has(c));
});

const allUnionColumns = computed(() => {
  if (!leftTab.value || !rightTab.value) return [];
  const seen = new Set<string>(leftTab.value.columns);
  const out = [...leftTab.value.columns];
  for (const col of rightTab.value.columns) {
    if (!seen.has(col)) {
      seen.add(col);
      out.push(col);
    }
  }
  return out;
});

const numericToleranceValue = computed(() => {
  const n = Number(numericToleranceInput.value.trim());
  return Number.isFinite(n) && n > 0 ? n : 0;
});

function autoSelectKeyColumns() {
  const common = commonColumns.value;
  if (common.length === 0) {
    selectedKeyCols.value = [];
    compareMode.value = 'index';
    return;
  }
  const commonSet = new Set(common);
  const leftPks = (leftTab.value?.primaryKeys ?? []).filter((pk) => commonSet.has(pk));
  const rightPks = (rightTab.value?.primaryKeys ?? []).filter((pk) => commonSet.has(pk));
  if (leftPks.length > 0) {
    selectedKeyCols.value = [...leftPks];
    compareMode.value = 'key';
  } else if (rightPks.length > 0) {
    selectedKeyCols.value = [...rightPks];
    compareMode.value = 'key';
  } else {
    selectedKeyCols.value = [common[0]];
    compareMode.value = 'index';
  }
}

watch(
  () => [props.visible, props.initialLeftTabId, props.initialRightTabId] as const,
  ([vis]) => {
    if (!vis) return;
    maxRenderedRows.value = 300;
    searchText.value = '';
    ignoredColumns.value = [];
    const tabs = props.resultTabs;
    if (tabs.length === 0) return;

    const initLeft = props.initialLeftTabId
      ? tabs.find((t) => t.id === props.initialLeftTabId)
      : null;
    const active = initLeft ?? tabs.find((t) => t.id === props.activeTabId) ?? tabs[0];

    const initRight = props.initialRightTabId
      ? tabs.find((t) => t.id === props.initialRightTabId)
      : null;
    const other =
      (initRight && initRight.id !== active.id ? initRight : null) ??
      tabs.find((t) => t.id !== active.id) ??
      active;

    leftTabId.value = active.id;
    rightTabId.value = other.id;
    autoSelectKeyColumns();
  },
);

watch([leftTabId, rightTabId], () => {
  if (!props.visible) return;
  const commonSet = new Set(commonColumns.value);
  const kept = selectedKeyCols.value.filter((c) => commonSet.has(c));
  if (kept.length === 0) {
    autoSelectKeyColumns();
  } else {
    selectedKeyCols.value = kept;
  }
  const unionSet = new Set(allUnionColumns.value);
  ignoredColumns.value = ignoredColumns.value.filter((c) => unionSet.has(c));
});

function swapSides() {
  const prevLeft = leftTabId.value;
  leftTabId.value = rightTabId.value;
  rightTabId.value = prevLeft;
}

function toggleKeyColumn(col: string) {
  const idx = selectedKeyCols.value.indexOf(col);
  if (idx >= 0) {
    if (selectedKeyCols.value.length > 1) {
      selectedKeyCols.value = selectedKeyCols.value.filter((c) => c !== col);
    }
  } else {
    selectedKeyCols.value = [...selectedKeyCols.value, col];
  }
}

function toggleIgnoredColumn(col: string) {
  if (ignoredColumns.value.includes(col)) {
    ignoredColumns.value = ignoredColumns.value.filter((c) => c !== col);
  } else {
    ignoredColumns.value = [...ignoredColumns.value, col];
  }
}

function ignoreAuditTimestampCols() {
  const auditRe = /^(?:updated_at|created_at|update_time|create_time|modify_time|modified_at|gmt_modified|gmt_create|last_modified)$/i;
  const hits = allUnionColumns.value.filter((c) => auditRe.test(c));
  if (hits.length === 0) {
    emit('notify', '未检测到常见审计时间戳列（如 updated_at / update_time）', 'info');
    return;
  }
  const merged = new Set([...ignoredColumns.value, ...hits]);
  ignoredColumns.value = Array.from(merged);
}

function clearIgnoredColumns() {
  ignoredColumns.value = [];
}

function setTolerancePreset(val: string) {
  numericToleranceInput.value = val;
}

const compareResult = computed(() => {
  if (!props.visible || !leftTab.value || !rightTab.value) return null;
  return compareResultSetsWithTolerance(
    { columns: leftTab.value.columns, rows: leftTab.value.rows },
    { columns: rightTab.value.columns, rows: rightTab.value.rows },
    {
      mode: compareMode.value,
      keyColumns: selectedKeyCols.value,
      looseCompare: looseCompare.value,
      ignoredColumns: ignoredColumns.value,
      numericTolerance: numericToleranceValue.value,
    },
  );
});

const filteredRows = computed<ResultCompareRowDiff[]>(() => {
  const res = compareResult.value;
  if (!res) return [];
  const q = searchText.value.trim().toLowerCase();
  return res.rows.filter((r) => {
    if (onlyDiffs.value && r.status === 'same') return false;
    if (!q) return true;
    if (r.rowKey.toLowerCase().includes(q)) return true;
    for (const col of res.columns) {
      const lv = r.leftRow?.[col];
      const rv = r.rightRow?.[col];
      if (lv !== null && lv !== undefined && String(lv).toLowerCase().includes(q)) return true;
      if (rv !== null && rv !== undefined && String(rv).toLowerCase().includes(q)) return true;
    }
    return false;
  });
});

const displayedRows = computed(() => filteredRows.value.slice(0, maxRenderedRows.value));

function formatCell(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

function statusBadgeLabel(status: ResultCompareRowStatus): string {
  if (status === 'same') return '相同';
  if (status === 'modified') return '修改';
  if (status === 'left_only') return '仅左';
  return '仅右';
}

function tabOptionLabel(tab: CompareResultTabLike): string {
  return `${tab.title} (${tab.rows.length} 行 · ${tab.profileName})`;
}

async function copyReport(format: 'markdown' | 'tsv') {
  const res = compareResult.value;
  if (!res || !leftTab.value || !rightTab.value) return;
  const content =
    format === 'markdown'
      ? formatResultCompareMarkdown(res, leftTab.value.title, rightTab.value.title, onlyDiffs.value)
      : formatResultCompareTsv(res, onlyDiffs.value);
  try {
    await navigator.clipboard.writeText(content);
    emit('notify', `已复制对比报告 (${format === 'markdown' ? 'Markdown' : 'TSV'})`);
  } catch {
    emit('notify', '复制对比报告失败', 'error');
  }
}

function exportReport(format: 'markdown' | 'tsv') {
  const res = compareResult.value;
  if (!res || !leftTab.value || !rightTab.value) return;
  const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-');
  if (format === 'markdown') {
    const md = formatResultCompareMarkdown(
      res,
      leftTab.value.title,
      rightTab.value.title,
      onlyDiffs.value,
    );
    downloadTextFile(`result-compare-${stamp}.md`, md, 'text/markdown;charset=utf-8');
    emit('notify', '已导出 Markdown 结果对比报告');
  } else {
    const tsv = formatResultCompareTsv(res, onlyDiffs.value);
    downloadTextFile(`result-compare-${stamp}.tsv`, tsv, 'text/tab-separated-values;charset=utf-8');
    emit('notify', '已导出 TSV 结果对比报告');
  }
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop rcm-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label="结果集并排对比"
    @click.self="emit('close')"
    @keydown.esc.prevent="emit('close')"
  >
    <div class="modal-card rcm-card">
      <div class="rcm-header">
        <div class="rcm-title-wrap">
          <h3 class="rcm-title">结果集并排对比</h3>
          <span class="rcm-subtitle">支持忽略列勾选、数值容差阈值 (±) 与逐单元格差异高亮</span>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭结果集对比弹窗" @click="emit('close')">
          ×
        </button>
      </div>

      <div v-if="resultTabs.length < 2" class="rcm-empty">
        当前仅打开 {{ resultTabs.length }} 个结果页。请先点击结果页标签左侧的「固」固定当前结果页，再执行另一条查询以生成第 2 个结果页进行并排对比。
      </div>

      <template v-else>
        <!-- Source Pickers -->
        <div class="rcm-selector-bar">
          <div class="rcm-side-picker">
            <span class="pill pill-neutral">左侧 (基准)</span>
            <select v-model="leftTabId" class="field rcm-select">
              <option v-for="tab in resultTabs" :key="`l-${tab.id}`" :value="tab.id">
                {{ tabOptionLabel(tab) }}
              </option>
            </select>
          </div>

          <button type="button" class="btn btn-sm" title="交换左右两个结果集" @click="swapSides">
            ⇄ 交换
          </button>

          <div class="rcm-side-picker">
            <span class="pill pill-accent">右侧 (目标)</span>
            <select v-model="rightTabId" class="field rcm-select">
              <option v-for="tab in resultTabs" :key="`r-${tab.id}`" :value="tab.id">
                {{ tabOptionLabel(tab) }}
              </option>
            </select>
          </div>
        </div>

        <!-- Mode, Numeric Tolerance & Filter Options -->
        <div class="rcm-options-bar">
          <div class="rcm-mode-seg">
            <button
              type="button"
              class="rcm-seg-btn"
              :class="{ active: compareMode === 'key' }"
              :disabled="commonColumns.length === 0"
              @click="compareMode = 'key'"
            >
              按主键 / 关联列匹配
            </button>
            <button
              type="button"
              class="rcm-seg-btn"
              :class="{ active: compareMode === 'index' }"
              @click="compareMode = 'index'"
            >
              按行号逐行比对
            </button>
          </div>

          <label class="rcm-check">
            <input v-model="onlyDiffs" type="checkbox" />
            <span>仅看差异行</span>
          </label>

          <label class="rcm-check">
            <input v-model="looseCompare" type="checkbox" />
            <span>忽略文本/数值类型差异</span>
          </label>

          <div class="rcm-tol-group" title="当两数值差值的绝对值不超过此容差时视为相同">
            <span class="rcm-tol-label">数值容差 (±):</span>
            <input
              v-model="numericToleranceInput"
              type="number"
              step="0.001"
              min="0"
              class="field rcm-tol-input"
              aria-label="数值容差阈值"
            />
            <button type="button" class="rcm-mini-preset" @click="setTolerancePreset('0')">0</button>
            <button type="button" class="rcm-mini-preset" @click="setTolerancePreset('0.001')">0.001</button>
            <button type="button" class="rcm-mini-preset" @click="setTolerancePreset('0.01')">0.01</button>
          </div>

          <input
            v-model="searchText"
            class="field rcm-search"
            placeholder="过滤行标识或单元格内容..."
          />
        </div>

        <!-- Key Column Chips when Key Mode is Active -->
        <div v-if="compareMode === 'key' && commonColumns.length > 0" class="rcm-keys-bar">
          <span class="rcm-keys-label">匹配键列:</span>
          <div class="rcm-key-chips">
            <button
              v-for="col in commonColumns"
              :key="`key-${col}`"
              type="button"
              class="rcm-key-chip"
              :class="{ active: selectedKeyCols.includes(col) }"
              @click="toggleKeyColumn(col)"
            >
              {{ col }}
            </button>
          </div>
        </div>

        <!-- Ignored Columns Picker -->
        <div v-if="allUnionColumns.length > 0" class="rcm-keys-bar rcm-ignore-bar">
          <span class="rcm-keys-label">忽略对比列 ({{ ignoredColumns.length }}):</span>
          <div class="rcm-key-chips">
            <button
              v-for="col in allUnionColumns"
              :key="`ign-${col}`"
              type="button"
              class="rcm-key-chip rcm-ignore-chip"
              :class="{ ignored: ignoredColumns.includes(col) }"
              :title="ignoredColumns.includes(col) ? `点击恢复对比 ${col}` : `点击忽略 ${col} 列差异`"
              @click="toggleIgnoredColumn(col)"
            >
              {{ ignoredColumns.includes(col) ? `✕ ${col}` : col }}
            </button>
          </div>
          <div class="rcm-ignore-actions">
            <button type="button" class="rcm-mini-preset" @click="ignoreAuditTimestampCols">
              忽略时间戳列
            </button>
            <button
              v-if="ignoredColumns.length > 0"
              type="button"
              class="rcm-mini-preset"
              @click="clearIgnoredColumns"
            >
              清空忽略
            </button>
          </div>
        </div>

        <!-- Summary KPI Strip -->
        <div v-if="compareResult" class="rcm-stats-strip">
          <span class="pill pill-dev">相同行: {{ compareResult.sameCount }}</span>
          <span class="pill pill-test">修改行: {{ compareResult.modifiedCount }}（{{ compareResult.diffCellCount }} 格变化）</span>
          <span class="pill pill-prod">仅左侧: {{ compareResult.leftOnlyCount }}</span>
          <span class="pill pill-accent">仅右侧: {{ compareResult.rightOnlyCount }}</span>
          <span v-if="numericToleranceValue > 0" class="pill pill-neutral">
            容差 ±{{ numericToleranceValue }}
          </span>
          <span v-if="compareResult.ignoredColumns.length > 0" class="pill pill-neutral">
            已忽略 {{ compareResult.ignoredColumns.length }} 列
          </span>
          <span v-if="compareResult.leftOnlyColumns.length > 0" class="rcm-schema-note">
            仅左侧列: {{ compareResult.leftOnlyColumns.join(', ') }}
          </span>
          <span v-if="compareResult.rightOnlyColumns.length > 0" class="rcm-schema-note">
            仅右侧列: {{ compareResult.rightOnlyColumns.join(', ') }}
          </span>
        </div>

        <!-- Side-by-Side Diff Grid -->
        <div v-if="compareResult" class="rcm-table-scroll">
          <div v-if="filteredRows.length === 0" class="rcm-empty-inline">
            {{ onlyDiffs ? '两个结果集在当前匹配与容差模式下完全一致，无差异行。' : '当前筛选条件下暂无可显示的数据行。' }}
          </div>
          <table v-else class="dg-grid rcm-table">
            <thead>
              <tr>
                <th style="width: 68px">状态</th>
                <th style="width: 120px">匹配标识</th>
                <th
                  v-for="col in compareResult.columns"
                  :key="`ch-${col}`"
                  :class="{ 'rcm-col-ignored': ignoredColumns.includes(col) }"
                >
                  <span>{{ col }}</span>
                  <span v-if="ignoredColumns.includes(col)" class="rcm-col-tag ign">已忽略</span>
                  <span v-else-if="compareResult.leftOnlyColumns.includes(col)" class="rcm-col-tag left">仅左</span>
                  <span v-else-if="compareResult.rightOnlyColumns.includes(col)" class="rcm-col-tag right">仅右</span>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="(row, rIdx) in displayedRows"
                :key="`dr-${rIdx}-${row.rowKey}`"
                :class="`rcm-row-${row.status}`"
              >
                <td>
                  <span class="rcm-status-badge" :class="`st-${row.status}`">
                    {{ statusBadgeLabel(row.status) }}
                  </span>
                </td>
                <td class="rcm-key-cell" :title="row.rowKey">{{ row.rowKey }}</td>
                <td
                  v-for="col in compareResult.columns"
                  :key="`dc-${rIdx}-${col}`"
                  :class="{
                    'rcm-cell-diff': row.status === 'modified' && row.diffColumns.includes(col),
                    'rcm-cell-ignored': ignoredColumns.includes(col),
                  }"
                >
                  <template v-if="row.status === 'modified' && row.diffColumns.includes(col)">
                    <div class="rcm-diff-pair">
                      <span class="rcm-val-old" :title="formatCell(row.leftRow?.[col])">
                        {{ formatCell(row.leftRow?.[col]) }}
                      </span>
                      <span class="rcm-diff-arrow">→</span>
                      <span class="rcm-val-new" :title="formatCell(row.rightRow?.[col])">
                        {{ formatCell(row.rightRow?.[col]) }}
                      </span>
                    </div>
                  </template>
                  <template v-else-if="row.status === 'left_only'">
                    <span class="rcm-val-old-plain">{{ formatCell(row.leftRow?.[col]) }}</span>
                  </template>
                  <template v-else-if="row.status === 'right_only'">
                    <span class="rcm-val-new-plain">{{ formatCell(row.rightRow?.[col]) }}</span>
                  </template>
                  <template v-else>
                    <span>{{ formatCell(row.leftRow?.[col]) }}</span>
                  </template>
                </td>
              </tr>
            </tbody>
          </table>

          <div v-if="filteredRows.length > displayedRows.length" class="rcm-load-more">
            <button type="button" class="btn btn-sm" @click="maxRenderedRows += 500">
              加载更多（已显示 {{ displayedRows.length }} / {{ filteredRows.length }} 行）
            </button>
            <button type="button" class="btn btn-sm" @click="maxRenderedRows = filteredRows.length">
              显示全部
            </button>
          </div>
        </div>
      </template>

      <div class="rcm-footer">
        <div class="rcm-footer-left">
          <template v-if="compareResult">
            <button type="button" class="btn btn-sm" @click="copyReport('markdown')">复制 Markdown</button>
            <button type="button" class="btn btn-sm" @click="exportReport('markdown')">导出 Markdown</button>
            <button type="button" class="btn btn-sm" @click="copyReport('tsv')">复制 TSV</button>
            <button type="button" class="btn btn-sm" @click="exportReport('tsv')">导出 TSV</button>
          </template>
        </div>
        <button type="button" class="btn btn-sm btn-primary" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.rcm-backdrop {
  z-index: 110;
}

.rcm-card {
  width: min(1160px, 95vw);
  max-height: 90dvh;
  display: flex;
  flex-direction: column;
  gap: 9px;
  padding: 16px 18px;
  overflow: hidden;
}

.rcm-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.rcm-title-wrap {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.rcm-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
}

.rcm-subtitle {
  font-size: 12px;
  color: var(--text-secondary);
}

.rcm-selector-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.rcm-side-picker {
  flex: 1 1 280px;
  display: flex;
  align-items: center;
  gap: 6px;
}

.rcm-select {
  flex: 1;
  min-width: 0;
  padding: 4px 8px;
  font-size: 12px;
}

.rcm-options-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.rcm-mode-seg {
  display: inline-flex;
  background: var(--bg-control);
  border-radius: 7px;
  padding: 2px;
  gap: 2px;
}

.rcm-seg-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  padding: 4px 10px;
  border-radius: 5px;
  cursor: pointer;
}

.rcm-seg-btn.active {
  background: var(--bg-elevated);
  color: var(--accent);
  font-weight: 600;
}

.rcm-seg-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.rcm-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--text-secondary);
  cursor: pointer;
}

.rcm-tol-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.rcm-tol-label {
  font-size: 11.5px;
  color: var(--text-secondary);
  white-space: nowrap;
}

.rcm-tol-input {
  width: 72px;
  padding: 2px 6px;
  font-size: 11.5px;
  font-family: var(--font-mono);
}

.rcm-mini-preset {
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-elevated);
  color: var(--text-secondary);
  font-size: 10.5px;
  padding: 2px 6px;
  border-radius: 5px;
  cursor: pointer;
  white-space: nowrap;
}

.rcm-mini-preset:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.rcm-search {
  width: 190px;
  padding: 3px 8px;
  font-size: 12px;
  margin-left: auto;
}

.rcm-keys-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 10px;
  border-radius: 7px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
}

.rcm-keys-label {
  font-size: 11.5px;
  color: var(--text-secondary);
  flex-shrink: 0;
}

.rcm-key-chips {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  max-height: 54px;
  overflow-y: auto;
  flex: 1;
}

.rcm-ignore-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.rcm-key-chip {
  border: 1px solid var(--border-control, var(--border));
  border-radius: 999px;
  background: var(--bg-elevated);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 1px 8px;
  cursor: pointer;
}

.rcm-key-chip.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}

.rcm-ignore-chip.ignored {
  background: var(--prod-bg);
  border-color: var(--prod);
  color: var(--prod);
  text-decoration: line-through;
}

.rcm-stats-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.rcm-schema-note {
  font-size: 11px;
  color: var(--text-muted);
  font-family: var(--font-mono);
}

.rcm-table-scroll {
  flex: 1 1 auto;
  min-height: 220px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
}

.rcm-table {
  width: 100%;
  border-collapse: collapse;
}

.rcm-col-ignored,
.rcm-cell-ignored {
  opacity: 0.45;
}

.rcm-col-tag {
  margin-left: 4px;
  font-size: 9.5px;
  padding: 0 4px;
  border-radius: 4px;
}

.rcm-col-tag.left {
  background: var(--prod-bg);
  color: var(--prod);
}

.rcm-col-tag.right {
  background: var(--dev-bg);
  color: var(--dev);
}

.rcm-col-tag.ign {
  background: var(--bg-control);
  color: var(--text-muted);
}

.rcm-status-badge {
  display: inline-block;
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 999px;
}

.rcm-status-badge.st-same {
  background: var(--dev-bg);
  color: var(--dev);
}

.rcm-status-badge.st-modified {
  background: var(--test-bg);
  color: var(--test);
}

.rcm-status-badge.st-left_only {
  background: var(--prod-bg);
  color: var(--prod);
}

.rcm-status-badge.st-right_only {
  background: var(--accent-soft);
  color: var(--accent);
}

.rcm-row-left_only td {
  background: color-mix(in srgb, var(--prod) 7%, transparent);
}

.rcm-row-right_only td {
  background: color-mix(in srgb, var(--dev) 8%, transparent);
}

.rcm-cell-diff {
  background: color-mix(in srgb, var(--test) 12%, transparent) !important;
}

.rcm-key-cell {
  font-family: var(--font-mono);
  font-weight: 600;
  color: var(--text-primary);
}

.rcm-diff-pair {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.rcm-val-old {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--prod-bg);
  color: var(--prod);
  text-decoration: line-through;
}

.rcm-diff-arrow {
  color: var(--text-muted);
  font-weight: 700;
}

.rcm-val-new {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--dev-bg);
  color: var(--dev);
  font-weight: 600;
}

.rcm-val-old-plain {
  color: var(--prod);
}

.rcm-val-new-plain {
  color: var(--dev);
}

.rcm-empty,
.rcm-empty-inline {
  padding: 28px 16px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12.5px;
}

.rcm-load-more {
  display: flex;
  justify-content: center;
  gap: 8px;
  padding: 10px;
}

.rcm-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--border);
}

.rcm-footer-left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
</style>
