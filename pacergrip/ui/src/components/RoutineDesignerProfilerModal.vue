<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  adviseSqlIndexes,
  executeSql,
  inspectOlapClusterMetadata,
  listDatabases,
  listRoutines,
  profileSqlExecution,
  routineDebugSessionAction,
  routineDebugStepRun,
  type ConnectionProfile,
  type DatabaseMeta,
  type IndexAdviceItemDto,
  type IndexAdviceResultDto,
  type OlapClusterSnapshotDto,
  type QueryChunk,
  type RoutineDebugFrameDto,
  type RoutineDebugResultDto,
  type RoutineDebugSessionStateDto,
  type RoutineMeta,
  type SqlProfileResultDto,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey, quoteIdentifier } from '../utils/sqlTools';

type StudioTab = 'routine' | 'debugger' | 'profiler' | 'index' | 'olap';
type RoutineKind = 'PROCEDURE' | 'FUNCTION';
type ParamMode = 'IN' | 'OUT' | 'INOUT';

interface RoutineParamRow {
  id: string;
  mode: ParamMode;
  name: string;
  dataType: string;
  defaultValue: string;
  testValue: string;
}

interface ProfilerBaselineRecord {
  label: string;
  sql: string;
  capturedAt: string;
  result: SqlProfileResultDto;
}

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialSql?: string;
  initialTab?: StudioTab;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (
    e: 'run-statements',
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb?: boolean,
  ): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const activeTab = ref<StudioTab>('routine');
const selectedProfileId = ref('');
const selectedDbName = ref('');
const localDbs = reactive<Record<string, DatabaseMeta[]>>({});

const activeProfile = computed(
  () => sqlConnections.value.find((c) => c.id === selectedProfileId.value) ?? null,
);
const activeEngineKey = computed(() => engineKeyOfProfile(activeProfile.value));

const availableDbs = computed<DatabaseMeta[]>(() => {
  const pid = selectedProfileId.value;
  if (!pid) return [];
  return props.databasesByProfile[pid]?.length
    ? props.databasesByProfile[pid]
    : (localDbs[pid] ?? []);
});

async function ensureDbs(profileId: string) {
  if (!profileId) return;
  if (props.databasesByProfile[profileId]?.length || localDbs[profileId]?.length) return;
  try {
    localDbs[profileId] = await listDatabases(profileId);
  } catch {
    localDbs[profileId] = [];
  }
}

async function onProfileChange() {
  await ensureDbs(selectedProfileId.value);
  if (!availableDbs.value.some((d) => d.name === selectedDbName.value)) {
    selectedDbName.value = availableDbs.value[0]?.name ?? '';
  }
  if (activeTab.value === 'routine') void loadExistingRoutines();
  if (activeTab.value === 'olap') void runOlapInspect();
}

// ==================== TAB 1: ROUTINE DESIGNER ====================
const existingRoutines = ref<RoutineMeta[]>([]);
const routinesLoading = ref(false);
const routineDraft = reactive<{
  kind: RoutineKind;
  name: string;
  returnType: string;
  deterministic: boolean;
  securityType: 'DEFINER' | 'INVOKER';
  comment: string;
  body: string;
}>({
  kind: 'PROCEDURE',
  name: 'sp_calc_order_summary',
  returnType: 'DECIMAL(12,2)',
  deterministic: false,
  securityType: 'DEFINER',
  comment: '计算订单汇总统计',
  body: 'SELECT COUNT(*) AS total_orders, COALESCE(SUM(amount), 0) AS total_amount\nFROM orders\nWHERE user_id = p_user_id;',
});

const routineParams = ref<RoutineParamRow[]>([
  { id: 'rp-1', mode: 'IN', name: 'p_user_id', dataType: 'BIGINT', defaultValue: '', testValue: '1001' },
]);

const testCallRunning = ref(false);
const testCallError = ref('');
const testCallResult = ref<{ columns: string[]; rows: Record<string, unknown>[]; durationMs: number } | null>(null);

async function loadExistingRoutines() {
  if (!selectedProfileId.value || !selectedDbName.value) {
    existingRoutines.value = [];
    return;
  }
  routinesLoading.value = true;
  try {
    existingRoutines.value = await listRoutines(selectedProfileId.value, selectedDbName.value);
  } catch {
    existingRoutines.value = [];
  } finally {
    routinesLoading.value = false;
  }
}

function loadRoutineIntoDesigner(r: RoutineMeta) {
  routineDraft.kind = r.kind.toUpperCase().includes('FUNC') ? 'FUNCTION' : 'PROCEDURE';
  routineDraft.name = r.name;
  if (r.returnType) routineDraft.returnType = r.returnType;
  routineDraft.comment = r.comment ?? '';
  if (r.definition) routineDraft.body = r.definition;
}

function addRoutineParam() {
  routineParams.value.push({
    id: `rp-${Date.now().toString(36)}-${routineParams.value.length}`,
    mode: 'IN',
    name: `p_arg_${routineParams.value.length + 1}`,
    dataType: 'VARCHAR(64)',
    defaultValue: '',
    testValue: '',
  });
}

function removeRoutineParam(idx: number) {
  routineParams.value.splice(idx, 1);
}

function applyRoutineStarterTemplate() {
  const eng = activeEngineKey.value.toLowerCase();
  if (routineDraft.kind === 'FUNCTION') {
    if (eng.includes('postgres') || eng.includes('gauss') || eng.includes('kingbase')) {
      routineDraft.body = 'DECLARE\n  v_result NUMERIC := 0;\nBEGIN\n  SELECT COALESCE(SUM(amount), 0) INTO v_result FROM orders WHERE user_id = p_user_id;\n  RETURN v_result;\nEND;';
    } else {
      routineDraft.body = 'DECLARE v_result DECIMAL(12,2) DEFAULT 0;\nSELECT COALESCE(SUM(amount), 0) INTO v_result FROM orders WHERE user_id = p_user_id;\nRETURN v_result;';
    }
  } else {
    routineDraft.body = 'SELECT COUNT(*) AS total_orders, COALESCE(SUM(amount), 0) AS total_amount\nFROM orders\nWHERE user_id = p_user_id;';
  }
}

const generatedRoutineDdl = computed(() => {
  const eng = activeEngineKey.value.toLowerCase();
  const kind = routineDraft.kind;
  const safeName = quoteIdentifier(routineDraft.name.trim() || 'sp_new_routine', activeEngineKey.value);
  const bodyText = routineDraft.body.trim() || 'SELECT 1;';
  const commentEsc = routineDraft.comment.replace(/'/g, "''");

  const validParams = routineParams.value.filter((p) => p.name.trim() && p.dataType.trim());

  // PostgreSQL / openGauss / KingbaseES
  if (eng.includes('postgres') || eng === 'pg' || eng.includes('gauss') || eng.includes('kingbase')) {
    const paramList = validParams
      .map((p) => {
        const def = p.defaultValue.trim() ? ` DEFAULT ${p.defaultValue.trim()}` : '';
        return `  ${p.mode} ${p.name.trim()} ${p.dataType.trim()}${def}`;
      })
      .join(',\n');
    const returnsLine = kind === 'FUNCTION' ? `\nRETURNS ${routineDraft.returnType.trim() || 'TEXT'}` : '';
    const volatility = kind === 'FUNCTION' && routineDraft.deterministic ? '\nIMMUTABLE' : '';
    const sec = routineDraft.securityType === 'DEFINER' ? '\nSECURITY DEFINER' : '\nSECURITY INVOKER';
    const hasBegin = /^\s*(?:DECLARE|BEGIN)\b/i.test(bodyText);
    const wrappedBody = hasBegin ? bodyText : `BEGIN\n  ${bodyText.replace(/\n/g, '\n  ')}\nEND;`;
    const commentStmt = routineDraft.comment.trim()
      ? `\n\nCOMMENT ON ${kind} ${safeName} IS '${commentEsc}';`
      : '';
    return `CREATE OR REPLACE ${kind} ${safeName}(\n${paramList}\n)${returnsLine}\nLANGUAGE plpgsql${volatility}${sec}\nAS $$\n${wrappedBody}\n$$;${commentStmt}`;
  }

  // Oracle / Dameng DM8
  if (eng.includes('oracle') || eng.includes('dameng') || eng === 'dm') {
    const paramList = validParams
      .map((p) => {
        const mode = p.mode === 'INOUT' ? 'IN OUT' : p.mode;
        return `  ${p.name.trim()} ${mode} ${p.dataType.trim()}`;
      })
      .join(',\n');
    const returnsLine = kind === 'FUNCTION' ? `\nRETURN ${routineDraft.returnType.trim() || 'NUMBER'}` : '';
    const authId = routineDraft.securityType === 'INVOKER' ? '\nAUTHID CURRENT_USER' : '\nAUTHID DEFINER';
    const det = kind === 'FUNCTION' && routineDraft.deterministic ? ' DETERMINISTIC' : '';
    const hasBegin = /^\s*BEGIN\b/i.test(bodyText);
    const wrappedBody = hasBegin ? bodyText : `BEGIN\n  ${bodyText.replace(/\n/g, '\n  ')}\nEND;`;
    return `CREATE OR REPLACE ${kind} ${safeName}(\n${paramList}\n)${returnsLine}${det}${authId} AS\n${wrappedBody}`;
  }

  // SQL Server
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    const paramList = validParams
      .map((p) => {
        const pName = p.name.trim().startsWith('@') ? p.name.trim() : `@${p.name.trim()}`;
        const outKw = p.mode === 'OUT' || p.mode === 'INOUT' ? ' OUTPUT' : '';
        const def = p.defaultValue.trim() ? ` = ${p.defaultValue.trim()}` : '';
        return `  ${pName} ${p.dataType.trim()}${def}${outKw}`;
      })
      .join(',\n');
    const returnsLine = kind === 'FUNCTION' ? `\nRETURNS ${routineDraft.returnType.trim() || 'DECIMAL(12,2)'}` : '';
    return `CREATE OR ALTER ${kind} ${safeName}\n${paramList}${returnsLine}\nAS\nBEGIN\n  SET NOCOUNT ON;\n  ${bodyText.replace(/\n/g, '\n  ')}\nEND;`;
  }

  // MySQL / MariaDB / TiDB / OceanBase default
  const paramList = validParams
    .map((p) => {
      const modePrefix = kind === 'PROCEDURE' ? `${p.mode} ` : '';
      return `  ${modePrefix}${quoteIdentifier(p.name.trim(), activeEngineKey.value)} ${p.dataType.trim()}`;
    })
    .join(',\n');
  const returnsLine = kind === 'FUNCTION' ? `\nRETURNS ${routineDraft.returnType.trim() || 'DECIMAL(12,2)'}` : '';
  const detLine = routineDraft.deterministic ? '\nDETERMINISTIC' : '\nNOT DETERMINISTIC';
  const secLine = `\nSQL SECURITY ${routineDraft.securityType}`;
  const commentLine = routineDraft.comment.trim() ? `\nCOMMENT '${commentEsc}'` : '';
  return `DROP ${kind} IF EXISTS ${safeName};\nCREATE ${kind} ${safeName}(\n${paramList}\n)${returnsLine}${detLine}${secLine}${commentLine}\nBEGIN\n  ${bodyText.replace(/\n/g, '\n  ')}\nEND;`;
});

const generatedTestCallSql = computed(() => {
  const eng = activeEngineKey.value.toLowerCase();
  const safeName = quoteIdentifier(routineDraft.name.trim() || 'sp_new_routine', activeEngineKey.value);
  const inParams = routineParams.value.filter((p) => p.mode !== 'OUT' && p.name.trim());
  const formatArg = (val: string, dataType: string): string => {
    const trimmed = val.trim();
    if (!trimmed) return 'NULL';
    if (/^(?:null|true|false)$/i.test(trimmed) || /^[+-]?\d+(?:\.\d+)?$/.test(trimmed)) {
      return trimmed;
    }
    if (/int|num|dec|float|double|real|bit/i.test(dataType) && /^[+-]?\d+(?:\.\d+)?$/.test(trimmed)) {
      return trimmed;
    }
    if (trimmed.startsWith("'") && trimmed.endsWith("'")) return trimmed;
    return `'${trimmed.replace(/'/g, "''")}'`;
  };
  const args = inParams.map((p) => formatArg(p.testValue || p.defaultValue, p.dataType)).join(', ');
  if (routineDraft.kind === 'FUNCTION') {
    if (eng.includes('oracle') || eng.includes('dameng') || eng === 'dm') {
      return `SELECT ${safeName}(${args}) AS result FROM DUAL;`;
    }
    return `SELECT ${safeName}(${args}) AS result;`;
  }
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    return `EXEC ${safeName} ${args};`;
  }
  return `CALL ${safeName}(${args});`;
});

function deployRoutine() {
  if (!selectedProfileId.value) {
    emit('notify', '请先选择目标数据库连接', true);
    return;
  }
  const ddl = generatedRoutineDdl.value.trim();
  const stmts = ddl.startsWith('DROP ')
    ? [ddl.slice(0, ddl.indexOf(';\n') + 1), ddl.slice(ddl.indexOf(';\n') + 2)]
    : [ddl];
  emit(
    'run-statements',
    stmts,
    `部署${routineDraft.kind === 'FUNCTION' ? '函数' : '存储过程'} ${routineDraft.name}`,
    selectedProfileId.value,
    selectedDbName.value,
    true,
  );
}

async function runRoutineTestCall() {
  if (!selectedProfileId.value) {
    testCallError.value = '请先选择数据库连接';
    return;
  }
  testCallRunning.value = true;
  testCallError.value = '';
  try {
    const cols: string[] = [];
    const rows: Record<string, unknown>[] = [];
    const summary = await executeSql(
      selectedProfileId.value,
      selectedDbName.value || null,
      generatedTestCallSql.value,
      200,
      (chunk: QueryChunk) => {
        if (cols.length === 0 && chunk.columns.length > 0) cols.push(...chunk.columns);
        rows.push(...chunk.rows);
      },
    );
    testCallResult.value = { columns: cols, rows, durationMs: summary.durationMs };
    emit('notify', `测试调用执行完成（${summary.durationMs} ms，返回 ${rows.length} 行）`);
  } catch (err) {
    testCallError.value = err instanceof Error ? err.message : String(err);
  } finally {
    testCallRunning.value = false;
  }
}

// ==================== TAB 1.5: PL STEP DEBUGGER ====================
const debugBreakpoints = ref<number[]>([2]);
const debugDryRunRollback = ref(true);
const debugMaxSteps = ref(120);
const debugRunning = ref(false);
const debugSessionBusy = ref(false);
const debugError = ref('');
const debugResult = ref<RoutineDebugResultDto | null>(null);
const debugCursorIndex = ref(0);
const debugSession = ref<RoutineDebugSessionStateDto | null>(null);
const debugPrevSessionVars = ref<Record<string, string>>({});
const debugVarDrafts = reactive<Record<string, string>>({});
const debugVarSavingName = ref<string | null>(null);

const debugCodeLines = computed(() => {
  const lines = (routineDraft.body || '').replace(/\r\n/g, '\n').split('\n');
  return lines.map((text, idx) => ({ lineNumber: idx + 1, text }));
});

const debugCurrentFrame = computed<RoutineDebugFrameDto | null>(() => {
  const frames = debugResult.value?.frames ?? [];
  if (frames.length === 0) return null;
  const clamped = Math.max(0, Math.min(debugCursorIndex.value, frames.length - 1));
  return frames[clamped] ?? null;
});

const debugPrevFrame = computed<RoutineDebugFrameDto | null>(() => {
  const frames = debugResult.value?.frames ?? [];
  if (debugCursorIndex.value <= 0 || frames.length === 0) return null;
  return frames[debugCursorIndex.value - 1] ?? null;
});

const debugSessionLiveActive = computed(() =>
  Boolean(
    debugSession.value &&
      (debugSession.value.status === 'paused' || debugSession.value.status === 'running'),
  ),
);

const debugCanStepControl = computed(
  () => debugSessionLiveActive.value || Boolean(debugResult.value && debugResult.value.frames.length > 0),
);

const debugActiveLineNumber = computed<number | null>(() =>
  debugSession.value ? debugSession.value.currentLineNumber : (debugCurrentFrame.value?.lineNumber ?? null),
);

const debugActiveStatement = computed<string>(() =>
  debugSession.value ? debugSession.value.currentStatement : (debugCurrentFrame.value?.statement ?? ''),
);

const debugActiveCallStack = computed<string[]>(() =>
  debugSession.value ? debugSession.value.callStack : (debugCurrentFrame.value?.callStack ?? []),
);

const debugHistoryFrames = computed<RoutineDebugFrameDto[]>(() =>
  debugSession.value ? debugSession.value.historyFrames : (debugResult.value?.frames ?? []),
);

const debugSessionStatusClass = computed(() => {
  const st = debugSession.value?.status;
  if (st === 'paused') return 'rdp-pill-paused';
  if (st === 'running') return 'rdp-pill-running';
  if (st === 'completed') return 'rdp-pill-completed';
  if (st === 'error') return 'rdp-pill-error';
  return 'rdp-pill-stopped';
});

const debugWatchVariables = computed(() => {
  const cur = debugSession.value
    ? debugSession.value.variables
    : (debugCurrentFrame.value?.variables ?? debugResult.value?.finalVariables ?? {});
  const prev = debugSession.value
    ? debugPrevSessionVars.value
    : (debugPrevFrame.value?.variables ?? {});
  return Object.entries(cur).map(([name, value]) => ({
    name,
    value,
    changed: Object.prototype.hasOwnProperty.call(prev, name) && prev[name] !== value,
  }));
});

function buildDebugParamMap(): Record<string, string> {
  const paramMap: Record<string, string> = {};
  for (const p of routineParams.value) {
    if (p.name.trim()) {
      paramMap[p.name.trim()] = p.testValue.trim() || p.defaultValue.trim() || 'NULL';
    }
  }
  return paramMap;
}

function applyDebugSessionState(
  nextState: RoutineDebugSessionStateDto,
  prevVars?: Record<string, string>,
) {
  debugPrevSessionVars.value = prevVars ?? { ...(debugSession.value?.variables ?? {}) };
  debugSession.value = nextState;
  for (const existingKey of Object.keys(debugVarDrafts)) {
    if (!Object.prototype.hasOwnProperty.call(nextState.variables, existingKey)) {
      delete debugVarDrafts[existingKey];
    }
  }
  for (const [k, v] of Object.entries(nextState.variables)) {
    debugVarDrafts[k] = v;
  }
}

function toggleDebugBreakpoint(lineNo: number) {
  if (debugBreakpoints.value.includes(lineNo)) {
    debugBreakpoints.value = debugBreakpoints.value.filter((n) => n !== lineNo);
  } else {
    debugBreakpoints.value = [...debugBreakpoints.value, lineNo].sort((a, b) => a - b);
  }
}

async function startInteractiveDebugSession() {
  if (!selectedProfileId.value) {
    debugError.value = '请先选择目标数据库连接';
    return;
  }
  if (!routineDraft.body.trim()) {
    debugError.value = '请先在过程体中编写待调试的 PL / SQL 代码';
    return;
  }
  debugSessionBusy.value = true;
  debugError.value = '';
  try {
    const res = await routineDebugSessionAction({
      action: 'start',
      profileId: selectedProfileId.value,
      dbName: selectedDbName.value,
      routineName: routineDraft.name.trim() || 'sp_debug_routine',
      routineBody: routineDraft.body,
      parameters: buildDebugParamMap(),
      breakpoints: [...debugBreakpoints.value],
      dryRunRollback: debugDryRunRollback.value,
    });
    debugResult.value = null;
    applyDebugSessionState(res, {});
    emit(
      'notify',
      `有状态调试会话已启动 (${res.sessionId})：模式 ${res.engineMode} · 当前停在 L${res.currentLineNumber}`,
    );
  } catch (err) {
    debugError.value = err instanceof Error ? err.message : String(err);
  } finally {
    debugSessionBusy.value = false;
  }
}

async function runInteractiveStepAction(action: 'step_over' | 'step_into' | 'continue') {
  if (debugSession.value?.sessionId) {
    if (!debugSessionLiveActive.value) return;
    debugSessionBusy.value = true;
    debugError.value = '';
    try {
      const prevVars = { ...debugSession.value.variables };
      const res = await routineDebugSessionAction({
        action,
        sessionId: debugSession.value.sessionId,
        breakpoints: [...debugBreakpoints.value],
        dryRunRollback: debugDryRunRollback.value,
      });
      applyDebugSessionState(res, prevVars);
      if (res.status === 'completed' || res.status === 'stopped') {
        emit(
          'notify',
          `调试会话 ${res.status}（步骤 ${res.currentStepIndex}/${res.totalSteps}${res.dryRunRolledBack ? ' · Dry-Run 事务已回滚' : ''}）`,
        );
      }
    } catch (err) {
      debugError.value = err instanceof Error ? err.message : String(err);
    } finally {
      debugSessionBusy.value = false;
    }
    return;
  }
  if (action === 'step_over') debugStepOver();
  else if (action === 'step_into') debugStepInto();
  else debugContinueToBreakpoint();
}

async function stopInteractiveDebugSession() {
  if (!debugSession.value?.sessionId) return;
  debugSessionBusy.value = true;
  debugError.value = '';
  try {
    const prevVars = { ...debugSession.value.variables };
    const res = await routineDebugSessionAction({
      action: 'stop',
      sessionId: debugSession.value.sessionId,
      dryRunRollback: debugDryRunRollback.value,
    });
    applyDebugSessionState(res, prevVars);
    emit(
      'notify',
      res.dryRunRolledBack
        ? `调试会话已终止 (${res.sessionId})：Dry-Run 事务已确认安全回滚`
        : `调试会话已终止 (${res.sessionId})`,
    );
  } catch (err) {
    debugError.value = err instanceof Error ? err.message : String(err);
  } finally {
    debugSessionBusy.value = false;
  }
}

async function setDebugVariableValue(variableName: string) {
  if (!debugSession.value?.sessionId || !debugSessionLiveActive.value) return;
  const variableValue = debugVarDrafts[variableName] ?? '';
  debugVarSavingName.value = variableName;
  debugError.value = '';
  try {
    const prevVars = { ...debugSession.value.variables };
    const res = await routineDebugSessionAction({
      action: 'set_variable',
      sessionId: debugSession.value.sessionId,
      variableName,
      variableValue,
    });
    applyDebugSessionState(res, prevVars);
    emit('notify', `已在线改写变量 ${variableName} = ${variableValue}`);
  } catch (err) {
    debugError.value = err instanceof Error ? err.message : String(err);
  } finally {
    debugVarSavingName.value = null;
  }
}

async function runPlDebugSession() {
  if (!selectedProfileId.value) {
    debugError.value = '请先选择目标数据库连接';
    return;
  }
  if (!routineDraft.body.trim()) {
    debugError.value = '请先在过程体中编写待调试的 PL / SQL 代码';
    return;
  }
  debugRunning.value = true;
  debugError.value = '';
  try {
    const res = await routineDebugStepRun({
      profileId: selectedProfileId.value,
      dbName: selectedDbName.value,
      routineName: routineDraft.name.trim() || 'sp_debug_routine',
      routineBody: routineDraft.body,
      parameters: buildDebugParamMap(),
      breakpoints: [...debugBreakpoints.value],
      dryRunRollback: debugDryRunRollback.value,
      maxSteps: Math.max(10, Math.min(1000, Math.floor(debugMaxSteps.value || 120))),
    });
    debugSession.value = null;
    debugResult.value = res;
    const firstBpIdx = res.frames.findIndex((f) => f.hitBreakpoint);
    debugCursorIndex.value = firstBpIdx >= 0 ? firstBpIdx : 0;
    emit(
      'notify',
      `批量调试跟踪就绪：捕获 ${res.frames.length} 帧（模式 ${res.engineMode}${res.dryRunRolledBack ? ' · 已自动回滚' : ''}）`,
    );
  } catch (err) {
    debugError.value = err instanceof Error ? err.message : String(err);
  } finally {
    debugRunning.value = false;
  }
}

function debugStepOver() {
  const frames = debugResult.value?.frames ?? [];
  if (frames.length === 0) return;
  const curDepth = debugCurrentFrame.value?.callStack.length ?? 1;
  for (let i = debugCursorIndex.value + 1; i < frames.length; i += 1) {
    if (frames[i].callStack.length <= curDepth || frames[i].hitBreakpoint) {
      debugCursorIndex.value = i;
      return;
    }
  }
  debugCursorIndex.value = frames.length - 1;
}

function debugStepInto() {
  const frames = debugResult.value?.frames ?? [];
  if (frames.length === 0) return;
  debugCursorIndex.value = Math.min(frames.length - 1, debugCursorIndex.value + 1);
}

function debugContinueToBreakpoint() {
  const frames = debugResult.value?.frames ?? [];
  if (frames.length === 0) return;
  for (let i = debugCursorIndex.value + 1; i < frames.length; i += 1) {
    if (frames[i].hitBreakpoint || frames[i].status === 'error' || frames[i].status === 'returned') {
      debugCursorIndex.value = i;
      return;
    }
  }
  debugCursorIndex.value = frames.length - 1;
}

function debugResetCursor() {
  debugCursorIndex.value = 0;
}

// ==================== TAB 2: SQL PROFILER & A/B COMPARISON ====================
const profilerSql = ref('SELECT * FROM orders ORDER BY id DESC LIMIT 100;');
const profilerRunning = ref(false);
const profilerError = ref('');
const currentProfile = ref<SqlProfileResultDto | null>(null);
const baselineA = ref<ProfilerBaselineRecord | null>(null);

const STAGE_CATEGORY_COLORS: Record<string, string> = {
  connect: '#64748b',
  parse: '#8b5cf6',
  plan: '#06b6d4',
  optimize: '#0ea5e9',
  execute: '#2563eb',
  io: '#f59e0b',
  lock: '#ef4444',
  fetch: '#10b981',
};

function stageColor(category: string, idx: number): string {
  const key = (category || '').toLowerCase();
  for (const [k, color] of Object.entries(STAGE_CATEGORY_COLORS)) {
    if (key.includes(k)) return color;
  }
  const fallback = ['#2563eb', '#10b981', '#f59e0b', '#8b5cf6', '#06b6d4', '#ec4899'];
  return fallback[idx % fallback.length];
}

function formatUsToMs(us: number): string {
  if (!Number.isFinite(us)) return '0 ms';
  if (us < 1000) return `${Math.round(us)} µs`;
  return `${(us / 1000).toFixed(2)} ms`;
}

async function runSqlProfiler() {
  if (!selectedProfileId.value) {
    profilerError.value = '请先选择数据库连接';
    return;
  }
  if (!profilerSql.value.trim()) {
    profilerError.value = '请输入要剖析的只读 SELECT SQL';
    return;
  }
  profilerRunning.value = true;
  profilerError.value = '';
  try {
    currentProfile.value = await profileSqlExecution(
      selectedProfileId.value,
      selectedDbName.value,
      profilerSql.value.trim(),
    );
  } catch (err) {
    profilerError.value = err instanceof Error ? err.message : String(err);
  } finally {
    profilerRunning.value = false;
  }
}

function saveCurrentAsBaselineA() {
  if (!currentProfile.value) return;
  baselineA.value = {
    label: '基线 A',
    sql: profilerSql.value.trim(),
    capturedAt: new Date().toLocaleTimeString(),
    result: JSON.parse(JSON.stringify(currentProfile.value)) as SqlProfileResultDto,
  };
  emit('notify', '已将当前剖析结果锁定为「基线 A」，修改 SQL 后再次剖析即可对比 A/B 性能差异');
}

const abComparison = computed(() => {
  if (!baselineA.value || !currentProfile.value) return null;
  const a = baselineA.value.result;
  const b = currentProfile.value;
  const deltaUs = b.totalDurationUs - a.totalDurationUs;
  const deltaPct = a.totalDurationUs > 0 ? (deltaUs / a.totalDurationUs) * 100 : 0;
  const rowsDelta = b.rowsReturned - a.rowsReturned;

  const stageNames = new Set<string>([
    ...a.stages.map((s) => s.stage),
    ...b.stages.map((s) => s.stage),
  ]);
  const stageDiffs = Array.from(stageNames).map((stage) => {
    const sa = a.stages.find((x) => x.stage === stage);
    const sb = b.stages.find((x) => x.stage === stage);
    const aUs = sa?.durationUs ?? 0;
    const bUs = sb?.durationUs ?? 0;
    const diffUs = bUs - aUs;
    const diffPct = aUs > 0 ? (diffUs / aUs) * 100 : bUs > 0 ? 100 : 0;
    return { stage, aUs, bUs, diffUs, diffPct };
  });

  return {
    aTotalUs: a.totalDurationUs,
    bTotalUs: b.totalDurationUs,
    deltaUs,
    deltaPct,
    improved: deltaUs < 0,
    aRows: a.rowsReturned,
    bRows: b.rowsReturned,
    rowsDelta,
    stageDiffs,
  };
});

const explainColumns = computed(() => {
  const rows = currentProfile.value?.explainRows ?? [];
  const set = new Set<string>();
  for (const r of rows.slice(0, 30)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
});

// ==================== TAB 3: INDEX ADVISOR ====================
const advisorSql = ref('');
const advisorRunning = ref(false);
const advisorError = ref('');
const advisorResult = ref<IndexAdviceResultDto | null>(null);

async function runIndexAdvisor() {
  if (!selectedProfileId.value) {
    advisorError.value = '请先选择数据库连接';
    return;
  }
  const sql = (advisorSql.value || profilerSql.value).trim();
  if (!sql) {
    advisorError.value = '请输入待分析的 SQL 语句';
    return;
  }
  advisorSql.value = sql;
  advisorRunning.value = true;
  advisorError.value = '';
  try {
    advisorResult.value = await adviseSqlIndexes(
      selectedProfileId.value,
      selectedDbName.value,
      sql,
    );
  } catch (err) {
    advisorError.value = err instanceof Error ? err.message : String(err);
  } finally {
    advisorRunning.value = false;
  }
}

function starsDisplay(stars: number): string {
  const n = Math.max(1, Math.min(3, Math.round(stars || 1)));
  return '★'.repeat(n) + '☆'.repeat(3 - n);
}

function runAdviceDdl(item: IndexAdviceItemDto) {
  if (!selectedProfileId.value || !item.ddl.trim()) return;
  emit(
    'run-statements',
    [item.ddl.trim()],
    `索引优化：${item.tableName}`,
    selectedProfileId.value,
    selectedDbName.value,
    true,
  );
}

// ==================== TAB 4: OLAP CLUSTER INSPECTOR ====================
const olapLoading = ref(false);
const olapError = ref('');
const olapSnapshot = ref<OlapClusterSnapshotDto | null>(null);
const olapSubTab = ref<'nodes' | 'parts' | 'jobs'>('nodes');
const olapSearch = ref('');

async function runOlapInspect() {
  if (!selectedProfileId.value) {
    olapError.value = '请先选择 OLAP 数据库连接 (ClickHouse / Doris / StarRocks)';
    return;
  }
  olapLoading.value = true;
  olapError.value = '';
  try {
    olapSnapshot.value = await inspectOlapClusterMetadata(
      selectedProfileId.value,
      selectedDbName.value || null,
    );
  } catch (err) {
    olapError.value = err instanceof Error ? err.message : String(err);
  } finally {
    olapLoading.value = false;
  }
}

const activeOlapRows = computed<Array<Record<string, unknown>>>(() => {
  const snap = olapSnapshot.value;
  if (!snap) return [];
  const raw =
    olapSubTab.value === 'nodes'
      ? snap.nodes
      : olapSubTab.value === 'parts'
        ? snap.partitionsOrParts
        : snap.backgroundJobs;
  const q = olapSearch.value.trim().toLowerCase();
  if (!q) return raw;
  return raw.filter((row) =>
    Object.values(row).some((v) => String(v ?? '').toLowerCase().includes(q)),
  );
});

const activeOlapColumns = computed(() => {
  const set = new Set<string>();
  for (const r of activeOlapRows.value.slice(0, 50)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
});

async function copyText(text: string, label: string) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', label);
  } catch {
    emit('notify', label);
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    selectedProfileId.value =
      props.initialProfileId || selectedProfileId.value || sqlConnections.value[0]?.id || '';
    await ensureDbs(selectedProfileId.value);
    selectedDbName.value =
      props.initialDbName || selectedDbName.value || availableDbs.value[0]?.name || '';
    if (props.initialSql && props.initialSql.trim()) {
      profilerSql.value = props.initialSql.trim();
      advisorSql.value = props.initialSql.trim();
    }
    if (activeTab.value === 'routine') void loadExistingRoutines();
    if (activeTab.value === 'olap') void runOlapInspect();
  },
  { immediate: true },
);

watch(activeTab, (tab) => {
  if (!props.visible) return;
  if (tab === 'routine') void loadExistingRoutines();
  if (tab === 'olap' && !olapSnapshot.value) void runOlapInspect();
});
</script>

<template>
  <div v-if="visible" class="modal-backdrop rdp-backdrop" @click.self="emit('close')">
    <div class="modal-card rdp-modal">
      <!-- Header -->
      <div class="modal-header rdp-header">
        <div class="rdp-header-left">
          <span>开发与性能调优中心</span>
          <div class="seg-group">
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'routine' }"
              @click="activeTab = 'routine'"
            >
              过程与函数设计器
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'debugger' }"
              @click="activeTab = 'debugger'"
            >
              断点单步调试
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'profiler' }"
              @click="activeTab = 'profiler'"
            >
              SQL 性能火焰图与 A/B
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'index' }"
              @click="activeTab = 'index'"
            >
              智能索引顾问
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'olap' }"
              @click="activeTab = 'olap'"
            >
              OLAP 集群监控
            </button>
          </div>
        </div>

        <div class="rdp-header-right">
          <select v-model="selectedProfileId" class="field rdp-sm" @change="onProfileChange">
            <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
              {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
            </option>
          </select>
          <select v-model="selectedDbName" class="field rdp-sm" @change="activeTab === 'routine' && loadExistingRoutines()">
            <option value="">(默认库)</option>
            <option v-for="d in availableDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
          <button type="button" class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Body -->
      <div class="rdp-body">
        <!-- ==================== TAB 1: ROUTINE DESIGNER ==================== -->
        <div v-if="activeTab === 'routine'" class="rdp-routine-layout">
          <div class="rdp-routine-left">
            <div class="rdp-card">
              <div class="rdp-card-head">
                <strong>对象基础信息</strong>
                <div style="display: flex; gap: 6px; align-items: center">
                  <select
                    v-if="existingRoutines.length > 0"
                    class="field rdp-xs"
                    style="max-width: 170px"
                    @change="
                      ($event.target as HTMLSelectElement).value &&
                        loadRoutineIntoDesigner(
                          existingRoutines.find((r) => r.name === ($event.target as HTMLSelectElement).value)!,
                        )
                    "
                  >
                    <option value="">载入已有过程/函数...</option>
                    <option v-for="r in existingRoutines" :key="`${r.kind}-${r.name}`" :value="r.name">
                      [{{ r.kind }}] {{ r.name }}
                    </option>
                  </select>
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="routinesLoading"
                    @click="loadExistingRoutines"
                  >
                    刷新列表
                  </button>
                </div>
              </div>

              <div class="rdp-form-grid">
                <div class="form-field">
                  <label>对象类型</label>
                  <select v-model="routineDraft.kind" class="field rdp-sm">
                    <option value="PROCEDURE">存储过程 (PROCEDURE)</option>
                    <option value="FUNCTION">标量函数 (FUNCTION)</option>
                  </select>
                </div>
                <div class="form-field">
                  <label>名称</label>
                  <input v-model="routineDraft.name" class="field rdp-sm mono" />
                </div>
                <div v-if="routineDraft.kind === 'FUNCTION'" class="form-field">
                  <label>返回值类型</label>
                  <input v-model="routineDraft.returnType" class="field rdp-sm mono" placeholder="DECIMAL(12,2)" />
                </div>
                <div class="form-field">
                  <label>执行安全上下文</label>
                  <select v-model="routineDraft.securityType" class="field rdp-sm">
                    <option value="DEFINER">DEFINER (定义者权限)</option>
                    <option value="INVOKER">INVOKER (调用者权限)</option>
                  </select>
                </div>
              </div>

              <div class="rdp-inline-row" style="margin-top: 8px">
                <label class="commercial-check">
                  <input v-model="routineDraft.deterministic" type="checkbox" />
                  <span>DETERMINISTIC / 确定性结果</span>
                </label>
                <input
                  v-model="routineDraft.comment"
                  class="field rdp-sm"
                  style="flex: 1"
                  placeholder="业务注释说明..."
                />
              </div>
            </div>

            <!-- Parameter Grid -->
            <div class="rdp-card">
              <div class="rdp-card-head">
                <strong>参数列表 (IN / OUT / INOUT)</strong>
                <button type="button" class="btn btn-sm" @click="addRoutineParam">+ 添加参数</button>
              </div>
              <table class="designer-table">
                <thead>
                  <tr>
                    <th style="width: 78px">方向</th>
                    <th>参数名</th>
                    <th>数据类型</th>
                    <th>默认值</th>
                    <th>测试入参</th>
                    <th style="width: 44px" />
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(p, idx) in routineParams" :key="p.id">
                    <td>
                      <select
                        v-model="p.mode"
                        class="field rdp-xs"
                        :disabled="routineDraft.kind === 'FUNCTION'"
                      >
                        <option value="IN">IN</option>
                        <option value="OUT">OUT</option>
                        <option value="INOUT">INOUT</option>
                      </select>
                    </td>
                    <td><input v-model="p.name" class="field rdp-xs mono" /></td>
                    <td><input v-model="p.dataType" class="field rdp-xs mono" /></td>
                    <td><input v-model="p.defaultValue" class="field rdp-xs mono" placeholder="可选" /></td>
                    <td><input v-model="p.testValue" class="field rdp-xs mono" placeholder="如 1001" /></td>
                    <td>
                      <button type="button" class="btn btn-sm" @click="removeRoutineParam(idx)">×</button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Routine Body -->
            <div class="rdp-card" style="flex: 1; display: flex; flex-direction: column">
              <div class="rdp-card-head">
                <strong>过程体 / 函数体实现</strong>
                <button type="button" class="btn btn-sm" @click="applyRoutineStarterTemplate">
                  填入方言模板
                </button>
              </div>
              <textarea v-model="routineDraft.body" class="field mono" rows="6" style="flex: 1; width: 100%" />
            </div>
          </div>

          <div class="rdp-routine-right">
            <!-- Generated Cross-Dialect DDL -->
            <div class="rdp-card">
              <div class="rdp-card-head">
                <strong>跨方言 DDL 预览 ({{ getEngineDisplayName(activeEngineKey) }})</strong>
                <div style="display: flex; gap: 6px">
                  <button type="button" class="btn btn-sm" @click="copyText(generatedRoutineDdl, '已复制 DDL')">
                    复制
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="emit('send-sql-to-editor', generatedRoutineDdl, selectedProfileId, selectedDbName)"
                  >
                    发往编辑器
                  </button>
                  <button type="button" class="btn btn-sm btn-primary" @click="deployRoutine">
                    立即部署
                  </button>
                </div>
              </div>
              <pre class="rdp-code-pre">{{ generatedRoutineDdl }}</pre>
            </div>

            <!-- Test Call Runner -->
            <div class="rdp-card" style="flex: 1; display: flex; flex-direction: column; min-height: 0">
              <div class="rdp-card-head">
                <strong>测试调用验证</strong>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="testCallRunning"
                  @click="runRoutineTestCall"
                >
                  {{ testCallRunning ? '调用中...' : '执行测试调用' }}
                </button>
              </div>
              <code class="rdp-call-preview">{{ generatedTestCallSql }}</code>
              <div v-if="testCallError" class="status-banner-error" style="margin-top: 6px">
                {{ testCallError }}
              </div>
              <div v-if="testCallResult" class="rdp-scroll-table" style="margin-top: 6px">
                <div class="rdp-muted" style="margin-bottom: 4px">
                  返回 {{ testCallResult.rows.length }} 行 · 耗时 {{ testCallResult.durationMs }} ms
                </div>
                <table v-if="testCallResult.columns.length > 0" class="designer-table">
                  <thead>
                    <tr><th v-for="c in testCallResult.columns" :key="c">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in testCallResult.rows.slice(0, 50)" :key="idx">
                      <td v-for="c in testCallResult.columns" :key="c" class="mono">
                        {{ r[c] === null || r[c] === undefined ? 'NULL' : String(r[c]) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 2: SQL PROFILER & A/B ==================== -->
        <div v-else-if="activeTab === 'profiler'" class="rdp-stack">
          <div class="rdp-card">
            <div class="rdp-card-head">
              <strong>SQL 执行阶段火焰图与优化前后 A/B 对比</strong>
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="profilerRunning"
                  @click="runSqlProfiler"
                >
                  {{ profilerRunning ? '剖析中...' : '执行性能剖析' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="!currentProfile"
                  @click="saveCurrentAsBaselineA"
                >
                  锁定为基线 A
                </button>
                <button
                  v-if="baselineA"
                  type="button"
                  class="btn btn-sm"
                  @click="baselineA = null"
                >
                  清除基线 A
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="advisorSql = profilerSql; activeTab = 'index'; runIndexAdvisor()"
                >
                  转去索引顾问 →
                </button>
              </div>
            </div>
            <textarea
              v-model="profilerSql"
              class="field mono"
              rows="4"
              style="width: 100%"
              placeholder="输入只读 SELECT SQL 进行阶段耗时剖析..."
            />
            <div v-if="profilerError" class="status-banner-error" style="margin-top: 8px">
              {{ profilerError }}
            </div>
          </div>

          <!-- A/B Comparison Card -->
          <div v-if="abComparison && baselineA" class="rdp-card rdp-ab-card">
            <div class="rdp-card-head">
              <strong>优化前后 A/B 性能对比（基线 A {{ baselineA.capturedAt }} vs 当前 B）</strong>
              <span
                class="pill"
                :class="abComparison.improved ? 'pill-dev' : 'pill-prod'"
              >
                {{ abComparison.deltaUs <= 0 ? '提速' : '变慢' }}
                {{ formatUsToMs(Math.abs(abComparison.deltaUs)) }}
                ({{ abComparison.deltaPct >= 0 ? '+' : '' }}{{ abComparison.deltaPct.toFixed(1) }}%)
              </span>
            </div>
            <div class="rdp-ab-kpis">
              <div class="rdp-kpi-mini">
                <span class="rdp-muted">基线 A 总耗时</span>
                <strong class="mono">{{ formatUsToMs(abComparison.aTotalUs) }}</strong>
              </div>
              <div class="rdp-kpi-mini">
                <span class="rdp-muted">当前 B 总耗时</span>
                <strong class="mono">{{ formatUsToMs(abComparison.bTotalUs) }}</strong>
              </div>
              <div class="rdp-kpi-mini">
                <span class="rdp-muted">返回行数变化</span>
                <strong class="mono">
                  {{ abComparison.aRows }} → {{ abComparison.bRows }}
                  ({{ abComparison.rowsDelta >= 0 ? '+' : '' }}{{ abComparison.rowsDelta }})
                </strong>
              </div>
            </div>
            <table class="designer-table" style="margin-top: 8px">
              <thead>
                <tr>
                  <th>执行阶段</th>
                  <th>基线 A</th>
                  <th>当前 B</th>
                  <th>耗时变化</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="sd in abComparison.stageDiffs" :key="sd.stage">
                  <td class="mono">{{ sd.stage }}</td>
                  <td class="mono">{{ formatUsToMs(sd.aUs) }}</td>
                  <td class="mono">{{ formatUsToMs(sd.bUs) }}</td>
                  <td class="mono" :style="{ color: sd.diffUs <= 0 ? 'var(--dev)' : 'var(--prod)' }">
                    {{ sd.diffUs <= 0 ? '' : '+' }}{{ formatUsToMs(sd.diffUs) }}
                    ({{ sd.diffPct >= 0 ? '+' : '' }}{{ sd.diffPct.toFixed(1) }}%)
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- Current Profile Flamegraph & Explain -->
          <div v-if="currentProfile" class="rdp-card">
            <div class="rdp-card-head">
              <strong>阶段耗时火焰图 (Flamegraph)</strong>
              <span class="rdp-muted">
                总耗时 <b>{{ formatUsToMs(currentProfile.totalDurationUs) }}</b> · 返回
                <b>{{ currentProfile.rowsReturned }}</b> 行 · {{ currentProfile.summary }}
              </span>
            </div>

            <!-- Stacked Proportional Horizontal Flame Bar -->
            <div class="rdp-flame-strip">
              <div
                v-for="(st, idx) in currentProfile.stages"
                :key="`${st.stage}-${idx}`"
                class="rdp-flame-seg"
                :style="{
                  width: `${Math.max(4, st.pct)}%`,
                  background: stageColor(st.category, idx),
                }"
                :title="`${st.stage}: ${formatUsToMs(st.durationUs)} (${st.pct.toFixed(1)}%)`"
              >
                <span>{{ st.stage }}</span>
              </div>
            </div>

            <!-- Stage Detail Bars -->
            <div class="rdp-stage-list">
              <div v-for="(st, idx) in currentProfile.stages" :key="`${st.stage}-row-${idx}`" class="rdp-stage-row">
                <span class="rdp-stage-name mono">{{ st.stage }}</span>
                <span class="rdp-stage-cat">{{ st.category }}</span>
                <div class="rdp-stage-track">
                  <div
                    class="rdp-stage-fill"
                    :style="{
                      width: `${Math.max(2, Math.min(100, st.pct))}%`,
                      background: stageColor(st.category, idx),
                    }"
                  />
                </div>
                <span class="rdp-stage-val mono">
                  {{ formatUsToMs(st.durationUs) }} ({{ st.pct.toFixed(1) }}%)
                </span>
              </div>
            </div>

            <!-- Explain Rows -->
            <div v-if="currentProfile.explainRows.length > 0" style="margin-top: 12px">
              <div class="rdp-card-head">
                <strong>执行计划明细 ({{ currentProfile.explainRows.length }})</strong>
              </div>
              <div class="rdp-scroll-table">
                <table class="designer-table">
                  <thead>
                    <tr><th v-for="c in explainColumns" :key="c">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(row, rIdx) in currentProfile.explainRows" :key="rIdx">
                      <td v-for="c in explainColumns" :key="c" class="mono">
                        {{ row[c] === null || row[c] === undefined ? '' : String(row[c]) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 3: INDEX ADVISOR ==================== -->
        <div v-else-if="activeTab === 'index'" class="rdp-stack">
          <div class="rdp-card">
            <div class="rdp-card-head">
              <strong>基于基数与最左前缀原则的智能索引顾问</strong>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="advisorRunning"
                @click="runIndexAdvisor"
              >
                {{ advisorRunning ? '分析中...' : '分析 SQL 并推荐索引' }}
              </button>
            </div>
            <textarea
              v-model="advisorSql"
              class="field mono"
              rows="4"
              style="width: 100%"
              placeholder="粘贴慢查询 SQL，自动分析 WHERE / JOIN / GROUP BY / ORDER BY 并推荐最优联合索引及识别冗余索引..."
            />
            <div v-if="advisorError" class="status-banner-error" style="margin-top: 8px">
              {{ advisorError }}
            </div>
          </div>

          <div v-if="advisorResult" class="rdp-stack">
            <div class="rdp-summary-strip">
              <span>{{ advisorResult.summary }}</span>
              <div style="display: flex; gap: 5px; flex-wrap: wrap">
                <span v-for="t in advisorResult.analyzedTables" :key="t" class="pill pill-neutral mono">
                  {{ t }}
                </span>
              </div>
            </div>

            <div v-if="advisorResult.items.length === 0" class="rdp-empty">
              未发现明显缺失或冗余索引，当前查询已具备良好索引覆盖。
            </div>

            <div
              v-for="(item, idx) in advisorResult.items"
              :key="idx"
              class="rdp-advice-card"
              :class="{ redundant: item.kind === 'redundant' }"
            >
              <div class="rdp-advice-head">
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <span v-if="item.kind === 'create'" class="rdp-stars">
                    {{ starsDisplay(item.stars) }}
                  </span>
                  <span v-else class="pill pill-test">冗余索引告警</span>
                  <strong class="mono">{{ item.tableName }}</strong>
                  <span v-for="col in item.columns" :key="col" class="rdp-col-pill mono">
                    {{ col }}
                  </span>
                  <span v-if="item.kind === 'create' && item.estimatedReductionPct > 0" class="pill pill-dev">
                    预估扫描减少 {{ Math.round(item.estimatedReductionPct) }}%
                  </span>
                </div>
                <div style="display: flex; gap: 6px">
                  <button type="button" class="btn btn-sm" @click="copyText(item.ddl, '已复制索引 DDL')">
                    复制 DDL
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="emit('send-sql-to-editor', item.ddl, selectedProfileId, selectedDbName)"
                  >
                    发往编辑器
                  </button>
                  <button
                    v-if="item.kind === 'create'"
                    type="button"
                    class="btn btn-sm btn-primary"
                    @click="runAdviceDdl(item)"
                  >
                    一键执行建索引
                  </button>
                </div>
              </div>
              <div class="rdp-advice-reason">{{ item.reason }}</div>
              <pre class="rdp-code-pre">{{ item.ddl }}</pre>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 1.5: PL STEP DEBUGGER ==================== -->
        <div v-else-if="activeTab === 'debugger'" class="rdp-stack">
          <div class="rdp-card">
            <div class="rdp-card-head">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <strong>PL 存储过程 / 函数交互式断点单步调试器</strong>
                <span class="pill pill-neutral mono">{{ routineDraft.name }}</span>
                <template v-if="debugSession">
                  <span class="pill mono" :class="debugSessionStatusClass">
                    {{ debugSession.status }}
                  </span>
                  <span class="pill pill-neutral mono" :title="`调试会话 ID: ${debugSession.sessionId}`">
                    Session: {{ debugSession.sessionId }}
                  </span>
                  <span class="pill pill-dev mono">
                    步骤 {{ debugSession.currentStepIndex }} / {{ debugSession.totalSteps }}
                  </span>
                  <span class="pill pill-neutral mono">
                    引擎: {{ debugSession.engineMode }}
                  </span>
                  <span v-if="debugSession.dryRunRolledBack" class="pill pill-accent">
                    Dry-Run 事务已安全回滚
                  </span>
                </template>
                <template v-else-if="debugResult">
                  <span class="pill pill-dev">
                    批量回放 · 引擎: {{ debugResult.engineMode }} · {{ debugResult.frames.length }} 步 · {{ debugResult.durationMs }} ms
                  </span>
                  <span v-if="debugResult.dryRunRolledBack" class="pill pill-accent">
                    Dry-Run 事务已安全回滚
                  </span>
                </template>
              </div>
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <label class="commercial-check" title="执行完毕后自动回滚所有测试 DML 写入，保护业务数据">
                  <input v-model="debugDryRunRollback" type="checkbox" />
                  <span>Dry-Run 回滚保护</span>
                </label>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="debugSessionBusy || debugRunning"
                  @click="startInteractiveDebugSession"
                >
                  {{ debugSessionBusy ? '调试中...' : '▶ 启动交互会话' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugSessionBusy || !debugCanStepControl"
                  title="单步跳过 (Step Over)"
                  @click="runInteractiveStepAction('step_over')"
                >
                  Step Over
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugSessionBusy || !debugCanStepControl"
                  title="单步步入 (Step Into)"
                  @click="runInteractiveStepAction('step_into')"
                >
                  Step Into
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugSessionBusy || !debugCanStepControl"
                  title="继续运行至下一个断点 (Continue)"
                  @click="runInteractiveStepAction('continue')"
                >
                  Continue
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugSessionBusy || !debugSession || !debugSessionLiveActive"
                  title="终止调试会话并确认事务回滚状态"
                  @click="stopInteractiveDebugSession"
                >
                  ■ 停止并回滚
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugRunning || debugSessionBusy"
                  title="一次性捕获完整执行帧以供自由时间轴回放"
                  @click="runPlDebugSession"
                >
                  {{ debugRunning ? '捕获帧中...' : '批量跟踪回放' }}
                </button>
                <button
                  v-if="debugResult && !debugSession"
                  type="button"
                  class="btn btn-sm"
                  :disabled="debugResult.frames.length === 0"
                  @click="debugResetCursor"
                >
                  回到首步
                </button>
              </div>
            </div>
            <div v-if="debugError" class="status-banner-error">{{ debugError }}</div>
            <div v-if="debugSession && debugSession.summary" class="rdp-muted" style="margin-top: 4px">
              {{ debugSession.summary }}
            </div>
            <div
              v-if="debugSession && debugSession.warnings.length > 0"
              class="rdp-muted"
              style="margin-top: 4px"
            >
              提示：{{ debugSession.warnings.join(' · ') }}
            </div>
            <div
              v-else-if="debugResult && debugResult.warnings.length > 0"
              class="rdp-muted"
              style="margin-top: 4px"
            >
              提示：{{ debugResult.warnings.join(' · ') }}
            </div>
          </div>

          <div class="rdp-routine-layout">
            <!-- Left: Clickable Breakpoint Gutter & Active Line Highlighter -->
            <div class="rdp-card" style="display: flex; flex-direction: column; min-height: 360px">
              <div class="rdp-card-head">
                <strong>源码断点视图（点击行号槽切换红点断点）</strong>
                <span class="rdp-muted">已设断点：{{ debugBreakpoints.length > 0 ? debugBreakpoints.map((l) => `L${l}`).join(', ') : '无' }}</span>
              </div>
              <div class="rdp-dbg-code-box mono">
                <div
                  v-for="ln in debugCodeLines"
                  :key="`dbgl-${ln.lineNumber}`"
                  class="rdp-dbg-line"
                  :class="{
                    'is-active': debugActiveLineNumber === ln.lineNumber,
                    'is-bp': debugBreakpoints.includes(ln.lineNumber),
                  }"
                  @click="toggleDebugBreakpoint(ln.lineNumber)"
                >
                  <span class="rdp-dbg-bp-dot">{{ debugBreakpoints.includes(ln.lineNumber) ? '●' : '' }}</span>
                  <span class="rdp-dbg-ln">{{ ln.lineNumber }}</span>
                  <span class="rdp-dbg-txt">{{ ln.text || ' ' }}</span>
                </div>
              </div>
              <div v-if="debugSession" class="rdp-dbg-status-bar mono">
                <span>
                  步骤 {{ debugSession.currentStepIndex }}/{{ debugSession.totalSteps }} ·
                  行 L{{ debugSession.currentLineNumber }} · 状态 {{ debugSession.status }} ·
                  {{ debugSession.engineMode }}
                </span>
                <span v-if="debugActiveStatement" class="rdp-dbg-stmt-preview">
                  {{ debugActiveStatement }}
                </span>
              </div>
              <div v-else-if="debugCurrentFrame" class="rdp-dbg-status-bar mono">
                <span>
                  帧 #{{ debugCursorIndex + 1 }}/{{ debugResult?.frames.length ?? 0 }} ·
                  行 L{{ debugCurrentFrame.lineNumber }} · 状态 {{ debugCurrentFrame.status }} ·
                  {{ debugCurrentFrame.elapsedMs }} ms
                </span>
                <span v-if="debugCurrentFrame.outputNote">{{ debugCurrentFrame.outputNote }}</span>
              </div>
              <div v-if="debugHistoryFrames.length > 0" class="rdp-dbg-history-box">
                <div class="rdp-dbg-history-title">
                  已执行轨迹 ({{ debugHistoryFrames.length }} 帧)
                </div>
                <div class="rdp-dbg-history-list mono">
                  <div
                    v-for="hf in debugHistoryFrames.slice(-8)"
                    :key="`hf-${hf.stepIndex}-${hf.lineNumber}`"
                    class="rdp-dbg-history-item"
                  >
                    <span class="rdp-muted">#{{ hf.stepIndex }} L{{ hf.lineNumber }}</span>
                    <span class="rdp-dbg-stmt-preview">{{ hf.statement }}</span>
                    <span class="rdp-muted">{{ hf.status }}</span>
                  </div>
                </div>
              </div>
            </div>

            <!-- Right: Call Stack & Live Variable Watch Table with Inline Set Value -->
            <div class="rdp-routine-right">
              <div class="rdp-card">
                <div class="rdp-card-head">
                  <strong>调用栈 (Call Stack)</strong>
                  <span class="rdp-muted">{{ debugActiveCallStack.length }} 帧</span>
                </div>
                <div v-if="debugActiveCallStack.length === 0" class="rdp-empty">
                  点击上方「启动交互会话」开始逐步追踪过程调用栈
                </div>
                <div v-else class="rdp-dbg-stack-list mono">
                  <div
                    v-for="(sf, sIdx) in debugActiveCallStack"
                    :key="`sf-${sIdx}`"
                    class="rdp-dbg-stack-item"
                    :class="{ top: sIdx === 0 }"
                  >
                    <span>#{{ sIdx }}</span>
                    <span>{{ sf }}</span>
                  </div>
                </div>
              </div>

              <div class="rdp-card" style="flex: 1; display: flex; flex-direction: column">
                <div class="rdp-card-head">
                  <strong>实时变量监视表 (Live Variable Watch)</strong>
                  <span class="rdp-muted">
                    {{ debugWatchVariables.length }} 个变量{{ debugSessionLiveActive ? ' · 支持在线 Set Value' : '' }}
                  </span>
                </div>
                <div class="rdp-scroll-table" style="flex: 1">
                  <table v-if="debugWatchVariables.length > 0" class="designer-table mono">
                    <thead>
                      <tr>
                        <th style="width: 28%">变量 / 参数名</th>
                        <th>当前值 / 实时改写</th>
                        <th style="width: 54px">状态</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr
                        v-for="wv in debugWatchVariables"
                        :key="`wv-${wv.name}`"
                        :class="{ 'rdp-var-changed': wv.changed }"
                      >
                        <td>{{ wv.name }}</td>
                        <td>
                          <div class="rdp-var-edit-cell">
                            <input
                              v-model="debugVarDrafts[wv.name]"
                              type="text"
                              class="field rdp-xs mono rdp-var-input"
                              :placeholder="wv.value"
                              :disabled="!debugSessionLiveActive || debugVarSavingName === wv.name"
                              @keydown.enter.prevent="setDebugVariableValue(wv.name)"
                            />
                            <button
                              type="button"
                              class="btn btn-sm rdp-set-val-btn"
                              :disabled="!debugSessionLiveActive || debugVarSavingName === wv.name"
                              title="在线修改当前会话中的变量值并立即刷新执行上下文"
                              @click="setDebugVariableValue(wv.name)"
                            >
                              {{ debugVarSavingName === wv.name ? '写入中...' : 'Set Value' }}
                            </button>
                          </div>
                        </td>
                        <td>{{ wv.changed ? '变更' : '稳定' }}</td>
                      </tr>
                    </tbody>
                  </table>
                  <div v-else class="rdp-empty">暂无捕获的局部或入参变量</div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 4: OLAP CLUSTER INSPECTOR ==================== -->
        <div v-else class="rdp-stack">
          <div class="rdp-card">
            <div class="rdp-card-head">
              <div style="display: flex; align-items: center; gap: 8px">
                <strong>OLAP 分布式集群与分区监控 (ClickHouse / Doris / StarRocks)</strong>
                <span v-if="olapSnapshot" class="pill pill-neutral">
                  {{ olapSnapshot.engine }}
                </span>
              </div>
              <div style="display: flex; gap: 6px">
                <input
                  v-model="olapSearch"
                  class="field rdp-xs"
                  style="width: 190px"
                  placeholder="筛选节点 / 分区 / 任务..."
                />
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="olapLoading"
                  @click="runOlapInspect"
                >
                  {{ olapLoading ? '采集中...' : '刷新集群快照' }}
                </button>
              </div>
            </div>

            <div v-if="olapError" class="status-banner-error">{{ olapError }}</div>
            <div v-if="olapSnapshot" class="rdp-muted" style="margin-top: 4px">
              {{ olapSnapshot.summary }}
            </div>
          </div>

          <div v-if="olapSnapshot" class="rdp-card" style="flex: 1; display: flex; flex-direction: column; min-height: 0">
            <div class="rdp-olap-tabs">
              <button
                type="button"
                class="commercial-chip"
                :class="{ active: olapSubTab === 'nodes' }"
                @click="olapSubTab = 'nodes'"
              >
                集群节点 FE / BE ({{ olapSnapshot.nodes.length }})
              </button>
              <button
                type="button"
                class="commercial-chip"
                :class="{ active: olapSubTab === 'parts' }"
                @click="olapSubTab = 'parts'"
              >
                分区与数据分片 Parts ({{ olapSnapshot.partitionsOrParts.length }})
              </button>
              <button
                type="button"
                class="commercial-chip"
                :class="{ active: olapSubTab === 'jobs' }"
                @click="olapSubTab = 'jobs'"
              >
                后台合并与异步任务 ({{ olapSnapshot.backgroundJobs.length }})
              </button>
            </div>

            <div class="rdp-scroll-table" style="flex: 1; margin-top: 8px">
              <table v-if="activeOlapRows.length > 0" class="designer-table">
                <thead>
                  <tr><th v-for="c in activeOlapColumns" :key="c">{{ c }}</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(row, idx) in activeOlapRows" :key="idx">
                    <td v-for="c in activeOlapColumns" :key="c" class="mono">
                      {{ row[c] === null || row[c] === undefined ? '' : String(row[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-else class="rdp-empty">当前视图暂无集群记录</div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.rdp-backdrop {
  z-index: 109;
}

.rdp-modal {
  width: min(1200px, 96vw);
  height: min(840px, 92dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.rdp-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 10px;
  flex-wrap: wrap;
}

.rdp-header-left,
.rdp-header-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.rdp-header-left > span:first-child {
  font-weight: 600;
}

.rdp-sm {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
}

.rdp-xs {
  height: 24px;
  padding: 1px 6px;
  font-size: 11.5px;
}

.rdp-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
  background: var(--bg-editor);
}

.rdp-routine-layout {
  display: grid;
  grid-template-columns: minmax(380px, 1.1fr) minmax(340px, 1fr);
  gap: 12px;
  min-height: 100%;
}

.rdp-routine-left,
.rdp-routine-right,
.rdp-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.rdp-card {
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--bg-elevated);
  padding: 10px 12px;
}

.rdp-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 12.5px;
  flex-wrap: wrap;
}

.rdp-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.rdp-inline-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.rdp-code-pre {
  margin: 0;
  padding: 9px 10px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 260px;
  overflow: auto;
}

.rdp-call-preview {
  display: block;
  padding: 7px 9px;
  border-radius: 6px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--accent);
}

.rdp-ab-card {
  border-color: var(--accent);
}

.rdp-ab-kpis {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.rdp-kpi-mini {
  padding: 8px 10px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.rdp-flame-strip {
  display: flex;
  height: 30px;
  border-radius: 7px;
  overflow: hidden;
  gap: 2px;
  margin-bottom: 10px;
}

.rdp-flame-seg {
  display: flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
  font-size: 11px;
  font-weight: 600;
  padding: 0 6px;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.rdp-stage-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.rdp-stage-row {
  display: grid;
  grid-template-columns: 165px 76px minmax(0, 1fr) 135px;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
}

.rdp-stage-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rdp-stage-cat {
  font-size: 10.5px;
  color: var(--text-muted);
}

.rdp-stage-track {
  height: 10px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}

.rdp-stage-fill {
  height: 100%;
  border-radius: 999px;
}

.rdp-stage-val {
  text-align: right;
  font-size: 11px;
}

.rdp-summary-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 11px;
  border-radius: 8px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  flex-wrap: wrap;
}

.rdp-advice-card {
  border: 1px solid var(--border);
  border-left: 3px solid var(--accent);
  border-radius: 9px;
  background: var(--bg-elevated);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.rdp-advice-card.redundant {
  border-left-color: var(--test);
}

.rdp-advice-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.rdp-stars {
  color: #f59e0b;
  font-size: 14px;
  letter-spacing: 1px;
}

.rdp-col-pill {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--bg-control);
  font-size: 11px;
}

.rdp-advice-reason {
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.rdp-olap-tabs {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.rdp-scroll-table {
  max-height: 310px;
  overflow: auto;
}

.rdp-empty {
  padding: 22px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.rdp-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 900px) {
  .rdp-routine-layout {
    grid-template-columns: 1fr;
  }
  .rdp-stage-row {
    grid-template-columns: 120px 60px minmax(0, 1fr) 110px;
  }
}

.rdp-dbg-code-box {
  flex: 1;
  overflow: auto;
  border: 1px solid var(--border-subtle);
  border-radius: 7px;
  background: var(--bg-editor);
  font-size: 12px;
}

.rdp-dbg-line {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 8px;
  cursor: pointer;
  border-bottom: 1px solid transparent;
}

.rdp-dbg-line:hover {
  background: var(--bg-control);
}

.rdp-dbg-line.is-active {
  background: rgba(245, 158, 11, 0.18);
  border-bottom-color: #f59e0b;
}

.rdp-dbg-bp-dot {
  width: 14px;
  color: #ef4444;
  text-align: center;
  flex-shrink: 0;
}

.rdp-dbg-ln {
  width: 30px;
  text-align: right;
  color: var(--text-muted);
  user-select: none;
  flex-shrink: 0;
}

.rdp-dbg-txt {
  white-space: pre;
}

.rdp-dbg-status-bar {
  margin-top: 8px;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11.5px;
  display: flex;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.rdp-dbg-stack-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 11.5px;
}

.rdp-dbg-stack-item {
  display: flex;
  gap: 8px;
  padding: 4px 8px;
  border-radius: 5px;
  background: var(--bg-editor);
}

.rdp-dbg-stack-item.top {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.rdp-var-changed td {
  background: rgba(245, 158, 11, 0.14);
  font-weight: 600;
}

.rdp-pill-paused {
  background: rgba(245, 158, 11, 0.18);
  color: #d97706;
  font-weight: 700;
}

.rdp-pill-running {
  background: rgba(37, 99, 235, 0.16);
  color: #2563eb;
  font-weight: 700;
}

.rdp-pill-completed {
  background: rgba(16, 185, 129, 0.16);
  color: #059669;
  font-weight: 700;
}

.rdp-pill-stopped {
  background: var(--bg-control);
  color: var(--text-secondary);
  font-weight: 600;
}

.rdp-pill-error {
  background: rgba(239, 68, 68, 0.16);
  color: #dc2626;
  font-weight: 700;
}

.rdp-dbg-stmt-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 320px;
}

.rdp-dbg-history-box {
  margin-top: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--border-subtle);
}

.rdp-dbg-history-title {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 4px;
}

.rdp-dbg-history-list {
  display: flex;
  flex-direction: column;
  gap: 3px;
  max-height: 92px;
  overflow-y: auto;
  font-size: 11px;
}

.rdp-dbg-history-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--bg-editor);
}

.rdp-var-edit-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}

.rdp-var-input {
  flex: 1;
  min-width: 90px;
}

.rdp-set-val-btn {
  padding: 2px 8px;
  font-size: 11px;
  flex-shrink: 0;
}
</style>
