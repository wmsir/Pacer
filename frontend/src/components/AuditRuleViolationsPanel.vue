<template>
  <div v-if="report" class="audit-rule-report-panel">
    <div class="report-summary-bar" :class="report.passed ? 'is-passed' : 'is-blocked'">
      <div class="summary-left">
        <el-tag :type="report.passed ? 'success' : 'danger'" effect="dark" size="default">
          {{ report.passed ? '规则库预检通过' : `规则库拦截 (${report.blockCount} 项阻断)` }}
        </el-tag>
        <span class="summary-meta">
          共检测 <b>{{ report.totalStatements }}</b> 条语句 · 已启用 <b>{{ report.evaluatedRules }}</b> 条规则
        </span>
      </div>
      <div class="summary-counts">
        <el-tag v-if="report.blockCount > 0" type="danger" effect="plain" size="small">阻断 {{ report.blockCount }}</el-tag>
        <el-tag v-if="report.warnCount > 0" type="warning" effect="plain" size="small">告警 {{ report.warnCount }}</el-tag>
        <el-tag v-if="report.infoCount > 0" type="info" effect="plain" size="small">建议 {{ report.infoCount }}</el-tag>
        <el-tag v-if="report.violations.length === 0" type="success" effect="plain" size="small">零违规项</el-tag>
      </div>
    </div>

    <el-table
      v-if="report.violations && report.violations.length > 0"
      :data="report.violations"
      size="small"
      border
      stripe
      style="width: 100%; margin-top: 10px;"
    >
      <el-table-column prop="statementIndex" label="语句 #" width="70" align="center" />
      <el-table-column prop="severity" label="级别" width="84" align="center">
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="row.severity === 'BLOCK' ? 'danger' : (row.severity === 'WARN' ? 'warning' : 'info')"
            effect="dark"
          >
            {{ row.severity === 'BLOCK' ? '阻断' : (row.severity === 'WARN' ? '告警' : '建议') }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="规则名称" min-width="190">
        <template #default="{ row }">
          <div style="font-weight: 600; color: var(--c-text);">{{ row.ruleName }}</div>
          <code style="font-size: 11px; color: var(--c-text-3);">{{ row.ruleCode }}</code>
        </template>
      </el-table-column>
      <el-table-column prop="message" label="问题描述" min-width="240" />
      <el-table-column prop="fixSuggestion" label="修改建议" min-width="220">
        <template #default="{ row }">
          <span style="color: var(--c-accent); font-size: 12px;">{{ row.fixSuggestion || '-' }}</span>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
export interface AuditRuleViolation {
  ruleCode: string
  ruleName: string
  category: string
  severity: 'BLOCK' | 'WARN' | 'INFO' | string
  statementIndex: number
  sqlSnippet: string
  message: string
  fixSuggestion: string
}

export interface AuditRuleReport {
  passed: boolean
  totalStatements: number
  evaluatedRules: number
  blockCount: number
  warnCount: number
  infoCount: number
  violations: AuditRuleViolation[]
}

defineProps<{
  report: AuditRuleReport | null
}>()
</script>

<style scoped>
.audit-rule-report-panel {
  margin-top: 12px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-surface);
}
.report-summary-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.summary-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.summary-meta {
  font-size: 13px;
  color: var(--c-text-2);
}
.summary-counts {
  display: flex;
  align-items: center;
  gap: 6px;
}
</style>
