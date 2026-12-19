<template>
  <div class="query-access-page page-container">
    <div class="page-header-bar">
      <div>
        <h2 style="margin: 0; font-size: 20px; color: var(--c-text);">库表级临时查询权限申请</h2>
        <p style="margin: 4px 0 0; font-size: 13px; color: var(--c-text-3);">
          按实例、数据库与具体数据表申请带有效期的只读查询授权，走审批流并在到期后自动回收权限。
        </p>
      </div>
      <div style="display: flex; gap: 10px;">
        <el-button type="primary" @click="openApplyDialog">+ 申请库表查询权限</el-button>
        <el-button @click="loadRequests" :loading="loading">刷新</el-button>
      </div>
    </div>

    <el-card shadow="never" style="margin-bottom: 14px;">
      <div style="display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px;">
        <el-radio-group v-model="statusFilter" size="small" @change="loadRequests">
          <el-radio-button value="ALL">全部申请</el-radio-button>
          <el-radio-button value="PENDING">待审批</el-radio-button>
          <el-radio-button value="APPROVED">生效中</el-radio-button>
          <el-radio-button value="EXPIRED">已过期自动收回</el-radio-button>
          <el-radio-button value="REJECTED">已驳回</el-radio-button>
          <el-radio-button value="REVOKED">已手动回收</el-radio-button>
        </el-radio-group>
        <el-checkbox v-if="canApprove" v-model="onlyMine" @change="loadRequests">仅看我提交的申请</el-checkbox>
      </div>
    </el-card>

    <el-card shadow="never">
      <el-table :data="requests" v-loading="loading" border stripe size="small" style="width: 100%;">
        <el-table-column prop="id" label="#" width="64" align="center" />
        <el-table-column label="申请人" width="120">
          <template #default="{ row }">{{ row.applicantName || row.applicantUsername }}</template>
        </el-table-column>
        <el-table-column label="目标实例 / 数据库" min-width="200">
          <template #default="{ row }">
            <div style="font-weight: 600;">{{ row.instanceName || `#${row.instanceId}` }}</div>
            <el-tag size="small" type="success" effect="plain" style="margin-top: 2px;">{{ row.dbName }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="授权表清单" min-width="200">
          <template #default="{ row }">
            <div style="display: flex; flex-wrap: wrap; gap: 4px;">
              <el-tag v-for="t in parseTables(row.tableNames)" :key="t" size="small" effect="plain">
                {{ t === '*' ? '整库全部表 (*)' : t }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="申请原因" min-width="180" show-overflow-tooltip />
        <el-table-column label="有效期 / 到期时间" min-width="175">
          <template #default="{ row }">
            <div>申请 {{ row.expireHours }} 小时</div>
            <div v-if="row.expiresAt" style="font-size: 11.5px; color: var(--c-text-3);">
              到期：{{ formatDate(row.expiresAt) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)" effect="dark">
              {{ statusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="审批人 / 意见" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <div v-if="row.approverName">{{ row.approverName }}</div>
            <div style="font-size: 11.5px; color: var(--c-text-3);">{{ row.approveComment || '-' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="160" align="center" fixed="right">
          <template #default="{ row }">
            <template v-if="row.status === 'PENDING' && canApprove">
              <el-button link type="success" size="small" @click="handleApprove(row)">批准</el-button>
              <el-button link type="danger" size="small" @click="handleReject(row)">驳回</el-button>
            </template>
            <el-button
              v-if="row.status === 'APPROVED'"
              link
              type="warning"
              size="small"
              @click="handleRevoke(row)"
            >
              回收权限
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 申请弹窗 -->
    <el-dialog v-model="applyVisible" title="申请临时库表查询权限" width="560px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="目标数据库实例" required>
          <el-select v-model="applyForm.instanceId" placeholder="请选择实例" style="width: 100%;" @change="handleInstanceSelect">
            <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.env || 'PROD'})`" :value="inst.id" />
          </el-select>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="14">
            <el-form-item label="目标数据库" required>
              <el-select v-model="applyForm.dbName" filterable allow-create placeholder="选择或输入数据库名" style="width: 100%;" @change="loadTablesForDb">
                <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="10">
            <el-form-item label="授权有效期" required>
              <el-select v-model="applyForm.expireHours" style="width: 100%;">
                <el-option label="1 小时（临时排查）" :value="1" />
                <el-option label="4 小时" :value="4" />
                <el-option label="24 小时（推荐）" :value="24" />
                <el-option label="72 小时（3 天）" :value="72" />
                <el-option label="168 小时（7 天）" :value="168" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="目标表清单（支持多选，或输入 * 申请整库）" required>
          <el-select
            v-model="applyForm.tables"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="请选择数据表或手工输入表名，输入 * 表示整库"
            style="width: 100%;"
          >
            <el-option label="* (整库全部表)" value="*" />
            <el-option v-for="t in tableOptions" :key="t" :label="t" :value="t" />
          </el-select>
        </el-form-item>
        <el-form-item label="申请业务原因" required>
          <el-input v-model="applyForm.reason" type="textarea" :rows="3" placeholder="例如：排查线上订单支付回调延迟问题，仅需只读查询 orders 与 payment_log 表。" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="applyVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitApply">提交审批</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'
import { useUserStore } from '../store/user'

const userStore = useUserStore()
const loading = ref(false)
const submitting = ref(false)
const statusFilter = ref('ALL')
const onlyMine = ref(false)
const requests = ref<any[]>([])
const instances = ref<any[]>([])
const databases = ref<string[]>([])
const tableOptions = ref<string[]>([])

const canApprove = computed(() => {
  if (userStore.isAdmin) return true
  const r = String(userStore.userRole || '').toUpperCase()
  return r.includes('ADMIN') || r.includes('DBA') || r.includes('LEAD')
})

const applyVisible = ref(false)
const applyForm = reactive<{ instanceId: number | null; dbName: string; tables: string[]; expireHours: number; reason: string }>({
  instanceId: null,
  dbName: '',
  tables: [],
  expireHours: 24,
  reason: ''
})

const loadRequests = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/query-access', {
      params: { status: statusFilter.value, onlyMine: onlyMine.value }
    })
    requests.value = Array.isArray(res.data) ? res.data : []
  } finally {
    loading.value = false
  }
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res.data) ? res.data : []
  } catch {}
}

const openApplyDialog = () => {
  Object.assign(applyForm, { instanceId: instances.value[0]?.id ?? null, dbName: '', tables: [], expireHours: 24, reason: '' })
  applyVisible.value = true
  if (applyForm.instanceId) handleInstanceSelect(applyForm.instanceId)
}

const handleInstanceSelect = async (instId: number) => {
  databases.value = []
  tableOptions.value = []
  applyForm.dbName = ''
  try {
    const res: any = await request.get(`/v1/instance/${instId}/databases`)
    databases.value = Array.isArray(res.data) ? res.data : []
  } catch {}
}

const loadTablesForDb = async (dbName: string) => {
  tableOptions.value = []
  if (!applyForm.instanceId || !dbName) return
  try {
    const res: any = await request.get(`/v1/instance/${applyForm.instanceId}/databases/${encodeURIComponent(dbName)}/tables`)
    const arr = Array.isArray(res.data) ? res.data : []
    tableOptions.value = arr.map((x: any) => typeof x === 'string' ? x : (x.tableName || x.name || '')).filter(Boolean)
  } catch {}
}

const submitApply = async () => {
  if (!applyForm.instanceId || !applyForm.dbName.trim() || applyForm.tables.length === 0) {
    ElMessage.warning('请完整选择实例、数据库与至少一张目标表')
    return
  }
  submitting.value = true
  try {
    await request.post('/v1/query-access', {
      instanceId: applyForm.instanceId,
      dbName: applyForm.dbName.trim(),
      tables: applyForm.tables,
      expireHours: applyForm.expireHours,
      reason: applyForm.reason.trim()
    })
    ElMessage.success('库表查询权限申请已提交，等待审批')
    applyVisible.value = false
    await loadRequests()
  } finally {
    submitting.value = false
  }
}

const handleApprove = async (row: any) => {
  try {
    const { value } = await ElMessageBox.prompt(`确认批准【${row.applicantName || row.applicantUsername}】对 ${row.dbName} 的临时查询权限（有效期 ${row.expireHours} 小时）？`, '审批通过', {
      inputPlaceholder: '审批备注（可选）',
      confirmButtonText: '批准生效',
      cancelButtonText: '取消'
    })
    await request.post(`/v1/query-access/${row.id}/approve`, { comment: value || '同意临时授权' })
    ElMessage.success('已批准生效，到期后系统将自动收回权限')
    await loadRequests()
  } catch {}
}

const handleReject = async (row: any) => {
  try {
    const { value } = await ElMessageBox.prompt('请输入驳回原因：', '驳回查询权限申请', {
      inputPattern: /.+/,
      inputErrorMessage: '请输入驳回原因',
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消',
      type: 'warning'
    })
    await request.post(`/v1/query-access/${row.id}/reject`, { comment: value })
    ElMessage.warning('已驳回该查询权限申请')
    await loadRequests()
  } catch {}
}

const handleRevoke = async (row: any) => {
  try {
    await ElMessageBox.confirm('确认立即提前回收该用户的临时库表查询授权吗？', '回收权限确认', { type: 'warning' })
    await request.post(`/v1/query-access/${row.id}/revoke`, { comment: '管理员/用户主动提前回收' })
    ElMessage.success('查询权限已立即回收')
    await loadRequests()
  } catch {}
}

const parseTables = (raw: string): string[] => {
  if (!raw) return []
  try {
    const arr = JSON.parse(raw)
    return Array.isArray(arr) ? arr : [raw]
  } catch {
    return raw.split(',').filter(Boolean)
  }
}

const statusType = (st: string) => {
  switch (st) {
    case 'APPROVED': return 'success'
    case 'PENDING': return 'warning'
    case 'REJECTED': return 'danger'
    case 'EXPIRED':
    case 'REVOKED': return 'info'
    default: return 'info'
  }
}

const statusLabel = (st: string) => {
  const map: Record<string, string> = {
    PENDING: '待审批',
    APPROVED: '生效中',
    REJECTED: '已驳回',
    EXPIRED: '已过期',
    REVOKED: '已回收'
  }
  return map[st] || st
}

const formatDate = (val: string | number) => {
  const d = new Date(val)
  if (Number.isNaN(d.getTime())) return String(val)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

onMounted(() => {
  loadInstances()
  loadRequests()
})
</script>

<style scoped>
.page-container {
  padding: 20px 24px;
}
.page-header-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
  gap: 12px;
  flex-wrap: wrap;
}
</style>
