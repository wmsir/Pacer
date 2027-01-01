<template>
  <div class="batch-release-page">
    <div class="page-header">
      <div>
        <h2>多库批量变更与多环境晋级发布</h2>
        <p class="subtitle">
          支持多库分片并行派发（可配并发度与失败熔断阈值），以及 DEV → TEST → UAT → GRAY → PROD 泳道晋级、浸泡观察倒计时与推进前漂移预检。
        </p>
      </div>
      <div class="header-actions">
        <el-button @click="loadJobs" :loading="loading">刷新列表</el-button>
        <el-button type="primary" @click="openCreateDialog">新建批量发布</el-button>
      </div>
    </div>

    <el-card shadow="never" class="jobs-card">
      <el-table :data="jobs" v-loading="loading" stripe style="width: 100%">
        <el-table-column prop="id" label="任务 ID" width="85" />
        <el-table-column prop="jobName" label="发布名称" min-width="180" />
        <el-table-column label="发布模式" width="150">
          <template #default="{ row }">
            <el-tag :type="row.releaseMode === 'ENV_PIPELINE' ? 'warning' : 'primary'" effect="plain">
              {{ row.releaseMode === 'ENV_PIPELINE' ? '多环境晋级泳道' : '多库分片并行' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="并发 / 熔断 / 浸泡" min-width="185">
          <template #default="{ row }">
            <div class="policy-chips">
              <el-tag size="small" type="info" effect="plain">并发 {{ row.maxConcurrency ?? 4 }}</el-tag>
              <el-tag size="small" type="danger" effect="plain">熔断 {{ row.failureThresholdPct ?? 30 }}%</el-tag>
              <el-tag v-if="row.soakMinutes" size="small" type="warning" effect="plain">浸泡 {{ row.soakMinutes }}m</el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="130">
          <template #default="{ row }">
            <span>{{ row.executedCount || 0 }} / {{ row.totalCount || 0 }} 已执行</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createdBy" label="发起人" width="110" />
        <el-table-column label="创建时间" width="165">
          <template #default="{ row }">{{ formatDate(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="265" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">泳道明细</el-button>
            <el-button
              v-if="row.releaseMode === 'ENV_PIPELINE'"
              link
              type="warning"
              :loading="precheckingId === row.id"
              @click="handlePrecheckStage(row.id, false)"
            >
              推进预检
            </el-button>
            <el-button
              v-if="row.canAdvance"
              link
              type="success"
              :loading="advancingId === row.id"
              @click="handleAdvance(row.id)"
            >
              推进下一阶段
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 新建批量发布弹窗 -->
    <el-dialog v-model="createVisible" title="新建多库批量 / 多环境晋级发布任务" width="840px" destroy-on-close>
      <el-form :model="form" label-width="125px">
        <el-form-item label="发布名称" required>
          <el-input v-model="form.jobName" placeholder="例如：订单分库新增 trace_id 字段（全链路晋级）" />
        </el-form-item>
        <el-form-item label="发布模式">
          <el-radio-group v-model="form.releaseMode">
            <el-radio value="MULTI_SHARD">多库分片并行派发（支持并发度与熔断保护）</el-radio>
            <el-radio value="ENV_PIPELINE">多环境泳道逐级晋级（DEV → TEST → UAT → GRAY → PROD）</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="分片最大并发数">
              <el-input-number v-model="form.maxConcurrency" :min="1" :max="32" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="失败熔断阈值(%)">
              <el-input-number v-model="form.failureThresholdPct" :min="1" :max="100" :step="5" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="阶段浸泡观察(分)">
              <el-input-number v-model="form.soakMinutes" :min="0" :max="1440" :step="5" style="width: 100%;" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="目标库清单" required>
          <div class="target-list">
            <div v-for="(item, idx) in form.targets" :key="idx" class="target-row">
              <el-select
                v-if="form.releaseMode === 'ENV_PIPELINE'"
                v-model="item.env"
                placeholder="泳道环境"
                size="small"
                style="width: 108px"
                @change="syncEnvStageOrder(item)"
              >
                <el-option v-for="lane in SWIMLANE_ENVS" :key="lane" :label="lane" :value="lane" />
              </el-select>
              <el-input-number
                v-if="form.releaseMode === 'ENV_PIPELINE'"
                v-model="item.stageOrder"
                :min="1"
                :max="10"
                size="small"
                style="width: 82px"
                controls-position="right"
              />
              <el-select
                v-model="item.instanceId"
                placeholder="选择实例"
                filterable
                style="width: 230px"
                @change="onTargetInstanceChange(item)"
              >
                <el-option
                  v-for="inst in instances"
                  :key="inst.id"
                  :label="`${inst.name} (${inst.env || 'DEV'})`"
                  :value="inst.id"
                />
              </el-select>
              <el-input v-model="item.dbName" placeholder="数据库名（如 orders_01）" style="width: 180px" />
              <el-button type="danger" link @click="removeTarget(idx)" :disabled="form.targets.length <= 1">移除</el-button>
            </div>
            <el-button type="primary" plain size="small" @click="addTarget">+ 添加目标库</el-button>
          </div>
        </el-form-item>
        <el-form-item label="变更 SQL" required>
          <el-input
            v-model="form.sqlText"
            type="textarea"
            :rows="6"
            placeholder="请输入待批量发布的 DDL 或 DML SQL 脚本..."
          />
        </el-form-item>
        <el-form-item label="变更说明">
          <el-input v-model="form.reason" placeholder="简述本次批量变更的业务背景" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleCreate">提交发布任务</el-button>
      </template>
    </el-dialog>

    <!-- 明细与泳道晋级抽屉 -->
    <el-drawer v-model="detailVisible" :title="`发布泳道明细 #${activeJob?.id || ''} - ${activeJob?.jobName || ''}`" size="72%">
      <div v-if="activeJob">
        <el-descriptions :column="4" border size="small" style="margin-bottom: 16px">
          <el-descriptions-item label="发布模式">
            {{ activeJob.releaseMode === 'ENV_PIPELINE' ? '多环境晋级泳道' : '多库分片并行' }}
          </el-descriptions-item>
          <el-descriptions-item label="整体状态">
            <el-tag :type="statusTagType(activeJob.status)">{{ activeJob.status }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="执行进度">{{ activeJob.executedCount || 0 }} / {{ activeJob.totalCount || 0 }}</el-descriptions-item>
          <el-descriptions-item label="分片并发 / 熔断">
            并发 {{ activeJob.maxConcurrency ?? 4 }} · 熔断 {{ activeJob.failureThresholdPct ?? 30 }}%
          </el-descriptions-item>
        </el-descriptions>

        <!-- DEV → TEST → UAT → GRAY → PROD 环境晋级可视化泳道 -->
        <div class="swimlane-section">
          <div class="swimlane-header-row">
            <div>
              <strong>环境晋级泳道（DEV → TEST → UAT → GRAY → PROD）</strong>
              <span v-if="soakCountdownText" class="soak-pill">
                浸泡观察倒计时：<b>{{ soakCountdownText }}</b>
              </span>
            </div>
            <div style="display: flex; gap: 8px; flex-wrap: wrap;">
              <el-button
                size="small"
                type="warning"
                plain
                :loading="precheckingId === activeJob.id"
                @click="handlePrecheckStage(activeJob.id, true)"
              >
                推进前漂移与浸泡预检
              </el-button>
              <el-button
                v-if="activeJob.canAdvance"
                type="success"
                size="small"
                :loading="advancingId === activeJob.id"
                @click="handleAdvance(activeJob.id)"
              >
                推进下一阶段工单
              </el-button>
            </div>
          </div>

          <div class="swimlane-track">
            <div
              v-for="(lane, idx) in swimlaneColumns"
              :key="lane.env"
              class="swimlane-col"
              :class="`lane-${lane.state}`"
            >
              <div class="lane-head">
                <span class="lane-step">0{{ idx + 1 }}</span>
                <strong class="lane-env">{{ lane.env }}</strong>
                <el-tag size="small" :type="laneStateTagType(lane.state)" effect="dark">
                  {{ laneStateLabel(lane.state) }}
                </el-tag>
              </div>
              <div v-if="lane.items.length === 0" class="lane-empty">未编排目标库</div>
              <div v-else class="lane-items">
                <div v-for="it in lane.items" :key="`${it.instanceId}-${it.dbName}-${it.stageOrder}`" class="lane-item-card">
                  <div class="lane-item-name">{{ it.instanceName || `实例 #${it.instanceId}` }}</div>
                  <div class="lane-item-meta">
                    <span>{{ it.dbName }}</span>
                    <el-tag size="small" :type="statusTagType(it.status)" effect="plain">{{ it.status }}</el-tag>
                  </div>
                  <el-button v-if="it.ticketId" link type="primary" size="small" @click="goTicket(it.ticketId)">
                    工单 #{{ it.ticketId }}
                  </el-button>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- 推进前漂移与浸泡门禁预检结果 -->
        <el-alert
          v-if="precheckResult"
          :type="precheckResult.passed ? 'success' : 'error'"
          :closable="false"
          show-icon
          style="margin-bottom: 14px;"
          :title="precheckResult.passed ? '推进门禁预检通过：前置阶段成功、浸泡窗口达标且目标环境无未处理计划外漂移' : (precheckResult.blockingReason || precheckResult.message || '推进预检未通过，已拦截进入下一阶段')"
        >
          <template #default>
            <div class="precheck-checks">
              <el-tag size="small" :type="precheckResult.previousStagePassed !== false ? 'success' : 'danger'">
                前置阶段完成：{{ precheckResult.previousStagePassed !== false ? '通过' : '未完成' }}
              </el-tag>
              <el-tag size="small" :type="precheckResult.soakSatisfied !== false ? 'success' : 'warning'">
                浸泡观察窗口：{{ precheckResult.soakSatisfied !== false ? '已满足' : `剩余 ${precheckResult.soakRemainingSec ?? '?'}s` }}
              </el-tag>
              <el-tag size="small" :type="precheckResult.driftClean !== false ? 'success' : 'danger'">
                目标环境漂移检查：{{ precheckResult.driftClean !== false ? '无计划外漂移' : '存在未处理漂移' }}
              </el-tag>
            </div>
          </template>
        </el-alert>

        <div style="margin-bottom: 10px;">
          <strong>各目标库工单明细</strong>
        </div>

        <el-table :data="activeJob.items || []" border size="small">
          <el-table-column prop="stageOrder" label="阶段" width="70" />
          <el-table-column prop="env" label="泳道环境" width="95">
            <template #default="{ row }">
              <el-tag size="small" :type="row.env === 'PROD' ? 'danger' : 'info'" effect="plain">
                {{ row.env || 'DEV' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="instanceName" label="目标实例" min-width="150" />
          <el-table-column prop="dbName" label="数据库" width="140" />
          <el-table-column label="关联工单" width="150">
            <template #default="{ row }">
              <el-button v-if="row.ticketId" link type="primary" @click="goTicket(row.ticketId)">
                #{{ row.ticketId }}
              </el-button>
              <span v-else class="muted">待前置阶段完成</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="115">
            <template #default="{ row }">
              <el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="180" show-overflow-tooltip />
        </el-table>

        <div style="margin-top: 16px;">
          <strong>变更脚本：</strong>
          <pre class="sql-preview">{{ activeJob.sqlText }}</pre>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, reactive, onMounted, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../utils/request'

const SWIMLANE_ENVS = ['DEV', 'TEST', 'UAT', 'GRAY', 'PROD'] as const

interface TargetRow {
  instanceId?: number
  dbName: string
  stageOrder: number
  env?: string
}

const router = useRouter()
const loading = ref(false)
const submitting = ref(false)
const advancingId = ref<number | null>(null)
const precheckingId = ref<number | null>(null)
const jobs = ref<any[]>([])
const instances = ref<any[]>([])
const createVisible = ref(false)
const detailVisible = ref(false)
const activeJob = ref<any>(null)
const precheckResult = ref<any>(null)
const nowTick = ref(Date.now())
let tickTimer: ReturnType<typeof setInterval> | null = null

const form = reactive<{
  jobName: string
  releaseMode: string
  sqlText: string
  reason: string
  maxConcurrency: number
  failureThresholdPct: number
  soakMinutes: number
  targets: TargetRow[]
}>({
  jobName: '',
  releaseMode: 'MULTI_SHARD',
  sqlText: '',
  reason: '',
  maxConcurrency: 4,
  failureThresholdPct: 30,
  soakMinutes: 15,
  targets: [{ instanceId: undefined, dbName: '', stageOrder: 1, env: 'DEV' }]
})

const envToDefaultStageOrder = (env?: string) => {
  const idx = SWIMLANE_ENVS.indexOf(String(env || 'DEV').toUpperCase() as any)
  return idx >= 0 ? idx + 1 : 1
}

const syncEnvStageOrder = (row: TargetRow) => {
  row.stageOrder = envToDefaultStageOrder(row.env)
}

const swimlaneColumns = computed(() => {
  const items: any[] = Array.isArray(activeJob.value?.items) ? activeJob.value.items : []
  return SWIMLANE_ENVS.map((env) => {
    const laneItems = items.filter((it) => String(it.env || '').toUpperCase() === env)
    let state: 'empty' | 'done' | 'active' | 'failed' | 'pending' = 'empty'
    if (laneItems.length > 0) {
      const statuses = laneItems.map((it) => String(it.status || '').toUpperCase())
      if (statuses.some((s) => s === 'FAILED' || s === 'REJECTED')) state = 'failed'
      else if (statuses.every((s) => s === 'EXECUTED' || s === 'COMPLETED')) state = 'done'
      else if (statuses.some((s) => s === 'AUDITING' || s === 'EXECUTING' || s === 'APPROVED')) state = 'active'
      else state = 'pending'
    }
    return { env, items: laneItems, state }
  })
})

const soakCountdownText = computed(() => {
  const job = activeJob.value
  if (!job) return ''
  if (precheckResult.value?.soakRemainingSec && precheckResult.value.soakRemainingSec > 0) {
    const sec = Number(precheckResult.value.soakRemainingSec)
    return `${Math.floor(sec / 60)} 分 ${sec % 60} 秒`
  }
  const soakEndsAt = job.soakEndsAt || job.nextAdvanceAllowedAt
  if (soakEndsAt) {
    const diffSec = Math.floor((new Date(soakEndsAt).getTime() - nowTick.value) / 1000)
    if (diffSec > 0) {
      const m = Math.floor(diffSec / 60)
      const s = diffSec % 60
      return `${m} 分 ${s} 秒`
    }
    return '已满足观察窗口'
  }
  if (job.soakMinutes && Number(job.soakMinutes) > 0) {
    return `策略要求 ${job.soakMinutes} 分钟`
  }
  return ''
})

const laneStateLabel = (state: string) => {
  const map: Record<string, string> = {
    empty: '未配置',
    done: '已通过',
    active: '进行中',
    failed: '已阻断',
    pending: '待晋级'
  }
  return map[state] || state
}

const laneStateTagType = (state: string): 'info' | 'success' | 'primary' | 'danger' | 'warning' => {
  if (state === 'done') return 'success'
  if (state === 'active') return 'primary'
  if (state === 'failed') return 'danger'
  if (state === 'pending') return 'warning'
  return 'info'
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instances.value = []
  }
}

const loadJobs = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/batch-release/jobs')
    jobs.value = res?.data || []
  } catch (e: any) {
    ElMessage.error(e?.message || '加载批量发布列表失败')
  } finally {
    loading.value = false
  }
}

const openCreateDialog = () => {
  form.jobName = ''
  form.releaseMode = 'ENV_PIPELINE'
  form.sqlText = ''
  form.reason = ''
  form.maxConcurrency = 4
  form.failureThresholdPct = 30
  form.soakMinutes = 15
  form.targets = [{ instanceId: undefined, dbName: '', stageOrder: 1, env: 'DEV' }]
  createVisible.value = true
}

const addTarget = () => {
  const nextEnv = SWIMLANE_ENVS[Math.min(form.targets.length, SWIMLANE_ENVS.length - 1)]
  form.targets.push({
    instanceId: undefined,
    dbName: '',
    stageOrder: form.targets.length + 1,
    env: nextEnv
  })
}

const removeTarget = (idx: number) => {
  if (form.targets.length > 1) form.targets.splice(idx, 1)
}

const onTargetInstanceChange = (row: TargetRow) => {
  const inst = instances.value.find((i: any) => i.id === row.instanceId)
  if (inst) {
    row.env = String(inst.env || row.env || 'DEV').toUpperCase()
    if (form.releaseMode === 'ENV_PIPELINE') {
      row.stageOrder = envToDefaultStageOrder(row.env)
    }
    if (!row.dbName && inst.databaseName) {
      row.dbName = inst.databaseName
    }
  }
}

const handleCreate = async () => {
  if (!form.jobName.trim() || !form.sqlText.trim()) {
    ElMessage.warning('请填写发布名称与变更 SQL')
    return
  }
  const validTargets = form.targets.filter((t) => t.instanceId && t.dbName.trim())
  if (validTargets.length === 0) {
    ElMessage.warning('请至少配置一个有效的目标实例与数据库名')
    return
  }
  submitting.value = true
  try {
    const res: any = await request.post('/v1/batch-release/jobs', {
      jobName: form.jobName.trim(),
      releaseMode: form.releaseMode,
      sqlText: form.sqlText,
      reason: form.reason.trim(),
      maxConcurrency: form.maxConcurrency,
      failureThresholdPct: form.failureThresholdPct,
      soakMinutes: form.soakMinutes,
      targets: validTargets
    })
    ElMessage.success('批量发布任务已提交并生成首批工单')
    createVisible.value = false
    await loadJobs()
    if (res?.data) {
      activeJob.value = res.data
      precheckResult.value = null
      detailVisible.value = true
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '创建批量发布任务失败')
  } finally {
    submitting.value = false
  }
}

const openDetail = async (row: any) => {
  precheckResult.value = null
  try {
    const res: any = await request.get(`/v1/batch-release/jobs/${row.id}`)
    activeJob.value = res?.data || row
    detailVisible.value = true
  } catch {
    activeJob.value = row
    detailVisible.value = true
  }
}

const handlePrecheckStage = async (jobId: number, inDrawer: boolean) => {
  precheckingId.value = jobId
  try {
    const res: any = await request.post(`/v1/batch-release/jobs/${jobId}/precheck-stage`, {})
    const data = res?.data || {}
    precheckResult.value = data
    if (!inDrawer) {
      const hit = jobs.value.find((j) => j.id === jobId)
      if (hit) {
        await openDetail(hit)
        precheckResult.value = data
      }
    }
    if (data.passed) {
      ElMessage.success('阶段推进门禁预检通过，可安全推进下一环境')
    } else {
      ElMessage.warning(data.blockingReason || data.message || '阶段推进预检未通过，请查看详情')
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '推进预检调用失败')
  } finally {
    precheckingId.value = null
  }
}

const handleAdvance = async (jobId: number) => {
  advancingId.value = jobId
  try {
    const res: any = await request.post(`/v1/batch-release/jobs/${jobId}/advance`)
    ElMessage.success('已成功推进下一阶段并创建对应工单')
    precheckResult.value = null
    if (res?.data && activeJob.value?.id === jobId) {
      activeJob.value = res.data
    }
    await loadJobs()
  } catch (e: any) {
    ElMessage.error(e?.message || '推进阶段失败')
  } finally {
    advancingId.value = null
  }
}

const goTicket = (ticketId: number) => {
  detailVisible.value = false
  router.push(`/ticket/${ticketId}`)
}

const statusTagType = (status: string) => {
  const s = (status || '').toUpperCase()
  if (s === 'COMPLETED' || s === 'EXECUTED') return 'success'
  if (s === 'FAILED' || s === 'REJECTED' || s === 'PARTIAL_FAILED') return 'danger'
  if (s === 'PENDING' || s === 'AUDITING') return 'warning'
  return 'primary'
}

const formatDate = (v: any) => (v ? new Date(v).toLocaleString() : '-')

onMounted(() => {
  loadInstances()
  loadJobs()
  tickTimer = setInterval(() => {
    nowTick.value = Date.now()
  }, 1000)
})

onUnmounted(() => {
  if (tickTimer) {
    clearInterval(tickTimer)
    tickTimer = null
  }
})
</script>

<style scoped>
.batch-release-page { padding: 4px; }
.page-header { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 16px; gap: 16px; }
.page-header h2 { margin: 0 0 6px; font-size: 20px; }
.subtitle { margin: 0; color: var(--c-text-3); font-size: 13px; }
.policy-chips { display: flex; gap: 4px; flex-wrap: wrap; }
.target-list { display: flex; flex-direction: column; gap: 8px; width: 100%; }
.target-row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.muted { color: #94a3b8; font-size: 12px; }
.sql-preview { background: #0f172a; color: #e2e8f0; padding: 12px; border-radius: 8px; overflow-x: auto; font-size: 12px; }

.swimlane-section {
  border: 1px solid var(--c-border);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--c-muted-bg);
  margin-bottom: 14px;
}

.swimlane-header-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.soak-pill {
  margin-left: 10px;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 999px;
  background: rgba(245, 158, 11, 0.14);
  color: #b45309;
}

.swimlane-track {
  display: grid;
  grid-template-columns: repeat(5, minmax(150px, 1fr));
  gap: 10px;
  overflow-x: auto;
}

.swimlane-col {
  border: 1px solid var(--c-border);
  border-top: 3px solid #94a3b8;
  border-radius: 8px;
  background: var(--c-surface);
  padding: 10px;
  min-height: 110px;
}

.swimlane-col.lane-done { border-top-color: #10b981; }
.swimlane-col.lane-active { border-top-color: #2563eb; }
.swimlane-col.lane-failed { border-top-color: #ef4444; }
.swimlane-col.lane-pending { border-top-color: #f59e0b; }

.lane-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
}

.lane-step {
  font-size: 11px;
  font-family: monospace;
  color: var(--c-text-3);
}

.lane-env {
  font-size: 13px;
  margin-right: auto;
}

.lane-empty {
  font-size: 12px;
  color: var(--c-text-4);
  padding: 14px 0;
  text-align: center;
}

.lane-items {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.lane-item-card {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 6px 8px;
  background: var(--c-muted-bg);
  font-size: 12px;
}

.lane-item-name {
  font-weight: 600;
  color: var(--c-text);
  margin-bottom: 3px;
}

.lane-item-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 4px;
}

.precheck-checks {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 6px;
}
</style>
