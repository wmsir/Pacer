<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import {
  getPacerManagedInfo,
  isThirdPartyGovernancePlugin,
  openExternalUrl,
  pacerCloudBackupUpload,
  pacerCustomPluginInvoke,
  pacerSubmitTicket,
  pacerTicketAction,
  pacerTicketDetail,
  pacerTicketProgress,
  pacerTicketWorkbench,
  parsePacerError,
  type ConnectionProfile,
  type LocalPluginManifest,
  type PacerSessionDto,
  type PacerTicketStatusCountsDto,
  type PacerTicketWorkbenchItemDto,
} from '../api/ipc';
import { getPresetBadgeLabel } from '../utils/governancePresets';
import type { SqlSnippet } from '../utils/sqlTools';

const props = defineProps<{
  visible: boolean;
  session: PacerSessionDto | null;
  managedConnections: ConnectionProfile[];
  activeCustomPlugin?: LocalPluginManifest | null;
  initialTicketId?: string | null;
  initialScope?: 'ALL' | 'MY_SUBMIT' | 'PENDING_ME';
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'open-new-ticket', payload?: { instanceId?: number; dbName?: string; sqlText?: string; reason?: string }): void;
  (e: 'open-sql-in-editor', payload: { instanceId?: number | null; dbName?: string | null; sqlText: string; title: string }): void;
  (e: 'open-server-modal'): void;
  (e: 'open-plugin-hub'): void;
  (e: 'sync-instances'): void;
  (e: 'pending-count-updated', count: number): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const scope = ref<'ALL' | 'MY_SUBMIT' | 'PENDING_ME'>('ALL');
const statusFilter = ref<string>('');
const instanceFilter = ref<number | ''>('');
const keyword = ref('');
const page = ref(1);
const pageSize = 20;

const loadingList = ref(false);
const listError = ref('');
const records = ref<PacerTicketWorkbenchItemDto[]>([]);
const totalRecords = ref(0);
const totalPages = ref(1);
const statusCounts = ref<PacerTicketStatusCountsDto>({
  all: 0,
  mySubmit: 0,
  pendingMe: 0,
  auditing: 0,
  waitingExecution: 0,
  executing: 0,
  executed: 0,
  failed: 0,
  rejected: 0,
  terminated: 0,
});

const selectedTicketId = ref<string>('');
const loadingDetail = ref(false);
const detailError = ref('');
const detailRaw = ref<Record<string, unknown> | null>(null);
const progressRaw = ref<Record<string, unknown> | null>(null);
const detailTab = ref<'overview' | 'reviews' | 'sql' | 'rollback' | 'timeline'>('overview');

// Polish #11: PR Line-Level Review Comments, In-Place Resubmit, Encrypted Async Export & Favorite SQL Sync
export interface PrReviewCommentView {
  id: string;
  lineNumber: number;
  endLineNumber: number;
  revisionNo: number;
  authorName: string;
  content: string;
  status: 'OPEN' | 'RESOLVED';
  createdAt: string;
}

const inlineEditSql = ref('');
const inlineEditRollbackSql = ref('');
const inlineEditReason = ref('');
const activeReviewLine = ref<number | null>(null);
const showInlineDiff = ref(false);

const asyncExportOpen = ref(false);
const asyncExportInstanceId = ref<number | ''>('');
const asyncExportDbName = ref('');
const asyncExportSql = ref('');
const asyncExportMaxRows = ref(50000);
const asyncExportReason = ref('');
const asyncExportSubmitting = ref(false);

const favSyncOpen = ref(false);
const favSyncBusy = ref(false);
const favSyncStatusText = ref('');
const localFavorites = ref<SqlSnippet[]>([]);
const cloudFavorites = ref<SqlSnippet[]>([]);

const LOCAL_SNIPPETS_KEY = 'pacergrip.snippets';
const CLOUD_FAV_SQL_KEY = 'pacer.cloudFavoriteSqls.v1';

// Inline action drawer state
type ActionDrawerKind = null | 'approve' | 'reject' | 'terminate' | 'urge' | 'resubmit';
const actionDrawer = ref<ActionDrawerKind>(null);
const actionBusy = ref(false);
const actionComment = ref('');
const approveExecMode = ref<'IMMEDIATE' | 'SCHEDULED' | 'CANARY_BATCH' | 'MANUAL_DBA'>('IMMEDIATE');
const approveScheduledTime = ref('');
const approveBatchSize = ref(500);
const approveIntervalMs = ref(300);
const resubmitSql = ref('');
const resubmitRollbackSql = ref('');
const resubmitReason = ref('');

let progressPollTimer: number | null = null;
let searchDebounceTimer: number | null = null;

function stopProgressPolling() {
  if (progressPollTimer !== null) {
    window.clearInterval(progressPollTimer);
    progressPollTimer = null;
  }
}

onBeforeUnmount(() => {
  stopProgressPolling();
  if (searchDebounceTimer !== null) {
    window.clearTimeout(searchDebounceTimer);
  }
});

// ==================== Status / Label Helpers ====================

const STATUS_META: Record<string, { label: string; cls: string }> = {
  AUDITING: { label: '审批中', cls: 'tone-info' },
  PENDING_APPROVAL: { label: '待审批', cls: 'tone-info' },
  APPROVED: { label: '待执行', cls: 'tone-warn' },
  EXECUTING: { label: '执行中', cls: 'tone-running' },
  EXECUTED: { label: '已执行', cls: 'tone-success' },
  EXECUTION_FAILED: { label: '执行失败', cls: 'tone-danger' },
  FAILED: { label: '执行失败', cls: 'tone-danger' },
  REJECTED: { label: '已驳回', cls: 'tone-danger' },
  WITHDRAWN: { label: '已撤回', cls: 'tone-muted' },
  TERMINATED: { label: '已终止', cls: 'tone-muted' },
  CANCELLED: { label: '已取消', cls: 'tone-muted' },
  DRAFT: { label: '草稿', cls: 'tone-muted' },
};

function statusLabel(st?: string | null): string {
  const k = (st || '').toUpperCase();
  return STATUS_META[k]?.label ?? (st || '未知');
}

function statusClass(st?: string | null): string {
  const k = (st || '').toUpperCase();
  return STATUS_META[k]?.cls ?? 'tone-muted';
}

function formatTime(val: unknown): string {
  if (!val) return '-';
  if (Array.isArray(val) && val.length >= 3) {
    const [y, m, d, hh = 0, mm = 0, ss = 0] = val.map((x) => Number(x));
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${y}-${pad(m)}-${pad(d)} ${pad(hh)}:${pad(mm)}:${pad(ss)}`;
  }
  return String(val).replace('T', ' ').slice(0, 19);
}

// ==================== Normalized Detail Accessors ====================

const detailTicket = computed(() => {
  const d = detailRaw.value;
  if (!d) return null;
  return ((d.ticket as Record<string, unknown> | undefined) ?? d) as Record<string, unknown>;
});

const detailBody = computed(() => {
  const d = detailRaw.value;
  if (!d) return null;
  return (d.detail as Record<string, unknown> | undefined) ?? null;
});

const selectedListItem = computed(
  () => records.value.find((r) => r.id === selectedTicketId.value) ?? null,
);

const currentStatus = computed(() =>
  String(detailTicket.value?.status ?? selectedListItem.value?.status ?? '').toUpperCase(),
);

const detailSqlText = computed(() =>
  String(detailBody.value?.sqlText ?? detailTicket.value?.sqlText ?? ''),
);

const detailRollbackSqlText = computed(() =>
  String(detailBody.value?.rollbackSqlText ?? detailTicket.value?.rollbackSqlText ?? ''),
);

const detailInstanceId = computed<number | null>(() => {
  const raw = detailTicket.value?.instanceId ?? selectedListItem.value?.instanceId;
  const n = Number(raw);
  return Number.isFinite(n) && n > 0 ? n : null;
});

const detailInstanceName = computed(() =>
  String(
    detailRaw.value?.instanceName ??
      detailTicket.value?.instanceName ??
      selectedListItem.value?.instanceName ??
      (detailInstanceId.value ? `实例 #${detailInstanceId.value}` : '-'),
  ),
);

const detailEnv = computed(() =>
  String(detailRaw.value?.env ?? detailTicket.value?.env ?? selectedListItem.value?.env ?? 'UNKNOWN'),
);

const detailDbName = computed(() =>
  String(detailTicket.value?.dbName ?? selectedListItem.value?.dbName ?? ''),
);

const detailFlags = computed(() => {
  const d = detailRaw.value ?? {};
  const item = selectedListItem.value;
  return {
    canApprove: Boolean(d.canApprove ?? item?.canApprove),
    canReject: Boolean(d.canReject ?? d.canApprove ?? item?.canReject),
    canExecuteNow: Boolean(d.canExecuteNow ?? item?.canExecuteNow),
    canWithdraw: Boolean(d.canWithdraw ?? item?.canWithdraw),
    canTerminate: Boolean(d.canTerminate),
    canUrge: Boolean(d.canUrge ?? item?.canUrge),
    canResubmit: Boolean(d.canResubmit ?? item?.canResubmit),
    canCancel: Boolean(d.canCancel ?? item?.canCancel),
    canResume: Boolean(d.canResume),
  };
});

interface PipelineStepView {
  key: string;
  title: string;
  subtitle: string;
  state: 'done' | 'active' | 'rejected' | 'pending';
  operator?: string;
  time?: string;
  comment?: string;
  sla?: string;
}

const pipelineSteps = computed<PipelineStepView[]>(() => {
  const d = detailRaw.value;
  const t = detailTicket.value;
  if (!d || !t) return [];

  const steps: PipelineStepView[] = [
    {
      key: 'submit',
      title: '提交申请',
      subtitle: String(t.applicantName ?? t.applicantIdCard ?? '申请人'),
      state: 'done',
      time: formatTime(t.createTime),
    },
  ];

  const stages = (d.approvalStages ?? []) as Array<Record<string, unknown>>;
  if (Array.isArray(stages) && stages.length > 0) {
    for (const [idx, st] of stages.entries()) {
      const sStatus = String(st.status ?? '').toUpperCase();
      let state: PipelineStepView['state'] = 'pending';
      if (sStatus === 'APPROVED' || sStatus === 'PASSED' || sStatus === 'COMPLETED' || sStatus === 'SKIPPED') {
        state = 'done';
      } else if (sStatus === 'PENDING' || sStatus === 'ACTIVE' || sStatus === 'IN_PROGRESS') {
        state = 'active';
      } else if (sStatus === 'REJECTED' || sStatus === 'TERMINATED' || sStatus === 'CANCELLED') {
        state = 'rejected';
      }
      const roleStr = String(st.approverRole ?? st.assigneeRole ?? '');
      const approverStr = String(st.approverName ?? st.approverIdCard ?? '');
      steps.push({
        key: `stage-${st.id ?? idx}`,
        title: String(st.stageName ?? st.nodeName ?? `审批节点 ${idx + 1}`),
        subtitle: approverStr || (roleStr ? `审批角色: ${roleStr}` : '待审批'),
        state,
        operator: approverStr || undefined,
        time: st.actionTime || st.approveTime ? formatTime(st.actionTime ?? st.approveTime) : undefined,
        comment: st.comment ? String(st.comment) : undefined,
        sla: st.timeoutHours ? `SLA ${st.timeoutHours}h` : undefined,
      });
    }
  } else {
    const flowNodes = (d.flowNodes ?? []) as Array<Record<string, unknown>>;
    for (const [idx, fn] of flowNodes.entries()) {
      const fStatus = String(fn.status ?? '').toUpperCase();
      let state: PipelineStepView['state'] = 'pending';
      if (fStatus === 'COMPLETED' || fStatus === 'APPROVED' || fStatus === 'DONE') state = 'done';
      else if (fStatus === 'ACTIVE' || fStatus === 'CURRENT' || fStatus === 'PENDING') state = 'active';
      else if (fStatus === 'REJECTED') state = 'rejected';
      steps.push({
        key: `node-${idx}`,
        title: String(fn.name ?? fn.nodeName ?? `节点 ${idx + 1}`),
        subtitle: String(fn.assignee ?? fn.role ?? ''),
        state,
        time: fn.time ? formatTime(fn.time) : undefined,
      });
    }
  }

  // Final execution step
  const st = currentStatus.value;
  let execState: PipelineStepView['state'] = 'pending';
  let execSubtitle = '审批通过后执行';
  if (st === 'EXECUTED') {
    execState = 'done';
    execSubtitle = '全部执行完成';
  } else if (st === 'EXECUTING') {
    execState = 'active';
    execSubtitle = '正在目标库执行...';
  } else if (st === 'APPROVED') {
    execState = 'active';
    execSubtitle = t.executionWindow ? `待定时执行 (${formatTime(t.executionWindow)})` : '已获批，待执行';
  } else if (st === 'EXECUTION_FAILED' || st === 'FAILED') {
    execState = 'rejected';
    execSubtitle = '执行出现异常';
  } else if (st === 'REJECTED' || st === 'WITHDRAWN' || st === 'TERMINATED' || st === 'CANCELLED') {
    execState = 'pending';
    execSubtitle = statusLabel(st);
  }
  steps.push({
    key: 'execute',
    title: '目标库执行',
    subtitle: execSubtitle,
    state: execState,
  });

  return steps;
});

const statementResults = computed<Array<Record<string, unknown>>>(() => {
  const pStmts = progressRaw.value?.statements ?? progressRaw.value?.statementResults;
  if (Array.isArray(pStmts) && pStmts.length > 0) {
    return pStmts as Array<Record<string, unknown>>;
  }
  const dStmts = detailRaw.value?.statementResults;
  if (Array.isArray(dStmts)) {
    return dStmts as Array<Record<string, unknown>>;
  }
  return [];
});

const executionProgressStats = computed(() => {
  const p = progressRaw.value;
  const stmts = statementResults.value;
  const total = Number(p?.totalStatements ?? p?.total ?? stmts.length ?? 0);
  const completed = Number(
    p?.completedStatements ??
      p?.executedStatements ??
      stmts.filter((s) => ['SUCCESS', 'EXECUTED', 'SKIPPED'].includes(String(s.status ?? '').toUpperCase())).length,
  );
  const failed = Number(
    p?.failedStatements ??
      stmts.filter((s) => ['FAILED', 'ERROR'].includes(String(s.status ?? '').toUpperCase())).length,
  );
  const pct =
    currentStatus.value === 'EXECUTED'
      ? 100
      : total > 0
        ? Math.min(100, Math.round((completed / total) * 100))
        : 0;
  return { total, completed, failed, pct };
});

const operationLogs = computed<Array<Record<string, unknown>>>(() => {
  const logs = detailRaw.value?.operationLogs;
  return Array.isArray(logs) ? (logs as Array<Record<string, unknown>>) : [];
});

const prReviewComments = computed<PrReviewCommentView[]>(() => {
  const raw =
    detailRaw.value?.reviewComments ??
    detailRaw.value?.prComments ??
    detailRaw.value?.comments ??
    detailBody.value?.reviewComments ??
    detailTicket.value?.reviewComments ??
    [];
  if (!Array.isArray(raw)) return [];
  return (raw as Array<Record<string, unknown>>).map((c, idx) => {
    const startLine = Math.max(1, Number(c.lineNumber ?? c.line ?? 1) || 1);
    const endLine = Math.max(startLine, Number(c.endLineNumber ?? startLine) || startLine);
    const st = String(c.status ?? 'OPEN').toUpperCase() === 'RESOLVED' ? 'RESOLVED' : 'OPEN';
    return {
      id: String(c.id ?? `pr-${idx}`),
      lineNumber: startLine,
      endLineNumber: endLine,
      revisionNo: Number(c.revisionNo ?? 1) || 1,
      authorName: String(c.authorName ?? c.authorUsername ?? c.reviewer ?? '审批人'),
      content: String(c.content ?? c.comment ?? ''),
      status: st,
      createdAt: formatTime(c.createdAt ?? c.createTime),
    };
  });
});

const openPrCommentCount = computed(
  () => prReviewComments.value.filter((c) => c.status === 'OPEN').length,
);

const numberedSqlLines = computed(() =>
  (detailSqlText.value || '').replace(/\r\n/g, '\n').split('\n'),
);

function commentsAtLine(lineNo: number): PrReviewCommentView[] {
  return prReviewComments.value.filter((c) => c.lineNumber === lineNo);
}

function focusCommentForInplaceEdit(comment: PrReviewCommentView) {
  activeReviewLine.value = comment.lineNumber;
  if (!inlineEditSql.value.trim()) {
    inlineEditSql.value = detailSqlText.value;
    inlineEditRollbackSql.value = detailRollbackSqlText.value;
    inlineEditReason.value = String(detailTicket.value?.reason ?? '');
  }
  detailTab.value = 'reviews';
}

async function submitInplacePrRevision() {
  const tid = selectedTicketId.value;
  if (!tid) return;
  if (!inlineEditSql.value.trim()) {
    emit('notify', '修订后的 SQL 不能为空', 'warn');
    return;
  }
  actionBusy.value = true;
  try {
    await pacerTicketAction({
      ticketId: tid,
      action: 'resubmit',
      sqlText: inlineEditSql.value.trim(),
      rollbackSqlText: inlineEditRollbackSql.value.trim() || undefined,
      reason: inlineEditReason.value.trim() || String(detailTicket.value?.reason ?? '根据审批批注原地修订重提'),
    });
    emit('notify', '已按 PR 批注原地修订 SQL 并一键重新提交审批（免切浏览器）', 'info');
    await loadWorkbench(true);
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    actionBusy.value = false;
  }
}

const inlineChangedLineCount = computed(() => {
  const orig = (detailSqlText.value || '').replace(/\r\n/g, '\n').split('\n');
  const next = (inlineEditSql.value || '').replace(/\r\n/g, '\n').split('\n');
  const max = Math.max(orig.length, next.length);
  let diff = 0;
  for (let i = 0; i < max; i += 1) {
    if ((orig[i] ?? '') !== (next[i] ?? '')) diff += 1;
  }
  return diff;
});

function openAsyncExportPanel() {
  asyncExportOpen.value = !asyncExportOpen.value;
  if (asyncExportOpen.value) {
    favSyncOpen.value = false;
    asyncExportInstanceId.value =
      detailInstanceId.value ??
      (props.managedConnections[0] ? (getPacerManagedInfo(props.managedConnections[0])?.instanceId ?? '') : '');
    asyncExportDbName.value = detailDbName.value || '';
    asyncExportSql.value = detailSqlText.value.trim().toUpperCase().startsWith('SELECT')
      ? detailSqlText.value
      : 'SELECT * FROM orders WHERE created_at >= CURRENT_DATE - INTERVAL 7 DAY LIMIT 50000;';
    asyncExportReason.value = '业务对账数据加密异步导出（AES-256 ZIP 归档）';
  }
}

async function submitEncryptedAsyncExport() {
  const instId = Number(asyncExportInstanceId.value);
  if (!Number.isFinite(instId) || instId <= 0) {
    emit('notify', '请选择加密异步导出的目标托管实例', 'warn');
    return;
  }
  const sql = asyncExportSql.value.trim();
  if (!sql) {
    emit('notify', '请输入待导出的 SELECT 查询语句', 'warn');
    return;
  }
  asyncExportSubmitting.value = true;
  try {
    const ticket = await pacerSubmitTicket({
      instanceId: instId,
      dbName: asyncExportDbName.value.trim() || null,
      ticketType: 'DATA_EXPORT',
      reason: `[加密异步导出] ${asyncExportReason.value.trim() || '数据加密导出申请'}`,
      sqlText: sql,
      expectedRows: Math.max(100, Math.min(500000, Number(asyncExportMaxRows.value) || 50000)),
    });
    asyncExportOpen.value = false;
    emit('notify', `已向企业端发起加密异步导出任务 (#${ticket.businessKey || ticket.id})`, 'info');
    await loadWorkbench(false);
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    asyncExportSubmitting.value = false;
  }
}

function loadLocalAndCloudFavorites() {
  try {
    const rawLocal = localStorage.getItem(LOCAL_SNIPPETS_KEY);
    localFavorites.value = rawLocal ? (JSON.parse(rawLocal) as SqlSnippet[]) : [];
  } catch {
    localFavorites.value = [];
  }
  try {
    const rawCloud = localStorage.getItem(CLOUD_FAV_SQL_KEY);
    cloudFavorites.value = rawCloud ? (JSON.parse(rawCloud) as SqlSnippet[]) : [];
  } catch {
    cloudFavorites.value = [];
  }
}

function openFavoriteSyncPanel() {
  favSyncOpen.value = !favSyncOpen.value;
  if (favSyncOpen.value) {
    asyncExportOpen.value = false;
    loadLocalAndCloudFavorites();
  }
}

async function syncFavoritesBidirectional() {
  favSyncBusy.value = true;
  favSyncStatusText.value = '';
  try {
    loadLocalAndCloudFavorites();
    const bySig = new Map<string, SqlSnippet>();
    const addEntry = (item: SqlSnippet) => {
      const sig = `${item.title.trim().toLowerCase()}::${item.sql.trim()}`;
      if (!bySig.has(sig) && item.sql.trim()) {
        bySig.set(sig, item);
      }
    };
    for (const s of localFavorites.value) addEntry(s);
    for (const s of cloudFavorites.value) addEntry(s);
    const merged = Array.from(bySig.values()).slice(0, 100);
    localFavorites.value = merged;
    cloudFavorites.value = merged;
    localStorage.setItem(LOCAL_SNIPPETS_KEY, JSON.stringify(merged));
    localStorage.setItem(CLOUD_FAV_SQL_KEY, JSON.stringify(merged));
    if (props.session?.connected) {
      await pacerCloudBackupUpload(null, false).catch(() => {});
    }
    favSyncStatusText.value = `双向同步完成：本地与云端已对齐共 ${merged.length} 条收藏 SQL（${new Date().toLocaleTimeString()}）`;
    emit('notify', favSyncStatusText.value, 'info');
  } finally {
    favSyncBusy.value = false;
  }
}

function bookmarkCurrentTicketSql() {
  const sql = detailSqlText.value.trim();
  if (!sql) return;
  loadLocalAndCloudFavorites();
  const key = String(detailTicket.value?.businessKey ?? selectedTicketId.value);
  const title = `工单 #${key} · ${(String(detailTicket.value?.reason ?? '') || detailDbName.value || 'SQL').slice(0, 26)}`;
  const entry: SqlSnippet = {
    id: `custom-wf-${Date.now()}`,
    title,
    category: '企业同步',
    sql,
  };
  const next = [entry, ...localFavorites.value.filter((x) => x.sql.trim() !== sql)].slice(0, 100);
  localFavorites.value = next;
  cloudFavorites.value = next;
  localStorage.setItem(LOCAL_SNIPPETS_KEY, JSON.stringify(next));
  localStorage.setItem(CLOUD_FAV_SQL_KEY, JSON.stringify(next));
  emit('notify', `已将工单 SQL 加入双向收藏库（共 ${next.length} 条）`, 'info');
}

function loadFavoriteIntoEditor(item: SqlSnippet) {
  emit('open-sql-in-editor', {
    instanceId: detailInstanceId.value,
    dbName: detailDbName.value || null,
    sqlText: item.sql,
    title: `${item.title}.sql`,
  });
  emit('close');
}

const isCustomPluginMode = computed(() =>
  isThirdPartyGovernancePlugin(props.activeCustomPlugin),
);

const isAnyChannelConnected = computed(
  () => Boolean(props.session?.connected) || isCustomPluginMode.value,
);

const customRawById = ref<Record<string, Record<string, unknown>>>({});
const customTicketUrlById = ref<Record<string, string>>({});

const selectedTicketExternalUrl = computed(() => {
  if (isCustomPluginMode.value) {
    if (selectedTicketId.value && customTicketUrlById.value[selectedTicketId.value]) {
      return customTicketUrlById.value[selectedTicketId.value];
    }
    const gp = props.activeCustomPlugin?.governanceProvider;
    return (gp?.webConsoleUrl || gp?.serverUrl || '').replace(/\/+$/, '');
  }
  const base = (props.session?.serverUrl || '').replace(/\/+$/, '');
  if (!base) return '';
  return selectedTicketId.value ? `${base}/tickets/${selectedTicketId.value}` : `${base}/tickets`;
});

// ==================== Data Fetching ====================

async function loadWorkbench(keepSelection = true) {
  if (!isAnyChannelConnected.value) return;
  loadingList.value = true;
  listError.value = '';
  try {
    if (isCustomPluginMode.value && props.activeCustomPlugin) {
      if (!props.activeCustomPlugin.governanceProvider?.listTicketsPath?.trim()) {
        records.value = [];
        totalRecords.value = 0;
        totalPages.value = 1;
        selectedTicketId.value = '';
        detailRaw.value = null;
        listError.value = `第三方平台「${props.activeCustomPlugin.name}」未配置工单列表接口路径（listTicketsPath），仍可直接点击右上角「+ 一键提交工单」按配置提交。`;
        return;
      }
      const resp = await pacerCustomPluginInvoke({
        pluginId: props.activeCustomPlugin.id,
        action: 'list_tickets',
      });
      const dataNode = (resp.data as Record<string, unknown> | unknown[] | undefined) ?? resp;
      const arr = Array.isArray(resp.records)
        ? (resp.records as unknown[])
        : Array.isArray(dataNode)
          ? dataNode
          : Array.isArray((dataNode as Record<string, unknown>).records)
            ? ((dataNode as Record<string, unknown>).records as unknown[])
            : Array.isArray((dataNode as Record<string, unknown>).results)
              ? ((dataNode as Record<string, unknown>).results as unknown[])
              : Array.isArray((dataNode as Record<string, unknown>).items)
                ? ((dataNode as Record<string, unknown>).items as unknown[])
                : Array.isArray((dataNode as Record<string, unknown>).list)
                  ? ((dataNode as Record<string, unknown>).list as unknown[])
                  : [];
      const rawMap: Record<string, Record<string, unknown>> = {};
      const urlMap: Record<string, string> = {};
      const mappedAll: PacerTicketWorkbenchItemDto[] = arr.map((entry, idx) => {
        const o = (entry ?? {}) as Record<string, unknown>;
        const id = String(o.id ?? o.ticketId ?? `ext-${idx + 1}`);
        rawMap[id] = o;
        if (o.ticketUrl) urlMap[id] = String(o.ticketUrl);
        return {
          id,
          businessKey: o.businessKey ? String(o.businessKey) : id,
          instanceId: o.instanceId ? Number(o.instanceId) : null,
          instanceName: String(o.instanceName ?? o.connectionName ?? props.activeCustomPlugin?.name ?? '外部平台'),
          env: String(o.env ?? 'UNKNOWN').toUpperCase(),
          dbType: String(o.dbType ?? ''),
          dbName: o.dbName ? String(o.dbName) : '',
          type: String(o.type ?? o.ticketType ?? 'SQL_AUDIT'),
          status: String(o.status ?? 'AUDITING').toUpperCase(),
          riskLevel: o.riskLevel ? String(o.riskLevel) : null,
          reason: String(o.reason ?? o.title ?? ''),
          applicantName: String(o.applicantName ?? o.creator ?? '-'),
          workflowTemplateName: props.activeCustomPlugin?.name ?? '外部平台插件',
          executionWindow: o.executionWindow ? String(o.executionWindow) : null,
          createTime: o.createTime ? String(o.createTime) : null,
          affectRows: o.affectRows !== undefined ? Number(o.affectRows) : null,
          currentStageIndex: 1,
          approvedStages: String(o.status ?? '').toUpperCase() === 'EXECUTED' ? 1 : 0,
          totalStages: 1,
          currentStageName: o.currentStageName ? String(o.currentStageName) : statusLabel(String(o.status ?? '')),
          canApprove: false,
          canReject: false,
          canExecuteNow: false,
          canWithdraw: false,
          canCancel: false,
          canResubmit: false,
          canUrge: false,
        };
      });
      customRawById.value = rawMap;
      customTicketUrlById.value = urlMap;
      statusCounts.value = {
        all: mappedAll.length,
        mySubmit: mappedAll.length,
        pendingMe: 0,
        auditing: mappedAll.filter((m) => m.status === 'AUDITING' || m.status === 'PENDING_APPROVAL').length,
        waitingExecution: mappedAll.filter((m) => m.status === 'APPROVED').length,
        executing: mappedAll.filter((m) => m.status === 'EXECUTING').length,
        executed: mappedAll.filter((m) => m.status === 'EXECUTED').length,
        failed: mappedAll.filter((m) => m.status === 'FAILED' || m.status === 'EXECUTION_FAILED').length,
        rejected: mappedAll.filter((m) => m.status === 'REJECTED').length,
        terminated: mappedAll.filter((m) => m.status === 'TERMINATED').length,
      };
      const kw = keyword.value.trim().toLowerCase();
      const mapped = mappedAll.filter((m) => {
        if (statusFilter.value && m.status !== statusFilter.value) return false;
        if (!kw) return true;
        return (
          m.id.toLowerCase().includes(kw) ||
          (m.reason || '').toLowerCase().includes(kw) ||
          (m.dbName || '').toLowerCase().includes(kw) ||
          (m.instanceName || '').toLowerCase().includes(kw)
        );
      });
      records.value = mapped;
      totalRecords.value = mapped.length;
      totalPages.value = 1;
      if (mapped.length > 0) {
        const focusId =
          props.initialTicketId && mapped.some((m) => m.id === props.initialTicketId)
            ? props.initialTicketId
            : keepSelection && selectedTicketId.value && mapped.some((m) => m.id === selectedTicketId.value)
              ? selectedTicketId.value
              : mapped[0].id;
        await selectTicket(focusId);
      } else {
        selectedTicketId.value = '';
        detailRaw.value = null;
      }
      return;
    }

    const res = await pacerTicketWorkbench({
      page: page.value,
      size: pageSize,
      scope: scope.value,
      status: statusFilter.value || null,
      instanceId: instanceFilter.value === '' ? null : Number(instanceFilter.value),
      keyword: keyword.value.trim() || null,
    });
    records.value = res.records ?? [];
    totalRecords.value = res.total ?? records.value.length;
    totalPages.value = Math.max(1, res.pages ?? 1);
    if (res.statusCounts) {
      statusCounts.value = res.statusCounts;
      emit('pending-count-updated', res.statusCounts.pendingMe ?? 0);
    }

    if (keepSelection && selectedTicketId.value) {
      await loadTicketDetail(selectedTicketId.value, true);
    } else if (records.value.length > 0) {
      const targetId =
        props.initialTicketId && records.value.some((r) => r.id === props.initialTicketId)
          ? props.initialTicketId
          : records.value[0].id;
      await selectTicket(targetId);
    } else if (props.initialTicketId && !keepSelection) {
      await selectTicket(props.initialTicketId);
    } else {
      selectedTicketId.value = '';
      detailRaw.value = null;
      progressRaw.value = null;
      stopProgressPolling();
    }
  } catch (err) {
    listError.value = parsePacerError(err).message;
  } finally {
    loadingList.value = false;
  }
}

async function selectTicket(ticketId: string) {
  selectedTicketId.value = ticketId;
  actionDrawer.value = null;
  detailTab.value = 'overview';
  await loadTicketDetail(ticketId, false);
}

async function loadTicketDetail(ticketId: string, silent = false) {
  if (!ticketId) return;
  if (isCustomPluginMode.value) {
    const raw = customRawById.value[ticketId] ?? {};
    let merged: Record<string, unknown> = { ...raw };
    const detailPath = props.activeCustomPlugin?.governanceProvider?.ticketDetailPath?.trim();
    if (detailPath && props.activeCustomPlugin) {
      if (!silent) {
        loadingDetail.value = true;
        detailError.value = '';
      }
      try {
        const fetched = await pacerCustomPluginInvoke({
          pluginId: props.activeCustomPlugin.id,
          action: 'ticket_detail',
          payload: {
            ...(props.activeCustomPlugin.governanceProvider?.defaultFields ?? {}),
            ticketId,
            id: ticketId,
          },
        });
        for (const [k, v] of Object.entries(fetched)) {
          if (v !== null && v !== undefined && v !== '') {
            merged[k] = v;
          }
        }
        if (fetched.ticketUrl) {
          customTicketUrlById.value[ticketId] = String(fetched.ticketUrl);
        }
      } catch {
        // Keep list summary intact if remote detail endpoint is unavailable
      } finally {
        loadingDetail.value = false;
      }
    }
    detailRaw.value = {
      ticket: merged,
      rawStatus: merged.rawStatus ?? null,
      detail: {
        sqlText: merged.sqlText ?? merged.sql ?? '',
        rollbackSqlText: merged.rollbackSqlText ?? '',
        affectRowsEstimate: merged.affectRows ?? merged.expectedRows ?? null,
      },
      instanceName: merged.instanceName ?? merged.connectionName ?? props.activeCustomPlugin?.name ?? '外部平台',
      env: merged.env ?? 'UNKNOWN',
      operationLogs: Array.isArray(merged.operationLogs) ? merged.operationLogs : [],
    };
    return;
  }
  if (!silent) {
    loadingDetail.value = true;
    detailError.value = '';
  }
  stopProgressPolling();
  try {
    const d = await pacerTicketDetail(ticketId);
    detailRaw.value = d;
    inlineEditSql.value = String(
      ((d.detail as Record<string, unknown> | undefined)?.sqlText ??
        ((d.ticket as Record<string, unknown> | undefined)?.sqlText ?? '')),
    );
    inlineEditRollbackSql.value = String(
      ((d.detail as Record<string, unknown> | undefined)?.rollbackSqlText ??
        ((d.ticket as Record<string, unknown> | undefined)?.rollbackSqlText ?? '')),
    );
    inlineEditReason.value = String(
      ((d.ticket as Record<string, unknown> | undefined)?.reason ?? ''),
    );
    activeReviewLine.value = null;
    const st = String(((d.ticket as Record<string, unknown> | undefined) ?? d)?.status ?? '').toUpperCase();
    if (st === 'EXECUTING' || st === 'EXECUTED' || st === 'EXECUTION_FAILED' || st === 'FAILED') {
      try {
        progressRaw.value = await pacerTicketProgress(ticketId);
      } catch {
        progressRaw.value = null;
      }
    } else {
      progressRaw.value = null;
    }

    if (st === 'EXECUTING' && props.visible) {
      startProgressPolling(ticketId);
    }
  } catch (err) {
    if (!silent) {
      detailError.value = parsePacerError(err).message;
    }
  } finally {
    loadingDetail.value = false;
  }
}

function startProgressPolling(ticketId: string) {
  stopProgressPolling();
  progressPollTimer = window.setInterval(async () => {
    if (!props.visible || selectedTicketId.value !== ticketId) {
      stopProgressPolling();
      return;
    }
    try {
      const p = await pacerTicketProgress(ticketId);
      progressRaw.value = p;
      const pStatus = String(p.status ?? p.ticketStatus ?? '').toUpperCase();
      if (pStatus && pStatus !== 'EXECUTING') {
        stopProgressPolling();
        await loadWorkbench(true);
      }
    } catch {
      // Ignore transient poll error
    }
  }, 2500);
}

watch(
  () => props.visible,
  (vis) => {
    if (vis) {
      if (props.initialScope) scope.value = props.initialScope;
      if (props.initialTicketId) {
        selectedTicketId.value = props.initialTicketId;
      }
      page.value = 1;
      void loadWorkbench(Boolean(props.initialTicketId));
    } else {
      stopProgressPolling();
    }
  },
  { immediate: true },
);

watch([scope, statusFilter, instanceFilter], () => {
  if (!props.visible) return;
  page.value = 1;
  void loadWorkbench(false);
});

watch(keyword, () => {
  if (!props.visible) return;
  if (searchDebounceTimer !== null) window.clearTimeout(searchDebounceTimer);
  searchDebounceTimer = window.setTimeout(() => {
    page.value = 1;
    void loadWorkbench(false);
  }, 280);
});

// ==================== Ticket Actions ====================

function openActionDrawer(kind: ActionDrawerKind) {
  actionDrawer.value = actionDrawer.value === kind ? null : kind;
  actionComment.value = '';
  approveExecMode.value = 'IMMEDIATE';
  approveScheduledTime.value = '';
  if (kind === 'resubmit') {
    resubmitSql.value = detailSqlText.value;
    resubmitRollbackSql.value = detailRollbackSqlText.value;
    resubmitReason.value = String(detailTicket.value?.reason ?? '');
  }
}

async function runAction(
  action:
    | 'approve'
    | 'reject'
    | 'execute_now'
    | 'withdraw'
    | 'terminate'
    | 'urge'
    | 'resubmit'
    | 'cancel'
    | 'resume'
    | 'skip_and_resume',
) {
  const tid = selectedTicketId.value;
  if (!tid) return;
  if (action === 'reject' && !actionComment.value.trim()) {
    emit('notify', '请填写驳回原因，便于提交人针对性修改', 'warn');
    return;
  }
  if (action === 'resubmit' && !resubmitSql.value.trim()) {
    emit('notify', '重新提交的 SQL 不能为空', 'warn');
    return;
  }

  actionBusy.value = true;
  try {
    await pacerTicketAction({
      ticketId: tid,
      action,
      comment: actionComment.value.trim() || undefined,
      executionMode: action === 'approve' ? approveExecMode.value : undefined,
      scheduledTime:
        action === 'approve' && approveExecMode.value === 'SCHEDULED'
          ? approveScheduledTime.value || undefined
          : undefined,
      batchSize:
        action === 'approve' && approveExecMode.value === 'CANARY_BATCH'
          ? approveBatchSize.value
          : undefined,
      intervalMs:
        action === 'approve' && approveExecMode.value === 'CANARY_BATCH'
          ? approveIntervalMs.value
          : undefined,
      sqlText: action === 'resubmit' ? resubmitSql.value.trim() : undefined,
      rollbackSqlText: action === 'resubmit' ? resubmitRollbackSql.value.trim() || undefined : undefined,
      reason:
        action === 'resubmit'
          ? resubmitReason.value.trim() || undefined
          : action === 'terminate' || action === 'urge'
            ? actionComment.value.trim() || undefined
            : undefined,
    });
    const labels: Record<string, string> = {
      approve: '审批已通过',
      reject: '工单已驳回',
      execute_now: '已触发立即执行，正在追踪逐句进度',
      withdraw: '工单已撤回',
      terminate: '工单已终止',
      urge: '已向当前审批人发送催办提醒',
      resubmit: '已修改并重新提交进入审批流',
      cancel: '已发送取消执行指令',
      resume: '已触发断点续跑',
      skip_and_resume: '已跳过失败语句并继续执行',
    };
    actionDrawer.value = null;
    emit('notify', labels[action] ?? '操作成功', 'info');
    await loadWorkbench(true);
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    actionBusy.value = false;
  }
}

function copyText(text: string, label: string) {
  if (!text) return;
  void navigator.clipboard?.writeText(text);
  emit('notify', `已复制${label}`, 'info');
}

function handleOpenInEditor() {
  if (!detailSqlText.value.trim()) return;
  const key = String(detailTicket.value?.businessKey ?? selectedTicketId.value);
  emit('open-sql-in-editor', {
    instanceId: detailInstanceId.value,
    dbName: detailDbName.value || null,
    sqlText: detailSqlText.value,
    title: `工单-${key}.sql`,
  });
  emit('close');
}

function handleSubmitRollbackAsNewTicket() {
  if (!detailRollbackSqlText.value.trim()) return;
  const key = String(detailTicket.value?.businessKey ?? selectedTicketId.value);
  emit('open-new-ticket', {
    instanceId: detailInstanceId.value ?? undefined,
    dbName: detailDbName.value || undefined,
    sqlText: detailRollbackSqlText.value,
    reason: `回滚工单 #${key}`,
  });
}

function handleOpenWebTicket() {
  const url = selectedTicketExternalUrl.value;
  if (!url) return;
  void openExternalUrl(url);
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card pacer-wf-modal">
      <!-- ==================== Top Header ==================== -->
      <div class="modal-header pacer-wf-header">
        <div class="pacer-wf-header-left">
          <span class="pacer-wf-title">
            {{ isCustomPluginMode ? `${activeCustomPlugin?.name} · 工单进度` : 'Pacer 审批与执行流程中心' }}
          </span>
          <span v-if="isCustomPluginMode" class="pill pill-dev">
            {{ getPresetBadgeLabel(activeCustomPlugin?.governanceProvider) }}
          </span>
          <span v-else-if="session?.user" class="pill pill-neutral">
            {{ session.user.realName || session.user.username }}
            <template v-if="session.user.isAdmin"> · 管理员</template>
            <template v-else-if="session.user.isDba"> · DBA</template>
            <template v-else-if="session.user.isDevLead"> · 开发组长</template>
          </span>
          <span v-if="statusCounts.executing > 0" class="pill pill-test">
            执行中 {{ statusCounts.executing }}
          </span>
          <span v-if="statusCounts.pendingMe > 0" class="pill pill-prod">
            待我审批 {{ statusCounts.pendingMe }}
          </span>
        </div>

        <div class="pacer-wf-header-actions">
          <button class="btn btn-sm btn-primary" @click="emit('open-new-ticket')">
            + 一键提交工单
          </button>
          <button
            v-if="!isCustomPluginMode && isAnyChannelConnected"
            class="btn btn-sm"
            :class="{ 'btn-primary': asyncExportOpen }"
            title="向企业治理服务端发起加密异步导出任务（自动脱敏 + AES-256 ZIP 归档）"
            @click="openAsyncExportPanel"
          >
            加密异步导出
          </button>
          <button
            v-if="isAnyChannelConnected"
            class="btn btn-sm"
            :class="{ 'btn-primary': favSyncOpen }"
            title="同步桌面端本地收藏 SQL 与企业云端常用查询片段"
            @click="openFavoriteSyncPanel"
          >
            收藏 SQL 双向同步
          </button>
          <button class="btn btn-sm" @click="emit('open-plugin-hub')">
            插件与免审策略
          </button>
          <button v-if="!isCustomPluginMode" class="btn btn-sm" @click="emit('sync-instances')">
            同步托管库
          </button>
          <button class="btn btn-sm" :disabled="loadingList" @click="loadWorkbench(true)">
            {{ loadingList ? '刷新中...' : '刷新' }}
          </button>
          <button v-if="selectedTicketExternalUrl" class="btn btn-sm" @click="handleOpenWebTicket">
            {{ isCustomPluginMode ? '在第三方平台打开 ↗' : 'Web 详情 ↗' }}
          </button>
          <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Not Logged In State -->
      <div v-if="!isAnyChannelConnected" class="pacer-wf-empty-center">
        <div style="font-size: 15px; font-weight: 600">请先登录 Pacer 服务端或启用外部治理平台插件</div>
        <div style="font-size: 12.5px; color: var(--text-secondary); max-width: 440px; text-align: center">
          登录后即可同步授权托管数据源，并在客户端内实时查看工单审批节点、非生产免审留痕记录与逐句执行进度。
        </div>
        <div style="display: flex; gap: 8px">
          <button class="btn btn-primary" @click="emit('close'); emit('open-server-modal')">
            登录 Pacer 服务端
          </button>
          <button class="btn" @click="emit('close'); emit('open-plugin-hub')">
            打开治理插件中心
          </button>
        </div>
      </div>

      <!-- ==================== Enterprise Encrypted Async Export Drawer ==================== -->
      <div v-if="asyncExportOpen && isAnyChannelConnected" class="pacer-top-drawer">
        <div class="pacer-drawer-title" style="display: flex; justify-content: space-between; align-items: center">
          <span>发起企业端加密异步数据导出任务（自动脱敏 + ZIP AES-256 加密归档）</span>
          <button class="icon-btn compact" @click="asyncExportOpen = false">×</button>
        </div>
        <div class="pacer-drawer-row">
          <select v-model="asyncExportInstanceId" class="field" style="width: 210px">
            <option value="">选择托管实例</option>
            <option v-for="c in managedConnections" :key="c.id" :value="getPacerManagedInfo(c)?.instanceId ?? ''">
              {{ c.name }} [{{ c.env }}]
            </option>
          </select>
          <input v-model="asyncExportDbName" class="field" style="width: 150px" placeholder="数据库名" />
          <select v-model.number="asyncExportMaxRows" class="field" style="width: 135px">
            <option :value="10000">上限 10,000 行</option>
            <option :value="50000">上限 50,000 行</option>
            <option :value="100000">上限 100,000 行</option>
          </select>
          <input v-model="asyncExportReason" class="field" style="flex: 1; min-width: 200px" placeholder="导出申请事由..." />
        </div>
        <textarea
          v-model="asyncExportSql"
          class="field"
          rows="2"
          style="font-family: var(--font-mono); font-size: 11.5px"
          placeholder="输入只读 SELECT 导出语句..."
        />
        <div class="pacer-drawer-btns">
          <button class="btn btn-sm" @click="asyncExportOpen = false">取消</button>
          <button class="btn btn-sm btn-primary" :disabled="asyncExportSubmitting" @click="submitEncryptedAsyncExport">
            {{ asyncExportSubmitting ? '提交中...' : '一键发起加密异步导出' }}
          </button>
        </div>
      </div>

      <!-- ==================== Favorite SQL Bidirectional Sync Drawer ==================== -->
      <div v-if="favSyncOpen && isAnyChannelConnected" class="pacer-top-drawer">
        <div class="pacer-drawer-title" style="display: flex; justify-content: space-between; align-items: center">
          <span>收藏 SQL 双向同步中心（桌面端本地片段 ↔ 企业端云收藏）</span>
          <div style="display: flex; gap: 6px; align-items: center">
            <button v-if="detailSqlText.trim()" class="btn btn-sm" @click="bookmarkCurrentTicketSql">
              + 收藏当前工单 SQL
            </button>
            <button class="btn btn-sm btn-primary" :disabled="favSyncBusy" @click="syncFavoritesBidirectional">
              {{ favSyncBusy ? '双向同步中...' : '立即双向合并同步' }}
            </button>
            <button class="icon-btn compact" @click="favSyncOpen = false">×</button>
          </div>
        </div>
        <div v-if="favSyncStatusText" style="font-size: 11.5px; color: var(--dev)">{{ favSyncStatusText }}</div>
        <div class="pacer-fav-list">
          <div v-for="fav in localFavorites.slice(0, 12)" :key="fav.id" class="pacer-fav-row">
            <span class="pill pill-neutral">{{ fav.category || 'SQL' }}</span>
            <strong>{{ fav.title }}</strong>
            <code class="pacer-fav-sql">{{ fav.sql.replace(/\s+/g, ' ').slice(0, 80) }}</code>
            <button class="cell-inline-btn" style="margin-left: auto" @click="loadFavoriteIntoEditor(fav)">
              载入编辑器
            </button>
          </div>
          <div v-if="localFavorites.length === 0" style="font-size: 11.5px; color: var(--text-muted); padding: 6px 0">
            本地暂无收藏 SQL，可点击上方「+ 收藏当前工单 SQL」或在编辑器收藏后执行双向同步。
          </div>
        </div>
      </div>

      <!-- ==================== Main Master-Detail Workbench ==================== -->
      <div v-else class="pacer-wf-body">
        <!-- Left Queue Column -->
        <aside class="pacer-wf-sidebar">
          <div v-if="!isCustomPluginMode" class="pacer-wf-scope-tabs">
            <button
              class="pacer-scope-tab"
              :class="{ active: scope === 'ALL' }"
              @click="scope = 'ALL'"
            >
              <span>全部</span>
              <span class="pacer-cnt">{{ statusCounts.all }}</span>
            </button>
            <button
              class="pacer-scope-tab"
              :class="{ active: scope === 'MY_SUBMIT' }"
              @click="scope = 'MY_SUBMIT'"
            >
              <span>我提交的</span>
              <span class="pacer-cnt">{{ statusCounts.mySubmit }}</span>
            </button>
            <button
              class="pacer-scope-tab"
              :class="{ active: scope === 'PENDING_ME' }"
              @click="scope = 'PENDING_ME'"
            >
              <span>待我审批</span>
              <span class="pacer-cnt" :class="{ hot: statusCounts.pendingMe > 0 }">
                {{ statusCounts.pendingMe }}
              </span>
            </button>
          </div>

          <div class="pacer-wf-filters">
            <input
              v-model="keyword"
              class="field"
              style="height: 28px; font-size: 12px"
              placeholder="搜索工单号、原因、库名..."
            />
            <div class="pacer-wf-filter-row">
              <select v-model="statusFilter" class="field" style="height: 27px; font-size: 11.5px; flex: 1">
                <option value="">全部状态</option>
                <option value="AUDITING">审批中 ({{ statusCounts.auditing }})</option>
                <option value="APPROVED">待执行 ({{ statusCounts.waitingExecution }})</option>
                <option value="EXECUTING">执行中 ({{ statusCounts.executing }})</option>
                <option value="EXECUTED">已执行 ({{ statusCounts.executed }})</option>
                <option value="EXECUTION_FAILED">执行失败 ({{ statusCounts.failed }})</option>
                <option value="REJECTED">已驳回 ({{ statusCounts.rejected }})</option>
                <option value="TERMINATED">已终止 ({{ statusCounts.terminated }})</option>
              </select>
              <select v-if="!isCustomPluginMode" v-model="instanceFilter" class="field" style="height: 27px; font-size: 11.5px; flex: 1">
                <option value="">全部实例</option>
                <option
                  v-for="conn in managedConnections"
                  :key="conn.id"
                  :value="getPacerManagedInfo(conn)?.instanceId ?? ''"
                >
                  {{ conn.name }}
                </option>
              </select>
            </div>
          </div>

          <div v-if="listError" class="pacer-wf-err">{{ listError }}</div>

          <div class="pacer-wf-list">
            <div v-if="loadingList && records.length === 0" class="pacer-wf-list-empty">
              正在同步流程工单...
            </div>
            <div v-else-if="records.length === 0" class="pacer-wf-list-empty">
              当前筛选条件下暂无流程工单
            </div>

            <button
              v-for="item in records"
              :key="item.id"
              class="pacer-ticket-card"
              :class="{ selected: item.id === selectedTicketId }"
              @click="selectTicket(item.id)"
            >
              <div class="pacer-card-top">
                <span class="pacer-card-key">
                  <span v-if="item.canApprove" class="pacer-approve-dot" title="当前轮到您审批" />
                  #{{ item.businessKey || item.id }}
                </span>
                <div class="pacer-card-badges">
                  <span
                    v-if="item.executionWindow && item.executionWindow.includes('留存修改记录')"
                    class="pill pill-dev"
                    style="font-size: 9.5px; padding: 0 5px"
                    title="非生产环境默认审核通过，仅留存修改记录"
                  >
                    免审留痕
                  </span>
                  <span
                    v-if="item.env === 'PROD' || item.env === 'TEST' || item.env === 'SIT' || item.env === 'UAT'"
                    class="pill"
                    :class="item.env === 'PROD' ? 'pill-prod' : 'pill-test'"
                    style="font-size: 9.5px; padding: 0 5px"
                  >
                    {{ item.env }}
                  </span>
                  <span class="pacer-status-pill" :class="statusClass(item.status)">
                    {{ statusLabel(item.status) }}
                  </span>
                </div>
              </div>

              <div class="pacer-card-reason" :title="item.reason || ''">
                {{ item.reason || '（无变更说明）' }}
              </div>

              <div class="pacer-card-meta">
                <span>{{ item.instanceName || `实例 #${item.instanceId}` }}<template v-if="item.dbName"> · {{ item.dbName }}</template></span>
                <span>{{ item.applicantName || item.applicantIdCard || '-' }}</span>
              </div>

              <div class="pacer-card-progress-row">
                <span class="pacer-card-stage">
                  <template v-if="item.totalStages > 0">
                    节点 {{ Math.min(item.approvedStages + (item.status === 'AUDITING' || item.status === 'PENDING_APPROVAL' ? 1 : 0), item.totalStages) }}/{{ item.totalStages }}
                    <template v-if="item.currentStageName"> · {{ item.currentStageName }}</template>
                  </template>
                  <template v-else>
                    {{ item.workflowTemplateName || statusLabel(item.status) }}
                  </template>
                </span>
                <span class="pacer-card-time">{{ formatTime(item.createTime).slice(5, 16) }}</span>
              </div>

              <div v-if="item.totalStages > 0" class="pacer-mini-bar">
                <div
                  class="pacer-mini-bar-fill"
                  :class="statusClass(item.status)"
                  :style="{
                    width: `${
                      item.status === 'EXECUTED'
                        ? 100
                        : Math.max(8, Math.round((item.approvedStages / item.totalStages) * 100))
                    }%`,
                  }"
                />
              </div>
            </button>
          </div>

          <!-- Pagination Footer -->
          <div class="pacer-wf-pager">
            <span>共 {{ totalRecords }} 条 · 第 {{ page }}/{{ totalPages }} 页</span>
            <div style="display: flex; gap: 4px">
              <button
                class="icon-btn compact"
                :disabled="page <= 1 || loadingList"
                @click="page -= 1; loadWorkbench(false)"
              >
                上一页
              </button>
              <button
                class="icon-btn compact"
                :disabled="page >= totalPages || loadingList"
                @click="page += 1; loadWorkbench(false)"
              >
                下一页
              </button>
            </div>
          </div>
        </aside>

        <!-- Right Detail Pane -->
        <main class="pacer-wf-detail">
          <div v-if="loadingDetail && !detailTicket" class="pacer-wf-empty-center">
            正在加载流程详情...
          </div>
          <div v-else-if="detailError" class="pacer-wf-empty-center">
            <div style="color: var(--prod)">{{ detailError }}</div>
            <button class="btn btn-sm" @click="loadTicketDetail(selectedTicketId)">重试</button>
          </div>
          <div v-else-if="!detailTicket" class="pacer-wf-empty-center">
            <div style="color: var(--text-muted)">在左侧选择一条工单查看完整审批流与实时执行进度</div>
          </div>

          <template v-else>
            <!-- Ticket Summary Header -->
            <div class="pacer-detail-hero">
              <div class="pacer-detail-hero-top">
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <strong style="font-size: 14.5px; font-family: var(--font-mono)">
                    #{{ detailTicket.businessKey || detailTicket.id }}
                  </strong>
                  <span class="pacer-status-pill" :class="statusClass(currentStatus)">
                    {{ statusLabel(currentStatus) }}
                  </span>
                  <span
                    class="pill"
                    :class="detailEnv === 'PROD' ? 'pill-prod' : detailEnv === 'TEST' || detailEnv === 'SIT' || detailEnv === 'UAT' ? 'pill-test' : 'pill-dev'"
                  >
                    {{ detailEnv }}
                  </span>
                  <span
                    v-if="String(detailTicket.executionWindow || '').includes('留存修改记录')"
                    class="pill pill-dev"
                  >
                    非生产免审 · 仅留存修改记录
                  </span>
                  <span v-if="detailTicket.riskLevel" class="pill pill-neutral">
                    风险: {{ detailTicket.riskLevel }}
                  </span>
                  <span v-if="isCustomPluginMode && detailRaw?.rawStatus" class="pill pill-neutral">
                    原状态: {{ detailRaw.rawStatus }}
                  </span>
                  <span v-if="detailTicket.workflowTemplateName" class="pill pill-neutral">
                    流程: {{ detailTicket.workflowTemplateName }}
                  </span>
                </div>
                <div style="display: flex; gap: 6px; align-items: center">
                  <button
                    v-if="isCustomPluginMode && selectedTicketExternalUrl"
                    class="btn btn-sm btn-primary"
                    @click="handleOpenWebTicket"
                  >
                    在外部平台查看/审批 ↗
                  </button>
                  <button
                    class="btn btn-sm"
                    :disabled="!detailSqlText.trim()"
                    :title="detailSqlText.trim() ? '将此工单 SQL 加载到新编辑器标签页' : '该工单未返回 SQL 原文'"
                    @click="handleOpenInEditor"
                  >
                    在 SQL 编辑器中打开
                  </button>
                </div>
              </div>

              <div class="pacer-detail-reason">
                {{ detailTicket.reason || '（未填写变更说明）' }}
              </div>

              <div class="pacer-detail-meta-grid">
                <span><strong>目标实例：</strong>{{ detailInstanceName }}</span>
                <span><strong>数据库：</strong>{{ detailDbName || '-' }}</span>
                <span><strong>提交人：</strong>{{ detailTicket.applicantName || detailTicket.applicantIdCard || '-' }}</span>
                <span><strong>提交时间：</strong>{{ formatTime(detailTicket.createTime) }}</span>
                <span><strong>预计影响：</strong>{{ detailBody?.affectRowsEstimate ?? selectedListItem?.affectRows ?? '-' }} 行</span>
                <span v-if="detailTicket.executionWindow">
                  <strong>计划窗口：</strong>{{ formatTime(detailTicket.executionWindow) }}
                </span>
              </div>
            </div>

            <!-- Visual Workflow Pipeline Stepper -->
            <div v-if="pipelineSteps.length > 0" class="pacer-pipeline-card">
              <div class="pacer-pipeline-title">
                <span>审批与执行流程进度</span>
                <span v-if="currentStatus === 'EXECUTING'" class="pill pill-test">
                  实时轮询追踪中 (2.5s)
                </span>
              </div>
              <div class="pacer-pipeline-track">
                <div
                  v-for="(step, idx) in pipelineSteps"
                  :key="step.key"
                  class="pacer-step-node"
                  :class="`state-${step.state}`"
                >
                  <div class="pacer-step-head">
                    <span class="pacer-step-circle">
                      <template v-if="step.state === 'done'">✓</template>
                      <template v-else-if="step.state === 'rejected'">✕</template>
                      <template v-else>{{ idx + 1 }}</template>
                    </span>
                    <span v-if="idx < pipelineSteps.length - 1" class="pacer-step-line" />
                  </div>
                  <div class="pacer-step-label">{{ step.title }}</div>
                  <div class="pacer-step-sub" :title="step.subtitle">{{ step.subtitle }}</div>
                  <div v-if="step.time" class="pacer-step-time">{{ step.time.slice(5, 16) }}</div>
                  <div v-if="step.sla && step.state === 'active'" class="pacer-step-sla">{{ step.sla }}</div>
                  <div v-if="step.comment" class="pacer-step-comment" :title="step.comment">
                    “{{ step.comment }}”
                  </div>
                </div>
              </div>
            </div>

            <!-- Role-Aware Action Bar -->
            <div
              v-if="
                detailFlags.canApprove ||
                detailFlags.canReject ||
                detailFlags.canExecuteNow ||
                detailFlags.canWithdraw ||
                detailFlags.canTerminate ||
                detailFlags.canUrge ||
                detailFlags.canResubmit ||
                detailFlags.canCancel ||
                detailFlags.canResume
              "
              class="pacer-action-strip"
            >
              <button
                v-if="detailFlags.canApprove"
                class="btn btn-sm btn-primary"
                :disabled="actionBusy"
                @click="openActionDrawer('approve')"
              >
                通过审批
              </button>
              <button
                v-if="detailFlags.canReject"
                class="btn btn-sm pacer-btn-danger"
                :disabled="actionBusy"
                @click="openActionDrawer('reject')"
              >
                驳回工单
              </button>
              <button
                v-if="detailFlags.canExecuteNow"
                class="btn btn-sm btn-primary"
                :disabled="actionBusy"
                @click="runAction('execute_now')"
              >
                立即执行
              </button>
              <button
                v-if="detailFlags.canUrge"
                class="btn btn-sm"
                :disabled="actionBusy"
                @click="openActionDrawer('urge')"
              >
                催办提醒
              </button>
              <button
                v-if="detailFlags.canWithdraw"
                class="btn btn-sm"
                :disabled="actionBusy"
                @click="runAction('withdraw')"
              >
                撤回工单
              </button>
              <button
                v-if="detailFlags.canResubmit"
                class="btn btn-sm btn-primary"
                :disabled="actionBusy"
                @click="openActionDrawer('resubmit')"
              >
                修改并重新提交
              </button>
              <button
                v-if="detailFlags.canCancel"
                class="btn btn-sm pacer-btn-danger"
                :disabled="actionBusy"
                @click="runAction('cancel')"
              >
                取消正在执行
              </button>
              <button
                v-if="detailFlags.canResume"
                class="btn btn-sm btn-primary"
                :disabled="actionBusy"
                @click="runAction('resume')"
              >
                断点续跑
              </button>
              <button
                v-if="detailFlags.canResume"
                class="btn btn-sm"
                :disabled="actionBusy"
                @click="runAction('skip_and_resume')"
              >
                跳过失败句续跑
              </button>
              <button
                v-if="detailFlags.canTerminate"
                class="btn btn-sm pacer-btn-danger"
                :disabled="actionBusy"
                @click="openActionDrawer('terminate')"
              >
                强制终止
              </button>
            </div>

            <!-- Inline Action Drawer -->
            <div v-if="actionDrawer" class="pacer-inline-drawer">
              <template v-if="actionDrawer === 'approve'">
                <div class="pacer-drawer-title">审批通过设置</div>
                <div class="pacer-drawer-row">
                  <label class="form-label" style="margin: 0">执行方式</label>
                  <select v-model="approveExecMode" class="field" style="width: 210px">
                    <option value="IMMEDIATE">审批通过后立即执行</option>
                    <option value="SCHEDULED">预约定时窗口执行</option>
                    <option value="CANARY_BATCH">分批灰度安全执行</option>
                    <option value="MANUAL_DBA">DBA 线下人工执行回填</option>
                  </select>
                  <input
                    v-if="approveExecMode === 'SCHEDULED'"
                    v-model="approveScheduledTime"
                    type="datetime-local"
                    class="field"
                    style="width: 210px"
                  />
                  <template v-if="approveExecMode === 'CANARY_BATCH'">
                    <input
                      v-model.number="approveBatchSize"
                      type="number"
                      min="10"
                      class="field"
                      style="width: 96px"
                      title="每批行数"
                      placeholder="批大小"
                    />
                    <input
                      v-model.number="approveIntervalMs"
                      type="number"
                      min="50"
                      class="field"
                      style="width: 96px"
                      title="批次间隔 ms"
                      placeholder="间隔 ms"
                    />
                  </template>
                </div>
                <input
                  v-model="actionComment"
                  class="field"
                  placeholder="审批意见（选填，例如：已核对索引与影响行数，同意执行）"
                />
                <div class="pacer-drawer-btns">
                  <button class="btn btn-sm" @click="actionDrawer = null">取消</button>
                  <button class="btn btn-sm btn-primary" :disabled="actionBusy" @click="runAction('approve')">
                    {{ actionBusy ? '提交中...' : '确认审批通过' }}
                  </button>
                </div>
              </template>

              <template v-else-if="actionDrawer === 'reject' || actionDrawer === 'terminate' || actionDrawer === 'urge'">
                <div class="pacer-drawer-title">
                  {{
                    actionDrawer === 'reject'
                      ? '填写驳回原因'
                      : actionDrawer === 'terminate'
                        ? '填写强制终止原因'
                        : '发送催办附言（选填）'
                  }}
                </div>
                <input
                  v-model="actionComment"
                  class="field"
                  :placeholder="
                    actionDrawer === 'reject'
                      ? '请说明需修改的问题（如缺少 WHERE 条件或需拆分大事务）...'
                      : actionDrawer === 'terminate'
                        ? '请输入终止原因...'
                        : '例如：线上紧急修复，麻烦优先审批'
                  "
                />
                <div class="pacer-drawer-btns">
                  <button class="btn btn-sm" @click="actionDrawer = null">取消</button>
                  <button
                    class="btn btn-sm"
                    :class="actionDrawer === 'urge' ? 'btn-primary' : 'pacer-btn-danger'"
                    :disabled="actionBusy"
                    @click="runAction(actionDrawer)"
                  >
                    {{ actionBusy ? '处理中...' : '确认提交' }}
                  </button>
                </div>
              </template>

              <template v-else-if="actionDrawer === 'resubmit'">
                <div class="pacer-drawer-title">修改工单并重新进入审批流程</div>
                <input v-model="resubmitReason" class="field" placeholder="更新后的变更说明..." />
                <textarea
                  v-model="resubmitSql"
                  class="field"
                  rows="5"
                  style="font-family: var(--font-mono); font-size: 11.5px"
                  placeholder="修正后的 SQL 脚本..."
                />
                <textarea
                  v-model="resubmitRollbackSql"
                  class="field"
                  rows="2"
                  style="font-family: var(--font-mono); font-size: 11.5px"
                  placeholder="回滚 SQL（选填）..."
                />
                <div class="pacer-drawer-btns">
                  <button class="btn btn-sm" @click="actionDrawer = null">取消</button>
                  <button class="btn btn-sm btn-primary" :disabled="actionBusy" @click="runAction('resubmit')">
                    {{ actionBusy ? '重新提交中...' : '重新提交审批' }}
                  </button>
                </div>
              </template>
            </div>

            <!-- Detail Content Sub-Tabs -->
            <div class="pacer-detail-tabs">
              <button
                class="pacer-detail-tab"
                :class="{ active: detailTab === 'overview' }"
                @click="detailTab = 'overview'"
              >
                执行进度与逐句结果
                <span v-if="statementResults.length > 0" class="pacer-cnt">{{ statementResults.length }}</span>
              </button>
              <button
                class="pacer-detail-tab"
                :class="{ active: detailTab === 'reviews' }"
                @click="detailTab = 'reviews'"
              >
                PR 行级批注与原地重提
                <span v-if="prReviewComments.length > 0" class="pacer-cnt" :class="{ hot: openPrCommentCount > 0 }">
                  {{ prReviewComments.length }}
                </span>
              </button>
              <button
                class="pacer-detail-tab"
                :class="{ active: detailTab === 'sql' }"
                @click="detailTab = 'sql'"
              >
                变更 SQL
              </button>
              <button
                class="pacer-detail-tab"
                :class="{ active: detailTab === 'rollback' }"
                @click="detailTab = 'rollback'"
              >
                回滚方案
              </button>
              <button
                class="pacer-detail-tab"
                :class="{ active: detailTab === 'timeline' }"
                @click="detailTab = 'timeline'"
              >
                全流程日志时间线
                <span v-if="operationLogs.length > 0" class="pacer-cnt">{{ operationLogs.length }}</span>
              </button>
            </div>

            <!-- Tab Content Body -->
            <div class="pacer-detail-content">
              <!-- 1. Execution Progress & Statement Table -->
              <template v-if="detailTab === 'overview'">
                <div
                  v-if="executionProgressStats.total > 0 || currentStatus === 'EXECUTING' || currentStatus === 'EXECUTED'"
                  class="pacer-exec-progress-box"
                >
                  <div class="pacer-exec-head">
                    <strong>
                      执行进度：{{ executionProgressStats.completed }} / {{ executionProgressStats.total || 1 }} 条语句 ({{ executionProgressStats.pct }}%)
                    </strong>
                    <span v-if="executionProgressStats.failed > 0" class="pill pill-prod">
                      失败 {{ executionProgressStats.failed }} 条
                    </span>
                  </div>
                  <div class="pacer-progress-bar">
                    <div
                      class="pacer-progress-fill"
                      :class="statusClass(currentStatus)"
                      :style="{ width: `${executionProgressStats.pct}%` }"
                    />
                  </div>
                </div>

                <div v-if="statementResults.length > 0" class="pacer-stmt-table-wrap">
                  <table class="designer-table">
                    <thead>
                      <tr>
                        <th style="width: 42px">#</th>
                        <th>执行 SQL</th>
                        <th style="width: 82px">状态</th>
                        <th style="width: 74px; text-align: right">影响行数</th>
                        <th style="width: 78px; text-align: right">耗时</th>
                        <th>执行消息</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="(sr, idx) in statementResults" :key="String(sr.id ?? idx)">
                        <td>{{ sr.statementIndex ?? idx + 1 }}</td>
                        <td
                          style="font-family: var(--font-mono); font-size: 11px; max-width: 280px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap"
                          :title="String(sr.sqlText ?? sr.sqlSnippet ?? '')"
                        >
                          {{ sr.sqlText ?? sr.sqlSnippet ?? '-' }}
                        </td>
                        <td>
                          <span
                            class="pill"
                            :class="
                              String(sr.status ?? '').toUpperCase() === 'SUCCESS' ||
                              String(sr.status ?? '').toUpperCase() === 'EXECUTED'
                                ? 'pill-dev'
                                : String(sr.status ?? '').toUpperCase() === 'FAILED' ||
                                    String(sr.status ?? '').toUpperCase() === 'ERROR'
                                  ? 'pill-prod'
                                  : 'pill-test'
                            "
                          >
                            {{ sr.status || 'PENDING' }}
                          </span>
                        </td>
                        <td style="text-align: right; font-variant-numeric: tabular-nums">
                          {{ sr.affectedRows ?? sr.affectRows ?? '-' }}
                        </td>
                        <td style="text-align: right; font-variant-numeric: tabular-nums">
                          {{ sr.durationMs !== undefined && sr.durationMs !== null ? `${sr.durationMs} ms` : '-' }}
                        </td>
                        <td style="font-size: 11px; color: var(--text-secondary)">
                          {{ sr.errorMessage || sr.message || '-' }}
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>

                <div v-else class="pacer-empty-sub">
                  <template v-if="currentStatus === 'AUDITING' || currentStatus === 'PENDING_APPROVAL'">
                    该工单正处于审批阶段，待所有审批节点通过后将按策略自动/手动执行，届时此处将展示逐句执行状态。
                  </template>
                  <template v-else-if="currentStatus === 'APPROVED'">
                    工单已全部审批通过，等待进入执行窗口或由授权人员点击「立即执行」。
                  </template>
                  <template v-else>
                    暂无逐句执行明细记录。可切换上方「变更 SQL」或「全流程日志时间线」查看更多信息。
                  </template>
                </div>
              </template>

              <!-- 1.5. PR Line-Level SQL Review Comments & In-Place Resubmit -->
              <template v-else-if="detailTab === 'reviews'">
                <div class="pacer-pr-banner">
                  <div>
                    <strong>审批人 PR 行级 SQL 批注 ({{ prReviewComments.length }} 条 · 待处理 {{ openPrCommentCount }} 条)</strong>
                    <span style="margin-left: 8px; font-size: 11px; color: var(--text-secondary)">
                      桌面端直接逐行对照批注修改 SQL，无需切换浏览器即可一键重新提交审批
                    </span>
                  </div>
                  <button class="btn btn-sm" @click="showInlineDiff = !showInlineDiff">
                    {{ showInlineDiff ? '隐藏修订统计' : `修订变更 (${inlineChangedLineCount} 行)` }}
                  </button>
                </div>

                <!-- Annotated Line-by-Line SQL Reader -->
                <div class="pacer-pr-code-box">
                  <template v-for="(lineText, idx) in numberedSqlLines" :key="idx">
                    <div
                      class="pacer-pr-line"
                      :class="{
                        annotated: commentsAtLine(idx + 1).length > 0,
                        focused: activeReviewLine === idx + 1,
                      }"
                    >
                      <span class="pacer-pr-lno">{{ idx + 1 }}</span>
                      <code class="pacer-pr-ltext">{{ lineText || ' ' }}</code>
                    </div>
                    <div
                      v-for="cmt in commentsAtLine(idx + 1)"
                      :key="cmt.id"
                      class="pacer-pr-comment-card"
                      :class="{ resolved: cmt.status === 'RESOLVED' }"
                    >
                      <div class="pacer-pr-cmt-head">
                        <span class="pill" :class="cmt.status === 'OPEN' ? 'pill-test' : 'pill-dev'">
                          {{ cmt.status === 'OPEN' ? '待修订' : '已解决' }}
                        </span>
                        <strong>{{ cmt.authorName }}</strong>
                        <span class="pacer-pr-cmt-meta">
                          L{{ cmt.lineNumber }}<template v-if="cmt.endLineNumber > cmt.lineNumber">-L{{ cmt.endLineNumber }}</template>
                          · Rev #{{ cmt.revisionNo }} · {{ cmt.createdAt }}
                        </span>
                        <button
                          type="button"
                          class="cell-inline-btn"
                          style="margin-left: auto"
                          @click="focusCommentForInplaceEdit(cmt)"
                        >
                          定位修订
                        </button>
                      </div>
                      <div class="pacer-pr-cmt-body">{{ cmt.content }}</div>
                    </div>
                  </template>
                </div>

                <div v-if="prReviewComments.length === 0" class="pacer-empty-sub" style="padding: 10px">
                  当前工单暂无审批人行级批注；仍可直接在下方原地编辑 SQL 并重新提交审批。
                </div>

                <!-- In-Place SQL Edit & One-Click Resubmit -->
                <div class="pacer-inline-drawer" style="border-color: var(--border)">
                  <div class="pacer-drawer-title">原地编辑 SQL 并一键重新提交审批（免切浏览器）</div>
                  <input v-model="inlineEditReason" class="field" placeholder="本次修订说明（如：已按第 4 行批注补充索引过滤条件）" />
                  <textarea
                    v-model="inlineEditSql"
                    class="field"
                    rows="5"
                    style="font-family: var(--font-mono); font-size: 11.5px"
                    placeholder="在此直接修正变更 SQL..."
                  />
                  <textarea
                    v-model="inlineEditRollbackSql"
                    class="field"
                    rows="2"
                    style="font-family: var(--font-mono); font-size: 11.5px"
                    placeholder="配套更新回滚 SQL（选填）..."
                  />
                  <div v-if="showInlineDiff" style="font-size: 11px; color: var(--text-secondary)">
                    相对原工单 SQL 共修改 <b>{{ inlineChangedLineCount }}</b> 行。
                  </div>
                  <div class="pacer-drawer-btns">
                    <button class="btn btn-sm" @click="inlineEditSql = detailSqlText; inlineEditRollbackSql = detailRollbackSqlText">
                      还原为工单原 SQL
                    </button>
                    <button class="btn btn-sm" :disabled="!inlineEditSql.trim()" @click="bookmarkCurrentTicketSql">
                      收藏到两端常用 SQL
                    </button>
                    <button
                      class="btn btn-sm btn-primary"
                      :disabled="actionBusy || !inlineEditSql.trim() || isCustomPluginMode"
                      @click="submitInplacePrRevision"
                    >
                      {{ actionBusy ? '重新提交中...' : '原地重提审批' }}
                    </button>
                  </div>
                </div>
              </template>

              <!-- 2. SQL Viewer -->
              <template v-else-if="detailTab === 'sql'">
                <div class="pacer-code-toolbar">
                  <span style="font-size: 11.5px; color: var(--text-secondary)">工单变更 SQL 正文</span>
                  <div style="display: flex; gap: 6px">
                    <button class="btn btn-sm" @click="copyText(detailSqlText, '变更 SQL')">复制 SQL</button>
                    <button class="btn btn-sm btn-primary" @click="handleOpenInEditor">载入编辑器</button>
                  </div>
                </div>
                <pre class="pacer-code-block">{{ detailSqlText || '（无内联 SQL 文本，可能通过大文件附件存储）' }}</pre>
              </template>

              <!-- 3. Rollback Viewer -->
              <template v-else-if="detailTab === 'rollback'">
                <div class="pacer-code-toolbar">
                  <span style="font-size: 11.5px; color: var(--text-secondary)">回滚 SQL 方案</span>
                  <div style="display: flex; gap: 6px">
                    <button
                      v-if="detailRollbackSqlText.trim()"
                      class="btn btn-sm"
                      @click="copyText(detailRollbackSqlText, '回滚 SQL')"
                    >
                      复制回滚 SQL
                    </button>
                    <button
                      v-if="detailRollbackSqlText.trim()"
                      class="btn btn-sm btn-primary"
                      @click="handleSubmitRollbackAsNewTicket"
                    >
                      以此回滚 SQL 提交新工单
                    </button>
                  </div>
                </div>
                <pre class="pacer-code-block">{{ detailRollbackSqlText || '未附带自定义回滚 SQL。' }}</pre>
              </template>

              <!-- 4. Operation Logs Timeline -->
              <template v-else>
                <div v-if="operationLogs.length === 0" class="pacer-empty-sub">
                  暂无操作日志记录
                </div>
                <div v-else class="pacer-timeline">
                  <div
                    v-for="(log, idx) in operationLogs"
                    :key="String(log.id ?? idx)"
                    class="pacer-tl-item"
                  >
                    <div class="pacer-tl-dot" />
                    <div class="pacer-tl-card">
                      <div class="pacer-tl-head">
                        <strong>{{ log.operationType || log.action || '流程动作' }}</strong>
                        <span v-if="log.nodeName" class="pill pill-neutral">{{ log.nodeName }}</span>
                        <span style="margin-left: auto; font-size: 11px; color: var(--text-muted)">
                          {{ formatTime(log.createdTime ?? log.createTime) }}
                        </span>
                      </div>
                      <div class="pacer-tl-body">
                        <span style="font-weight: 500">{{ log.operatorName || log.operatorIdCard || '系统' }}</span>
                        <span v-if="log.comment"> · {{ log.comment }}</span>
                      </div>
                    </div>
                  </div>
                </div>
              </template>
            </div>
          </template>
        </main>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pacer-wf-modal {
  width: min(1180px, 96vw);
  height: min(820px, 90vh);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.pacer-wf-header {
  flex-shrink: 0;
  gap: 10px;
}
.pacer-wf-header-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.pacer-wf-title {
  font-weight: 600;
  font-size: 13.5px;
}
.pacer-wf-header-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.pacer-wf-empty-center {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 28px;
}
.pacer-wf-body {
  flex: 1;
  min-height: 0;
  display: flex;
  overflow: hidden;
}
.pacer-wf-sidebar {
  width: 348px;
  flex-shrink: 0;
  border-right: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  min-height: 0;
}
.pacer-wf-scope-tabs {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 4px;
  padding: 8px 10px 6px;
  border-bottom: 1px solid var(--border-subtle);
}
.pacer-scope-tab {
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  border-radius: 7px;
  padding: 5px 6px;
  font-size: 11.5px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
}
.pacer-scope-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.pacer-scope-tab.active {
  background: var(--bg-elevated);
  border-color: var(--border);
  color: var(--text-primary);
  font-weight: 600;
  box-shadow: var(--shadow-card);
}
.pacer-cnt {
  padding: 0 5px;
  border-radius: 999px;
  background: var(--bg-control);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
.pacer-cnt.hot {
  background: var(--prod);
  color: #fff;
}
.pacer-wf-filters {
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  border-bottom: 1px solid var(--border-subtle);
}
.pacer-wf-filter-row {
  display: flex;
  gap: 6px;
}
.pacer-wf-err {
  margin: 8px 10px 0;
  padding: 7px 9px;
  border-radius: 7px;
  font-size: 11.5px;
  background: var(--prod-bg);
  color: var(--prod);
}
.pacer-wf-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pacer-wf-list-empty {
  text-align: center;
  padding: 36px 14px;
  font-size: 12px;
  color: var(--text-muted);
}
.pacer-ticket-card {
  width: 100%;
  text-align: left;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--bg-elevated);
  padding: 9px 10px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 5px;
  transition: border-color 0.14s ease, background 0.14s ease;
}
.pacer-ticket-card:hover {
  border-color: var(--border-strong);
}
.pacer-ticket-card.selected {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.pacer-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}
.pacer-card-key {
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.pacer-approve-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--prod);
  flex-shrink: 0;
}
.pacer-card-badges {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.pacer-status-pill {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
  white-space: nowrap;
}
.pacer-status-pill.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
}
.pacer-status-pill.tone-warn {
  background: var(--test-bg);
  color: var(--test);
}
.pacer-status-pill.tone-running {
  background: rgba(0, 122, 255, 0.18);
  color: var(--accent);
}
.pacer-status-pill.tone-success {
  background: var(--dev-bg);
  color: var(--dev);
}
.pacer-status-pill.tone-danger {
  background: var(--prod-bg);
  color: var(--prod);
}
.pacer-status-pill.tone-muted {
  background: var(--bg-control);
  color: var(--text-secondary);
}
.pacer-card-reason {
  font-size: 12px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-card-meta {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 11px;
  color: var(--text-secondary);
}
.pacer-card-progress-row {
  display: flex;
  justify-content: space-between;
  gap: 6px;
  font-size: 10.5px;
  color: var(--text-muted);
}
.pacer-card-stage {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-card-time {
  flex-shrink: 0;
  font-variant-numeric: tabular-nums;
}
.pacer-mini-bar {
  height: 3px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}
.pacer-mini-bar-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
}
.pacer-mini-bar-fill.tone-success {
  background: var(--dev);
}
.pacer-mini-bar-fill.tone-danger {
  background: var(--prod);
}
.pacer-wf-pager {
  flex-shrink: 0;
  padding: 7px 10px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-muted);
}

/* Right Detail Pane */
.pacer-wf-detail {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow-y: auto;
  padding: 14px 16px;
  gap: 12px;
  background: var(--bg-editor);
}
.pacer-detail-hero {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pacer-detail-hero-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.pacer-detail-reason {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
  line-height: 1.45;
}
.pacer-detail-meta-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  font-size: 11.5px;
  color: var(--text-secondary);
}
.pacer-pipeline-card {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-pipeline-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 600;
}
.pacer-pipeline-track {
  display: flex;
  align-items: flex-start;
  overflow-x: auto;
  padding-bottom: 4px;
}
.pacer-step-node {
  flex: 1;
  min-width: 124px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding-right: 10px;
}
.pacer-step-head {
  display: flex;
  align-items: center;
  margin-bottom: 3px;
}
.pacer-step-circle {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
  flex-shrink: 0;
  background: var(--bg-control);
  color: var(--text-secondary);
  border: 1.5px solid var(--border-strong);
}
.pacer-step-node.state-done .pacer-step-circle {
  background: var(--dev);
  border-color: var(--dev);
  color: #fff;
}
.pacer-step-node.state-active .pacer-step-circle {
  background: var(--accent);
  border-color: var(--accent);
  color: #fff;
  box-shadow: 0 0 0 4px var(--accent-soft);
}
.pacer-step-node.state-rejected .pacer-step-circle {
  background: var(--prod);
  border-color: var(--prod);
  color: #fff;
}
.pacer-step-line {
  flex: 1;
  height: 2px;
  margin-left: 6px;
  background: var(--border);
}
.pacer-step-node.state-done .pacer-step-line {
  background: var(--dev);
}
.pacer-step-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}
.pacer-step-sub {
  font-size: 11px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-step-time {
  font-size: 10.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.pacer-step-sla {
  display: inline-block;
  align-self: flex-start;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--test-bg);
  color: var(--test);
  font-size: 10px;
}
.pacer-step-comment {
  font-size: 10.5px;
  color: var(--text-secondary);
  font-style: italic;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-action-strip {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.pacer-btn-danger {
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.35);
}
.pacer-btn-danger:hover {
  background: var(--prod-bg);
}
.pacer-inline-drawer {
  padding: 11px 13px;
  border-radius: 10px;
  border: 1px solid var(--accent);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pacer-drawer-title {
  font-size: 12px;
  font-weight: 600;
}
.pacer-drawer-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.pacer-drawer-btns {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}
.pacer-detail-tabs {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--border);
  padding-bottom: 2px;
}
.pacer-detail-tab {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 6px 11px;
  font-size: 12px;
  cursor: pointer;
  border-bottom: 2px solid transparent;
  margin-bottom: -3px;
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.pacer-detail-tab.active {
  color: var(--accent);
  border-bottom-color: var(--accent);
  font-weight: 600;
}
.pacer-detail-content {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-exec-progress-box {
  padding: 10px 12px;
  border-radius: 9px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.pacer-exec-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
}
.pacer-progress-bar {
  height: 7px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}
.pacer-progress-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
  transition: width 0.25s ease;
}
.pacer-progress-fill.tone-success {
  background: var(--dev);
}
.pacer-progress-fill.tone-danger {
  background: var(--prod);
}
.pacer-stmt-table-wrap {
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: auto;
  max-height: 260px;
}
.pacer-empty-sub {
  padding: 20px 14px;
  border-radius: 9px;
  border: 1px dashed var(--border);
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
}
.pacer-code-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.pacer-code-block {
  margin: 0;
  padding: 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 300px;
  overflow: auto;
}
.pacer-timeline {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-left: 12px;
  border-left: 2px solid var(--border);
  margin-left: 6px;
}
.pacer-tl-item {
  position: relative;
}
.pacer-tl-dot {
  position: absolute;
  left: -17px;
  top: 10px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--accent);
}
.pacer-tl-card {
  padding: 8px 11px;
  border-radius: 8px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.pacer-tl-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}
.pacer-tl-body {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.pacer-top-drawer {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex-shrink: 0;
}
.pacer-fav-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
  max-height: 150px;
  overflow-y: auto;
}
.pacer-fav-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 8px;
  border-radius: 6px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  font-size: 11.5px;
}
.pacer-fav-sql {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 380px;
}
.pacer-pr-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}
.pacer-pr-code-box {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
  max-height: 220px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
}
.pacer-pr-line {
  display: flex;
  align-items: baseline;
  gap: 10px;
  padding: 2px 10px;
  line-height: 1.5;
}
.pacer-pr-line.annotated {
  background: color-mix(in srgb, var(--test) 12%, transparent);
}
.pacer-pr-line.focused {
  background: var(--accent-soft);
}
.pacer-pr-lno {
  width: 28px;
  text-align: right;
  color: var(--text-muted);
  user-select: none;
  flex-shrink: 0;
}
.pacer-pr-ltext {
  white-space: pre-wrap;
  word-break: break-word;
}
.pacer-pr-comment-card {
  margin: 4px 10px 6px 38px;
  padding: 7px 10px;
  border-radius: 7px;
  border: 1px solid var(--test);
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-family: inherit;
}
.pacer-pr-comment-card.resolved {
  border-color: var(--dev);
  opacity: 0.78;
}
.pacer-pr-cmt-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
}
.pacer-pr-cmt-meta {
  font-size: 10.5px;
  color: var(--text-muted);
}
.pacer-pr-cmt-body {
  font-size: 12px;
  color: var(--text-primary);
  line-height: 1.45;
}
</style>
