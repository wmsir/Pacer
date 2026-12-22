<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  getDirectConfig,
  getLocalDriverBadgeInfo,
  isServerProxiedProfile,
  mcpApplyPreset,
  mcpClearAuditLogs,
  mcpEvaluateSql,
  mcpGetStatus,
  mcpListAuditLogs,
  mcpRegenerateToken,
  mcpSaveConfig,
  mcpStartServer,
  mcpStopServer,
  parsePacerError,
  type ConnectionProfile,
  type McpAllowedOperationsDto,
  type McpAuditEntryDto,
  type McpHighRiskRulesDto,
  type McpPolicyEvalResultDto,
  type McpPolicyPreset,
  type McpServerConfigDto,
  type McpStatusDto,
} from '../api/ipc';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  initialTab?: 'connect' | 'policy' | 'connections' | 'audit';
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'status-changed', status: McpStatusDto): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

type McpTab = 'connect' | 'policy' | 'connections' | 'audit';
type SnippetKind = 'http' | 'sse' | 'stdio';

function createDefaultConfig(): McpServerConfigDto {
  return {
    enabled: false,
    host: '127.0.0.1',
    port: 27431,
    requireAuthToken: true,
    authToken: '',
    policy: {
      preset: 'strict_readonly',
      operations: {
        allowMetadata: true,
        allowSelect: true,
        allowInsert: false,
        allowUpdate: false,
        allowDelete: false,
        allowDdlCreate: false,
        allowDdlAlter: false,
        allowDdlDrop: false,
        allowTruncate: false,
        allowDclAdmin: false,
        allowRedisRead: true,
        allowRedisWrite: false,
      },
      highRiskRules: {
        blockDeleteWithoutWhere: true,
        blockUpdateWithoutWhere: true,
        blockTautologyWhere: true,
        blockTruncate: true,
        blockDropDatabaseOrSchema: true,
        blockDropTable: true,
        blockMultiStatement: true,
        blockProdWrite: true,
        blockReadOnlyConnWrite: true,
        blockUnparseableSql: true,
        blockRedisDangerousCmds: true,
        blockSelectStarWithoutLimit: false,
      },
      maxQueryRows: 200,
      queryTimeoutSec: 15,
      restrictConnections: false,
      allowedConnectionIds: [],
      customBlockedPatterns: [],
    },
  };
}

function cloneConfig(cfg: McpServerConfigDto): McpServerConfigDto {
  return {
    enabled: Boolean(cfg.enabled),
    host: cfg.host || '127.0.0.1',
    port: Number(cfg.port) || 27431,
    requireAuthToken: Boolean(cfg.requireAuthToken),
    authToken: cfg.authToken || '',
    policy: {
      preset: cfg.policy?.preset || 'strict_readonly',
      operations: { ...createDefaultConfig().policy.operations, ...(cfg.policy?.operations ?? {}) },
      highRiskRules: {
        ...createDefaultConfig().policy.highRiskRules,
        ...(cfg.policy?.highRiskRules ?? {}),
      },
      maxQueryRows: Number(cfg.policy?.maxQueryRows) || 200,
      queryTimeoutSec: Number(cfg.policy?.queryTimeoutSec) || 15,
      restrictConnections: Boolean(cfg.policy?.restrictConnections),
      allowedConnectionIds: [...(cfg.policy?.allowedConnectionIds ?? [])],
      customBlockedPatterns: [...(cfg.policy?.customBlockedPatterns ?? [])],
    },
  };
}

const activeTab = ref<McpTab>('connect');
const snippetKind = ref<SnippetKind>('http');

const status = ref<McpStatusDto | null>(null);
const draft = reactive<McpServerConfigDto>(createDefaultConfig());
const loading = ref(false);
const togglingServer = ref(false);
const savingConfig = ref(false);
const applyingPreset = ref<string | null>(null);
const regeneratingToken = ref(false);
const showTokenPlain = ref(false);
const errorMsg = ref('');
const noticeMsg = ref('');

// Custom blocked pattern input
const newBlockedPattern = ref('');

// SQL Policy Sandbox
const sandboxSql = ref('DELETE FROM users');
const sandboxDbType = ref('mysql');
const sandboxEnv = ref('DEV');
const sandboxReadOnly = ref(false);
const evaluatingSandbox = ref(false);
const sandboxResult = ref<McpPolicyEvalResultDto | null>(null);

// Connection Whitelist Search
const connSearch = ref('');

// Audit Logs State
const auditFilter = ref<'ALL' | 'BLOCKED' | 'ALLOWED' | 'ERROR'>('ALL');
const auditLogs = ref<McpAuditEntryDto[]>([]);
const loadingAudit = ref(false);
const clearingAudit = ref(false);
const confirmClearAudit = ref(false);

interface RuleMeta {
  key: keyof McpHighRiskRulesDto;
  title: string;
  desc: string;
  severity: 'CRITICAL' | 'HIGH' | 'MEDIUM';
}

const HIGH_RISK_RULE_ITEMS: RuleMeta[] = [
  {
    key: 'blockDeleteWithoutWhere',
    title: '禁止无 WHERE 条件的 DELETE 全表删除',
    desc: '拦截未带筛选条件的 DELETE 语句，防止整表数据被清空',
    severity: 'CRITICAL',
  },
  {
    key: 'blockUpdateWithoutWhere',
    title: '禁止无 WHERE 条件的 UPDATE 全表修改',
    desc: '拦截未带筛选条件的 UPDATE 语句，防止整表字段被覆盖',
    severity: 'CRITICAL',
  },
  {
    key: 'blockTautologyWhere',
    title: '禁止 1=1 / TRUE 等永真条件绕过',
    desc: '深度语法检测 WHERE 1=1、WHERE TRUE、OR 1=1、col=col 等变相全表改删',
    severity: 'CRITICAL',
  },
  {
    key: 'blockTruncate',
    title: '禁止 TRUNCATE 清空表',
    desc: '拦截高危且通常不可回滚的 TRUNCATE TABLE 操作',
    severity: 'CRITICAL',
  },
  {
    key: 'blockDropDatabaseOrSchema',
    title: '禁止 DROP 库 / Schema',
    desc: '拦截 DROP DATABASE 与 DROP SCHEMA 毁灭性结构删除',
    severity: 'CRITICAL',
  },
  {
    key: 'blockDropTable',
    title: '禁止 DROP 表 / 视图',
    desc: '拦截 DROP TABLE 与 DROP VIEW 删除对象操作',
    severity: 'HIGH',
  },
  {
    key: 'blockMultiStatement',
    title: '禁止多语句拼接执行',
    desc: '拦截通过分号拼接多条语句的复合调用，防止策略绕过',
    severity: 'HIGH',
  },
  {
    key: 'blockProdWrite',
    title: '强制禁止生产环境 (PROD) 写入',
    desc: '即使开启写权限，所有 PROD 生产库依然强制保持严格只读',
    severity: 'CRITICAL',
  },
  {
    key: 'blockReadOnlyConnWrite',
    title: '禁止向只读连接写入',
    desc: '严格遵守连接档案上的「只读模式」标记，拒绝写操作',
    severity: 'HIGH',
  },
  {
    key: 'blockRedisDangerousCmds',
    title: '禁止 Redis 高危命令',
    desc: '拦截 FLUSHALL、FLUSHDB、CONFIG、KEYS、SHUTDOWN、EVAL 等高危命令',
    severity: 'CRITICAL',
  },
  {
    key: 'blockUnparseableSql',
    title: '无法解析的 SQL 默认拦截',
    desc: '语法异常或未知语句按安全默认拒绝，避免畸形语法绕过审核',
    severity: 'HIGH',
  },
  {
    key: 'blockSelectStarWithoutLimit',
    title: '禁止无 LIMIT 的 SELECT *',
    desc: '要求全字段查询显式指定行数上限，避免宽表全量扫描抖动',
    severity: 'MEDIUM',
  },
];

interface OperationGroup {
  title: string;
  items: Array<{ key: keyof McpAllowedOperationsDto; label: string; hint: string; danger?: boolean }>;
}

const OPERATION_GROUPS: OperationGroup[] = [
  {
    title: '元数据与只读查询',
    items: [
      { key: 'allowMetadata', label: '元数据浏览', hint: '列出库、表、字段、索引与建表结构' },
      { key: 'allowSelect', label: '只读查询 (SELECT / EXPLAIN)', hint: '执行只读查询与执行计划分析' },
    ],
  },
  {
    title: '数据写入 (DML)',
    items: [
      { key: 'allowInsert', label: 'INSERT 插入数据', hint: '向数据表写入新记录' },
      { key: 'allowUpdate', label: 'UPDATE 更新数据', hint: '配合高危防线要求显式安全 WHERE 条件' },
      { key: 'allowDelete', label: 'DELETE 删除数据', hint: '配合高危防线拦截无 WHERE 与永真条件', danger: true },
    ],
  },
  {
    title: '结构与权限管理 (DDL / DCL)',
    items: [
      { key: 'allowDdlCreate', label: 'CREATE 创建对象', hint: '建表、建视图与建索引' },
      { key: 'allowDdlAlter', label: 'ALTER 修改结构', hint: '修改表字段与索引定义' },
      { key: 'allowDdlDrop', label: 'DROP 删除对象', hint: '删除库、表或视图（仍受高危防线约束）', danger: true },
      { key: 'allowTruncate', label: 'TRUNCATE 清空表', hint: '整表截断清空（高危）', danger: true },
      { key: 'allowDclAdmin', label: 'DCL / 管理权限', hint: 'GRANT / REVOKE / 全局管理语句', danger: true },
    ],
  },
  {
    title: 'Redis 键值命令',
    items: [
      { key: 'allowRedisRead', label: 'Redis 只读命令', hint: 'GET / HGETALL / LRANGE / SCAN / TTL 等' },
      { key: 'allowRedisWrite', label: 'Redis 写入命令', hint: 'SET / HSET / DEL / EXPIRE 等（受高危命令黑名单约束）' },
    ],
  },
];

const SANDBOX_SAMPLES = [
  { label: 'DELETE FROM users', sql: 'DELETE FROM users', dbType: 'mysql' },
  { label: 'DELETE ... WHERE 1=1', sql: 'DELETE FROM users WHERE 1=1', dbType: 'mysql' },
  { label: 'UPDATE orders SET status=0', sql: 'UPDATE orders SET status = 0', dbType: 'mysql' },
  { label: 'TRUNCATE TABLE logs', sql: 'TRUNCATE TABLE logs', dbType: 'mysql' },
  { label: 'SELECT * LIMIT 20', sql: 'SELECT * FROM users LIMIT 20', dbType: 'mysql' },
  { label: 'DELETE WHERE id = 1001', sql: 'DELETE FROM users WHERE id = 1001', dbType: 'mysql' },
  { label: 'Redis FLUSHALL', sql: 'FLUSHALL', dbType: 'redis' },
];

function applyConfigToDraft(cfg: McpServerConfigDto) {
  const cloned = cloneConfig(cfg);
  draft.enabled = cloned.enabled;
  draft.host = cloned.host;
  draft.port = cloned.port;
  draft.requireAuthToken = cloned.requireAuthToken;
  draft.authToken = cloned.authToken;
  draft.policy = cloned.policy;
}

const isConfigDirty = computed(() => {
  if (!status.value) return false;
  return JSON.stringify(cloneConfig(draft)) !== JSON.stringify(cloneConfig(status.value.config));
});

const maskedToken = computed(() => {
  const tok = draft.authToken || '';
  if (!tok) return '（启动或保存后自动生成）';
  if (showTokenPlain.value) return tok;
  if (tok.length <= 12) return '••••••••••••';
  return `${tok.slice(0, 6)}••••••••••••••••${tok.slice(-4)}`;
});

const activeSnippetEndpoint = computed(() => {
  const sn = status.value?.snippets;
  if (!sn) return '';
  if (snippetKind.value === 'http') return sn.streamableHttpUrl;
  if (snippetKind.value === 'sse') return sn.sseUrl;
  return `${sn.executablePath} --mcp-stdio`;
});

const activeSnippetJson = computed(() => {
  const sn = status.value?.snippets;
  if (!sn) return '';
  if (snippetKind.value === 'http') return sn.streamableHttpJson;
  if (snippetKind.value === 'sse') return sn.sseJson;
  return sn.stdioJson;
});

const filteredConnections = computed(() => {
  const q = connSearch.value.trim().toLowerCase();
  if (!q) return props.connections;
  return props.connections.filter((c) => {
    const dbType = engineShort(c.dbType).toLowerCase();
    const host = (c.fingerprint?.host ?? '').toLowerCase();
    const db = (c.fingerprint?.database ?? '').toLowerCase();
    return (
      c.name.toLowerCase().includes(q) ||
      dbType.includes(q) ||
      host.includes(q) ||
      db.includes(q) ||
      c.env.toLowerCase().includes(q)
    );
  });
});

const enabledHighRiskCount = computed(() => {
  const r = draft.policy.highRiskRules;
  return Object.values(r).filter(Boolean).length;
});

function engineShort(dbType: string | Record<string, string>): string {
  const raw = typeof dbType === 'string' ? dbType : (Object.values(dbType)[0] ?? 'DB');
  const norm = raw.toLowerCase();
  if (norm.includes('tidb')) return 'TiDB';
  if (norm.includes('sqlite')) return 'SQLite';
  if (norm.includes('redis')) return 'Redis';
  if (norm.includes('postgres')) return 'PostgreSQL';
  if (norm.includes('mysql')) return 'MySQL';
  if (norm.includes('maria')) return 'MariaDB';
  if (norm.includes('clickhouse')) return 'ClickHouse';
  if (norm.includes('mongo')) return 'MongoDB';
  if (norm.includes('oracle')) return 'Oracle';
  if (norm.includes('dameng') || norm === 'dm') return '达梦 DM8';
  if (norm.includes('kingbase')) return '人大金仓';
  if (norm.includes('gauss')) return 'openGauss';
  if (norm.includes('oceanbase')) return 'OceanBase';
  if (norm.includes('sqlserver')) return 'SQL Server';
  return raw;
}

function connectionChannelLabel(profile: ConnectionProfile): { text: string; tone: string } {
  if (isServerProxiedProfile(profile)) {
    return { text: '服务端代理', tone: 'accent' };
  }
  const localBadge = getLocalDriverBadgeInfo(profile);
  if (localBadge) {
    return {
      text: localBadge.label,
      tone: localBadge.mode === 'jdbc' ? 'dev' : 'test',
    };
  }
  return { text: '本地直连', tone: 'neutral' };
}

function isConnectionReadOnly(profile: ConnectionProfile): boolean {
  return Boolean(getDirectConfig(profile).readOnly);
}

function markCustomPolicy() {
  draft.policy.preset = 'custom';
}

function buildSanitizedConfigPayload(): McpServerConfigDto {
  const cloned = cloneConfig(draft);
  cloned.host = '127.0.0.1';
  cloned.port = Math.max(1024, Math.min(65535, Math.trunc(Number(cloned.port) || 27431)));
  cloned.policy.maxQueryRows = Math.max(
    10,
    Math.min(5000, Math.trunc(Number(cloned.policy.maxQueryRows) || 200)),
  );
  cloned.policy.queryTimeoutSec = Math.max(
    3,
    Math.min(120, Math.trunc(Number(cloned.policy.queryTimeoutSec) || 15)),
  );
  cloned.policy.customBlockedPatterns = cloned.policy.customBlockedPatterns
    .map((p) => p.trim())
    .filter(Boolean);
  return cloned;
}

async function refreshStatus(silent = false) {
  loading.value = true;
  if (!silent) errorMsg.value = '';
  try {
    const st = await mcpGetStatus();
    status.value = st;
    applyConfigToDraft(st.config);
    emit('status-changed', st);
  } catch (err) {
    if (!silent) errorMsg.value = parsePacerError(err).message;
  } finally {
    loading.value = false;
  }
}

async function handleToggleServer() {
  togglingServer.value = true;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    if (status.value?.running) {
      const next = await mcpStopServer();
      status.value = next;
      applyConfigToDraft(next.config);
      emit('status-changed', next);
      noticeMsg.value = 'AI MCP 本地服务已安全停止';
      emit('notify', 'AI MCP 本地服务已停止', 'info');
    } else {
      if (isConfigDirty.value) {
        const saved = await mcpSaveConfig(buildSanitizedConfigPayload());
        status.value = saved;
        applyConfigToDraft(saved.config);
      }
      const next = await mcpStartServer();
      status.value = next;
      applyConfigToDraft(next.config);
      emit('status-changed', next);
      const addr = next.boundAddress || `${next.config.host}:${next.config.port}`;
      const msg = `AI MCP 服务已启动，监听于 ${addr}`;
      noticeMsg.value = msg;
      emit('notify', msg, 'info');
    }
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    togglingServer.value = false;
  }
}

async function handleSaveConfig() {
  savingConfig.value = true;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const payload = buildSanitizedConfigPayload();
    const next = await mcpSaveConfig(payload);
    status.value = next;
    applyConfigToDraft(next.config);
    emit('status-changed', next);
    const msg = 'MCP 服务配置与安全策略已保存并即时生效';
    noticeMsg.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    savingConfig.value = false;
  }
}

function handleDiscardDraft() {
  if (!status.value) return;
  applyConfigToDraft(status.value.config);
  noticeMsg.value = '';
  errorMsg.value = '';
}

async function handleSelectPreset(preset: McpPolicyPreset) {
  if (preset === 'custom') {
    draft.policy.preset = 'custom';
    return;
  }
  applyingPreset.value = preset;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const next = await mcpApplyPreset(preset);
    status.value = next;
    applyConfigToDraft(next.config);
    emit('status-changed', next);
    const label = preset === 'strict_readonly' ? '严格只读（默认推荐）' : '研发受控写（非生产带条件写）';
    const msg = `已切换并立即生效安全策略预设：「${label}」`;
    noticeMsg.value = msg;
    emit('notify', msg, 'info');
    if (sandboxSql.value.trim()) {
      void handleEvaluateSandbox();
    }
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    applyingPreset.value = null;
  }
}

async function handleRegenerateToken() {
  regeneratingToken.value = true;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const next = await mcpRegenerateToken();
    status.value = next;
    applyConfigToDraft(next.config);
    emit('status-changed', next);
    const msg = '已重新生成访问令牌，请更新已接入 AI 客户端的配置片段';
    noticeMsg.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    regeneratingToken.value = false;
  }
}

function handleAddBlockedPattern() {
  const raw = newBlockedPattern.value.trim();
  if (!raw) return;
  const parts = raw
    .split(/[\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  let added = false;
  for (const p of parts) {
    if (!draft.policy.customBlockedPatterns.some((ex) => ex.toLowerCase() === p.toLowerCase())) {
      draft.policy.customBlockedPatterns.push(p);
      added = true;
    }
  }
  newBlockedPattern.value = '';
  if (added) {
    markCustomPolicy();
  }
}

function handleRemoveBlockedPattern(index: number) {
  draft.policy.customBlockedPatterns.splice(index, 1);
  markCustomPolicy();
}

async function handleEvaluateSandbox() {
  const sql = sandboxSql.value.trim();
  if (!sql) {
    sandboxResult.value = null;
    return;
  }
  evaluatingSandbox.value = true;
  errorMsg.value = '';
  try {
    const sanitized = buildSanitizedConfigPayload();
    sandboxResult.value = await mcpEvaluateSql({
      sql,
      dbType: sandboxDbType.value,
      env: sandboxEnv.value,
      readOnly: sandboxReadOnly.value,
      policy: sanitized.policy,
    });
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    evaluatingSandbox.value = false;
  }
}

function handlePickSandboxSample(sample: { sql: string; dbType: string }) {
  sandboxSql.value = sample.sql;
  if (sample.dbType === 'redis') {
    sandboxDbType.value = 'redis';
  } else if (sandboxDbType.value === 'redis') {
    sandboxDbType.value = 'mysql';
  }
  void handleEvaluateSandbox();
}

function isConnectionAllowed(id: string): boolean {
  return draft.policy.allowedConnectionIds.includes(id);
}

function toggleConnectionAllowed(id: string) {
  if (!draft.policy.restrictConnections) {
    // Switching from implicit "allow all" by unchecking one connection should keep all others checked.
    draft.policy.restrictConnections = true;
    draft.policy.allowedConnectionIds = props.connections
      .map((c) => c.id)
      .filter((cid) => cid !== id);
    return;
  }
  const idx = draft.policy.allowedConnectionIds.indexOf(id);
  if (idx >= 0) {
    draft.policy.allowedConnectionIds.splice(idx, 1);
  } else {
    draft.policy.allowedConnectionIds.push(id);
  }
}

function selectAllConnections() {
  draft.policy.restrictConnections = true;
  draft.policy.allowedConnectionIds = props.connections.map((c) => c.id);
}

function selectNonProdConnections() {
  draft.policy.restrictConnections = true;
  draft.policy.allowedConnectionIds = props.connections
    .filter((c) => c.env !== 'PROD')
    .map((c) => c.id);
}

function clearAllowedConnections() {
  draft.policy.restrictConnections = true;
  draft.policy.allowedConnectionIds = [];
}

async function loadAuditLogs() {
  loadingAudit.value = true;
  try {
    auditLogs.value = await mcpListAuditLogs({
      limit: 200,
      decision: auditFilter.value === 'ALL' ? null : auditFilter.value,
    });
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    loadingAudit.value = false;
  }
}

async function handleClearAuditLogs() {
  clearingAudit.value = true;
  errorMsg.value = '';
  try {
    const removed = await mcpClearAuditLogs();
    auditLogs.value = [];
    confirmClearAudit.value = false;
    emit('notify', `已清空 ${removed} 条 AI MCP 调用审计记录`, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    clearingAudit.value = false;
  }
}

async function copyToClipboard(text: string, label: string) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', `已复制${label}`, 'info');
  } catch {
    emit('notify', '复制失败，请检查系统剪贴板权限', 'warn');
  }
}

function decisionMeta(decision: string): { label: string; cls: string } {
  const d = (decision || '').toUpperCase();
  if (d === 'ALLOWED') return { label: '已放行', cls: 'mcp-pill-ok' };
  if (d === 'BLOCKED') return { label: '已拦截', cls: 'mcp-pill-danger' };
  return { label: '异常', cls: 'mcp-pill-warn' };
}

function severityLabel(sev: string): string {
  const s = (sev || '').toUpperCase();
  if (s === 'CRITICAL') return '严重高危';
  if (s === 'HIGH') return '高危';
  return '提醒';
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) {
      confirmClearAudit.value = false;
      return;
    }
    errorMsg.value = '';
    noticeMsg.value = '';
    confirmClearAudit.value = false;
    activeTab.value = props.initialTab ?? 'connect';
    await refreshStatus(false);
    if (activeTab.value === 'audit') {
      await loadAuditLogs();
    }
  },
  { immediate: true },
);

watch(activeTab, (tab) => {
  if (tab === 'audit' && props.visible) {
    void loadAuditLogs();
  }
});

watch(auditFilter, () => {
  if (activeTab.value === 'audit' && props.visible) {
    void loadAuditLogs();
  }
});
</script>

<template>
  <div v-if="visible" class="modal-backdrop mcp-backdrop" @click.self="emit('close')">
    <div class="modal-card mcp-modal">
      <div class="modal-header">
        <div class="mcp-header-title">
          <span>AI 大模型 MCP 模式与安全策略中心</span>
          <span v-if="status" class="pill pill-neutral">
            {{ status.toolCount }} 个标准工具
          </span>
          <span class="pill" :class="status?.running ? 'pill-dev' : 'pill-neutral'">
            {{ status?.running ? '运行中' : '已停止' }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <div class="modal-body mcp-body">
        <!-- Top Live Status Bar -->
        <div class="mcp-status-bar">
          <div class="mcp-status-left">
            <span class="mcp-dot" :class="status?.running ? 'online' : 'offline'" />
            <div class="mcp-status-meta">
              <div class="mcp-status-title-row">
                <strong>{{ status?.running ? 'AI MCP 服务 · 运行中' : 'AI MCP 服务 · 已停止' }}</strong>
                <code class="mcp-mono-chip">
                  {{ status?.boundAddress || `${draft.host}:${draft.port}` }}
                </code>
                <span v-if="status?.running && status.activeSseSessions > 0" class="mcp-tag">
                  SSE 会话 {{ status.activeSseSessions }}
                </span>
              </div>
              <div class="mcp-kpi-line">
                <span>总调用 <strong>{{ status?.totalRequests ?? 0 }}</strong></span>
                <span class="mcp-kpi-sep">·</span>
                <span>已放行 <strong class="tone-ok">{{ status?.allowedRequests ?? 0 }}</strong></span>
                <span class="mcp-kpi-sep">·</span>
                <span>
                  已拦截
                  <strong :class="(status?.blockedRequests ?? 0) > 0 ? 'tone-danger' : ''">
                    {{ status?.blockedRequests ?? 0 }}
                  </strong>
                </span>
                <template v-if="status?.startedAt && status.running">
                  <span class="mcp-kpi-sep">·</span>
                  <span>启动于 {{ status.startedAt }}</span>
                </template>
              </div>
            </div>
          </div>

          <div class="mcp-status-actions">
            <button
              type="button"
              class="btn btn-sm"
              :disabled="loading"
              @click="refreshStatus(false)"
            >
              {{ loading ? '刷新中...' : '刷新状态' }}
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="status?.running ? 'btn-danger' : 'btn-primary'"
              :disabled="togglingServer || loading"
              @click="handleToggleServer"
            >
              {{
                togglingServer
                  ? status?.running
                    ? '正在停止...'
                    : '正在启动...'
                  : status?.running
                    ? '停止服务'
                    : '启动服务'
              }}
            </button>
          </div>
        </div>

        <div v-if="status?.lastError" class="mcp-banner tone-error">
          服务最近异常：{{ status.lastError }}
        </div>
        <div v-if="errorMsg" class="mcp-banner tone-error">{{ errorMsg }}</div>
        <div v-if="noticeMsg" class="mcp-banner tone-info">{{ noticeMsg }}</div>

        <!-- Unsaved Changes Bar -->
        <div v-if="isConfigDirty" class="mcp-dirty-bar">
          <span>当前策略或服务配置有未保存修改，保存后将立即应用到 AI MCP 服务。</span>
          <div class="mcp-dirty-actions">
            <button type="button" class="btn btn-sm" :disabled="savingConfig" @click="handleDiscardDraft">
              放弃改动
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="savingConfig"
              @click="handleSaveConfig"
            >
              {{ savingConfig ? '正在保存...' : '保存策略即时生效' }}
            </button>
          </div>
        </div>

        <!-- 4 Clean Segmented Tabs -->
        <div class="apple-segmented mcp-tabs">
          <button
            type="button"
            class="apple-seg-btn"
            :class="{ active: activeTab === 'connect' }"
            @click="activeTab = 'connect'"
          >
            服务与接入
          </button>
          <button
            type="button"
            class="apple-seg-btn"
            :class="{ active: activeTab === 'policy' }"
            @click="activeTab = 'policy'"
          >
            操作与安全策略
            <span class="mcp-tab-sub">防线 {{ enabledHighRiskCount }}/{{ HIGH_RISK_RULE_ITEMS.length }}</span>
          </button>
          <button
            type="button"
            class="apple-seg-btn"
            :class="{ active: activeTab === 'connections' }"
            @click="activeTab = 'connections'"
          >
            授权连接范围
            <span class="mcp-tab-sub">
              {{
                draft.policy.restrictConnections
                  ? `白名单 ${draft.policy.allowedConnectionIds.length}`
                  : '全部'
              }}
            </span>
          </button>
          <button
            type="button"
            class="apple-seg-btn"
            :class="{ active: activeTab === 'audit' }"
            @click="activeTab = 'audit'"
          >
            AI 调用审计
            <span
              v-if="(status?.blockedRequests ?? 0) > 0"
              class="mcp-tab-sub tone-danger"
            >
              拦截 {{ status?.blockedRequests }}
            </span>
          </button>
        </div>

        <!-- ==================== Tab 1: Service & Client Connection ==================== -->
        <div v-if="activeTab === 'connect'" class="mcp-tab-pane">
          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>本地服务与访问鉴权</strong>
                <span class="mcp-muted">仅监听本机回环地址 127.0.0.1，防止数据库能力暴露到外部网络</span>
              </div>
              <button
                type="button"
                class="btn btn-sm"
                :class="{ 'btn-primary': isConfigDirty }"
                :disabled="savingConfig"
                @click="handleSaveConfig"
              >
                {{ savingConfig ? '保存中...' : '保存服务配置' }}
              </button>
            </div>

            <div class="mcp-form-rows">
              <label class="mcp-check-row">
                <input v-model="draft.enabled" type="checkbox" />
                <span>启动应用时自动开启 AI MCP 本地服务</span>
              </label>

              <div class="mcp-inline-row">
                <label class="mcp-field-label">监听地址与端口</label>
                <div class="mcp-port-group">
                  <code class="mcp-mono-chip">127.0.0.1</code>
                  <span>:</span>
                  <input
                    v-model.number="draft.port"
                    type="number"
                    min="1024"
                    max="65535"
                    class="field mcp-port-input"
                  />
                  <span class="mcp-muted">（仅绑定本机回环，范围 1024 ~ 65535）</span>
                </div>
              </div>

              <label class="mcp-check-row">
                <input v-model="draft.requireAuthToken" type="checkbox" />
                <span>启用访问令牌鉴权（推荐 · 校验 Bearer Token 防止本机未授权进程调用）</span>
              </label>

              <div class="mcp-inline-row">
                <label class="mcp-field-label">访问令牌</label>
                <div class="mcp-token-row">
                  <code class="mcp-token-box">{{ maskedToken }}</code>
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="!draft.authToken"
                    @click="showTokenPlain = !showTokenPlain"
                  >
                    {{ showTokenPlain ? '隐藏' : '显示' }}
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="!draft.authToken"
                    @click="copyToClipboard(draft.authToken, '访问令牌')"
                  >
                    复制令牌
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="regeneratingToken"
                    @click="handleRegenerateToken"
                  >
                    {{ regeneratingToken ? '生成中...' : '重新生成' }}
                  </button>
                </div>
              </div>
            </div>
          </div>

          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>AI 客户端接入配置（一键复制）</strong>
                <span class="mcp-muted">
                  兼容支持标准 MCP 协议的主流 AI 助手与代码编辑器，粘贴下方配置即可接入
                </span>
              </div>
              <div class="seg-group">
                <button
                  type="button"
                  class="seg-btn"
                  :class="{ active: snippetKind === 'http' }"
                  @click="snippetKind = 'http'"
                >
                  Streamable HTTP (/mcp)
                </button>
                <button
                  type="button"
                  class="seg-btn"
                  :class="{ active: snippetKind === 'sse' }"
                  @click="snippetKind = 'sse'"
                >
                  SSE 兼容 (/sse)
                </button>
                <button
                  type="button"
                  class="seg-btn"
                  :class="{ active: snippetKind === 'stdio' }"
                  @click="snippetKind = 'stdio'"
                >
                  Stdio 命令行 (--mcp-stdio)
                </button>
              </div>
            </div>

            <div class="mcp-endpoint-bar">
              <span class="mcp-muted">
                {{ snippetKind === 'stdio' ? '启动命令：' : '接入端点：' }}
              </span>
              <code class="mcp-endpoint-code">{{ activeSnippetEndpoint || '正在生成...' }}</code>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!activeSnippetEndpoint"
                @click="copyToClipboard(activeSnippetEndpoint, snippetKind === 'stdio' ? '启动命令' : '接入地址')"
              >
                复制
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="!activeSnippetJson"
                @click="copyToClipboard(activeSnippetJson, ' MCP JSON 配置')"
              >
                一键复制 JSON 配置
              </button>
            </div>

            <div v-if="isConfigDirty" class="mcp-muted" style="font-size: 11px">
              提示：修改端口或鉴权开关后，请先点击「保存服务配置」刷新下方接入配置。
            </div>

            <pre class="mcp-code-pre">{{ activeSnippetJson || '// 请先加载 MCP 服务状态' }}</pre>
          </div>
        </div>

        <!-- ==================== Tab 2: Operations, High-Risk Rules & Sandbox ==================== -->
        <div v-else-if="activeTab === 'policy'" class="mcp-tab-pane">
          <!-- 3 Preset Cards -->
          <div class="mcp-preset-grid">
            <button
              type="button"
              class="mcp-preset-card"
              :class="{ active: draft.policy.preset === 'strict_readonly' }"
              :disabled="applyingPreset !== null"
              @click="handleSelectPreset('strict_readonly')"
            >
              <div class="mcp-preset-top">
                <strong>严格只读</strong>
                <span class="mcp-pill mcp-pill-ok">默认推荐</span>
              </div>
              <p>仅允许元数据浏览、只读 SELECT 查询与 Redis 只读，拦截全部写操作与高危语句。</p>
            </button>

            <button
              type="button"
              class="mcp-preset-card"
              :class="{ active: draft.policy.preset === 'dev_safe_write' }"
              :disabled="applyingPreset !== null"
              @click="handleSelectPreset('dev_safe_write')"
            >
              <div class="mcp-preset-top">
                <strong>研发受控写</strong>
                <span class="mcp-pill mcp-pill-warn">非生产带条件写</span>
              </div>
              <p>允许非生产库带安全 WHERE 条件的 INSERT / UPDATE / DELETE，强拦截无 WHERE、永真条件与生产写。</p>
            </button>

            <button
              type="button"
              class="mcp-preset-card"
              :class="{ active: draft.policy.preset === 'custom' }"
              @click="handleSelectPreset('custom')"
            >
              <div class="mcp-preset-top">
                <strong>自定义策略</strong>
                <span class="mcp-pill mcp-pill-accent">精细管控</span>
              </div>
              <p>按下方勾选的操作权限、高危防线、查询限额与自定义黑名单精细控制 AI 能力边界。</p>
            </button>
          </div>

          <!-- Allowed Operations Switch Matrix -->
          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>允许执行的操作权限矩阵</strong>
                <span class="mcp-muted">任何未勾选的操作类别将被直接拒绝，改动后点击「保存策略即时生效」</span>
              </div>
              <button
                type="button"
                class="btn btn-sm"
                :class="{ 'btn-primary': isConfigDirty }"
                :disabled="savingConfig"
                @click="handleSaveConfig"
              >
                {{ savingConfig ? '保存中...' : '保存策略即时生效' }}
              </button>
            </div>

            <div class="mcp-ops-grid">
              <div v-for="grp in OPERATION_GROUPS" :key="grp.title" class="mcp-ops-group">
                <div class="mcp-ops-group-title">{{ grp.title }}</div>
                <label
                  v-for="item in grp.items"
                  :key="item.key"
                  class="mcp-toggle-item"
                >
                  <input
                    v-model="draft.policy.operations[item.key]"
                    type="checkbox"
                    @change="markCustomPolicy"
                  />
                  <div class="mcp-toggle-text">
                    <span :class="{ 'tone-danger': item.danger && draft.policy.operations[item.key] }">
                      {{ item.label }}
                    </span>
                    <small>{{ item.hint }}</small>
                  </div>
                </label>
              </div>
            </div>
          </div>

          <!-- High-Risk Defense Rules -->
          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>高危操作拦截防线（默认全开）</strong>
                <span class="mcp-muted">
                  即使上方开启了写权限，高危防线仍会在执行前通过语法解析层强制拦截危险语句
                </span>
              </div>
              <span class="mcp-pill mcp-pill-ok">
                已启用 {{ enabledHighRiskCount }} / {{ HIGH_RISK_RULE_ITEMS.length }}
              </span>
            </div>

            <div class="mcp-rules-grid">
              <label
                v-for="rule in HIGH_RISK_RULE_ITEMS"
                :key="rule.key"
                class="mcp-rule-item"
                :class="{ 'is-off': !draft.policy.highRiskRules[rule.key] }"
              >
                <input
                  v-model="draft.policy.highRiskRules[rule.key]"
                  type="checkbox"
                  @change="markCustomPolicy"
                />
                <div class="mcp-rule-text">
                  <div class="mcp-rule-head">
                    <span>{{ rule.title }}</span>
                    <span
                      class="mcp-sev-tag"
                      :class="`sev-${rule.severity.toLowerCase()}`"
                    >
                      {{ severityLabel(rule.severity) }}
                    </span>
                  </div>
                  <small>{{ rule.desc }}</small>
                </div>
              </label>
            </div>
          </div>

          <!-- Query Quotas & Custom Blocked Patterns -->
          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>查询限额与自定义黑名单</strong>
                <span class="mcp-muted">防止超大结果集拖慢会话，并支持按敏感表名、列名或语句关键字自定义拦截</span>
              </div>
            </div>

            <div class="mcp-quota-row">
              <div class="mcp-quota-field">
                <label class="mcp-field-label">最大返回行数</label>
                <input
                  v-model.number="draft.policy.maxQueryRows"
                  type="number"
                  min="10"
                  max="5000"
                  class="field mcp-num-input"
                  @change="markCustomPolicy"
                />
                <span class="mcp-muted">行（10 ~ 5000，默认 200）</span>
              </div>
              <div class="mcp-quota-field">
                <label class="mcp-field-label">单次查询超时</label>
                <input
                  v-model.number="draft.policy.queryTimeoutSec"
                  type="number"
                  min="3"
                  max="120"
                  class="field mcp-num-input"
                  @change="markCustomPolicy"
                />
                <span class="mcp-muted">秒（3 ~ 120，默认 15s）</span>
              </div>
            </div>

            <div class="mcp-pattern-section">
              <div class="mcp-pattern-input-row">
                <input
                  v-model="newBlockedPattern"
                  class="field"
                  style="flex: 1; font-family: var(--font-mono)"
                  placeholder="输入自定义禁止模式（支持 * 通配与忽略大小写，如 INTO OUTFILE、*salary*、LOAD_FILE）"
                  @keydown.enter.prevent="handleAddBlockedPattern"
                />
                <button type="button" class="btn btn-sm" @click="handleAddBlockedPattern">
                  + 添加黑名单
                </button>
              </div>
              <div v-if="draft.policy.customBlockedPatterns.length > 0" class="mcp-pattern-chips">
                <span
                  v-for="(pat, idx) in draft.policy.customBlockedPatterns"
                  :key="`${pat}-${idx}`"
                  class="mcp-pattern-chip"
                >
                  <code>{{ pat }}</code>
                  <button
                    type="button"
                    class="mcp-chip-del"
                    title="移除该黑名单规则"
                    @click="handleRemoveBlockedPattern(idx)"
                  >
                    ×
                  </button>
                </span>
              </div>
              <div v-else class="mcp-muted" style="font-size: 11px">
                暂无自定义黑名单规则。
              </div>
            </div>
          </div>

          <!-- Real-Time SQL Policy Dry-Run Sandbox -->
          <div class="mcp-card mcp-sandbox-card">
            <div class="mcp-card-head">
              <div>
                <strong>实时 SQL 策略演练测试</strong>
                <span class="mcp-muted">按当前界面上的实时策略进行纯本地演练，不会触碰任何真实数据库</span>
              </div>
              <div class="mcp-sandbox-controls">
                <select v-model="sandboxDbType" class="field mcp-mini-select">
                  <option value="mysql">MySQL / TiDB</option>
                  <option value="postgresql">PostgreSQL</option>
                  <option value="oracle">Oracle</option>
                  <option value="dameng">达梦 DM8</option>
                  <option value="sqlserver">SQL Server</option>
                  <option value="sqlite">SQLite</option>
                  <option value="redis">Redis</option>
                </select>
                <select v-model="sandboxEnv" class="field mcp-mini-select">
                  <option value="DEV">DEV 环境</option>
                  <option value="TEST">TEST 环境</option>
                  <option value="PROD">PROD 生产</option>
                </select>
                <label class="mcp-mini-check">
                  <input v-model="sandboxReadOnly" type="checkbox" />
                  <span>只读连接</span>
                </label>
              </div>
            </div>

            <div class="mcp-sample-chips">
              <span class="mcp-muted" style="font-size: 11px">快速示例：</span>
              <button
                v-for="sp in SANDBOX_SAMPLES"
                :key="sp.label"
                type="button"
                class="mcp-sample-btn"
                @click="handlePickSandboxSample(sp)"
              >
                {{ sp.label }}
              </button>
            </div>

            <div class="mcp-sandbox-input-row">
              <textarea
                v-model="sandboxSql"
                rows="2"
                class="field mcp-sandbox-textarea"
                placeholder="输入待检验的 SQL 或 Redis 命令..."
              />
              <button
                type="button"
                class="btn btn-primary"
                style="align-self: stretch; min-width: 96px"
                :disabled="evaluatingSandbox || !sandboxSql.trim()"
                @click="handleEvaluateSandbox"
              >
                {{ evaluatingSandbox ? '校验中...' : '演练校验' }}
              </button>
            </div>

            <div
              v-if="sandboxResult"
              class="mcp-verdict-box"
              :class="sandboxResult.allowed ? 'is-allowed' : 'is-blocked'"
            >
              <div class="mcp-verdict-head">
                <span
                  class="mcp-pill"
                  :class="sandboxResult.allowed ? 'mcp-pill-ok' : 'mcp-pill-danger'"
                >
                  {{ sandboxResult.allowed ? '放行 (ALLOWED)' : '已拦截 (BLOCKED)' }}
                </span>
                <span class="mcp-tag">{{ sandboxResult.operationKind }}</span>
                <span class="mcp-verdict-summary">{{ sandboxResult.summary }}</span>
              </div>
              <div v-if="sandboxResult.violations.length > 0" class="mcp-violation-list">
                <div
                  v-for="(v, idx) in sandboxResult.violations"
                  :key="`${v.ruleId}-${idx}`"
                  class="mcp-violation-row"
                >
                  <div class="mcp-violation-top">
                    <span class="mcp-sev-tag" :class="`sev-${v.severity.toLowerCase()}`">
                      {{ severityLabel(v.severity) }}
                    </span>
                    <code class="mcp-rule-code">{{ v.ruleId }}</code>
                    <span class="mcp-violation-msg">{{ v.message }}</span>
                  </div>
                  <div v-if="v.suggestion" class="mcp-violation-sug">
                    建议：{{ v.suggestion }}
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== Tab 3: Authorized Connection Scope ==================== -->
        <div v-else-if="activeTab === 'connections'" class="mcp-tab-pane">
          <div class="mcp-card">
            <div class="mcp-card-head">
              <div>
                <strong>AI 可访问的数据源范围</strong>
                <span class="mcp-muted">控制 AI 客户端通过 MCP 能够发现和操作的数据库连接集合</span>
              </div>
              <button
                type="button"
                class="btn btn-sm"
                :class="{ 'btn-primary': isConfigDirty }"
                :disabled="savingConfig"
                @click="handleSaveConfig"
              >
                {{ savingConfig ? '保存中...' : '保存授权范围' }}
              </button>
            </div>

            <div class="mcp-scope-choices">
              <label
                class="mcp-scope-card"
                :class="{ active: !draft.policy.restrictConnections }"
              >
                <input
                  type="radio"
                  name="mcpConnScope"
                  :checked="!draft.policy.restrictConnections"
                  @change="draft.policy.restrictConnections = false"
                />
                <div>
                  <strong>开放全部本地与托管连接（按安全策略管控）</strong>
                  <p>AI 可访问当前工作区全部连接，所有操作严格受「操作与安全策略」管控。</p>
                </div>
              </label>

              <label
                class="mcp-scope-card"
                :class="{ active: draft.policy.restrictConnections }"
              >
                <input
                  type="radio"
                  name="mcpConnScope"
                  :checked="draft.policy.restrictConnections"
                  @change="draft.policy.restrictConnections = true"
                />
                <div>
                  <strong>仅允许勾选的指定连接（白名单隔离）</strong>
                  <p>未勾选的数据源对 AI 完全不可见，推荐将生产库彻底排除在白名单之外。</p>
                </div>
              </label>
            </div>

            <div class="mcp-conn-toolbar">
              <input
                v-model="connSearch"
                class="field"
                style="max-width: 240px; height: 28px; font-size: 12px"
                placeholder="搜索连接名、引擎、环境、主机..."
              />
              <div class="mcp-conn-quick-btns">
                <button type="button" class="btn btn-sm" @click="selectAllConnections">全选</button>
                <button type="button" class="btn btn-sm" @click="selectNonProdConnections">
                  仅选非生产库
                </button>
                <button type="button" class="btn btn-sm" @click="clearAllowedConnections">清空</button>
                <span class="mcp-muted">
                  {{
                    draft.policy.restrictConnections
                      ? `已授权 ${draft.policy.allowedConnectionIds.length} / ${connections.length}`
                      : `当前开放全部 ${connections.length} 个连接`
                  }}
                </span>
              </div>
            </div>

            <div v-if="connections.length === 0" class="mcp-empty-box">
              当前工作区尚未配置数据库连接，请先新建或同步数据源。
            </div>
            <div v-else class="mcp-table-wrap">
              <table class="mcp-table">
                <thead>
                  <tr>
                    <th style="width: 38px">授权</th>
                    <th>连接名称</th>
                    <th style="width: 110px">引擎</th>
                    <th style="width: 80px">环境</th>
                    <th style="width: 145px">通道与属性</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="c in filteredConnections"
                    :key="c.id"
                    :class="{
                      'is-dimmed':
                        draft.policy.restrictConnections && !isConnectionAllowed(c.id),
                    }"
                  >
                    <td>
                      <input
                        type="checkbox"
                        :checked="
                          !draft.policy.restrictConnections || isConnectionAllowed(c.id)
                        "
                        @change="toggleConnectionAllowed(c.id)"
                      />
                    </td>
                    <td>
                      <div class="mcp-conn-name">{{ c.name }}</div>
                      <div class="mcp-muted" style="font-size: 11px; font-family: var(--font-mono)">
                        {{
                          [
                            c.fingerprint?.host
                              ? `${c.fingerprint.host}${c.fingerprint.port ? `:${c.fingerprint.port}` : ''}`
                              : '',
                            c.fingerprint?.database || '',
                          ]
                            .filter(Boolean)
                            .join(' / ') || '本地连接'
                        }}
                      </div>
                    </td>
                    <td>{{ engineShort(c.dbType) }}</td>
                    <td>
                      <span
                        class="pill"
                        :class="
                          c.env === 'PROD'
                            ? 'pill-prod'
                            : c.env === 'TEST' || c.env === 'SIT' || c.env === 'UAT'
                              ? 'pill-test'
                              : 'pill-dev'
                        "
                      >
                        {{ c.env }}
                      </span>
                    </td>
                    <td>
                      <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                        <span
                          class="mcp-pill"
                          :class="
                            connectionChannelLabel(c).tone === 'accent'
                              ? 'mcp-pill-accent'
                              : connectionChannelLabel(c).tone === 'dev'
                                ? 'mcp-pill-ok'
                                : connectionChannelLabel(c).tone === 'test'
                                  ? 'mcp-pill-warn'
                                  : 'mcp-pill-neutral'
                          "
                        >
                          {{ connectionChannelLabel(c).text }}
                        </span>
                        <span v-if="isConnectionReadOnly(c)" class="mcp-tag">只读</span>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- ==================== Tab 4: AI Call Audit Logs ==================== -->
        <div v-else class="mcp-tab-pane">
          <div class="mcp-audit-toolbar">
            <div class="seg-group">
              <button
                type="button"
                class="seg-btn"
                :class="{ active: auditFilter === 'ALL' }"
                @click="auditFilter = 'ALL'"
              >
                全部
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: auditFilter === 'BLOCKED' }"
                @click="auditFilter = 'BLOCKED'"
              >
                已拦截
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: auditFilter === 'ALLOWED' }"
                @click="auditFilter = 'ALLOWED'"
              >
                已放行
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: auditFilter === 'ERROR' }"
                @click="auditFilter = 'ERROR'"
              >
                异常
              </button>
            </div>

            <div class="mcp-audit-ops">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="loadingAudit"
                @click="loadAuditLogs"
              >
                {{ loadingAudit ? '刷新中...' : '刷新' }}
              </button>
              <template v-if="confirmClearAudit">
                <button
                  type="button"
                  class="btn btn-sm btn-danger"
                  :disabled="clearingAudit"
                  @click="handleClearAuditLogs"
                >
                  {{ clearingAudit ? '清空中...' : '确认清空' }}
                </button>
                <button type="button" class="btn btn-sm" @click="confirmClearAudit = false">
                  取消
                </button>
              </template>
              <button
                v-else
                type="button"
                class="btn btn-sm"
                :disabled="auditLogs.length === 0"
                @click="confirmClearAudit = true"
              >
                清空记录
              </button>
            </div>
          </div>

          <div v-if="loadingAudit && auditLogs.length === 0" class="mcp-empty-box">
            正在加载 AI MCP 调用审计流水...
          </div>
          <div v-else-if="auditLogs.length === 0" class="mcp-empty-box">
            暂无符合条件的 AI MCP 调用审计记录。启动 MCP 服务并接入 AI 客户端后，所有查询、写操作与高危拦截都将实时记录于此。
          </div>
          <div v-else class="mcp-table-wrap">
            <table class="mcp-table mcp-audit-table">
              <thead>
                <tr>
                  <th style="width: 132px">时间</th>
                  <th style="width: 140px">通道 / 工具</th>
                  <th style="width: 135px">目标连接 / 库</th>
                  <th>SQL / 命令摘要</th>
                  <th style="width: 165px">判定与规则</th>
                  <th style="width: 72px; text-align: right">耗时</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="entry in auditLogs" :key="entry.id">
                  <td class="mcp-mono-cell">{{ entry.timestamp }}</td>
                  <td>
                    <div class="mcp-tool-name">{{ entry.toolName }}</div>
                    <span class="mcp-tag">{{ entry.transport }}</span>
                  </td>
                  <td>
                    <div class="mcp-conn-name">{{ entry.profileName || entry.profileId || '—' }}</div>
                    <div v-if="entry.database" class="mcp-muted" style="font-size: 11px">
                      {{ entry.database }}
                    </div>
                  </td>
                  <td>
                    <div
                      class="mcp-sql-preview"
                      :title="entry.statementPreview || entry.message"
                    >
                      {{ entry.statementPreview || '—' }}
                    </div>
                    <div
                      v-if="entry.message"
                      class="mcp-audit-msg"
                      :class="{ 'tone-danger': entry.decision === 'BLOCKED' || entry.decision === 'ERROR' }"
                    >
                      {{ entry.message }}
                    </div>
                  </td>
                  <td>
                    <span class="mcp-pill" :class="decisionMeta(entry.decision).cls">
                      {{ decisionMeta(entry.decision).label }}
                    </span>
                    <div v-if="entry.ruleIds.length > 0" class="mcp-rule-id-list">
                      <code v-for="rid in entry.ruleIds" :key="rid" class="mcp-rule-code">
                        {{ rid }}
                      </code>
                    </div>
                  </td>
                  <td class="mcp-mono-cell" style="text-align: right">
                    <div>{{ entry.durationMs }} ms</div>
                    <div
                      v-if="entry.rowCount !== null && entry.rowCount !== undefined"
                      class="mcp-muted"
                      style="font-size: 10.5px"
                    >
                      {{ entry.rowCount }} 行
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mcp-backdrop {
  z-index: 109;
}
.mcp-modal {
  width: min(920px, 95vw);
  max-height: 89vh;
  display: flex;
  flex-direction: column;
}
.mcp-header-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
}
.mcp-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  padding: 14px 16px 16px;
}
.mcp-status-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 11px 14px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.mcp-status-left {
  display: flex;
  align-items: center;
  gap: 11px;
  min-width: 0;
  flex: 1;
}
.mcp-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  flex-shrink: 0;
}
.mcp-dot.online {
  background: var(--dev);
  box-shadow: 0 0 0 3px var(--dev-bg);
}
.mcp-dot.offline {
  background: var(--text-muted);
}
.mcp-status-meta {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.mcp-status-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
}
.mcp-kpi-line {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
}
.mcp-kpi-sep {
  color: var(--text-muted);
}
.mcp-status-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-shrink: 0;
}
.mcp-mono-chip,
.mcp-endpoint-code,
.mcp-rule-code {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 6px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.mcp-banner {
  padding: 9px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
  border: 1px solid var(--border);
}
.mcp-banner.tone-error {
  background: var(--prod-bg);
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.25);
}
.mcp-banner.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.24);
}
.mcp-dirty-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border-radius: 9px;
  background: var(--test-bg);
  color: var(--test);
  border: 1px solid rgba(255, 159, 10, 0.3);
  font-size: 12px;
}
.mcp-dirty-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}
.mcp-tabs {
  width: 100%;
}
.mcp-tab-sub {
  margin-left: 5px;
  font-size: 10.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.mcp-tab-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.mcp-card {
  display: flex;
  flex-direction: column;
  gap: 11px;
  padding: 13px 14px;
  border-radius: 10px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
}
.mcp-card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.mcp-card-head > div:first-child {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.mcp-card-head strong {
  font-size: 13px;
  color: var(--text-primary);
}
.mcp-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}
.tone-ok {
  color: var(--dev);
}
.tone-danger {
  color: var(--prod);
}
.mcp-form-rows {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.mcp-check-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  font-size: 12.5px;
  color: var(--text-primary);
}
.mcp-inline-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.mcp-field-label {
  font-size: 12px;
  color: var(--text-secondary);
  min-width: 92px;
  flex-shrink: 0;
}
.mcp-port-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.mcp-port-input {
  width: 96px;
  font-family: var(--font-mono);
}
.mcp-token-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  flex-wrap: wrap;
}
.mcp-token-box {
  font-family: var(--font-mono);
  font-size: 11.5px;
  padding: 5px 9px;
  border-radius: 7px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  color: var(--text-primary);
  min-width: 220px;
  flex: 1;
  word-break: break-all;
}
.mcp-endpoint-bar {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.mcp-endpoint-code {
  flex: 1;
  min-width: 200px;
  padding: 4px 8px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.mcp-code-pre {
  margin: 0;
  padding: 11px 13px;
  border-radius: 8px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-primary);
  overflow-x: auto;
  max-height: 230px;
}
.mcp-preset-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.mcp-preset-card {
  text-align: left;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 11px 12px;
  border-radius: 10px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease;
}
.mcp-preset-card:hover {
  border-color: var(--accent);
}
.mcp-preset-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.mcp-preset-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}
.mcp-preset-top strong {
  font-size: 12.5px;
  color: var(--text-primary);
}
.mcp-preset-card p {
  margin: 0;
  font-size: 11px;
  line-height: 1.45;
  color: var(--text-secondary);
}
.mcp-ops-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.mcp-ops-group {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 10px 11px;
  border-radius: 9px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
}
.mcp-ops-group-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 1px;
}
.mcp-toggle-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  cursor: pointer;
}
.mcp-toggle-item input {
  margin-top: 2px;
}
.mcp-toggle-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
  color: var(--text-primary);
}
.mcp-toggle-text small {
  font-size: 10.5px;
  color: var(--text-muted);
  line-height: 1.35;
}
.mcp-rules-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.mcp-rule-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
  cursor: pointer;
}
.mcp-rule-item.is-off {
  opacity: 0.64;
}
.mcp-rule-item input {
  margin-top: 2px;
}
.mcp-rule-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-width: 0;
}
.mcp-rule-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
}
.mcp-rule-text small {
  font-size: 10.5px;
  color: var(--text-muted);
  line-height: 1.35;
}
.mcp-sev-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 9.5px;
  font-weight: 600;
  white-space: nowrap;
  flex-shrink: 0;
}
.mcp-sev-tag.sev-critical {
  background: var(--prod-bg);
  color: var(--prod);
}
.mcp-sev-tag.sev-high {
  background: var(--test-bg);
  color: var(--test);
}
.mcp-sev-tag.sev-medium {
  background: var(--accent-soft);
  color: var(--accent);
}
.mcp-quota-row {
  display: flex;
  align-items: center;
  gap: 18px;
  flex-wrap: wrap;
}
.mcp-quota-field {
  display: inline-flex;
  align-items: center;
  gap: 7px;
}
.mcp-num-input {
  width: 84px;
  font-family: var(--font-mono);
}
.mcp-pattern-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.mcp-pattern-input-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.mcp-pattern-chips {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.mcp-pattern-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 11px;
}
.mcp-pattern-chip code {
  font-family: var(--font-mono);
  font-size: 11px;
}
.mcp-chip-del {
  border: none;
  background: transparent;
  color: inherit;
  cursor: pointer;
  padding: 0 2px;
  font-size: 13px;
  line-height: 1;
}
.mcp-sandbox-card {
  background: var(--bg-chrome);
}
.mcp-sandbox-controls {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.mcp-mini-select {
  width: auto;
  height: 26px;
  padding: 0 7px;
  font-size: 11.5px;
}
.mcp-mini-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--text-secondary);
  cursor: pointer;
}
.mcp-sample-chips {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.mcp-sample-btn {
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  color: var(--text-secondary);
  border-radius: 999px;
  padding: 2px 8px;
  font-size: 11px;
  font-family: var(--font-mono);
  cursor: pointer;
  transition: border-color 0.12s ease, color 0.12s ease;
}
.mcp-sample-btn:hover {
  border-color: var(--accent);
  color: var(--accent);
}
.mcp-sandbox-input-row {
  display: flex;
  gap: 8px;
  align-items: stretch;
}
.mcp-sandbox-textarea {
  flex: 1;
  font-family: var(--font-mono);
  font-size: 12px;
  resize: vertical;
  min-height: 54px;
}
.mcp-verdict-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
}
.mcp-verdict-box.is-allowed {
  border-color: rgba(5, 150, 105, 0.35);
}
.mcp-verdict-box.is-blocked {
  border-color: rgba(186, 26, 26, 0.35);
}
.mcp-verdict-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.mcp-verdict-summary {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
}
.mcp-violation-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.mcp-violation-row {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 7px 9px;
  border-radius: 7px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
}
.mcp-violation-top {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.mcp-violation-msg {
  font-size: 12px;
  color: var(--text-primary);
}
.mcp-violation-sug {
  font-size: 11px;
  color: var(--text-secondary);
  padding-left: 2px;
}
.mcp-scope-choices {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.mcp-scope-card {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 10px 12px;
  border-radius: 9px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  cursor: pointer;
}
.mcp-scope-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.mcp-scope-card input {
  margin-top: 2px;
}
.mcp-scope-card strong {
  display: block;
  font-size: 12.5px;
  color: var(--text-primary);
  margin-bottom: 3px;
}
.mcp-scope-card p {
  margin: 0;
  font-size: 11px;
  color: var(--text-secondary);
  line-height: 1.45;
}
.mcp-conn-toolbar,
.mcp-audit-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.mcp-conn-quick-btns,
.mcp-audit-ops {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.mcp-table-wrap {
  border: 1px solid var(--border);
  border-radius: 9px;
  overflow: hidden;
  background: var(--bg-elevated);
}
.mcp-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.mcp-table th {
  text-align: left;
  font-weight: 600;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-chrome);
  padding: 8px 10px;
  border-bottom: 1px solid var(--border);
}
.mcp-table td {
  padding: 8px 10px;
  border-bottom: 1px solid var(--border-subtle);
  vertical-align: top;
}
.mcp-table tbody tr:last-child td {
  border-bottom: none;
}
.mcp-table tbody tr.is-dimmed {
  opacity: 0.56;
}
.mcp-conn-name {
  font-weight: 500;
  color: var(--text-primary);
}
.mcp-tool-name {
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 2px;
}
.mcp-mono-cell {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  white-space: nowrap;
}
.mcp-sql-preview {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-primary);
  word-break: break-all;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.mcp-audit-msg {
  margin-top: 3px;
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.35;
}
.mcp-rule-id-list {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
  margin-top: 4px;
}
.mcp-pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 600;
  white-space: nowrap;
}
.mcp-pill-ok {
  background: var(--dev-bg);
  color: var(--dev);
}
.mcp-pill-danger {
  background: var(--prod-bg);
  color: var(--prod);
}
.mcp-pill-warn {
  background: var(--test-bg);
  color: var(--test);
}
.mcp-pill-accent {
  background: var(--accent-soft);
  color: var(--accent);
}
.mcp-pill-neutral {
  background: var(--bg-control);
  color: var(--text-secondary);
}
.mcp-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 10px;
  background: var(--bg-control);
  color: var(--text-secondary);
  white-space: nowrap;
}
.mcp-empty-box {
  padding: 24px 16px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
  border-radius: 10px;
  border: 1px dashed var(--border);
  background: var(--bg-chrome);
  line-height: 1.6;
}
@media (max-width: 760px) {
  .mcp-preset-grid,
  .mcp-ops-grid,
  .mcp-rules-grid,
  .mcp-scope-choices {
    grid-template-columns: 1fr;
  }
}
</style>
