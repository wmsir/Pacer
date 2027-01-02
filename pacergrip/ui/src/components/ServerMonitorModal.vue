<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import {
  analyzeLockBlockingTree,
  executeSql,
  getPacerManagedInfo,
  isNativeRuntime,
  pacerKillSession,
  pacerListSessions,
  parsePacerError,
  serverMonitorSnapshot,
  type ConnectionProfile,
  type LockBlockingAnalysisDto,
  type ServerLockWaitDto,
  type ServerMonitorSnapshotDto,
  type ServerVariableDto,
} from '../api/ipc';
import { getEngineDisplayName, isConnectionProfileReadOnly } from '../utils/sqlTools';

type MonitorTab = 'sessions' | 'trends' | 'locks' | 'blocking-tree' | 'variables';

const MAX_TREND_SAMPLES = 60;

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  profile: ConnectionProfile | null;
  busy: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'kill-session', sql: string, label: string, profile: ConnectionProfile): void;
  (e: 'notify', message: string): void;
}>();

const activeTab = ref<MonitorTab>('sessions');
const loading = ref(false);
const errorMsg = ref('');
const snapshotNotice = ref('');
const autoRefresh = ref(false);
const refreshIntervalSec = ref<2 | 5 | 10>(5);
const lastRefreshedAt = ref('');
const filterText = ref('');
const varSearchText = ref('');
const varCategoryFilter = ref('ALL');

const kpis = ref<Array<{ label: string; value: string; hint?: string }>>([]);
const sessionCols = ref<string[]>([]);
const sessionRows = ref<Array<Record<string, unknown>>>([]);
const redisSlowRows = ref<Array<Record<string, unknown>>>([]);
const activeRedisTab = ref<'clients' | 'slowlog'>('clients');

const trendHistory = ref<ServerMonitorSnapshotDto[]>([]);
const latestSnapshot = ref<ServerMonitorSnapshotDto | null>(null);

// Flagship #6: Indented Lock Blocking Tree & Deadlock Replay
const blockingAnalysis = ref<LockBlockingAnalysisDto | null>(null);
const blockingLoading = ref(false);
const blockingError = ref('');

async function loadBlockingTreeAnalysis() {
  const prof = props.profile;
  if (!prof || !isNativeRuntime()) return;
  blockingLoading.value = true;
  blockingError.value = '';
  try {
    blockingAnalysis.value = await analyzeLockBlockingTree(prof.id);
  } catch (err) {
    blockingError.value = `分析锁等待阻塞树与死锁日志失败：${String(err)}`;
  } finally {
    blockingLoading.value = false;
  }
}

let timerHandle: number | null = null;
let refreshInFlight = false;

function stopTimer() {
  if (timerHandle !== null) {
    window.clearTimeout(timerHandle);
    timerHandle = null;
  }
}

function scheduleNextPoll() {
  stopTimer();
  if (!props.visible || !autoRefresh.value) return;
  const ms = Math.max(2000, refreshIntervalSec.value * 1000);
  timerHandle = window.setTimeout(() => {
    timerHandle = null;
    void refreshMonitor(true);
  }, ms);
}

onBeforeUnmount(stopTimer);

function engineKey(): string {
  const p = props.profile;
  if (!p) return 'mysql';
  if (typeof p.dbType === 'string') return p.dbType;
  return Object.values(p.dbType)[0] ?? 'mysql';
}

const managedInfo = computed(() => getPacerManagedInfo(props.profile));

function isReadOnlyProfile(): boolean {
  if (managedInfo.value) return false;
  return isConnectionProfileReadOnly(props.profile);
}

function engineKind(): 'mysql' | 'postgres' | 'redis' | 'sqlite' | 'other' {
  const k = engineKey().toLowerCase();
  if (k.includes('redis')) return 'redis';
  if (k.includes('sqlite')) return 'sqlite';
  if (k.includes('postgres') || k.includes('kingbase') || k.includes('gauss')) return 'postgres';
  if (k.includes('mysql') || k.includes('maria') || k.includes('tidb') || k.includes('oceanbase')) {
    return 'mysql';
  }
  return 'other';
}

async function runCollectSql(
  profileId: string,
  sql: string,
): Promise<{ columns: string[]; rows: Array<Record<string, unknown>> }> {
  let columns: string[] = [];
  const rows: Array<Record<string, unknown>> = [];
  await executeSql(profileId, null, sql, 200, (chunk) => {
    if (columns.length === 0 && chunk.columns.length > 0) {
      columns = chunk.columns;
    }
    rows.push(...chunk.rows);
  });
  return { columns, rows };
}

function formatUptime(secRaw: unknown): string {
  const secs = Number(secRaw);
  if (!Number.isFinite(secs) || secs < 0) return String(secRaw ?? '-');
  const days = Math.floor(secs / 86400);
  const hrs = Math.floor((secs % 86400) / 3600);
  const mins = Math.floor((secs % 3600) / 60);
  if (days > 0) return `${days}d ${hrs}h`;
  if (hrs > 0) return `${hrs}h ${mins}m`;
  return `${mins}m ${Math.floor(secs % 60)}s`;
}

function formatRateBytes(bps: number | null | undefined): string {
  if (bps === null || bps === undefined || !Number.isFinite(bps)) return '-';
  if (bps < 1024) return `${bps.toFixed(0)} B/s`;
  if (bps < 1024 * 1024) return `${(bps / 1024).toFixed(1)} KB/s`;
  return `${(bps / (1024 * 1024)).toFixed(2)} MB/s`;
}

async function collectSnapshotSafely(profileId: string) {
  if (!isNativeRuntime()) return;
  try {
    const snap = await serverMonitorSnapshot(profileId);
    latestSnapshot.value = snap;
    snapshotNotice.value = '';
    const next = [...trendHistory.value, snap];
    trendHistory.value =
      next.length > MAX_TREND_SAMPLES ? next.slice(next.length - MAX_TREND_SAMPLES) : next;
  } catch (err) {
    snapshotNotice.value = `实时指标快照采集提示：${String(err)}`;
  }
}

async function refreshMonitor(silent = false) {
  if (refreshInFlight) return;
  const prof = props.profile;
  if (!prof || !props.visible) return;
  refreshInFlight = true;
  stopTimer();
  if (!silent) loading.value = true;
  errorMsg.value = '';
  try {
    const snapTask = collectSnapshotSafely(prof.id);
    const managed = getPacerManagedInfo(prof);
    if (managed) {
      const sessions = await pacerListSessions(managed.instanceId);
      const runningCnt = sessions.filter((s) => (s.command || '').toLowerCase() !== 'sleep').length;
      const sleepCnt = sessions.length - runningCnt;
      kpis.value = [
        { label: '连接模式', value: 'Pacer 代理托管' },
        { label: '当前连接数', value: String(sessions.length) },
        { label: '活跃执行会话', value: String(runningCnt) },
        { label: 'Sleep 空闲会话', value: String(sleepCnt) },
      ];
      sessionCols.value = ['id', 'user', 'host', 'db', 'command', 'time', 'state', 'info'];
      sessionRows.value = sessions.map((s) => ({
        id: s.id,
        user: s.user ?? '-',
        host: s.host ?? '-',
        db: s.db ?? '-',
        command: s.command ?? '-',
        time: s.time ?? 0,
        state: s.state ?? '-',
        info: s.info ?? '',
      }));
      await snapTask;
      lastRefreshedAt.value = new Date().toLocaleTimeString();
      return;
    }

    const kind = engineKind();
    if (kind === 'mysql') {
      const [statusRes, procRes] = await Promise.all([
        runCollectSql(prof.id, 'SHOW GLOBAL STATUS'),
        runCollectSql(prof.id, 'SHOW FULL PROCESSLIST'),
      ]);
      const statusMap = new Map<string, string>();
      for (const r of statusRes.rows) {
        const k = String(r.Variable_name ?? r.variable_name ?? '');
        const v = String(r.Value ?? r.value ?? '');
        if (k) statusMap.set(k.toLowerCase(), v);
      }
      kpis.value = [
        { label: '当前连接数', value: statusMap.get('threads_connected') ?? String(procRes.rows.length) },
        { label: '活跃执行线程', value: statusMap.get('threads_running') ?? '-' },
        { label: '累计查询次数', value: statusMap.get('questions') ?? statusMap.get('queries') ?? '-' },
        { label: '慢查询数量', value: statusMap.get('slow_queries') ?? '0' },
        { label: '运行时长', value: formatUptime(statusMap.get('uptime')) },
      ];
      sessionCols.value = procRes.columns;
      sessionRows.value = procRes.rows;
    } else if (kind === 'postgres') {
      const actRes = await runCollectSql(
        prof.id,
        `SELECT pid, usename AS user, datname AS database_name, COALESCE(client_addr::text, 'local') AS host, state, COALESCE(wait_event_type, '-') AS wait_type, LEFT(COALESCE(query, ''), 180) AS query FROM pg_stat_activity ORDER BY pid DESC LIMIT 120`,
      );
      const total = actRes.rows.length;
      const activeCnt = actRes.rows.filter((r) => String(r.state) === 'active').length;
      const waitingCnt = actRes.rows.filter((r) => r.wait_type && r.wait_type !== '-').length;
      kpis.value = [
        { label: '总会话数', value: String(total) },
        { label: 'Active 执行中', value: String(activeCnt) },
        { label: '等待事件会话', value: String(waitingCnt) },
        { label: 'Idle 空闲会话', value: String(total - activeCnt) },
      ];
      sessionCols.value = actRes.columns;
      sessionRows.value = actRes.rows;
    } else if (kind === 'redis') {
      const infoRes = await runCollectSql(prof.id, 'INFO');
      const kv = new Map<string, string>();
      for (const r of infoRes.rows) {
        const p = String(r.property ?? '');
        const v = String(r.value ?? '');
        if (p) kv.set(p.toLowerCase(), v);
      }
      const hits = Number(kv.get('keyspace_hits') ?? 0);
      const misses = Number(kv.get('keyspace_misses') ?? 0);
      const ratio = hits + misses > 0 ? `${((hits / (hits + misses)) * 100).toFixed(1)}%` : '-';
      kpis.value = [
        { label: 'Redis 版本', value: kv.get('redis_version') ?? '-' },
        { label: '连接客户端', value: kv.get('connected_clients') ?? '-' },
        { label: '已用内存', value: kv.get('used_memory_human') ?? '-' },
        { label: '瞬时 QPS', value: kv.get('instantaneous_ops_per_sec') ?? '-' },
        { label: '缓存命中率', value: ratio },
        { label: '运行时长', value: formatUptime(kv.get('uptime_in_seconds')) },
      ];
      try {
        const clRes = await runCollectSql(prof.id, 'CLIENT LIST');
        const rawText = String(clRes.rows[0]?.result ?? '');
        const parsedClients = rawText
          .split(/\r?\n/)
          .map((l) => l.trim())
          .filter(Boolean)
          .slice(0, 100)
          .map((line) => {
            const obj: Record<string, string> = {};
            for (const tok of line.split(/\s+/)) {
              const eq = tok.indexOf('=');
              if (eq > 0) obj[tok.slice(0, eq)] = tok.slice(eq + 1);
            }
            return obj;
          });
        sessionCols.value = ['id', 'addr', 'db', 'age', 'idle', 'cmd'];
        sessionRows.value = parsedClients;
      } catch {
        sessionCols.value = [];
        sessionRows.value = [];
      }
      try {
        const slRes = await runCollectSql(prof.id, 'SLOWLOG GET 20');
        redisSlowRows.value = slRes.rows;
      } catch {
        redisSlowRows.value = [];
      }
    } else if (kind === 'sqlite') {
      const [pc, ps, jm, fk] = await Promise.all([
        runCollectSql(prof.id, 'PRAGMA page_count'),
        runCollectSql(prof.id, 'PRAGMA page_size'),
        runCollectSql(prof.id, 'PRAGMA journal_mode'),
        runCollectSql(prof.id, 'PRAGMA foreign_keys'),
      ]);
      const pages = Number(Object.values(pc.rows[0] ?? {})[0] ?? 0);
      const pageSize = Number(Object.values(ps.rows[0] ?? {})[0] ?? 4096);
      kpis.value = [
        { label: '总页数', value: String(pages) },
        { label: '页大小', value: `${pageSize} B` },
        { label: '数据文件估算', value: `${((pages * pageSize) / 1024).toFixed(1)} KB` },
        { label: '日志模式', value: String(Object.values(jm.rows[0] ?? {})[0] ?? '-') },
        { label: '外键约束', value: Number(Object.values(fk.rows[0] ?? {})[0] ?? 0) ? '启用' : '关闭' },
      ];
      sessionCols.value = [];
      sessionRows.value = [];
    } else {
      errorMsg.value = `暂不支持对 ${getEngineDisplayName(engineKey())} 执行自动化服务器监控探测。`;
    }
    await snapTask;
    if (activeTab.value === 'blocking-tree') {
      await loadBlockingTreeAnalysis();
    }
    lastRefreshedAt.value = new Date().toLocaleTimeString();
  } catch (err) {
    errorMsg.value = String(err);
  } finally {
    refreshInFlight = false;
    loading.value = false;
    if (props.visible && autoRefresh.value) {
      scheduleNextPoll();
    }
  }
}

const filteredSessionRows = computed(() => {
  const rows =
    engineKind() === 'redis' && activeRedisTab.value === 'slowlog'
      ? redisSlowRows.value
      : sessionRows.value;
  const q = filterText.value.trim().toLowerCase();
  if (!q) return rows;
  return rows.filter((row) =>
    Object.values(row).some((v) => String(v ?? '').toLowerCase().includes(q)),
  );
});

// ==================== Trend SVG Chart Builders ====================

interface SparkChartSeries {
  id: string;
  title: string;
  unit: string;
  color: string;
  currentText: string;
  peakText: string;
  avgText: string;
  linePath: string;
  areaPath: string;
  lastX: number;
  lastY: number;
  hasData: boolean;
  maxScaleLabel: string;
}

function buildSparkSeries(opts: {
  id: string;
  title: string;
  unit: string;
  color: string;
  values: Array<number | null | undefined>;
  fixedMax?: number;
  decimals?: number;
}): SparkChartSeries {
  const W = 380;
  const H = 96;
  const padX = 8;
  const padY = 10;
  const nums = opts.values.map((v) => (typeof v === 'number' && Number.isFinite(v) ? v : null));
  const valid = nums.filter((v): v is number => v !== null);
  const dec = opts.decimals ?? 1;

  if (valid.length === 0) {
    return {
      id: opts.id,
      title: opts.title,
      unit: opts.unit,
      color: opts.color,
      currentText: '-',
      peakText: '-',
      avgText: '-',
      linePath: '',
      areaPath: '',
      lastX: padX,
      lastY: H - padY,
      hasData: false,
      maxScaleLabel: opts.fixedMax ? `${opts.fixedMax}${opts.unit}` : '-',
    };
  }

  const latest = valid[valid.length - 1];
  const peak = Math.max(...valid);
  const avg = valid.reduce((a, b) => a + b, 0) / valid.length;
  const maxVal = opts.fixedMax ?? Math.max(1, peak * 1.15);
  const count = Math.max(2, nums.length);

  const pts: Array<{ x: number; y: number }> = [];
  nums.forEach((v, idx) => {
    if (v === null) return;
    const x =
      nums.length === 1
        ? W - padX
        : padX + (idx / (count - 1)) * (W - padX * 2);
    const ratio = Math.max(0, Math.min(1, v / maxVal));
    const y = H - padY - ratio * (H - padY * 2);
    pts.push({ x: Number(x.toFixed(1)), y: Number(y.toFixed(1)) });
  });

  const linePath = pts.map((p, i) => `${i === 0 ? 'M' : 'L'} ${p.x} ${p.y}`).join(' ');
  const first = pts[0];
  const last = pts[pts.length - 1];
  const areaPath =
    pts.length > 1
      ? `${linePath} L ${last.x} ${H - padY} L ${first.x} ${H - padY} Z`
      : '';

  const fmt = (n: number) => `${dec === 0 ? Math.round(n) : n.toFixed(dec)}${opts.unit}`;
  return {
    id: opts.id,
    title: opts.title,
    unit: opts.unit,
    color: opts.color,
    currentText: fmt(latest),
    peakText: fmt(peak),
    avgText: fmt(avg),
    linePath,
    areaPath,
    lastX: last.x,
    lastY: last.y,
    hasData: true,
    maxScaleLabel: fmt(maxVal),
  };
}

const trendCharts = computed<SparkChartSeries[]>(() => [
  buildSparkSeries({
    id: 'qps',
    title: 'QPS (每秒查询)',
    unit: '',
    color: 'var(--accent)',
    values: trendHistory.value.map((s) => s.qps),
    decimals: 1,
  }),
  buildSparkSeries({
    id: 'tps',
    title: 'TPS (每秒事务)',
    unit: '',
    color: 'var(--dev)',
    values: trendHistory.value.map((s) => s.tps),
    decimals: 1,
  }),
  buildSparkSeries({
    id: 'connections',
    title: '活跃连接数',
    unit: '',
    color: 'var(--test)',
    values: trendHistory.value.map((s) => s.activeConnections),
    fixedMax:
      latestSnapshot.value && latestSnapshot.value.maxConnections > 0
        ? latestSnapshot.value.maxConnections
        : undefined,
    decimals: 0,
  }),
  buildSparkSeries({
    id: 'buffer-hit',
    title: '缓冲池命中率',
    unit: '%',
    color: '#8b5cf6',
    values: trendHistory.value.map((s) =>
      s.bufferPoolHitRate == null
        ? null
        : s.bufferPoolHitRate <= 1
          ? s.bufferPoolHitRate * 100
          : s.bufferPoolHitRate,
    ),
    fixedMax: 100,
    decimals: 2,
  }),
]);

// ==================== Lock Chains ====================
const lockWaits = computed<ServerLockWaitDto[]>(() => latestSnapshot.value?.locks ?? []);

const rootBlockingIds = computed(() => {
  const blockedSet = new Set(lockWaits.value.map((l) => l.blockedSessionId));
  return new Set(
    lockWaits.value
      .map((l) => l.blockingSessionId)
      .filter((id) => id && !blockedSet.has(id)),
  );
});

// ==================== Server Variables ====================
const serverVariables = computed<ServerVariableDto[]>(() => latestSnapshot.value?.variables ?? []);

const variableCategories = computed(() => {
  const cats = new Set<string>();
  for (const v of serverVariables.value) {
    if (v.category) cats.add(v.category);
  }
  return Array.from(cats).sort();
});

const filteredVariables = computed(() => {
  const q = varSearchText.value.trim().toLowerCase();
  const cat = varCategoryFilter.value;
  return serverVariables.value.filter((v) => {
    if (cat !== 'ALL' && (v.category || '') !== cat) return false;
    if (!q) return true;
    return (
      v.name.toLowerCase().includes(q) ||
      v.value.toLowerCase().includes(q) ||
      (v.category ?? '').toLowerCase().includes(q)
    );
  });
});

async function killSessionById(sessionIdRaw: string | number) {
  const prof = props.profile;
  if (!prof) return;
  const managed = getPacerManagedInfo(prof);
  const idStr = String(sessionIdRaw).trim();
  if (!idStr) return;

  if (managed) {
    const pid = Number(idStr);
    if (!Number.isFinite(pid)) return;
    try {
      await pacerKillSession(managed.instanceId, pid);
      emit('notify', `已通过 Pacer 治理平台安全终止会话 #${pid}`);
      await refreshMonitor(true);
    } catch (err) {
      errorMsg.value = parsePacerError(err).message;
    }
    return;
  }

  const kind = engineKind();
  if (kind === 'mysql') {
    emit('kill-session', `KILL ${idStr};`, `终止 MySQL 会话 #${idStr}`, prof);
  } else if (kind === 'postgres') {
    emit('kill-session', `SELECT pg_terminate_backend(${idStr});`, `终止 PG 进程 #${idStr}`, prof);
  } else {
    emit('notify', `当前引擎 (${getEngineDisplayName(engineKey())}) 暂不支持一键终止会话`);
  }
}

async function handleKillRow(row: Record<string, unknown>) {
  const idVal = row.id ?? row.Id ?? row.pid ?? row.PID;
  if (idVal === undefined || idVal === null) return;
  await killSessionById(String(idVal));
}

async function copyVarText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', label);
  } catch {
    emit('notify', '复制失败，请手动选中复制');
  }
}

watch(
  () => props.profile?.id,
  () => {
    trendHistory.value = [];
    latestSnapshot.value = null;
    blockingAnalysis.value = null;
    blockingError.value = '';
    snapshotNotice.value = '';
    varCategoryFilter.value = 'ALL';
  },
);

watch(activeTab, (tab) => {
  if (tab === 'blocking-tree' && props.visible && props.profile) {
    void loadBlockingTreeAnalysis();
  }
});

watch(
  () => [props.visible, props.profile?.id],
  ([vis]) => {
    if (vis) {
      void refreshMonitor();
    } else {
      stopTimer();
    }
  },
);

watch(
  () => [props.visible, autoRefresh.value, refreshIntervalSec.value],
  ([vis, auto]) => {
    stopTimer();
    if (vis && auto) {
      scheduleNextPoll();
    }
  },
);
</script>

<template>
  <div
    v-if="visible && profile"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div :class="docked ? 'studio-docked-card sm-modal-card' : 'modal-card sm-modal-card'">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>实例性能监控与诊断大盘</span>
          <span class="pill pill-neutral">
            {{ profile.name }} · {{ getEngineDisplayName(engineKey()) }}
          </span>
        </span>
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <label class="sm-auto-toggle">
            <input v-model="autoRefresh" type="checkbox" />
            <span>自动刷新</span>
          </label>
          <select
            v-model.number="refreshIntervalSec"
            class="field sm-interval-select"
            :disabled="!autoRefresh"
            title="自动采样刷新周期"
          >
            <option :value="2">2s</option>
            <option :value="5">5s</option>
            <option :value="10">10s</option>
          </select>
          <button class="btn btn-sm" :disabled="loading" @click="refreshMonitor(false)">
            {{ loading ? '采样中...' : '立即刷新' }}
          </button>
          <button class="icon-btn compact" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Professional 4-Tab Bar -->
      <div class="sm-tabs-bar">
        <div class="sm-tabs-left">
          <button
            type="button"
            class="sm-tab-btn"
            :class="{ active: activeTab === 'sessions' }"
            @click="activeTab = 'sessions'"
          >
            活跃会话与慢查询 ({{ sessionRows.length }})
          </button>
          <button
            type="button"
            class="sm-tab-btn"
            :class="{ active: activeTab === 'trends' }"
            @click="activeTab = 'trends'"
          >
            实时性能趋势 ({{ trendHistory.length }}/{{ MAX_TREND_SAMPLES }})
          </button>
          <button
            type="button"
            class="sm-tab-btn"
            :class="{ active: activeTab === 'locks' }"
            @click="activeTab = 'locks'"
          >
            锁等待与阻塞链
            <span v-if="lockWaits.length > 0" class="sm-alert-badge">{{ lockWaits.length }}</span>
          </button>
          <button
            type="button"
            class="sm-tab-btn"
            :class="{ active: activeTab === 'blocking-tree' }"
            @click="activeTab = 'blocking-tree'"
          >
            锁等待阻塞树与死锁复盘
            <span
              v-if="(blockingAnalysis?.rootBlockerCount ?? 0) > 0 || (blockingAnalysis?.deadlocks?.length ?? 0) > 0"
              class="sm-alert-badge"
            >
              {{ (blockingAnalysis?.rootBlockerCount ?? 0) + (blockingAnalysis?.deadlocks?.length ?? 0) }}
            </span>
          </button>
          <button
            type="button"
            class="sm-tab-btn"
            :class="{ active: activeTab === 'variables' }"
            @click="activeTab = 'variables'"
          >
            服务端参数变量 ({{ serverVariables.length }})
          </button>
        </div>
        <span v-if="lastRefreshedAt" class="sm-muted">最近采样：{{ lastRefreshedAt }}</span>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 10px">
        {{ errorMsg }}
      </div>
      <div v-else-if="snapshotNotice && activeTab !== 'sessions'" class="sm-notice-bar">
        {{ snapshotNotice }}
      </div>

      <!-- TAB 1: SESSIONS (Original capability fully preserved) -->
      <template v-if="activeTab === 'sessions'">
        <div class="monitor-kpi-grid">
          <div v-for="k in kpis" :key="k.label" class="monitor-kpi-card">
            <div class="monitor-kpi-label">{{ k.label }}</div>
            <div class="monitor-kpi-value">{{ k.value }}</div>
          </div>
        </div>

        <div style="display: flex; align-items: center; justify-content: space-between; margin: 10px 0 6px; gap: 8px; flex-wrap: wrap">
          <div style="display: flex; align-items: center; gap: 6px">
            <strong style="font-size: 12px">
              {{
                engineKind() === 'redis'
                  ? 'Redis 运行诊断列表'
                  : engineKind() === 'sqlite'
                    ? 'SQLite 文件参数摘要'
                    : `活跃会话 / 正在执行的 SQL (${filteredSessionRows.length})`
              }}
            </strong>
            <template v-if="engineKind() === 'redis'">
              <button
                class="btn btn-sm"
                :class="{ 'btn-primary': activeRedisTab === 'clients' }"
                @click="activeRedisTab = 'clients'"
              >
                客户端 ({{ sessionRows.length }})
              </button>
              <button
                class="btn btn-sm"
                :class="{ 'btn-primary': activeRedisTab === 'slowlog' }"
                @click="activeRedisTab = 'slowlog'"
              >
                慢查询 ({{ redisSlowRows.length }})
              </button>
            </template>
          </div>
          <input
            v-model="filterText"
            class="field"
            style="width: 220px; padding: 3px 8px"
            placeholder="过滤用户、库名、SQL..."
          />
        </div>

        <div
          v-if="sessionCols.length > 0 || (engineKind() === 'redis' && activeRedisTab === 'slowlog')"
          class="designer-scroll"
          style="max-height: 350px"
        >
          <table class="designer-table">
            <thead>
              <tr>
                <th
                  v-for="col in engineKind() === 'redis' && activeRedisTab === 'slowlog'
                    ? Object.keys(redisSlowRows[0] ?? { value: '' })
                    : sessionCols"
                  :key="col"
                >
                  {{ col }}
                </th>
                <th v-if="managedInfo || engineKind() === 'mysql' || engineKind() === 'postgres'" style="width: 82px; text-align: right">
                  管理
                </th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, rIdx) in filteredSessionRows" :key="rIdx">
                <td
                  v-for="col in engineKind() === 'redis' && activeRedisTab === 'slowlog'
                    ? Object.keys(redisSlowRows[0] ?? { value: '' })
                    : sessionCols"
                  :key="col"
                  style="font-family: var(--font-mono); font-size: 11px; max-width: 260px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap"
                  :title="String(row[col] ?? '')"
                >
                  {{ row[col] ?? '-' }}
                </td>
                <td
                  v-if="managedInfo || engineKind() === 'mysql' || engineKind() === 'postgres'"
                  style="text-align: right"
                >
                  <button
                    class="cell-inline-btn"
                    style="color: var(--prod)"
                    :disabled="busy || isReadOnlyProfile()"
                    :title="isReadOnlyProfile() ? '只读数据源不可终止会话' : '安全检查后终止该连接会话'"
                    @click="handleKillRow(row)"
                  >
                    终止
                  </button>
                </td>
              </tr>
              <tr v-if="filteredSessionRows.length === 0">
                <td :colspan="Math.max(1, sessionCols.length + 1)" style="text-align: center; padding: 18px; color: var(--text-muted)">
                  暂无匹配记录
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- TAB 2: REALTIME PERFORMANCE TRENDS (Rolling 60-Point SVG Line Charts) -->
      <template v-else-if="activeTab === 'trends'">
        <div v-if="latestSnapshot" class="sm-snap-strip">
          <div><span>运行时长</span><strong>{{ formatUptime(latestSnapshot.uptimeSeconds) }}</strong></div>
          <div><span>连接使用率</span><strong>{{ latestSnapshot.activeConnections }} / {{ latestSnapshot.maxConnections || '-' }}</strong></div>
          <div><span>入站吞吐</span><strong>{{ formatRateBytes(latestSnapshot.bytesReceivedPerSec) }}</strong></div>
          <div><span>出站吞吐</span><strong>{{ formatRateBytes(latestSnapshot.bytesSentPerSec) }}</strong></div>
          <div><span>滚动采样点</span><strong>{{ trendHistory.length }} / {{ MAX_TREND_SAMPLES }}</strong></div>
        </div>

        <div class="sm-chart-grid">
          <div v-for="chart in trendCharts" :key="chart.id" class="sm-chart-card">
            <div class="sm-chart-head">
              <div>
                <div class="sm-chart-title">{{ chart.title }}</div>
                <div class="sm-chart-value" :style="{ color: chart.color }">{{ chart.currentText }}</div>
              </div>
              <div class="sm-chart-stats">
                <span>峰值 {{ chart.peakText }}</span>
                <span>均值 {{ chart.avgText }}</span>
              </div>
            </div>

            <svg class="sm-spark-svg" viewBox="0 0 380 96" preserveAspectRatio="none">
              <line x1="8" y1="10" x2="372" y2="10" class="sm-grid-line" />
              <line x1="8" y1="48" x2="372" y2="48" class="sm-grid-line" />
              <line x1="8" y1="86" x2="372" y2="86" class="sm-grid-line" />
              <text x="10" y="19" class="sm-axis-label">{{ chart.maxScaleLabel }}</text>
              <path
                v-if="chart.areaPath"
                :d="chart.areaPath"
                :fill="chart.color"
                fill-opacity="0.14"
              />
              <path
                v-if="chart.linePath"
                :d="chart.linePath"
                fill="none"
                :stroke="chart.color"
                stroke-width="2"
                stroke-linejoin="round"
                stroke-linecap="round"
              />
              <circle
                v-if="chart.hasData"
                :cx="chart.lastX"
                :cy="chart.lastY"
                r="3.2"
                :fill="chart.color"
              />
            </svg>
          </div>
        </div>

        <div class="sm-trend-foot">
          <span>开启顶部「自动刷新 (2s/5s/10s)」即可持续采集滚动 60 个实时性能趋势采样点</span>
          <button type="button" class="btn btn-sm" :disabled="trendHistory.length === 0" @click="trendHistory = []">
            清空曲线历史
          </button>
        </div>
      </template>

      <!-- TAB 3: LOCK WAITS & DEADLOCK BLOCKING CHAINS -->
      <template v-else-if="activeTab === 'locks'">
        <div v-if="lockWaits.length === 0" class="sm-empty-panel">
          当前未检测到活跃锁等待或阻塞链，实例并发事务状态健康。
        </div>

        <div v-else class="sm-locks-list">
          <div v-for="(lk, idx) in lockWaits" :key="`${lk.blockingSessionId}-${lk.blockedSessionId}-${idx}`" class="sm-lock-card">
            <div class="sm-lock-chain-head">
              <div class="sm-chain-flow">
                <span class="sm-node blocker">
                  阻塞源 #{{ lk.blockingSessionId }}
                  <small v-if="lk.blockingUser">({{ lk.blockingUser }})</small>
                  <em v-if="rootBlockingIds.has(lk.blockingSessionId)" class="sm-root-tag">根源</em>
                </span>
                <span class="sm-chain-arrow">
                  ━━ 等待 {{ lk.waitSeconds }}s · {{ lk.lockedObject || '行/表锁' }} ━━▶
                </span>
                <span class="sm-node blocked">
                  被阻塞 #{{ lk.blockedSessionId }}
                  <small v-if="lk.blockedUser">({{ lk.blockedUser }})</small>
                </span>
              </div>
              <button
                type="button"
                class="btn btn-sm sm-kill-btn"
                :disabled="busy || isReadOnlyProfile()"
                :title="isReadOnlyProfile() ? '只读连接禁止终止阻塞会话' : '强杀阻塞源会话释放锁'"
                @click="killSessionById(lk.blockingSessionId)"
              >
                强杀阻塞源 #{{ lk.blockingSessionId }}
              </button>
            </div>

            <div class="sm-lock-sql-grid">
              <div class="sm-sql-box">
                <div class="sm-sql-label">阻塞源 SQL (#{{ lk.blockingSessionId }})</div>
                <pre>{{ lk.blockingQuery || '(未捕获 SQL 或事务空闲持有锁)' }}</pre>
              </div>
              <div class="sm-sql-box">
                <div class="sm-sql-label">等待中 SQL (#{{ lk.blockedSessionId }})</div>
                <pre>{{ lk.blockedQuery || '(等待锁释放)' }}</pre>
              </div>
            </div>
          </div>
        </div>
      </template>

      <!-- TAB 3.5: LOCK BLOCKING TOPOLOGY TREE & DEADLOCK REPLAY -->
      <template v-else-if="activeTab === 'blocking-tree'">
        <div class="sm-var-toolbar" style="justify-content: space-between">
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <span v-if="blockingAnalysis" class="pill pill-neutral">{{ blockingAnalysis.engine }}</span>
            <span v-if="blockingAnalysis" class="pill" :class="blockingAnalysis.rootBlockerCount > 0 ? 'pill-prod' : 'pill-dev'">
              Root Blocker: {{ blockingAnalysis.rootBlockerCount }}
            </span>
            <span v-if="blockingAnalysis" class="pill" :class="blockingAnalysis.totalBlockedCount > 0 ? 'pill-test' : 'pill-neutral'">
              被阻塞会话: {{ blockingAnalysis.totalBlockedCount }}
            </span>
            <span v-if="blockingAnalysis" class="pill" :class="blockingAnalysis.deadlocks.length > 0 ? 'pill-prod' : 'pill-neutral'">
              近期死锁环路: {{ blockingAnalysis.deadlocks.length }}
            </span>
          </div>
          <button type="button" class="btn btn-sm btn-primary" :disabled="blockingLoading" @click="loadBlockingTreeAnalysis">
            {{ blockingLoading ? '正在分析阻塞树...' : '重新扫描锁树与死锁' }}
          </button>
        </div>

        <div v-if="blockingError" class="status-banner-error" style="margin-bottom: 8px">
          {{ blockingError }}
        </div>

        <div v-if="blockingAnalysis" class="sm-blocking-scroll">
          <div v-if="blockingAnalysis.summary" class="sm-notice-bar" style="color: var(--text-primary); background: var(--bg-editor); border: 1px solid var(--border-subtle)">
            {{ blockingAnalysis.summary }}
          </div>

          <!-- Indented Lock Blocking Tree -->
          <div class="sm-block-section-title">锁等待拓扑树（按层级缩进定位源头持锁会话）</div>
          <div v-if="blockingAnalysis.nodes.length === 0" class="sm-empty-panel" style="padding: 20px">
            当前无活跃锁等待阻塞树节点，事务并发畅通。
          </div>
          <div v-else class="sm-tree-list">
            <div
              v-for="(node, idx) in blockingAnalysis.nodes"
              :key="`${node.sessionId}-${idx}`"
              class="sm-tree-node"
              :class="{ 'is-root': node.isRootBlocker }"
              :style="{ marginLeft: `${Math.min(6, Math.max(0, node.depth)) * 22}px` }"
            >
              <div class="sm-tree-node-head">
                <span v-if="node.depth > 0" class="sm-tree-branch mono">└─</span>
                <span v-if="node.isRootBlocker" class="sm-root-blocker-badge">Root Blocker</span>
                <strong class="mono">会话 #{{ node.sessionId }}</strong>
                <span v-if="node.blockingSessionId" class="sm-muted mono">← 被 #{{ node.blockingSessionId }} 阻塞</span>
                <span v-if="node.downstreamBlockedCount > 0" class="pill pill-prod">
                  连带阻塞 {{ node.downstreamBlockedCount }} 个会话
                </span>
                <span v-if="node.waitSeconds > 0" class="pill pill-test">等待 {{ node.waitSeconds }}s</span>
                <span v-if="node.userName || node.dbName" class="sm-muted">
                  {{ node.userName || '-' }}<template v-if="node.dbName"> @ {{ node.dbName }}</template>
                </span>
                <span v-if="node.waitEvent || node.state" class="pill pill-neutral">
                  {{ node.waitEvent || node.state }}
                </span>
                <button
                  v-if="node.isRootBlocker"
                  type="button"
                  class="btn btn-sm sm-kill-btn"
                  style="margin-left: auto"
                  :disabled="busy || isReadOnlyProfile()"
                  @click="killSessionById(node.sessionId)"
                >
                  强杀源头 #{{ node.sessionId }}
                </button>
              </div>
              <pre class="sm-tree-sql">{{ node.sqlPreview || '(事务空闲持有未提交锁)' }}</pre>
            </div>
          </div>

          <!-- Recent Deadlock Cycles Replay -->
          <div class="sm-block-section-title" style="margin-top: 12px">最近死锁事务环路复盘 ({{ blockingAnalysis.deadlocks.length }})</div>
          <div v-if="blockingAnalysis.deadlocks.length === 0" class="sm-empty-panel" style="padding: 18px">
            未在实例最近死锁日志中发现死锁环路记录。
          </div>
          <div v-else class="sm-deadlock-list">
            <div v-for="(cycle, cIdx) in blockingAnalysis.deadlocks" :key="cIdx" class="sm-deadlock-card">
              <div class="sm-deadlock-head">
                <strong>死锁环路 #{{ cIdx + 1 }}</strong>
                <span v-if="cycle.detectedAt" class="sm-muted mono">{{ cycle.detectedAt }}</span>
                <span class="sm-muted">{{ cycle.summary }}</span>
              </div>
              <div class="sm-deadlock-tx-grid">
                <div
                  v-for="(tx, tIdx) in cycle.transactions"
                  :key="`${tx.txId}-${tIdx}`"
                  class="sm-deadlock-tx"
                  :class="{ victim: tx.isVictim }"
                >
                  <div class="sm-deadlock-tx-head">
                    <strong class="mono">事务 {{ tx.txId }}</strong>
                    <span v-if="tx.threadId" class="sm-muted mono">Thread #{{ tx.threadId }}</span>
                    <span v-if="tx.isVictim" class="pill pill-prod">死锁牺牲回滚 (Victim)</span>
                    <span v-else class="pill pill-test">持锁竞争方</span>
                  </div>
                  <div class="sm-muted" style="margin: 4px 0">{{ tx.lockDetail }}</div>
                  <pre class="sm-tree-sql">{{ tx.sqlText || '(无 SQL 文本)' }}</pre>
                </div>
              </div>
            </div>
          </div>
        </div>
        <div v-else-if="!blockingLoading" class="sm-empty-panel">
          点击右上角「重新扫描锁树与死锁」执行实例阻塞拓扑树与近期死锁环路分析。
        </div>
      </template>

      <!-- TAB 4: SERVER VARIABLES / SETTINGS -->
      <template v-else>
        <div class="sm-var-toolbar">
          <input
            v-model="varSearchText"
            class="field"
            style="flex: 1; max-width: 340px"
            placeholder="关键字检索参数名或值（如 max_connections、buffer_pool、timeout）..."
          />
          <select v-if="variableCategories.length > 0" v-model="varCategoryFilter" class="field" style="width: 190px">
            <option value="ALL">全部分类 ({{ serverVariables.length }})</option>
            <option v-for="cat in variableCategories" :key="cat" :value="cat">{{ cat }}</option>
          </select>
          <span class="sm-muted">匹配 {{ filteredVariables.length }} / {{ serverVariables.length }} 项</span>
        </div>

        <div class="designer-scroll" style="max-height: 380px">
          <table class="designer-table">
            <thead>
              <tr>
                <th style="width: 34%">参数名</th>
                <th>当前值</th>
                <th v-if="variableCategories.length > 0" style="width: 160px">分类</th>
                <th style="width: 132px; text-align: right">一键复制</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="v in filteredVariables.slice(0, 400)" :key="v.name">
                <td class="mono">{{ v.name }}</td>
                <td class="mono sm-var-val" :title="v.value">{{ v.value }}</td>
                <td v-if="variableCategories.length > 0" class="sm-muted">{{ v.category || '-' }}</td>
                <td style="text-align: right; white-space: nowrap">
                  <button
                    type="button"
                    class="cell-inline-btn"
                    @click="copyVarText(v.name, `已复制参数名：${v.name}`)"
                  >
                    名
                  </button>
                  <button
                    type="button"
                    class="cell-inline-btn"
                    style="margin-left: 6px"
                    @click="copyVarText(v.value, `已复制参数值：${v.name}`)"
                  >
                    值
                  </button>
                  <button
                    type="button"
                    class="cell-inline-btn"
                    style="margin-left: 6px"
                    @click="copyVarText(`${v.name}=${v.value}`, `已复制 ${v.name}=${v.value}`)"
                  >
                    名=值
                  </button>
                </td>
              </tr>
              <tr v-if="filteredVariables.length === 0">
                <td :colspan="variableCategories.length > 0 ? 4 : 3" style="text-align: center; padding: 20px; color: var(--text-muted)">
                  {{ serverVariables.length === 0 ? '点击「立即刷新」采集服务端参数变量' : '无匹配的参数项' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.sm-modal-card {
  width: min(1020px, 96vw);
  max-height: 91dvh;
  display: flex;
  flex-direction: column;
}

.sm-auto-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  cursor: pointer;
}

.sm-interval-select {
  width: 62px;
  padding: 2px 6px;
  height: 25px;
  font-size: 11.5px;
}

.sm-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--border-subtle);
}

.sm-tabs-left {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.sm-tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  padding: 5px 11px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.sm-tab-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.sm-tab-btn.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
}

.sm-alert-badge {
  padding: 0 5px;
  border-radius: 9px;
  background: var(--prod);
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
}

.sm-notice-bar {
  padding: 7px 10px;
  border-radius: 6px;
  background: var(--test-bg);
  color: var(--test);
  font-size: 11.5px;
  margin-bottom: 10px;
}

.sm-snap-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 8px;
  margin-bottom: 10px;
}

.sm-snap-strip > div {
  padding: 7px 10px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.sm-snap-strip span {
  font-size: 11px;
  color: var(--text-muted);
}

.sm-snap-strip strong {
  font-size: 13.5px;
  font-variant-numeric: tabular-nums;
}

.sm-chart-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.sm-chart-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.sm-chart-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  margin-bottom: 6px;
}

.sm-chart-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.sm-chart-value {
  font-size: 18px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.sm-chart-stats {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
  font-size: 10.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}

.sm-spark-svg {
  width: 100%;
  height: 96px;
  display: block;
}

.sm-grid-line {
  stroke: var(--border-subtle);
  stroke-width: 1;
  stroke-dasharray: 3 3;
}

.sm-axis-label {
  fill: var(--text-muted);
  font-size: 9.5px;
  font-family: var(--font-mono);
}

.sm-trend-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  font-size: 11.5px;
  color: var(--text-muted);
}

.sm-empty-panel {
  padding: 36px 20px;
  text-align: center;
  border: 1px dashed var(--border-control);
  border-radius: 8px;
  color: var(--dev);
  font-size: 12.5px;
  background: var(--bg-editor);
}

.sm-locks-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-height: 410px;
  overflow-y: auto;
}

.sm-lock-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control);
  background: var(--bg-editor);
}

.sm-lock-chain-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.sm-chain-flow {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.sm-node {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 9px;
  border-radius: 6px;
  font-weight: 600;
  font-family: var(--font-mono);
}

.sm-node.blocker {
  background: var(--prod-bg);
  color: var(--prod);
}

.sm-node.blocked {
  background: var(--test-bg);
  color: var(--test);
}

.sm-root-tag {
  font-style: normal;
  font-size: 10px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--prod);
  color: #ffffff;
}

.sm-chain-arrow {
  font-size: 11px;
  color: var(--text-secondary);
  font-family: var(--font-mono);
}

.sm-kill-btn {
  color: var(--prod);
  border-color: var(--prod);
}

.sm-lock-sql-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.sm-sql-box {
  padding: 7px 9px;
  border-radius: 6px;
  background: var(--bg-raised);
  border: 1px solid var(--border-subtle);
}

.sm-sql-label {
  font-size: 10.5px;
  font-weight: 600;
  color: var(--text-muted);
  margin-bottom: 4px;
}

.sm-sql-box pre {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 92px;
  overflow-y: auto;
}

.sm-var-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}

.sm-var-val {
  max-width: 340px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sm-muted {
  font-size: 11px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.sm-blocking-scroll {
  max-height: 430px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sm-block-section-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
}

.sm-tree-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sm-tree-node {
  padding: 8px 10px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
}

.sm-tree-node.is-root {
  border-color: var(--prod);
  background: color-mix(in srgb, var(--prod) 7%, var(--bg-editor));
}

.sm-tree-node-head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
  margin-bottom: 5px;
}

.sm-tree-branch {
  color: var(--accent);
  font-weight: 700;
}

.sm-root-blocker-badge {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--prod);
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
}

.sm-tree-sql {
  margin: 0;
  padding: 5px 8px;
  border-radius: 5px;
  background: var(--bg-raised);
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 76px;
  overflow-y: auto;
}

.sm-deadlock-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sm-deadlock-card {
  padding: 9px 11px;
  border-radius: 8px;
  border: 1px solid var(--border-control);
  background: var(--bg-editor);
}

.sm-deadlock-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  margin-bottom: 7px;
}

.sm-deadlock-tx-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 8px;
}

.sm-deadlock-tx {
  padding: 7px 9px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
}

.sm-deadlock-tx.victim {
  border-color: var(--prod);
}

.sm-deadlock-tx-head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
}

@media (max-width: 780px) {
  .sm-chart-grid,
  .sm-lock-sql-grid {
    grid-template-columns: 1fr;
  }
}
</style>
