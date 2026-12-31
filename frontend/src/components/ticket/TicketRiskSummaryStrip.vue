<template>
  <div class="ticket-risk-summary-strip">
    <!-- 可选：Dry-Run 预执行总体结论横幅 -->
    <el-alert
      v-if="summaryMessage"
      :title="summaryMessage"
      :type="passed === false ? 'error' : 'success'"
      :closable="false"
      show-icon
      style="margin-bottom: 8px;"
    />

    <!-- 测试环境自动通过并执行横幅 -->
    <div v-if="isTestAutoExecute" class="risk-banner is-auto-exec">
      <div class="risk-banner-left">
        <el-icon class="risk-icon-ok"><Check /></el-icon>
        <span class="risk-text">
          <b>测试环境自动通过并执行</b>：目标为【{{ envLabel || 'TEST' }}】测试环境，审批流【{{ templateName || '默认审批流' }}】已开启自动执行，提交并通过预校验后将<b>自动审批通过并执行</b>，无需人工审核。
        </span>
      </div>
    </div>

    <!-- 智能排他网关风险路由判定条 -->
    <div
      v-else-if="showGatewayStrip"
      class="risk-banner"
      :class="computedHighRisk ? 'is-high-risk' : 'is-normal-risk'"
    >
      <div class="risk-banner-left">
        <el-icon class="risk-icon-gw"><Share /></el-icon>
        <span class="risk-text">
          智能排他网关判定：预执行累计影响行数为
          <b>{{ resolvedAffectRows }}</b> 行（判定阈值：{{ resolvedThreshold }} 行，规则:
          <code>{{ resolvedSpel }}</code>） →
          <template v-if="mode === 'create'">
            提交后将自动路由至【<b :class="computedHighRisk ? 'text-danger' : 'text-success'">{{ resolvedRouteLabel }}</b>】
          </template>
          <template v-else>
            路由至【<b :class="computedHighRisk ? 'text-danger' : 'text-success'">{{ resolvedRouteLabel }}</b>】
          </template>
        </span>
      </div>

      <div v-if="eligibleApprovers && eligibleApprovers.length > 0" class="risk-banner-right">
        <span class="approver-label">当前责任审核人：</span>
        <div class="approver-pills">
          <el-tag
            v-for="approver in eligibleApprovers"
            :key="approver"
            size="small"
            :type="computedHighRisk ? 'danger' : 'success'"
            effect="dark"
            class="approver-pill"
          >
            {{ approver }}
          </el-tag>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Check, Share } from '@element-plus/icons-vue'

const props = withDefaults(
  defineProps<{
    mode?: 'create' | 'detail'
    passed?: boolean | null
    summaryMessage?: string
    isTestAutoExecute?: boolean
    envLabel?: string
    templateName?: string
    affectRows?: number | null
    threshold?: number
    spelExpression?: string
    isHighRisk?: boolean | null
    targetNodeName?: string
    highRiskRole?: string
    lowRiskRole?: string
    eligibleApprovers?: string[]
  }>(),
  {
    mode: 'create',
    passed: null,
    summaryMessage: '',
    isTestAutoExecute: false,
    envLabel: '',
    templateName: '',
    affectRows: null,
    threshold: 1000,
    spelExpression: '',
    isHighRisk: null,
    targetNodeName: '',
    highRiskRole: '核心 DBA',
    lowRiskRole: '运维/开发组长',
    eligibleApprovers: () => []
  }
)

const resolvedAffectRows = computed(() => props.affectRows ?? 0)
const resolvedThreshold = computed(() => props.threshold || 1000)
const resolvedSpel = computed(() =>
  props.spelExpression ||
  (props.mode === 'detail' ? '#{affectRows > 1000 || hasDdl == true}' : '#{affectRows > 1000}')
)

const showGatewayStrip = computed(
  () => props.affectRows !== null && props.affectRows !== undefined || Boolean(props.targetNodeName)
)

const computedHighRisk = computed(() => {
  if (typeof props.isHighRisk === 'boolean') return props.isHighRisk
  return resolvedAffectRows.value > resolvedThreshold.value
})

const resolvedRouteLabel = computed(() => {
  if (props.targetNodeName) return props.targetNodeName
  return computedHighRisk.value
    ? `${props.highRiskRole || '核心 DBA'} 审核 (触发高危管控)`
    : `${props.lowRiskRole || '运维/开发组长'} 审核 (常规放行)`
})
</script>

<style scoped>
.ticket-risk-summary-strip {
  width: 100%;
}

.risk-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.55;
  margin-bottom: 10px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text-2);
}

.risk-banner.is-auto-exec {
  background: var(--c-success-soft);
  border-color: var(--c-success-border);
  color: var(--c-success-strong);
}

.risk-banner.is-high-risk {
  background: color-mix(in srgb, var(--c-danger-soft) 65%, var(--c-surface));
  border-color: var(--c-danger-border);
}

.risk-banner.is-normal-risk {
  background: color-mix(in srgb, var(--c-accent-soft) 50%, var(--c-surface));
  border-color: var(--c-accent-border);
}

.risk-banner-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  min-width: 240px;
}

.risk-icon-ok {
  color: var(--c-success);
  font-size: 16px;
  flex-shrink: 0;
}

.risk-icon-gw {
  color: var(--c-accent);
  font-size: 15px;
  flex-shrink: 0;
}

.risk-text code {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11.5px;
}

.text-danger {
  color: #dc2626;
}

.text-success {
  color: #16a34a;
}

.risk-banner-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.approver-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-3);
}

.approver-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

.approver-pill {
  font-weight: 600;
}
</style>
