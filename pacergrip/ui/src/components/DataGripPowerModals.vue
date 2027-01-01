<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  closeConsoleSession,
  commitTransaction,
  explainVisualPlan,
  findDatabaseObjectUsages,
  getTableDdl,
  isNativeRuntime,
  listColumns,
  listConsoleSessions,
  listDatabases,
  listForeignKeys,
  listIndexes,
  listRoutines,
  listTables,
  pickSaveFilePath,
  pickSqlScriptFile,
  previewSafeRenameRefactor,
  rollbackTransaction,
  runLargeSqlScriptStream,
  saveTextFile,
  type ColumnMeta,
  type ConnectionProfile,
  type ConsoleSessionInfoDto,
  type DatabaseMeta,
  type DbObjectUsageHitDto,
  type ForeignKeyMeta,
  type IndexMeta,
  type RoutineMeta,
  type SafeRenameRefactorPlanDto,
  type StreamingSqlScriptProgressDto,
  type TableMeta,
  type VisualExplainNodeDto,
  type VisualExplainPlanDto,
} from '../api/ipc';
import {
  clearClipboardHistory,
  computeExplainFlameBars,
  computeExplainTreeLayout,
  computeLineDiffForClipboard,
  generateMultiObjectSqlScript,
  loadClipboardHistory,
  parseTextTableToVirtualGrid,
  pushClipboardHistoryEntry,
  type ClipboardHistoryEntry,
  type SqlGeneratorObjectInput,
} from '../utils/datagripWorkbenchTools';
import { downloadTextFile, getEngineDisplayName, isViewTableType } from '../utils/sqlTools';

export type DataGripPowerModalMode =
  | 'none'
  | 'explain'
  | 'usages-rename'
  | 'sql-generator'
  | 'sessions-stream'
  | 'clipboard-grid';

const props = withDefaults(
  defineProps<{
    mode: DataGripPowerModalMode;
    connections?: ConnectionProfile[];
    databasesByProfile?: Record<string, DatabaseMeta[]>;
    tablesByKey?: Record<string, TableMeta[]>;
    columnsByKey?: Record<string, ColumnMeta[]>;
    indexesByKey?: Record<string, IndexMeta[]>;
    foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
    routinesByKey?: Record<string, RoutineMeta[]>;
    initialProfileId?: string;
    initialDbName?: string;
    initialTableName?: string;
    initialObjectName?: string;
    initialColumnName?: string;
    initialSql?: string;
    initialScriptPath?: string;
    initialSelectionText?: string;
    workspaceDir?: string;
    clipboardEntries?: ClipboardHistoryEntry[];
  }>(),
  {
    connections: () => [],
    databasesByProfile: () => ({}),
    tablesByKey: () => ({}),
    columnsByKey: () => ({}),
    indexesByKey: () => ({}),
    foreignKeysByKey: () => ({}),
    routinesByKey: () => ({}),
    initialProfileId: '',
    initialDbName: '',
    initialTableName: '',
    initialObjectName: '',
    initialColumnName: '',
    initialSql: '',
    initialScriptPath: '',
    initialSelectionText: '',
    workspaceDir: '',
    clipboardEntries: () => [],
  },
);

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
  (e: 'jump-to-usage', hit: DbObjectUsageHitDto): void;
  (
    e: 'execute-refactor-sql',
    payload: { profileId: string; dbName: string; statements: string[]; title: string },
  ): void;
  (
    e: 'open-sql-in-console',
    payload: { sql: string; profileId?: string; dbName?: string; title?: string },
  ): void;
  (e: 'paste-clipboard-text', text: string): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
  (e: 'sessions-changed'): void;
}>();

function engineKeyOf(profile?: ConnectionProfile | null): string {
  if (!profile) return 'mysql';
  if (typeof profile.dbType === 'string') return profile.dbType;
  return Object.values(profile.dbType)[0] ?? 'mysql';
}

function formatByteSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

async function copyTextHelper(text: string, label: string) {
  try {
    await navigator.clipboard?.writeText(text);
    emit('notify', `已复制${label}`);
  } catch {
    emit('notify', `复制${label}失败`, 'error');
  }
}

// Local lazy metadata fallback for profiles not yet expanded in tree
const lazyDbs = ref<Record<string, DatabaseMeta[]>>({});

async function ensureDbs(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile[profileId]?.length) return props.databasesByProfile[profileId];
  if (lazyDbs.value[profileId]?.length) return lazyDbs.value[profileId];
  if (!isNativeRuntime()) return [];
  try {
    const dbs = await listDatabases(profileId);
    lazyDbs.value = { ...lazyDbs.value, [profileId]: dbs };
    return dbs;
  } catch {
    return [];
  }
}

function dbsForProfile(profileId: string): DatabaseMeta[] {
  return props.databasesByProfile[profileId] ?? lazyDbs.value[profileId] ?? [];
}

// ==================== MODE 1: Visual Explain Plan + Flamegraph ====================
const expProfileId = ref('');
const expDbName = ref('');
const expSql = ref('');
const expAnalyze = ref(false);
const expLoading = ref(false);
const expError = ref('');
const expPlan = ref<VisualExplainPlanDto | null>(null);
const expSelectedNodeId = ref<string>('');
const expFlameMetric = ref<'cost' | 'time'>('cost');

const expTreeLayout = computed(() =>
  computeExplainTreeLayout(expPlan.value?.nodes ?? [], expPlan.value?.bottleneckNodeId),
);

const expFlameBars = computed(() =>
  computeExplainFlameBars(
    expPlan.value?.nodes ?? [],
    expPlan.value?.totalCost ?? 0,
    expPlan.value?.totalTimeMs,
    expPlan.value?.bottleneckNodeId,
  ),
);

const expSelectedNode = computed<VisualExplainNodeDto | null>(() => {
  const nodes = expPlan.value?.nodes ?? [];
  return nodes.find((n) => n.id === expSelectedNodeId.value) ?? nodes[0] ?? null;
});

async function onExpProfileChange() {
  const dbs = await ensureDbs(expProfileId.value);
  if (!dbs.some((d) => d.name === expDbName.value)) {
    expDbName.value = dbs.find((d) => !d.isSystem)?.name ?? dbs[0]?.name ?? '';
  }
}

async function runVisualExplain() {
  if (!expProfileId.value || !expSql.value.trim()) {
    expError.value = '请选择数据源并输入待分析的 SQL 语句';
    return;
  }
  expLoading.value = true;
  expError.value = '';
  try {
    const plan = await explainVisualPlan(
      expProfileId.value,
      expDbName.value,
      expSql.value.trim(),
      expAnalyze.value,
    );
    expPlan.value = plan;
    expSelectedNodeId.value = plan.bottleneckNodeId || plan.nodes[0]?.id || '';
  } catch (err) {
    expError.value = err instanceof Error ? err.message : String(err);
  } finally {
    expLoading.value = false;
  }
}

function selectExplainNode(nodeId: string) {
  expSelectedNodeId.value = nodeId;
}

// ==================== MODE 2: Find Usages (Alt+F7) + Safe Rename (Shift+F6) ====================
const urSubTab = ref<'usages' | 'rename'>('usages');
const urProfileId = ref('');
const urDbName = ref('');
const urTargetName = ref('');
const urParentTable = ref('');
const urWorkspaceDir = ref('');
const urKindFilter = ref<'all' | DbObjectUsageHitDto['sourceKind']>('all');
const urLoading = ref(false);
const urError = ref('');
const urHits = ref<DbObjectUsageHitDto[]>([]);

const renTargetKind = ref<'table' | 'column'>('table');
const renTableName = ref('');
const renOldName = ref('');
const renNewName = ref('');
const renLoading = ref(false);
const renError = ref('');
const renPlan = ref<SafeRenameRefactorPlanDto | null>(null);

const filteredUsageHits = computed(() => {
  if (urKindFilter.value === 'all') return urHits.value;
  return urHits.value.filter((h) => h.sourceKind === urKindFilter.value);
});

function usageKindLabel(kind: DbObjectUsageHitDto['sourceKind']): string {
  if (kind === 'view') return '视图';
  if (kind === 'routine') return '过程/函数';
  if (kind === 'trigger') return '触发器';
  if (kind === 'foreign_key') return '外键';
  return '脚本文件';
}

async function onUrProfileChange() {
  const dbs = await ensureDbs(urProfileId.value);
  if (!dbs.some((d) => d.name === urDbName.value)) {
    urDbName.value = dbs.find((d) => !d.isSystem)?.name ?? dbs[0]?.name ?? '';
  }
}

async function runFindUsages() {
  if (!urProfileId.value || !urTargetName.value.trim()) {
    urError.value = '请先选择数据源并输入目标表名 / 字段名 / 过程名';
    return;
  }
  urLoading.value = true;
  urError.value = '';
  try {
    urHits.value = await findDatabaseObjectUsages(
      urProfileId.value,
      urDbName.value,
      urTargetName.value.trim(),
      urParentTable.value.trim() || null,
      urWorkspaceDir.value.trim() || null,
    );
  } catch (err) {
    urError.value = err instanceof Error ? err.message : String(err);
  } finally {
    urLoading.value = false;
  }
}

async function runPreviewSafeRename() {
  if (!urProfileId.value || !renTableName.value.trim() || !renOldName.value.trim() || !renNewName.value.trim()) {
    renError.value = '请填写目标表名、原名称与新名称';
    return;
  }
  renLoading.value = true;
  renError.value = '';
  try {
    renPlan.value = await previewSafeRenameRefactor(
      urProfileId.value,
      urDbName.value,
      renTargetKind.value,
      renTableName.value.trim(),
      renOldName.value.trim(),
      renNewName.value.trim(),
      urWorkspaceDir.value.trim() || null,
    );
  } catch (err) {
    renError.value = err instanceof Error ? err.message : String(err);
  } finally {
    renLoading.value = false;
  }
}

function handleConfirmSafeRename() {
  if (!renPlan.value || renPlan.value.ddlStatements.length === 0) return;
  emit('execute-refactor-sql', {
    profileId: urProfileId.value,
    dbName: urDbName.value,
    statements: [...renPlan.value.ddlStatements],
    title: `安全重命名 ${renPlan.value.oldName} -> ${renPlan.value.newName}`,
  });
}

function openRefactorDdlInConsole() {
  if (!renPlan.value || renPlan.value.ddlStatements.length === 0) return;
  emit('open-sql-in-console', {
    sql: renPlan.value.ddlStatements.join('\n\n'),
    profileId: urProfileId.value,
    dbName: urDbName.value,
    title: `refactor_${renPlan.value.oldName}_to_${renPlan.value.newName}.sql`,
  });
  emit('close');
}

// ==================== MODE 3: SQL Generator (Ctrl+Alt+G) ====================
const sgProfileId = ref('');
const sgDbName = ref('');
const sgSearch = ref('');
const sgLoading = ref(false);
const sgObjects = ref<SqlGeneratorObjectInput[]>([]);
const sgSelectedKeys = ref<string[]>([]);
const sgDropIfExists = ref(true);
const sgIncludePkFk = ref(true);
const sgIncludeIndexes = ref(true);
const sgIncludeComments = ref(true);
const sgIncludeGrants = ref(false);
const sgTopoSort = ref(true);
const sgGrantUser = ref('app_readonly');

const sgProfile = computed(
  () => props.connections.find((c) => c.id === sgProfileId.value) ?? null,
);

function sgObjectKey(obj: SqlGeneratorObjectInput): string {
  return `${obj.kind}:${obj.name}`;
}

const filteredSgObjects = computed(() => {
  const q = sgSearch.value.trim().toLowerCase();
  if (!q) return sgObjects.value;
  return sgObjects.value.filter(
    (o) => o.name.toLowerCase().includes(q) || o.kind.toLowerCase().includes(q),
  );
});

const selectedSgObjects = computed(() => {
  const sel = new Set(sgSelectedKeys.value);
  return sgObjects.value.filter((o) => sel.has(sgObjectKey(o)));
});

const sgGeneratedResult = computed(() =>
  generateMultiObjectSqlScript(selectedSgObjects.value, {
    engineKey: engineKeyOf(sgProfile.value),
    dbName: sgDbName.value,
    includeDropIfExists: sgDropIfExists.value,
    includePrimaryAndForeignKeys: sgIncludePkFk.value,
    includeIndexes: sgIncludeIndexes.value,
    includeComments: sgIncludeComments.value,
    includeGrants: sgIncludeGrants.value,
    topologicalSortByFk: sgTopoSort.value,
    grantTargetUser: sgGrantUser.value,
  }),
);

async function loadSqlGeneratorObjects(preselectName?: string) {
  if (!sgProfileId.value || !sgDbName.value) {
    sgObjects.value = [];
    sgSelectedKeys.value = [];
    return;
  }
  sgLoading.value = true;
  try {
    const dbKey = `${sgProfileId.value}:${sgDbName.value}`;
    let tables = props.tablesByKey[dbKey] ?? [];
    if (tables.length === 0 && isNativeRuntime()) {
      tables = await listTables(sgProfileId.value, sgDbName.value).catch(() => []);
    }
    let routines = props.routinesByKey[dbKey] ?? [];
    if (routines.length === 0 && isNativeRuntime()) {
      routines = await listRoutines(sgProfileId.value, sgDbName.value).catch(() => []);
    }

    const built: SqlGeneratorObjectInput[] = [];
    for (const tbl of tables) {
      const tk = `${sgProfileId.value}:${sgDbName.value}:${tbl.name}`;
      const isMview = (tbl.tableType ?? '').toUpperCase().includes('MATERIALIZED');
      const isView = isViewTableType(tbl.tableType);
      built.push({
        kind: isMview ? 'materialized_view' : isView ? 'view' : 'table',
        name: tbl.name,
        dbName: sgDbName.value,
        columns: props.columnsByKey[tk] ?? [],
        indexes: props.indexesByKey[tk] ?? [],
        foreignKeys: props.foreignKeysByKey[tk] ?? [],
        comment: tbl.comment,
      });
    }
    for (const rt of routines) {
      built.push({
        kind: 'routine',
        name: rt.name,
        dbName: sgDbName.value,
        routineKind: rt.kind,
        rawDdl: rt.definition,
        comment: rt.comment,
      });
    }

    sgObjects.value = built;
    if (preselectName) {
      const match = built.find((o) => o.name.toLowerCase() === preselectName.toLowerCase());
      sgSelectedKeys.value = match ? [sgObjectKey(match)] : built.slice(0, 5).map(sgObjectKey);
    } else {
      sgSelectedKeys.value = built.filter((o) => o.kind === 'table').slice(0, 12).map(sgObjectKey);
    }
    await hydrateSelectedSqlGenMetadata();
  } finally {
    sgLoading.value = false;
  }
}

async function hydrateSelectedSqlGenMetadata() {
  if (!isNativeRuntime() || !sgProfileId.value || !sgDbName.value) return;
  const selSet = new Set(sgSelectedKeys.value);
  const targets = sgObjects.value.filter((o) => selSet.has(sgObjectKey(o)));
  for (const obj of targets) {
    if (obj.kind === 'table' && (!obj.columns || obj.columns.length === 0)) {
      const [cols, idxs, fks] = await Promise.all([
        listColumns(sgProfileId.value, sgDbName.value, obj.name).catch(() => []),
        listIndexes(sgProfileId.value, sgDbName.value, obj.name).catch(() => []),
        listForeignKeys(sgProfileId.value, sgDbName.value, obj.name).catch(() => []),
      ]);
      obj.columns = cols;
      obj.indexes = idxs;
      obj.foreignKeys = fks;
    } else if ((obj.kind === 'view' || obj.kind === 'materialized_view') && !obj.rawDdl) {
      obj.rawDdl = await getTableDdl(sgProfileId.value, sgDbName.value, obj.name).catch(() => '');
    }
  }
  sgObjects.value = [...sgObjects.value];
}

function toggleSgObject(obj: SqlGeneratorObjectInput) {
  const k = sgObjectKey(obj);
  if (sgSelectedKeys.value.includes(k)) {
    sgSelectedKeys.value = sgSelectedKeys.value.filter((x) => x !== k);
  } else {
    sgSelectedKeys.value = [...sgSelectedKeys.value, k];
    void hydrateSelectedSqlGenMetadata();
  }
}

function sgSelectAll(kindOnly?: 'table' | 'all' | 'none') {
  if (kindOnly === 'none') {
    sgSelectedKeys.value = [];
    return;
  }
  if (kindOnly === 'table') {
    sgSelectedKeys.value = filteredSgObjects.value
      .filter((o) => o.kind === 'table')
      .map(sgObjectKey);
  } else {
    sgSelectedKeys.value = filteredSgObjects.value.map(sgObjectKey);
  }
  void hydrateSelectedSqlGenMetadata();
}

async function onSgProfileChange() {
  const dbs = await ensureDbs(sgProfileId.value);
  if (!dbs.some((d) => d.name === sgDbName.value)) {
    sgDbName.value = dbs.find((d) => !d.isSystem)?.name ?? dbs[0]?.name ?? '';
  }
  await loadSqlGeneratorObjects();
}

function openGeneratedSqlInConsole() {
  const sql = sgGeneratedResult.value.sql;
  if (!sql.trim()) return;
  emit('open-sql-in-console', {
    sql,
    profileId: sgProfileId.value,
    dbName: sgDbName.value,
    title: `${sgDbName.value || 'schema'}_ddl.sql`,
  });
  emit('close');
}

async function saveGeneratedSqlFile() {
  const sql = sgGeneratedResult.value.sql;
  if (!sql.trim()) return;
  const defaultName = `${sgDbName.value || 'schema'}_ddl.sql`;
  if (isNativeRuntime()) {
    try {
      const target = await pickSaveFilePath(defaultName);
      if (!target) return;
      await saveTextFile(target, sql, 'UTF-8', 'LF', false);
      emit('notify', `已保存 DDL 脚本至 ${target}`);
      return;
    } catch (err) {
      emit('notify', `保存文件失败: ${String(err)}`, 'error');
      return;
    }
  }
  downloadTextFile(defaultName, sql, 'text/sql;charset=utf-8');
  emit('notify', `已下载 ${defaultName}`);
}

// ==================== MODE 4: Console Sessions Manager + Multi-GB Streaming Script ====================
const ssSubTab = ref<'sessions' | 'stream'>('sessions');
const sessFilterProfileId = ref('');
const sessList = ref<ConsoleSessionInfoDto[]>([]);
const sessLoading = ref(false);
const sessBusyKey = ref('');
const sessError = ref('');

const streamProfileId = ref('');
const streamDbName = ref('');
const streamSessionId = ref('');
const streamFilePath = ref('');
const streamContinueOnError = ref(false);
const streamRunning = ref(false);
const streamError = ref('');
const streamProgress = ref<StreamingSqlScriptProgressDto | null>(null);

const streamPct = computed(() => {
  const p = streamProgress.value;
  if (!p) return 0;
  if (p.totalBytes <= 0) return p.state === 'completed' ? 100 : 0;
  return Math.min(100, Math.round((p.bytesProcessed / p.totalBytes) * 1000) / 10);
});

async function refreshSessions() {
  sessLoading.value = true;
  sessError.value = '';
  try {
    sessList.value = await listConsoleSessions(sessFilterProfileId.value || null);
  } catch (err) {
    sessError.value = err instanceof Error ? err.message : String(err);
  } finally {
    sessLoading.value = false;
  }
}

async function handleSessionAction(
  session: ConsoleSessionInfoDto,
  action: 'commit' | 'rollback' | 'disconnect',
) {
  sessBusyKey.value = session.sessionKey;
  sessError.value = '';
  try {
    if (action === 'commit') {
      await commitTransaction(session.profileId, session.sessionId);
      emit('notify', `会话 ${session.sessionId} 已提交事务 (COMMIT)`);
    } else if (action === 'rollback') {
      await rollbackTransaction(session.profileId, session.sessionId);
      emit('notify', `会话 ${session.sessionId} 已回滚事务 (ROLLBACK)`);
    } else {
      await closeConsoleSession(session.profileId, session.sessionId);
      emit('notify', `会话 ${session.sessionId} 已断开释放`);
    }
    emit('sessions-changed');
    await refreshSessions();
  } catch (err) {
    sessError.value = err instanceof Error ? err.message : String(err);
  } finally {
    sessBusyKey.value = '';
  }
}

async function onStreamProfileChange() {
  const dbs = await ensureDbs(streamProfileId.value);
  if (!dbs.some((d) => d.name === streamDbName.value)) {
    streamDbName.value = dbs.find((d) => !d.isSystem)?.name ?? dbs[0]?.name ?? '';
  }
}

async function pickLargeSqlFile() {
  try {
    const picked = await pickSqlScriptFile();
    if (picked) streamFilePath.value = picked;
  } catch (err) {
    streamError.value = err instanceof Error ? err.message : String(err);
  }
}

async function startLargeSqlStream() {
  if (!streamProfileId.value || !streamFilePath.value.trim()) {
    streamError.value = '请选择目标数据源与本地 .sql 大脚本路径';
    return;
  }
  streamRunning.value = true;
  streamError.value = '';
  try {
    const res = await runLargeSqlScriptStream(
      streamProfileId.value,
      streamDbName.value,
      streamFilePath.value.trim(),
      streamContinueOnError.value,
      streamSessionId.value.trim() || null,
    );
    streamProgress.value = res;
    if (res.state === 'completed') {
      emit('notify', `流式执行完成：成功 ${res.statementsExecuted} 条，失败 ${res.statementsFailed} 条`);
    } else if (res.lastError) {
      streamError.value = res.lastError;
    }
  } catch (err) {
    streamError.value = err instanceof Error ? err.message : String(err);
  } finally {
    streamRunning.value = false;
  }
}

// ==================== MODE 5: Clipboard History + Diff + Paste-as-Virtual-Grid ====================
const cgSubTab = ref<'history' | 'diff' | 'grid'>('history');
const cbSearch = ref('');
const localClipboardHistory = ref<ClipboardHistoryEntry[]>(loadClipboardHistory());
const selectedCbId = ref('');

const diffLeftText = ref('');
const diffRightText = ref('');

const pasteTableInput = ref('');
const virtualTabTitle = ref('粘贴文本网格');

const mergedClipboardHistory = computed<ClipboardHistoryEntry[]>(() => {
  const seen = new Set<string>();
  const out: ClipboardHistoryEntry[] = [];
  for (const item of [...props.clipboardEntries, ...localClipboardHistory.value]) {
    if (!item.text || seen.has(item.text)) continue;
    seen.add(item.text);
    out.push(item);
    if (out.length >= 20) break;
  }
  const q = cbSearch.value.trim().toLowerCase();
  if (!q) return out;
  return out.filter((e) => e.text.toLowerCase().includes(q));
});

const activeCbEntry = computed<ClipboardHistoryEntry | null>(
  () =>
    mergedClipboardHistory.value.find((e) => e.id === selectedCbId.value) ??
    mergedClipboardHistory.value[0] ??
    null,
);

const clipboardDiffResult = computed(() =>
  computeLineDiffForClipboard(diffLeftText.value, diffRightText.value),
);

const parsedVirtualGrid = computed(() => parseTextTableToVirtualGrid(pasteTableInput.value));

async function captureSystemClipboardToHistory() {
  try {
    const txt = await navigator.clipboard?.readText();
    if (!txt || !txt.trim()) {
      emit('notify', '系统剪贴板当前为空', 'warn');
      return;
    }
    localClipboardHistory.value = pushClipboardHistoryEntry(txt, 'clipboard');
    selectedCbId.value = localClipboardHistory.value[0]?.id ?? '';
    diffRightText.value = txt;
    emit('notify', '已采集当前系统剪贴板内容');
  } catch {
    emit('notify', '读取系统剪贴板受限，请直接手动粘贴', 'warn');
  }
}

function handlePasteHistoryEntry(entry: ClipboardHistoryEntry) {
  emit('paste-clipboard-text', entry.text);
  emit('close');
}

function sendActiveCbToDiff() {
  if (!activeCbEntry.value) return;
  diffRightText.value = activeCbEntry.value.text;
  cgSubTab.value = 'diff';
}

function sendActiveCbToGrid() {
  if (!activeCbEntry.value) return;
  pasteTableInput.value = activeCbEntry.value.text;
  cgSubTab.value = 'grid';
}

function pasteActiveCbEntry() {
  if (!activeCbEntry.value) return;
  handlePasteHistoryEntry(activeCbEntry.value);
}

function handleClearClipboardHistory() {
  clearClipboardHistory();
  localClipboardHistory.value = [];
  selectedCbId.value = '';
}

async function readClipboardIntoDiffRight() {
  try {
    const txt = await navigator.clipboard?.readText();
    if (txt !== undefined) diffRightText.value = txt;
  } catch {
    emit('notify', '无法读取系统剪贴板，请直接粘贴到右侧文本框', 'warn');
  }
}

async function readClipboardIntoGridInput() {
  try {
    const txt = await navigator.clipboard?.readText();
    if (txt) pasteTableInput.value = txt;
  } catch {
    emit('notify', '无法读取系统剪贴板，请直接粘贴到输入框', 'warn');
  }
}

function openParsedVirtualGridTab() {
  const parsed = parsedVirtualGrid.value;
  if (parsed.columns.length === 0) return;
  emit('open-virtual-result-tab', {
    title: virtualTabTitle.value.trim() || `文本网格 (${parsed.format})`,
    columns: parsed.columns,
    rows: parsed.rows,
    format: parsed.format,
  });
  emit('close');
}

function formatCbTimestamp(ts: number): string {
  try {
    return new Date(ts).toLocaleTimeString();
  } catch {
    return '';
  }
}

// ==================== Lifecycle Initialization ====================
watch(
  () => [props.mode, props.initialProfileId, props.initialDbName, props.initialObjectName, props.initialScriptPath] as const,
  async ([mode]) => {
    if (mode === 'none') return;
    const defProfile = props.initialProfileId || props.connections[0]?.id || '';

    if (mode === 'explain') {
      expProfileId.value = defProfile;
      expDbName.value = props.initialDbName || '';
      expSql.value = props.initialSql || expSql.value;
      expError.value = '';
      await onExpProfileChange();
      if (expSql.value.trim() && isNativeRuntime()) {
        void runVisualExplain();
      }
      return;
    }

    if (mode === 'usages-rename') {
      urProfileId.value = defProfile;
      urDbName.value = props.initialDbName || '';
      urTargetName.value = props.initialColumnName || props.initialObjectName || props.initialTableName || '';
      urParentTable.value = props.initialColumnName ? props.initialTableName : '';
      urWorkspaceDir.value = props.workspaceDir || '';
      renTargetKind.value = props.initialColumnName ? 'column' : 'table';
      renTableName.value = props.initialTableName || props.initialObjectName || '';
      renOldName.value = props.initialColumnName || props.initialTableName || props.initialObjectName || '';
      renNewName.value = renOldName.value ? `${renOldName.value}_v2` : '';
      urError.value = '';
      renError.value = '';
      renPlan.value = null;
      await onUrProfileChange();
      if (urTargetName.value.trim() && isNativeRuntime()) {
        void runFindUsages();
      }
      return;
    }

    if (mode === 'sql-generator') {
      sgProfileId.value = defProfile;
      sgDbName.value = props.initialDbName || '';
      const dbs = await ensureDbs(sgProfileId.value);
      if (!sgDbName.value && dbs.length > 0) {
        sgDbName.value = dbs.find((d) => !d.isSystem)?.name ?? dbs[0].name;
      }
      await loadSqlGeneratorObjects(props.initialTableName || props.initialObjectName || undefined);
      return;
    }

    if (mode === 'sessions-stream') {
      sessFilterProfileId.value = '';
      streamProfileId.value = defProfile;
      streamDbName.value = props.initialDbName || '';
      if (props.initialScriptPath) {
        streamFilePath.value = props.initialScriptPath;
        ssSubTab.value = 'stream';
      } else {
        ssSubTab.value = 'sessions';
      }
      await onStreamProfileChange();
      void refreshSessions();
      return;
    }

    if (mode === 'clipboard-grid') {
      localClipboardHistory.value = loadClipboardHistory();
      selectedCbId.value = mergedClipboardHistory.value[0]?.id ?? '';
      diffLeftText.value = props.initialSelectionText || '';
      if (!diffRightText.value && mergedClipboardHistory.value[0]) {
        diffRightText.value = mergedClipboardHistory.value[0].text;
      }
    }
  },
  { immediate: true },
);
</script>

<template>
  <div
    v-if="mode !== 'none'"
    class="modal-backdrop dgpm-backdrop"
    role="dialog"
    aria-modal="true"
    @click.self="emit('close')"
    @keydown.esc.prevent="emit('close')"
  >
    <!-- ==================== 1. Visual Explain Plan + Flamegraph ==================== -->
    <div v-if="mode === 'explain'" class="modal-card dgpm-card dgpm-wide">
      <header class="dgpm-header">
        <div class="dgpm-head-left">
          <h3 class="dgpm-title">可视化执行计划与耗时火焰图</h3>
          <span v-if="expPlan" class="pill pill-accent">{{ expPlan.dialect }}</span>
          <span v-if="expPlan" class="pill pill-neutral">总 Cost: {{ expPlan.totalCost.toFixed(1) }}</span>
          <span v-if="expPlan?.totalTimeMs !== null && expPlan?.totalTimeMs !== undefined" class="pill pill-dev">
            总耗时: {{ expPlan.totalTimeMs.toFixed(2) }} ms
          </span>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭执行计划" @click="emit('close')">×</button>
      </header>

      <div class="dgpm-toolbar">
        <select v-model="expProfileId" class="field dgpm-sel" @change="onExpProfileChange">
          <option v-for="c in connections" :key="c.id" :value="c.id">
            {{ c.name }} ({{ getEngineDisplayName(engineKeyOf(c)) }})
          </option>
        </select>
        <select v-model="expDbName" class="field dgpm-sel-sm">
          <option v-for="d in dbsForProfile(expProfileId)" :key="d.name" :value="d.name">{{ d.name }}</option>
        </select>
        <label class="dgpm-check">
          <input v-model="expAnalyze" type="checkbox" />
          <span>实际执行分析 (EXPLAIN ANALYZE)</span>
        </label>
        <button type="button" class="btn btn-primary btn-sm" :disabled="expLoading" @click="runVisualExplain">
          {{ expLoading ? '分析中...' : '生成可视化计划' }}
        </button>
      </div>

      <textarea
        v-model="expSql"
        class="field dgpm-sql-input"
        rows="2"
        placeholder="输入或粘贴待分析的 SELECT / UPDATE / DELETE 语句..."
      />

      <div v-if="expError" class="status-banner-error">{{ expError }}</div>

      <!-- Bottleneck Diagnostics Strip -->
      <div v-if="expPlan && expPlan.summaryWarnings.length > 0" class="dgpm-diag-strip">
        <span class="dgpm-diag-title">瓶颈诊断:</span>
        <span v-for="(w, wi) in expPlan.summaryWarnings" :key="wi" class="dgpm-diag-pill">{{ w }}</span>
      </div>

      <!-- Horizontal Flamegraph Strip -->
      <div v-if="expPlan && expFlameBars.length > 0" class="dgpm-flame-panel">
        <div class="dgpm-flame-head">
          <span class="dgpm-sub-title">算子耗时 / 开销火焰图</span>
          <div class="dgpm-seg">
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: expFlameMetric === 'cost' }"
              @click="expFlameMetric = 'cost'"
            >
              按 Cost 占比
            </button>
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: expFlameMetric === 'time' }"
              @click="expFlameMetric = 'time'"
            >
              按实际耗时 (ms)
            </button>
          </div>
        </div>
        <div class="dgpm-flame-bars">
          <button
            v-for="bar in expFlameBars"
            :key="`fb-${bar.id}`"
            type="button"
            class="dgpm-flame-row"
            :class="{ selected: expSelectedNodeId === bar.id }"
            @click="selectExplainNode(bar.id)"
          >
            <span class="dgpm-flame-name" :title="`${bar.label} ${bar.objectName}`">
              {{ bar.label }} <span v-if="bar.objectName" class="dgpm-muted">({{ bar.objectName }})</span>
            </span>
            <span class="dgpm-flame-track">
              <span
                class="dgpm-flame-fill"
                :class="`sev-${bar.severity}`"
                :style="{ width: `${Math.max(4, expFlameMetric === 'time' ? bar.timePct : bar.costPct)}%` }"
              />
            </span>
            <span class="dgpm-flame-val">{{ bar.valueLabel }}</span>
            <span v-for="b in bar.badges" :key="b" class="dgpm-mini-danger">{{ b }}</span>
          </button>
        </div>
      </div>

      <!-- Interactive SVG Operator Tree + Right Inspector -->
      <div class="dgpm-explain-split">
        <div class="dgpm-svg-canvas">
          <div v-if="!expPlan" class="dgpm-empty">
            点击「生成可视化计划」以渲染交互式算子拓扑树与瓶颈火焰图。
          </div>
          <svg
            v-else
            :width="expTreeLayout.width"
            :height="expTreeLayout.height"
            class="dgpm-explain-svg"
          >
            <path
              v-for="edge in expTreeLayout.edges"
              :key="`${edge.fromId}-${edge.toId}`"
              :d="edge.pathD"
              class="dgpm-svg-edge"
            />
            <g
              v-for="ln in expTreeLayout.nodes"
              :key="ln.node.id"
              :transform="`translate(${ln.x}, ${ln.y})`"
              class="dgpm-svg-node"
              :class="[`sev-${ln.severity}`, { selected: expSelectedNodeId === ln.node.id }]"
              @click="selectExplainNode(ln.node.id)"
            >
              <rect :width="ln.width" :height="ln.height" rx="8" ry="8" class="dgpm-node-rect" />
              <text x="10" y="21" class="dgpm-node-op">
                {{ ln.node.operation.length > 26 ? `${ln.node.operation.slice(0, 25)}…` : ln.node.operation }}
              </text>
              <text x="10" y="39" class="dgpm-node-obj">
                {{ ln.node.objectName || ln.node.indexName || '中间算子' }}
              </text>
              <text x="10" y="57" class="dgpm-node-meta">
                Cost {{ ln.node.costPct.toFixed(1) }}% · 预估 {{ ln.node.estRows }} 行
              </text>
              <text x="10" y="74" class="dgpm-node-warn">
                {{ ln.badges.join(' · ') || (ln.node.actualRows !== null && ln.node.actualRows !== undefined ? `实际 ${ln.node.actualRows} 行` : '正常') }}
              </text>
            </g>
          </svg>
        </div>

        <aside class="dgpm-inspector">
          <div class="dgpm-sub-title">算子详情检查器</div>
          <div v-if="!expSelectedNode" class="dgpm-empty-sm">点击左侧任意算子节点查看详细指标</div>
          <div v-else class="dgpm-kv-list">
            <div class="dgpm-kv"><span>算子类型</span><strong>{{ expSelectedNode.operation }}</strong></div>
            <div class="dgpm-kv"><span>目标对象</span><span class="dgpm-mono">{{ expSelectedNode.objectName || '-' }}</span></div>
            <div class="dgpm-kv"><span>命中索引</span><span class="dgpm-mono">{{ expSelectedNode.indexName || '未使用索引' }}</span></div>
            <div class="dgpm-kv"><span>总 / 自身 Cost</span><span class="dgpm-mono">{{ expSelectedNode.totalCost.toFixed(2) }} / {{ expSelectedNode.selfCost.toFixed(2) }} ({{ expSelectedNode.costPct.toFixed(1) }}%)</span></div>
            <div class="dgpm-kv"><span>实际耗时</span><span class="dgpm-mono">{{ expSelectedNode.actualTimeMs !== null && expSelectedNode.actualTimeMs !== undefined ? `${expSelectedNode.actualTimeMs.toFixed(3)} ms` : '未启用 ANALYZE' }}</span></div>
            <div class="dgpm-kv"><span>预估 / 实际行数</span><span class="dgpm-mono">{{ expSelectedNode.estRows }} / {{ expSelectedNode.actualRows ?? '-' }}</span></div>
            <div v-if="expSelectedNode.rowSkewRatio" class="dgpm-kv">
              <span>行数偏差倍率</span>
              <span class="dgpm-mini-danger">{{ expSelectedNode.rowSkewRatio.toFixed(1) }}x</span>
            </div>
            <div v-if="expSelectedNode.filter" class="dgpm-kv-block">
              <div class="dgpm-muted">过滤条件 (Filter)</div>
              <code class="dgpm-code-inline">{{ expSelectedNode.filter }}</code>
            </div>
            <div v-if="expSelectedNode.warnings.length > 0" class="dgpm-kv-block">
              <div class="dgpm-muted">诊断告警</div>
              <div v-for="(w, i) in expSelectedNode.warnings" :key="i" class="dgpm-diag-pill">{{ w }}</div>
            </div>
          </div>
        </aside>
      </div>
    </div>

    <!-- ==================== 2. Find Usages (Alt+F7) + Safe Rename (Shift+F6) ==================== -->
    <div v-else-if="mode === 'usages-rename'" class="modal-card dgpm-card dgpm-wide">
      <header class="dgpm-header">
        <div class="dgpm-head-left">
          <h3 class="dgpm-title">跨库引用查找与安全重命名重构</h3>
          <div class="dgpm-seg">
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: urSubTab === 'usages' }"
              @click="urSubTab = 'usages'"
            >
              查找引用 (Alt+F7)
            </button>
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: urSubTab === 'rename' }"
              @click="urSubTab = 'rename'"
            >
              安全重命名 (Shift+F6)
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭引用与重构弹窗" @click="emit('close')">×</button>
      </header>

      <div class="dgpm-toolbar">
        <select v-model="urProfileId" class="field dgpm-sel" @change="onUrProfileChange">
          <option v-for="c in connections" :key="c.id" :value="c.id">{{ c.name }}</option>
        </select>
        <select v-model="urDbName" class="field dgpm-sel-sm">
          <option v-for="d in dbsForProfile(urProfileId)" :key="d.name" :value="d.name">{{ d.name }}</option>
        </select>
        <input
          v-model="urWorkspaceDir"
          class="field"
          style="flex: 1"
          placeholder="可选：附带扫描本地 SQL 脚本目录路径..."
        />
      </div>

      <!-- Sub-tab A: Find Usages -->
      <template v-if="urSubTab === 'usages'">
        <div class="dgpm-toolbar">
          <input
            v-model="urTargetName"
            class="field dgpm-mono"
            style="flex: 1"
            placeholder="输入目标对象名（表名、视图名、字段名或过程名）..."
            @keydown.enter.prevent="runFindUsages"
          />
          <input
            v-model="urParentTable"
            class="field dgpm-mono"
            style="width: 190px"
            placeholder="可选：所属表名（查字段时）"
          />
          <button type="button" class="btn btn-primary btn-sm" :disabled="urLoading" @click="runFindUsages">
            {{ urLoading ? '扫描引用中...' : '查找全部引用' }}
          </button>
        </div>

        <div class="dgpm-filter-chips">
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'all' }" @click="urKindFilter = 'all'">
            全部 ({{ urHits.length }})
          </button>
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'view' }" @click="urKindFilter = 'view'">
            视图 ({{ urHits.filter((h) => h.sourceKind === 'view').length }})
          </button>
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'routine' }" @click="urKindFilter = 'routine'">
            过程/函数 ({{ urHits.filter((h) => h.sourceKind === 'routine').length }})
          </button>
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'trigger' }" @click="urKindFilter = 'trigger'">
            触发器 ({{ urHits.filter((h) => h.sourceKind === 'trigger').length }})
          </button>
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'foreign_key' }" @click="urKindFilter = 'foreign_key'">
            外键 ({{ urHits.filter((h) => h.sourceKind === 'foreign_key').length }})
          </button>
          <button type="button" class="dgpm-chip" :class="{ active: urKindFilter === 'script_file' }" @click="urKindFilter = 'script_file'">
            脚本文件 ({{ urHits.filter((h) => h.sourceKind === 'script_file').length }})
          </button>
        </div>

        <div v-if="urError" class="status-banner-error">{{ urError }}</div>

        <div class="dgpm-scroll-box">
          <div v-if="filteredUsageHits.length === 0" class="dgpm-empty">
            {{ urLoading ? '正在跨视图、过程、触发器、外键与脚本文件扫描引用...' : '暂无匹配引用，请输入目标对象名称并点击「查找全部引用」。' }}
          </div>
          <div
            v-for="(hit, idx) in filteredUsageHits"
            :key="`${hit.sourceKind}-${hit.objectName}-${hit.line}-${idx}`"
            class="dgpm-usage-row"
            @click="emit('jump-to-usage', hit)"
          >
            <div class="dgpm-usage-head">
              <span class="pill pill-accent">{{ usageKindLabel(hit.sourceKind) }}</span>
              <strong class="dgpm-mono">{{ hit.schemaName ? `${hit.schemaName}.` : '' }}{{ hit.objectName }}</strong>
              <span class="dgpm-muted dgpm-mono">第 {{ hit.line }} 行</span>
              <span v-if="hit.filePath" class="dgpm-muted dgpm-mono" style="margin-left: auto">{{ hit.filePath }}</span>
            </div>
            <pre class="dgpm-usage-snippet">{{ hit.snippet }}</pre>
          </div>
        </div>
      </template>

      <!-- Sub-tab B: Safe Rename Refactor -->
      <template v-else>
        <div class="dgpm-toolbar">
          <select v-model="renTargetKind" class="field" style="width: 120px">
            <option value="table">重命名表</option>
            <option value="column">重命名字段</option>
          </select>
          <input
            v-model="renTableName"
            class="field dgpm-mono"
            style="width: 170px"
            placeholder="所属表名"
          />
          <input
            v-model="renOldName"
            class="field dgpm-mono"
            style="flex: 1"
            placeholder="原名称"
          />
          <span class="dgpm-muted">→</span>
          <input
            v-model="renNewName"
            class="field dgpm-mono"
            style="flex: 1"
            placeholder="新名称"
          />
          <button type="button" class="btn btn-primary btn-sm" :disabled="renLoading" @click="runPreviewSafeRename">
            {{ renLoading ? '生成预览...' : '预览重命名 DDL' }}
          </button>
        </div>

        <div v-if="renError" class="status-banner-error">{{ renError }}</div>

        <template v-if="renPlan">
          <div v-if="renPlan.warnings.length > 0" class="dgpm-diag-strip">
            <span v-for="(w, i) in renPlan.warnings" :key="i" class="dgpm-diag-pill">{{ w }}</span>
          </div>
          <div class="dgpm-sub-title">
            受影响依赖对象 ({{ renPlan.dependentUsages.length }}) · 预览重构 DDL ({{ renPlan.ddlStatements.length }} 条)
          </div>
          <pre class="code-viewer dgpm-code-tall">{{ renPlan.ddlStatements.join('\n\n') || '-- 未生成变更语句' }}</pre>
          <div class="dgpm-footer">
            <button type="button" class="btn btn-sm" @click="copyTextHelper(renPlan.ddlStatements.join('\n\n'), '重构 DDL')">
              复制 DDL
            </button>
            <button type="button" class="btn btn-sm" @click="openRefactorDdlInConsole">
              在新控制台打开
            </button>
            <button
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="renPlan.ddlStatements.length === 0"
              @click="handleConfirmSafeRename"
            >
              确认执行重构
            </button>
          </div>
        </template>
        <div v-else class="dgpm-empty">
          填写原名称与新名称后点击「预览重命名 DDL」，将自动级联生成 ALTER TABLE 与关联视图改写脚本。
        </div>
      </template>
    </div>

    <!-- ==================== 3. SQL Generator (Ctrl+Alt+G) ==================== -->
    <div v-else-if="mode === 'sql-generator'" class="modal-card dgpm-card dgpm-wide">
      <header class="dgpm-header">
        <div class="dgpm-head-left">
          <h3 class="dgpm-title">SQL 生成器 (Ctrl+Alt+G) · 多对象拓扑排序 DDL</h3>
          <span class="pill pill-accent">已选 {{ selectedSgObjects.length }} 个对象</span>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭 SQL 生成器" @click="emit('close')">×</button>
      </header>

      <div class="dgpm-toolbar">
        <select v-model="sgProfileId" class="field dgpm-sel" @change="onSgProfileChange">
          <option v-for="c in connections" :key="c.id" :value="c.id">{{ c.name }}</option>
        </select>
        <select v-model="sgDbName" class="field dgpm-sel-sm" @change="loadSqlGeneratorObjects()">
          <option v-for="d in dbsForProfile(sgProfileId)" :key="d.name" :value="d.name">{{ d.name }}</option>
        </select>
        <input v-model="sgSearch" class="field" style="flex: 1" placeholder="筛选表、视图或存储过程..." />
        <button type="button" class="btn btn-sm" @click="sgSelectAll('all')">全选</button>
        <button type="button" class="btn btn-sm" @click="sgSelectAll('table')">仅选表</button>
        <button type="button" class="btn btn-sm" @click="sgSelectAll('none')">清空</button>
      </div>

      <div class="dgpm-sg-options">
        <label class="dgpm-check"><input v-model="sgDropIfExists" type="checkbox" /> <span>DROP IF EXISTS</span></label>
        <label class="dgpm-check"><input v-model="sgIncludePkFk" type="checkbox" /> <span>主键与外键</span></label>
        <label class="dgpm-check"><input v-model="sgIncludeIndexes" type="checkbox" /> <span>索引</span></label>
        <label class="dgpm-check"><input v-model="sgIncludeComments" type="checkbox" /> <span>注释</span></label>
        <label class="dgpm-check"><input v-model="sgIncludeGrants" type="checkbox" /> <span>权限 GRANT</span></label>
        <input
          v-if="sgIncludeGrants"
          v-model="sgGrantUser"
          class="field dgpm-mono"
          style="width: 140px; padding: 2px 6px; font-size: 11.5px"
          placeholder="授权目标角色/用户"
        />
        <label class="dgpm-check">
          <input v-model="sgTopoSort" type="checkbox" />
          <span>按外键依赖拓扑排序</span>
        </label>
      </div>

      <div v-if="sgGeneratedResult.warnings.length > 0" class="dgpm-diag-strip">
        <span v-for="(w, i) in sgGeneratedResult.warnings" :key="i" class="dgpm-diag-pill">{{ w }}</span>
      </div>

      <div class="dgpm-sg-split">
        <aside class="dgpm-sg-list">
          <div v-if="sgLoading" class="dgpm-empty-sm">正在加载数据库对象...</div>
          <label
            v-for="obj in filteredSgObjects"
            :key="sgObjectKey(obj)"
            class="dgpm-sg-item"
          >
            <input
              type="checkbox"
              :checked="sgSelectedKeys.includes(sgObjectKey(obj))"
              @change="toggleSgObject(obj)"
            />
            <span class="dgpm-kind-tag">{{ obj.kind.toUpperCase() }}</span>
            <span class="dgpm-mono dgpm-ellipsis">{{ obj.name }}</span>
          </label>
        </aside>

        <section class="dgpm-sg-preview">
          <div class="dgpm-sub-title">
            实时 DDL 预览（生成顺序：{{ sgGeneratedResult.orderedNames.slice(0, 8).join(' → ') }}{{ sgGeneratedResult.orderedNames.length > 8 ? ' ...' : '' }}）
          </div>
          <pre class="code-viewer dgpm-code-tall">{{ sgGeneratedResult.sql || '-- 请在左侧勾选至少一个数据库对象' }}</pre>
        </section>
      </div>

      <footer class="dgpm-footer">
        <button
          type="button"
          class="btn btn-sm"
          :disabled="!sgGeneratedResult.sql"
          @click="copyTextHelper(sgGeneratedResult.sql, '生成的 DDL')"
        >
          复制全部 DDL
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="!sgGeneratedResult.sql"
          @click="openGeneratedSqlInConsole"
        >
          在新控制台打开
        </button>
        <button
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="!sgGeneratedResult.sql"
          @click="saveGeneratedSqlFile"
        >
          保存为 .sql 文件
        </button>
      </footer>
    </div>

    <!-- ==================== 4. Console Sessions Manager + Streaming Large SQL ==================== -->
    <div v-else-if="mode === 'sessions-stream'" class="modal-card dgpm-card dgpm-wide">
      <header class="dgpm-header">
        <div class="dgpm-head-left">
          <h3 class="dgpm-title">独立控制台会话管理 &amp; 多 GB 大脚本流式执行</h3>
          <div class="dgpm-seg">
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: ssSubTab === 'sessions' }"
              @click="ssSubTab = 'sessions'"
            >
              活跃控制台会话 ({{ sessList.length }})
            </button>
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: ssSubTab === 'stream' }"
              @click="ssSubTab = 'stream'"
            >
              流式执行大脚本 (.sql)
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭会话与流式执行弹窗" @click="emit('close')">×</button>
      </header>

      <!-- Sub-tab A: Active Console Sessions -->
      <template v-if="ssSubTab === 'sessions'">
        <div class="dgpm-toolbar">
          <select v-model="sessFilterProfileId" class="field dgpm-sel" @change="refreshSessions">
            <option value="">全部数据源会话</option>
            <option v-for="c in connections" :key="c.id" :value="c.id">{{ c.name }}</option>
          </select>
          <button type="button" class="btn btn-sm" :disabled="sessLoading" @click="refreshSessions">
            {{ sessLoading ? '刷新中...' : '刷新会话列表' }}
          </button>
        </div>

        <div v-if="sessError" class="status-banner-error">{{ sessError }}</div>

        <div class="dgpm-scroll-box">
          <div v-if="sessList.length === 0" class="dgpm-empty">
            当前暂无活跃的独立控制台会话（打开查询控制台执行语句后将自动在此显示）。
          </div>
          <table v-else class="designer-table">
            <thead>
              <tr>
                <th>数据源</th>
                <th>会话 ID</th>
                <th>事务状态</th>
                <th>未提交语句</th>
                <th>search_path</th>
                <th>最近活跃</th>
                <th style="text-align: right">会话操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="s in sessList" :key="s.sessionKey">
                <td><strong>{{ s.profileName }}</strong></td>
                <td class="dgpm-mono">{{ s.sessionId }}</td>
                <td>
                  <span class="pill" :class="s.inTransaction ? 'pill-test' : 'pill-dev'">
                    {{ s.inTransaction ? '事务中' : '空闲' }}
                  </span>
                  <span v-if="s.manualMode" class="pill pill-neutral" style="margin-left: 4px">手动提交</span>
                </td>
                <td class="dgpm-mono">{{ s.pendingStatements }}</td>
                <td class="dgpm-mono">{{ s.searchPath.join(', ') || '-' }}</td>
                <td class="dgpm-muted">{{ s.lastUsedSecsAgo }}s 前</td>
                <td style="text-align: right; white-space: nowrap">
                  <button
                    type="button"
                    class="cell-inline-btn"
                    :disabled="!s.inTransaction || sessBusyKey === s.sessionKey"
                    @click="handleSessionAction(s, 'commit')"
                  >
                    Commit
                  </button>
                  <button
                    type="button"
                    class="cell-inline-btn"
                    :disabled="!s.inTransaction || sessBusyKey === s.sessionKey"
                    @click="handleSessionAction(s, 'rollback')"
                  >
                    Rollback
                  </button>
                  <button
                    type="button"
                    class="cell-inline-btn"
                    style="color: var(--prod)"
                    :disabled="sessBusyKey === s.sessionKey"
                    @click="handleSessionAction(s, 'disconnect')"
                  >
                    Disconnect
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Sub-tab B: Multi-GB Large SQL Streaming Executor -->
      <template v-else>
        <div class="dgpm-toolbar">
          <select v-model="streamProfileId" class="field dgpm-sel" @change="onStreamProfileChange">
            <option v-for="c in connections" :key="c.id" :value="c.id">{{ c.name }}</option>
          </select>
          <select v-model="streamDbName" class="field dgpm-sel-sm">
            <option v-for="d in dbsForProfile(streamProfileId)" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
          <input
            v-model="streamSessionId"
            class="field dgpm-mono"
            style="width: 165px"
            placeholder="可选：复用会话 ID"
          />
        </div>

        <div class="dgpm-toolbar">
          <input
            v-model="streamFilePath"
            class="field dgpm-mono"
            style="flex: 1"
            placeholder="选择或输入本地超大 .sql 脚本路径（支持多 GB 零全量加载流式执行）..."
          />
          <button type="button" class="btn btn-sm" @click="pickLargeSqlFile">选择 .sql 文件...</button>
        </div>

        <div class="dgpm-toolbar">
          <label class="dgpm-check">
            <input v-model="streamContinueOnError" type="checkbox" />
            <span>遇错跳过并继续执行后续语句 (Continue on Error)</span>
          </label>
          <button
            type="button"
            class="btn btn-primary btn-sm"
            style="margin-left: auto"
            :disabled="streamRunning || !streamFilePath.trim()"
            @click="startLargeSqlStream"
          >
            {{ streamRunning ? '流式执行中...' : '开始流式执行' }}
          </button>
        </div>

        <div v-if="streamError" class="status-banner-error">{{ streamError }}</div>

        <div v-if="streamProgress" class="dgpm-stream-card">
          <div class="dgpm-stream-stats">
            <span class="pill" :class="streamProgress.state === 'completed' ? 'pill-dev' : streamProgress.state === 'failed' ? 'pill-prod' : 'pill-accent'">
              状态: {{ streamProgress.state }}
            </span>
            <span class="dgpm-mono">
              进度: {{ formatByteSize(streamProgress.bytesProcessed) }} / {{ formatByteSize(streamProgress.totalBytes) }} ({{ streamPct }}%)
            </span>
            <span class="pill pill-dev">成功语句: {{ streamProgress.statementsExecuted }}</span>
            <span class="pill" :class="streamProgress.statementsFailed > 0 ? 'pill-prod' : 'pill-neutral'">
              失败语句: {{ streamProgress.statementsFailed }}
            </span>
            <span class="dgpm-muted">耗时 {{ streamProgress.durationMs }} ms</span>
          </div>

          <div class="dgpm-progress-track">
            <div class="dgpm-progress-fill" :style="{ width: `${streamPct}%` }" />
          </div>

          <div v-if="streamProgress.errorsSample.length > 0" class="dgpm-errors-box">
            <div class="dgpm-sub-title">错误样本报告 ({{ streamProgress.errorsSample.length }})</div>
            <div v-for="(errLine, i) in streamProgress.errorsSample" :key="i" class="dgpm-err-line">
              {{ errLine }}
            </div>
          </div>
        </div>
      </template>
    </div>

    <!-- ==================== 5. Clipboard History + Diff + Paste as Virtual Grid ==================== -->
    <div v-else-if="mode === 'clipboard-grid'" class="modal-card dgpm-card dgpm-wide">
      <header class="dgpm-header">
        <div class="dgpm-head-left">
          <h3 class="dgpm-title">剪贴板工作台 (Ctrl+Shift+V)</h3>
          <div class="dgpm-seg">
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: cgSubTab === 'history' }"
              @click="cgSubTab = 'history'"
            >
              剪贴板历史 ({{ mergedClipboardHistory.length }})
            </button>
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: cgSubTab === 'diff' }"
              @click="cgSubTab = 'diff'"
            >
              选区 vs 剪贴板 Diff
            </button>
            <button
              type="button"
              class="dgpm-seg-btn"
              :class="{ active: cgSubTab === 'grid' }"
              @click="cgSubTab = 'grid'"
            >
              粘贴为交互式结果网格
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭剪贴板工作台" @click="emit('close')">×</button>
      </header>

      <!-- Sub-tab A: Clipboard History (Recent 20) -->
      <template v-if="cgSubTab === 'history'">
        <div class="dgpm-toolbar">
          <input v-model="cbSearch" class="field" style="flex: 1" placeholder="筛选最近 20 条剪贴板历史..." />
          <button type="button" class="btn btn-sm" @click="captureSystemClipboardToHistory">采集系统剪贴板</button>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="mergedClipboardHistory.length === 0"
            @click="handleClearClipboardHistory"
          >
            清空历史
          </button>
        </div>

        <div class="dgpm-sg-split">
          <aside class="dgpm-sg-list">
            <div v-if="mergedClipboardHistory.length === 0" class="dgpm-empty-sm">
              暂无历史记录，可点击「采集系统剪贴板」或复制 SQL 后自动记录。
            </div>
            <button
              v-for="(entry, idx) in mergedClipboardHistory"
              :key="entry.id"
              type="button"
              class="dgpm-cb-item"
              :class="{ active: activeCbEntry?.id === entry.id }"
              @click="selectedCbId = entry.id"
              @dblclick="handlePasteHistoryEntry(entry)"
            >
              <span class="dgpm-cb-idx">#{{ idx + 1 }}</span>
              <span class="dgpm-mono dgpm-ellipsis">{{ entry.text.replace(/\s+/g, ' ').slice(0, 60) }}</span>
              <span class="dgpm-muted">{{ formatCbTimestamp(entry.createdAt) }}</span>
            </button>
          </aside>

          <section class="dgpm-sg-preview">
            <div class="dgpm-sub-title">内容预览（双击左侧条目或点击下方按钮一键粘贴）</div>
            <pre class="code-viewer dgpm-code-tall">{{ activeCbEntry?.text || '-- 未选择条目' }}</pre>
            <div class="dgpm-footer">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!activeCbEntry"
                @click="sendActiveCbToDiff"
              >
                与选区对比 Diff
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!activeCbEntry"
                @click="sendActiveCbToGrid"
              >
                转为结果网格
              </button>
              <button
                type="button"
                class="btn btn-primary btn-sm"
                :disabled="!activeCbEntry"
                @click="pasteActiveCbEntry"
              >
                一键粘贴到编辑器
              </button>
            </div>
          </section>
        </div>
      </template>

      <!-- Sub-tab B: Selection vs Clipboard Side-by-Side Line Diff -->
      <template v-else-if="cgSubTab === 'diff'">
        <div class="dgpm-diff-inputs">
          <div class="dgpm-diff-col">
            <div class="dgpm-sub-title">当前编辑器选区 (Left)</div>
            <textarea v-model="diffLeftText" class="field dgpm-mono" rows="4" placeholder="粘贴或编辑左侧基准文本..." />
          </div>
          <div class="dgpm-diff-col">
            <div class="dgpm-diff-col-head">
              <span class="dgpm-sub-title">剪贴板内容 (Right)</span>
              <button type="button" class="btn btn-sm" @click="readClipboardIntoDiffRight">读取系统剪贴板</button>
            </div>
            <textarea v-model="diffRightText" class="field dgpm-mono" rows="4" placeholder="粘贴或读取右侧剪贴板文本..." />
          </div>
        </div>

        <div class="dgpm-toolbar">
          <span class="pill pill-dev">相同行: {{ clipboardDiffResult.sameCount }}</span>
          <span class="pill pill-test">变更行: {{ clipboardDiffResult.changedCount }}</span>
          <span class="pill pill-prod">删除行: {{ clipboardDiffResult.removedCount }}</span>
          <span class="pill pill-accent">新增行: {{ clipboardDiffResult.addedCount }}</span>
        </div>

        <div class="dgpm-scroll-box dgpm-diff-grid-box">
          <table class="dgpm-diff-table">
            <thead>
              <tr>
                <th style="width: 38px">#</th>
                <th>编辑器选区</th>
                <th style="width: 38px">#</th>
                <th>剪贴板文本</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, rIdx) in clipboardDiffResult.rows" :key="rIdx" :class="`diff-${row.kind}`">
                <td class="dgpm-diff-ln">{{ row.leftLineNo ?? '' }}</td>
                <td class="dgpm-diff-txt">{{ row.leftText }}</td>
                <td class="dgpm-diff-ln">{{ row.rightLineNo ?? '' }}</td>
                <td class="dgpm-diff-txt">{{ row.rightText }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Sub-tab C: Paste Terminal ASCII / psql / Markdown / CSV / JSON as Virtual Grid -->
      <template v-else>
        <div class="dgpm-toolbar">
          <input
            v-model="virtualTabTitle"
            class="field"
            style="width: 220px"
            placeholder="新虚拟结果页名称"
          />
          <button type="button" class="btn btn-sm" @click="readClipboardIntoGridInput">从剪贴板读取文本</button>
          <span v-if="parsedVirtualGrid.format !== 'empty'" class="pill pill-accent">
            识别格式: {{ parsedVirtualGrid.format }}
          </span>
          <span v-if="parsedVirtualGrid.columns.length > 0" class="pill pill-dev">
            {{ parsedVirtualGrid.columns.length }} 列 · {{ parsedVirtualGrid.rows.length }} 行
          </span>
        </div>

        <textarea
          v-model="pasteTableInput"
          class="field dgpm-mono"
          rows="6"
          placeholder="粘贴终端 mysql> +----+----+ ASCII 框线表、psql 表、Markdown 表格、CSV/TSV 或 JSON 数组..."
        />

        <div v-if="parsedVirtualGrid.warnings.length > 0" class="dgpm-diag-strip">
          <span v-for="(w, i) in parsedVirtualGrid.warnings" :key="i" class="dgpm-diag-pill">{{ w }}</span>
        </div>

        <div class="dgpm-scroll-box" style="max-height: 220px">
          <div v-if="parsedVirtualGrid.columns.length === 0" class="dgpm-empty-sm">
            粘贴任意表格文本后将在此实时预览解析结果。
          </div>
          <table v-else class="designer-table">
            <thead>
              <tr>
                <th v-for="col in parsedVirtualGrid.columns" :key="col" class="dgpm-mono">{{ col }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, rIdx) in parsedVirtualGrid.rows.slice(0, 12)" :key="rIdx">
                <td v-for="col in parsedVirtualGrid.columns" :key="col" class="dgpm-mono">
                  {{ row[col] === null ? 'NULL' : String(row[col]) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <footer class="dgpm-footer">
          <button
            type="button"
            class="btn btn-primary btn-sm"
            :disabled="parsedVirtualGrid.columns.length === 0"
            @click="openParsedVirtualGridTab"
          >
            打开为交互式结果网格页签 ({{ parsedVirtualGrid.rows.length }} 行)
          </button>
        </footer>
      </template>
    </div>
  </div>
</template>

<style scoped>
.dgpm-backdrop {
  z-index: 118;
}

.dgpm-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-height: 90dvh;
  overflow: hidden;
  padding: 15px 18px;
}

.dgpm-wide {
  width: min(1140px, 95vw);
}

.dgpm-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.dgpm-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.dgpm-title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 600;
}

.dgpm-sub-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.dgpm-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.dgpm-sel {
  width: 210px;
}

.dgpm-sel-sm {
  width: 155px;
}

.dgpm-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--text-secondary);
  cursor: pointer;
}

.dgpm-sql-input {
  width: 100%;
  font-family: var(--font-mono);
  font-size: 12px;
  box-sizing: border-box;
  resize: vertical;
}

.dgpm-seg {
  display: inline-flex;
  background: var(--bg-control);
  padding: 2px;
  border-radius: 7px;
  gap: 2px;
}

.dgpm-seg-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  padding: 4px 10px;
  border-radius: 5px;
  cursor: pointer;
}

.dgpm-seg-btn.active {
  background: var(--bg-elevated, var(--bg-island));
  color: var(--accent);
  font-weight: 600;
}

.dgpm-diag-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border-radius: 7px;
  background: color-mix(in srgb, var(--prod) 9%, transparent);
  border: 1px solid color-mix(in srgb, var(--prod) 35%, transparent);
}

.dgpm-diag-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--prod);
}

.dgpm-diag-pill,
.dgpm-mini-danger {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--prod-bg);
  color: var(--prod);
}

.dgpm-flame-panel {
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.dgpm-flame-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.dgpm-flame-bars {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 118px;
  overflow-y: auto;
}

.dgpm-flame-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 6px;
  border-radius: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-primary);
  cursor: pointer;
  text-align: left;
  font-size: 11.5px;
}

.dgpm-flame-row:hover {
  background: var(--bg-hover);
}

.dgpm-flame-row.selected {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.dgpm-flame-name {
  width: 205px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex-shrink: 0;
  font-family: var(--font-mono);
}

.dgpm-flame-track {
  flex: 1;
  height: 10px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}

.dgpm-flame-fill {
  display: block;
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
}

.dgpm-flame-fill.sev-warn {
  background: var(--test);
}

.dgpm-flame-fill.sev-critical {
  background: var(--prod);
}

.dgpm-flame-val {
  width: 132px;
  text-align: right;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  flex-shrink: 0;
}

.dgpm-explain-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 290px;
  gap: 10px;
  flex: 1;
  min-height: 240px;
  overflow: hidden;
}

.dgpm-svg-canvas {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
  overflow: auto;
}

.dgpm-explain-svg {
  display: block;
}

.dgpm-svg-edge {
  fill: none;
  stroke: var(--border-control, #64748b);
  stroke-width: 1.6;
}

.dgpm-svg-node {
  cursor: pointer;
}

.dgpm-node-rect {
  fill: var(--bg-elevated, var(--bg-island));
  stroke: var(--border-control, #64748b);
  stroke-width: 1.4;
}

.dgpm-svg-node.sev-warn .dgpm-node-rect {
  stroke: var(--test);
  stroke-width: 1.8;
}

.dgpm-svg-node.sev-critical .dgpm-node-rect {
  stroke: var(--prod);
  stroke-width: 2.2;
}

.dgpm-svg-node.selected .dgpm-node-rect {
  stroke: var(--accent);
  stroke-width: 2.5;
}

.dgpm-node-op {
  fill: var(--text-primary);
  font-size: 12px;
  font-weight: 700;
  font-family: var(--font-mono);
}

.dgpm-node-obj {
  fill: var(--accent);
  font-size: 11px;
  font-family: var(--font-mono);
}

.dgpm-node-meta {
  fill: var(--text-secondary);
  font-size: 10.5px;
}

.dgpm-node-warn {
  fill: var(--prod);
  font-size: 10.5px;
  font-weight: 600;
}

.dgpm-inspector {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-raised);
  padding: 10px 12px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.dgpm-kv-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 11.5px;
}

.dgpm-kv {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  border-bottom: 1px dashed var(--border-subtle);
  padding-bottom: 4px;
}

.dgpm-kv-block {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.dgpm-code-inline {
  padding: 4px 6px;
  border-radius: 4px;
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 11px;
  word-break: break-word;
}

.dgpm-filter-chips {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dgpm-chip {
  border: 1px solid var(--border-control, var(--border));
  border-radius: 999px;
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-size: 11.5px;
  padding: 2px 10px;
  cursor: pointer;
}

.dgpm-chip.active {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.dgpm-scroll-box {
  flex: 1;
  min-height: 200px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
}

.dgpm-usage-row {
  padding: 8px 12px;
  border-bottom: 1px solid var(--border-subtle);
  cursor: pointer;
}

.dgpm-usage-row:hover {
  background: var(--bg-hover);
}

.dgpm-usage-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  margin-bottom: 4px;
}

.dgpm-usage-snippet {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
}

.dgpm-sg-options {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border-radius: 7px;
  background: var(--bg-raised);
  border: 1px solid var(--border-subtle);
}

.dgpm-sg-split {
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr);
  gap: 10px;
  flex: 1;
  min-height: 260px;
  overflow: hidden;
}

.dgpm-sg-list {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-raised);
  overflow-y: auto;
  padding: 6px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.dgpm-sg-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 6px;
  border-radius: 5px;
  font-size: 12px;
  cursor: pointer;
}

.dgpm-sg-item:hover {
  background: var(--bg-hover);
}

.dgpm-kind-tag {
  font-size: 9px;
  font-family: var(--font-mono);
  font-weight: 700;
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--accent-soft);
  color: var(--accent);
  flex-shrink: 0;
}

.dgpm-sg-preview {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-height: 0;
  overflow: hidden;
}

.dgpm-code-tall {
  flex: 1;
  min-height: 200px;
  max-height: 360px;
  overflow: auto;
  margin: 0;
}

.dgpm-stream-card {
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 12px;
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.dgpm-stream-stats {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 12px;
}

.dgpm-progress-track {
  height: 10px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}

.dgpm-progress-fill {
  height: 100%;
  background: var(--accent);
  transition: width 0.2s ease;
}

.dgpm-errors-box {
  max-height: 170px;
  overflow-y: auto;
  padding: 8px;
  border-radius: 6px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.dgpm-err-line {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--prod);
  word-break: break-word;
}

.dgpm-cb-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 8px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-primary);
  font-size: 11.5px;
  text-align: left;
  cursor: pointer;
}

.dgpm-cb-item:hover {
  background: var(--bg-hover);
}

.dgpm-cb-item.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.dgpm-cb-idx {
  font-family: var(--font-mono);
  font-weight: 700;
  color: var(--accent);
  flex-shrink: 0;
}

.dgpm-diff-inputs {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.dgpm-diff-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.dgpm-diff-col-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.dgpm-diff-table {
  width: 100%;
  border-collapse: collapse;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.dgpm-diff-table th {
  text-align: left;
  padding: 5px 8px;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border);
  font-family: inherit;
  font-size: 11px;
  color: var(--text-secondary);
}

.dgpm-diff-ln {
  padding: 2px 6px;
  color: var(--text-muted);
  text-align: right;
  user-select: none;
  border-right: 1px solid var(--border-subtle);
}

.dgpm-diff-txt {
  padding: 2px 8px;
  white-space: pre-wrap;
  word-break: break-word;
  border-right: 1px solid var(--border-subtle);
}

.dgpm-diff-table tr.diff-removed td:nth-child(2),
.dgpm-diff-table tr.diff-changed td:nth-child(2) {
  background: color-mix(in srgb, var(--prod) 14%, transparent);
}

.dgpm-diff-table tr.diff-added td:nth-child(4),
.dgpm-diff-table tr.diff-changed td:nth-child(4) {
  background: color-mix(in srgb, var(--dev) 14%, transparent);
}

.dgpm-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--border-subtle);
}

.dgpm-empty,
.dgpm-empty-sm {
  padding: 24px 14px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12px;
}

.dgpm-mono {
  font-family: var(--font-mono);
}

.dgpm-muted {
  color: var(--text-muted);
  font-size: 11px;
}

.dgpm-ellipsis {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
