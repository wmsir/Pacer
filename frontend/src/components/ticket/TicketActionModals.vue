<template>
  <!-- 1. 重新调整定时计划执行时间 Dialog -->
  <el-dialog
    :model-value="rescheduleDialogVisible"
    title="调整定时计划执行时间"
    width="580px"
    destroy-on-close
    class="reschedule-modal-dialog"
    @update:model-value="(v: boolean) => emit('update:rescheduleDialogVisible', v)"
  >
    <div class="reschedule-modal-body">
      <div class="reschedule-tip-banner">
        <el-icon><Clock /></el-icon>
        <div>
          <div style="font-weight: 600; color: var(--c-text);">当前计划执行时间</div>
          <div style="font-size: 13px; color: var(--c-text-3); font-family: monospace; margin-top: 2px;">
            {{ currentExecutionWindow || '未指定时间' }}
          </div>
        </div>
      </div>

      <div class="quick-preset-section">
        <div class="quick-preset-title">快捷预设业务低峰时段：</div>
        <div class="quick-chips-grid">
          <el-button
            v-for="chip in quickTimePresets"
            :key="chip.label"
            size="small"
            plain
            class="quick-time-chip"
            @click="emit('apply-quick-time', chip.value)"
          >
            {{ chip.label }}
          </el-button>
        </div>
      </div>

      <el-form label-position="top" style="margin-top: 18px;">
        <el-form-item label="重新指定计划执行时间 (精确到秒)" required>
          <el-date-picker
            v-model="rescheduleForm.scheduledTime"
            type="datetime"
            placeholder="请选择新的定时执行时间"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DD HH:mm:ss"
            :disabled-date="disablePastDate"
            style="width: 100%;"
            size="large"
          />
          <div v-if="timeRemainingHint" class="time-remaining-badge">
            <span>{{ timeRemainingHint }}</span>
          </div>
        </el-form-item>

        <el-form-item label="调整原因 / 说明 (选填)">
          <el-input
            v-model="rescheduleForm.comment"
            type="textarea"
            :rows="2"
            placeholder="例如：避开核心业务计费高峰期，顺延至明日清晨执行..."
            maxlength="200"
            show-word-limit
          />
        </el-form-item>
      </el-form>
    </div>

    <template #footer>
      <div style="display: flex; justify-content: flex-end; gap: 10px;">
        <el-button @click="emit('update:rescheduleDialogVisible', false)">取消</el-button>
        <el-button
          type="primary"
          :icon="Check"
          :loading="rescheduleSubmitting"
          @click="emit('submit-reschedule')"
        >
          保存并更新执行计划
        </el-button>
      </div>
    </template>
  </el-dialog>

  <!-- 2. 全屏查看提交的原始完整 SQL 脚本弹窗 -->
  <el-dialog
    :model-value="sqlViewerVisible"
    fullscreen
    :show-close="true"
    append-to-body
    class="full-sql-viewer-dialog"
    @update:model-value="(v: boolean) => emit('update:sqlViewerVisible', v)"
  >
    <template #header>
      <div class="sql-viewer-header-wrap">
        <div class="sql-viewer-header-left">
          <span class="dialog-title-text">
            工单 #{{ ticketId || '' }} 提交的完整 SQL 脚本详情
          </span>
          <el-tag size="small" type="primary" effect="plain" style="font-family: monospace; font-weight: 600;">
            {{ sqlStatementCount }} 条语句 · {{ sqlLineCount }} 行
          </el-tag>
          <el-tag v-if="dbName" size="small" type="success" effect="plain" style="font-weight: 600;">
            目标数据库: {{ dbName }}
          </el-tag>
        </div>
        <div class="sql-viewer-header-right">
          <el-button size="small" :icon="CopyDocument" @click="emit('copy-all-sql')">复制全部 SQL</el-button>
          <el-button size="small" type="success" :icon="Download" @click="emit('download-sql')">下载 SQL (.sql)</el-button>
        </div>
      </div>
    </template>

    <div class="fullscreen-sql-content-body">
      <div class="sql-viewer-stats-bar">
        <span>脚本大小: {{ sqlText.length }} 字符</span>
        <span>提交时间: {{ createTime || '-' }}</span>
        <span>申请人: {{ applicantLabel }}</span>
        <span>变更类型: {{ ticketTypeLabel }}</span>
        <span>业务资源组: {{ resourceGroupLabel }}</span>
      </div>

      <MonacoSqlEditor
        v-if="sqlViewerVisible"
        :model-value="sqlText"
        :read-only="true"
        height="calc(100vh - 150px)"
        :instance-id="instanceId"
        :db-name="dbName"
        :enable-insert-hints="true"
      />
    </div>
  </el-dialog>

  <!-- 3. 审批加急催办弹窗 -->
  <el-dialog
    :model-value="urgeDialogVisible"
    title="审批加急催办 (企业微信 / 钉钉多渠道触达)"
    width="520px"
    append-to-body
    destroy-on-close
    @update:model-value="(v: boolean) => emit('update:urgeDialogVisible', v)"
  >
    <div class="urge-dialog-body">
      <el-alert
        type="warning"
        show-icon
        :closable="false"
        title="系统将向当前节点所有候选审批人员发送即时工作通知，提醒尽快审阅与执行。"
        style="margin-bottom: 16px;"
      />
      <el-form label-position="top">
        <el-form-item label="当前待审批节点">
          <el-input :model-value="activeUrgeNode?.nodeName || '审批节点'" disabled />
        </el-form-item>
        <el-form-item label="接收催办通知的候选审批人">
          <div style="display: flex; flex-wrap: wrap; gap: 6px; width: 100%;">
            <el-tag
              v-for="app in (activeUrgeNode?.eligibleApprovers || [])"
              :key="app"
              type="success"
              effect="dark"
            >
              <el-icon style="margin-right: 2px;"><User /></el-icon>{{ app }}
            </el-tag>
          </div>
        </el-form-item>
        <el-form-item label="即时触达渠道">
          <div style="display: flex; gap: 8px; flex-wrap: wrap;">
            <el-tag type="success">企业微信应用工作消息</el-tag>
            <el-tag type="primary">阿里钉钉群/工作通知</el-tag>
            <el-tag type="success">字节飞书 / Lark 交互卡片</el-tag>
            <el-tag type="warning">站内待办审批提醒</el-tag>
          </div>
        </el-form-item>
        <el-form-item label="催办留言说明 (可选)">
          <el-input
            :model-value="urgeReason"
            type="textarea"
            :rows="3"
            placeholder="请输入加急原因（例如：生产发布在即，核心业务依赖该 SQL 变更，请组长与 DBA 尽快审阅...）"
            maxlength="200"
            show-word-limit
            @update:model-value="(v: string) => emit('update:urgeReason', v)"
          />
        </el-form-item>
      </el-form>
    </div>
    <template #footer>
      <div style="display: flex; justify-content: flex-end; gap: 10px;">
        <el-button @click="emit('update:urgeDialogVisible', false)">取消</el-button>
        <el-button type="warning" :loading="urgeLoading" :icon="Bell" @click="emit('confirm-urge')">
          立即发送催办通知
        </el-button>
      </div>
    </template>
  </el-dialog>

  <!-- 4. 主动终止工单弹窗 -->
  <el-dialog
    :model-value="terminateDialogVisible"
    title="主动终止工单流程"
    width="500px"
    append-to-body
    destroy-on-close
    @update:model-value="(v: boolean) => emit('update:terminateDialogVisible', v)"
  >
    <div>
      <el-alert
        type="error"
        show-icon
        :closable="false"
        title="终止工单后，当前工单的审批流将立即作废并停止后续流式/线下执行！所有人均可根据业务需要随时终止工单。"
        style="margin-bottom: 16px;"
      />
      <el-form label-position="top">
        <el-form-item label="终止原因说明" required>
          <el-input
            :model-value="terminateReason"
            type="textarea"
            :rows="3"
            placeholder="请输入终止原因（例如：业务需求调整不再需要变更、发现 SQL 逻辑有误需作废、重复提交等...）"
            maxlength="200"
            show-word-limit
            @update:model-value="(v: string) => emit('update:terminateReason', v)"
          />
        </el-form-item>
      </el-form>
    </div>
    <template #footer>
      <div style="display: flex; justify-content: flex-end; gap: 10px;">
        <el-button @click="emit('update:terminateDialogVisible', false)">取消</el-button>
        <el-button type="danger" :loading="terminateLoading" @click="emit('confirm-terminate')">
          确认终止工单
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { Bell, Check, Clock, CopyDocument, Download, User } from '@element-plus/icons-vue'
import MonacoSqlEditor from '../MonacoSqlEditor.vue'

defineProps<{
  rescheduleDialogVisible: boolean
  rescheduleForm: { scheduledTime: string; comment: string }
  rescheduleSubmitting: boolean
  currentExecutionWindow: string
  quickTimePresets: Array<{ label: string; value: string }>
  timeRemainingHint: string
  disablePastDate: (d: Date) => boolean
  sqlViewerVisible: boolean
  ticketId?: number | string
  instanceId?: number | string
  dbName?: string
  sqlText: string
  sqlStatementCount: number
  sqlLineCount: number
  createTime?: string
  applicantLabel: string
  ticketTypeLabel: string
  resourceGroupLabel: string
  urgeDialogVisible: boolean
  activeUrgeNode: any
  urgeReason: string
  urgeLoading: boolean
  terminateDialogVisible: boolean
  terminateReason: string
  terminateLoading: boolean
}>()

const emit = defineEmits<{
  (e: 'update:rescheduleDialogVisible', v: boolean): void
  (e: 'apply-quick-time', val: string): void
  (e: 'submit-reschedule'): void
  (e: 'update:sqlViewerVisible', v: boolean): void
  (e: 'copy-all-sql'): void
  (e: 'download-sql'): void
  (e: 'update:urgeDialogVisible', v: boolean): void
  (e: 'update:urgeReason', v: string): void
  (e: 'confirm-urge'): void
  (e: 'update:terminateDialogVisible', v: boolean): void
  (e: 'update:terminateReason', v: string): void
  (e: 'confirm-terminate'): void
}>()
</script>

<style scoped>
.reschedule-tip-banner { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border-radius: 8px; background: var(--c-muted-bg); border: 1px solid var(--c-border); margin-bottom: 14px; }
.quick-preset-title { font-size: 12.5px; font-weight: 600; color: var(--c-text-2); margin-bottom: 8px; }
.quick-chips-grid { display: flex; flex-wrap: wrap; gap: 8px; }
.time-remaining-badge { margin-top: 6px; font-size: 12px; color: var(--c-accent); font-weight: 600; }
.sql-viewer-header-wrap { display: flex; justify-content: space-between; align-items: center; width: 100%; padding-right: 28px; flex-wrap: wrap; gap: 10px; }
.sql-viewer-header-left, .sql-viewer-header-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.dialog-title-text { font-size: 15px; font-weight: 700; color: var(--c-text); }
.sql-viewer-stats-bar { display: flex; flex-wrap: wrap; gap: 16px; font-size: 12px; color: var(--c-text-3); padding: 8px 12px; margin-bottom: 10px; background: var(--c-muted-bg); border-radius: 6px; border: 1px solid var(--c-border); }
</style>
