<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  assessSqlMigrationCompatibility,
  executeCrossInstanceFederatedSql,
  listDatabases,
  listTables,
  profileTableOrQueryData,
  queryServerlessOrRemoteLakehouse,
  type ColumnDataProfileDto,
  type ConnectionProfile,
  type DatabaseMeta,
  type FederatedQueryOutputDto,
  type FederationSourceSpecDto,
  type MigrationAssessmentReportDto,
  type RemoteQueryOutputDto,
  type ServerlessOrRemoteParquetRequest,
  type TableDataProfileResultDto,
  type TableMeta,
} from '../api/ipc';
import { computeLocalGridDataProfile } from '../utils/competitorStudioTools';
import { downloadTextFile, getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';

export type CompetitorOmniTab = 'profiling' | 'federated' | 'migration' | 'lakehouse';

const props = withDefaults(
  defineProps<{
    visible: boolean;
    initialTab?: CompetitorOmniTab;
    connections: ConnectionProfile[];
    databasesByProfile?: Record<string, DatabaseMeta[]>;
    tablesByKey?: Record<string, TableMeta[]>;
    initialProfileId?: string;
    initialDbName?: string;
    initialTableName?: string;
    initialSql?: string;
    localGridColumns?: string[];
    localGridRows?: Record<string, unknown>[];
  }>(),
  {
    initialTab: 'profiling',
    databasesByProfile: () => ({}),
    tablesByKey: () => ({}),
    initialProfileId: '',
    initialDbName: '',
    initialTableName: '',
    initialSql: '',
    localGridColumns: () => [],
    localGridRows: () => [],
  },
);

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
  (
    e: 'open-sql-in-console',
    payload: { sql: string; profileId?: string; dbName?: string; title?: string },
  ): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
}>();

const activeTab = ref<CompetitorOmniTab>(props.initialTab || 'profiling');

const cachedDbs = reactive<Record<string, DatabaseMeta[]>>({});
const cachedTables = reactive<Record<string, TableMeta[]>>({});

function engineKeyOf(prof: ConnectionProfile | null | undefined): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOf(c))),
);

function getDatabasesFor(profileId: string): DatabaseMeta[] {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) return props.databasesByProfile[profileId];
  return cachedDbs[profileId] ?? [];
}

function getTablesFor(profileId: string, dbName: string): TableMeta[] {
  if (!profileId || !dbName) return [];
  const key = `${profileId}:${dbName}`;
  if (props.tablesByKey?.[key]?.length) return props.tablesByKey[key];
  return cachedTables[key] ?? [];
}

async function ensureDbsLoaded(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  const existing = getDatabasesFor(profileId);
  if (existing.length > 0) return existing;
  try {
    const list = await listDatabases(profileId);
    cachedDbs[profileId] = list;
    return list;
  } catch {
    return [];
  }
}

async function ensureTablesLoaded(profileId: string, dbName: string): Promise<TableMeta[]> {
  if (!profileId || !dbName) return [];
  const existing = getTablesFor(profileId, dbName);
  if (existing.length > 0) return existing;
  try {
    const list = await listTables(profileId, dbName);
    cachedTables[`${profileId}:${dbName}`] = list;
    return list;
  } catch {
    return [];
  }
}

function formatCellShort(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'object') {
    const s = JSON.stringify(val);
    return s.length > 100 ? `${s.slice(0, 97)}...` : s;
  }
  const s = String(val);
  return s.length > 100 ? `${s.slice(0, 97)}...` : s;
}

// ==================== TAB 1: Data Quality Profiling & Histogram ====================
const profileMode = ref<'local' | 'online_table' | 'online_sql'>('local');
const profileProfileId = ref('');
const profileDbName = ref('');
const profileTableName = ref('');
const profileSqlInput = ref('');
const profileSampleLimit = ref(5000);
const profileSearch = ref('');
const profileRunning = ref(false);
const profileError = ref('');
const profileResult = ref<TableDataProfileResultDto | null>(null);
const selectedHistogramFilter = ref<{ column: string; value: string } | null>(null);

const hasLocalGridData = computed(
  () => (props.localGridRows?.length ?? 0) > 0 && (props.localGridColumns?.length ?? 0) > 0,
);

const filteredProfileColumns = computed<ColumnDataProfileDto[]>(() => {
  const cols = profileResult.value?.columns ?? [];
  const q = profileSearch.value.trim().toLowerCase();
  if (!q) return cols;
  return cols.filter(
    (c) =>
      c.columnName.toLowerCase().includes(q) ||
      c.inferredType.toLowerCase().includes(q) ||
      (c.topPattern ?? '').toLowerCase().includes(q),
  );
});

const profileOverviewStats = computed(() => {
  const res = profileResult.value;
  if (!res || res.columns.length === 0) {
    return { colCount: 0, avgCompleteness: 100, highNullCols: 0, uniqueKeyCandidates: 0 };
  }
  let nullPctSum = 0;
  let highNullCols = 0;
  let uniqueKeyCandidates = 0;
  for (const c of res.columns) {
    nullPctSum += c.nullPct;
    if (c.nullPct >= 20) highNullCols += 1;
    if (c.nullCount === 0 && c.distinctPct >= 99.9 && c.totalRows > 0) uniqueKeyCandidates += 1;
  }
  const avgCompleteness = Math.max(0, Math.min(100, 100 - nullPctSum / res.columns.length));
  return {
    colCount: res.columns.length,
    avgCompleteness: Math.round(avgCompleteness * 10) / 10,
    highNullCols,
    uniqueKeyCandidates,
  };
});

function runLocalGridProfile() {
  profileError.value = '';
  selectedHistogramFilter.value = null;
  if (!hasLocalGridData.value) {
    profileResult.value = null;
    profileError.value = '当前结果集为空，请先执行查询或切换至「在线采样整表 / SQL 剖析」';
    return;
  }
  profileResult.value = computeLocalGridDataProfile(
    props.localGridColumns ?? [],
    props.localGridRows ?? [],
    `当前结果集 (${props.localGridRows?.length ?? 0} 行)`,
  );
}

async function handleProfileTargetChange(level: 'profile' | 'db') {
  if (level === 'profile') {
    const dbs = await ensureDbsLoaded(profileProfileId.value);
    if (dbs.length > 0 && !dbs.some((d) => d.name === profileDbName.value)) {
      profileDbName.value = dbs[0].name;
    }
  }
  if (profileProfileId.value && profileDbName.value) {
    const tbls = await ensureTablesLoaded(profileProfileId.value, profileDbName.value);
    if (tbls.length > 0 && !tbls.some((t) => t.name === profileTableName.value)) {
      profileTableName.value = tbls[0].name;
    }
  }
}

async function runOnlineProfile() {
  profileError.value = '';
  selectedHistogramFilter.value = null;
  if (!profileProfileId.value || !profileDbName.value) {
    profileError.value = '请选择要在线采样剖析的数据源与数据库';
    return;
  }
  const isTable = profileMode.value === 'online_table';
  const target = isTable ? profileTableName.value.trim() : profileSqlInput.value.trim();
  if (!target) {
    profileError.value = isTable ? '请选择目标数据表' : '请输入待采样剖析的 SELECT 查询语句';
    return;
  }
  profileRunning.value = true;
  try {
    profileResult.value = await profileTableOrQueryData(
      profileProfileId.value,
      profileDbName.value,
      target,
      isTable,
      profileSampleLimit.value,
    );
    emit(
      'notify',
      `数据剖析完成：${profileResult.value.targetLabel}（采样 ${profileResult.value.sampledRows} 行，${profileResult.value.columns.length} 列）`,
      'info',
    );
  } catch (err) {
    profileError.value = `在线剖析失败：${String(err)}`;
  } finally {
    profileRunning.value = false;
  }
}

function handleClickHistogramBar(col: ColumnDataProfileDto, binLabel: string) {
  selectedHistogramFilter.value = { column: col.columnName, value: binLabel };
  const escaped = binLabel.replace(/'/g, "''");
  const isNum = col.inferredType === 'integer' || col.inferredType === 'number';
  const pred = isNum && /^-?\d+(\.\d+)?$/.test(binLabel)
    ? `${col.columnName} = ${binLabel}`
    : `${col.columnName} = '${escaped}'`;
  void navigator.clipboard?.writeText(pred);
  emit('notify', `已复制筛选条件：${pred}`, 'info');
}

function drillDownHistogramToConsole() {
  if (!selectedHistogramFilter.value) return;
  const { column, value } = selectedHistogramFilter.value;
  const tbl = profileTableName.value.trim() || 'target_table';
  const escaped = value.replace(/'/g, "''");
  const sql = `SELECT *\nFROM ${tbl}\nWHERE ${column} = '${escaped}'\nLIMIT 200;`;
  emit('open-sql-in-console', {
    sql,
    profileId: profileProfileId.value || undefined,
    dbName: profileDbName.value || undefined,
    title: `剖析下钻-${column}.sql`,
  });
  emit('close');
}

// ==================== TAB 2: Cross-Instance Federated SQL ====================
interface EditableFederationSource extends FederationSourceSpecDto {
  uid: string;
}

const fedSources = ref<EditableFederationSource[]>([]);
const fedSql = ref('');
const fedLimit = ref(1000);
const fedRunning = ref(false);
const fedError = ref('');
const fedResult = ref<FederatedQueryOutputDto | null>(null);
let fedUidSeq = 1;

function makeFedSource(idx: number, profileId = '', dbName = '', tableOrSql = ''): EditableFederationSource {
  fedUidSeq += 1;
  return {
    uid: `fed-${fedUidSeq}`,
    alias: `src_${idx + 1}`,
    profileId,
    dbName,
    tableOrSql: tableOrSql || `table_${idx + 1}`,
    limit: 5000,
  };
}

function initDefaultFederationSources() {
  if (fedSources.value.length >= 2) return;
  const p1 = props.initialProfileId || sqlConnections.value[0]?.id || '';
  const p2 = sqlConnections.value.find((c) => c.id !== p1)?.id || p1;
  const db1 = props.initialDbName || getDatabasesFor(p1)[0]?.name || '';
  const db2 = getDatabasesFor(p2)[0]?.name || db1;
  const tbl1 = props.initialTableName || getTablesFor(p1, db1)[0]?.name || 'orders';
  const tbl2 = getTablesFor(p2, db2)[0]?.name || 'users';
  fedSources.value = [
    makeFedSource(0, p1, db1, tbl1),
    makeFedSource(1, p2, db2, tbl2),
  ];
  fedSources.value[0].alias = 't1';
  fedSources.value[1].alias = 't2';
  fedSql.value =
    'SELECT t1.*, t2.*\nFROM t1\nINNER JOIN t2 ON t1.id = t2.id\nLIMIT 200;';
}

function addFederationSource() {
  if (fedSources.value.length >= 8) {
    emit('notify', '跨实例联邦查询最多支持同时挂载 8 个数据源别名', 'warn');
    return;
  }
  const idx = fedSources.value.length;
  const prof = sqlConnections.value[idx % Math.max(1, sqlConnections.value.length)];
  const pid = prof?.id || '';
  const db = getDatabasesFor(pid)[0]?.name || '';
  fedSources.value.push(makeFedSource(idx, pid, db, ''));
}

function removeFederationSource(idx: number) {
  if (fedSources.value.length <= 2) {
    emit('notify', '联邦查询至少保留 2 个数据源别名', 'warn');
    return;
  }
  fedSources.value.splice(idx, 1);
}

async function onFedSourceProfileChange(src: EditableFederationSource) {
  const dbs = await ensureDbsLoaded(src.profileId);
  src.dbName = dbs[0]?.name || '';
  if (src.dbName) {
    const tbls = await ensureTablesLoaded(src.profileId, src.dbName);
    if (tbls.length > 0 && !src.tableOrSql.trim()) {
      src.tableOrSql = tbls[0].name;
    }
  }
}

async function onFedSourceDbChange(src: EditableFederationSource) {
  if (!src.profileId || !src.dbName) return;
  await ensureTablesLoaded(src.profileId, src.dbName);
}

function applyFederationTemplate(kind: 'join' | 'left_join' | 'union') {
  const a1 = fedSources.value[0]?.alias || 't1';
  const a2 = fedSources.value[1]?.alias || 't2';
  if (kind === 'union') {
    fedSql.value = `SELECT '${a1}' AS source_tag, * FROM ${a1}\nUNION ALL\nSELECT '${a2}' AS source_tag, * FROM ${a2}\nLIMIT 200;`;
  } else if (kind === 'left_join') {
    fedSql.value = `SELECT a.*, b.*\nFROM ${a1} a\nLEFT JOIN ${a2} b ON a.id = b.id\nLIMIT 200;`;
  } else {
    fedSql.value = `SELECT a.*, b.*\nFROM ${a1} a\nINNER JOIN ${a2} b ON a.id = b.id\nLIMIT 200;`;
  }
}

async function runFederatedQuery() {
  fedError.value = '';
  const specs: FederationSourceSpecDto[] = [];
  const aliasSet = new Set<string>();
  for (const s of fedSources.value) {
    const alias = s.alias.trim();
    if (!alias || !/^[A-Za-z_][A-Za-z0-9_]*$/.test(alias)) {
      fedError.value = `无效数据源别名「${s.alias}」，仅支持字母/数字/下划线`;
      return;
    }
    if (aliasSet.has(alias.toLowerCase())) {
      fedError.value = `数据源别名「${alias}」重复，请保持各源别名唯一`;
      return;
    }
    aliasSet.add(alias.toLowerCase());
    if (!s.profileId || !s.tableOrSql.trim()) {
      fedError.value = `请为别名「${alias}」选择数据源连接并填写表名或子查询 SQL`;
      return;
    }
    specs.push({
      alias,
      profileId: s.profileId,
      dbName: s.dbName.trim(),
      tableOrSql: s.tableOrSql.trim(),
      limit: Math.max(100, Math.min(50000, Number(s.limit) || 5000)),
    });
  }
  if (specs.length < 2) {
    fedError.value = '请至少配置 2 个跨连接数据源';
    return;
  }
  if (!fedSql.value.trim()) {
    fedError.value = '请输入联邦关联 SQL 语句';
    return;
  }
  fedRunning.value = true;
  try {
    fedResult.value = await executeCrossInstanceFederatedSql(
      specs,
      fedSql.value.trim(),
      Math.max(10, Math.min(10000, Number(fedLimit.value) || 1000)),
    );
    emit(
      'notify',
      `跨实例联邦查询完成：返回 ${fedResult.value.rows.length} 行（${fedResult.value.durationMs} ms）`,
      'info',
    );
  } catch (err) {
    fedError.value = `联邦查询执行失败：${String(err)}`;
  } finally {
    fedRunning.value = false;
  }
}

function openFederatedAsResultTab() {
  if (!fedResult.value) return;
  emit('open-virtual-result-tab', {
    title: `联邦查询 (${fedSources.value.map((s) => s.alias).join(' ⋈ ')})`,
    columns: fedResult.value.columns,
    rows: fedResult.value.rows,
    format: 'federated',
  });
  emit('close');
}

function exportResultCsv(columns: string[], rows: Record<string, unknown>[], filename: string) {
  if (columns.length === 0) return;
  const esc = (v: unknown) => {
    const s = v === null || v === undefined ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v);
    return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const lines = [
    columns.map(esc).join(','),
    ...rows.map((r) => columns.map((c) => esc(r[c])).join(',')),
  ];
  downloadTextFile(filename, `\uFEFF${lines.join('\n')}`, 'text/csv;charset=utf-8');
  emit('notify', `已导出 ${rows.length} 行结果到 ${filename}`, 'info');
}

// ==================== TAB 3: Heterogeneous SQL Migration Compatibility Assessment ====================
const MIGRATION_DIALECTS = [
  { value: 'oracle', label: 'Oracle' },
  { value: 'mysql', label: 'MySQL' },
  { value: 'postgresql', label: 'PostgreSQL' },
  { value: 'tidb', label: 'TiDB' },
  { value: 'oceanbase', label: 'OceanBase' },
  { value: 'dameng', label: '达梦 (DM8)' },
  { value: 'sqlserver', label: 'SQL Server' },
  { value: 'kingbase', label: '金仓 (KingbaseES)' },
  { value: 'opengauss', label: 'openGauss' },
];

const migSourceDialect = ref('oracle');
const migTargetDialect = ref('postgresql');
const migProfileId = ref('');
const migDbName = ref('');
const migSqlInput = ref('');
const migSeverityFilter = ref<'all' | 'error' | 'warn' | 'info'>('all');
const migRunning = ref(false);
const migError = ref('');
const migReport = ref<MigrationAssessmentReportDto | null>(null);

const migScoreStyle = computed(() => {
  const score = Math.max(0, Math.min(100, migReport.value?.compatibilityScore ?? 0));
  const radius = 38;
  const circumference = 2 * Math.PI * radius;
  const dashOffset = circumference * (1 - score / 100);
  const color = score >= 85 ? 'var(--dev, #2ea043)' : score >= 60 ? 'var(--test, #d29922)' : 'var(--prod, #e5534b)';
  return { score, circumference, dashOffset, color };
});

const migIssueCounts = computed(() => {
  const items = migReport.value?.issues ?? [];
  return {
    total: items.length,
    error: items.filter((i) => i.severity === 'error').length,
    warn: items.filter((i) => i.severity === 'warn').length,
    info: items.filter((i) => i.severity === 'info').length,
  };
});

const filteredMigIssues = computed(() => {
  const items = migReport.value?.issues ?? [];
  if (migSeverityFilter.value === 'all') return items;
  return items.filter((i) => i.severity === migSeverityFilter.value);
});

function swapMigrationDialects() {
  const tmp = migSourceDialect.value;
  migSourceDialect.value = migTargetDialect.value;
  migTargetDialect.value = tmp;
}

function loadMigrationSample(preset: 'oracle_pg' | 'mysql_dm' | 'oracle_ob') {
  if (preset === 'oracle_pg') {
    migSourceDialect.value = 'oracle';
    migTargetDialect.value = 'postgresql';
    migSqlInput.value = `CREATE TABLE biz_orders (\n  id NUMBER(19) PRIMARY KEY,\n  order_no VARCHAR2(64) NOT NULL,\n  amount NUMBER(18,2) DEFAULT 0,\n  created_at DATE DEFAULT SYSDATE\n);\n\nSELECT NVL(order_no, 'N/A') AS order_no, amount\nFROM biz_orders\nWHERE ROWNUM <= 50;`;
  } else if (preset === 'mysql_dm') {
    migSourceDialect.value = 'mysql';
    migTargetDialect.value = 'dameng';
    migSqlInput.value = `CREATE TABLE \`user_profile\` (\n  \`id\` BIGINT AUTO_INCREMENT PRIMARY KEY,\n  \`nickname\` VARCHAR(128) NOT NULL,\n  \`ext_json\` JSON,\n  \`updated_at\` DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;\n\nSELECT IFNULL(nickname, '匿名') FROM user_profile LIMIT 20;`;
  } else {
    migSourceDialect.value = 'oracle';
    migTargetDialect.value = 'oceanbase';
    migSqlInput.value = `SELECT TO_CHAR(created_at, 'YYYY-MM-DD') AS dt, COUNT(*) AS cnt\nFROM biz_orders\nWHERE SYSDATE - created_at <= 7\nGROUP BY TO_CHAR(created_at, 'YYYY-MM-DD');`;
  }
}

async function runMigrationAssessment() {
  migError.value = '';
  const sql = migSqlInput.value.trim();
  if (!sql && !migProfileId.value) {
    migError.value = '请输入待评估的 DDL / SQL 批处理脚本，或选择目标数据源';
    return;
  }
  migRunning.value = true;
  try {
    migReport.value = await assessSqlMigrationCompatibility(
      migSourceDialect.value,
      migTargetDialect.value,
      sql,
      migProfileId.value || null,
      migDbName.value.trim() || null,
    );
    emit(
      'notify',
      `迁移评估完成：兼容得分 ${migReport.value.compatibilityScore} 分，发现 ${migReport.value.issues.length} 项适配点`,
      'info',
    );
  } catch (err) {
    migError.value = `兼容性评估失败：${String(err)}`;
  } finally {
    migRunning.value = false;
  }
}

function sendRewrittenSqlToConsole() {
  const rewritten = migReport.value?.rewrittenSql?.trim();
  if (!rewritten) return;
  emit('open-sql-in-console', {
    sql: rewritten,
    profileId: migProfileId.value || props.initialProfileId || undefined,
    dbName: migDbName.value || props.initialDbName || undefined,
    title: `迁移改写-${migSourceDialect.value}-to-${migTargetDialect.value}.sql`,
  });
  emit('close');
}

function copyTextSafe(text: string, label: string) {
  if (!text) return;
  void navigator.clipboard?.writeText(text);
  emit('notify', `已复制${label}`, 'info');
}

// ==================== TAB 4: Serverless (Turso/D1) & Remote Parquet Lakehouse ====================
const lhProvider = ref<ServerlessOrRemoteParquetRequest['provider']>('turso_libsql');
const lhEndpointUrl = ref('');
const lhAuthToken = ref('');
const lhAccountId = ref('');
const lhDatabaseId = ref('');
const lhSql = ref('SELECT * FROM data LIMIT 100;');
const lhLimit = ref(500);
const lhRunning = ref(false);
const lhError = ref('');
const lhResult = ref<RemoteQueryOutputDto | null>(null);

function applyLakehouseProviderPreset(provider: ServerlessOrRemoteParquetRequest['provider']) {
  lhProvider.value = provider;
  lhError.value = '';
  if (provider === 'turso_libsql') {
    if (!lhEndpointUrl.value) lhEndpointUrl.value = 'https://your-db-org.turso.io';
    if (!lhSql.value || lhSql.value.includes('FROM data')) {
      lhSql.value = 'SELECT name, type FROM sqlite_master ORDER BY type, name LIMIT 100;';
    }
  } else if (provider === 'cloudflare_d1') {
    if (!lhEndpointUrl.value || lhEndpointUrl.value.includes('turso.io')) {
      lhEndpointUrl.value = 'https://api.cloudflare.com/client/v4';
    }
    if (!lhSql.value || lhSql.value.includes('FROM data')) {
      lhSql.value = 'SELECT name, type FROM sqlite_master ORDER BY type, name LIMIT 100;';
    }
  } else if (provider === 'remote_parquet_http') {
    if (!lhEndpointUrl.value || lhEndpointUrl.value.includes('turso.io') || lhEndpointUrl.value.includes('cloudflare.com')) {
      lhEndpointUrl.value = 'https://minio.example.com/warehouse/orders_2026.parquet';
    }
    lhSql.value = 'SELECT * FROM remote_file LIMIT 100;';
  } else {
    if (!lhEndpointUrl.value || lhEndpointUrl.value.includes('turso.io') || lhEndpointUrl.value.includes('cloudflare.com')) {
      lhEndpointUrl.value = 'https://s3.example.com/exports/metrics.csv';
    }
    lhSql.value = 'SELECT * FROM remote_file LIMIT 100;';
  }
}

async function runLakehouseQuery() {
  lhError.value = '';
  if (!lhEndpointUrl.value.trim() && lhProvider.value !== 'cloudflare_d1') {
    lhError.value = '请输入服务端点地址或 S3 / MinIO 远程文件 URL';
    return;
  }
  if (lhProvider.value === 'cloudflare_d1' && (!lhAccountId.value.trim() || !lhDatabaseId.value.trim())) {
    lhError.value = 'Cloudflare D1 直查需要填写 Account ID 与 Database ID';
    return;
  }
  if (!lhSql.value.trim()) {
    lhError.value = '请输入查询 SQL 语句';
    return;
  }
  lhRunning.value = true;
  try {
    lhResult.value = await queryServerlessOrRemoteLakehouse({
      provider: lhProvider.value,
      endpointUrl: lhEndpointUrl.value.trim(),
      authToken: lhAuthToken.value.trim() || null,
      accountId: lhAccountId.value.trim() || null,
      databaseId: lhDatabaseId.value.trim() || null,
      sql: lhSql.value.trim(),
      limit: Math.max(10, Math.min(10000, Number(lhLimit.value) || 500)),
    });
    emit(
      'notify',
      `云端直查完成 (${lhResult.value.provider})：返回 ${lhResult.value.rows.length} 行（${lhResult.value.durationMs} ms）`,
      'info',
    );
  } catch (err) {
    lhError.value = `远程湖仓/Serverless 查询失败：${String(err)}`;
  } finally {
    lhRunning.value = false;
  }
}

function openLakehouseAsResultTab() {
  if (!lhResult.value) return;
  emit('open-virtual-result-tab', {
    title: `云端直查 (${lhResult.value.provider})`,
    columns: lhResult.value.columns,
    rows: lhResult.value.rows,
    format: lhResult.value.provider,
  });
  emit('close');
}

// ==================== Lifecycle Sync ====================
watch(
  () => [props.visible, props.initialTab] as const,
  async ([vis, tab]) => {
    if (!vis) return;
    if (tab) activeTab.value = tab;

    profileProfileId.value = props.initialProfileId || sqlConnections.value[0]?.id || '';
    profileDbName.value = props.initialDbName || getDatabasesFor(profileProfileId.value)[0]?.name || '';
    profileTableName.value =
      props.initialTableName ||
      getTablesFor(profileProfileId.value, profileDbName.value)[0]?.name ||
      '';
    if (props.initialSql && !profileSqlInput.value) {
      profileSqlInput.value = props.initialSql;
    }

    if (props.initialSql && !migSqlInput.value) {
      migSqlInput.value = props.initialSql;
    }
    migProfileId.value = props.initialProfileId || '';
    migDbName.value = props.initialDbName || '';

    initDefaultFederationSources();

    if (hasLocalGridData.value) {
      profileMode.value = 'local';
      runLocalGridProfile();
    } else if (profileProfileId.value) {
      profileMode.value = 'online_table';
      await handleProfileTargetChange('profile');
    }
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card omni-modal-card">
      <!-- Top Header -->
      <div class="modal-header omni-header">
        <div class="omni-title-wrap">
          <span class="omni-title">Pacer 专业数据分析与跨源工作台</span>
          <span class="pill pill-neutral">数据剖析 · 异构联邦 · 迁移评估 · Serverless 湖仓</span>
        </div>
        <button type="button" class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <!-- 4-in-1 Navigation Tabs -->
      <div class="omni-tabs-bar">
        <button
          type="button"
          class="omni-tab-btn"
          :class="{ active: activeTab === 'profiling' }"
          @click="activeTab = 'profiling'"
        >
          <span>数据质量剖析直方图</span>
          <span v-if="profileResult" class="omni-tab-pill">{{ profileResult.columns.length }} 列</span>
        </button>
        <button
          type="button"
          class="omni-tab-btn"
          :class="{ active: activeTab === 'federated' }"
          @click="activeTab = 'federated'"
        >
          <span>跨实例异构联邦 SQL</span>
          <span class="omni-tab-pill">{{ fedSources.length }} 源</span>
        </button>
        <button
          type="button"
          class="omni-tab-btn"
          :class="{ active: activeTab === 'migration' }"
          @click="activeTab = 'migration'"
        >
          <span>异构迁移兼容性评估</span>
          <span v-if="migReport" class="omni-tab-pill">{{ migReport.compatibilityScore }} 分</span>
        </button>
        <button
          type="button"
          class="omni-tab-btn"
          :class="{ active: activeTab === 'lakehouse' }"
          @click="activeTab = 'lakehouse'"
        >
          <span>Serverless &amp; 远程 Parquet 直查</span>
        </button>
      </div>

      <!-- ==================== TAB 1: DATA QUALITY PROFILING ==================== -->
      <div v-if="activeTab === 'profiling'" class="omni-pane">
        <div class="omni-toolbar-card">
          <div class="omni-mode-chips">
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: profileMode === 'local' }"
              @click="profileMode = 'local'; runLocalGridProfile()"
            >
              零延迟本地结果集 ({{ localGridRows.length }} 行)
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: profileMode === 'online_table' }"
              @click="profileMode = 'online_table'; handleProfileTargetChange('profile')"
            >
              在线采样整表
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: profileMode === 'online_sql' }"
              @click="profileMode = 'online_sql'"
            >
              在线采样 SQL 查询
            </button>
          </div>

          <div v-if="profileMode !== 'local'" class="omni-form-row">
            <select
              v-model="profileProfileId"
              class="field"
              style="min-width: 170px"
              @change="handleProfileTargetChange('profile')"
            >
              <option value="">选择数据源</option>
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ getEngineDisplayName(engineKeyOf(c)) }})
              </option>
            </select>
            <select
              v-model="profileDbName"
              class="field"
              style="min-width: 130px"
              @change="handleProfileTargetChange('db')"
            >
              <option value="">选择数据库</option>
              <option v-for="d in getDatabasesFor(profileProfileId)" :key="d.name" :value="d.name">
                {{ d.name }}
              </option>
            </select>
            <select
              v-if="profileMode === 'online_table'"
              v-model="profileTableName"
              class="field"
              style="min-width: 160px; flex: 1"
            >
              <option value="">选择数据表</option>
              <option v-for="t in getTablesFor(profileProfileId, profileDbName)" :key="t.name" :value="t.name">
                {{ t.name }}
              </option>
            </select>
            <select v-model.number="profileSampleLimit" class="field" style="width: 118px">
              <option :value="1000">采样 1,000 行</option>
              <option :value="5000">采样 5,000 行</option>
              <option :value="20000">采样 20,000 行</option>
            </select>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="profileRunning"
              @click="runOnlineProfile"
            >
              {{ profileRunning ? '采样剖析中...' : '执行在线剖析' }}
            </button>
          </div>

          <textarea
            v-if="profileMode === 'online_sql'"
            v-model="profileSqlInput"
            class="field mono"
            rows="2"
            placeholder="输入任意 SELECT 语句用于抽样分析字段空值率、基数、分位数与 Top-10 分布..."
          />
        </div>

        <div v-if="profileError" class="status-banner-error">{{ profileError }}</div>

        <template v-if="profileResult">
          <div class="omni-kpi-strip">
            <div class="omni-kpi">
              <span>剖析对象</span>
              <strong class="mono">{{ profileResult.targetLabel }}</strong>
            </div>
            <div class="omni-kpi">
              <span>采样行数 / 字段数</span>
              <strong>{{ profileResult.sampledRows.toLocaleString() }} 行 · {{ profileOverviewStats.colCount }} 列</strong>
            </div>
            <div class="omni-kpi">
              <span>平均完整度</span>
              <strong style="color: var(--dev)">{{ profileOverviewStats.avgCompleteness }}%</strong>
            </div>
            <div class="omni-kpi">
              <span>高空值字段 (&ge;20%)</span>
              <strong :style="{ color: profileOverviewStats.highNullCols > 0 ? 'var(--prod)' : 'var(--dev)' }">
                {{ profileOverviewStats.highNullCols }} 列
              </strong>
            </div>
            <div class="omni-kpi">
              <span>疑似唯一键 · 耗时</span>
              <strong>{{ profileOverviewStats.uniqueKeyCandidates }} 列 · {{ profileResult.durationMs }} ms</strong>
            </div>
          </div>

          <div class="omni-subbar">
            <input
              v-model="profileSearch"
              class="field"
              style="width: 240px"
              placeholder="搜索字段名、推断类型或数据模式..."
            />
            <div v-if="selectedHistogramFilter" class="omni-drill-bar">
              <span class="mono">
                已选中：{{ selectedHistogramFilter.column }} = {{ selectedHistogramFilter.value }}
              </span>
              <button type="button" class="btn btn-sm btn-primary" @click="drillDownHistogramToConsole">
                下钻生成过滤 SQL
              </button>
            </div>
          </div>

          <div class="omni-profile-grid">
            <div v-for="col in filteredProfileColumns" :key="col.columnName" class="omni-col-card">
              <div class="omni-col-head">
                <div class="omni-col-title-wrap">
                  <strong class="mono">{{ col.columnName }}</strong>
                  <span class="pill pill-neutral mono">{{ col.inferredType }}</span>
                </div>
                <span v-if="col.topPattern" class="omni-pattern-tag" :title="`主模式: ${col.topPattern}`">
                  模式: {{ col.topPattern }}
                </span>
              </div>

              <!-- Null Ratio Bar -->
              <div class="omni-metric-bar-row">
                <div class="omni-metric-bar-labels">
                  <span>空值率 {{ col.nullPct }}% ({{ col.nullCount }} / {{ col.totalRows }})</span>
                  <span>唯一基数 {{ col.distinctCount }} ({{ col.distinctPct }}%)</span>
                </div>
                <div class="omni-progress-track">
                  <div
                    class="omni-progress-fill"
                    :class="col.nullPct >= 30 ? 'tone-danger' : col.nullPct >= 10 ? 'tone-warn' : 'tone-ok'"
                    :style="{ width: `${Math.min(100, Math.max(0, 100 - col.nullPct))}%` }"
                  />
                </div>
              </div>

              <!-- Numeric Quantiles or String Lengths -->
              <div class="omni-stats-chips">
                <template v-if="col.avgValue != null || col.p50Value != null">
                  <span>Min: <b>{{ col.minValue ?? '-' }}</b></span>
                  <span>P50: <b>{{ col.p50Value ?? '-' }}</b></span>
                  <span>P95: <b>{{ col.p95Value ?? '-' }}</b></span>
                  <span>Avg: <b>{{ col.avgValue ?? '-' }}</b></span>
                  <span>Max: <b>{{ col.maxValue ?? '-' }}</b></span>
                </template>
                <template v-else>
                  <span>MinLen: <b>{{ col.minLen ?? '-' }}</b></span>
                  <span>AvgLen: <b>{{ col.avgLen ?? '-' }}</b></span>
                  <span>MaxLen: <b>{{ col.maxLen ?? '-' }}</b></span>
                  <span v-if="col.minValue" class="omni-clip-stat" :title="col.minValue">Min: {{ col.minValue }}</span>
                  <span v-if="col.maxValue" class="omni-clip-stat" :title="col.maxValue">Max: {{ col.maxValue }}</span>
                </template>
              </div>

              <!-- Clickable Top-10 Histogram -->
              <div class="omni-hist-box">
                <div class="omni-hist-title">Top-{{ col.topValues.length }} 频次分布（点击柱条复制过滤条件）</div>
                <div v-if="col.topValues.length === 0" class="omni-muted">全部为空值</div>
                <button
                  v-for="(bin, bIdx) in col.topValues"
                  :key="`${col.columnName}-${bIdx}`"
                  type="button"
                  class="omni-hist-row"
                  :class="{
                    selected:
                      selectedHistogramFilter?.column === col.columnName &&
                      selectedHistogramFilter?.value === bin.label,
                  }"
                  @click="handleClickHistogramBar(col, bin.label)"
                >
                  <span class="omni-hist-label mono" :title="bin.label">{{ bin.label }}</span>
                  <span class="omni-hist-track">
                    <span class="omni-hist-bar" :style="{ width: `${Math.max(4, Math.min(100, bin.pct))}%` }" />
                  </span>
                  <span class="omni-hist-val mono">{{ bin.count }} ({{ bin.pct }}%)</span>
                </button>
              </div>
            </div>
          </div>
        </template>

        <div v-else class="omni-empty-state">
          点击「零延迟本地结果集」瞬时剖析当前结果集，或选择目标连接与表执行在线抽样剖析。
        </div>
      </div>

      <!-- ==================== TAB 2: CROSS-INSTANCE FEDERATED SQL ==================== -->
      <div v-else-if="activeTab === 'federated'" class="omni-pane">
        <div class="omni-toolbar-card">
          <div class="omni-section-head">
            <div>
              <strong>异构数据源别名映射 ({{ fedSources.length }} / 8)</strong>
              <span class="omni-muted" style="margin-left: 8px">
                支持跨 MySQL / PostgreSQL / Oracle / 达梦 / SQL Server 等不同连接拉取并本地关联查询
              </span>
            </div>
            <div style="display: flex; gap: 6px">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="fedSources.length >= 8"
                @click="addFederationSource"
              >
                + 添加数据源别名
              </button>
              <button type="button" class="commercial-chip" @click="applyFederationTemplate('join')">INNER JOIN</button>
              <button type="button" class="commercial-chip" @click="applyFederationTemplate('left_join')">LEFT JOIN</button>
              <button type="button" class="commercial-chip" @click="applyFederationTemplate('union')">UNION ALL</button>
            </div>
          </div>

          <div class="omni-fed-sources">
            <div v-for="(src, idx) in fedSources" :key="src.uid" class="omni-fed-source-row">
              <input
                v-model="src.alias"
                class="field mono"
                style="width: 92px"
                placeholder="别名 t1"
                title="在联邦 SQL 中引用的虚拟表别名"
              />
              <select
                v-model="src.profileId"
                class="field"
                style="min-width: 165px"
                @change="onFedSourceProfileChange(src)"
              >
                <option value="">选择连接</option>
                <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                  {{ c.name }} ({{ getEngineDisplayName(engineKeyOf(c)) }})
                </option>
              </select>
              <input
                v-model="src.dbName"
                :list="`fed-db-list-${src.uid}`"
                class="field mono"
                style="width: 130px"
                placeholder="数据库名"
                @change="onFedSourceDbChange(src)"
              />
              <datalist :id="`fed-db-list-${src.uid}`">
                <option v-for="d in getDatabasesFor(src.profileId)" :key="d.name" :value="d.name" />
              </datalist>
              <input
                v-model="src.tableOrSql"
                :list="`fed-tbl-list-${src.uid}`"
                class="field mono"
                style="flex: 1; min-width: 180px"
                placeholder="表名 或 SELECT ... 子查询"
              />
              <datalist :id="`fed-tbl-list-${src.uid}`">
                <option v-for="t in getTablesFor(src.profileId, src.dbName)" :key="t.name" :value="t.name" />
              </datalist>
              <input
                v-model.number="src.limit"
                type="number"
                min="100"
                max="50000"
                class="field mono"
                style="width: 86px"
                title="该数据源最大抽样行数"
              />
              <button
                type="button"
                class="icon-btn compact"
                :disabled="fedSources.length <= 2"
                title="移除此数据源"
                @click="removeFederationSource(idx)"
              >
                ×
              </button>
            </div>
          </div>

          <textarea
            v-model="fedSql"
            class="field mono omni-sql-area"
            rows="4"
            placeholder="编写跨源标准 SQL，例如：SELECT t1.id, t1.amount, t2.username FROM t1 INNER JOIN t2 ON t1.user_id = t2.id"
          />

          <div class="omni-form-row" style="justify-content: space-between">
            <div style="display: flex; align-items: center; gap: 8px">
              <span class="omni-muted">返回上限</span>
              <select v-model.number="fedLimit" class="field" style="width: 108px">
                <option :value="200">200 行</option>
                <option :value="1000">1,000 行</option>
                <option :value="5000">5,000 行</option>
              </select>
            </div>
            <div style="display: flex; gap: 6px">
              <button
                v-if="fedResult && fedResult.rows.length > 0"
                type="button"
                class="btn btn-sm"
                @click="exportResultCsv(fedResult.columns, fedResult.rows, 'federated-query.csv')"
              >
                导出 CSV
              </button>
              <button
                v-if="fedResult"
                type="button"
                class="btn btn-sm"
                @click="openFederatedAsResultTab"
              >
                打开为下方结果集页签
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="fedRunning"
                @click="runFederatedQuery"
              >
                {{ fedRunning ? '联邦执行中...' : '执行跨实例联邦查询' }}
              </button>
            </div>
          </div>
        </div>

        <div v-if="fedError" class="status-banner-error">{{ fedError }}</div>

        <div v-if="fedResult" class="omni-result-wrap">
          <div class="omni-subbar">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <span class="pill pill-dev">{{ fedResult.rows.length }} 行 · {{ fedResult.durationMs }} ms</span>
              <span
                v-for="(cnt, alias) in fedResult.sourceRowCounts"
                :key="alias"
                class="pill pill-neutral mono"
              >
                {{ alias }}: {{ cnt }} 行
              </span>
              <span class="omni-muted">{{ fedResult.summary }}</span>
            </div>
          </div>
          <div class="omni-table-scroll">
            <table class="designer-table">
              <thead>
                <tr>
                  <th style="width: 42px">#</th>
                  <th v-for="col in fedResult.columns" :key="col">{{ col }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, rIdx) in fedResult.rows.slice(0, 500)" :key="rIdx">
                  <td class="omni-muted">{{ rIdx + 1 }}</td>
                  <td v-for="col in fedResult.columns" :key="col" class="mono omni-td-clip" :title="formatCellShort(row[col])">
                    {{ formatCellShort(row[col]) }}
                  </td>
                </tr>
                <tr v-if="fedResult.rows.length === 0">
                  <td :colspan="Math.max(1, fedResult.columns.length + 1)" class="omni-empty-cell">查询成功，返回 0 行结果</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <div v-else class="omni-empty-state">
          配置 2~8 个跨连接数据源别名并编写标准 JOIN / UNION 联邦 SQL，结果支持一键打开为底部结果集页签。
        </div>
      </div>

      <!-- ==================== TAB 3: MIGRATION COMPATIBILITY ASSESSMENT ==================== -->
      <div v-else-if="activeTab === 'migration'" class="omni-pane">
        <div class="omni-toolbar-card">
          <div class="omni-form-row">
            <div class="omni-inline-field">
              <label>源方言</label>
              <select v-model="migSourceDialect" class="field" style="width: 148px">
                <option v-for="d in MIGRATION_DIALECTS" :key="d.value" :value="d.value">{{ d.label }}</option>
              </select>
            </div>
            <button type="button" class="btn btn-sm" title="互换源/目标方言" @click="swapMigrationDialects">⇄</button>
            <div class="omni-inline-field">
              <label>目标方言</label>
              <select v-model="migTargetDialect" class="field" style="width: 148px">
                <option v-for="d in MIGRATION_DIALECTS" :key="d.value" :value="d.value">{{ d.label }}</option>
              </select>
            </div>
            <div class="omni-inline-field" style="flex: 1">
              <label>关联库上下文（可选）</label>
              <select v-model="migProfileId" class="field">
                <option value="">仅分析下方 SQL / DDL 文本</option>
                <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                  {{ c.name }} ({{ getEngineDisplayName(engineKeyOf(c)) }})
                </option>
              </select>
            </div>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="migRunning"
              @click="runMigrationAssessment"
            >
              {{ migRunning ? '评估分析中...' : '开始兼容性评估' }}
            </button>
          </div>

          <div class="omni-mode-chips">
            <span class="omni-muted">典型迁移示例：</span>
            <button type="button" class="commercial-chip" @click="loadMigrationSample('oracle_pg')">Oracle → PostgreSQL</button>
            <button type="button" class="commercial-chip" @click="loadMigrationSample('mysql_dm')">MySQL → 达梦 DM8</button>
            <button type="button" class="commercial-chip" @click="loadMigrationSample('oracle_ob')">Oracle → OceanBase</button>
          </div>

          <textarea
            v-model="migSqlInput"
            class="field mono omni-sql-area"
            rows="4"
            placeholder="粘贴待评估的 DDL 建表脚本、存储过程片段或业务 SQL 批处理语句..."
          />
        </div>

        <div v-if="migError" class="status-banner-error">{{ migError }}</div>

        <div v-if="migReport" class="omni-mig-body">
          <!-- Score Ring + Summary -->
          <div class="omni-mig-hero">
            <div class="omni-score-ring">
              <svg viewBox="0 0 92 92" width="84" height="84">
                <circle cx="46" cy="46" r="38" fill="none" stroke="var(--bg-control)" stroke-width="8" />
                <circle
                  cx="46"
                  cy="46"
                  r="38"
                  fill="none"
                  :stroke="migScoreStyle.color"
                  stroke-width="8"
                  stroke-linecap="round"
                  :stroke-dasharray="migScoreStyle.circumference"
                  :stroke-dashoffset="migScoreStyle.dashOffset"
                  transform="rotate(-90 46 46)"
                />
                <text x="46" y="49" text-anchor="middle" font-size="19" font-weight="700" :fill="migScoreStyle.color">
                  {{ migScoreStyle.score }}
                </text>
                <text x="46" y="63" text-anchor="middle" font-size="9" fill="var(--text-muted)">兼容得分</text>
              </svg>
            </div>
            <div class="omni-mig-summary-col">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <strong>{{ migReport.sourceDialect.toUpperCase() }} → {{ migReport.targetDialect.toUpperCase() }} 迁移评估报告</strong>
                <span class="pill pill-neutral">共分析 {{ migReport.totalStatements }} 条语句</span>
                <span class="pill pill-prod">阻断 {{ migIssueCounts.error }}</span>
                <span class="pill pill-test">警告 {{ migIssueCounts.warn }}</span>
                <span class="pill pill-dev">提示 {{ migIssueCounts.info }}</span>
              </div>
              <div class="omni-muted">{{ migReport.summary }}</div>
              <div style="display: flex; gap: 6px; margin-top: 4px">
                <button type="button" class="commercial-chip" :class="{ active: migSeverityFilter === 'all' }" @click="migSeverityFilter = 'all'">
                  全部 ({{ migIssueCounts.total }})
                </button>
                <button type="button" class="commercial-chip" :class="{ active: migSeverityFilter === 'error' }" @click="migSeverityFilter = 'error'">
                  仅阻断 ({{ migIssueCounts.error }})
                </button>
                <button type="button" class="commercial-chip" :class="{ active: migSeverityFilter === 'warn' }" @click="migSeverityFilter = 'warn'">
                  仅警告 ({{ migIssueCounts.warn }})
                </button>
                <button type="button" class="commercial-chip" :class="{ active: migSeverityFilter === 'info' }" @click="migSeverityFilter = 'info'">
                  仅提示 ({{ migIssueCounts.info }})
                </button>
              </div>
            </div>
          </div>

          <!-- Issue List -->
          <div class="omni-mig-issues">
            <div v-for="(item, idx) in filteredMigIssues" :key="idx" class="omni-mig-issue-row">
              <span
                class="pill"
                :class="item.severity === 'error' ? 'pill-prod' : item.severity === 'warn' ? 'pill-test' : 'pill-neutral'"
              >
                {{ item.severity.toUpperCase() }}
              </span>
              <span class="mono omni-line-tag">L{{ item.line }}</span>
              <span class="pill pill-neutral">{{ item.category }}</span>
              <code class="omni-construct-tag">{{ item.construct }}</code>
              <span class="omni-issue-msg">{{ item.message }}</span>
              <span class="omni-issue-sug">建议：{{ item.suggestion }}</span>
            </div>
            <div v-if="filteredMigIssues.length === 0" class="omni-empty-cell">
              当前筛选条件下无兼容性冲突项
            </div>
          </div>

          <!-- Left / Right Original vs Rewritten SQL Comparison -->
          <div class="omni-mig-diff-grid">
            <div class="omni-mig-diff-col">
              <div class="omni-diff-head">
                <strong>原方言 SQL ({{ migReport.sourceDialect.toUpperCase() }})</strong>
                <button type="button" class="cell-inline-btn" @click="copyTextSafe(migSqlInput, '原 SQL')">复制</button>
              </div>
              <pre class="omni-code-pre">{{ migSqlInput }}</pre>
            </div>
            <div class="omni-mig-diff-col">
              <div class="omni-diff-head">
                <strong>自动改写目标 SQL ({{ migReport.targetDialect.toUpperCase() }})</strong>
                <div style="display: flex; gap: 6px">
                  <button type="button" class="cell-inline-btn" @click="copyTextSafe(migReport.rewrittenSql, '改写后 SQL')">复制</button>
                  <button type="button" class="btn btn-sm btn-primary" @click="sendRewrittenSqlToConsole">
                    发送到 SQL 编辑器
                  </button>
                </div>
              </div>
              <pre class="omni-code-pre rewritten">{{ migReport.rewrittenSql }}</pre>
            </div>
          </div>
        </div>
        <div v-else class="omni-empty-state">
          选择源与目标数据库方言并输入待迁移脚本，系统将输出兼容分环、逐行语法冲突诊断及自动改写对照。
        </div>
      </div>

      <!-- ==================== TAB 4: SERVERLESS & REMOTE PARQUET LAKEHOUSE ==================== -->
      <div v-else class="omni-pane">
        <div class="omni-toolbar-card">
          <div class="omni-mode-chips">
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: lhProvider === 'turso_libsql' }"
              @click="applyLakehouseProviderPreset('turso_libsql')"
            >
              Turso / LibSQL
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: lhProvider === 'cloudflare_d1' }"
              @click="applyLakehouseProviderPreset('cloudflare_d1')"
            >
              Cloudflare D1
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: lhProvider === 'remote_parquet_http' }"
              @click="applyLakehouseProviderPreset('remote_parquet_http')"
            >
              S3 / MinIO 远程 Parquet
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: lhProvider === 'remote_csv_http' }"
              @click="applyLakehouseProviderPreset('remote_csv_http')"
            >
              远程 CSV (HTTP)
            </button>
          </div>

          <div class="omni-form-row">
            <input
              v-model="lhEndpointUrl"
              class="field mono"
              style="flex: 2; min-width: 240px"
              :placeholder="
                lhProvider === 'turso_libsql'
                  ? 'https://your-db-org.turso.io'
                  : lhProvider === 'cloudflare_d1'
                    ? 'https://api.cloudflare.com/client/v4'
                    : 'https://bucket.s3.amazonaws.com/path/data.parquet（支持预签名 URL）'
              "
            />
            <input
              v-model="lhAuthToken"
              type="password"
              class="field mono"
              style="flex: 1; min-width: 180px"
              placeholder="Bearer Token / API Key（可选）"
            />
          </div>

          <div v-if="lhProvider === 'cloudflare_d1'" class="omni-form-row">
            <input v-model="lhAccountId" class="field mono" style="flex: 1" placeholder="Cloudflare Account ID" />
            <input v-model="lhDatabaseId" class="field mono" style="flex: 1" placeholder="Cloudflare D1 Database UUID" />
          </div>

          <textarea
            v-model="lhSql"
            class="field mono omni-sql-area"
            rows="3"
            placeholder="输入标准查询 SQL（远程 Parquet / CSV 请使用表别名 remote_file）..."
          />

          <div class="omni-form-row" style="justify-content: space-between">
            <div style="display: flex; align-items: center; gap: 8px">
              <span class="omni-muted">返回行数上限</span>
              <select v-model.number="lhLimit" class="field" style="width: 108px">
                <option :value="100">100 行</option>
                <option :value="500">500 行</option>
                <option :value="2000">2,000 行</option>
              </select>
            </div>
            <div style="display: flex; gap: 6px">
              <button
                v-if="lhResult && lhResult.rows.length > 0"
                type="button"
                class="btn btn-sm"
                @click="exportResultCsv(lhResult.columns, lhResult.rows, 'lakehouse-query.csv')"
              >
                导出 CSV
              </button>
              <button
                v-if="lhResult"
                type="button"
                class="btn btn-sm"
                @click="openLakehouseAsResultTab"
              >
                打开为下方结果集页签
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="lhRunning"
                @click="runLakehouseQuery"
              >
                {{ lhRunning ? '直查执行中...' : '执行云端湖仓直查' }}
              </button>
            </div>
          </div>
        </div>

        <div v-if="lhError" class="status-banner-error">{{ lhError }}</div>

        <div v-if="lhResult" class="omni-result-wrap">
          <div class="omni-subbar">
            <span class="pill pill-dev">{{ lhResult.provider }} · {{ lhResult.rows.length }} 行 · {{ lhResult.durationMs }} ms</span>
            <span class="omni-muted">{{ lhResult.summary }}</span>
          </div>
          <div class="omni-table-scroll">
            <table class="designer-table">
              <thead>
                <tr>
                  <th style="width: 42px">#</th>
                  <th v-for="col in lhResult.columns" :key="col">{{ col }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, rIdx) in lhResult.rows.slice(0, 500)" :key="rIdx">
                  <td class="omni-muted">{{ rIdx + 1 }}</td>
                  <td v-for="col in lhResult.columns" :key="col" class="mono omni-td-clip" :title="formatCellShort(row[col])">
                    {{ formatCellShort(row[col]) }}
                  </td>
                </tr>
                <tr v-if="lhResult.rows.length === 0">
                  <td :colspan="Math.max(1, lhResult.columns.length + 1)" class="omni-empty-cell">查询完成，返回 0 行</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <div v-else class="omni-empty-state">
          无需本地建库即可直接查询 Turso / LibSQL、Cloudflare D1 或 S3 / MinIO 远程 Parquet / CSV 数据湖文件。
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.omni-modal-card {
  width: min(1180px, 96vw);
  height: min(840px, 92dvh);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.omni-header {
  flex-shrink: 0;
}

.omni-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.omni-title {
  font-weight: 700;
  font-size: 13.5px;
}

.omni-tabs-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 0 10px;
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
  flex-shrink: 0;
}

.omni-tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  color: var(--text-secondary);
  padding: 6px 12px;
  border-radius: 7px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.omni-tab-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.omni-tab-btn.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
}

.omni-tab-pill {
  font-size: 10.5px;
  padding: 0 6px;
  border-radius: 99px;
  background: var(--bg-control);
  color: var(--text-primary);
}

.omni-pane {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 10px;
  overflow: hidden;
}

.omni-toolbar-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  flex-shrink: 0;
}

.omni-mode-chips {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.omni-form-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.omni-inline-field {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
}

.omni-inline-field label {
  color: var(--text-secondary);
  white-space: nowrap;
}

.omni-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.omni-kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: 8px;
  flex-shrink: 0;
}

.omni-kpi {
  padding: 7px 10px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.omni-kpi span {
  font-size: 11px;
  color: var(--text-muted);
}

.omni-kpi strong {
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.omni-subbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  flex-shrink: 0;
}

.omni-drill-bar {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 3px 8px;
  border-radius: 6px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11.5px;
}

.omni-profile-grid {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(330px, 1fr));
  gap: 10px;
  padding-right: 2px;
}

.omni-col-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.omni-col-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.omni-col-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.omni-pattern-tag {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
  max-width: 125px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.omni-metric-bar-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.omni-metric-bar-labels {
  display: flex;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-secondary);
}

.omni-progress-track {
  height: 6px;
  border-radius: 99px;
  background: var(--bg-control);
  overflow: hidden;
}

.omni-progress-fill {
  height: 100%;
  border-radius: 99px;
}

.omni-progress-fill.tone-ok {
  background: var(--dev);
}

.omni-progress-fill.tone-warn {
  background: var(--test);
}

.omni-progress-fill.tone-danger {
  background: var(--prod);
}

.omni-stats-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 10px;
  font-size: 11px;
  color: var(--text-secondary);
  padding: 5px 8px;
  border-radius: 6px;
  background: var(--bg-raised);
}

.omni-clip-stat {
  max-width: 130px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.omni-hist-box {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.omni-hist-title {
  font-size: 10.5px;
  color: var(--text-muted);
  margin-bottom: 2px;
}

.omni-hist-row {
  display: grid;
  grid-template-columns: 105px 1fr 78px;
  align-items: center;
  gap: 6px;
  width: 100%;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-primary);
  padding: 2px 4px;
  border-radius: 4px;
  cursor: pointer;
  text-align: left;
  font-size: 11px;
}

.omni-hist-row:hover {
  background: var(--bg-hover);
}

.omni-hist-row.selected {
  background: var(--accent-soft);
  border-color: var(--accent);
}

.omni-hist-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.omni-hist-track {
  height: 8px;
  border-radius: 4px;
  background: var(--bg-control);
  overflow: hidden;
  display: block;
}

.omni-hist-bar {
  display: block;
  height: 100%;
  border-radius: 4px;
  background: var(--accent);
}

.omni-hist-val {
  text-align: right;
  font-size: 10.5px;
  color: var(--text-secondary);
}

.omni-fed-sources {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 150px;
  overflow-y: auto;
}

.omni-fed-source-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.omni-sql-area {
  width: 100%;
  font-size: 12px;
  resize: vertical;
}

.omni-result-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.omni-table-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
}

.omni-td-clip {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.omni-mig-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  overflow-y: auto;
}

.omni-mig-hero {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  flex-shrink: 0;
}

.omni-score-ring {
  flex-shrink: 0;
}

.omni-mig-summary-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 12px;
}

.omni-mig-issues {
  max-height: 155px;
  overflow-y: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
  padding: 6px 8px;
  display: flex;
  flex-direction: column;
  gap: 5px;
  flex-shrink: 0;
}

.omni-mig-issue-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
  padding: 4px 6px;
  border-radius: 6px;
  background: var(--bg-raised);
}

.omni-line-tag {
  font-size: 10.5px;
  color: var(--text-muted);
}

.omni-construct-tag {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--bg-control);
}

.omni-issue-msg {
  color: var(--text-primary);
}

.omni-issue-sug {
  color: var(--dev);
  font-size: 11px;
}

.omni-mig-diff-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  flex: 1;
  min-height: 170px;
}

.omni-mig-diff-col {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
  overflow: hidden;
  min-height: 0;
}

.omni-diff-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 10px;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border-subtle);
  font-size: 11.5px;
}

.omni-code-pre {
  margin: 0;
  padding: 8px 10px;
  flex: 1;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}

.omni-code-pre.rewritten {
  background: color-mix(in srgb, var(--dev) 5%, var(--bg-editor));
}

.omni-empty-state {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: 28px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  color: var(--text-muted);
  font-size: 12.5px;
}

.omni-empty-cell {
  text-align: center;
  padding: 18px !important;
  color: var(--text-muted);
}

.omni-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 820px) {
  .omni-mig-diff-grid {
    grid-template-columns: 1fr;
  }
}
</style>
