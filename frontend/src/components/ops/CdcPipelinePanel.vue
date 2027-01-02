<template>
  <div class="ops-subpanel">
    <div class="panel-header-row">
      <div>
        <strong>CDC 流式复制管道管理</strong>
        <div class="panel-sub">
          面向跨实例全量快照与增量位点（Binlog / WAL / 水位线）准实时复制，内置防回环标记、实时延迟监控与源目行数/摘要对账。
        </div>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" :loading="loading" @click="loadPipelines">刷新管道</el-button>
        <el-button size="small" type="primary" @click="openCreateDialog">+ 新建 CDC 管道</el-button>
      </div>
    </div>

    <div class="kpi-strip">
      <div class="kpi-box">
        <span class="kpi-lbl">复制管道总数</span>
        <strong class="kpi-num">{{ pipelines.length }}</strong>
      </div>
      <div class="kpi-box is-success">
        <span class="kpi-lbl">运行 / 同步中</span>
        <strong class="kpi-num">{{ runningCount }}</strong>
      </div>
      <div class="kpi-box" :class="maxLagMs > 5000 ? 'is-danger' : 'is-warning'">
        <span class="kpi-lbl">最高复制延迟</span>
        <strong class="kpi-num">{{ maxLagMs }} ms</strong>
      </div>
      <div class="kpi-box">
        <span class="kpi-lbl">累计同步行数</span>
        <strong class="kpi-num">{{ totalRowsSynced.toLocaleString() }}</strong>
      </div>
      <div class="kpi-box is-warning">
        <span class="kpi-lbl">物理 DELETE 同步计数</span>
        <strong class="kpi-num">{{ totalDeletedRowsSynced.toLocaleString() }}</strong>
      </div>
      <div class="kpi-box is-success">
        <span class="kpi-lbl">持续后台守护 Worker</span>
        <strong class="kpi-num">{{ daemonActiveCount }} 路活跃</strong>
      </div>
    </div>

    <el-table :data="pipelines" v-loading="loading" border stripe size="small">
      <el-table-column prop="pipelineName" label="管道名称" min-width="160">
        <template #default="{ row }">
          <div style="font-weight: 600;">{{ row.pipelineName }}</div>
          <div class="muted-sub">防回环标识：<code>{{ row.antiLoopTag || 'pacer_cdc_v1' }}</code></div>
        </template>
      </el-table-column>
      <el-table-column label="源库 → 目标库" min-width="220">
        <template #default="{ row }">
          <div>
            <b>{{ getInstanceName(row.sourceInstanceId) }}</b> / <code>{{ row.sourceDbName }}</code>
          </div>
          <div class="muted-sub">
            → <b>{{ getInstanceName(row.targetInstanceId) }}</b> / <code>{{ row.targetDbName }}</code>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="同步模式 / 表范围" min-width="150">
        <template #default="{ row }">
          <el-tag size="small" type="primary" effect="plain">{{ formatSyncMode(row.syncMode) }}</el-tag>
          <div class="muted-sub">{{ row.tableFilter || '整库全部表 (*)' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="最新位点 (Checkpoint)" min-width="165" show-overflow-tooltip>
        <template #default="{ row }">
          <code class="mono-inline">{{ row.checkpointPos || '尚未采集位点' }}</code>
        </template>
      </el-table-column>
      <el-table-column label="延迟 / 同步与 DELETE 计数" width="175">
        <template #default="{ row }">
          <div>
            延迟：
            <el-tag size="small" :type="Number(row.lagMs || 0) > 5000 ? 'danger' : 'success'" effect="plain">
              {{ row.lagMs ?? 0 }} ms
            </el-tag>
          </div>
          <div class="muted-sub">
            写入 {{ Number(row.rowsSynced || 0).toLocaleString() }} 行 · 物理删 {{ Number(row.deletedRowsSynced || 0).toLocaleString() }} 行
          </div>
        </template>
      </el-table-column>
      <el-table-column label="守护 Worker" width="120" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="isContinuousDaemonRunning(row) ? 'success' : 'info'" effect="plain">
            {{ isContinuousDaemonRunning(row) ? '持续守护中' : '按需触发' }}
          </el-tag>
          <div v-if="row.pkCursorMode !== false" class="muted-sub">PK 游标无上限</div>
        </template>
      </el-table-column>
      <el-table-column label="对账状态" width="105" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="checksumTagType(row.checksumStatus)" effect="plain">
            {{ formatChecksumStatus(row.checksumStatus) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="运行状态" width="100" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="statusTagType(row.status)" effect="dark">
            {{ formatStatus(row.status) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="230" fixed="right">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            :loading="actionId === row.id && actionKind === 'sync'"
            @click="runPipelineSync(row)"
          >
            启动/同步
          </el-button>
          <el-button
            link
            type="warning"
            :loading="actionId === row.id && actionKind === 'pause'"
            @click="pausePipeline(row)"
          >
            暂停
          </el-button>
          <el-button
            link
            type="success"
            :loading="actionId === row.id && actionKind === 'checksum'"
            @click="verifyPipelineChecksum(row)"
          >
            源目对账
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 最近一次同步或对账结果反馈 -->
    <el-card v-if="lastReport" shadow="never" style="margin-top: 14px;">
      <template #header>
        <div class="panel-header-row" style="margin-bottom: 0;">
          <strong>{{ lastReport.title }}</strong>
          <el-button size="small" link @click="clearLastReport">收起</el-button>
        </div>
      </template>
      <el-alert
        :type="lastReport.ok ? 'success' : 'warning'"
        :title="lastReport.summary"
        :closable="false"
        show-icon
        style="margin-bottom: 10px;"
      />
      <el-table v-if="lastReport.tables.length > 0" :data="lastReport.tables" size="small" border stripe max-height="240">
        <el-table-column prop="tableName" label="表名" min-width="150" />
        <el-table-column prop="sourceRows" label="源表行数" width="110" align="right" />
        <el-table-column prop="targetRows" label="目标表行数" width="110" align="right" />
        <el-table-column prop="sourceChecksum" label="源表摘要" min-width="150" show-overflow-tooltip />
        <el-table-column prop="targetChecksum" label="目标表摘要" min-width="150" show-overflow-tooltip />
        <el-table-column label="一致性" width="95" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.matched ? 'success' : 'danger'">
              {{ row.matched ? '一致' : '存在差异' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 新建 CDC 复制管道弹窗 -->
    <el-dialog v-model="createDialogVisible" title="新建 CDC 流式复制管道" width="620px" append-to-body destroy-on-close>
      <el-form :model="form" label-width="120px" size="default">
        <el-form-item label="管道名称" required>
          <el-input v-model="form.pipelineName" placeholder="例如：核心订单库 → 报表只读库实时复制" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="源实例" required>
              <el-select v-model="form.sourceInstanceId" filterable style="width: 100%;" placeholder="选择源实例">
                <el-option v-for="inst in instances" :key="`s-${inst.id}`" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="源数据库" required>
              <el-input v-model="form.sourceDbName" placeholder="如 orders_prod" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标实例" required>
              <el-select v-model="form.targetInstanceId" filterable style="width: 100%;" placeholder="选择目标实例">
                <el-option v-for="inst in instances" :key="`t-${inst.id}`" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-input v-model="form.targetDbName" placeholder="如 orders_bi" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="同步模式">
          <el-radio-group v-model="form.syncMode">
            <el-radio value="FULL_AND_INCREMENTAL">全量快照 + 增量追平</el-radio>
            <el-radio value="INCREMENTAL">仅增量位点同步</el-radio>
            <el-radio value="FULL">单次全量快照</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="同步表过滤">
          <el-input v-model="form.tableFilter" placeholder="逗号分隔表名，如 orders,order_items（留空同步整库）" />
        </el-form-item>
        <el-form-item label="防回环标识">
          <el-input v-model="form.antiLoopTag" placeholder="pacer_cdc_v1" />
        </el-form-item>
        <el-form-item label="持续后台守护">
          <el-switch
            v-model="form.continuousDaemon"
            active-text="开启持续后台增量追平 + 物理 DELETE 对账传播"
            inactive-text="手工触发同步"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreatePipeline">创建管道</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'

const props = defineProps<{
  instances: any[]
  instanceId?: number | string | ''
  dbName?: string
}>()

const loading = ref(false)
const saving = ref(false)
const pipelines = ref<any[]>([])
const createDialogVisible = ref(false)
const actionId = ref<number | string | null>(null)
const actionKind = ref<'sync' | 'pause' | 'checksum' | ''>('')
const lastReport = ref<{ title: string; ok: boolean; summary: string; tables: any[] } | null>(null)

const form = reactive({
  pipelineName: '',
  sourceInstanceId: '' as number | string | '',
  sourceDbName: '',
  targetInstanceId: '' as number | string | '',
  targetDbName: '',
  syncMode: 'FULL_AND_INCREMENTAL',
  tableFilter: '',
  antiLoopTag: 'pacer_cdc_v1',
  continuousDaemon: true
})

const isContinuousDaemonRunning = (p: any) =>
  Boolean(p?.daemonRunning || p?.continuousMode) ||
  ['RUNNING', 'SYNCING', 'ACTIVE'].includes(String(p?.status || '').toUpperCase())

const runningCount = computed(() =>
  pipelines.value.filter((p) => ['RUNNING', 'SYNCING', 'ACTIVE'].includes(String(p.status || '').toUpperCase())).length
)
const daemonActiveCount = computed(() =>
  pipelines.value.filter((p) => isContinuousDaemonRunning(p)).length
)
const maxLagMs = computed(() =>
  pipelines.value.reduce((mx, p) => Math.max(mx, Number(p.lagMs || 0)), 0)
)
const totalRowsSynced = computed(() =>
  pipelines.value.reduce((acc, p) => acc + Number(p.rowsSynced || 0), 0)
)
const totalDeletedRowsSynced = computed(() =>
  pipelines.value.reduce((acc, p) => acc + Number(p.deletedRowsSynced ?? p.deleteRowsSynced ?? 0), 0)
)

const getInstanceName = (id: number | string | null | undefined) => {
  const hit = props.instances.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
}

const formatSyncMode = (m?: string) => {
  const map: Record<string, string> = {
    FULL_AND_INCREMENTAL: '全量+增量',
    INCREMENTAL: '仅增量',
    FULL: '全量快照'
  }
  return map[String(m || '').toUpperCase()] || m || '全量+增量'
}

const formatStatus = (s?: string) => {
  const map: Record<string, string> = {
    RUNNING: '运行中',
    SYNCING: '同步中',
    PAUSED: '已暂停',
    IDLE: '就绪',
    ERROR: '异常',
    FAILED: '异常'
  }
  return map[String(s || '').toUpperCase()] || s || '就绪'
}

const statusTagType = (s?: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' => {
  const u = String(s || '').toUpperCase()
  if (u === 'RUNNING' || u === 'SYNCING') return 'success'
  if (u === 'PAUSED') return 'warning'
  if (u === 'ERROR' || u === 'FAILED') return 'danger'
  return 'info'
}

const formatChecksumStatus = (s?: string) => {
  const map: Record<string, string> = {
    MATCHED: '校验一致',
    PASSED: '校验一致',
    MISMATCHED: '存在差异',
    DRIFT: '存在差异',
    PENDING: '待对账'
  }
  return map[String(s || '').toUpperCase()] || s || '待对账'
}

const checksumTagType = (s?: string): 'success' | 'danger' | 'info' => {
  const u = String(s || '').toUpperCase()
  if (u === 'MATCHED' || u === 'PASSED') return 'success'
  if (u === 'MISMATCHED' || u === 'DRIFT') return 'danger'
  return 'info'
}

const clearLastReport = () => {
  lastReport.value = null
}

const loadPipelines = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/cdc/pipelines', {
      params: { sourceInstanceId: props.instanceId || undefined }
    })
    pipelines.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    pipelines.value = []
  } finally {
    loading.value = false
  }
}

const openCreateDialog = () => {
  form.pipelineName = ''
  form.sourceInstanceId = props.instanceId || props.instances[0]?.id || ''
  form.sourceDbName = props.dbName || ''
  form.targetInstanceId = props.instances[1]?.id || props.instances[0]?.id || ''
  form.targetDbName = props.dbName ? `${props.dbName}_replica` : ''
  form.syncMode = 'FULL_AND_INCREMENTAL'
  form.tableFilter = ''
  form.antiLoopTag = 'pacer_cdc_v1'
  createDialogVisible.value = true
}

const submitCreatePipeline = async () => {
  if (!form.pipelineName.trim() || !form.sourceInstanceId || !form.sourceDbName.trim() || !form.targetInstanceId || !form.targetDbName.trim()) {
    ElMessage.warning('请完整填写管道名称及源/目标实例和数据库')
    return
  }
  saving.value = true
  try {
    await request.post('/v1/platform-parity/cdc/pipelines', {
      pipelineName: form.pipelineName.trim(),
      sourceInstanceId: form.sourceInstanceId,
      sourceDbName: form.sourceDbName.trim(),
      targetInstanceId: form.targetInstanceId,
      targetDbName: form.targetDbName.trim(),
      syncMode: form.syncMode,
      tableFilter: form.tableFilter.trim() || undefined,
      antiLoopTag: form.antiLoopTag.trim() || 'pacer_cdc_v1',
      continuousMode: form.continuousDaemon,
      propagateDeletes: true
    })
    ElMessage.success('CDC 复制管道创建成功')
    createDialogVisible.value = false
    await loadPipelines()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '创建 CDC 管道失败')
  } finally {
    saving.value = false
  }
}

const runPipelineSync = async (row: any) => {
  actionId.value = row.id
  actionKind.value = 'sync'
  try {
    const res: any = await request.post(`/v1/platform-parity/cdc/pipelines/${encodeURIComponent(String(row.id))}/run-sync`, {})
    const d = res?.data || {}
    lastReport.value = {
      title: `CDC 同步执行报告 · ${row.pipelineName}`,
      ok: true,
      summary:
        d.summary ||
        `同步完成：位点 ${d.checkpointPos || '-'}，本次写入 ${d.rowsSynced ?? 0} 行，物理 DELETE 同步 ${d.deletedRowsSynced ?? 0} 行，延迟 ${d.lagMs ?? 0}ms`,
      tables: Array.isArray(d.tables) ? d.tables : []
    }
    ElMessage.success('CDC 管道同步已触发完成')
    await loadPipelines()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '启动 CDC 同步失败')
  } finally {
    actionId.value = null
    actionKind.value = ''
  }
}

const pausePipeline = async (row: any) => {
  actionId.value = row.id
  actionKind.value = 'pause'
  try {
    await request.post(`/v1/platform-parity/cdc/pipelines/${encodeURIComponent(String(row.id))}/pause`, {})
    ElMessage.warning(`管道「${row.pipelineName}」已暂停`)
    await loadPipelines()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '暂停管道失败')
  } finally {
    actionId.value = null
    actionKind.value = ''
  }
}

const verifyPipelineChecksum = async (row: any) => {
  actionId.value = row.id
  actionKind.value = 'checksum'
  try {
    const res: any = await request.post(`/v1/platform-parity/cdc/pipelines/${encodeURIComponent(String(row.id))}/verify-checksum`, {})
    const d = res?.data || {}
    const matched = d.matched !== false && String(d.checksumStatus || 'MATCHED').toUpperCase() !== 'MISMATCHED'
    lastReport.value = {
      title: `CDC 源目数据一致性对账 · ${row.pipelineName}`,
      ok: matched,
      summary: d.summary || (matched ? '源库与目标库全部校验表行数及内容摘要完全一致' : '检测到部分表行数或摘要不一致，请核查明细'),
      tables: Array.isArray(d.tables) ? d.tables : Array.isArray(d.details) ? d.details : []
    }
    ElMessage.success(matched ? '源目对账完全一致' : '对账发现数据差异，请查看明细')
    await loadPipelines()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '执行源目对账失败')
  } finally {
    actionId.value = null
    actionKind.value = ''
  }
}

watch(() => props.instanceId, () => {
  void loadPipelines()
})

onMounted(() => {
  void loadPipelines()
})

defineExpose({ refresh: loadPipelines })
</script>

<style scoped>
.ops-subpanel {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.panel-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 10px;
}
.panel-sub {
  margin-top: 4px;
  font-size: 12.5px;
  color: var(--c-text-3);
}
.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
}
.kpi-box {
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 14px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.kpi-lbl { font-size: 12px; color: var(--c-text-3); }
.kpi-num { font-size: 20px; font-weight: 700; color: var(--c-text); }
.kpi-box.is-success .kpi-num { color: var(--c-success); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.muted-sub { font-size: 11.5px; color: var(--c-text-3); margin-top: 2px; }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
</style>
