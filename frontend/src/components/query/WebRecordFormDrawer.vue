<template>
  <el-drawer
    :model-value="modelValue"
    title="单记录表单检视与电子表格批量粘贴生成工具"
    size="660px"
    append-to-body
    @update:model-value="handleVisibleChange"
  >
    <el-tabs v-model="activeMode" class="record-drawer-tabs">
      <!-- ==================== Tab 1: 单行纵向表单视图 ==================== -->
      <el-tab-pane label="单行纵向表单视图" name="form">
        <div v-if="columns.length === 0 || rows.length === 0" class="empty-box">
          <el-empty description="当前窗口暂无查询结果行，请先执行一条查询后再打开表单检视，或切换至「表格粘贴生成 SQL」页签" :image-size="60" />
        </div>
        <template v-else>
          <div class="form-nav-bar">
            <div class="nav-controls">
              <el-button size="small" :disabled="currentRowIdx <= 0" @click="goPrevRow">← 上一条</el-button>
              <span class="nav-counter">
                第 <b>{{ currentRowIdx + 1 }}</b> / {{ rows.length }} 条记录
              </span>
              <el-button size="small" :disabled="currentRowIdx >= rows.length - 1" @click="goNextRow">下一条 →</el-button>
            </div>
            <div class="filter-controls">
              <el-input
                v-model="fieldKeyword"
                size="small"
                clearable
                placeholder="检索列名或注释..."
                style="width: 175px;"
              />
              <el-switch v-model="onlyNonNull" size="small" active-text="仅看非空" />
            </div>
          </div>

          <div class="vertical-fields-scroll" role="region" aria-label="单记录字段明细表单" tabindex="0">
            <div v-for="col in visibleFormColumns" :key="col" class="field-row-card">
              <div class="field-meta-head">
                <div class="field-name-wrap">
                  <code class="field-col-name">{{ col }}</code>
                  <el-tag v-if="getColMeta(col)?.columnKey === 'PRI'" size="small" type="danger" effect="plain">PK</el-tag>
                  <span v-if="getColMeta(col)?.columnType" class="field-type-text">{{ getColMeta(col)?.columnType }}</span>
                  <el-tag v-if="resolveMask(col)" size="small" type="warning" effect="light">{{ resolveMask(col) }}</el-tag>
                </div>
                <div class="field-quick-btns">
                  <el-button size="small" link type="primary" @click="fillUuid(col)">填充 UUID</el-button>
                  <el-button size="small" link type="primary" @click="fillCurrentTimestamp(col)">当前时间</el-button>
                  <el-button size="small" link @click="fillNullValue(col)">置 NULL</el-button>
                </div>
              </div>
              <div v-if="getColMeta(col)?.columnComment" class="field-comment-sub">
                {{ getColMeta(col)?.columnComment }}
              </div>
              <el-input
                :model-value="draftValues[col] === null ? 'NULL' : String(draftValues[col] ?? '')"
                size="small"
                class="mono-input"
                @update:model-value="(v: string) => handleFieldEdit(col, v)"
              />
            </div>

            <el-empty v-if="visibleFormColumns.length === 0" description="无匹配的字段" :image-size="48" />
          </div>

          <div class="sql-preview-footer">
            <div class="preview-head">
              <div class="panel-btn-group">
                <strong>变更 SQL 预览</strong>
                <el-radio-group v-model="singleRowSqlMode" size="small">
                  <el-radio-button value="UPDATE">UPDATE 当前行</el-radio-button>
                  <el-radio-button value="INSERT">INSERT 克隆新行</el-radio-button>
                </el-radio-group>
              </div>
              <div class="panel-btn-group">
                <el-button size="small" @click="resetDraftFromCurrentRow">重置草稿</el-button>
                <el-button size="small" :disabled="!exportAllowed" @click="copyPreviewSql(singleRowGeneratedSql)">复制 SQL</el-button>
                <el-button size="small" type="primary" @click="pushToTicket(singleRowGeneratedSql, '单记录表单编辑变更')">
                  带入变更工单 →
                </el-button>
              </div>
            </div>
            <pre class="sql-code-box">{{ singleRowGeneratedSql }}</pre>
          </div>
        </template>
      </el-tab-pane>

      <!-- ==================== Tab 2: 表格粘贴批量生成 INSERT / UPSERT ==================== -->
      <el-tab-pane label="表格粘贴批量 INSERT / UPSERT" name="paste">
        <el-form label-position="top" size="small">
          <el-row :gutter="10">
            <el-col :span="8">
              <el-form-item label="目标表名">
                <el-input v-model="pasteConfig.targetTable" placeholder="如 orders" />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="数据库方言">
                <el-select v-model="pasteConfig.dialect" style="width: 100%;">
                  <el-option value="mysql" label="MySQL (ON DUPLICATE KEY)" />
                  <el-option value="postgres" label="PostgreSQL (ON CONFLICT)" />
                  <el-option value="sqlite" label="SQLite (ON CONFLICT)" />
                  <el-option value="mssql" label="SQL Server (MERGE INTO)" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="生成模式">
                <el-select v-model="pasteConfig.mode" style="width: 100%;">
                  <el-option value="UPSERT" label="幂等存在更新 (UPSERT)" />
                  <el-option value="INSERT" label="纯批量插入 (INSERT)" />
                </el-select>
              </el-form-item>
            </el-col>
          </el-row>

          <div class="paste-switches-row">
            <el-switch v-model="pasteConfig.hasHeader" active-text="首行为列名表头" />
            <el-switch v-model="pasteConfig.emptyAsNull" active-text="空单元格转为 NULL" />
            <el-button size="small" link type="primary" @click="fillSampleTsv">填入示例电子表格数据</el-button>
          </div>

          <el-form-item label="直接从 Excel / 电子表格复制单元格区域并粘贴至下方（支持制表符 TSV 与逗号 CSV）">
            <el-input
              v-model="pasteConfig.rawText"
              type="textarea"
              :rows="5"
              class="mono-textarea"
              placeholder="id&#9;order_no&#9;status&#9;amount&#10;1001&#9;ORD-2027-01&#9;PAID&#9;199.50&#10;1002&#9;ORD-2027-02&#9;PENDING&#9;88.00"
            />
          </el-form-item>

          <el-form-item v-if="parsedPaste.columns.length > 0 && pasteConfig.mode === 'UPSERT'" label="冲突唯一键 / 主键列（用于 ON CONFLICT / MERGE 匹配）">
            <el-select v-model="pasteConfig.conflictColumns" multiple style="width: 100%;" placeholder="默认首列为主键">
              <el-option v-for="c in parsedPaste.columns" :key="c" :label="c" :value="c" />
            </el-select>
          </el-form-item>
        </el-form>

        <div v-if="parsedPaste.rows.length > 0" class="paste-preview-wrap">
          <div class="preview-head">
            <span>
              已解析 <b>{{ parsedPaste.rows.length }}</b> 行 × <b>{{ parsedPaste.columns.length }}</b> 列
              （分隔符：{{ parsedPaste.delimiter === '\t' ? '制表符 TSV' : '逗号 CSV' }}）
            </span>
            <div class="panel-btn-group">
              <el-button size="small" @click="copyPreviewSql(batchUpsertSql)">复制批量 SQL</el-button>
              <el-button size="small" plain @click="applyToQueryEditor(batchUpsertSql)">填入编辑器</el-button>
              <el-button size="small" type="primary" @click="pushToTicket(batchUpsertSql, `电子表格批量导入 ${parsedPaste.rows.length} 行`)">
                带入变更工单提交 →
              </el-button>
            </div>
          </div>
          <pre class="sql-code-box tall">{{ batchUpsertSql }}</pre>
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { WebColumnMeta } from '../../utils/monacoSqlCompletion'
import {
  buildBatchUpsertSql,
  parseClipboardTabularData,
  type UpsertSqlDialect
} from '../../utils/omniFlagshipTools'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    initialMode?: 'form' | 'paste'
    columns: string[]
    rows: Array<Record<string, any>>
    initialRowIndex?: number
    tableName?: string
    dbType?: string
    columnMetaMap?: Record<string, WebColumnMeta>
    getMaskRule?: (col: string) => string
    exportAllowed?: boolean
  }>(),
  {
    initialMode: 'form',
    initialRowIndex: 0,
    tableName: 'target_table',
    dbType: 'mysql',
    columnMetaMap: () => ({}),
    exportAllowed: true
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
  (e: 'apply-sql', sql: string): void
  (e: 'create-ticket', payload: { sqlText: string; reason: string }): void
}>()

const activeMode = ref<'form' | 'paste'>(props.initialMode)
const currentRowIdx = ref(0)
const fieldKeyword = ref('')
const onlyNonNull = ref(false)
const singleRowSqlMode = ref<'UPDATE' | 'INSERT'>('UPDATE')
const draftValues = reactive<Record<string, unknown>>({})

const inferDialectFromDbType = (raw?: string): UpsertSqlDialect => {
  const low = (raw || '').toLowerCase()
  if (low.includes('postgres') || low === 'pg' || low.includes('gauss') || low.includes('kingbase')) return 'postgres'
  if (low.includes('sqlite')) return 'sqlite'
  if (low.includes('mssql') || low.includes('sqlserver') || low.includes('oracle')) return 'mssql'
  return 'mysql'
}

const pasteConfig = reactive({
  targetTable: props.tableName || 'target_table',
  dialect: inferDialectFromDbType(props.dbType),
  mode: 'UPSERT' as 'UPSERT' | 'INSERT',
  hasHeader: true,
  emptyAsNull: true,
  rawText: '',
  conflictColumns: [] as string[]
})

const handleVisibleChange = (v: boolean) => {
  emit('update:modelValue', v)
}

const getColMeta = (col: string): WebColumnMeta | undefined => {
  return props.columnMetaMap?.[col.toLowerCase()]
}

const resolveMask = (col: string): string => {
  return props.getMaskRule ? props.getMaskRule(col) : ''
}

const syncDraftFromCurrentRow = () => {
  const row = props.rows[currentRowIdx.value] || {}
  for (const key of Object.keys(draftValues)) {
    delete draftValues[key]
  }
  for (const col of props.columns) {
    const v = row[col]
    draftValues[col] = v === 'NULL' || v === undefined ? null : v
  }
}

watch(
  () => [props.modelValue, props.initialMode, props.initialRowIndex, props.tableName, props.dbType],
  () => {
    if (props.modelValue) {
      activeMode.value = props.initialMode || 'form'
      currentRowIdx.value = Math.max(0, Math.min(props.initialRowIndex || 0, Math.max(0, props.rows.length - 1)))
      pasteConfig.targetTable = props.tableName || 'target_table'
      pasteConfig.dialect = inferDialectFromDbType(props.dbType)
      syncDraftFromCurrentRow()
    }
  },
  { immediate: true }
)

watch(currentRowIdx, () => {
  syncDraftFromCurrentRow()
})

const resetDraftFromCurrentRow = () => {
  syncDraftFromCurrentRow()
}

const goPrevRow = () => {
  if (currentRowIdx.value > 0) currentRowIdx.value -= 1
}

const goNextRow = () => {
  if (currentRowIdx.value < props.rows.length - 1) currentRowIdx.value += 1
}

const visibleFormColumns = computed(() => {
  const kw = fieldKeyword.value.trim().toLowerCase()
  return props.columns.filter((col) => {
    if (onlyNonNull.value && (draftValues[col] === null || draftValues[col] === '')) {
      return false
    }
    if (!kw) return true
    const cmt = getColMeta(col)?.columnComment?.toLowerCase() || ''
    return col.toLowerCase().includes(kw) || cmt.includes(kw)
  })
})

const handleFieldEdit = (col: string, val: string) => {
  draftValues[col] = val === 'NULL' ? null : val
}

const generateUuidV4 = (): string => {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < 16; i += 1) bytes[i] = Math.floor(Math.random() * 256)
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

const fillUuid = (col: string) => {
  draftValues[col] = generateUuidV4()
}

const fillCurrentTimestamp = (col: string) => {
  const d = new Date()
  const pad = (n: number) => String(n).padStart(2, '0')
  draftValues[col] = `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

const fillNullValue = (col: string) => {
  draftValues[col] = null
}

const formatSqlScalar = (v: unknown): string => {
  if (v === null || v === undefined) return 'NULL'
  if (typeof v === 'number') return Number.isFinite(v) ? String(v) : 'NULL'
  if (typeof v === 'boolean') return v ? 'TRUE' : 'FALSE'
  const s = String(v)
  if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(s.trim()) && s.trim().length <= 15) return s.trim()
  return `'${s.replace(/'/g, "''")}'`
}

const singleRowGeneratedSql = computed(() => {
  const tbl = props.tableName || 'target_table'
  if (props.columns.length === 0) return ''
  if (singleRowSqlMode.value === 'INSERT') {
    return buildBatchUpsertSql({
      tableName: tbl,
      columns: props.columns,
      rows: [draftValues],
      dialect: inferDialectFromDbType(props.dbType),
      mode: 'INSERT'
    })
  }
  const origRow = props.rows[currentRowIdx.value] || {}
  const pkCols = props.columns.filter((c) => getColMeta(c)?.columnKey === 'PRI')
  const keyCols = pkCols.length > 0 ? pkCols : [props.columns[0]]
  const changedCols = props.columns.filter((c) => {
    const origVal = origRow[c] === 'NULL' || origRow[c] === undefined ? null : origRow[c]
    return String(draftValues[c] ?? 'NULL') !== String(origVal ?? 'NULL')
  })
  const setTargets = changedCols.length > 0 ? changedCols : props.columns.slice(0, Math.min(2, props.columns.length))
  const setClause = setTargets.map((c) => `${c} = ${formatSqlScalar(draftValues[c])}`).join(', ')
  const whereClause = keyCols
    .map((k) => {
      const kv = origRow[k] === 'NULL' || origRow[k] === undefined ? null : origRow[k]
      return kv === null ? `${k} IS NULL` : `${k} = ${formatSqlScalar(kv)}`
    })
    .join(' AND ')
  return `UPDATE ${tbl}\nSET ${setClause}\nWHERE ${whereClause};`
})

const parsedPaste = computed(() =>
  parseClipboardTabularData(pasteConfig.rawText, {
    hasHeader: pasteConfig.hasHeader,
    targetColumns: props.columns.length > 0 ? props.columns : undefined,
    emptyAsNull: pasteConfig.emptyAsNull
  })
)

watch(
  () => parsedPaste.value.columns,
  (cols) => {
    if (cols.length > 0 && pasteConfig.conflictColumns.length === 0) {
      pasteConfig.conflictColumns = [cols[0]]
    }
  }
)

const batchUpsertSql = computed(() => {
  if (parsedPaste.value.rows.length === 0) return ''
  return buildBatchUpsertSql({
    tableName: pasteConfig.targetTable || props.tableName || 'target_table',
    columns: parsedPaste.value.columns,
    rows: parsedPaste.value.rows,
    dialect: pasteConfig.dialect,
    mode: pasteConfig.mode,
    conflictColumns: pasteConfig.conflictColumns
  })
})

const fillSampleTsv = () => {
  pasteConfig.hasHeader = true
  pasteConfig.rawText = [
    'id\torder_no\tstatus\tamount',
    '1001\tORD-2027-001\tPAID\t268.50',
    '1002\tORD-2027-002\tSHIPPED\t520.00',
    '1003\tORD-2027-003\tNULL\t99.00'
  ].join('\n')
}

const copyPreviewSql = async (sql: string) => {
  if (!sql) return
  try {
    await navigator.clipboard.writeText(sql)
    ElMessage.success('已复制 SQL 到剪贴板')
  } catch {
    ElMessage.warning('浏览器剪贴板受限，请手动选中复制')
  }
}

const applyToQueryEditor = (sql: string) => {
  if (!sql) return
  emit('apply-sql', sql)
  emit('update:modelValue', false)
}

const pushToTicket = (sqlText: string, reason: string) => {
  if (!sqlText) return
  emit('create-ticket', { sqlText, reason })
  emit('update:modelValue', false)
}
</script>

<style scoped>
.form-nav-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--c-border);
  margin-bottom: 10px;
}

.nav-controls,
.filter-controls,
.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.nav-counter {
  font-size: 12.5px;
  color: var(--c-text-2);
}

.vertical-fields-scroll {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-block-size: calc(100vh - 340px);
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  padding-right: 4px;
}

.field-row-card {
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-surface);
}

.field-meta-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}

.field-name-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.field-col-name {
  font-weight: 700;
  font-size: 12.5px;
  color: var(--c-text);
}

.field-type-text {
  font-size: 11px;
  color: var(--c-text-3);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}

.field-comment-sub {
  font-size: 11.5px;
  color: var(--c-text-3);
  margin-bottom: 4px;
}

.field-quick-btns {
  display: flex;
  align-items: center;
  gap: 4px;
}

.mono-input :deep(input),
.mono-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.sql-preview-footer,
.paste-preview-wrap {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--c-border);
}

.preview-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 12.5px;
}

.sql-code-box {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  line-height: 1.45;
  white-space: pre-wrap;
  word-break: break-all;
  max-block-size: 145px;
  overflow-y: auto;
}

.sql-code-box.tall {
  max-block-size: 240px;
}

.paste-switches-row {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.empty-box {
  padding: 32px 0;
}
</style>
