<template>
  <el-card shadow="never" class="online-ddl-card" v-loading="loadingState">
    <template #header>
      <div class="ddl-head">
        <div class="ddl-head-left">
          <strong>Online DDL 运行时动态限流与原子切表控制闸门</strong>
          <el-tag size="small" :type="phaseTagType(state.phase)" effect="dark">
            {{ phaseLabel(state.phase) }}
          </el-tag>
          <el-tag v-if="state.diskCheckPassed === 1 || state.diskCheckPassed === true" size="small" type="success" effect="plain">
            磁盘 2.2x 空间预检通过
          </el-tag>
          <el-tag v-else-if="state.diskCheckPassed === 0 || state.diskCheckPassed === false" size="small" type="danger" effect="dark">
            磁盘余量不足 (低于 2.2x)
          </el-tag>
        </div>
        <div class="ddl-head-actions">
          <el-button size="small" plain :loading="prechecking" @click="runDiskPrecheck">
            磁盘 2.2x 空间预检
          </el-button>
          <el-button size="small" plain @click="fetchState">刷新状态</el-button>
        </div>
      </div>
    </template>

    <!-- 进度与状态概览 -->
    <div class="ddl-progress-row">
      <div class="ddl-meta-col">
        <span>目标表：<b>{{ state.dbName || dbName || '-' }}.{{ state.tableName || tableName || '(自动识别)' }}</b></span>
        <span>当前分批大小：<b>{{ state.chunkSize }}</b> 行</span>
        <span>主从延迟上限：<b>{{ state.maxLagSec }}s</b></span>
        <span v-if="state.cutoverApprovedBy">
          Cut-Over 确认人：<b style="color: var(--c-success);">{{ state.cutoverApprovedBy }}</b>
        </span>
      </div>
      <el-progress
        :percentage="Math.max(0, Math.min(100, Number(state.progressPct || 0)))"
        :status="state.phase === 'COMPLETED' ? 'success' : state.phase === 'PAUSED' ? 'warning' : undefined"
        :stroke-width="14"
        style="margin-top: 8px;"
      />
    </div>

    <!-- 磁盘 2.2x 预检详情 -->
    <el-alert
      v-if="precheckReport"
      :type="precheckReport.passed ? 'success' : 'error'"
      :closable="false"
      show-icon
      style="margin-top: 10px;"
      :title="precheckReportTitle"
    />

    <!-- 实时节流调参 + 暂停/恢复 + 人工 Cut-Over 闸门 -->
    <div v-if="canControl" class="ddl-control-grid">
      <div class="throttle-box">
        <div class="ctrl-item">
          <span class="ctrl-lbl">ChunkSize (100~20000)</span>
          <el-input-number v-model="throttleForm.chunkSize" :min="100" :max="20000" :step="100" size="small" />
        </div>
        <div class="ctrl-item">
          <span class="ctrl-lbl">MaxLag 秒 (1~120s)</span>
          <el-input-number v-model="throttleForm.maxLagSec" :min="1" :max="120" :step="1" size="small" />
        </div>
        <el-button size="small" type="primary" plain :loading="actionLoading" @click="applyThrottle">
          动态应用限流参数
        </el-button>
      </div>

      <div class="gate-actions">
        <el-button
          v-if="state.phase !== 'PAUSED'"
          size="small"
          type="warning"
          plain
          :loading="actionLoading"
          @click="pauseOnlineDdl"
        >
          暂停节流
        </el-button>
        <el-button
          v-else
          size="small"
          type="primary"
          :loading="actionLoading"
          @click="resumeOnlineDdl"
        >
          恢复拷贝
        </el-button>
        <el-button
          size="small"
          type="success"
          :disabled="Boolean(state.cutoverApprovedBy)"
          :loading="actionLoading"
          @click="approveCutover"
        >
          {{ state.cutoverApprovedBy ? 'Cut-Over 已放行' : '人工确认 Cut-Over 切表' }}
        </el-button>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../utils/request'

const props = withDefaults(
  defineProps<{
    ticketId: number | string
    instanceId?: number | string | null
    dbName?: string
    tableName?: string
    sqlText?: string
    canControl?: boolean
  }>(),
  {
    instanceId: null,
    dbName: '',
    tableName: '',
    sqlText: '',
    canControl: false
  }
)

const emit = defineEmits<{
  (e: 'updated', state: any): void
}>()

const loadingState = ref(false)
const prechecking = ref(false)
const actionLoading = ref(false)
const precheckReport = ref<any>(null)

const precheckReportTitle = computed(() => {
  const r = precheckReport.value
  if (!r) return ''
  if (r.summary) return String(r.summary)
  const sizePart =
    r.estimatedTableSizeMb != null && r.requiredDiskMb != null
      ? `（估算表体积 ${r.estimatedTableSizeMb} MB，需至少 ${r.requiredDiskMb} MB，当前余量 ${r.freeDiskMb ?? '-'} MB，倍率 ${r.actualDiskRatio ?? '-'}x）`
      : ''
  return r.passed
    ? `磁盘余量满足 ≥ 2.2x 影子表安全扩容要求${sizePart}`
    : `磁盘余量低于 2.2x 安全阈值${sizePart}`
})

const state = reactive<any>({
  ticketId: props.ticketId,
  dbName: props.dbName,
  tableName: props.tableName,
  phase: 'PREPARING',
  chunkSize: 1000,
  maxLagSec: 5,
  requireManualCutover: 1,
  cutoverApprovedBy: '',
  diskCheckPassed: 1,
  progressPct: 0
})

const throttleForm = reactive({
  chunkSize: 1000,
  maxLagSec: 5
})

const phaseLabel = (phase?: string) => {
  const map: Record<string, string> = {
    PREPARING: '准备中',
    COPYING: '影子表拷贝中',
    PAUSED: '已暂停节流',
    WAITING_CUTOVER: '待人工确认切表',
    CUTOVER_APPROVED: '切表已放行',
    COMPLETED: '切表完成',
    FAILED: '执行异常'
  }
  return map[String(phase || '').toUpperCase()] || phase || '准备中'
}

const phaseTagType = (phase?: string): 'info' | 'primary' | 'warning' | 'success' | 'danger' => {
  const p = String(phase || '').toUpperCase()
  if (p === 'COMPLETED' || p === 'CUTOVER_APPROVED') return 'success'
  if (p === 'PAUSED' || p === 'WAITING_CUTOVER') return 'warning'
  if (p === 'FAILED') return 'danger'
  if (p === 'COPYING') return 'primary'
  return 'info'
}

const applyStateSnapshot = (data: any) => {
  if (!data || typeof data !== 'object') return
  Object.assign(state, data)
  if (data.chunkSize) throttleForm.chunkSize = Number(data.chunkSize)
  if (data.maxLagSec) throttleForm.maxLagSec = Number(data.maxLagSec)
  emit('updated', { ...state })
}

const fetchState = async () => {
  if (!props.ticketId) return
  loadingState.value = true
  try {
    const res: any = await request.get(`/v1/online-ddl/tickets/${encodeURIComponent(String(props.ticketId))}`, {
      silentError: true
    } as any)
    if (res?.data) {
      applyStateSnapshot(res.data)
    }
  } catch {
    // 尚未初始化 Online DDL 控制状态时保持默认显示
  } finally {
    loadingState.value = false
  }
}

const runDiskPrecheck = async () => {
  if (!props.instanceId) {
    ElMessage.warning('缺少目标实例信息，无法执行磁盘空间预检')
    return
  }
  prechecking.value = true
  try {
    const res: any = await request.post('/v1/online-ddl/precheck', {
      ticketId: props.ticketId,
      instanceId: props.instanceId,
      dbName: state.dbName || props.dbName,
      tableName: state.tableName || props.tableName,
      sqlText: props.sqlText || undefined
    })
    precheckReport.value = res?.data || null
    if (res?.data?.passed !== undefined) {
      state.diskCheckPassed = res.data.passed ? 1 : 0
    }
    ElMessage.success(res?.data?.passed ? '磁盘 ≥ 2.2x 安全预检通过' : '磁盘空间预警，请查看预检详情')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '磁盘空间预检失败')
  } finally {
    prechecking.value = false
  }
}

const applyThrottle = async () => {
  actionLoading.value = true
  try {
    const res: any = await request.post(`/v1/online-ddl/tickets/${encodeURIComponent(String(props.ticketId))}/throttle`, {
      chunkSize: throttleForm.chunkSize,
      maxLagSec: throttleForm.maxLagSec
    })
    applyStateSnapshot(res?.data || { chunkSize: throttleForm.chunkSize, maxLagSec: throttleForm.maxLagSec })
    ElMessage.success(`已实时更新限流参数：ChunkSize=${throttleForm.chunkSize}，MaxLag=${throttleForm.maxLagSec}s`)
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '动态调整限流参数失败')
  } finally {
    actionLoading.value = false
  }
}

const pauseOnlineDdl = async () => {
  actionLoading.value = true
  try {
    const res: any = await request.post(`/v1/online-ddl/tickets/${encodeURIComponent(String(props.ticketId))}/pause`, {})
    applyStateSnapshot(res?.data || { phase: 'PAUSED' })
    ElMessage.warning('Online DDL 影子表数据拷贝已暂停节流')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '暂停失败')
  } finally {
    actionLoading.value = false
  }
}

const resumeOnlineDdl = async () => {
  actionLoading.value = true
  try {
    const res: any = await request.post(`/v1/online-ddl/tickets/${encodeURIComponent(String(props.ticketId))}/resume`, {})
    applyStateSnapshot(res?.data || { phase: 'COPYING' })
    ElMessage.success('已恢复 Online DDL 影子表拷贝')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '恢复失败')
  } finally {
    actionLoading.value = false
  }
}

const approveCutover = async () => {
  try {
    await ElMessageBox.confirm(
      '确认放行原子 Cut-Over 切表操作？请先确认业务低峰且主从复制延迟处于安全水位内。',
      '人工确认原子 Cut-Over 切表',
      {
        type: 'warning',
        confirmButtonText: '确认放行切表',
        cancelButtonText: '暂不切表'
      }
    )
    actionLoading.value = true
    const res: any = await request.post(`/v1/online-ddl/tickets/${encodeURIComponent(String(props.ticketId))}/approve-cutover`, {})
    applyStateSnapshot(res?.data || { phase: 'CUTOVER_APPROVED' })
    ElMessage.success('已放行原子 Cut-Over 切表闸门')
  } catch (e: any) {
    if (e !== 'cancel' && !e?.__toastShown) {
      ElMessage.error(e?.message || '确认切表失败')
    }
  } finally {
    actionLoading.value = false
  }
}

watch(
  () => props.ticketId,
  () => {
    void fetchState()
  }
)

onMounted(() => {
  void fetchState()
})
</script>

<style scoped>
.online-ddl-card {
  margin-top: 12px;
  border-color: var(--c-accent-border);
}

.ddl-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.ddl-head-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ddl-head-actions {
  display: flex;
  gap: 8px;
}

.ddl-meta-col {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--c-text-2);
}

.ddl-control-grid {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px dashed var(--c-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.throttle-box {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.ctrl-item {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ctrl-lbl {
  font-size: 12px;
  color: var(--c-text-3);
}

.gate-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
