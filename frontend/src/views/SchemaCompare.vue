<template>
  <div class="schema-compare-page">
    <el-tabs v-model="activeTab" type="border-card">
      <el-tab-pane label="双库全维度结构对比与同步" name="compare">
        <el-card shadow="never" class="pick-card">
          <template #header>
            <div class="card-header">
              <span class="title">全对象表结构对比与部分同步</span>
              <span class="hint">以“基准库”为准，覆盖表、视图、函数、存储过程、触发器、索引与字符集排序规则全维度差异，支持勾选部分同步与自动生成逆向回滚脚本。</span>
            </div>
          </template>

          <el-form label-width="90px" class="pick-form">
            <el-row :gutter="16">
              <el-col :xs="24" :md="12">
                <div class="side-title">基准库（以它为准）</div>
                <el-form-item label="实例">
                  <el-select v-model="source.instanceId" filterable placeholder="选择实例" style="width: 100%" @change="onInstanceChange(source)">
                    <el-option v-for="inst in instances" :key="inst.id" :label="instanceLabel(inst)" :value="inst.id" />
                  </el-select>
                </el-form-item>
                <el-form-item label="数据库">
                  <el-select v-model="source.db" filterable placeholder="选择数据库" style="width: 100%" :loading="source.loading">
                    <el-option v-for="db in source.databases" :key="db" :label="db" :value="db" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :xs="24" :md="12">
                <div class="side-title">目标库（要被同步的库）</div>
                <el-form-item label="实例">
                  <el-select v-model="target.instanceId" filterable placeholder="选择实例" style="width: 100%" @change="onInstanceChange(target)">
                    <el-option v-for="inst in instances" :key="inst.id" :label="instanceLabel(inst)" :value="inst.id" />
                  </el-select>
                </el-form-item>
                <el-form-item label="数据库">
                  <el-select v-model="target.db" filterable placeholder="选择数据库" style="width: 100%" :loading="target.loading">
                    <el-option v-for="db in target.databases" :key="db" :label="db" :value="db" />
                  </el-select>
                </el-form-item>
              </el-col>
            </el-row>
            <div class="actions">
              <el-checkbox v-model="includeDrops">脚本中包含删除语句（默认注释掉，需确认后执行）</el-checkbox>
              <div class="spacer" />
              <el-button @click="swapSides" :disabled="comparing">互换基准与目标</el-button>
              <el-button type="primary" :loading="comparing" :disabled="!canCompare" @click="runCompare">开始全维度对比</el-button>
            </div>
          </el-form>
        </el-card>

        <el-card v-if="result" shadow="never" class="result-card">
          <template #header>
            <div class="card-header row">
              <span class="title">对比结果（已勾选 {{ selectedObjects.length }} / {{ allDiffObjects.length }} 个差异对象）</span>
              <div class="spacer" />
              <template v-if="effectiveSyncScript">
                <el-button size="small" @click="copyScript">复制同步脚本</el-button>
                <el-button size="small" @click="downloadScript">下载 .sql</el-button>
                <el-button
                  v-if="userStore.hasPermission('/ticket-create')"
                  size="small"
                  type="primary"
                  @click="createTicket"
                >
                  携带同步与回滚脚本发起工单
                </el-button>
              </template>
            </div>
          </template>

          <div class="summary">
            <div class="stat"><div class="num">{{ result.sourceTableCount }}</div><div class="label">基准库表数</div></div>
            <div class="stat"><div class="num">{{ result.targetTableCount }}</div><div class="label">目标库表数</div></div>
            <div class="stat added"><div class="num">{{ result.summary?.addedTables ?? 0 }}</div><div class="label">目标库缺少</div></div>
            <div class="stat modified"><div class="num">{{ result.summary?.modifiedTables ?? 0 }}</div><div class="label">结构不同</div></div>
            <div class="stat removed"><div class="num">{{ result.summary?.removedTables ?? 0 }}</div><div class="label">只在目标库</div></div>
            <div class="stat"><div class="num">{{ result.summary?.sameTables ?? 0 }}</div><div class="label">一致的表</div></div>
          </div>

          <!-- 全维度对象分类筛选条 -->
          <div class="dimension-bar">
            <el-radio-group v-model="objectKindFilter" size="small">
              <el-radio-button value="ALL">全部 ({{ allDiffObjects.length }})</el-radio-button>
              <el-radio-button value="TABLE">表 ({{ countByKind('TABLE') }})</el-radio-button>
              <el-radio-button value="VIEW">视图 ({{ countByKind('VIEW') }})</el-radio-button>
              <el-radio-button value="FUNCTION">函数 ({{ countByKind('FUNCTION') }})</el-radio-button>
              <el-radio-button value="PROCEDURE">存储过程 ({{ countByKind('PROCEDURE') }})</el-radio-button>
              <el-radio-button value="TRIGGER">触发器 ({{ countByKind('TRIGGER') }})</el-radio-button>
              <el-radio-button value="INDEX">索引 ({{ countByKind('INDEX') }})</el-radio-button>
              <el-radio-button value="CHARSET">字符集 ({{ countByKind('CHARSET') }})</el-radio-button>
            </el-radio-group>
            <div class="spacer" />
            <el-button size="small" plain @click="selectAllFiltered">全选当前分类</el-button>
            <el-button size="small" plain @click="clearSelection">清空勾选</el-button>
          </div>

          <el-empty v-if="filteredObjects.length === 0" description="当前对象维度无结构差异，无需同步" />

          <template v-else>
            <el-table
              ref="diffTableRef"
              :data="filteredObjects"
              size="small"
              border
              class="diff-table"
              row-key="key"
              @selection-change="handleSelectionChange"
              @row-click="handleInspectObject"
            >
              <el-table-column type="selection" width="46" reserve-selection />
              <el-table-column type="expand">
                <template #default="{ row }">
                  <pre class="ddl" v-if="row.ddl?.length">{{ row.ddl.join(';\n') + ';' }}</pre>
                  <div v-else class="muted">该对象没有需要执行的语句</div>
                </template>
              </el-table-column>
              <el-table-column label="对象类型" width="105" align="center">
                <template #default="{ row }">
                  <el-tag size="small" effect="plain" type="info">{{ kindLabel(row.objectType) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="name" label="对象名称" min-width="170" />
              <el-table-column label="差异" width="120" align="center">
                <template #default="{ row }">
                  <el-tag :type="typeTag(row.diffType)" size="small">{{ typeLabel(row.diffType) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="变化明细" min-width="300">
                <template #default="{ row }">
                  <div v-for="(c, i) in row.changes" :key="i" class="change-line">{{ c }}</div>
                </template>
              </el-table-column>
              <el-table-column label="DDL Diff" width="105" align="center">
                <template #default="{ row }">
                  <el-button link type="primary" size="small" @click.stop="handleInspectObject(row)">行级对比</el-button>
                </template>
              </el-table-column>
            </el-table>

            <!-- 双栏行级高亮 DDL Diff 面板 -->
            <div v-if="inspectedObject" class="dual-diff-panel">
              <div class="dual-diff-title-row">
                <strong>双栏行级 DDL 差异对比：{{ kindLabel(inspectedObject.objectType) }} · {{ inspectedObject.name }}</strong>
                <div class="diff-stat-tags">
                  <el-tag size="small" type="success" effect="plain">+{{ dualDiffResult.addedCount }} 行新增</el-tag>
                  <el-tag size="small" type="danger" effect="plain">-{{ dualDiffResult.removedCount }} 行移除</el-tag>
                </div>
              </div>
              <div class="dual-diff-head">
                <span>目标库当前定义 / 逆向回滚对照</span>
                <span>基准库目标定义 / 同步变更 DDL</span>
              </div>
              <div class="dual-diff-body">
                <div v-for="(dRow, idx) in dualDiffResult.rows" :key="idx" class="dual-diff-row">
                  <div class="dual-diff-cell" :class="`diff-${dRow.leftType.toLowerCase()}`">
                    <span class="diff-ln">{{ dRow.leftLineNo ?? '' }}</span>
                    <span class="diff-txt">{{ dRow.leftText }}</span>
                  </div>
                  <div class="dual-diff-cell" :class="`diff-${dRow.rightType.toLowerCase()}`">
                    <span class="diff-ln">{{ dRow.rightLineNo ?? '' }}</span>
                    <span class="diff-txt">{{ dRow.rightText }}</span>
                  </div>
                </div>
              </div>
            </div>

            <!-- 同步执行 DDL 与逆向回滚脚本双页签 -->
            <el-tabs v-model="scriptPreviewTab" style="margin-top: 16px;">
              <el-tab-pane :label="`同步脚本（已选 ${selectedObjects.length || allDiffObjects.length} 项）`" name="sync">
                <MonacoSqlEditor
                  :model-value="effectiveSyncScript"
                  :read-only="true"
                  height="320px"
                  :instance-id="result.targetInstanceId"
                  :db-name="result.targetDb"
                />
              </el-tab-pane>
              <el-tab-pane label="自动生成逆向回滚脚本" name="rollback">
                <MonacoSqlEditor
                  :model-value="effectiveRollbackScript"
                  :read-only="true"
                  height="320px"
                  :instance-id="result.targetInstanceId"
                  :db-name="result.targetDb"
                />
              </el-tab-pane>
            </el-tabs>
          </template>
        </el-card>
      </el-tab-pane>
      <el-tab-pane label="结构漂移基线巡检" name="drift">
        <SchemaDriftPanel />
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../utils/request'
import { useUserStore } from '../store/user'
import MonacoSqlEditor from '../components/MonacoSqlEditor.vue'
import SchemaDriftPanel from '../components/SchemaDriftPanel.vue'
import { setTicketPrefill } from '../utils/ticketPrefill'
import { isHarmonyRuntime, saveFileViaHarmony } from '../utils/harmony'
import {
  buildSideBySideDdlDiff,
  generateReverseRollbackDdl,
  groupSchemaCompareObjects,
  type NormalizedSchemaDiffObject,
  type SchemaObjectKind
} from '../utils/webSqlIntel'

interface Side {
  instanceId: number | string | null
  db: string
  databases: string[]
  loading: boolean
}

const router = useRouter()
const userStore = useUserStore()
const activeTab = ref('compare')
const objectKindFilter = ref<'ALL' | SchemaObjectKind>('ALL')
const scriptPreviewTab = ref<'sync' | 'rollback'>('sync')
const diffTableRef = ref<any>(null)

const instances = ref<any[]>([])
const source = reactive<Side>({ instanceId: null, db: '', databases: [], loading: false })
const target = reactive<Side>({ instanceId: null, db: '', databases: [], loading: false })
const includeDrops = ref(false)
const comparing = ref(false)
const result = ref<any>(null)
const selectedObjects = ref<NormalizedSchemaDiffObject[]>([])
const inspectedObject = ref<NormalizedSchemaDiffObject | null>(null)

const canCompare = computed(
  () =>
    source.instanceId != null &&
    !!source.db &&
    target.instanceId != null &&
    !!target.db &&
    !(String(source.instanceId) === String(target.instanceId) && source.db === target.db)
)

const allDiffObjects = computed<NormalizedSchemaDiffObject[]>(() => groupSchemaCompareObjects(result.value))

const filteredObjects = computed(() => {
  if (objectKindFilter.value === 'ALL') return allDiffObjects.value
  return allDiffObjects.value.filter((o) => o.objectType === objectKindFilter.value)
})

const countByKind = (kind: SchemaObjectKind) =>
  allDiffObjects.value.filter((o) => o.objectType === kind).length

const activeSyncStatements = computed<string[]>(() => {
  const chosen = selectedObjects.value.length > 0 ? selectedObjects.value : allDiffObjects.value.filter((o) => o.objectType === 'TABLE' || o.objectType === 'VIEW' || o.objectType === 'FUNCTION' || o.objectType === 'PROCEDURE' || o.objectType === 'TRIGGER')
  const stmts: string[] = []
  const seen = new Set<string>()
  for (const obj of chosen) {
    for (const d of obj.ddl) {
      const clean = String(d || '').trim()
      if (clean && !seen.has(clean)) {
        seen.add(clean)
        stmts.push(clean.endsWith(';') ? clean : `${clean};`)
      }
    }
  }
  return stmts
})

const effectiveSyncScript = computed(() => {
  if (!result.value) return ''
  if (selectedObjects.value.length > 0) {
    if (activeSyncStatements.value.length === 0) return ''
    const header = [
      '-- 部分对象结构同步脚本',
      `-- 已勾选对象：${selectedObjects.value.map((o) => `${kindLabel(o.objectType)}:${o.name}`).join(', ')}`,
      ''
    ].join('\n')
    return `${header}${activeSyncStatements.value.join('\n')}`
  }
  return result.value.script || activeSyncStatements.value.join('\n')
})

const effectiveRollbackScript = computed(() => {
  if (!effectiveSyncScript.value) return ''
  if (result.value?.rollbackScript && selectedObjects.value.length === 0) {
    return String(result.value.rollbackScript)
  }
  const stmts = activeSyncStatements.value.length > 0
    ? activeSyncStatements.value
    : effectiveSyncScript.value.split(';\n')
  return generateReverseRollbackDdl(stmts)
})

const dualDiffResult = computed(() => {
  const obj = inspectedObject.value
  if (!obj) return { rows: [], addedCount: 0, removedCount: 0, unchangedCount: 0 }
  const rightText = obj.sourceDdl || obj.ddl.map((s) => (s.endsWith(';') ? s : `${s};`)).join('\n')
  const leftText = obj.targetDdl || generateReverseRollbackDdl(obj.ddl)
  return buildSideBySideDdlDiff(leftText, rightText)
})

const instanceLabel = (inst: any) => {
  const env = inst.env || ''
  const type = inst.dbType || ''
  return [inst.name || `#${inst.id}`, type, env].filter(Boolean).join(' · ')
}

const loadDatabases = async (side: Side) => {
  side.databases = []
  side.db = ''
  if (side.instanceId == null) return
  const requested = side.instanceId
  side.loading = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(requested))}/databases`)
    if (side.instanceId !== requested) return
    side.databases = Array.isArray(res.data) ? res.data : []
  } catch {
    // 拦截器已提示错误
  } finally {
    side.loading = false
  }
}

const onInstanceChange = (side: Side) => {
  result.value = null
  selectedObjects.value = []
  inspectedObject.value = null
  loadDatabases(side)
}

const swapSides = () => {
  const s = { instanceId: source.instanceId, db: source.db, databases: source.databases }
  source.instanceId = target.instanceId
  source.db = target.db
  source.databases = target.databases
  target.instanceId = s.instanceId
  target.db = s.db
  target.databases = s.databases
  result.value = null
  selectedObjects.value = []
  inspectedObject.value = null
}

const runCompare = async () => {
  if (!canCompare.value) return
  comparing.value = true
  result.value = null
  selectedObjects.value = []
  inspectedObject.value = null
  try {
    const res: any = await request.post(
      '/v1/schema-compare/compare',
      {
        sourceInstanceId: source.instanceId,
        sourceDb: source.db,
        targetInstanceId: target.instanceId,
        targetDb: target.db,
        includeDrops: includeDrops.value,
        includeAllObjects: true
      },
      { timeout: 120000 } as any
    )
    result.value = res.data
    objectKindFilter.value = 'ALL'
    await nextTick()
    if (allDiffObjects.value.length > 0) {
      inspectedObject.value = allDiffObjects.value[0]
    }
  } catch {
    // 拦截器已提示错误
  } finally {
    comparing.value = false
  }
}

const handleSelectionChange = (rows: NormalizedSchemaDiffObject[]) => {
  selectedObjects.value = rows
}

const handleInspectObject = (row: NormalizedSchemaDiffObject) => {
  inspectedObject.value = row
}

const selectAllFiltered = () => {
  if (!diffTableRef.value) return
  for (const row of filteredObjects.value) {
    diffTableRef.value.toggleRowSelection(row, true)
  }
}

const clearSelection = () => {
  diffTableRef.value?.clearSelection?.()
  selectedObjects.value = []
}

const kindLabel = (k: SchemaObjectKind) => {
  const map: Record<SchemaObjectKind, string> = {
    TABLE: '表',
    VIEW: '视图',
    FUNCTION: '函数',
    PROCEDURE: '存储过程',
    TRIGGER: '触发器',
    INDEX: '索引',
    CHARSET: '字符集'
  }
  return map[k] || k
}

const typeLabel = (t: string) =>
  ({ ADDED: '目标库缺少', REMOVED: '只在目标库', MODIFIED: '结构不同' } as Record<string, string>)[t] || t
const typeTag = (t: string) =>
  ({ ADDED: 'success', REMOVED: 'danger', MODIFIED: 'warning' } as Record<string, any>)[t] || 'info'

const scriptFilename = () => `schema_sync_${result.value?.targetDb || 'target'}.sql`

const copyScript = async () => {
  try {
    await navigator.clipboard.writeText(effectiveSyncScript.value || '')
    ElMessage.success('已复制同步脚本')
  } catch {
    ElMessage.warning('复制失败，请使用下载')
  }
}

const downloadScript = async () => {
  const sql = effectiveSyncScript.value
  if (!sql) return
  const filename = scriptFilename()
  if (isHarmonyRuntime()) {
    const saved = await saveFileViaHarmony(filename, sql, 'application/sql;charset=utf-8')
    if (saved) ElMessage.success(`已保存【${filename}】`)
    return
  }
  const blob = new Blob([sql], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

const createTicket = () => {
  if (!effectiveSyncScript.value) return
  const srcInst = instances.value.find((i) => String(i.id) === String(source.instanceId))
  const scopeDesc =
    selectedObjects.value.length > 0
      ? `（部分同步 ${selectedObjects.value.length} 个对象）`
      : '（全量结构同步）'
  setTicketPrefill({
    instanceId: result.value.targetInstanceId,
    dbName: result.value.targetDb,
    sqlText: effectiveSyncScript.value,
    rollbackSqlText: effectiveRollbackScript.value,
    type: 'DDL_CHANGE',
    reason: `表结构同步${scopeDesc}：以 ${srcInst ? instanceLabel(srcInst) : source.instanceId} / ${source.db} 为基准`
  })
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}

onMounted(async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res.data) ? res.data : []
  } catch {
    ElMessage.error('获取实例列表失败')
  }
})
</script>

<style scoped>
.schema-compare-page { display: flex; flex-direction: column; gap: 16px; }
.card-header { display: flex; flex-direction: column; gap: 4px; }
.card-header.row { flex-direction: row; align-items: center; gap: 8px; }
.title { font-weight: 600; font-size: 15px; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.side-title { font-weight: 600; margin: 4px 0 10px; color: var(--el-text-color-regular); }
.actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.spacer { flex: 1; }
.summary { display: flex; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.stat { min-width: 110px; padding: 10px 14px; border: 1px solid var(--el-border-color-lighter); border-radius: 8px; }
.stat .num { font-size: 22px; font-weight: 600; }
.stat .label { font-size: 12px; color: var(--el-text-color-secondary); }
.stat.added .num { color: var(--el-color-success); }
.stat.modified .num { color: var(--el-color-warning); }
.stat.removed .num { color: var(--el-color-danger); }
.dimension-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.change-line { line-height: 1.6; }
.ddl { margin: 0; padding: 8px 12px; white-space: pre-wrap; font-size: 12px; background: var(--el-fill-color-light); border-radius: 6px; }
.muted { color: var(--el-text-color-secondary); padding: 8px 12px; }
.dual-diff-panel { margin-top: 14px; border: 1px solid var(--c-border); border-radius: 8px; overflow: hidden; }
.dual-diff-title-row { display: flex; justify-content: space-between; align-items: center; padding: 8px 12px; background: var(--c-muted-bg); border-bottom: 1px solid var(--c-border); font-size: 13px; }
.diff-stat-tags { display: flex; gap: 6px; }
.dual-diff-head { display: grid; grid-template-columns: 1fr 1fr; background: var(--c-subtle); border-bottom: 1px solid var(--c-border); font-size: 12px; font-weight: 600; color: var(--c-text-2); }
.dual-diff-head span { padding: 6px 10px; }
.dual-diff-head span:first-child { border-right: 1px solid var(--c-border); }
.dual-diff-body { max-height: 260px; overflow: auto; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.dual-diff-row { display: grid; grid-template-columns: 1fr 1fr; border-bottom: 1px solid var(--c-border); }
.dual-diff-cell { display: flex; gap: 8px; padding: 3px 8px; white-space: pre-wrap; word-break: break-all; }
.dual-diff-cell:first-child { border-right: 1px solid var(--c-border); }
.diff-ln { width: 28px; flex-shrink: 0; text-align: right; color: var(--c-text-4); user-select: none; }
.diff-removed { background: rgba(239, 68, 68, 0.1); }
.diff-added { background: rgba(16, 185, 129, 0.1); }
.diff-empty { background: var(--c-muted-bg); }
</style>
