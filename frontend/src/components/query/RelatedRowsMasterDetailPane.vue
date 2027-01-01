<template>
  <section v-if="visible" class="md-pane" aria-label="外键关联行主子表联动分栏">
    <div class="md-head">
      <div class="md-head-left">
        <el-tag size="small" type="primary" effect="dark">主子表关联钻取</el-tag>
        <span class="md-origin">
          当前记录：<b>{{ tableName || '当前表' }}</b>.<code>{{ columnName }}</code> =
          <code class="md-val-pill">{{ displayCellValue }}</code>
        </span>
        <span v-if="loading" class="md-muted">正在探测物理外键与关联记录...</span>
        <span v-else class="md-muted">
          上游父表 {{ parentRelations.length }} 组 · 下游子表 {{ childRelations.length }} 组
        </span>
      </div>
      <div class="md-head-right">
        <el-button size="small" plain :loading="loading" @click="fetchRelatedRows">刷新关联</el-button>
        <el-button size="small" link @click="emit('close')">关闭分栏</el-button>
      </div>
    </div>

    <el-alert
      v-if="errorMessage"
      type="warning"
      :title="errorMessage"
      :closable="false"
      show-icon
      style="margin-bottom: 8px;"
    />

    <el-tabs v-model="activeDirection" size="small" class="md-tabs" v-loading="loading">
      <el-tab-pane :label="`↑ 上游父表关联 (${parentRelations.length})`" name="parents">
        <el-empty v-if="!loading && parentRelations.length === 0" description="未匹配到上游父表外键记录" :image-size="48" />
        <div v-else class="rel-list">
          <div v-for="(rel, idx) in parentRelations" :key="`p-${idx}`" class="rel-block">
            <div class="rel-block-head">
              <div>
                <el-tag size="small" type="success" effect="plain">父表</el-tag>
                <strong style="margin-left: 6px;">{{ rel.tableName }}</strong>
                <span class="md-muted" style="margin-left: 8px;">
                  关联条件：<code>{{ rel.targetColumn }} = {{ rel.matchValue ?? displayCellValue }}</code>
                  （{{ rel.rows.length }} 行）
                </span>
              </div>
              <el-button size="small" link type="primary" @click="openRelationSql(rel)">
                在主编辑器查询此表 →
              </el-button>
            </div>
            <el-table
              v-if="rel.rows.length > 0"
              :data="rel.rows"
              size="small"
              border
              stripe
              max-height="190"
              @row-dblclick="(row: any) => drillIntoRelatedRow(rel, row)"
            >
              <el-table-column
                v-for="col in rel.columns"
                :key="col"
                :prop="col"
                :label="col"
                min-width="115"
                show-overflow-tooltip
              />
            </el-table>
            <div v-else class="md-muted" style="padding: 6px 0;">未查到对应父表行</div>
          </div>
        </div>
      </el-tab-pane>

      <el-tab-pane :label="`↓ 下游子表引用 (${childRelations.length})`" name="children">
        <el-empty v-if="!loading && childRelations.length === 0" description="未匹配到下游子表外键引用记录" :image-size="48" />
        <div v-else class="rel-list">
          <div v-for="(rel, idx) in childRelations" :key="`c-${idx}`" class="rel-block">
            <div class="rel-block-head">
              <div>
                <el-tag size="small" type="warning" effect="plain">子表</el-tag>
                <strong style="margin-left: 6px;">{{ rel.tableName }}</strong>
                <span class="md-muted" style="margin-left: 8px;">
                  外键列：<code>{{ rel.targetColumn }}</code>（{{ rel.rows.length }} 行）
                </span>
              </div>
              <el-button size="small" link type="primary" @click="openRelationSql(rel)">
                在主编辑器查询此表 →
              </el-button>
            </div>
            <el-table
              v-if="rel.rows.length > 0"
              :data="rel.rows"
              size="small"
              border
              stripe
              max-height="190"
              @row-dblclick="(row: any) => drillIntoRelatedRow(rel, row)"
            >
              <el-table-column
                v-for="col in rel.columns"
                :key="col"
                :prop="col"
                :label="col"
                min-width="115"
                show-overflow-tooltip
              />
            </el-table>
            <div v-else class="md-muted" style="padding: 6px 0;">当前记录尚无子表引用明细</div>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import request from '../../utils/request'

interface NormalizedRelation {
  tableName: string
  targetColumn: string
  sourceColumn: string
  matchValue?: unknown
  columns: string[]
  rows: Array<Record<string, unknown>>
}

const props = defineProps<{
  visible: boolean
  instanceId: number | string
  dbName: string
  tableName: string
  columnName: string
  cellValue: unknown
  rowData?: Record<string, unknown> | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'apply-sql', sql: string): void
  (e: 'drill-deeper', payload: { tableName: string; columnName: string; cellValue: unknown; rowData: Record<string, unknown> }): void
}>()

const loading = ref(false)
const errorMessage = ref('')
const activeDirection = ref<'parents' | 'children'>('parents')
const parentRelations = ref<NormalizedRelation[]>([])
const childRelations = ref<NormalizedRelation[]>([])

const displayCellValue = computed(() =>
  props.cellValue === null || props.cellValue === undefined ? 'NULL' : String(props.cellValue)
)

const normalizeRelList = (raw: unknown): NormalizedRelation[] => {
  if (!Array.isArray(raw)) return []
  return raw.map((item: any) => {
    const rows = Array.isArray(item?.rows) ? item.rows : []
    const cols = Array.isArray(item?.columns) && item.columns.length > 0
      ? item.columns
      : rows[0] && typeof rows[0] === 'object'
        ? Object.keys(rows[0])
        : []
    return {
      tableName: String(item?.tableName || item?.targetTable || item?.relatedTable || 'unknown_table'),
      targetColumn: String(item?.targetColumn || item?.referencedColumn || item?.fkColumn || 'id'),
      sourceColumn: String(item?.sourceColumn || props.columnName || ''),
      matchValue: item?.matchValue ?? props.cellValue,
      columns: cols,
      rows
    }
  })
}

const fetchRelatedRows = async () => {
  if (!props.visible || !props.instanceId || !props.dbName || !props.tableName) return
  loading.value = true
  errorMessage.value = ''
  try {
    const res: any = await request.post('/v1/platform-parity/related-rows', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      tableName: props.tableName,
      columnName: props.columnName,
      cellValue: props.cellValue,
      rowData: props.rowData || undefined,
      limit: 50
    })
    const d = res?.data || {}
    parentRelations.value = normalizeRelList(d.parents ?? d.parentRelations ?? d.upstream)
    childRelations.value = normalizeRelList(d.children ?? d.childRelations ?? d.downstream)
    if (parentRelations.value.length === 0 && childRelations.value.length > 0) {
      activeDirection.value = 'children'
    } else {
      activeDirection.value = 'parents'
    }
  } catch (e: any) {
    errorMessage.value = e?.message || '未能拉取关联行数据，请确认当前表存在外键或命名关联列'
    parentRelations.value = []
    childRelations.value = []
  } finally {
    loading.value = false
  }
}

const formatSqlLiteral = (val: unknown): string => {
  if (val === null || val === undefined) return 'NULL'
  if (typeof val === 'number' && Number.isFinite(val)) return String(val)
  const s = String(val)
  if (/^-?\d+(\.\d+)?$/.test(s)) return s
  return `'${s.replace(/'/g, "''")}'`
}

const openRelationSql = (rel: NormalizedRelation) => {
  const val = rel.matchValue ?? props.cellValue
  const sql = `SELECT * FROM ${rel.tableName} WHERE ${rel.targetColumn} = ${formatSqlLiteral(val)} LIMIT 50;`
  emit('apply-sql', sql)
}

const drillIntoRelatedRow = (rel: NormalizedRelation, row: Record<string, unknown>) => {
  const firstCol = rel.columns[0] || rel.targetColumn
  emit('drill-deeper', {
    tableName: rel.tableName,
    columnName: firstCol,
    cellValue: row[firstCol],
    rowData: row
  })
}

watch(
  () => [props.visible, props.instanceId, props.dbName, props.tableName, props.columnName, props.cellValue],
  () => {
    if (props.visible) {
      void fetchRelatedRows()
    }
  },
  { immediate: true }
)
</script>

<style scoped>
.md-pane {
  margin-top: 10px;
  border: 1px solid var(--c-accent-border, #bfdbfe);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-surface);
}
.md-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}
.md-head-left, .md-head-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.md-origin {
  font-size: 12.5px;
  color: var(--c-text);
}
.md-val-pill {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}
.md-muted {
  font-size: 12px;
  color: var(--c-text-3);
}
.rel-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.rel-block {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--c-muted-bg);
}
.rel-block-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 6px;
}
</style>
