<template>
  <div class="data-export-page page-container">
    <div class="page-header-bar">
      <div>
        <h2 style="margin: 0; font-size: 20px; color: var(--c-text);">受控异步数据导出工单</h2>
        <p style="margin: 4px 0 0; font-size: 13px; color: var(--c-text-3);">
          支持超过 1000 行的受控大数据只读导出：走审批流、强制执行动态脱敏与防公式注入转义、自动嵌入导出人水印头并 24 小时后自动销毁。
        </p>
      </div>
      <div style="display: flex; gap: 10px;">
        <el-button type="primary" @click="openSubmitDialog">+ 发起大数据导出申请</el-button>
        <el-button @click="loadTasks" :loading="loading">刷新</el-button>
      </div>
    </div>

    <el-card shadow="never" style="margin-bottom: 14px;">
      <div style="display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px;">
        <el-radio-group v-model="statusFilter" size="small" @change="loadTasks">
          <el-radio-button value="ALL">全部</el-radio-button>
          <el-radio-button value="PENDING">待审批</el-radio-button>
          <el-radio-button value="EXPORTING">导出中</el-radio-button>
          <el-radio-button value="COMPLETED">已完成可下载</el-radio-button>
          <el-radio-button value="FAILED">失败</el-radio-button>
          <el-radio-button value="REJECTED">已驳回</el-radio-button>
        </el-radio-group>
        <el-checkbox v-if="canReview" v-model="onlyMine" @change="loadTasks">仅看我发起的</el-checkbox>
      </div>
    </el-card>

    <el-card shadow="never">
      <el-table :data="tasks" v-loading="loading" border stripe size="small" style="width: 100%;">
        <el-table-column prop="id" label="#" width="64" align="center" />
        <el-table-column label="申请人" width="110">
          <template #default="{ row }">{{ row.applicantName || row.applicantUsername }}</template>
        </el-table-column>
        <el-table-column label="目标实例 / 数据库" min-width="180">
          <template #default="{ row }">
            <div style="font-weight: 600;">{{ row.instanceName || `#${row.instanceId}` }}</div>
            <el-tag size="small" type="success" effect="plain">{{ row.dbName }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="sqlText" label="导出 SQL" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">
            <code style="font-size: 11.5px;">{{ row.sqlText }}</code>
          </template>
        </el-table-column>
        <el-table-column label="行数 / 文件大小" width="140" align="center">
          <template #default="{ row }">
            <div>{{ row.status === 'COMPLETED' ? `${row.exportedRows ?? 0} 行` : `上限 ${row.maxRows} 行` }}</div>
            <div v-if="row.fileSizeBytes" style="font-size: 11px; color: var(--c-text-3);">
              {{ formatBytes(row.fileSizeBytes) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)" effect="dark">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="导出用途 / 备注" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <div>{{ row.reason || '-' }}</div>
            <div v-if="row.errorMessage" style="font-size: 11.5px; color: var(--c-danger);">{{ row.errorMessage }}</div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="175" align="center" fixed="right">
          <template #default="{ row }">
            <template v-if="row.status === 'PENDING' && canReview">
              <el-button link type="success" size="small" @click="handleApprove(row)">批准并导出</el-button>
              <el-button link type="danger" size="small" @click="handleReject(row)">驳回</el-button>
            </template>
            <el-button
              v-if="row.status === 'COMPLETED'"
              link
              type="primary"
              size="small"
              @click="handleDownload(row)"
            >
              下载脱敏 CSV
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="submitVisible" title="提交异步数据导出工单（自动脱敏 + 水印保护）" width="600px" destroy-on-close>
      <el-form label-position="top">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标数据库实例" required>
              <el-select v-model="form.instanceId" placeholder="请选择实例" style="width: 100%;" @change="loadDatabases">
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.env || 'PROD'})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-select v-model="form.dbName" filterable allow-create placeholder="请选择数据库" style="width: 100%;">
                <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="导出最大行数上限 (1,000 ~ 200,000)">
          <el-input-number v-model="form.maxRows" :min="100" :max="200000" :step="5000" style="width: 240px;" />
        </el-form-item>
        <el-form-item label="只读 SELECT SQL 语句" required>
          <el-input v-model="form.sqlText" type="textarea" :rows="5" style="font-family: monospace;" placeholder="SELECT id, order_no, phone, amount FROM orders WHERE created_at >= '2026-01-01'" />
        </el-form-item>
        <el-form-item label="申请导出原因与数据合规用途" required>
          <el-input v-model="form.reason" type="textarea" :rows="2" placeholder="例如：财务月度对账离线核验，已确认不外传" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="submitVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitExport">提交审批</el-button>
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
const tasks = ref<any[]>([])
const instances = ref<any[]>([])
const databases = ref<string[]>([])
const submitVisible = ref(false)

const form = reactive<{ instanceId: number | null; dbName: string; maxRows: number; sqlText: string; reason: string }>({
  instanceId: null,
  dbName: '',
  maxRows: 50000,
  sqlText: '',
  reason: ''
})

const canReview = computed(() => {
  if (userStore.isAdmin) return true
  const r = String(userStore.userRole || '').toUpperCase()
  return r.includes('ADMIN') || r.includes('DBA') || r.includes('LEAD')
})

const loadTasks = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/data-export', { params: { status: statusFilter.value, onlyMine: onlyMine.value } })
    tasks.value = Array.isArray(res.data) ? res.data : []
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

const loadDatabases = async (instId: number) => {
  databases.value = []
  form.dbName = ''
  try {
    const res: any = await request.get(`/v1/instance/${instId}/databases`)
    databases.value = Array.isArray(res.data) ? res.data : []
  } catch {}
}

const openSubmitDialog = () => {
  Object.assign(form, { instanceId: instances.value[0]?.id ?? null, dbName: '', maxRows: 50000, sqlText: '', reason: '' })
  submitVisible.value = true
  if (form.instanceId) loadDatabases(form.instanceId)
}

const submitExport = async () => {
  if (!form.instanceId || !form.dbName.trim() || !form.sqlText.trim()) {
    ElMessage.warning('请完整填写目标实例、数据库和 SELECT 语句')
    return
  }
  submitting.value = true
  try {
    await request.post('/v1/data-export', { ...form })
    ElMessage.success('异步数据导出工单已提交，等待审批后自动执行脱敏导出')
    submitVisible.value = false
    await loadTasks()
  } finally {
    submitting.value = false
  }
}

const handleApprove = async (row: any) => {
  try {
    const { value } = await ElMessageBox.prompt(`确认批准导出工单 #${row.id} 并立即异步生成脱敏带水印 CSV 文件？`, '批准导出', {
      inputPlaceholder: '审批备注（可选）'
    })
    await request.post(`/v1/data-export/${row.id}/approve`, { comment: value || '同意受控脱敏导出' })
    ElMessage.success('已批准并启动后台流式脱敏导出，请稍候刷新下载')
    await loadTasks()
  } catch {}
}

const handleReject = async (row: any) => {
  try {
    const { value } = await ElMessageBox.prompt('请输入驳回原因：', '驳回导出工单', {
      inputPattern: /.+/,
      inputErrorMessage: '驳回原因不能为空',
      type: 'warning'
    })
    await request.post(`/v1/data-export/${row.id}/reject`, { comment: value })
    ElMessage.warning('已驳回该导出申请')
    await loadTasks()
  } catch {}
}

const handleDownload = async (row: any) => {
  try {
    const res: any = await request.get(`/v1/data-export/${row.id}/download`, { responseType: 'blob' })
    const blob = new Blob([res instanceof Blob ? res : res.data], { type: 'text/csv;charset=utf-8;' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `pacer_export_${row.id}.csv`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch {
    ElMessage.error('下载失败，文件可能已过期或无权访问')
  }
}

const statusType = (st: string) => {
  switch (st) {
    case 'COMPLETED': return 'success'
    case 'PENDING': return 'warning'
    case 'APPROVED':
    case 'EXPORTING': return 'primary'
    case 'FAILED':
    case 'REJECTED': return 'danger'
    default: return 'info'
  }
}

const statusLabel = (st: string) => {
  const m: Record<string, string> = {
    PENDING: '待审批',
    APPROVED: '待导出',
    EXPORTING: '导出中',
    COMPLETED: '可下载',
    FAILED: '导出失败',
    REJECTED: '已驳回',
    EXPIRED: '已过期'
  }
  return m[st] || st
}

const formatBytes = (b: number) => {
  if (b < 1024) return `${b} B`
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`
  return `${(b / 1024 / 1024).toFixed(2)} MB`
}

onMounted(() => {
  loadInstances()
  loadTasks()
})
</script>

<style scoped>
.page-container { padding: 20px 24px; }
.page-header-bar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; gap: 12px; flex-wrap: wrap; }
</style>
