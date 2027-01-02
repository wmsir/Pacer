<script setup lang="ts">
import { computed, ref } from 'vue';
import type { ForeignKeyMeta } from '../../api/ipc';
import { downloadTextFile } from '../../utils/sqlTools';
import {
  STUDIO_DATA_EXTRACTORS,
  extractStudioData,
  mapTransposedCellToOriginal,
  transposeStudioGrid,
  type StudioExtractorFormat,
} from '../../utils/zenithStudioTools';

const props = defineProps<{
  columns: string[];
  rows: Array<{ origIdx: number; row: Record<string, unknown> }>;
  primaryKeys: string[];
  tableName?: string | null;
  readOnly?: boolean;
  selectedOrigIdx?: number;
  selectedCol?: string;
  dirtyCellCheck?: (origIdx: number, col: string) => boolean;
  enumLabelLookup?: (col: string, val: unknown) => string | null;
  fkLookup?: (col: string) => ForeignKeyMeta | undefined;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'select-cell', origIdx: number, col: string): void;
  (
    e: 'edit-cell',
    payload: { origIdx: number; column: string; newValue: unknown; isNull: boolean },
  ): void;
  (e: 'duplicate-row', origIdx: number): void;
  (e: 'jump-fk', fk: ForeignKeyMeta, val: unknown): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const fieldFilter = ref('');
const onlyDiffFields = ref(false);
const maxRecords = ref(8);
const recordWindowStart = ref(0);

// Inline cell edit state
const editingTarget = ref<{
  origIdx: number;
  col: string;
  draftText: string;
  setNull: boolean;
  sample: unknown;
} | null>(null);

// 12 Custom Data Extractors drawer/menu state
const showExtractorPanel = ref(false);
const activeExtractorFormat = ref<StudioExtractorFormat>('confluence_wiki');

const pagedSlice = computed(() => {
  const start = Math.max(0, Math.min(recordWindowStart.value, Math.max(0, props.rows.length - 1)));
  return props.rows.slice(start, start + maxRecords.value);
});

const matrix = computed(() =>
  transposeStudioGrid(
    props.columns,
    pagedSlice.value.map((r) => r.row),
    {
      onlyDiffFields: onlyDiffFields.value,
      fieldFilter: fieldFilter.value,
      maxRecords: maxRecords.value,
      primaryKeys: props.primaryKeys,
      origIndices: pagedSlice.value.map((r) => r.origIdx),
    },
  ),
);

const activeExtractorMeta = computed(
  () =>
    STUDIO_DATA_EXTRACTORS.find((e) => e.format === activeExtractorFormat.value) ??
    STUDIO_DATA_EXTRACTORS[0],
);

const extractedPreviewText = computed(() => {
  if (!showExtractorPanel.value) return '';
  return extractStudioData(
    activeExtractorFormat.value,
    props.columns,
    pagedSlice.value.map((r) => r.row),
    { tableName: props.tableName || 'query_result' },
  );
});

function pageRecords(delta: number) {
  const next = recordWindowStart.value + delta * maxRecords.value;
  recordWindowStart.value = Math.max(0, Math.min(next, Math.max(0, props.rows.length - 1)));
}

function beginInlineEdit(origIdx: number, col: string, currentVal: unknown) {
  if (props.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改单元格', 'warn');
    return;
  }
  const isNull = currentVal === null || currentVal === undefined;
  editingTarget.value = {
    origIdx,
    col,
    draftText: isNull
      ? ''
      : typeof currentVal === 'object'
        ? JSON.stringify(currentVal)
        : String(currentVal),
    setNull: isNull,
    sample: currentVal,
  };
}

function commitInlineEdit() {
  const ed = editingTarget.value;
  if (!ed) return;
  const mapped = mapTransposedCellToOriginal(
    ed.origIdx,
    ed.col,
    ed.draftText,
    ed.setNull,
    ed.sample,
  );
  emit('edit-cell', mapped);
  editingTarget.value = null;
}

function cancelInlineEdit() {
  editingTarget.value = null;
}

async function copyExtracted(fmt?: StudioExtractorFormat) {
  const targetFmt = fmt ?? activeExtractorFormat.value;
  const meta = STUDIO_DATA_EXTRACTORS.find((e) => e.format === targetFmt);
  const content = extractStudioData(
    targetFmt,
    props.columns,
    pagedSlice.value.map((r) => r.row),
    { tableName: props.tableName || 'query_result' },
  );
  try {
    await navigator.clipboard.writeText(content);
    emit('notify', `已复制「${meta?.label ?? targetFmt}」（${pagedSlice.value.length} 条记录）`);
  } catch {
    emit('notify', '剪贴板写入失败，请手动复制预览区文本', 'warn');
  }
}

function downloadExtracted() {
  const meta = activeExtractorMeta.value;
  const content = extractedPreviewText.value;
  const base = (props.tableName || 'query_result').replace(/[^a-zA-Z0-9_-]/g, '_');
  downloadTextFile(`${base}.${meta.fileExt}`, content, meta.mimeType);
  emit('notify', `已导出 ${base}.${meta.fileExt}`);
}
</script>

<template>
  <div class="tmv-root">
    <!-- Top Control Bar -->
    <div class="tmv-toolbar">
      <div class="tmv-group">
        <span class="tmv-title">行转列矩阵对比</span>
        <span class="pill pill-neutral">
          {{ matrix.fields.length }} / {{ matrix.totalFieldCount }} 字段
        </span>
        <span v-if="matrix.diffFieldCount > 0" class="pill pill-test">
          {{ matrix.diffFieldCount }} 项差异字段
        </span>
        <label class="tmv-check">
          <input v-model="onlyDiffFields" type="checkbox" />
          <span>仅看差异字段</span>
        </label>
      </div>

      <div class="tmv-group">
        <input
          v-model="fieldFilter"
          class="field tmv-search"
          placeholder="筛选字段名..."
          aria-label="筛选字段名"
        />
        <select v-model.number="maxRecords" class="field tmv-select" title="单屏对比记录列数">
          <option :value="1">单条表单 (1列)</option>
          <option :value="4">对比 4 条</option>
          <option :value="8">对比 8 条</option>
          <option :value="16">对比 16 条</option>
          <option :value="24">对比 24 条</option>
        </select>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="recordWindowStart <= 0"
          @click="pageRecords(-1)"
        >
          ◀ 上一组
        </button>
        <span class="tmv-page-info">
          {{ rows.length === 0 ? '0' : `${recordWindowStart + 1}-${Math.min(rows.length, recordWindowStart + maxRecords)}` }}
          / {{ rows.length }}
        </span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="recordWindowStart + maxRecords >= rows.length"
          @click="pageRecords(1)"
        >
          下一组 ▶
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': showExtractorPanel }"
          @click="showExtractorPanel = !showExtractorPanel"
        >
          12 种数据提取器
        </button>
        <button
          v-if="!readOnly && pagedSlice.length > 0"
          type="button"
          class="btn btn-sm"
          @click="emit('duplicate-row', pagedSlice[0].origIdx)"
        >
          复制首列为新增行
        </button>
        <button type="button" class="btn btn-sm" @click="emit('close')">返回表格</button>
      </div>
    </div>

    <!-- 12 Custom Data Extractors Panel -->
    <div v-if="showExtractorPanel" class="tmv-extractor-panel">
      <div class="tmv-extractor-chips">
        <button
          v-for="ext in STUDIO_DATA_EXTRACTORS"
          :key="ext.format"
          type="button"
          class="tmv-chip"
          :class="{ active: activeExtractorFormat === ext.format }"
          @click="activeExtractorFormat = ext.format"
        >
          {{ ext.label }}
        </button>
      </div>
      <div class="tmv-extractor-bar">
        <span class="tmv-extractor-hint">
          当前提取器：<strong>{{ activeExtractorMeta.label }}</strong>（导出当前 {{ pagedSlice.length }} 条记录）
        </span>
        <div class="tmv-group">
          <button type="button" class="btn btn-sm btn-primary" @click="copyExtracted()">
            复制提取结果
          </button>
          <button type="button" class="btn btn-sm" @click="downloadExtracted">
            导出 .{{ activeExtractorMeta.fileExt }}
          </button>
          <button type="button" class="icon-btn compact" @click="showExtractorPanel = false">
            ×
          </button>
        </div>
      </div>
      <pre class="tmv-extractor-code">{{ extractedPreviewText }}</pre>
    </div>

    <!-- Transposed Matrix Table -->
    <div class="tmv-table-wrap">
      <div v-if="matrix.fields.length === 0" class="tmv-empty">
        {{ onlyDiffFields ? '所选记录在全部字段上均完全一致，无差异字段。' : '暂无可展示字段。' }}
      </div>
      <table v-else class="dg-grid tmv-table">
        <thead>
          <tr>
            <th class="tmv-sticky-col">字段名</th>
            <th v-for="rec in matrix.records" :key="rec.origIdx" class="tmv-rec-col">
              <span>记录 {{ rec.label }}</span>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="fld in matrix.fields"
            :key="fld.column"
            :class="{ 'tmv-diff-row': fld.hasDiff }"
          >
            <td class="tmv-sticky-col tmv-field-cell">
              <span v-if="fld.isPrimaryKey" class="tree-kind-tag pk">PK</span>
              <span class="tmv-field-name">{{ fld.column }}</span>
              <span v-if="fkLookup?.(fld.column)" class="fk-col-badge">FK</span>
              <span v-if="fld.hasDiff" class="tmv-diff-dot" title="多条记录在此字段存在差异">
                Δ
              </span>
            </td>

            <td
              v-for="cell in fld.cells"
              :key="`${fld.column}-${cell.origIdx}`"
              class="tmv-val-cell"
              :class="{
                'tmv-diff-cell': cell.differsFromBaseline,
                'selected-cell': selectedOrigIdx === cell.origIdx && selectedCol === fld.column,
                'cell-dirty': dirtyCellCheck?.(cell.origIdx, fld.column),
              }"
              @click="emit('select-cell', cell.origIdx, fld.column)"
              @dblclick="beginInlineEdit(cell.origIdx, fld.column, cell.value)"
            >
              <template
                v-if="
                  editingTarget &&
                  editingTarget.origIdx === cell.origIdx &&
                  editingTarget.col === fld.column
                "
              >
                <div class="tmv-inline-editor" @click.stop>
                  <input
                    v-model="editingTarget.draftText"
                    class="field tmv-inline-input"
                    :disabled="editingTarget.setNull"
                    @keydown.enter.prevent="commitInlineEdit"
                    @keydown.esc.prevent="cancelInlineEdit"
                  />
                  <label class="tmv-null-toggle">
                    <input v-model="editingTarget.setNull" type="checkbox" />
                    <span>NULL</span>
                  </label>
                  <button type="button" class="btn btn-sm btn-primary" @click="commitInlineEdit">
                    确定
                  </button>
                  <button type="button" class="btn btn-sm" @click="cancelInlineEdit">取消</button>
                </div>
              </template>
              <template v-else>
                <div class="tmv-cell-inner">
                  <span v-if="cell.isNull" class="null-pill">&lt;NULL&gt;</span>
                  <span v-else class="tmv-cell-text" :title="cell.displayText">
                    {{ cell.displayText }}
                  </span>
                  <span
                    v-if="!cell.isNull && enumLabelLookup?.(fld.column, cell.value)"
                    class="enum-dict-pill"
                  >
                    {{ enumLabelLookup?.(fld.column, cell.value) }}
                  </span>
                  <button
                    v-if="!cell.isNull && fkLookup?.(fld.column)"
                    type="button"
                    class="cell-fk-jump-btn"
                    @click.stop="emit('jump-fk', fkLookup!(fld.column)!, cell.value)"
                  >
                    跳转
                  </button>
                </div>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.tmv-root {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--bg-editor);
}

.tmv-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
}

.tmv-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.tmv-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
}

.tmv-check {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: var(--text-secondary);
  cursor: pointer;
}

.tmv-search {
  width: 150px;
  padding: 2px 7px;
  font-size: 11.5px;
}

.tmv-select {
  width: auto;
  padding: 2px 6px;
  font-size: 11.5px;
}

.tmv-page-info {
  font-size: 11px;
  color: var(--text-secondary);
  font-family: var(--font-mono);
}

.tmv-extractor-panel {
  border-bottom: 1px solid var(--border);
  background: var(--bg-elevated);
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.tmv-extractor-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.tmv-chip {
  padding: 2px 8px;
  border-radius: 5px;
  border: 1px solid var(--border);
  background: var(--bg-control);
  color: var(--text-primary);
  font-size: 11px;
  cursor: pointer;
}

.tmv-chip.active {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 600;
}

.tmv-extractor-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.tmv-extractor-hint {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.tmv-extractor-code {
  margin: 0;
  max-height: 150px;
  overflow: auto;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre;
}

.tmv-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.tmv-empty {
  padding: 24px;
  text-align: center;
  font-size: 12px;
  color: var(--text-secondary);
}

.tmv-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
}

.tmv-sticky-col {
  position: sticky;
  left: 0;
  z-index: 2;
  min-width: 190px;
  max-width: 260px;
  background: var(--bg-chrome);
  border-right: 1px solid var(--border);
}

.tmv-rec-col {
  min-width: 180px;
  max-width: 340px;
}

.tmv-field-cell {
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 5px;
}

.tmv-field-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tmv-diff-dot {
  margin-left: auto;
  font-size: 10px;
  font-weight: 700;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--test-bg);
  color: var(--test);
}

.tmv-diff-row .tmv-sticky-col {
  box-shadow: inset 3px 0 0 var(--test);
}

.tmv-diff-cell {
  background: color-mix(in srgb, var(--test, #e0a82e) 14%, transparent);
}

.tmv-cell-inner {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.tmv-cell-text {
  font-family: var(--font-mono);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 320px;
}

.tmv-inline-editor {
  display: flex;
  align-items: center;
  gap: 4px;
}

.tmv-inline-input {
  min-width: 120px;
  flex: 1;
  padding: 2px 6px;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.tmv-null-toggle {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  white-space: nowrap;
}
</style>
