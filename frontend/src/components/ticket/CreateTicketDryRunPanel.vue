<template>
  <div class="stream-section-card" id="form-item-dryrun">
    <div class="section-badge" style="display: flex; align-items: center; justify-content: space-between; width: 100%;">
      <div style="display: flex; align-items: center; gap: 6px;">
        <span class="badge-num">{{ stepIndex }}</span>
        <span class="badge-title">
          <span v-if="isDryRunEnforced" style="color: var(--c-danger); font-weight: bold; font-size: 16px; margin-right: 2px;">*</span>
          事务级预执行校验 (Dry-Run) 与 提交工单
        </span>
        <el-tag :type="isDryRunEnforced ? 'danger' : 'info'" size="small" :effect="isDryRunEnforced ? 'dark' : 'light'" style="font-weight: 600;">
          {{ isDryRunEnforced ? '策略要求必须校验' : '推荐执行校验' }}
        </el-tag>
      </div>
    </div>

    <div class="dry-run-action-bar" :style="isDryRunEnforced ? 'background: #fff1f2; border: 1px solid #fecdd3; border-radius: 8px; padding: 12px 16px;' : ''">
      <el-button
        :type="isDryRunEnforced ? 'danger' : 'warning'"
        :icon="VideoPlay"
        :loading="dryRunLoading"
        @click="emit('run-dry-run')"
      >
        在目标库【{{ dbName || '未选' }}】执行事务级预校验
      </el-button>
      <span class="dry-run-desc" :style="isDryRunEnforced ? 'color: #9f1239; font-weight: 500;' : ''">
        模拟执行比对每条 DML 实际影响行数，并在最后自动执行 <code>ROLLBACK</code> 回滚事务
        <b v-if="isDryRunEnforced">（系统当前已开启强制策略：提交工单前必须通过预执行校验！）</b>
        <span v-else>（当前资源组策略为推荐校验，允许跳过直接提单）</span>
      </span>
    </div>

    <div v-if="dryRunResult" class="dry-run-result-box">
      <slot name="risk-strip" />

      <el-table :data="dryRunResult.items" size="small" border stripe max-height="240px">
        <el-table-column prop="index" label="#" width="45" align="center" />
        <el-table-column prop="statementType" label="类型" width="95" align="center">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.statementType === '非SQL文本' || row.status === 'INVALID' ? 'danger' : (row.isDml ? 'primary' : 'info')"
            >
              {{ row.statementType }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="sqlSnippet" label="SQL 片段" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span :style="{ color: row.status === 'INVALID' ? '#dc2626' : 'inherit', fontWeight: row.status === 'INVALID' ? '600' : 'normal' }">
              {{ row.sqlSnippet }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="expectedRows" label="声明预期行数" width="105" align="center">
          <template #default="{ row }">
            <span v-if="row.expectedRows !== null" style="font-weight: bold; color: var(--c-accent);">
              {{ row.expectedRows }} 行
            </span>
            <span v-else style="color: var(--c-text-3);">未指定</span>
          </template>
        </el-table-column>
        <el-table-column prop="actualRows" label="预执行影响" width="105" align="center">
          <template #default="{ row }">
            <span :style="{ color: row.status === 'MISMATCHED' || row.status === 'INVALID' ? '#F56C6C' : '#67C23A', fontWeight: 'bold' }">
              {{ row.actualRows }} 行
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="比对结果" width="105" align="center">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.status === 'MATCHED' ? 'success' : (row.status === 'MISMATCHED' || row.status === 'INVALID' || row.status === 'ERROR' ? 'danger' : 'info')"
            >
              {{ row.status === 'MATCHED' ? '一致通过' : (row.status === 'MISMATCHED' ? '行数不符' : (row.status === 'INVALID' ? '非SQL文本' : row.status)) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时" width="70" align="center">
          <template #default="{ row }">{{ row.durationMs }}ms</template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 提交页并排展示“原 SQL / 改后 SQL”终审核验区 -->
    <div v-if="sqlText && sqlText.trim()" class="submit-diff-audit-box">
      <div class="diff-audit-head">
        <div class="diff-audit-title">
          <span>提交审核确认：原 SQL 与 改后目标执行 SQL 并排比对</span>
          <el-tag size="small" type="success" effect="plain">变更就绪</el-tag>
        </div>
        <div class="diff-audit-sub">
          提交前终审：核对原始脚本与安全规范化脚本的一致性
        </div>
      </div>
      <div class="submit-diff-grid">
        <div class="diff-col-left">
          <div class="diff-col-head">原输入 SQL (Original)</div>
          <div class="diff-col-code">{{ sqlText }}</div>
        </div>
        <div class="diff-col-right">
          <div class="diff-col-head is-safe">改后执行 SQL (Modified &amp; Safe)</div>
          <div class="diff-col-code is-safe">{{ standardizedSql }}</div>
        </div>
      </div>
    </div>

    <!-- 底部提交栏 -->
    <div class="submit-footer-bar">
      <div class="submit-ready-hint" :class="{ 'is-ready': missingRequiredSteps.length === 0 }">
        <el-icon><component :is="missingRequiredSteps.length === 0 ? Check : Warning" /></el-icon>
        <span v-if="missingRequiredSteps.length === 0">所有必填环节已就绪，可以提交</span>
        <span v-else>尚未完成：{{ missingRequiredSteps.join('、') }}</span>
      </div>
      <el-button @click="emit('reset-form')">重置表单</el-button>
      <el-button
        type="primary"
        size="large"
        :icon="Check"
        :loading="submitLoading"
        @click="emit('submit-ticket')"
      >
        {{ isTestAutoExecute ? '确认提交并自动执行 (测试环境)' : '确认提交工单' }}
      </el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { Check, VideoPlay, Warning } from '@element-plus/icons-vue'

defineProps<{
  stepIndex: number
  isDryRunEnforced: boolean
  dbName: string
  dryRunLoading: boolean
  dryRunResult: any
  sqlText: string
  standardizedSql: string
  missingRequiredSteps: string[]
  submitLoading: boolean
  isTestAutoExecute: boolean
}>()

const emit = defineEmits<{
  (e: 'run-dry-run'): void
  (e: 'reset-form'): void
  (e: 'submit-ticket'): void
}>()
</script>

<style scoped>
.dry-run-action-bar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.dry-run-desc { font-size: 12.5px; color: var(--c-text-3); }
.dry-run-result-box { margin-top: 12px; }
.submit-diff-audit-box { margin-top: 18px; border: 1px solid var(--c-border-strong); border-radius: 8px; overflow: hidden; background: var(--c-surface); }
.diff-audit-head { display: flex; justify-content: space-between; align-items: center; padding: 10px 14px; background: var(--c-muted-bg); border-bottom: 1px solid var(--c-border); flex-wrap: wrap; gap: 8px; }
.diff-audit-title { font-weight: 700; font-size: 13.5px; color: var(--c-text); display: flex; align-items: center; gap: 8px; }
.diff-audit-sub { font-size: 12px; color: var(--c-text-3); }
.submit-diff-grid { display: grid; grid-template-columns: 1fr 1fr; max-height: 220px; }
@media (max-width: 768px) { .submit-diff-grid { grid-template-columns: 1fr; } }
.diff-col-left { border-right: 1px solid var(--c-border-strong); display: flex; flex-direction: column; }
.diff-col-right { display: flex; flex-direction: column; }
.diff-col-head { padding: 6px 12px; background: var(--c-subtle); font-size: 12px; font-weight: 600; color: var(--c-text-2); border-bottom: 1px solid var(--c-border); }
.diff-col-head.is-safe { background: var(--c-success-soft); color: var(--c-success-strong); }
.diff-col-code { flex: 1; overflow: auto; padding: 10px; font-family: monospace; font-size: 12px; background: var(--c-muted-bg); white-space: pre-wrap; color: var(--c-text-2); }
.diff-col-code.is-safe { color: var(--c-success); font-weight: 500; }
.submit-footer-bar { display: flex; justify-content: flex-end; align-items: center; gap: 12px; margin-top: 18px; padding-top: 14px; border-top: 1px solid var(--c-border); flex-wrap: wrap; }
.submit-ready-hint { margin-right: auto; display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--c-warning); font-weight: 600; }
.submit-ready-hint.is-ready { color: var(--c-success); }
</style>
