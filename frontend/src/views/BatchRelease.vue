<template>
  <div class="batch-release-page">
    <div class="page-header">
      <div>
        <h2>多库批量变更与多环境发布</h2>
        <p class="subtitle">支持同一 SQL 脚本并行派发至多个分库（MULTI_SHARD），或按 DEV → TEST → PROD 流水线逐级推进审核与执行。</p>
      </div>
      <div class="header-actions">
        <el-button @click="loadJobs" :loading="loading">刷新列表</el-button>
        <el-button type="primary" @click="openCreateDialog">新建批量发布</el-button>
      </div>
    </div>

    <el-card shadow="never" class="jobs-card">
      <el-table :data="jobs" v-loading="loading" stripe style="width: 100%">
        <el-table-column prop="id" label="任务 ID" width="90" />
        <el-table-column prop="jobName" label="发布名称" min-width="180" />
        <el-table-column label="发布模式" width="150">
          <template #default="{ row }">
            <el-tag :type="row.releaseMode === 'ENV_PIPELINE' ? 'warning' : 'primary'" effect="plain">
              {{ row.releaseMode === 'ENV_PIPELINE' ? '多环境逐级流水线' : '多库分片并行' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="140">
          <template #default="{ row }">
            <span>{{ row.executedCount || 0 }} / {{ row.totalCount || 0 }} 已执行</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createdBy" label="发起人" width="120" />
        <el-table-column label="创建时间" width="175">
          <template #default="{ row }">{{ formatDate(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="210" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">查看明细</el-button>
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
    <el-dialog v-model="createVisible" title="新建多库批量发布任务" width="780px" destroy-on-close>
      <el-form :model="form" label-width="110px">
        <el-form-item label="发布名称" required>
          <el-input v-model="form.jobName" placeholder="例如：订单分库新增 trace_id 字段（2026-Q4）" />
        </el-form-item>
        <el-form-item label="发布模式">
          <el-radio-group v-model="form.releaseMode">
            <el-radio value="MULTI_SHARD">多库并行派发（分库分表同时提交工单）</el-radio>
            <el-radio value="ENV_PIPELINE">多环境逐级推进（Stage 1 → Stage 2 → Stage 3）</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="目标库清单" required>
          <div class="target-list">
            <div v-for="(item, idx) in form.targets" :key="idx" class="target-row">
              <el-input-number
                v-if="form.releaseMode === 'ENV_PIPELINE'"
                v-model="item.stageOrder"
                :min="1"
                :max="10"
                size="small"
                style="width: 90px"
                controls-position="right"
              />
              <el-select
                v-model="item.instanceId"
                placeholder="选择实例"
                filterable
                style="width: 240px"
                @change="onTargetInstanceChange(item)"
              >
                <el-option
                  v-for="inst in instances"
                  :key="inst.id"
                  :label="`${inst.name} (${inst.env || 'DEV'})`"
                  :value="inst.id"
                />
              </el-select>
              <el-input v-model="item.dbName" placeholder="数据库名（如 orders_01）" style="width: 190px" />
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

    <!-- 明细抽屉 -->
    <el-drawer v-model="detailVisible" :title="`发布明细 #${activeJob?.id || ''} - ${activeJob?.jobName || ''}`" size="65%">
      <div v-if="activeJob">
        <el-descriptions :column="3" border size="small" style="margin-bottom: 16px">
          <el-descriptions-item label="发布模式">{{ activeJob.releaseMode }}</el-descriptions-item>
          <el-descriptions-item label="整体状态">
            <el-tag :type="statusTagType(activeJob.status)">{{ activeJob.status }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="执行进度">{{ activeJob.executedCount }} / {{ activeJob.totalCount }}</el-descriptions-item>
        </el-descriptions>

        <div style="margin-bottom: 12px; display: flex; justify-content: space-between; align-items: center;">
          <strong>各目标库工单状态</strong>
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

        <el-table :data="activeJob.items || []" border size="small">
          <el-table-column prop="stageOrder" label="阶段" width="70" />
          <el-table-column prop="env" label="环境" width="85" />
          <el-table-column prop="instanceName" label="目标实例" min-width="150" />
          <el-table-column prop="dbName" label="数据库" width="140" />
          <el-table-column label="关联工单" width="160">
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
import { ref, reactive, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../utils/request'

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
const jobs = ref<any[]>([])
const instances = ref<any[]>([])
const createVisible = ref(false)
const detailVisible = ref(false)
const activeJob = ref<any>(null)

const form = reactive<{
  jobName: string
  releaseMode: string
  sqlText: string
  reason: string
  targets: TargetRow[]
}>({
  jobName: '',
  releaseMode: 'MULTI_SHARD',
  sqlText: '',
  reason: '',
  targets: [{ instanceId: undefined, dbName: '', stageOrder: 1, env: '' }]
})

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
  form.releaseMode = 'MULTI_SHARD'
  form.sqlText = ''
  form.reason = ''
  form.targets = [{ instanceId: undefined, dbName: '', stageOrder: 1, env: '' }]
  createVisible.value = true
}

const addTarget = () => {
  form.targets.push({ instanceId: undefined, dbName: '', stageOrder: form.targets.length + 1, env: '' })
}

const removeTarget = (idx: number) => {
  if (form.targets.length > 1) form.targets.splice(idx, 1)
}

const onTargetInstanceChange = (row: TargetRow) => {
  const inst = instances.value.find((i: any) => i.id === row.instanceId)
  if (inst) {
    row.env = inst.env || 'DEV'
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
  const validTargets = form.targets.filter(t => t.instanceId && t.dbName.trim())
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
      targets: validTargets
    })
    ElMessage.success('批量发布任务已提交并生成首批工单')
    createVisible.value = false
    await loadJobs()
    if (res?.data) {
      activeJob.value = res.data
      detailVisible.value = true
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '创建批量发布任务失败')
  } finally {
    submitting.value = false
  }
}

const openDetail = async (row: any) => {
  try {
    const res: any = await request.get(`/v1/batch-release/jobs/${row.id}`)
    activeJob.value = res?.data || row
    detailVisible.value = true
  } catch {
    activeJob.value = row
    detailVisible.value = true
  }
}

const handleAdvance = async (jobId: number) => {
  advancingId.value = jobId
  try {
    const res: any = await request.post(`/v1/batch-release/jobs/${jobId}/advance`)
    ElMessage.success('已成功推进下一阶段并创建对应工单')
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
})
</script>

<style scoped>
.batch-release-page { padding: 4px; }
.page-header { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 16px; gap: 16px; }
.page-header h2 { margin: 0 0 6px; font-size: 20px; }
.subtitle { margin: 0; color: #64748b; font-size: 13px; }
.target-list { display: flex; flex-direction: column; gap: 8px; width: 100%; }
.target-row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.muted { color: #94a3b8; font-size: 12px; }
.sql-preview { background: #0f172a; color: #e2e8f0; padding: 12px; border-radius: 8px; overflow-x: auto; font-size: 12px; }
</style>
