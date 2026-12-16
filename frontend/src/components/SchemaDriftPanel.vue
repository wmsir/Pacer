<template>
  <div class="drift-panel">
    <div class="drift-toolbar">
      <div class="capture-bar">
        <el-select v-model="captureForm.instanceId" placeholder="选择数据库实例" filterable style="width: 240px">
          <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
        </el-select>
        <el-input v-model="captureForm.dbName" placeholder="数据库名（如 shop）" style="width: 180px" />
        <el-button type="primary" :loading="capturing" @click="handleCapture">采集 / 刷新结构基线</el-button>
      </div>
      <el-button @click="loadAll" :loading="loading">刷新基线与记录</el-button>
    </div>

    <el-table :data="baselines" v-loading="loading" stripe border style="margin-bottom: 18px">
      <el-table-column prop="instanceName" label="实例名称" min-width="150" />
      <el-table-column prop="dbName" label="数据库" width="140" />
      <el-table-column prop="tableCount" label="基线表数" width="95" />
      <el-table-column label="基线采集时间" width="175">
        <template #default="{ row }">{{ fmt(row.capturedAt) }}</template>
      </el-table-column>
      <el-table-column label="最近漂移巡检" min-width="190">
        <template #default="{ row }">
          <template v-if="row.latestDrift">
            <el-tag :type="row.latestDrift.hasDrift ? 'danger' : 'success'" size="small">
              {{ row.latestDrift.hasDrift ? '发现结构漂移' : '与基线一致' }}
            </el-tag>
            <span class="time-sub">{{ fmt(row.latestDrift.checkedAt) }}</span>
          </template>
          <span v-else class="muted">尚未巡检</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" :loading="checkingId === row.id" @click="handleCheck(row.id)">立即巡检</el-button>
          <el-button v-if="row.latestDrift" link type="warning" @click="openDiff(row.latestDrift)">查看差异</el-button>
          <el-button link type="danger" @click="handleDelete(row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <h4 style="margin: 0 0 10px">最近漂移巡检历史</h4>
    <el-table :data="records" size="small" border>
      <el-table-column prop="instanceName" label="实例" width="150" />
      <el-table-column prop="dbName" label="库名" width="130" />
      <el-table-column label="巡检结论" width="120">
        <template #default="{ row }">
          <el-tag :type="row.hasDrift ? 'danger' : 'success'" size="small">
            {{ row.hasDrift ? '存在漂移' : '无漂移' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="变更统计 (缺/增/改)" width="150">
        <template #default="{ row }">{{ row.addedTables }} / {{ row.removedTables }} / {{ row.modifiedTables }}</template>
      </el-table-column>
      <el-table-column prop="checkedBy" label="触发方式" width="130" />
      <el-table-column label="巡检时间" width="170">
        <template #default="{ row }">{{ fmt(row.checkedAt) }}</template>
      </el-table-column>
      <el-table-column label="详情" width="100">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDiff(row)">查看报告</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="diffVisible" title="表结构漂移差异报告" width="760px">
      <div v-if="activeRecord">
        <el-alert
          :type="activeRecord.hasDrift ? 'error' : 'success'"
          :title="activeRecord.hasDrift ? '检测到线上表结构偏离基线（可能存在绕过平台手工改库）' : '线上结构与基线完全一致'"
          :closable="false"
          style="margin-bottom: 12px"
        />
        <pre class="diff-box">{{ activeRecord.diffSummary }}</pre>
        <div v-if="activeRecord.diffDdl" style="margin-top: 14px">
          <strong>基线修复参考 DDL：</strong>
          <pre class="ddl-box">{{ activeRecord.diffDdl }}</pre>
        </div>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'

const loading = ref(false)
const capturing = ref(false)
const checkingId = ref<number | null>(null)
const instances = ref<any[]>([])
const baselines = ref<any[]>([])
const records = ref<any[]>([])
const diffVisible = ref(false)
const activeRecord = ref<any>(null)

const captureForm = reactive<{ instanceId?: number; dbName: string }>({
  instanceId: undefined,
  dbName: ''
})

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instances.value = []
  }
}

const loadAll = async () => {
  loading.value = true
  try {
    const [bRes, rRes]: any = await Promise.all([
      request.get('/v1/schema-drift/baselines'),
      request.get('/v1/schema-drift/records', { params: { limit: 20 } })
    ])
    baselines.value = bRes?.data || []
    records.value = rRes?.data || []
  } catch (e: any) {
    ElMessage.error(e?.message || '加载结构漂移数据失败')
  } finally {
    loading.value = false
  }
}

const handleCapture = async () => {
  if (!captureForm.instanceId || !captureForm.dbName.trim()) {
    ElMessage.warning('请选择实例并填写数据库名')
    return
  }
  capturing.value = true
  try {
    await request.post('/v1/schema-drift/baselines/capture', {
      instanceId: captureForm.instanceId,
      dbName: captureForm.dbName.trim()
    })
    ElMessage.success('表结构基线快照已采集保存')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '采集表结构基线失败')
  } finally {
    capturing.value = false
  }
}

const handleCheck = async (baselineId: number) => {
  checkingId.value = baselineId
  try {
    const res: any = await request.post(`/v1/schema-drift/baselines/${baselineId}/check`)
    const rec = res?.data
    if (rec?.hasDrift) {
      ElMessage.warning('发现线上表结构存在漂移，请查看差异报告！')
    } else {
      ElMessage.success('巡检完成：线上表结构与基线一致')
    }
    await loadAll()
    if (rec) openDiff(rec)
  } catch (e: any) {
    ElMessage.error(e?.message || '漂移巡检失败')
  } finally {
    checkingId.value = null
  }
}

const handleDelete = async (baselineId: number) => {
  try {
    await ElMessageBox.confirm('确定删除该结构基线及历史巡检记录？', '删除确认', { type: 'warning' })
    await request.delete(`/v1/schema-drift/baselines/${baselineId}`)
    ElMessage.success('基线已删除')
    await loadAll()
  } catch {
    // cancelled
  }
}

const openDiff = (rec: any) => {
  activeRecord.value = rec
  diffVisible.value = true
}

const fmt = (v: any) => (v ? new Date(v).toLocaleString() : '-')

onMounted(() => {
  loadInstances()
  loadAll()
})
</script>

<style scoped>
.drift-toolbar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 14px; gap: 12px; flex-wrap: wrap; }
.capture-bar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.time-sub { margin-left: 8px; font-size: 12px; color: #64748b; }
.muted { color: #94a3b8; font-size: 12px; }
.diff-box { background: #f8fafc; border: 1px solid #e2e8f0; padding: 12px; border-radius: 6px; white-space: pre-wrap; font-size: 13px; }
.ddl-box { background: #0f172a; color: #e2e8f0; padding: 12px; border-radius: 6px; overflow-x: auto; font-size: 12px; }
</style>
