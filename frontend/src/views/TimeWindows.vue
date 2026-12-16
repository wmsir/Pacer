<template>
  <div class="time-windows-page">
    <div class="page-header">
      <div>
        <h2>变更与查询时间窗口 / 节假日封网策略</h2>
        <p class="subtitle">精细管控生产库仅在指定星期与维护时段（支持跨午夜窗口如 22:00~06:00）允许执行，支持节假日与大促封网日期一键冻结。</p>
      </div>
      <div>
        <el-button @click="loadPolicies" :loading="loading">刷新</el-button>
        <el-button type="primary" @click="openEdit()">新增窗口策略</el-button>
      </div>
    </div>

    <el-card shadow="never">
      <el-table :data="policies" v-loading="loading" stripe>
        <el-table-column prop="policyName" label="策略名称" min-width="160" />
        <el-table-column label="作用范围" width="160">
          <template #default="{ row }">
            <el-tag effect="plain">{{ row.scopeType === 'INSTANCE' ? `实例 #${row.scopeValue}` : `环境 ${row.scopeValue}` }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="管控动作" width="110">
          <template #default="{ row }">
            <el-tag :type="row.actionScope === 'ALL' ? 'danger' : 'warning'" size="small">{{ actionLabel(row.actionScope) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="allowedDays" label="允许星期 (1-7)" width="130" />
        <el-table-column label="允许时段" width="135">
          <template #default="{ row }">{{ row.allowedStartTime }} ~ {{ row.allowedEndTime }}</template>
        </el-table-column>
        <el-table-column prop="blackoutDates" label="节假日/封网日期" min-width="200" show-overflow-tooltip />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '启用' : '停用' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" @click="handleDelete(row.id)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="dialogVisible" :title="form.id ? '编辑时间窗口策略' : '新增时间窗口策略'" width="620px">
      <el-form :model="form" label-width="120px">
        <el-form-item label="策略名称" required>
          <el-input v-model="form.policyName" placeholder="例如：生产环境工作日低峰变更窗口" />
        </el-form-item>
        <el-form-item label="作用范围类型">
          <el-radio-group v-model="form.scopeType">
            <el-radio value="ENV">按环境（如 PROD / TEST）</el-radio>
            <el-radio value="INSTANCE">按具体实例</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item :label="form.scopeType === 'ENV' ? '目标环境' : '目标实例'" required>
          <el-select v-if="form.scopeType === 'ENV'" v-model="form.scopeValue" style="width: 100%">
            <el-option label="生产环境 (PROD)" value="PROD" />
            <el-option label="预发环境 (PRE)" value="PRE" />
            <el-option label="测试环境 (TEST)" value="TEST" />
            <el-option label="开发环境 (DEV)" value="DEV" />
            <el-option label="全部环境 (*)" value="*" />
          </el-select>
          <el-select v-else v-model="form.scopeValue" filterable style="width: 100%" placeholder="选择目标实例">
            <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (#${inst.id})`" :value="String(inst.id)" />
          </el-select>
        </el-form-item>
        <el-form-item label="管控动作">
          <el-select v-model="form.actionScope" style="width: 100%">
            <el-option label="仅 SQL 变更执行 (CHANGE)" value="CHANGE" />
            <el-option label="仅在线数据查询 (QUERY)" value="QUERY" />
            <el-option label="变更与查询同时管控 (ALL)" value="ALL" />
          </el-select>
        </el-form-item>
        <el-form-item label="允许星期">
          <el-checkbox-group v-model="selectedDays">
            <el-checkbox value="1">周一</el-checkbox>
            <el-checkbox value="2">周二</el-checkbox>
            <el-checkbox value="3">周三</el-checkbox>
            <el-checkbox value="4">周四</el-checkbox>
            <el-checkbox value="5">周五</el-checkbox>
            <el-checkbox value="6">周六</el-checkbox>
            <el-checkbox value="7">周日</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="允许时间段">
          <div style="display: flex; align-items: center; gap: 10px;">
            <el-input v-model="form.allowedStartTime" placeholder="09:00" style="width: 120px" />
            <span>至</span>
            <el-input v-model="form.allowedEndTime" placeholder="18:00" style="width: 120px" />
            <span class="hint">支持跨午夜如 22:00 ~ 06:00</span>
          </div>
        </el-form-item>
        <el-form-item label="节假日/封网日期">
          <el-input
            v-model="form.blackoutDates"
            type="textarea"
            :rows="3"
            placeholder="每行或逗号分隔，支持单日或区间，例如：&#10;2026-10-01~2026-10-07&#10;2026-11-11"
          />
        </el-form-item>
        <el-form-item label="策略说明">
          <el-input v-model="form.description" placeholder="备注该窗口制度的审批依据" />
        </el-form-item>
        <el-form-item label="立即启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="handleSave">保存策略</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'

const loading = ref(false)
const saving = ref(false)
const policies = ref<any[]>([])
const instances = ref<any[]>([])
const dialogVisible = ref(false)
const selectedDays = ref<string[]>(['1', '2', '3', '4', '5'])

const form = reactive<any>({
  id: null,
  policyName: '',
  scopeType: 'ENV',
  scopeValue: 'PROD',
  actionScope: 'CHANGE',
  allowedStartTime: '09:00',
  allowedEndTime: '18:00',
  blackoutDates: '',
  description: '',
  enabled: true
})

const loadPolicies = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/time-windows')
    policies.value = res?.data || []
  } catch (e: any) {
    ElMessage.error(e?.message || '加载时间窗口策略失败')
  } finally {
    loading.value = false
  }
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instances.value = []
  }
}

const openEdit = (row?: any) => {
  if (row) {
    Object.assign(form, row)
    selectedDays.value = (row.allowedDays || '1,2,3,4,5').split(',').map((s: string) => s.trim()).filter(Boolean)
  } else {
    Object.assign(form, {
      id: null,
      policyName: '',
      scopeType: 'ENV',
      scopeValue: 'PROD',
      actionScope: 'CHANGE',
      allowedStartTime: '09:00',
      allowedEndTime: '18:00',
      blackoutDates: '',
      description: '',
      enabled: true
    })
    selectedDays.value = ['1', '2', '3', '4', '5']
  }
  dialogVisible.value = true
}

const handleSave = async () => {
  if (!form.policyName?.trim() || !form.scopeValue?.trim()) {
    ElMessage.warning('请填写策略名称和作用目标')
    return
  }
  saving.value = true
  try {
    await request.post('/v1/time-windows', {
      ...form,
      allowedDays: selectedDays.value.sort().join(',')
    })
    ElMessage.success('时间窗口策略已保存')
    dialogVisible.value = false
    await loadPolicies()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存策略失败')
  } finally {
    saving.value = false
  }
}

const handleDelete = async (id: number) => {
  try {
    await ElMessageBox.confirm('确定删除该时间窗口策略吗？', '确认删除', { type: 'warning' })
    await request.delete(`/v1/time-windows/${id}`)
    ElMessage.success('已删除')
    await loadPolicies()
  } catch {
    // cancelled
  }
}

const actionLabel = (v: string) => {
  if (v === 'ALL') return '变更 + 查询'
  if (v === 'QUERY') return '仅查询'
  return '仅变更'
}

onMounted(() => {
  loadInstances()
  loadPolicies()
})
</script>

<style scoped>
.time-windows-page { padding: 4px; }
.page-header { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 16px; gap: 16px; }
.page-header h2 { margin: 0 0 6px; font-size: 20px; }
.subtitle { margin: 0; color: #64748b; font-size: 13px; }
.hint { font-size: 12px; color: #94a3b8; }
</style>
