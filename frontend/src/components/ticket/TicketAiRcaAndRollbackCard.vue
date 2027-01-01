<template>
  <div v-if="showExecCard" class="section-card-wrapper">
    <el-card shadow="hover" class="exec-result-card">
      <template #header>
        <div class="rca-card-head">
          <div class="section-title-wrap">
            <el-icon style="color: var(--c-success);"><Finished /></el-icon>
            <span>工单执行结果、防篡改审计存证与 AI 根因排障</span>
            <el-tag
              :type="ticketStatus === 'EXECUTED' ? 'success' : 'danger'"
              size="small"
              effect="dark"
              style="margin-left: 8px;"
            >
              {{ ticketStatus === 'EXECUTED' ? '已成功执行归档' : '执行异常' }}
            </el-tag>
          </div>
          <div class="rca-card-actions">
            <el-button
              size="small"
              :type="ticketStatus === 'FAILED' ? 'danger' : 'primary'"
              plain
              @click="openAiRca"
            >
              AI DBA 自主根因诊断
            </el-button>
            <el-button
              v-if="hasRollbackSql"
              size="small"
              type="warning"
              plain
              @click="copyQuickRollback"
            >
              复制回滚脚本
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="ticketStatus === 'FAILED'"
        title="SQL 执行失败，工单已异常终止并归档"
        type="error"
        show-icon
        :closable="false"
        style="margin-bottom: 14px;"
      >
        <template #default>
          <div style="font-size: 13px; line-height: 1.6; margin-top: 4px;">
            <b>报错原因：</b>
            <span style="font-family: monospace; color: var(--c-danger);">
              {{ errorTrace || executionWindow || '数据库语法错误或执行异常' }}
            </span>
          </div>
        </template>
      </el-alert>

      <div class="exec-result-grid">
        <div class="result-metric-card">
          <div class="metric-lbl">实际影响行数</div>
          <div class="metric-val" style="color: var(--c-success);">
            {{ actualAffectRowsDisplay }} 行
          </div>
          <div class="metric-sub">流式事务安全提交</div>
        </div>

        <div class="result-metric-card">
          <div class="metric-lbl">执行总耗时</div>
          <div class="metric-val font-mono" style="color: var(--c-accent);">
            {{ durationMs }} ms
          </div>
          <div class="metric-sub">高并发低锁耗时</div>
        </div>

        <div class="result-metric-card">
          <div class="metric-lbl">执行调度模式</div>
          <div class="metric-val" style="font-size: 15px; color: var(--c-text);">
            {{ executionWindowLabel }}
          </div>
          <div class="metric-sub">自动化流式引擎</div>
        </div>

        <div class="result-metric-card">
          <div class="metric-lbl">防篡改审计存证凭据</div>
          <div class="metric-val font-mono" style="font-size: 13px; color: var(--c-text-3);" :title="proofHash">
            {{ proofHash.substring(0, 16) }}...
          </div>
          <div class="metric-sub">SHA-256 全流程存证</div>
        </div>
      </div>

      <div v-if="errorMessage" class="error-msg-box" style="margin-top: 16px;">
        <el-alert
          title="执行引擎错误详情反馈"
          type="error"
          :description="errorMessage"
          show-icon
          :closable="false"
        />
      </div>
    </el-card>

    <!-- 静态同步引入 AI DBA 自主只读工具链根因诊断抽屉 -->
    <AiDbaRcaDrawer
      v-model="rcaDrawerVisible"
      :instances="instances"
      :instance-id="instanceId || ''"
      :db-name="dbName"
      :initial-sql="sqlText"
      :initial-question="rcaInitialQuestion"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Finished } from '@element-plus/icons-vue'
import AiDbaRcaDrawer from '../ops/AiDbaRcaDrawer.vue'

const props = withDefaults(
  defineProps<{
    ticketStatus: string
    ticketId?: number | string
    instanceId?: number | string | null
    dbName?: string
    sqlText?: string
    rollbackSqlText?: string
    autoRollbackSql?: string
    actualAffectRowsDisplay: string | number
    durationMs: number
    executionWindow?: string
    executionWindowLabel: string
    proofHash: string
    errorTrace?: string
    errorMessage?: string
    instances?: any[]
  }>(),
  {
    dbName: '',
    sqlText: '',
    rollbackSqlText: '',
    autoRollbackSql: '',
    executionWindow: '',
    errorTrace: '',
    errorMessage: '',
    instances: () => []
  }
)

const rcaDrawerVisible = ref(false)

const showExecCard = computed(() =>
  ['EXECUTED', 'FAILED', 'CANCELLED'].includes(String(props.ticketStatus || '').toUpperCase())
)

const effectiveRollbackSql = computed(() =>
  (props.autoRollbackSql || props.rollbackSqlText || '').trim()
)

const hasRollbackSql = computed(() => effectiveRollbackSql.value.length > 0)

const rcaInitialQuestion = computed(() => {
  if (props.ticketStatus === 'FAILED') {
    const err = props.errorMessage || props.errorTrace || 'SQL 执行失败'
    return `工单 #${props.ticketId || ''} 执行失败（${err.slice(0, 120)}），请分析锁阻塞、索引与语句根因并给出安全修复建议`
  }
  return `请评估工单 #${props.ticketId || ''} 涉及语句的执行性能、索引覆盖与潜在锁竞争风险`
})

const openAiRca = () => {
  rcaDrawerVisible.value = true
}

const copyQuickRollback = async () => {
  if (!effectiveRollbackSql.value) return
  try {
    await navigator.clipboard.writeText(effectiveRollbackSql.value)
    ElMessage.success('已复制回滚补偿脚本')
  } catch {
    ElMessage.warning('剪贴板受限，请前往下方回滚方案卡片复制')
  }
}
</script>

<style scoped>
.rca-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
}
.rca-card-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.exec-result-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
}
.result-metric-card {
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}
.metric-lbl {
  font-size: 12px;
  color: var(--c-text-3);
  margin-bottom: 4px;
}
.metric-val {
  font-size: 20px;
  font-weight: 700;
}
.metric-sub {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--c-text-3);
}
.font-mono {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}
</style>
