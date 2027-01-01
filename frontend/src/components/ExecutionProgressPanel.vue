<template>
  <div
    v-if="['APPROVED', 'EXECUTING', 'EXECUTED', 'FAILED', 'CANCELLED'].includes(ticketStatus) || statements.length > 0 || queuePosition > 0"
    class="section-card-wrapper"
  >
    <el-card shadow="hover">
      <template #header>
        <div class="table-actions-bar">
          <div class="section-title-wrap">
            <el-icon style="color: var(--c-accent);"><Operation /></el-icon>
            <span>执行控制与逐条 SQL 执行进度</span>
            <el-tag
              v-if="queuePosition > 0"
              type="warning"
              size="small"
              effect="dark"
              style="margin-left: 8px;"
            >
              队列排队中：第 {{ queuePosition }} 位
            </el-tag>
            <el-tag
              v-else-if="ticketStatus === 'EXECUTING'"
              type="primary"
              size="small"
              effect="dark"
              style="margin-left: 8px;"
            >
              正在数据库执行中...
            </el-tag>
            <el-tag
              v-if="queue"
              type="info"
              size="small"
              effect="plain"
              style="margin-left: 8px;"
            >
              执行池：活跃 {{ queue.activeCount }}/{{ queue.maxPoolSize }} · 排队 {{ queue.queueSize }}/{{ queue.queueCapacity }}
            </el-tag>
          </div>
          <div class="right-actions" style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap;">
            <el-button
              v-if="canControl && ticketStatus === 'EXECUTING'"
              type="danger"
              size="small"
              :loading="loading"
              @click="$emit('cancel')"
            >
              实时取消执行
            </el-button>
            <el-button
              v-if="canControl && ['FAILED', 'CANCELLED'].includes(ticketStatus)"
              type="primary"
              size="small"
              :loading="loading"
              @click="$emit('resume', false)"
            >
              从失败语句续跑
            </el-button>
            <el-button
              v-if="canControl && ['FAILED', 'CANCELLED'].includes(ticketStatus)"
              type="warning"
              plain
              size="small"
              :loading="loading"
              @click="$emit('resume', true)"
            >
              跳过失败语句继续
            </el-button>
            <el-button size="small" :icon="Refresh" @click="$emit('refresh')">
              刷新进度
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="ticketStatus === 'CANCELLED'"
        type="warning"
        show-icon
        :closable="false"
        title="执行已被实时取消，您可核对每条 SQL 的实际状态后选择「从失败/取消语句续跑」或「跳过该语句继续」。"
        style="margin-bottom: 12px;"
      />

      <el-table
        v-if="statements.length > 0"
        :data="statements"
        size="small"
        border
        stripe
        style="width: 100%;"
      >
        <el-table-column prop="stmtIndex" label="#" width="56" align="center" />
        <el-table-column prop="sqlText" label="SQL 语句" min-width="320" show-overflow-tooltip>
          <template #default="{ row }">
            <code style="font-size: 12px; white-space: pre-wrap;">{{ row.sqlText }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="execMode" label="执行方式" min-width="150" align="center" show-overflow-tooltip>
          <template #default="{ row }">
            <el-tag size="small" :type="String(row.execMode || '').startsWith('PK_CHUNKED') ? 'success' : 'info'" effect="plain">
              {{ formatExecModeLabel(row.execMode) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="执行状态" width="105" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="getStmtStatusType(row.status)" effect="dark">
              {{ getStmtStatusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="affectedRows" label="影响行数" width="95" align="center">
          <template #default="{ row }">{{ row.affectedRows ?? 0 }}</template>
        </el-table-column>
        <el-table-column prop="costTimeMs" label="耗时" width="90" align="center">
          <template #default="{ row }">{{ row.costTimeMs ?? row.durationMs ?? 0 }}ms</template>
        </el-table-column>
        <el-table-column prop="errorMessage" label="执行说明 / 错误信息" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span :style="{ color: row.status === 'FAILED' ? 'var(--c-danger)' : 'var(--c-text-3)', fontSize: '12px' }">
              {{ row.errorMessage || '-' }}
            </span>
          </template>
        </el-table-column>
      </el-table>
      <div v-else style="font-size: 13px; color: var(--c-text-3); padding: 6px 2px;">
        {{ queuePosition > 0 ? `工单已进入异步执行队列（第 ${queuePosition} 位），等待空闲线程调度...` : '暂无逐条语句执行记录（待开始执行或由历史版本执行）。' }}
      </div>

      <!-- P6: Online DDL 运行时动态限流、暂停/恢复与人工 Cut-Over 控制闸门 -->
      <TicketOnlineDdlControlCard
        v-if="showOnlineDdlControl && ticketId"
        :ticket-id="ticketId"
        :instance-id="instanceId"
        :db-name="dbName"
        :sql-text="sqlText"
        :can-control="canControl"
        @updated="$emit('refresh')"
      />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Operation, Refresh } from '@element-plus/icons-vue'
import TicketOnlineDdlControlCard from './ticket/TicketOnlineDdlControlCard.vue'

const props = withDefaults(
  defineProps<{
    ticketStatus: string
    statements: any[]
    queuePosition: number
    queue: any
    canControl: boolean
    loading: boolean
    ticketId?: number | string | null
    instanceId?: number | string | null
    dbName?: string
    sqlText?: string
    hasDdl?: boolean
  }>(),
  {
    ticketId: null,
    instanceId: null,
    dbName: '',
    sqlText: '',
    hasDdl: false
  }
)

defineEmits<{
  (e: 'cancel'): void
  (e: 'resume', skipFailed: boolean): void
  (e: 'refresh'): void
}>()

const showOnlineDdlControl = computed(() => {
  if (props.hasDdl) return true
  return (props.statements || []).some((s) => String(s?.execMode || '').toUpperCase().startsWith('ONLINE_DDL'))
})

const formatExecModeLabel = (mode: string) => {
  const m = String(mode || '').toUpperCase()
  if (m.startsWith('PK_CHUNKED')) return '主键分批执行'
  if (m.startsWith('ONLINE_DDL')) return `无锁变更 (${m.replace('ONLINE_DDL_', '')})`
  if (m === 'SKIPPED') return '已跳过'
  if (m === 'CANARY_BATCH') return '分批模式'
  return '常规流式执行'
}

const getStmtStatusType = (status: string): 'success' | 'danger' | 'warning' | 'primary' | 'info' => {
  const s = String(status || '').toUpperCase()
  if (s === 'SUCCESS' || s === 'EXECUTED') return 'success'
  if (s === 'FAILED') return 'danger'
  if (s === 'RUNNING') return 'primary'
  if (s === 'SKIPPED' || s === 'CANCELLED') return 'warning'
  return 'info'
}

const getStmtStatusLabel = (status: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'SUCCESS' || s === 'EXECUTED') return '成功'
  if (s === 'FAILED') return '失败'
  if (s === 'RUNNING') return '执行中'
  if (s === 'SKIPPED') return '已跳过'
  if (s === 'CANCELLED') return '已取消'
  return '等待中'
}
</script>
