<template>
  <div class="schema-compare-page">
    <el-tabs v-model="activeTab" type="border-card">
      <el-tab-pane label="双库结构对比与同步" name="compare">
    <el-card shadow="never" class="pick-card">
      <template #header>
        <div class="card-header">
          <span class="title">表结构对比与同步</span>
          <span class="hint">以“基准库”为准，找出“目标库”缺少或不一致的表、字段和索引，并生成把目标库改成基准库的 DDL。</span>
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
          <el-button type="primary" :loading="comparing" :disabled="!canCompare" @click="runCompare">开始对比</el-button>
        </div>
      </el-form>
    </el-card>

    <el-card v-if="result" shadow="never" class="result-card">
      <template #header>
        <div class="card-header row">
          <span class="title">对比结果</span>
          <div class="spacer" />
          <template v-if="result.script">
            <el-button size="small" @click="copyScript">复制脚本</el-button>
            <el-button size="small" @click="downloadScript">下载 .sql</el-button>
            <el-button size="small" type="primary" @click="createTicket" v-if="userStore.hasPermission('/ticket-create')">生成变更工单</el-button>
          </template>
        </div>
      </template>

      <div class="summary">
        <div class="stat"><div class="num">{{ result.sourceTableCount }}</div><div class="label">基准库表数</div></div>
        <div class="stat"><div class="num">{{ result.targetTableCount }}</div><div class="label">目标库表数</div></div>
        <div class="stat added"><div class="num">{{ result.summary?.addedTables ?? 0 }}</div><div class="label">目标库缺少的表</div></div>
        <div class="stat modified"><div class="num">{{ result.summary?.modifiedTables ?? 0 }}</div><div class="label">结构不同的表</div></div>
        <div class="stat removed"><div class="num">{{ result.summary?.removedTables ?? 0 }}</div><div class="label">只在目标库的表</div></div>
        <div class="stat"><div class="num">{{ result.summary?.sameTables ?? 0 }}</div><div class="label">一致的表</div></div>
      </div>

      <el-empty v-if="!result.tables?.length" description="两边表结构一致，无需同步" />

      <template v-else>
        <el-table :data="result.tables" size="small" border class="diff-table" row-key="table">
          <el-table-column type="expand">
            <template #default="{ row }">
              <pre class="ddl" v-if="row.ddl?.length">{{ row.ddl.join(';\n') + ';' }}</pre>
              <div v-else class="muted">该表没有需要执行的语句</div>
            </template>
          </el-table-column>
          <el-table-column prop="table" label="表名" min-width="160" />
          <el-table-column label="差异" width="130">
            <template #default="{ row }">
              <el-tag :type="typeTag(row.type)" size="small">{{ typeLabel(row.type) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="变化明细" min-width="320">
            <template #default="{ row }">
              <div v-for="(c, i) in row.changes" :key="i" class="change-line">{{ c }}</div>
            </template>
          </el-table-column>
        </el-table>

        <div class="script-title">同步脚本（在目标库执行）</div>
        <MonacoSqlEditor :model-value="result.script" :read-only="true" height="360px" :instance-id="result.targetInstanceId" :db-name="result.targetDb" />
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
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../utils/request'
import { useUserStore } from '../store/user'
import MonacoSqlEditor from '../components/MonacoSqlEditor.vue'
import SchemaDriftPanel from '../components/SchemaDriftPanel.vue'
import { setTicketPrefill } from '../utils/ticketPrefill'
import { isHarmonyRuntime, saveFileViaHarmony } from '../utils/harmony'

interface Side {
  instanceId: number | string | null
  db: string
  databases: string[]
  loading: boolean
}

const router = useRouter()
const userStore = useUserStore()
const activeTab = ref('compare')

const instances = ref<any[]>([])
const source = reactive<Side>({ instanceId: null, db: '', databases: [], loading: false })
const target = reactive<Side>({ instanceId: null, db: '', databases: [], loading: false })
const includeDrops = ref(false)
const comparing = ref(false)
const result = ref<any>(null)

const canCompare = computed(() =>
  source.instanceId != null && !!source.db && target.instanceId != null && !!target.db &&
  !(String(source.instanceId) === String(target.instanceId) && source.db === target.db)
)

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
}

const runCompare = async () => {
  if (!canCompare.value) return
  comparing.value = true
  result.value = null
  try {
    const res: any = await request.post('/v1/schema-compare/compare', {
      sourceInstanceId: source.instanceId,
      sourceDb: source.db,
      targetInstanceId: target.instanceId,
      targetDb: target.db,
      includeDrops: includeDrops.value
    }, { timeout: 120000 } as any)
    result.value = res.data
  } catch {
    // 拦截器已提示错误（包括当前授权版本不含此功能的提示）
  } finally {
    comparing.value = false
  }
}

const typeLabel = (t: string) => ({ ADDED: '目标库缺少', REMOVED: '只在目标库', MODIFIED: '结构不同' } as Record<string, string>)[t] || t
const typeTag = (t: string) => ({ ADDED: 'success', REMOVED: 'danger', MODIFIED: 'warning' } as Record<string, any>)[t] || 'info'

const scriptFilename = () => `schema_sync_${result.value?.targetDb || 'target'}.sql`

const copyScript = async () => {
  try {
    await navigator.clipboard.writeText(result.value?.script || '')
    ElMessage.success('已复制同步脚本')
  } catch {
    ElMessage.warning('复制失败，请使用下载')
  }
}

const downloadScript = async () => {
  const sql = result.value?.script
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
  if (!result.value?.script) return
  const srcInst = instances.value.find(i => String(i.id) === String(source.instanceId))
  setTicketPrefill({
    instanceId: result.value.targetInstanceId,
    dbName: result.value.targetDb,
    sqlText: result.value.script,
    type: 'DDL_CHANGE',
    reason: `表结构同步：以 ${srcInst ? instanceLabel(srcInst) : source.instanceId} / ${source.db} 为基准`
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
.summary { display: flex; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.stat { min-width: 110px; padding: 10px 14px; border: 1px solid var(--el-border-color-lighter); border-radius: 8px; }
.stat .num { font-size: 22px; font-weight: 600; }
.stat .label { font-size: 12px; color: var(--el-text-color-secondary); }
.stat.added .num { color: var(--el-color-success); }
.stat.modified .num { color: var(--el-color-warning); }
.stat.removed .num { color: var(--el-color-danger); }
.change-line { line-height: 1.6; }
.ddl { margin: 0; padding: 8px 12px; white-space: pre-wrap; font-size: 12px; background: var(--el-fill-color-light); border-radius: 6px; }
.muted { color: var(--el-text-color-secondary); padding: 8px 12px; }
.script-title { font-weight: 600; margin: 16px 0 8px; }
</style>
