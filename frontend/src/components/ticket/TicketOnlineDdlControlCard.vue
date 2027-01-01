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
          <el-button
            v-if="sqlText"
            size="small"
            type="primary"
            plain
            :loading="analyzingInstant"
            @click="runInstantFeasibilityCheck"
          >
            INSTANT 算法预判
          </el-button>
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

    <!-- ALGORITHM=INSTANT / INPLACE / COPY 可行性预判提示 -->
    <div v-if="instantAnalysis" class="instant-banner" :class="`instant-${String(instantAnalysis.algorithm || 'INPLACE').toLowerCase()}`">
      <div class="instant-banner-head">
        <el-tag
          size="small"
          effect="dark"
          :type="instantAnalysis.algorithm === 'INSTANT' ? 'success' : (instantAnalysis.algorithm === 'INPLACE' ? 'primary' : 'danger')"
        >
          ALGORITHM={{ instantAnalysis.algorithm || 'INPLACE' }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">
          LOCK={{ instantAnalysis.lockMode || 'NONE' }}
        </el-tag>
        <el-tag size="small" :type="instantAnalysis.requiresShadowTool ? 'warning' : 'success'" effect="plain">
          {{ instantAnalysis.instantSupported ? '支持毫秒级元数据变更，免影子表拷贝' : (instantAnalysis.requiresShadowTool ? '需无锁影子表 / 在线重组工具' : '支持原生在线 INPLACE 变更') }}
        </el-tag>
        <span v-if="instantAnalysis.dbVersion" class="instant-ver">目标版本：{{ instantAnalysis.dbVersion }}</span>
      </div>
      <div v-if="instantReasonList.length > 0" class="instant-reasons">
        <div v-for="(reason, idx) in instantReasonList" :key="`ir-${idx}`">• {{ reason }}</div>
      </div>
      <div v-if="instantAnalysis.recommendedSql" class="instant-sql-row">
        <span class="ctrl-lbl">建议执行语句：</span>
        <code class="instant-code">{{ instantAnalysis.recommendedSql }}</code>
      </div>
      <div v-if="instantAnalysis.pgRepackCommand" class="instant-sql-row">
        <span class="ctrl-lbl">无锁重组命令：</span>
        <code class="instant-code">{{ instantAnalysis.pgRepackCommand }}</code>
      </div>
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

    <!-- 实时控流与运行反馈条 -->
    <div v-if="liveControlFeedback.length > 0" class="live-feedback-strip">
      <div class="live-feedback-head">
        <span>实时控流反馈</span>
        <el-tag v-if="state.socketConnected || state.liveDispatched" size="small" type="success" effect="plain">
          控制通道已同步
        </el-tag>
      </div>
      <div v-for="(item, idx) in liveControlFeedback.slice(0, 4)" :key="`fb-${idx}`" class="live-feedback-line">
        <span class="fb-time">{{ item.time }}</span>
        <el-tag size="small" :type="item.type" effect="plain">{{ item.action }}</el-tag>
        <span class="fb-msg">{{ item.message }}</span>
      </div>
    </div>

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
const analyzingInstant = ref(false)
const actionLoading = ref(false)
const precheckReport = ref<any>(null)
const instantAnalysis = ref<any>(null)
const liveControlFeedback = ref<Array<{ time: string; action: string; message: string; type: 'success' | 'warning' | 'info' | 'danger' }>>([])

const pushControlFeedback = (
  action: string,
  message: string,
  type: 'success' | 'warning' | 'info' | 'danger' = 'info'
) => {
  const now = new Date()
  const time = `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(now.getSeconds()).padStart(2, '0')}`
  liveControlFeedback.value.unshift({ time, action, message, type })
  if (liveControlFeedback.value.length > 10) liveControlFeedback.value.pop()
}

const instantReasonList = computed<string[]>(() => {
  const a = instantAnalysis.value
  if (!a) return []
  const list: string[] = []
  if (Array.isArray(a.reasons)) list.push(...a.reasons)
  if (Array.isArray(a.caveats)) list.push(...a.caveats)
  if (list.length === 0 && a.summary) list.push(String(a.summary))
  return list
})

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

const runInstantFeasibilityCheck = async (silent = false) => {
  if (!props.sqlText || !props.sqlText.trim()) return
  analyzingInstant.value = true
  try {
    const res: any = await request.post(
      '/v1/online-ddl/analyze-instant',
      {
        instanceId: props.instanceId || undefined,
        dbName: state.dbName || props.dbName || undefined,
        tableName: state.tableName || props.tableName || undefined,
        sqlText: props.sqlText
      },
      { silentError: silent } as any
    )
    instantAnalysis.value = res?.data || null
    if (instantAnalysis.value && !silent) {
      ElMessage.success(`算法预判完成：推荐 ALGORITHM=${instantAnalysis.value.algorithm || 'INPLACE'}`)
    }
  } catch (e: any) {
    if (!silent && !e?.__toastShown) ElMessage.error(e?.message || 'INSTANT 可行性预判失败')
  } finally {
    analyzingInstant.value = false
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
    if (res?.data?.instantFeasibility) {
      instantAnalysis.value = res.data.instantFeasibility
    }
    if (res?.data?.passed !== undefined) {
      state.diskCheckPassed = res.data.passed ? 1 : 0
    }
    pushControlFeedback(
      '空间预检',
      precheckReportTitle.value || (res?.data?.passed ? '磁盘余量通过' : '磁盘余量不足'),
      res?.data?.passed ? 'success' : 'danger'
    )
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
    const dispatchNote = res?.data?.liveDispatchMessage || res?.data?.dispatchFeedback || `ChunkSize=${throttleForm.chunkSize}，MaxLag=${throttleForm.maxLagSec}s`
    pushControlFeedback('动态限流', dispatchNote, 'success')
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
    pushControlFeedback('暂停节流', res?.data?.liveDispatchMessage || '已向影子表拷贝引擎下发节流暂停信号', 'warning')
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
    pushControlFeedback('恢复拷贝', res?.data?.liveDispatchMessage || '已取消节流限制，恢复影子表拷贝', 'success')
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
    pushControlFeedback('Cut-Over 放行', res?.data?.liveDispatchMessage || '已解除切表挂起标记并触发原子切表', 'success')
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
  () => [props.ticketId, props.sqlText],
  () => {
    void fetchState()
    if (props.sqlText && /\bALTER\s+TABLE\b/i.test(props.sqlText)) {
      void runInstantFeasibilityCheck(true)
    }
  }
)

onMounted(() => {
  void fetchState()
  if (props.sqlText && /\bALTER\s+TABLE\b/i.test(props.sqlText)) {
    void runInstantFeasibilityCheck(true)
  }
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

.instant-banner {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.instant-banner.instant-instant {
  border-color: rgba(16, 185, 129, 0.45);
  background: rgba(16, 185, 129, 0.06);
}

.instant-banner.instant-copy {
  border-color: rgba(239, 68, 68, 0.4);
  background: rgba(239, 68, 68, 0.06);
}

.instant-banner-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.instant-ver {
  font-size: 11.5px;
  color: var(--c-text-3);
  margin-left: auto;
}

.instant-reasons {
  font-size: 12px;
  color: var(--c-text-2);
  line-height: 1.55;
}

.instant-sql-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.instant-code {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  word-break: break-all;
}

.live-feedback-strip {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px dashed var(--c-border);
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.live-feedback-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
}

.live-feedback-line {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.fb-time {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  color: var(--c-text-3);
}

.fb-msg {
  color: var(--c-text);
}
</style>
