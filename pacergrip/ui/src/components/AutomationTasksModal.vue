<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  automationCatchUpMissedRuns,
  automationDeleteTask,
  automationListLogs,
  automationListTasks,
  automationRunTask,
  automationSaveTask,
  automationTestWebhook,
  getTrayResidentStatus,
  isNativeRuntime,
  listDatabases,
  pickQueryExportPath,
  pickSaveFilePath,
  pickSaveSqlDumpPath,
  pickSqlScriptFile,
  setTrayResidentPolicy,
  type AutomationCatchUpResultDto,
  type AutomationRunLogDto,
  type AutomationTaskDto,
  type ConnectionProfile,
  type DatabaseMeta,
  type TrayResidentStatusDto,
  type WebhookTestResultDto,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';

type TaskKind = AutomationTaskDto['kind'] | 'data_sync' | 'data_dictionary';

interface TaskConfigForm {
  // query_export
  sql: string;
  exportFormat: 'csv' | 'json' | 'xlsx';
  outputPath: string;
  // sql_backup
  backupMode: 'both' | 'schema_only' | 'data_only';
  gzip: boolean;
  includeDropTable: boolean;
  batchInsertSize: number;
  // schema_diff / data_transfer / data_sync
  targetProfileId: string;
  targetDbName: string;
  tablesText: string;
  includeIndexes: boolean;
  includeForeignKeys: boolean;
  syncMode: 'diff_only' | 'upsert' | 'full_sync';
  // data_dictionary
  dictFormat: 'html' | 'markdown';
  dictIncludePiiBadges: boolean;
  // sql_script
  scriptFilePath: string;
  continueOnError: boolean;
  useTransaction: boolean;
}

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const TASK_KIND_META: Array<{ kind: TaskKind; label: string; desc: string }> = [
  { kind: 'query_export', label: '查询定时导出', desc: '定时执行 SQL 查询并导出为 CSV / JSON / Excel' },
  { kind: 'sql_backup', label: '定时备份', desc: '按计划备份整库或指定表为 .sql / .sql.gz' },
  { kind: 'schema_diff', label: '整库结构巡检', desc: '定期对比源库与目标库表结构并生成差异报告' },
  { kind: 'data_transfer', label: '跨库数据同步', desc: '定时将源库表数据增量或全量同步至目标库' },
  { kind: 'data_sync', label: '定时数据同步对账', desc: '按计划对比源库与目标库行级差异并执行增量 Upsert 或全量同步' },
  { kind: 'data_dictionary', label: '定时数据字典归档', desc: '定时导出整库表、字段、索引与敏感字段标记的 HTML / Markdown 数据字典' },
  { kind: 'sql_script', label: 'SQL 脚本批处理', desc: '自动执行维护 SQL 脚本或本地脚本文件' },
];

const CRON_PRESETS = [
  { label: '每小时整点', cron: '0 * * * *' },
  { label: '每天凌晨 02:00', cron: '0 2 * * *' },
  { label: '每天 08:30', cron: '30 8 * * *' },
  { label: '每周一 03:00', cron: '0 3 * * 1' },
  { label: '每月 1 日 04:00', cron: '0 4 1 * *' },
];

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});

const tasks = ref<AutomationTaskDto[]>([]);
const selectedTaskId = ref<string | null>(null);
const filterText = ref('');
const loadingList = ref(false);
const saving = ref(false);
const runningTaskId = ref<string | null>(null);
const confirmDeleteId = ref<string | null>(null);
const errorMsg = ref('');
const runLogs = ref<AutomationRunLogDto[]>([]);
const logsLoading = ref(false);
const logScope = ref<'selected' | 'all'>('selected');
const testingWebhook = ref(false);
const webhookTestResult = ref<WebhookTestResultDto | null>(null);

// Tray Daemon Silent Resident Toggle & Missed-Schedule Catch-Up
const TRAY_DAEMON_LS_KEY = 'pacer.automation.trayDaemonSilent';
const trayDaemonSilent = ref<boolean>(
  typeof localStorage !== 'undefined' && localStorage.getItem(TRAY_DAEMON_LS_KEY) === '1',
);
const trayStatus = ref<TrayResidentStatusDto | null>(null);
const trayBusy = ref(false);
const catchUpPolicy = ref<'run_latest_once' | 'skip'>('run_latest_once');
const catchUpBusy = ref(false);
const catchUpResult = ref<AutomationCatchUpResultDto | null>(null);

const trayStatusBadgeLabel = computed(() => {
  if (!trayStatus.value) return '托盘状态检测中...';
  if (!trayStatus.value.platformSupported) return '当前平台不支持托盘';
  return trayStatus.value.trayInitialized ? '系统托盘已就绪' : '系统托盘未初始化';
});

const trayStatusBadgeClass = computed(() => {
  if (!trayStatus.value) return 'tray-pending';
  if (!trayStatus.value.platformSupported) return 'tray-unsupported';
  return trayStatus.value.trayInitialized ? 'tray-ready' : 'tray-pending';
});

function persistTrayFallback(enabled: boolean) {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(TRAY_DAEMON_LS_KEY, enabled ? '1' : '0');
    }
  } catch {
    // ignore storage quota errors
  }
}

async function refreshTrayResidentStatus(silent = true) {
  trayBusy.value = true;
  try {
    const status = await getTrayResidentStatus();
    trayStatus.value = status;
    trayDaemonSilent.value = status.keepInTrayEnabled;
    persistTrayFallback(status.keepInTrayEnabled);
    if (!silent) {
      emit('notify', status.summary || '已刷新系统托盘常驻状态');
    }
  } catch (err) {
    if (!silent) {
      emit('notify', `读取系统托盘状态失败：${String(err)}`, true);
    }
  } finally {
    trayBusy.value = false;
  }
}

async function toggleTrayDaemonSilent() {
  const desired = trayDaemonSilent.value;
  trayBusy.value = true;
  try {
    const updated = await setTrayResidentPolicy(desired);
    trayStatus.value = updated;
    trayDaemonSilent.value = updated.keepInTrayEnabled;
    persistTrayFallback(updated.keepInTrayEnabled);
    emit(
      'notify',
      updated.summary ||
        (updated.keepInTrayEnabled
          ? '已开启托盘静默常驻守护：关闭主窗口时将在系统托盘静默运行 Cron 定时任务'
          : '已关闭托盘静默常驻守护'),
    );
  } catch (err) {
    persistTrayFallback(desired);
    emit('notify', `更新系统托盘常驻策略失败，已写入本地配置兜底：${String(err)}`, true);
  } finally {
    trayBusy.value = false;
  }
}

async function runMissedCatchUp(dryRun: boolean) {
  catchUpBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await automationCatchUpMissedRuns({
      nowEpochMs: Date.now(),
      policy: catchUpPolicy.value,
      dryRun,
    });
    catchUpResult.value = res;
    if (!dryRun) {
      await loadTasks();
    }
    emit(
      'notify',
      dryRun
        ? `错失计划预检完成：扫描 ${res.checkedTasks} 项，发现 ${res.missedTasks} 项错失`
        : `错失计划补跑完成：执行 ${res.executedCount} 项任务（${res.summary}）`,
    );
  } catch (err) {
    errorMsg.value = `错失计划补跑检查失败：${String(err)}`;
  } finally {
    catchUpBusy.value = false;
  }
}

const WEBHOOK_KIND_OPTIONS: Array<{
  value: NonNullable<AutomationTaskDto['webhookKind']>;
  label: string;
}> = [
  { value: 'feishu', label: '飞书机器人' },
  { value: 'dingtalk', label: '钉钉机器人' },
  { value: 'wecom', label: '企业微信机器人' },
  { value: 'generic', label: '自定义 JSON Webhook' },
];

const draft = reactive<{
  id: string;
  name: string;
  kind: TaskKind;
  profileId: string;
  dbName: string;
  enabled: boolean;
  scheduleCron: string;
  lastRunAt: string | null;
  lastStatus: string;
  lastMessage: string | null;
  webhookUrl: string;
  webhookKind: NonNullable<AutomationTaskDto['webhookKind']>;
  notifyOn: NonNullable<AutomationTaskDto['notifyOn']>;
}>({
  id: '',
  name: '',
  kind: 'query_export',
  profileId: '',
  dbName: '',
  enabled: true,
  scheduleCron: '0 2 * * *',
  lastRunAt: null,
  lastStatus: 'never',
  lastMessage: null,
  webhookUrl: '',
  webhookKind: 'feishu',
  notifyOn: 'failure',
});

const cfg = reactive<TaskConfigForm>({
  sql: 'SELECT * FROM users LIMIT 1000;',
  exportFormat: 'csv',
  outputPath: '',
  backupMode: 'both',
  gzip: true,
  includeDropTable: true,
  batchInsertSize: 200,
  targetProfileId: '',
  targetDbName: '',
  tablesText: '',
  includeIndexes: true,
  includeForeignKeys: true,
  syncMode: 'upsert',
  dictFormat: 'html',
  dictIncludePiiBadges: true,
  scriptFilePath: '',
  continueOnError: false,
  useTransaction: true,
});

const srcDbs = ref<DatabaseMeta[]>([]);
const tgtDbs = ref<DatabaseMeta[]>([]);

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const filteredTasks = computed(() => {
  const q = filterText.value.trim().toLowerCase();
  if (!q) return tasks.value;
  return tasks.value.filter(
    (t) =>
      t.name.toLowerCase().includes(q) ||
      taskKindLabel(t.kind).toLowerCase().includes(q) ||
      (t.dbName ?? '').toLowerCase().includes(q),
  );
});

const enabledTaskCount = computed(() => tasks.value.filter((t) => t.enabled).length);

const selectedTaskLogs = computed(() =>
  logScope.value === 'selected' && selectedTaskId.value
    ? runLogs.value.filter((l) => l.taskId === selectedTaskId.value)
    : runLogs.value,
);

function taskKindLabel(kind: TaskKind): string {
  return TASK_KIND_META.find((m) => m.kind === kind)?.label ?? kind;
}

function describeCron(cron: string): { valid: boolean; text: string } {
  const parts = cron.trim().split(/\s+/);
  if (parts.length !== 5) {
    return { valid: false, text: '标准 Cron 需包含 5 段（分 时 日 月 周），例如 0 2 * * *' };
  }
  const preset = CRON_PRESETS.find((p) => p.cron === cron.trim());
  if (preset) return { valid: true, text: `计划周期：${preset.label}` };
  const [min, hr, dom, mon, dow] = parts;
  if (hr === '*' && dom === '*' && mon === '*' && dow === '*') {
    return { valid: true, text: `每小时第 ${min} 分钟触发` };
  }
  if (dom === '*' && mon === '*' && dow === '*') {
    return { valid: true, text: `每天 ${hr.padStart(2, '0')}:${min.padStart(2, '0')} 触发` };
  }
  return { valid: true, text: `Cron (${min} ${hr} ${dom} ${mon} ${dow}) 格式有效` };
}

const cronHint = computed(() => describeCron(draft.scheduleCron));

async function fetchDbsCached(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) return props.databasesByProfile[profileId];
  if (localDbs[profileId]?.length) return localDbs[profileId];
  const dbs = await listDatabases(profileId).catch(() => []);
  localDbs[profileId] = dbs;
  return dbs;
}

function resetConfigDefaults() {
  cfg.sql = 'SELECT * FROM users LIMIT 1000;';
  cfg.exportFormat = 'csv';
  cfg.outputPath = '';
  cfg.backupMode = 'both';
  cfg.gzip = true;
  cfg.includeDropTable = true;
  cfg.batchInsertSize = 200;
  cfg.targetProfileId = sqlConnections.value[1]?.id ?? sqlConnections.value[0]?.id ?? '';
  cfg.targetDbName = '';
  cfg.tablesText = '';
  cfg.includeIndexes = true;
  cfg.includeForeignKeys = true;
  cfg.syncMode = 'upsert';
  cfg.dictFormat = 'html';
  cfg.dictIncludePiiBadges = true;
  cfg.scriptFilePath = '';
  cfg.continueOnError = false;
  cfg.useTransaction = true;
}

function applyConfigJson(raw: string) {
  resetConfigDefaults();
  if (!raw) return;
  try {
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    if (typeof parsed.sql === 'string') cfg.sql = parsed.sql;
    if (parsed.exportFormat === 'csv' || parsed.exportFormat === 'json' || parsed.exportFormat === 'xlsx') {
      cfg.exportFormat = parsed.exportFormat;
    }
    if (typeof parsed.outputPath === 'string') cfg.outputPath = parsed.outputPath;
    if (
      parsed.backupMode === 'both' ||
      parsed.backupMode === 'schema_only' ||
      parsed.backupMode === 'data_only'
    ) {
      cfg.backupMode = parsed.backupMode;
    }
    if (typeof parsed.gzip === 'boolean') cfg.gzip = parsed.gzip;
    if (typeof parsed.includeDropTable === 'boolean') cfg.includeDropTable = parsed.includeDropTable;
    if (typeof parsed.batchInsertSize === 'number') cfg.batchInsertSize = parsed.batchInsertSize;
    if (typeof parsed.targetProfileId === 'string') cfg.targetProfileId = parsed.targetProfileId;
    if (typeof parsed.targetDbName === 'string') cfg.targetDbName = parsed.targetDbName;
    if (Array.isArray(parsed.tables)) {
      cfg.tablesText = parsed.tables.map(String).join(', ');
    } else if (typeof parsed.tablesText === 'string') {
      cfg.tablesText = parsed.tablesText;
    }
    if (typeof parsed.includeIndexes === 'boolean') cfg.includeIndexes = parsed.includeIndexes;
    if (typeof parsed.includeForeignKeys === 'boolean') {
      cfg.includeForeignKeys = parsed.includeForeignKeys;
    }
    if (parsed.syncMode === 'diff_only' || parsed.syncMode === 'upsert' || parsed.syncMode === 'full_sync') {
      cfg.syncMode = parsed.syncMode;
    }
    if (parsed.dictFormat === 'html' || parsed.dictFormat === 'markdown') {
      cfg.dictFormat = parsed.dictFormat;
    }
    if (typeof parsed.dictIncludePiiBadges === 'boolean') {
      cfg.dictIncludePiiBadges = parsed.dictIncludePiiBadges;
    }
    if (typeof parsed.scriptFilePath === 'string') cfg.scriptFilePath = parsed.scriptFilePath;
    if (typeof parsed.continueOnError === 'boolean') cfg.continueOnError = parsed.continueOnError;
    if (typeof parsed.useTransaction === 'boolean') cfg.useTransaction = parsed.useTransaction;
  } catch {
    // Ignore malformed config JSON
  }
}

function serializeConfigJson(): string {
  const tables = cfg.tablesText
    .split(/[,，\n]/)
    .map((s) => s.trim())
    .filter(Boolean);
  switch (draft.kind) {
    case 'query_export':
      return JSON.stringify({
        sql: cfg.sql,
        exportFormat: cfg.exportFormat,
        outputPath: cfg.outputPath.trim(),
      });
    case 'sql_backup':
      return JSON.stringify({
        mode: cfg.backupMode,
        backupMode: cfg.backupMode,
        gzip: cfg.gzip,
        includeDropTable: cfg.includeDropTable,
        batchInsertSize: cfg.batchInsertSize,
        tables,
        outputPath: cfg.outputPath.trim(),
      });
    case 'schema_diff':
      return JSON.stringify({
        targetProfileId: cfg.targetProfileId,
        targetDbName: cfg.targetDbName,
        includeIndexes: cfg.includeIndexes,
        includeForeignKeys: cfg.includeForeignKeys,
        outputPath: cfg.outputPath.trim(),
      });
    case 'data_transfer':
      return JSON.stringify({
        targetProfileId: cfg.targetProfileId,
        targetDbName: cfg.targetDbName,
        tables,
        batchInsertSize: cfg.batchInsertSize,
      });
    case 'data_sync':
      return JSON.stringify({
        targetProfileId: cfg.targetProfileId,
        targetDbName: cfg.targetDbName,
        tables,
        syncMode: cfg.syncMode,
        batchInsertSize: cfg.batchInsertSize,
        outputPath: cfg.outputPath.trim(),
      });
    case 'data_dictionary':
      return JSON.stringify({
        tables,
        dictFormat: cfg.dictFormat,
        dictIncludePiiBadges: cfg.dictIncludePiiBadges,
        includeIndexes: cfg.includeIndexes,
        includeForeignKeys: cfg.includeForeignKeys,
        outputPath: cfg.outputPath.trim(),
      });
    case 'sql_script':
      return JSON.stringify({
        sql: cfg.sql,
        scriptFilePath: cfg.scriptFilePath.trim(),
        continueOnError: cfg.continueOnError,
        useTransaction: cfg.useTransaction,
      });
  }
}

async function loadPersistentLogs() {
  logsLoading.value = true;
  try {
    const list = await automationListLogs(null);
    runLogs.value = list;
  } catch {
    // Keep existing in-memory logs if persistence query fails
  } finally {
    logsLoading.value = false;
  }
}

async function handleTestWebhook() {
  const url = draft.webhookUrl.trim();
  if (!url) {
    errorMsg.value = '请先填写 Webhook 推送地址';
    return;
  }
  testingWebhook.value = true;
  webhookTestResult.value = null;
  errorMsg.value = '';
  try {
    const res = await automationTestWebhook(url, draft.webhookKind);
    webhookTestResult.value = res;
    emit(
      'notify',
      res.ok ? `Webhook 测试推送成功 (HTTP ${res.status})` : `Webhook 推送失败：${res.message}`,
      !res.ok,
    );
  } catch (err) {
    const msg = String(err);
    webhookTestResult.value = { ok: false, status: 0, message: msg };
    emit('notify', `Webhook 测试推送异常：${msg}`, true);
  } finally {
    testingWebhook.value = false;
  }
}

async function selectTask(task: AutomationTaskDto) {
  selectedTaskId.value = task.id;
  confirmDeleteId.value = null;
  errorMsg.value = '';
  webhookTestResult.value = null;
  draft.id = task.id;
  draft.name = task.name;
  draft.kind = task.kind;
  draft.profileId = task.profileId;
  draft.dbName = task.dbName ?? '';
  draft.enabled = task.enabled;
  draft.scheduleCron = task.scheduleCron || '0 2 * * *';
  draft.lastRunAt = task.lastRunAt ?? null;
  draft.lastStatus = task.lastStatus ?? 'never';
  draft.lastMessage = task.lastMessage ?? null;
  draft.webhookUrl = task.webhookUrl ?? '';
  draft.webhookKind =
    task.webhookKind === 'dingtalk' ||
    task.webhookKind === 'wecom' ||
    task.webhookKind === 'generic' ||
    task.webhookKind === 'feishu'
      ? task.webhookKind
      : 'feishu';
  draft.notifyOn =
    task.notifyOn === 'always' || task.notifyOn === 'never' || task.notifyOn === 'failure'
      ? task.notifyOn
      : 'failure';
  applyConfigJson(task.configJson);
  srcDbs.value = await fetchDbsCached(draft.profileId);
  if (cfg.targetProfileId) {
    tgtDbs.value = await fetchDbsCached(cfg.targetProfileId);
  }
}

async function createNewTaskDraft() {
  selectedTaskId.value = null;
  confirmDeleteId.value = null;
  errorMsg.value = '';
  webhookTestResult.value = null;
  draft.id = `task-${Date.now().toString(36)}`;
  draft.name = '新建自动化任务';
  draft.kind = 'query_export';
  draft.profileId = props.initialProfileId || sqlConnections.value[0]?.id || '';
  draft.dbName = props.initialDbName || '';
  draft.enabled = true;
  draft.scheduleCron = '0 2 * * *';
  draft.lastRunAt = null;
  draft.lastStatus = 'never';
  draft.lastMessage = null;
  draft.webhookUrl = '';
  draft.webhookKind = 'feishu';
  draft.notifyOn = 'failure';
  resetConfigDefaults();
  srcDbs.value = await fetchDbsCached(draft.profileId);
  if (!draft.dbName && srcDbs.value[0]) draft.dbName = srcDbs.value[0].name;
  if (cfg.targetProfileId) {
    tgtDbs.value = await fetchDbsCached(cfg.targetProfileId);
    if (!cfg.targetDbName && tgtDbs.value[0]) cfg.targetDbName = tgtDbs.value[0].name;
  }
}

async function loadTasks() {
  loadingList.value = true;
  errorMsg.value = '';
  try {
    const [list] = await Promise.all([
      automationListTasks(),
      loadPersistentLogs(),
      refreshTrayResidentStatus(true),
    ]);
    tasks.value = list;
    if (list.length > 0) {
      const target = list.find((t) => t.id === selectedTaskId.value) ?? list[0];
      await selectTask(target);
    } else {
      await createNewTaskDraft();
    }
  } catch (err) {
    errorMsg.value = `加载自动化任务失败：${String(err)}`;
  } finally {
    loadingList.value = false;
  }
}

async function onSrcProfileChange() {
  srcDbs.value = await fetchDbsCached(draft.profileId);
  if (!srcDbs.value.some((d) => d.name === draft.dbName)) {
    draft.dbName = srcDbs.value[0]?.name ?? '';
  }
}

async function onTgtProfileChange() {
  tgtDbs.value = await fetchDbsCached(cfg.targetProfileId);
  if (!tgtDbs.value.some((d) => d.name === cfg.targetDbName)) {
    cfg.targetDbName = tgtDbs.value[0]?.name ?? '';
  }
}

async function pickTaskOutputPath() {
  if (!isNativeRuntime()) {
    emit('notify', '请在桌面端使用文件选择对话框，或手动填写路径');
    return;
  }
  try {
    let picked: string | null = null;
    if (draft.kind === 'query_export') {
      picked = await pickQueryExportPath(
        `${draft.dbName || 'query'}_export.${cfg.exportFormat}`,
        cfg.exportFormat,
      );
    } else if (draft.kind === 'sql_backup') {
      picked = await pickSaveSqlDumpPath(
        `${draft.dbName || 'backup'}.${cfg.gzip ? 'sql.gz' : 'sql'}`,
      );
    } else if (draft.kind === 'data_dictionary') {
      picked = await pickSaveFilePath(
        `${draft.dbName || 'dictionary'}.${cfg.dictFormat === 'html' ? 'html' : 'md'}`,
      );
    } else if (draft.kind === 'data_sync') {
      picked = await pickSaveFilePath(`${draft.dbName || 'sync'}_reconcile_report.sql`);
    } else {
      picked = await pickSaveFilePath(`${draft.dbName || 'report'}_schema_diff.sql`);
    }
    if (picked) cfg.outputPath = picked;
  } catch (err) {
    errorMsg.value = String(err);
  }
}

async function pickTaskScriptPath() {
  if (!isNativeRuntime()) return;
  try {
    const picked = await pickSqlScriptFile();
    if (picked) cfg.scriptFilePath = picked;
  } catch (err) {
    errorMsg.value = String(err);
  }
}

async function saveCurrentTask() {
  if (!draft.name.trim()) {
    errorMsg.value = '请输入任务名称';
    return;
  }
  if (!draft.profileId) {
    errorMsg.value = '请选择关联数据库连接';
    return;
  }
  if (!cronHint.value.valid) {
    errorMsg.value = cronHint.value.text;
    return;
  }
  saving.value = true;
  errorMsg.value = '';
  try {
    const payload: AutomationTaskDto = {
      id: draft.id || `task-${Date.now().toString(36)}`,
      name: draft.name.trim(),
      kind: draft.kind as AutomationTaskDto['kind'],
      profileId: draft.profileId,
      dbName: draft.dbName || null,
      enabled: draft.enabled,
      scheduleCron: draft.scheduleCron.trim(),
      configJson: serializeConfigJson(),
      lastRunAt: draft.lastRunAt,
      lastStatus: draft.lastStatus,
      lastMessage: draft.lastMessage,
      webhookUrl: draft.webhookUrl.trim() || null,
      webhookKind: draft.webhookUrl.trim() ? draft.webhookKind : null,
      notifyOn: draft.notifyOn,
    };
    const updated = await automationSaveTask(payload);
    tasks.value = updated;
    const saved = updated.find((t) => t.id === payload.id) ?? payload;
    await selectTask(saved);
    emit('notify', `已保存自动化任务「${saved.name}」`);
  } catch (err) {
    errorMsg.value = `保存任务失败：${String(err)}`;
  } finally {
    saving.value = false;
  }
}

async function toggleTaskEnabled(task: AutomationTaskDto) {
  try {
    const updated = await automationSaveTask({ ...task, enabled: !task.enabled });
    tasks.value = updated;
    if (draft.id === task.id) draft.enabled = !task.enabled;
    emit('notify', `已${!task.enabled ? '启用' : '停用'}任务「${task.name}」`);
  } catch (err) {
    errorMsg.value = `切换启停状态失败：${String(err)}`;
  }
}

async function removeTask(taskId: string) {
  try {
    const updated = await automationDeleteTask(taskId);
    tasks.value = updated;
    confirmDeleteId.value = null;
    if (selectedTaskId.value === taskId) {
      if (updated.length > 0) await selectTask(updated[0]);
      else await createNewTaskDraft();
    }
    emit('notify', '已删除自动化任务');
  } catch (err) {
    errorMsg.value = `删除任务失败：${String(err)}`;
  }
}

async function runTaskNow(taskId: string) {
  if (runningTaskId.value) return;
  runningTaskId.value = taskId;
  errorMsg.value = '';
  try {
    const log = await automationRunTask(taskId);
    const [refreshed] = await Promise.all([
      automationListTasks().catch(() => tasks.value),
      loadPersistentLogs(),
    ]);
    if (!runLogs.value.some((l) => l.taskId === log.taskId && l.startedAt === log.startedAt)) {
      runLogs.value = [log, ...runLogs.value].slice(0, 200);
    }
    tasks.value = refreshed;
    const latest = refreshed.find((t) => t.id === taskId);
    if (latest && selectedTaskId.value === taskId) {
      draft.lastRunAt = latest.lastRunAt ?? log.startedAt;
      draft.lastStatus = latest.lastStatus ?? (log.success ? 'ok' : 'error');
      draft.lastMessage = latest.lastMessage ?? log.summary;
    }
    emit(
      'notify',
      log.success
        ? `任务执行成功（${log.durationMs} ms）：${log.summary}`
        : `任务执行失败：${log.summary}`,
      !log.success,
    );
  } catch (err) {
    errorMsg.value = `立即运行失败：${String(err)}`;
  } finally {
    runningTaskId.value = null;
  }
}

watch(
  () => props.visible,
  (vis) => {
    if (vis) void loadTasks();
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card auto-modal-card">
      <div class="modal-header">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>本地批处理与定时自动化任务</span>
          <span class="pill pill-neutral">{{ tasks.length }} 个任务</span>
          <span class="auto-daemon-badge" title="应用运行期间内置 Cron 守护调度器自动按分钟触发已启用任务">
            <span class="auto-daemon-dot" />
            后台定时调度运行中 ({{ enabledTaskCount }} 项启用)
          </span>
        </div>
        <div style="display: flex; align-items: center; gap: 6px">
          <button type="button" class="btn btn-sm" :disabled="loadingList" @click="loadTasks">
            刷新
          </button>
          <button type="button" class="btn btn-sm btn-primary" @click="createNewTaskDraft">
            + 新建任务
          </button>
          <button type="button" class="icon-btn compact" @click="emit('close')">×</button>
        </div>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 10px">
        {{ errorMsg }}
      </div>

      <div class="auto-split">
        <!-- Left Task List -->
        <div class="auto-list-pane">
          <input
            v-model="filterText"
            class="field"
            style="margin-bottom: 8px"
            placeholder="搜索任务名、类型或库名..."
          />
          <div class="auto-list-scroll">
            <div
              v-for="t in filteredTasks"
              :key="t.id"
              class="auto-task-item"
              :class="{ active: selectedTaskId === t.id }"
              @click="selectTask(t)"
            >
              <div class="auto-task-top">
                <span class="auto-status-dot" :class="`st-${t.lastStatus || 'never'}`" />
                <strong class="auto-task-name">{{ t.name }}</strong>
                <label class="auto-switch" @click.stop>
                  <input
                    type="checkbox"
                    :checked="t.enabled"
                    @change="toggleTaskEnabled(t)"
                  />
                  <span>{{ t.enabled ? '启用' : '停用' }}</span>
                </label>
              </div>
              <div class="auto-task-meta">
                <span>{{ taskKindLabel(t.kind) }}</span>
                <span class="mono">{{ t.scheduleCron }}</span>
              </div>
              <div class="auto-task-actions" @click.stop>
                <span class="auto-last-run">
                  {{ t.lastRunAt ? `最近：${t.lastRunAt}` : '尚未运行' }}
                </span>
                <div style="display: flex; gap: 4px">
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="runningTaskId === t.id"
                    @click="runTaskNow(t.id)"
                  >
                    {{ runningTaskId === t.id ? '运行中...' : '立即运行' }}
                  </button>
                  <template v-if="confirmDeleteId === t.id">
                    <button
                      type="button"
                      class="btn btn-sm auto-danger-btn"
                      @click="removeTask(t.id)"
                    >
                      确认删
                    </button>
                    <button type="button" class="btn btn-sm" @click="confirmDeleteId = null">
                      取消
                    </button>
                  </template>
                  <button
                    v-else
                    type="button"
                    class="btn btn-sm"
                    @click="confirmDeleteId = t.id"
                  >
                    删除
                  </button>
                </div>
              </div>
            </div>
            <div v-if="filteredTasks.length === 0" class="auto-empty">
              暂无自动化任务，点击右上角「+ 新建任务」创建定时计划
            </div>
          </div>
        </div>

        <!-- Right Task Editor & Logs -->
        <div class="auto-detail-pane">
          <div class="auto-form-grid">
            <div class="form-field">
              <label>任务名称</label>
              <input v-model="draft.name" class="field" placeholder="例如：每日凌晨核心库备份" />
            </div>
            <div class="form-field">
              <label>任务类型</label>
              <select v-model="draft.kind" class="field">
                <option v-for="m in TASK_KIND_META" :key="m.kind" :value="m.kind">
                  {{ m.label }}
                </option>
              </select>
            </div>
            <div class="form-field">
              <label>源数据库连接</label>
              <select v-model="draft.profileId" class="field" @change="onSrcProfileChange">
                <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                  {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
                </option>
              </select>
            </div>
            <div class="form-field">
              <label>源数据库 / Schema</label>
              <select v-model="draft.dbName" class="field">
                <option value="">(默认库)</option>
                <option v-for="d in srcDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
              </select>
            </div>
          </div>

          <!-- Cron Schedule -->
          <div class="auto-card">
            <div class="auto-card-head">
              <strong>定时计划 (Cron 表达式)</strong>
              <label class="commercial-check">
                <input v-model="draft.enabled" type="checkbox" />
                <span>任务已启用</span>
              </label>
            </div>
            <div class="auto-cron-row">
              <input
                v-model="draft.scheduleCron"
                class="field mono"
                style="width: 170px"
                placeholder="0 2 * * *"
              />
              <div class="auto-cron-presets">
                <button
                  v-for="p in CRON_PRESETS"
                  :key="p.cron"
                  type="button"
                  class="commercial-chip"
                  :class="{ active: draft.scheduleCron.trim() === p.cron }"
                  @click="draft.scheduleCron = p.cron"
                >
                  {{ p.label }}
                </button>
              </div>
            </div>
            <div class="auto-cron-hint" :class="{ invalid: !cronHint.valid }">
              {{ cronHint.text }}
            </div>
          </div>

          <!-- Task-Kind Specific Config -->
          <div class="auto-card">
            <div class="auto-card-head">
              <strong>{{ taskKindLabel(draft.kind) }} — 详细参数</strong>
              <span class="auto-muted">
                {{ TASK_KIND_META.find((m) => m.kind === draft.kind)?.desc }}
              </span>
            </div>

            <template v-if="draft.kind === 'query_export'">
              <div class="form-field" style="margin-bottom: 8px">
                <label>查询 SQL</label>
                <textarea v-model="cfg.sql" class="field mono" rows="3" />
              </div>
              <div class="auto-inline-row">
                <select v-model="cfg.exportFormat" class="field" style="width: 120px">
                  <option value="csv">CSV (.csv)</option>
                  <option value="json">JSON (.json)</option>
                  <option value="xlsx">Excel (.xlsx)</option>
                </select>
                <input
                  v-model="cfg.outputPath"
                  class="field"
                  style="flex: 1"
                  placeholder="导出文件绝对路径"
                />
                <button type="button" class="btn btn-sm" @click="pickTaskOutputPath">浏览...</button>
              </div>
            </template>

            <template v-else-if="draft.kind === 'sql_backup'">
              <div class="auto-inline-row" style="margin-bottom: 8px; flex-wrap: wrap">
                <select v-model="cfg.backupMode" class="field" style="width: 150px">
                  <option value="both">结构 + 数据</option>
                  <option value="schema_only">仅结构</option>
                  <option value="data_only">仅数据</option>
                </select>
                <label class="commercial-check">
                  <input v-model="cfg.gzip" type="checkbox" />
                  <span>.sql.gz 压缩</span>
                </label>
                <label class="commercial-check">
                  <input v-model="cfg.includeDropTable" type="checkbox" />
                  <span>DROP TABLE</span>
                </label>
                <span class="auto-muted">批大小</span>
                <input
                  v-model.number="cfg.batchInsertSize"
                  type="number"
                  class="field"
                  style="width: 78px"
                />
              </div>
              <div class="form-field" style="margin-bottom: 8px">
                <label>指定表清单（留空则备份整库）</label>
                <input v-model="cfg.tablesText" class="field" placeholder="表1, 表2, 表3" />
              </div>
              <div class="auto-inline-row">
                <input
                  v-model="cfg.outputPath"
                  class="field"
                  style="flex: 1"
                  placeholder="备份输出路径 (.sql / .sql.gz)"
                />
                <button type="button" class="btn btn-sm" @click="pickTaskOutputPath">浏览...</button>
              </div>
            </template>

            <template v-else-if="draft.kind === 'schema_diff' || draft.kind === 'data_transfer' || draft.kind === 'data_sync'">
              <div class="auto-form-grid" style="margin-bottom: 8px">
                <div class="form-field">
                  <label>目标数据库连接</label>
                  <select v-model="cfg.targetProfileId" class="field" @change="onTgtProfileChange">
                    <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                      {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
                    </option>
                  </select>
                </div>
                <div class="form-field">
                  <label>目标数据库 / Schema</label>
                  <select v-model="cfg.targetDbName" class="field">
                    <option value="">(默认库)</option>
                    <option v-for="d in tgtDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
                  </select>
                </div>
              </div>
              <div v-if="draft.kind === 'schema_diff'" class="auto-inline-row" style="flex-wrap: wrap">
                <label class="commercial-check">
                  <input v-model="cfg.includeIndexes" type="checkbox" />
                  <span>对比索引</span>
                </label>
                <label class="commercial-check">
                  <input v-model="cfg.includeForeignKeys" type="checkbox" />
                  <span>对比外键</span>
                </label>
                <input
                  v-model="cfg.outputPath"
                  class="field"
                  style="flex: 1"
                  placeholder="差异 SQL 输出报告路径（可选）"
                />
                <button type="button" class="btn btn-sm" @click="pickTaskOutputPath">浏览...</button>
              </div>
              <div v-else class="auto-inline-row" style="flex-wrap: wrap">
                <input
                  v-model="cfg.tablesText"
                  class="field"
                  style="flex: 1"
                  placeholder="同步表名（逗号分隔，留空默认同步全部表）"
                />
                <select v-if="draft.kind === 'data_sync'" v-model="cfg.syncMode" class="field" style="width: 155px">
                  <option value="upsert">差异增量 Upsert</option>
                  <option value="diff_only">仅对账并生成差异报告</option>
                  <option value="full_sync">全量覆写同步</option>
                </select>
                <span class="auto-muted">批大小</span>
                <input
                  v-model.number="cfg.batchInsertSize"
                  type="number"
                  class="field"
                  style="width: 78px"
                />
                <template v-if="draft.kind === 'data_sync'">
                  <input
                    v-model="cfg.outputPath"
                    class="field"
                    style="flex: 1; min-width: 180px"
                    placeholder="对账差异 SQL 输出路径（可选）"
                  />
                  <button type="button" class="btn btn-sm" @click="pickTaskOutputPath">浏览...</button>
                </template>
              </div>
            </template>

            <template v-else-if="draft.kind === 'data_dictionary'">
              <div class="auto-inline-row" style="margin-bottom: 8px; flex-wrap: wrap">
                <select v-model="cfg.dictFormat" class="field" style="width: 175px">
                  <option value="html">交互式 HTML 文档 (.html)</option>
                  <option value="markdown">Markdown 文档 (.md)</option>
                </select>
                <label class="commercial-check">
                  <input v-model="cfg.dictIncludePiiBadges" type="checkbox" />
                  <span>自动标注 PII 敏感字段</span>
                </label>
                <label class="commercial-check">
                  <input v-model="cfg.includeIndexes" type="checkbox" />
                  <span>含索引清单</span>
                </label>
                <label class="commercial-check">
                  <input v-model="cfg.includeForeignKeys" type="checkbox" />
                  <span>含外键拓扑</span>
                </label>
              </div>
              <div class="auto-inline-row" style="flex-wrap: wrap">
                <input
                  v-model="cfg.tablesText"
                  class="field"
                  style="flex: 1"
                  placeholder="限定导出表名（逗号分隔，留空导出整库字典）"
                />
                <input
                  v-model="cfg.outputPath"
                  class="field"
                  style="flex: 1"
                  placeholder="数据字典归档输出路径..."
                />
                <button type="button" class="btn btn-sm" @click="pickTaskOutputPath">浏览...</button>
              </div>
            </template>

            <template v-else-if="draft.kind === 'sql_script'">
              <div class="auto-inline-row" style="margin-bottom: 8px">
                <input
                  v-model="cfg.scriptFilePath"
                  class="field"
                  style="flex: 1"
                  placeholder="外部 SQL 脚本文件路径（留空则执行下方内联 SQL）"
                />
                <button type="button" class="btn btn-sm" @click="pickTaskScriptPath">选择脚本...</button>
              </div>
              <div class="form-field" style="margin-bottom: 8px">
                <label>内联 SQL 脚本</label>
                <textarea v-model="cfg.sql" class="field mono" rows="3" />
              </div>
              <div class="auto-inline-row">
                <label class="commercial-check">
                  <input v-model="cfg.continueOnError" type="checkbox" />
                  <span>遇错继续</span>
                </label>
                <label class="commercial-check">
                  <input v-model="cfg.useTransaction" type="checkbox" />
                  <span>事务包装执行</span>
                </label>
              </div>
            </template>
          </div>

          <!-- Tray Daemon & Missed Schedule Catch-Up Card -->
          <div class="auto-card">
            <div class="auto-card-head">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <strong>托盘静默常驻与错失计划补跑检查</strong>
                <span class="auto-tray-pill" :class="trayStatusBadgeClass">
                  {{ trayStatusBadgeLabel }}
                </span>
              </div>
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <label class="commercial-check" title="开启后主窗口最小化/隐藏时在系统托盘静默维持定时调度">
                  <input
                    v-model="trayDaemonSilent"
                    type="checkbox"
                    :disabled="trayBusy"
                    @change="toggleTrayDaemonSilent"
                  />
                  <span>{{ trayDaemonSilent ? '托盘静默常驻已开启' : '启用托盘静默常驻守护' }}</span>
                </label>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="trayBusy"
                  @click="refreshTrayResidentStatus(false)"
                >
                  {{ trayBusy ? '刷新中...' : '刷新托盘状态' }}
                </button>
              </div>
            </div>
            <div v-if="trayStatus && trayStatus.summary" class="auto-tray-summary">
              {{ trayStatus.summary }}
            </div>
            <div class="auto-inline-row" style="flex-wrap: wrap">
              <span class="auto-muted">休眠/离线唤醒补跑策略:</span>
              <select v-model="catchUpPolicy" class="field" style="width: 175px">
                <option value="run_latest_once">补跑最近一次 (run_latest_once)</option>
                <option value="skip">跳过历史错失 (skip)</option>
              </select>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="catchUpBusy"
                @click="runMissedCatchUp(true)"
              >
                {{ catchUpBusy ? '检查中...' : '预检错失任务' }}
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="catchUpBusy"
                @click="runMissedCatchUp(false)"
              >
                立即补跑错失计划
              </button>
            </div>
            <div v-if="catchUpResult" class="auto-catchup-summary">
              <div class="auto-muted" style="margin-bottom: 4px">
                {{ catchUpResult.summary }}（已检 {{ catchUpResult.checkedTasks }} · 错失 {{ catchUpResult.missedTasks }} · 执行 {{ catchUpResult.executedCount }}）
              </div>
              <div
                v-for="entry in catchUpResult.entries"
                :key="entry.taskId"
                class="auto-log-row"
              >
                <span class="pill pill-neutral">{{ entry.taskName }}</span>
                <span class="mono auto-muted">{{ entry.cronExpr }}</span>
                <span class="auto-muted">错失 {{ entry.missedSlots }} 次</span>
                <span class="auto-log-msg">{{ entry.actionTaken }}</span>
              </div>
            </div>
          </div>

          <!-- Webhook Alert Settings -->
          <div class="auto-card">
            <div class="auto-card-head">
              <strong>Webhook 告警与结果通知</strong>
              <span class="auto-muted">任务完成或失败时自动推送摘要至群机器人</span>
            </div>
            <div class="auto-webhook-grid">
              <select v-model="draft.webhookKind" class="field" style="width: 155px">
                <option v-for="wk in WEBHOOK_KIND_OPTIONS" :key="wk.value" :value="wk.value">
                  {{ wk.label }}
                </option>
              </select>
              <select v-model="draft.notifyOn" class="field" style="width: 122px">
                <option value="always">始终通知</option>
                <option value="failure">仅失败时</option>
                <option value="never">关闭通知</option>
              </select>
              <input
                v-model="draft.webhookUrl"
                class="field mono"
                style="flex: 1; min-width: 200px"
                placeholder="https://open.feishu.cn/open-apis/bot/v2/hook/..."
              />
              <button
                type="button"
                class="btn btn-sm"
                :disabled="testingWebhook || !draft.webhookUrl.trim()"
                @click="handleTestWebhook"
              >
                {{ testingWebhook ? '推送中...' : '测试推送' }}
              </button>
            </div>
            <div
              v-if="webhookTestResult"
              class="auto-webhook-feedback"
              :class="webhookTestResult.ok ? 'ok' : 'err'"
            >
              {{
                webhookTestResult.ok
                  ? `测试推送通过 (HTTP ${webhookTestResult.status})：${webhookTestResult.message}`
                  : `测试推送未通过 (HTTP ${webhookTestResult.status})：${webhookTestResult.message}`
              }}
            </div>
          </div>

          <!-- Save / Run Bar -->
          <div class="auto-action-bar">
            <div class="auto-last-summary">
              <span v-if="draft.lastRunAt">
                最近运行：{{ draft.lastRunAt }} ·
                <b :style="{ color: draft.lastStatus === 'error' ? 'var(--prod)' : 'var(--dev)' }">
                  {{ draft.lastStatus === 'error' ? '失败' : '成功' }}
                </b>
                <span v-if="draft.lastMessage"> — {{ draft.lastMessage }}</span>
              </span>
              <span v-else class="auto-muted">保存后即可按 Cron 周期自动执行或手动立即运行</span>
            </div>
            <div style="display: flex; gap: 8px">
              <button
                v-if="selectedTaskId"
                type="button"
                class="btn btn-sm"
                :disabled="runningTaskId === selectedTaskId"
                @click="runTaskNow(selectedTaskId)"
              >
                {{ runningTaskId === selectedTaskId ? '运行中...' : '立即运行' }}
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="saving"
                @click="saveCurrentTask"
              >
                {{ saving ? '保存中...' : '保存任务配置' }}
              </button>
            </div>
          </div>

          <!-- Persistent Execution Logs -->
          <div class="auto-log-panel">
            <div class="auto-card-head">
              <strong>持久化执行日志 ({{ selectedTaskLogs.length }})</strong>
              <div style="display: flex; align-items: center; gap: 6px">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: logScope === 'selected' }"
                  @click="logScope = 'selected'"
                >
                  当前任务
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: logScope === 'all' }"
                  @click="logScope = 'all'"
                >
                  全部任务
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="logsLoading"
                  @click="loadPersistentLogs"
                >
                  {{ logsLoading ? '刷新中...' : '刷新日志' }}
                </button>
              </div>
            </div>
            <div class="auto-log-scroll">
              <div v-for="(log, idx) in selectedTaskLogs" :key="`${log.taskId}-${log.startedAt}-${idx}`" class="auto-log-row">
                <span class="auto-log-badge" :class="log.success ? 'ok' : 'err'">
                  {{ log.success ? '成功' : '失败' }}
                </span>
                <span class="mono auto-muted">{{ log.startedAt }}</span>
                <span class="mono auto-muted">{{ log.durationMs }}ms</span>
                <span class="auto-log-msg">{{ log.summary }}</span>
                <span v-if="log.outputPath" class="mono auto-log-path">→ {{ log.outputPath }}</span>
              </div>
              <div v-if="selectedTaskLogs.length === 0" class="auto-empty">
                暂无持久化运行日志；后台 Cron 触发或点击「立即运行」后将自动记录耗时、结果与输出路径
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.auto-modal-card {
  width: min(1080px, 96vw);
  max-height: 90dvh;
  display: flex;
  flex-direction: column;
}

.auto-split {
  display: grid;
  grid-template-columns: 300px minmax(0, 1fr);
  gap: 12px;
  min-height: 500px;
}

.auto-list-pane {
  display: flex;
  flex-direction: column;
  border-right: 1px solid var(--border-subtle);
  padding-right: 12px;
  min-height: 0;
}

.auto-list-scroll {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 520px;
}

.auto-task-item {
  padding: 9px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.auto-task-item:hover {
  border-color: var(--border-strong);
}

.auto-task-item.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.auto-task-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.auto-status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--text-faint);
}

.auto-status-dot.st-ok {
  background: var(--dev);
}

.auto-status-dot.st-error {
  background: var(--prod);
}

.auto-task-name {
  flex: 1;
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.auto-switch {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  color: var(--text-secondary);
}

.auto-task-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-secondary);
}

.auto-task-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.auto-last-run {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.auto-danger-btn {
  color: var(--prod);
  border-color: var(--prod);
}

.auto-detail-pane {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.auto-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.auto-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.auto-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 12px;
}

.auto-cron-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.auto-cron-presets {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.auto-cron-hint {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--dev);
}

.auto-cron-hint.invalid {
  color: var(--prod);
}

.auto-inline-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.auto-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.auto-last-summary {
  font-size: 11.5px;
  color: var(--text-secondary);
  flex: 1;
  min-width: 200px;
}

.auto-log-panel {
  padding: 9px 11px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.auto-log-scroll {
  max-height: 130px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.auto-log-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  flex-wrap: wrap;
}

.auto-log-badge {
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10.5px;
  font-weight: 600;
}

.auto-log-badge.ok {
  background: var(--dev-bg);
  color: var(--dev);
}

.auto-log-badge.err {
  background: var(--prod-bg);
  color: var(--prod);
}

.auto-log-msg {
  color: var(--text-primary);
}

.auto-log-path {
  color: var(--accent);
  font-size: 11px;
}

.auto-muted {
  font-size: 11px;
  color: var(--text-muted);
}

.auto-empty {
  padding: 18px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.auto-daemon-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 500;
  background: var(--dev-bg);
  color: var(--dev);
}

.auto-daemon-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dev);
}

.auto-tray-pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
}

.auto-tray-pill.tray-ready {
  background: var(--dev-bg);
  color: var(--dev);
}

.auto-tray-pill.tray-unsupported {
  background: var(--bg-control);
  color: var(--text-muted);
}

.auto-tray-pill.tray-pending {
  background: rgba(245, 158, 11, 0.14);
  color: #b45309;
}

.auto-tray-summary {
  margin-bottom: 8px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.auto-webhook-grid {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.auto-webhook-feedback {
  margin-top: 6px;
  font-size: 11.5px;
}

.auto-webhook-feedback.ok {
  color: var(--dev);
}

.auto-webhook-feedback.err {
  color: var(--prod);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 820px) {
  .auto-split {
    grid-template-columns: 1fr;
  }

  .auto-list-pane {
    border-right: none;
    border-bottom: 1px solid var(--border-subtle);
    padding-right: 0;
    padding-bottom: 10px;
  }
}
</style>
