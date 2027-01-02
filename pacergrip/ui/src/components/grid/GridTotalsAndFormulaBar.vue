<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useI18n } from '../../i18n';
import {
  computeStickyGridTotals,
  computeVirtualFormulaColumnValues,
  evaluateSafeRowFormula,
  validateSafeFormulaExpression,
  type GridColumnTotalSummary,
  type VirtualFormulaColumnDef,
} from '../../utils/omniStudioTools';

const props = defineProps<{
  visible: boolean;
  columns: string[];
  rows: Record<string, unknown>[];
  selectedColumn?: string;
  selectedRow?: Record<string, unknown> | null;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'open-virtual-result', payload: { title: string; columns: string[]; rows: Record<string, unknown>[] }): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const { t } = useI18n();

const focusColumn = ref('');
const showAllTotalsMatrix = ref(false);
const showFormulaPanel = ref(false);

const formulaName = ref('calc_total');
const formulaExpr = ref('');
const formulaPrecision = ref(2);
const formulaDefs = ref<VirtualFormulaColumnDef[]>([]);

watch(
  () => [props.selectedColumn, props.columns] as const,
  ([sel, cols]) => {
    if (sel && cols.includes(sel)) {
      focusColumn.value = sel;
    } else if (!focusColumn.value || !cols.includes(focusColumn.value)) {
      focusColumn.value = cols[0] ?? '';
    }
    if (!formulaExpr.value && cols.length >= 2) {
      formulaExpr.value = `ROUND(${cols[0]} * 1, 2)`;
    }
  },
  { immediate: true },
);

const totalsByColumn = computed<Record<string, GridColumnTotalSummary>>(() =>
  props.visible ? computeStickyGridTotals(props.rows, props.columns) : {},
);

const activeTotal = computed<GridColumnTotalSummary | null>(() =>
  focusColumn.value ? (totalsByColumn.value[focusColumn.value] ?? null) : null,
);

const validation = computed(() => validateSafeFormulaExpression(formulaExpr.value));

const samplePreviewVal = computed(() => {
  if (!validation.value.valid) return null;
  const sample = props.selectedRow ?? props.rows[0] ?? {};
  return evaluateSafeRowFormula(formulaExpr.value, sample, formulaPrecision.value);
});

function addVirtualFormulaCol() {
  const name = formulaName.value.trim();
  if (!name) {
    emit('notify', '请输入虚拟计算列名称', 'warn');
    return;
  }
  if (!validation.value.valid) {
    emit('notify', validation.value.error || '计算公式不合法', 'error');
    return;
  }
  const existingIdx = formulaDefs.value.findIndex((f) => f.name === name);
  const entry: VirtualFormulaColumnDef = {
    id: `vf_${Date.now().toString(36)}`,
    name,
    expression: formulaExpr.value.trim(),
    precision: formulaPrecision.value,
  };
  if (existingIdx >= 0) {
    formulaDefs.value.splice(existingIdx, 1, entry);
  } else {
    formulaDefs.value.push(entry);
  }
  formulaName.value = `calc_${formulaDefs.value.length + 1}`;
  emit('notify', `已添加安全虚拟公式列「${name}」`);
}

function removeFormulaDef(id: string) {
  formulaDefs.value = formulaDefs.value.filter((f) => f.id !== id);
}

function insertColToken(col: string) {
  const token = /^[A-Za-z_][A-Za-z0-9_]*$/.test(col) ? col : `[${col}]`;
  formulaExpr.value = formulaExpr.value ? `${formulaExpr.value} ${token}` : token;
}

const computedVirtualPreviewRows = computed(() => {
  if (formulaDefs.value.length === 0 || props.rows.length === 0) return [];
  return computeVirtualFormulaColumnValues(props.rows.slice(0, 6), formulaDefs.value);
});

function materializeWithFormulaColumns() {
  if (formulaDefs.value.length === 0) return;
  const computedCols = computeVirtualFormulaColumnValues(props.rows, formulaDefs.value);
  const mergedRows = props.rows.map((r, idx) => ({
    ...r,
    ...(computedCols[idx] ?? {}),
  }));
  const mergedColNames = [
    ...props.columns,
    ...formulaDefs.value.map((f) => f.name).filter((n) => !props.columns.includes(n)),
  ];
  emit('open-virtual-result', {
    title: `带虚拟计算列 (${formulaDefs.value.length})`,
    columns: mergedColNames,
    rows: mergedRows,
  });
}
</script>

<template>
  <div v-if="visible" class="gtf-bar" role="region" :aria-label="t('gridTotalsFooterTitle')">
    <!-- Sticky Summary Totals Row -->
    <div class="gtf-summary-strip">
      <span class="pill pill-accent">{{ t('gridTotalsFooterTitle') }}</span>

      <select v-model="focusColumn" class="field gtf-col-select" title="选择汇总统计列">
        <option v-for="c in columns" :key="`gtf-${c}`" :value="c">{{ c }}</option>
      </select>

      <template v-if="activeTotal">
        <span class="gtf-stat">COUNT: <strong>{{ activeTotal.count }}</strong></span>
        <span class="gtf-stat">NON_NULL: <strong>{{ activeTotal.nonNull }}</strong></span>
        <template v-if="activeTotal.numericCount > 0">
          <span class="gtf-stat">SUM: <strong>{{ activeTotal.sum }}</strong></span>
          <span class="gtf-stat">AVG: <strong>{{ activeTotal.avg }}</strong></span>
          <span class="gtf-stat">MIN: <strong>{{ activeTotal.min }}</strong></span>
          <span class="gtf-stat">MAX: <strong>{{ activeTotal.max }}</strong></span>
          <span class="gtf-stat gtf-p95">P95: <strong>{{ activeTotal.p95 }}</strong></span>
        </template>
        <template v-else>
          <span v-if="activeTotal.min !== null" class="gtf-stat">MIN: <strong>{{ activeTotal.min }}</strong></span>
          <span v-if="activeTotal.max !== null" class="gtf-stat">MAX: <strong>{{ activeTotal.max }}</strong></span>
        </template>
      </template>

      <div class="gtf-right-btns">
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': showAllTotalsMatrix }"
          @click="showAllTotalsMatrix = !showAllTotalsMatrix"
        >
          全列汇总矩阵
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': showFormulaPanel || formulaDefs.length > 0 }"
          @click="showFormulaPanel = !showFormulaPanel"
        >
          虚拟公式列{{ formulaDefs.length > 0 ? ` (${formulaDefs.length})` : '' }}
        </button>
        <button type="button" class="icon-btn compact" title="收起汇总底栏" @click="emit('close')">✕</button>
      </div>
    </div>

    <!-- Expandable Multi-Column Totals Matrix -->
    <div v-if="showAllTotalsMatrix" class="gtf-matrix-wrap">
      <table class="dg-grid">
        <thead>
          <tr>
            <th>字段名</th>
            <th>COUNT</th>
            <th>NON_NULL</th>
            <th>SUM</th>
            <th>AVG</th>
            <th>MIN</th>
            <th>MAX</th>
            <th>P95 分位</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="c in columns" :key="`mx-${c}`">
            <td style="font-family: var(--font-mono); font-weight: 600">{{ c }}</td>
            <td>{{ totalsByColumn[c]?.count ?? 0 }}</td>
            <td>{{ totalsByColumn[c]?.nonNull ?? 0 }}</td>
            <td>{{ totalsByColumn[c]?.sum ?? '-' }}</td>
            <td>{{ totalsByColumn[c]?.avg ?? '-' }}</td>
            <td>{{ totalsByColumn[c]?.min ?? '-' }}</td>
            <td>{{ totalsByColumn[c]?.max ?? '-' }}</td>
            <td>{{ totalsByColumn[c]?.p95 ?? '-' }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- Safe Virtual Formula Columns Manager (Zero eval / Zero Function) -->
    <div v-if="showFormulaPanel" class="gtf-formula-pane">
      <div class="gtf-formula-row">
        <input
          v-model="formulaName"
          class="field"
          style="width: 135px; height: 26px; font-family: var(--font-mono)"
          placeholder="新列名"
        />
        <span>=</span>
        <input
          v-model="formulaExpr"
          class="field"
          style="flex: 1; height: 26px; font-family: var(--font-mono)"
          placeholder="输入安全算术/函数表达式，如 ROUND(price * qty, 2) 或 IF(amount > 100, 'VIP', 'STD')"
        />
        <label style="font-size: 11px; white-space: nowrap">
          小数位
          <input v-model.number="formulaPrecision" type="number" min="0" max="8" class="field" style="width: 52px; height: 26px" />
        </label>
        <button type="button" class="btn btn-sm btn-primary" :disabled="!validation.valid" @click="addVirtualFormulaCol">
          + 添加计算列
        </button>
      </div>

      <div class="gtf-chip-bar">
        <span style="font-size: 11px; color: var(--text-secondary)">点击插入列引用：</span>
        <button
          v-for="c in columns.slice(0, 14)"
          :key="`fc-${c}`"
          type="button"
          class="cell-chip-btn"
          @click="insertColToken(c)"
        >
          {{ c }}
        </button>
        <span style="margin-left: auto; font-size: 11.5px">
          <template v-if="validation.valid">
            当前行试算结果: <strong style="font-family: var(--font-mono); color: var(--accent)">{{ samplePreviewVal ?? 'NULL' }}</strong>
          </template>
          <span v-else style="color: var(--prod)">{{ validation.error }}</span>
        </span>
      </div>

      <div v-if="formulaDefs.length > 0" class="gtf-active-formulas">
        <div class="gtf-formula-tags">
          <span v-for="def in formulaDefs" :key="def.id" class="pill pill-dev" style="gap: 6px">
            <strong>{{ def.name }}</strong> = {{ def.expression }}
            <button
              type="button"
              style="border: none; background: transparent; color: inherit; cursor: pointer; padding: 0 2px"
              @click="removeFormulaDef(def.id)"
            >
              ×
            </button>
          </span>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            style="margin-left: auto"
            @click="materializeWithFormulaColumns"
          >
            生成含虚拟列的结果集标签页
          </button>
        </div>

        <div v-if="computedVirtualPreviewRows.length > 0" class="gtf-preview-mini">
          <span
            v-for="(r, idx) in computedVirtualPreviewRows"
            :key="`vp-${idx}`"
            class="pill pill-neutral"
            style="font-family: var(--font-mono)"
          >
            #{{ idx + 1 }}:
            {{ formulaDefs.map((f) => `${f.name}=${r[f.name] ?? 'NULL'}`).join(', ') }}
          </span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.gtf-bar {
  position: sticky;
  bottom: 0;
  z-index: 6;
  border-top: 1px solid var(--border);
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
}
.gtf-summary-strip {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 10px;
  flex-wrap: wrap;
  font-size: 11.5px;
}
.gtf-col-select {
  width: 150px;
  height: 24px;
  padding: 1px 6px;
  font-size: 11.5px;
  font-family: var(--font-mono);
}
.gtf-stat {
  color: var(--text-secondary);
  font-family: var(--font-mono);
}
.gtf-stat strong {
  color: var(--text-primary);
}
.gtf-p95 strong {
  color: var(--accent);
}
.gtf-right-btns {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 5px;
}
.gtf-matrix-wrap {
  max-height: 150px;
  overflow: auto;
  border-top: 1px solid var(--border);
}
.gtf-formula-pane {
  padding: 6px 10px;
  border-top: 1px solid var(--border);
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.gtf-formula-row,
.gtf-chip-bar,
.gtf-formula-tags,
.gtf-preview-mini {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.gtf-active-formulas {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
</style>
