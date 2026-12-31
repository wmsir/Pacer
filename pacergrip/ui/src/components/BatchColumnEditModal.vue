<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import type { EnvLevel } from '../api/ipc';
import {
  generateGridMutationSql,
  type GridMutationPlan,
  type GridUpdateMergeMode,
} from '../utils/sqlTools';

export interface BatchColumnRowItem {
  origIdx: number;
  row: Record<string, unknown>;
}

export interface BatchColumnEditResult {
  targetColumn: string;
  targetColumns: string[];
  targetRowIndices: number[];
  newValueByRow: Record<number, unknown>;
  newValuesByRow: Record<number, Record<string, unknown>>;
  openPreviewModal: boolean;
  mergeMode: GridUpdateMergeMode;
  preferredKeyColumns: string[];
}

const ALL_RANGE_COLS_TOKEN = '__PACER_ALL_RANGE_COLS__';

const props = defineProps<{
  visible: boolean;
  columns: string[];
  primaryKeys: string[];
  uniqueKeys: string[][];
  tableName: string;
  dbName: string;
  engineKey: string;
  profileEnv: EnvLevel;
  pageRows: BatchColumnRowItem[];
  selectedRowIndices: number[];
  rangeRowIndices?: number[];
  rangeColumns?: string[];
  initialCol?: string;
  initialValue?: string;
  initialSetNull?: boolean;
  initialScope?: 'page' | 'selected' | 'range';
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'apply', result: BatchColumnEditResult): void;
}>();

const selectedCol = ref('');
const scope = ref<'page' | 'selected' | 'range'>('page');
const valueText = ref('');
const setNullFlag = ref(false);
const skipUnchanged = ref(true);
const mergeMode = ref<GridUpdateMergeMode>('per_row');
const customKeyCols = ref<string[]>([]);
const valueInputRef = ref<HTMLInputElement | null>(null);

const pkLowerSet = computed(() => new Set(props.primaryKeys.map((k) => k.toLowerCase())));

const selectedIndicesSet = computed(() => new Set(props.selectedRowIndices));
const rangeIndicesSet = computed(() => new Set(props.rangeRowIndices ?? []));
const activeRangeColumns = computed(() =>
  (props.rangeColumns ?? []).filter((c) => props.columns.includes(c)),
);

const selectedVisibleRows = computed(() =>
  props.pageRows.filter((item) => selectedIndicesSet.value.has(item.origIdx)),
);

const rangeVisibleRows = computed(() =>
  props.pageRows.filter((item) => rangeIndicesSet.value.has(item.origIdx)),
);

const targetRows = computed(() => {
  if (scope.value === 'range' && rangeVisibleRows.value.length > 0) {
    return rangeVisibleRows.value;
  }
  if (scope.value === 'selected' && selectedVisibleRows.value.length > 0) {
    return selectedVisibleRows.value;
  }
  return props.pageRows;
});

const effectiveTargetColumns = computed<string[]>(() => {
  if (selectedCol.value === ALL_RANGE_COLS_TOKEN) {
    return activeRangeColumns.value;
  }
  return selectedCol.value ? [selectedCol.value] : [];
});

function coerceValueLike(raw: string, sample: unknown): unknown {
  if (typeof sample === 'number') {
    const trimmed = raw.trim();
    if (trimmed !== '' && !Number.isNaN(Number(trimmed))) {
      return Number(trimmed);
    }
  }
  if (typeof sample === 'boolean') {
    const lower = raw.trim().toLowerCase();
    if (lower === 'true' || lower === '1') return true;
    if (lower === 'false' || lower === '0') return false;
  }
  return raw;
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    const initScope =
      props.initialScope === 'range' && rangeVisibleRows.value.length > 0
        ? 'range'
        : props.initialScope === 'selected' && selectedVisibleRows.value.length > 0
          ? 'selected'
          : 'page';
    scope.value = initScope;

    let defaultCol =
      (props.initialCol === ALL_RANGE_COLS_TOKEN && activeRangeColumns.value.length > 1
        ? ALL_RANGE_COLS_TOKEN
        : '') ||
      (props.initialCol && props.columns.includes(props.initialCol) ? props.initialCol : '');
    if (!defaultCol && initScope === 'range') {
      if (activeRangeColumns.value.length > 1) {
        defaultCol = ALL_RANGE_COLS_TOKEN;
      } else if (activeRangeColumns.value.length === 1) {
        defaultCol = activeRangeColumns.value[0];
      }
    }
    if (!defaultCol) {
      defaultCol =
        props.columns.find((c) => !pkLowerSet.value.has(c.toLowerCase())) ||
        props.columns[0] ||
        '';
    }
    selectedCol.value = defaultCol;
    valueText.value = props.initialValue ?? '';
    setNullFlag.value = Boolean(props.initialSetNull);
    skipUnchanged.value = true;
    mergeMode.value = 'per_row';
    customKeyCols.value = [];

    await nextTick();
    valueInputRef.value?.focus();
    valueInputRef.value?.select();
  },
);

const hasCompleteAutoKey = computed(() => {
  const colsLower = new Set(props.columns.map((c) => c.toLowerCase()));
  if (props.primaryKeys.length > 0 && props.primaryKeys.every((pk) => colsLower.has(pk.toLowerCase()))) {
    return true;
  }
  return props.uniqueKeys.some(
    (uk) => uk.length > 0 && uk.every((col) => colsLower.has(col.toLowerCase())),
  );
});

const computedChanges = computed(() => {
  const cols = effectiveTargetColumns.value;
  if (cols.length === 0) {
    return {
      newValueByRow: {} as Record<number, unknown>,
      newValuesByRow: {} as Record<number, Record<string, unknown>>,
      modifiedCells: {} as Record<number, Record<string, unknown>>,
      affectedCount: 0,
      affectedCellCount: 0,
      skippedCount: 0,
      originalRowsMap: [] as Record<string, unknown>[],
      rowIndexList: [] as number[],
    };
  }
  const newValueByRow: Record<number, unknown> = {};
  const newValuesByRow: Record<number, Record<string, unknown>> = {};
  const modifiedCells: Record<number, Record<string, unknown>> = {};
  const originalRowsMap: Record<string, unknown>[] = [];
  const rowIndexList: number[] = [];
  let affectedCount = 0;
  let affectedCellCount = 0;
  let skippedCount = 0;

  targetRows.value.forEach((item, localIdx) => {
    const rowChanges: Record<string, unknown> = {};
    for (const col of cols) {
      const origVal = item.row[col];
      const nextVal = setNullFlag.value ? null : coerceValueLike(valueText.value, origVal);
      if (skipUnchanged.value && nextVal === origVal) {
        skippedCount += 1;
        continue;
      }
      rowChanges[col] = nextVal;
      affectedCellCount += 1;
    }
    const changedCols = Object.keys(rowChanges);
    if (changedCols.length === 0) return;

    newValuesByRow[item.origIdx] = rowChanges;
    if (cols.length === 1) {
      newValueByRow[item.origIdx] = rowChanges[cols[0]];
    }
    rowIndexList.push(item.origIdx);
    originalRowsMap[localIdx] = item.row;
    modifiedCells[localIdx] = rowChanges;
    affectedCount += 1;
  });

  return {
    newValueByRow,
    newValuesByRow,
    modifiedCells,
    affectedCount,
    affectedCellCount,
    skippedCount,
    originalRowsMap,
    rowIndexList,
  };
});

const previewPlan = computed<GridMutationPlan | null>(() => {
  const { affectedCount, originalRowsMap, modifiedCells } = computedChanges.value;
  if (affectedCount === 0 || effectiveTargetColumns.value.length === 0) return null;
  return generateGridMutationSql({
    tableName: props.tableName || 'target_table',
    dbName: props.dbName,
    engineKey: props.engineKey,
    columns: props.columns,
    primaryKeys: props.primaryKeys,
    uniqueKeys: props.uniqueKeys,
    preferredKeyColumns: customKeyCols.value,
    mergeMode: mergeMode.value,
    originalRows: originalRowsMap,
    modifiedCells,
    deletedRowIndices: [],
    insertedRows: [],
  });
});

const previewSqlText = computed(() => {
  const stmts = previewPlan.value?.statements ?? [];
  if (stmts.length === 0) return '-- 请输入要批量修改的新值，或取消勾选「跳过值未变化的行」';
  const maxShow = 60;
  if (stmts.length <= maxShow) {
    return stmts.join('\n');
  }
  return `${stmts.slice(0, maxShow).join('\n')}\n-- ... 其余 ${stmts.length - maxShow} 条将在「预览全部 SQL」弹窗中完整展示`;
});

function toggleCustomKeyCol(col: string) {
  const idx = customKeyCols.value.indexOf(col);
  if (idx >= 0) {
    customKeyCols.value.splice(idx, 1);
  } else {
    customKeyCols.value.push(col);
  }
}

function submitApply(openPreviewModal: boolean) {
  const { affectedCount, newValueByRow, newValuesByRow, rowIndexList } = computedChanges.value;
  const cols = effectiveTargetColumns.value;
  if (affectedCount === 0 || cols.length === 0) return;
  emit('apply', {
    targetColumn: cols[0],
    targetColumns: cols,
    targetRowIndices: rowIndexList,
    newValueByRow,
    newValuesByRow,
    openPreviewModal,
    mergeMode: mergeMode.value,
    preferredKeyColumns: [...customKeyCols.value],
  });
}

function handleKeydown(ev: KeyboardEvent) {
  if (!props.visible) return;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    emit('close');
  } else if ((ev.ctrlKey || ev.metaKey) && ev.key === 'Enter') {
    ev.preventDefault();
    submitApply(true);
  }
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop"
    @click.self="emit('close')"
    @keydown="handleKeydown"
  >
    <div class="modal-card batch-edit-modal-card" style="width: min(680px, 94vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 7px">
          <span>{{ scope === 'range' ? '批量修改框选区域列数据' : '整页批量修改字段值' }}</span>
        </span>
        <button class="icon-btn compact" title="关闭 (Esc)" @click="emit('close')">×</button>
      </div>

      <!-- 目标表与主键唯一性状态 -->
      <div class="batch-meta-bar">
        <span
          class="pill"
          :class="
            profileEnv === 'PROD' ? 'pill-prod' : profileEnv === 'TEST' ? 'pill-test' : 'pill-dev'
          "
        >
          {{ profileEnv }}
        </span>
        <span style="font-size: 12px">
          目标表: <strong style="font-family: var(--font-mono)">{{ tableName || '未指定目标表' }}</strong>
        </span>
        <span
          v-if="previewPlan?.keyStrategy === 'primary_key' || (primaryKeys.length > 0 && hasCompleteAutoKey)"
          class="pill pill-dev"
          title="每条 UPDATE 均按主键精准定位，确保单行唯一性"
        >
          主键唯一锁定: {{ (previewPlan?.keyColumns ?? primaryKeys).join(', ') }}
        </span>
        <span
          v-else-if="previewPlan?.keyStrategy === 'unique_index'"
          class="pill pill-dev"
        >
          唯一索引锁定: {{ previewPlan.keyColumns.join(', ') }}
        </span>
        <span
          v-else-if="previewPlan?.keyStrategy === 'custom_key'"
          class="pill pill-test"
        >
          自定义定位列: {{ previewPlan.keyColumns.join(', ') }}
        </span>
        <span v-else class="pill pill-test">
          未检测到完整主键（全列精确匹配）
        </span>
      </div>

      <!-- 1. 列与作用范围 -->
      <div class="batch-row-grid">
        <div class="form-field" style="flex: 1; margin-bottom: 10px">
          <label>选择要批量修改的列</label>
          <select v-model="selectedCol" class="field">
            <option
              v-if="activeRangeColumns.length > 1"
              :value="ALL_RANGE_COLS_TOKEN"
            >
              框选区域全部 {{ activeRangeColumns.length }} 列 ({{ activeRangeColumns.slice(0, 3).join(', ') }}{{ activeRangeColumns.length > 3 ? '...' : '' }})
            </option>
            <optgroup v-if="activeRangeColumns.length > 0" label="框选区域内的列">
              <option v-for="col in activeRangeColumns" :key="`rc-${col}`" :value="col">
                {{ col }}{{ pkLowerSet.has(col.toLowerCase()) ? ' [PK 主键]' : '' }}
              </option>
            </optgroup>
            <optgroup label="结果集全部列">
              <option v-for="col in columns" :key="col" :value="col">
                {{ col }}{{ pkLowerSet.has(col.toLowerCase()) ? ' [PK 主键]' : '' }}
              </option>
            </optgroup>
          </select>
        </div>

        <div class="form-field" style="flex: 1; margin-bottom: 10px">
          <label>批量修改范围</label>
          <select v-model="scope" class="field">
            <option v-if="rangeVisibleRows.length > 0" value="range">
              仅当前框选区域 ({{ rangeVisibleRows.length }} 行 × {{ activeRangeColumns.length || 1 }} 列)
            </option>
            <option value="page">当前页全部可见行 ({{ pageRows.length }} 行)</option>
            <option value="selected" :disabled="selectedVisibleRows.length === 0">
              仅当前已勾选的行 ({{ selectedVisibleRows.length }} 行)
            </option>
          </select>
        </div>
      </div>

      <!-- 2. 统一目标值 -->
      <div class="form-field" style="margin-bottom: 10px">
        <label>统一修改为的值</label>
        <div style="display: flex; align-items: center; gap: 6px">
          <input
            ref="valueInputRef"
            v-model="valueText"
            class="field"
            style="flex: 1"
            :disabled="setNullFlag"
            :placeholder="setNullFlag ? '已选择设为 SQL NULL' : '输入当前页整列要统一修改的新值...'"
            @keydown.enter.prevent="submitApply(true)"
          />
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': setNullFlag }"
            @click="
              setNullFlag = !setNullFlag;
              if (setNullFlag) valueText = '';
            "
          >
            {{ setNullFlag ? '已选 NULL ✓' : '设为 NULL' }}
          </button>
        </div>
        <div style="display: flex; align-items: center; gap: 14px; margin-top: 6px; flex-wrap: wrap">
          <label class="batch-check">
            <input v-model="skipUnchanged" type="checkbox" />
            <span>跳过当前值已相同的行</span>
          </label>
          <span style="font-size: 11.5px; color: var(--text-secondary)">
            预计修改 <strong>{{ computedChanges.affectedCount }}</strong> 行
            <template v-if="effectiveTargetColumns.length > 1">
              / <strong>{{ computedChanges.affectedCellCount }}</strong> 格
            </template>
            <template v-if="computedChanges.skippedCount > 0">
              （已跳过 {{ computedChanges.skippedCount }} 处原值相同）
            </template>
          </span>
        </div>
      </div>

      <!-- 若表无主键/唯一索引，提供可选手动指定唯一键列 -->
      <div v-if="!hasCompleteAutoKey" class="batch-custom-key-box">
        <div style="font-size: 11.5px; color: var(--test); margin-bottom: 5px">
          未检测到可用主键或唯一索引。您可勾选该表的业务唯一列作为 WHERE 条件（不选则默认全列精确匹配）：
        </div>
        <div class="batch-key-chips">
          <button
            v-for="col in columns"
            :key="`ck-${col}`"
            type="button"
            class="batch-key-chip"
            :class="{ active: customKeyCols.includes(col) }"
            @click="toggleCustomKeyCol(col)"
          >
            {{ customKeyCols.includes(col) ? '✓ ' : '' }}{{ col }}
          </button>
        </div>
      </div>

      <div v-if="previewPlan?.warning" class="batch-warn-box">
        {{ previewPlan.warning }}
      </div>

      <!-- 3. 实时 SQL 预览 -->
      <div class="form-field" style="margin-bottom: 0">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 5px; flex-wrap: wrap">
          <label style="margin: 0">
            预览生成的 UPDATE SQL（共 {{ previewPlan?.statements.length ?? 0 }} 条）
          </label>
          <div v-if="previewPlan?.canMergePkIn" style="display: inline-flex; gap: 4px">
            <button
              type="button"
              class="batch-mode-btn"
              :class="{ active: mergeMode === 'per_row' }"
              title="为每一行独立生成带主键 WHERE 的 UPDATE，单条可审可删"
              @click="mergeMode = 'per_row'"
            >
              逐条按主键 UPDATE
            </button>
            <button
              type="button"
              class="batch-mode-btn"
              :class="{ active: mergeMode === 'merge_pk_in' }"
              title="将同值批量更新合并为单条 WHERE pk IN (...)"
              @click="mergeMode = 'merge_pk_in'"
            >
              合并为主键 IN (...)
            </button>
          </div>
        </div>
        <pre class="batch-sql-preview">{{ previewSqlText }}</pre>
      </div>

      <div class="batch-footer">
        <span style="font-size: 11px; color: var(--text-secondary)">
          按主键精确定位单条数据 · 确认前可预览和手工微调 SQL
        </span>
        <div style="display: flex; gap: 8px">
          <button type="button" class="btn" @click="emit('close')">取消</button>
          <button
            type="button"
            class="btn"
            :disabled="computedChanges.affectedCount === 0"
            title="将修改写入当前页表格高亮暂存，便于逐行核对或继续修改其他列"
            @click="submitApply(false)"
          >
            暂存到表格 ({{ computedChanges.affectedCount }})
          </button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="computedChanges.affectedCount === 0"
            title="暂存并立即打开完整 SQL 预览与执行窗口 (Ctrl+Enter)"
            @click="submitApply(true)"
          >
            预览全部 SQL 并执行
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.batch-edit-modal-card {
  max-height: 90vh;
  overflow-y: auto;
}
.batch-meta-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  padding: 6px 8px;
  border-radius: 5px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.batch-row-grid {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}
.batch-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  cursor: pointer;
}
.batch-custom-key-box {
  margin-bottom: 10px;
  padding: 7px 9px;
  border-radius: 5px;
  background: var(--bg-chrome);
  border: 1px dashed rgba(224, 168, 46, 0.55);
}
.batch-key-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  max-height: 76px;
  overflow-y: auto;
}
.batch-key-chip {
  padding: 2px 7px;
  border-radius: 4px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11px;
  cursor: pointer;
}
.batch-key-chip.active {
  border-color: var(--accent, #3b82f6);
  background: var(--accent-soft, rgba(59, 130, 246, 0.16));
  color: var(--text-primary);
  font-weight: 600;
}
.batch-warn-box {
  margin-bottom: 10px;
  padding: 7px 10px;
  border-radius: 5px;
  background: var(--test-bg);
  border: 1px solid rgba(224, 168, 46, 0.4);
  color: var(--test);
  font-size: 11.5px;
}
.batch-mode-btn {
  padding: 2px 8px;
  border-radius: 4px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  color: var(--text-secondary);
  font-size: 11px;
  cursor: pointer;
}
.batch-mode-btn.active {
  border-color: var(--accent, #3b82f6);
  background: var(--accent-soft, rgba(59, 130, 246, 0.16));
  color: var(--text-primary);
  font-weight: 600;
}
.batch-sql-preview {
  margin: 0;
  padding: 8px 10px;
  border-radius: 5px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  max-height: 185px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}
.batch-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 14px;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}
</style>
