<template>
  <footer v-if="columns.length > 0" class="grid-summary-footer" aria-label="结果集实时汇总统计与虚拟公式栏">
    <div class="summary-main-strip">
      <div class="summary-left-metrics">
        <span class="footer-badge-title">列实时汇总</span>
        <el-select v-model="activeStatColumn" size="small" style="width: 155px;" placeholder="选择统计列">
          <el-option v-for="col in allAvailableColumns" :key="col" :label="col" :value="col" />
        </el-select>

        <div class="stat-pills">
          <span class="stat-pill">COUNT: <b>{{ stats.count }}</b></span>
          <span class="stat-pill">非空: <b>{{ stats.nonNull }}</b></span>
          <template v-if="stats.numericCount > 0">
            <span class="stat-pill">SUM: <b>{{ fmtMetric(stats.sum) }}</b></span>
            <span class="stat-pill">AVG: <b>{{ fmtMetric(stats.avg) }}</b></span>
            <span class="stat-pill">MIN: <b>{{ fmtMetric(stats.min) }}</b></span>
            <span class="stat-pill">MAX: <b>{{ fmtMetric(stats.max) }}</b></span>
            <span class="stat-pill accent">P95: <b>{{ fmtMetric(stats.p95) }}</b></span>
          </template>
          <span v-else class="stat-pill muted">文本/非数值列（空值 {{ stats.nullCount }}）</span>
        </div>
      </div>

      <div class="summary-right-tools">
        <el-tag
          v-for="vc in virtualColumns"
          :key="vc.name"
          size="small"
          type="success"
          closable
          @close="removeVirtualCol(vc.name)"
        >
          fx {{ vc.name }}
        </el-tag>
        <el-button size="small" :type="formulaEditorOpen ? 'primary' : 'default'" plain @click="toggleFormulaEditor">
          + 虚拟公式列
        </el-button>
        <el-button size="small" plain @click="emit('open-form-view', 'form')">
          单行表单
        </el-button>
        <el-button size="small" plain @click="emit('open-form-view', 'paste')">
          表格粘贴导入
        </el-button>
        <el-button size="small" type="primary" plain @click="emit('open-spatial-layer')">
          GIS 空间图层
        </el-button>
      </div>
    </div>

    <!-- 安全 AST 虚拟公式列编辑器（零动态脚本执行） -->
    <div v-if="formulaEditorOpen" class="formula-editor-drawer">
      <div class="formula-row">
        <el-input
          v-model="formulaName"
          size="small"
          placeholder="新虚拟列名，如 amount_with_tax"
          style="width: 185px;"
        />
        <el-input
          v-model="formulaExpr"
          size="small"
          class="mono-input"
          placeholder="输入四则运算或函数表达式，如 ROUND([amount] * 1.13, 2) 或 [first_name] || '_' || [id]"
          style="flex: 1; min-width: 240px;"
          @keyup.enter="addOrUpdateVirtualCol"
        />
        <el-button size="small" type="primary" @click="addOrUpdateVirtualCol">应用公式列</el-button>
      </div>

      <div class="formula-helper-row">
        <div class="col-quick-chips">
          <span class="helper-lbl">点击插入字段：</span>
          <button
            v-for="col in columns.slice(0, 10)"
            :key="`chip-${col}`"
            type="button"
            class="col-chip-btn"
            @click="appendColumnRef(col)"
          >
            [{{ col }}]
          </button>
        </div>
        <div class="formula-preview-status">
          <span v-if="formulaPreview.error" class="err-txt">语法提示：{{ formulaPreview.error }}</span>
          <span v-else-if="formulaExpr.trim()" class="ok-txt">
            首行试算值：<code>{{ formulaPreview.value === null ? 'NULL' : formulaPreview.value }}</code>
          </span>
        </div>
      </div>
    </div>
  </footer>
</template>

<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  computeGridColumnStats,
  evaluateVirtualFormulaColumn
} from '../../utils/omniFlagshipTools'

export interface VirtualFormulaColumnDef {
  name: string
  expression: string
}

const props = withDefaults(
  defineProps<{
    columns: string[]
    rows: Array<Record<string, any>>
    virtualColumns?: VirtualFormulaColumnDef[]
  }>(),
  {
    virtualColumns: () => []
  }
)

const emit = defineEmits<{
  (e: 'update:virtualColumns', next: VirtualFormulaColumnDef[]): void
  (e: 'open-form-view', mode: 'form' | 'paste'): void
  (e: 'open-spatial-layer'): void
}>()

const activeStatColumn = ref('')
const formulaEditorOpen = ref(false)
const formulaName = ref('calc_metric')
const formulaExpr = ref('')

const allAvailableColumns = computed(() => {
  const base = [...props.columns]
  for (const vc of props.virtualColumns) {
    if (!base.includes(vc.name)) base.push(vc.name)
  }
  return base
})

const pickDefaultStatColumn = () => {
  if (allAvailableColumns.value.length === 0) {
    activeStatColumn.value = ''
    return
  }
  if (activeStatColumn.value && allAvailableColumns.value.includes(activeStatColumn.value)) {
    return
  }
  // Prefer the first column that has numeric values in the first row
  const firstRow = props.rows[0]
  if (firstRow) {
    const numCol = allAvailableColumns.value.find((c) => {
      const v = firstRow[c]
      return typeof v === 'number' || (typeof v === 'string' && /^-?\d+(?:\.\d+)?$/.test(v.trim()))
    })
    if (numCol) {
      activeStatColumn.value = numCol
      return
    }
  }
  activeStatColumn.value = allAvailableColumns.value[0]
}

watch(
  () => [props.columns, props.rows.length, props.virtualColumns.length],
  () => {
    pickDefaultStatColumn()
  },
  { immediate: true }
)

const stats = computed(() => {
  if (!activeStatColumn.value) {
    return {
      column: '',
      count: props.rows.length,
      nonNull: 0,
      nullCount: props.rows.length,
      numericCount: 0,
      sum: null,
      avg: null,
      min: null,
      max: null,
      p95: null
    }
  }
  return computeGridColumnStats(props.rows, activeStatColumn.value)
})

const fmtMetric = (val: number | null): string => {
  if (val === null || val === undefined) return '-'
  return Number.isInteger(val) ? val.toLocaleString() : val.toLocaleString(undefined, { maximumFractionDigits: 4 })
}

const toggleFormulaEditor = () => {
  formulaEditorOpen.value = !formulaEditorOpen.value
}

const appendColumnRef = (col: string) => {
  formulaExpr.value = formulaExpr.value ? `${formulaExpr.value} [${col}]` : `[${col}]`
}

const formulaPreview = computed(() => {
  const expr = formulaExpr.value.trim()
  if (!expr) return { value: null, error: '' }
  try {
    const sampleRow = props.rows[0] || {}
    const val = evaluateVirtualFormulaColumn(expr, sampleRow)
    return { value: val, error: '' }
  } catch (err: any) {
    return { value: null, error: err?.message || '表达式无效' }
  }
})

const addOrUpdateVirtualCol = () => {
  const cleanName = formulaName.value.trim().replace(/[^A-Za-z0-9_\u4e00-\u9fa5]/g, '_')
  const cleanExpr = formulaExpr.value.trim()
  if (!cleanName || !cleanExpr) {
    ElMessage.warning('请填写虚拟列名称与计算公式')
    return
  }
  if (formulaPreview.value.error) {
    ElMessage.error(`公式语法有误：${formulaPreview.value.error}`)
    return
  }
  const next = props.virtualColumns.filter((c) => c.name !== cleanName)
  next.push({ name: cleanName, expression: cleanExpr })
  emit('update:virtualColumns', next)
  activeStatColumn.value = cleanName
  ElMessage.success(`已添加虚拟公式列【${cleanName}】`)
}

const removeVirtualCol = (name: string) => {
  emit(
    'update:virtualColumns',
    props.virtualColumns.filter((c) => c.name !== name)
  )
}
</script>

<style scoped>
.grid-summary-footer {
  position: sticky;
  inset-block-end: 0;
  z-index: 4;
  background: var(--c-muted-bg);
  border-top: 1px solid var(--c-border);
  padding: 7px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.summary-main-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.summary-left-metrics,
.summary-right-tools {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.footer-badge-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--c-text-2);
}

.stat-pills {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.stat-pill {
  font-size: 11.5px;
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-text-2);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}

.stat-pill.accent {
  border-color: var(--c-accent);
  color: var(--c-accent);
}

.stat-pill.muted {
  color: var(--c-text-3);
}

.formula-editor-drawer {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.formula-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.formula-helper-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 11.5px;
}

.col-quick-chips {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.helper-lbl {
  color: var(--c-text-3);
}

.col-chip-btn {
  padding: 1px 6px;
  border-radius: 4px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11px;
  cursor: pointer;
}

.col-chip-btn:hover {
  border-color: var(--c-accent);
  color: var(--c-accent);
}

.mono-input :deep(input) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.err-txt {
  color: var(--c-danger);
}

.ok-txt {
  color: var(--c-success);
}
</style>
