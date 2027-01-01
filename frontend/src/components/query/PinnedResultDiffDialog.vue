<template>
  <el-dialog
    :model-value="modelValue"
    title="钉住结果集 vs 当前结果集 · 左右并排差异比对"
    width="min(1120px, 94vw)"
    append-to-body
    destroy-on-close
    @update:model-value="handleVisibleChange"
  >
    <div v-if="pinnedSnapshot" class="pdiff-wrap">
      <div class="pdiff-bar">
        <div class="pdiff-bar-left">
          <el-tag size="small" type="warning" effect="plain">
            左侧（钉住快照）：{{ pinnedSnapshot.label }} · {{ pinnedSnapshot.rows.length }} 行 ({{ pinnedSnapshot.pinnedAt }})
          </el-tag>
          <el-tag size="small" type="primary" effect="plain">
            右侧（当前结果）：{{ currentLabel }} · {{ currentRows.length }} 行
          </el-tag>
        </div>
        <div class="pdiff-bar-right">
          <span class="pdiff-lbl">对齐主键列：</span>
          <el-select v-model="selectedKeyCol" size="small" clearable placeholder="按行号对齐" style="width: 155px;">
            <el-option v-for="col in commonColumns" :key="col" :label="col" :value="col" />
          </el-select>
          <el-checkbox v-model="onlyDiffRows" size="small">仅显示差异行</el-checkbox>
        </div>
      </div>

      <div class="pdiff-kpi">
        <el-tag size="small" type="info" effect="plain">总比对 {{ diffReport.summary.total }} 行</el-tag>
        <el-tag size="small" type="success" effect="plain">一致 {{ diffReport.summary.same }}</el-tag>
        <el-tag size="small" type="warning" effect="dark">修改 {{ diffReport.summary.modified }}</el-tag>
        <el-tag size="small" type="primary" effect="dark">新增 {{ diffReport.summary.added }}</el-tag>
        <el-tag size="small" type="danger" effect="dark">缺失/删除 {{ diffReport.summary.removed }}</el-tag>
      </div>

      <div class="pdiff-table-wrap">
        <table class="pdiff-table">
          <thead>
            <tr>
              <th style="width: 86px;">差异状态</th>
              <th style="width: 100px;">{{ selectedKeyCol || '行序号' }}</th>
              <th v-for="col in diffReport.columns" :key="col">{{ col }}</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="(row, rIdx) in displayedRows"
              :key="`dr-${rIdx}`"
              :class="`row-kind-${row.kind.toLowerCase()}`"
            >
              <td>
                <el-tag size="small" :type="kindTagType(row.kind)" effect="plain">{{ kindLabel(row.kind) }}</el-tag>
              </td>
              <td class="mono-cell">{{ row.rowKey }}</td>
              <td
                v-for="cell in row.cells"
                :key="`${rIdx}-${cell.column}`"
                class="mono-cell"
                :class="{ 'is-cell-changed': cell.changed && row.kind === 'MODIFIED' }"
              >
                <template v-if="row.kind === 'MODIFIED' && cell.changed">
                  <div class="diff-old">{{ cell.leftValue }}</div>
                  <div class="diff-new">→ {{ cell.rightValue }}</div>
                </template>
                <template v-else-if="row.kind === 'REMOVED'">
                  <span class="diff-old">{{ cell.leftValue }}</span>
                </template>
                <template v-else-if="row.kind === 'ADDED'">
                  <span class="diff-new">{{ cell.rightValue }}</span>
                </template>
                <template v-else>
                  <span>{{ cell.rightValue }}</span>
                </template>
              </td>
            </tr>
          </tbody>
        </table>
        <el-empty v-if="displayedRows.length === 0" description="两份结果集完全一致，无任何差异" :image-size="56" />
      </div>
    </div>
    <el-empty v-else description="请先在结果网格工具栏点击「钉住结果」保存基线快照" :image-size="60" />

    <template #footer>
      <el-button @click="handleVisibleChange(false)">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  diffPinnedResultSets,
  type DiffRowKind,
  type PinnedResultSnapshot
} from '../../utils/ultimateParityHelpers'
import type { GridRow } from '../../utils/webGridTools'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    pinnedSnapshot: PinnedResultSnapshot | null
    currentColumns: string[]
    currentRows: GridRow[]
    currentLabel?: string
  }>(),
  {
    currentLabel: '当前查询结果'
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', visible: boolean): void
}>()

const selectedKeyCol = ref<string>('')
const onlyDiffRows = ref(false)

const commonColumns = computed(() => {
  if (!props.pinnedSnapshot) return []
  const curSet = new Set(props.currentColumns)
  return props.pinnedSnapshot.columns.filter((c) => curSet.has(c))
})

watch(
  () => [props.modelValue, props.pinnedSnapshot, props.currentColumns],
  () => {
    if (props.modelValue && !selectedKeyCol.value && commonColumns.value.length > 0) {
      const idCol = commonColumns.value.find((c) => /^(id|pk|order_no|code)$/i.test(c))
      selectedKeyCol.value = idCol || ''
    }
  },
  { immediate: true }
)

const diffReport = computed(() => {
  if (!props.pinnedSnapshot) {
    return {
      columns: [],
      keyColumn: null,
      summary: { same: 0, modified: 0, added: 0, removed: 0, total: 0 },
      rows: []
    }
  }
  return diffPinnedResultSets(
    { columns: props.pinnedSnapshot.columns, rows: props.pinnedSnapshot.rows },
    { columns: props.currentColumns, rows: props.currentRows },
    selectedKeyCol.value || null
  )
})

const displayedRows = computed(() => {
  const rows = diffReport.value.rows
  const filtered = onlyDiffRows.value ? rows.filter((r) => r.kind !== 'SAME') : rows
  return filtered.slice(0, 300)
})

const kindLabel = (k: DiffRowKind) => {
  if (k === 'MODIFIED') return '变更'
  if (k === 'ADDED') return '新增'
  if (k === 'REMOVED') return '缺失'
  return '一致'
}

const kindTagType = (k: DiffRowKind): 'success' | 'warning' | 'primary' | 'danger' => {
  if (k === 'MODIFIED') return 'warning'
  if (k === 'ADDED') return 'primary'
  if (k === 'REMOVED') return 'danger'
  return 'success'
}

const handleVisibleChange = (v: boolean) => {
  emit('update:modelValue', v)
}
</script>

<style scoped>
.pdiff-wrap { display: flex; flex-direction: column; gap: 10px; }
.pdiff-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.pdiff-bar-left, .pdiff-bar-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pdiff-lbl { font-size: 12px; color: var(--c-text-3); }
.pdiff-kpi { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pdiff-table-wrap { max-height: 460px; overflow: auto; border: 1px solid var(--c-border); border-radius: 6px; }
.pdiff-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.pdiff-table th, .pdiff-table td { padding: 6px 8px; border-bottom: 1px solid var(--c-border); border-right: 1px solid var(--c-border); text-align: left; vertical-align: top; }
.pdiff-table th { position: sticky; top: 0; background: var(--c-muted-bg); z-index: 2; font-weight: 600; white-space: nowrap; }
.mono-cell { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; max-width: 240px; word-break: break-all; }
.row-kind-added { background: rgba(37, 99, 235, 0.06); }
.row-kind-removed { background: rgba(239, 68, 68, 0.06); }
.is-cell-changed { background: rgba(245, 158, 11, 0.14); }
.diff-old { color: #b91c1c; text-decoration: line-through; font-size: 11.5px; }
.diff-new { color: #047857; font-weight: 600; }
</style>
