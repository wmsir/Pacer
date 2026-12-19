<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  getPacerManagedInfo,
  pacerAuditCheck,
  pacerDryRun,
  pacerPreviewWorkflow,
  pacerSubmitTicket,
  parsePacerError,
  type ConnectionProfile,
  type DatabaseMeta,
  type PacerDryRunResultDto,
  type PacerSqlTicketDto,
} from '../api/ipc';

export interface PacerTicketDraftContext {
  profileId?: string;
  instanceId?: number;
  dbName?: string;
  sqlText: string;
  rollbackSqlText?: string;
  reason?: string;
  ticketType?: 'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE';
  interceptNotice?: string;
}

const props = defineProps<{
  visible: boolean;
  draft: PacerTicketDraftContext | null;
  managedConnections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'submitted', ticket: PacerSqlTicketDto): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const selectedProfileId = ref('');
const dbName = ref('');
const ticketType = ref<'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE'>('DML_CHANGE');
const reason = ref('');
const sqlText = ref('');
const rollbackSqlText = ref('');
const expectedRows = ref<number | undefined>(undefined);
const showRollback = ref(false);

const checking = ref(false);
const submitting = ref(false);
const errorMsg = ref('');

interface AuditViolationView {
  level: string;
  ruleName: string;
  message: string;
}

const auditViolations = ref<AuditViolationView[]>([]);
const auditChecked = ref(false);
const dryRunResult = ref<PacerDryRunResultDto | null>(null);
const workflowPreview = ref<Record<string, unknown> | null>(null);

const selectedProfile = computed(
  () => props.managedConnections.find((p) => p.id === selectedProfileId.value) ?? null,
);

const selectedInstanceId = computed(() => {
  const info = getPacerManagedInfo(selectedProfile.value);
  return info?.instanceId ?? props.draft?.instanceId ?? null;
});

const availableDbs = computed(() => {
  if (!selectedProfileId.value) return [];
  return props.databasesByProfile[selectedProfileId.value] ?? [];
});

const blockingViolations = computed(() =>
  auditViolations.value.filter((v) => {
    const l = v.level.toUpperCase();
    return l === 'ERROR' || l === 'CRITICAL' || l === 'BLOCK';
  }),
);

const previewStages = computed(() => {
  const wp = workflowPreview.value;
  if (!wp) return [] as Array<{ name: string; role: string }>;
  const raw = (wp.stages ?? wp.nodes ?? wp.approvalNodes ?? []) as Array<Record<string, unknown>>;
  if (!Array.isArray(raw)) return [];
  return raw.map((s, idx) => ({
    name: String(s.nodeName ?? s.stageName ?? s.name ?? `审批节点 #${idx + 1}`),
    role: String(s.approverRole ?? s.role ?? s.assigneeRole ?? ''),
  }));
});

function inferTicketType(sql: string): 'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE' {
  const upper = sql.trim().toUpperCase();
  if (/^\s*(CREATE|ALTER|DROP|TRUNCATE|RENAME)\b/.test(upper)) return 'DDL_CHANGE';
  if (/^\s*(INSERT|UPDATE|DELETE|REPLACE|MERGE)\b/.test(upper)) return 'DML_CHANGE';
  return 'SQL_AUDIT';
}

function engineString(profile: ConnectionProfile | null): string | null {
  if (!profile) return null;
  if (typeof profile.dbType === 'string') return profile.dbType;
  return Object.values(profile.dbType)[0] ?? null;
}

watch(
  () => [props.visible, props.draft] as const,
  ([vis, d]) => {
    if (!vis) return;
    errorMsg.value = '';
    auditChecked.value = false;
    auditViolations.value = [];
    dryRunResult.value = null;
    workflowPreview.value = null;

    let targetProfileId = d?.profileId || '';
    if (!targetProfileId && d?.instanceId) {
      const match = props.managedConnections.find(
        (p) => getPacerManagedInfo(p)?.instanceId === d.instanceId,
      );
      if (match) targetProfileId = match.id;
    }
    if (!targetProfileId && props.managedConnections.length > 0) {
      targetProfileId = props.managedConnections[0].id;
    }
    selectedProfileId.value = targetProfileId;
    dbName.value = d?.dbName || '';
    sqlText.value = d?.sqlText || '';
    rollbackSqlText.value = d?.rollbackSqlText || '';
    showRollback.value = Boolean(d?.rollbackSqlText?.trim());
    reason.value = d?.reason || '';
    ticketType.value = d?.ticketType || inferTicketType(sqlText.value);
    expectedRows.value = undefined;

    if (selectedInstanceId.value && sqlText.value.trim()) {
      void runPreflightChecks();
    }
  },
  { immediate: true },
);

async function runPreflightChecks() {
  const instId = selectedInstanceId.value;
  const sql = sqlText.value.trim();
  if (!instId) {
    errorMsg.value = '请先选择 Pacer 托管目标实例';
    return;
  }
  if (!sql) {
    errorMsg.value = '请输入需要变更的 SQL 脚本';
    return;
  }

  checking.value = true;
  errorMsg.value = '';
  try {
    const [auditRes, dryRes, wfRes] = await Promise.allSettled([
      pacerAuditCheck(sql, engineString(selectedProfile.value), selectedProfile.value?.env ?? null),
      pacerDryRun(instId, dbName.value.trim() || null, sql),
      pacerPreviewWorkflow(instId, {
        ticketType: ticketType.value,
        expectedRows: expectedRows.value ?? null,
        sqlSnippet: sql.slice(0, 600),
      }),
    ]);

    if (auditRes.status === 'fulfilled') {
      auditChecked.value = true;
      const data = auditRes.value;
      const rawList = (data.violations ?? data.results ?? data.items ?? (Array.isArray(data) ? data : [])) as Array<
        Record<string, unknown>
      >;
      auditViolations.value = Array.isArray(rawList)
        ? rawList.map((v) => ({
            level: String(v.level ?? v.severity ?? 'WARN'),
            ruleName: String(v.ruleName ?? v.ruleCode ?? v.code ?? '审核规则'),
            message: String(v.message ?? v.description ?? v.suggestion ?? ''),
          }))
        : [];
    }

    if (dryRes.status === 'fulfilled') {
      dryRunResult.value = dryRes.value;
      if (
        expectedRows.value === undefined &&
        Number.isFinite(dryRes.value.totalActualRows) &&
        dryRes.value.totalActualRows >= 0
      ) {
        expectedRows.value = dryRes.value.totalActualRows;
      }
    }

    if (wfRes.status === 'fulfilled') {
      workflowPreview.value = wfRes.value;
    }
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    checking.value = false;
  }
}

async function handleSubmit() {
  const instId = selectedInstanceId.value;
  const sql = sqlText.value.trim();
  const rsn = reason.value.trim();
  if (!instId) {
    errorMsg.value = '请选择 Pacer 托管目标实例';
    return;
  }
  if (!sql) {
    errorMsg.value = '变更 SQL 不能为空';
    return;
  }
  if (!rsn) {
    errorMsg.value = '请填写变更说明 / 业务原因，方便审批人快速确认';
    return;
  }

  submitting.value = true;
  errorMsg.value = '';
  try {
    const ticket = await pacerSubmitTicket({
      instanceId: instId,
      dbName: dbName.value.trim() || null,
      ticketType: ticketType.value,
      reason: rsn,
      sqlText: sql,
      expectedRows: expectedRows.value ?? null,
      rollbackSqlText: rollbackSqlText.value.trim() || null,
    });
    emit('notify', `工单已提交（#${ticket.businessKey || ticket.id}），正在打开流程进度视图`, 'info');
    emit('submitted', ticket);
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card pacer-ticket-modal">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 8px; font-weight: 600">
          <span>提交 Pacer SQL 变更审批工单</span>
          <span
            v-if="selectedProfile"
            class="pill"
            :class="selectedProfile.env === 'PROD' ? 'pill-prod' : selectedProfile.env === 'TEST' ? 'pill-test' : 'pill-dev'"
          >
            {{ selectedProfile.env }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <div class="modal-body pacer-ticket-body">
        <div v-if="draft?.interceptNotice" class="pacer-banner tone-info">
          <strong>治理安全拦截：</strong>{{ draft.interceptNotice }}
        </div>
        <div v-if="errorMsg" class="pacer-banner tone-error">
          {{ errorMsg }}
        </div>

        <!-- Target Selector Row -->
        <div class="pacer-ticket-grid-3">
          <div>
            <label class="form-label">目标托管实例</label>
            <select v-model="selectedProfileId" class="field">
              <option value="">请选择托管实例...</option>
              <option v-for="p in managedConnections" :key="p.id" :value="p.id">
                {{ p.name }} [{{ p.env }}]
              </option>
            </select>
          </div>
          <div>
            <label class="form-label">目标数据库 / Schema</label>
            <input
              v-model="dbName"
              class="field"
              list="pacer-ticket-db-list"
              placeholder="例如 order_db"
            />
            <datalist id="pacer-ticket-db-list">
              <option v-for="d in availableDbs" :key="d.name" :value="d.name" />
            </datalist>
          </div>
          <div>
            <label class="form-label">工单类型</label>
            <select v-model="ticketType" class="field">
              <option value="DML_CHANGE">DML 数据变更</option>
              <option value="DDL_CHANGE">DDL 结构变更</option>
              <option value="SQL_AUDIT">SQL 审核发布</option>
            </select>
          </div>
        </div>

        <!-- Reason + Expected Rows -->
        <div class="pacer-ticket-grid-reason">
          <div style="flex: 1">
            <label class="form-label">变更原因 / 业务背景 <span style="color: var(--prod)">*</span></label>
            <input
              v-model="reason"
              class="field"
              placeholder="例如：修复订单 #20261219 异常状态，影响 3 条记录"
            />
          </div>
          <div style="width: 140px">
            <label class="form-label">预计影响行数</label>
            <input
              v-model.number="expectedRows"
              type="number"
              min="0"
              class="field"
              placeholder="预检自动填充"
            />
          </div>
        </div>

        <!-- SQL Textarea -->
        <div>
          <div class="pacer-label-row">
            <label class="form-label" style="margin: 0">变更 SQL 脚本 <span style="color: var(--prod)">*</span></label>
            <div style="display: flex; gap: 8px; align-items: center">
              <button class="cell-inline-btn" @click="showRollback = !showRollback">
                {{ showRollback ? '收起回滚 SQL' : '+ 附加回滚 SQL' }}
              </button>
              <button class="btn btn-sm" :disabled="checking" @click="runPreflightChecks">
                {{ checking ? '安全预检中...' : '合规审查 + 预执行 + 审批流预览' }}
              </button>
            </div>
          </div>
          <textarea
            v-model="sqlText"
            class="field pacer-sql-area"
            rows="6"
            placeholder="输入待审批执行的 DML / DDL SQL 语句..."
          />
        </div>

        <div v-if="showRollback">
          <label class="form-label">回滚方案 SQL（可选，建议生产高危变更提供）</label>
          <textarea
            v-model="rollbackSqlText"
            class="field pacer-sql-area"
            rows="3"
            placeholder="输入回滚 SQL 以便异常时一键恢复..."
          />
        </div>

        <!-- Preflight Results Panel -->
        <div v-if="checking || auditChecked || dryRunResult || workflowPreview" class="pacer-preflight-card">
          <div class="pacer-preflight-head">
            <strong>提交前安全预检报告</strong>
            <span v-if="checking" class="pill pill-test">正在执行规则审计与预演...</span>
            <span v-else-if="blockingViolations.length > 0" class="pill pill-prod">
              发现 {{ blockingViolations.length }} 项阻断级违规
            </span>
            <span v-else-if="dryRunResult?.passed" class="pill pill-dev">
              预检通过 · 预计影响 {{ dryRunResult.totalActualRows }} 行
            </span>
            <span v-else class="pill pill-neutral">预检完成</span>
          </div>

          <!-- Workflow Routing Preview -->
          <div v-if="workflowPreview" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <span>匹配审批流程：<strong>{{ workflowPreview.templateName || workflowPreview.workflowTemplateName || '默认审批流' }}</strong></span>
              <span v-if="workflowPreview.matchedRule || workflowPreview.routeReason" class="pill pill-neutral">
                {{ workflowPreview.matchedRule || workflowPreview.routeReason }}
              </span>
            </div>
            <div v-if="previewStages.length > 0" class="pacer-mini-stepper">
              <span class="pacer-mini-step done">提交申请</span>
              <template v-for="(st, i) in previewStages" :key="i">
                <span class="pacer-mini-arrow">→</span>
                <span class="pacer-mini-step">
                  {{ st.name }}<template v-if="st.role"> ({{ st.role }})</template>
                </span>
              </template>
              <span class="pacer-mini-arrow">→</span>
              <span class="pacer-mini-step">执行归档</span>
            </div>
          </div>

          <!-- Audit Violations -->
          <div v-if="auditViolations.length > 0" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <strong>SQL 规则审计 ({{ auditViolations.length }})</strong>
            </div>
            <div class="pacer-violation-list">
              <div
                v-for="(v, idx) in auditViolations"
                :key="idx"
                class="pacer-violation-row"
              >
                <span
                  class="pill"
                  :class="v.level.toUpperCase() === 'ERROR' || v.level.toUpperCase() === 'CRITICAL' ? 'pill-prod' : 'pill-test'"
                >
                  {{ v.level }}
                </span>
                <strong>{{ v.ruleName }}</strong>
                <span style="color: var(--text-secondary)">{{ v.message }}</span>
              </div>
            </div>
          </div>

          <!-- Dry-Run Summary -->
          <div v-if="dryRunResult" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <strong>Dry-Run 影响行数预演</strong>
              <span style="font-size: 11.5px; color: var(--text-secondary)">
                {{ dryRunResult.summaryMessage || `共 ${dryRunResult.totalStatements} 条语句，预估影响 ${dryRunResult.totalActualRows} 行` }}
              </span>
            </div>
            <div v-if="dryRunResult.items.length > 0" class="pacer-dryrun-table-wrap">
              <table class="designer-table">
                <thead>
                  <tr>
                    <th style="width: 38px">#</th>
                    <th style="width: 78px">类型</th>
                    <th>语句摘要</th>
                    <th style="width: 82px; text-align: right">预估影响</th>
                    <th style="width: 74px">结果</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="it in dryRunResult.items" :key="it.index">
                    <td>{{ it.index }}</td>
                    <td>{{ it.statementType || (it.dml ? 'DML' : 'SQL') }}</td>
                    <td style="font-family: var(--font-mono); font-size: 11px; max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap" :title="it.sqlSnippet || ''">
                      {{ it.sqlSnippet || '-' }}
                    </td>
                    <td style="text-align: right; font-variant-numeric: tabular-nums">
                      {{ it.actualRows ?? it.expectedRows ?? '-' }}
                    </td>
                    <td>
                      <span class="pill" :class="it.status === 'FAILED' || it.status === 'ERROR' ? 'pill-prod' : 'pill-dev'">
                        {{ it.status || 'PASS' }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
      </div>

      <div class="modal-footer">
        <span style="margin-right: auto; font-size: 11.5px; color: var(--text-muted)">
          提交后可在「流程进度中心」实时追踪审批节点与逐句执行状态
        </span>
        <button class="btn" @click="emit('close')">取消</button>
        <button
          class="btn btn-primary"
          :disabled="submitting || !selectedInstanceId || !sqlText.trim() || !reason.trim()"
          @click="handleSubmit"
        >
          {{ submitting ? '提交中...' : '确认提交审批工单' }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pacer-ticket-modal {
  width: min(820px, 95vw);
  max-height: 90vh;
  display: flex;
  flex-direction: column;
}
.pacer-ticket-body {
  display: flex;
  flex-direction: column;
  gap: 11px;
  overflow-y: auto;
  padding: 14px 16px;
}
.pacer-banner {
  padding: 9px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
  border: 1px solid var(--border);
}
.pacer-banner.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.25);
}
.pacer-banner.tone-error {
  background: var(--prod-bg);
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.25);
}
.pacer-ticket-grid-3 {
  display: grid;
  grid-template-columns: 1.4fr 1fr 0.9fr;
  gap: 10px;
}
.pacer-ticket-grid-reason {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}
.pacer-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 5px;
}
.pacer-sql-area {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
  resize: vertical;
  min-height: 82px;
}
.pacer-preflight-card {
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  padding: 11px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-preflight-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
}
.pacer-preview-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.pacer-preview-sub {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  flex-wrap: wrap;
}
.pacer-mini-stepper {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 11.5px;
}
.pacer-mini-step {
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  color: var(--text-primary);
}
.pacer-mini-step.done {
  background: var(--dev-bg);
  color: var(--dev);
  border-color: transparent;
}
.pacer-mini-arrow {
  color: var(--text-muted);
}
.pacer-violation-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.pacer-violation-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  flex-wrap: wrap;
}
.pacer-dryrun-table-wrap {
  max-height: 160px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-editor);
}
</style>
