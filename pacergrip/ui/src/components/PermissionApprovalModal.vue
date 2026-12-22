<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useApprovalStore } from '../stores/approvalStore';

const approval = useApprovalStore();
const dialogRef = ref<HTMLDialogElement | null>(null);
const rejectBtnRef = ref<HTMLButtonElement | null>(null);

const req = computed(() => approval.activeRequest.value);

const envTone = computed(() => {
  const e = (req.value?.env || '').toUpperCase();
  if (e === 'PROD') return 'prod';
  if (e === 'TEST' || e === 'UAT' || e === 'SIT') return 'test';
  return 'dev';
});

const categoryLabel = computed(() => {
  switch (req.value?.actionCategory) {
    case 'ReadSchema':
      return '只读查询 (ReadSchema)';
    case 'WriteDml':
      return '数据写入 (WriteDml)';
    case 'DdlAlter':
      return '结构变更 (DdlAlter)';
    case 'DangerousAdminBulk':
      return '高危管理/批量 (DangerousAdminBulk)';
    default:
      return req.value?.actionCategory || '';
  }
});

watch(
  req,
  (next) => {
    const dlg = dialogRef.value;
    if (!dlg) return;
    if (next) {
      if (!dlg.open) {
        dlg.showModal();
        rejectBtnRef.value?.focus();
      }
    } else if (dlg.open) {
      dlg.close();
    }
  },
  { flush: 'post' },
);

onMounted(() => {
  void approval.initApprovalListener();
});

onBeforeUnmount(() => {
  approval.disposeApprovalListener();
});

function handleCancel(ev: Event) {
  // Pressing Esc safely rejects the pending operation rather than leaving the backend hanging.
  ev.preventDefault();
  void approval.decideActive(false);
}
</script>

<template>
  <dialog
    ref="dialogRef"
    class="permission-approval-dialog"
    closedby="none"
    aria-labelledby="perm-approval-title"
    @cancel="handleCancel"
  >
    <template v-if="req">
      <div class="pam-ribbon" :class="envTone">
        <span class="pam-env-pill">{{ req.env }}</span>
        <span class="pam-conn-name">{{ req.connectionName }} ({{ req.dialect }})</span>
        <span class="pam-timer">剩余 {{ req.remainingSec }}s 自动拒绝</span>
      </div>

      <div class="pam-header">
        <h1 id="perm-approval-title" class="pam-title">数据库操作审批确认</h1>
        <div class="pam-badges">
          <span class="pam-caller-badge" :class="req.callerType === 'McpAgent' ? 'agent' : 'user'">
            {{ req.callerType === 'McpAgent' ? 'AI Agent 调用' : '桌面用户调用' }}
          </span>
          <span class="pam-cat-badge">{{ categoryLabel }}</span>
          <span v-if="approval.pendingCount.value > 1" class="pam-queue-badge">
            队列共 {{ approval.pendingCount.value }} 项
          </span>
        </div>
      </div>

      <div class="pam-body">
        <div class="pam-reason">
          <strong>策略命中原因：</strong>{{ req.reason }}
        </div>
        <div v-if="req.estimatedRows !== null && req.estimatedRows !== undefined" class="pam-est">
          预估影响行数：<strong>{{ req.estimatedRows }}</strong>
        </div>
        <div class="pam-sql-wrap">
          <div class="pam-sql-label">脱敏后 SQL（已过滤凭据与敏感字面量）</div>
          <pre class="pam-sql">{{ req.sqlRedacted }}</pre>
        </div>
        <div v-if="approval.state.errorMsg" class="pam-err">{{ approval.state.errorMsg }}</div>
      </div>

      <div class="pam-footer">
        <button
          ref="rejectBtnRef"
          type="button"
          class="pam-btn reject"
          autofocus
          :disabled="approval.state.submitting"
          @click="approval.decideActive(false)"
        >
          拒绝执行
        </button>
        <button
          type="button"
          class="pam-btn approve"
          :disabled="approval.state.submitting"
          @click="approval.decideActive(true)"
        >
          仅本次放行
        </button>
      </div>
    </template>
  </dialog>
</template>

<style scoped>
.permission-approval-dialog {
  width: min(640px, 92vw);
  padding: 0;
  border: 1px solid var(--border-strong);
  border-radius: 14px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  box-shadow: var(--shadow-sheet);
  overflow: hidden;
}

.permission-approval-dialog[open] {
  display: flex;
  flex-direction: column;
}

.permission-approval-dialog:modal {
  overscroll-behavior: contain;
}

.permission-approval-dialog::backdrop {
  background: rgba(15, 23, 42, 0.56);
  backdrop-filter: blur(4px);
  overflow: hidden;
  overscroll-behavior: contain;
}

.pam-ribbon {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 16px;
  font-size: 12px;
  font-weight: 600;
}

.pam-ribbon.prod {
  background: var(--prod-bg);
  color: var(--prod);
}

.pam-ribbon.test {
  background: var(--test-bg);
  color: var(--test);
}

.pam-ribbon.dev {
  background: var(--dev-bg);
  color: var(--dev);
}

.pam-env-pill {
  padding: 2px 8px;
  border-radius: 999px;
  background: currentColor;
  color: #ffffff;
  font-size: 11px;
}

.pam-ribbon.prod .pam-env-pill {
  background: var(--prod);
}

.pam-ribbon.test .pam-env-pill {
  background: var(--test);
}

.pam-ribbon.dev .pam-env-pill {
  background: var(--dev);
}

.pam-conn-name {
  flex: 1;
}

.pam-timer {
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.pam-header {
  padding: 14px 16px 10px;
  border-bottom: 1px solid var(--border-subtle);
}

.pam-title {
  margin: 0 0 8px;
  font-size: 16px;
  font-weight: 700;
}

.pam-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.pam-caller-badge,
.pam-cat-badge,
.pam-queue-badge {
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 6px;
  font-weight: 600;
}

.pam-caller-badge.agent {
  background: var(--accent-soft);
  color: var(--accent);
}

.pam-caller-badge.user {
  background: var(--bg-control);
  color: var(--text-primary);
}

.pam-cat-badge {
  background: var(--test-bg);
  color: var(--test);
}

.pam-queue-badge {
  background: var(--bg-control);
  color: var(--text-secondary);
}

.pam-body {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.pam-reason {
  font-size: 13px;
  line-height: 1.5;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-control);
}

.pam-est {
  font-size: 12.5px;
  color: var(--text-secondary);
}

.pam-sql-wrap {
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
}

.pam-sql-label {
  padding: 5px 10px;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border-subtle);
}

.pam-sql {
  margin: 0;
  padding: 10px;
  max-height: 220px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  background: var(--bg-editor);
  white-space: pre-wrap;
  word-break: break-word;
}

.pam-err {
  font-size: 12px;
  color: var(--stop-red);
}

.pam-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 16px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
}

.pam-btn {
  border: 1px solid var(--border);
  border-radius: 8px;
  font-size: 13px;
  font-weight: 600;
  padding: 7px 16px;
  cursor: pointer;
}

.pam-btn.reject {
  background: var(--bg-elevated);
  color: var(--text-primary);
}

.pam-btn.reject:hover:not(:disabled) {
  background: var(--bg-hover);
}

.pam-btn.approve {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.pam-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
</style>
