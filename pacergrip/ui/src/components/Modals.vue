<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue';
import { useI18n } from '../i18n';
import {
  discoverDbeaver,
  generateCloudAuthToken,
  getDirectConfig,
  getHybridProxyInfo,
  getLocalDriverBadgeInfo,
  getPacerManagedInfo,
  inspectPacerBundle,
  isNativeRuntime,
  isServerProxiedProfile,
  listDatabasesDraft,
  localDriversOverview,
  normalizeLocalDbType,
  parseLocalSshConfig,
  parsePacerError,
  pickCertificateOrKeyFile,
  pickDbeaverFolder,
  pickDbeaverImportFile,
  pickDirectoryToMount,
  pickPacerBundleFile,
  testConnectionDraft,
  type ConnectionDraft,
  type ConnectionOptionsConfig,
  type ConnectionProfile,
  type DatabaseMeta,
  type DbeaverDiscoveryItem,
  type EnvLevel,
  type LocalDriverEngineBindingDto,
  type LocalDriverJarDto,
  type LocalDriverOverviewDto,
  type LocalDriverOverrideMode,
  type PacerSessionDto,
  type PortableBundleInspectDto,
  type ProjectDraft,
  type RiskLevel,
  type SshConfigHostEntryDto,
  type SshJumpHop,
  type SshTunnelConfig,
  type SslConfig,
  type WorkspaceProject,
} from '../api/ipc';
import type { GridMutationPreviewPayload } from './ResultGrid.vue';
import {
  buildSshTunnelCommand,
  clearVisibleSchemasPattern,
  formatBytes,
  getSelectedSchemaNames,
  invertVisibleSchemasPattern,
  isAllSchemasChecked,
  isAllSchemasIndeterminate,
  isDefaultSchemaChecked,
  isSchemaSelected,
  selectAllVisibleSchemasPattern,
  substituteSqlParameters,
  toggleAllSchemasPattern,
  toggleDefaultSchemaPattern,
  toggleSingleSchemaPattern,
  type SqlParamToken,
  type SqlParamValueSpec,
} from '../utils/sqlTools';
import {
  IS_MAC,
  SHORTCUT_ACTIONS,
  SHORTCUT_CATEGORY_LABELS,
  eventToCombo,
  formatComboDisplay,
  useKeymap,
  type ShortcutActionDef,
  type ShortcutActionId,
  type ShortcutCategory,
} from '../utils/keymap';
import {
  LIVE_TEMPLATE_CATEGORY_LABELS,
  formatTemplatePreview,
  useLiveTemplates,
  type LiveTemplateCategory,
  type SqlLiveTemplate,
} from '../utils/liveTemplates';

export type ActiveModalKind =
  | 'none'
  | 'connection'
  | 'project'
  | 'grid-sql'
  | 'import'
  | 'encoding'
  | 'danger'
  | 'params'
  | 'search'
  | 'password'
  | 'shortcuts'
  | 'unsaved';

export interface EncodingModalContext {
  title: string;
  path: string | null;
  encoding: string;
  hasBom: boolean;
  lineEnding: 'CRLF' | 'LF';
  lineCount: number;
  byteSize: number;
}

export interface DangerModalContext {
  profileName: string;
  env: EnvLevel;
  dbName: string;
  sql: string;
  warnings: Array<{
    code: string;
    level: RiskLevel;
    message: string;
  }>;
}

export interface ParamModalContext {
  profileName: string;
  dbName: string;
  statements: string[];
  params: SqlParamToken[];
}

export interface SearchEverywhereItem {
  id: string;
  category: 'action' | 'connection' | 'table' | 'tab' | 'md-block';
  label: string;
  detail: string;
  badge: string;
  payload?: unknown;
}

interface SavedConnTemplate {
  name: string;
  dbType: string;
  connectionType: 'default' | 'socket' | 'urlOnly';
  host: string;
  port: string;
  database: string;
  username: string;
  jdbcUrl: string;
  sslMode: string;
}

const props = defineProps<{
  activeModal: ActiveModalKind;
  projects: WorkspaceProject[];
  activeProjectId: string;
  editingProject: WorkspaceProject | null;
  editingProfile: ConnectionProfile | null;
  editingProfileDatabases?: DatabaseMeta[];
  gridSqlContext: GridMutationPreviewPayload | null;
  encodingContext: EncodingModalContext | null;
  dangerContext: DangerModalContext | null;
  paramContext?: ParamModalContext | null;
  passwordProfile: ConnectionProfile | null;
  unsavedContext?: { title: string; path: string | null } | null;
  searchItems: SearchEverywhereItem[];
  exportedJson: string;
  shortcutsInitialTab?: 'keymap' | 'templates';
  maxRowsLimit?: number | null;
  engineKey?: string;
  connections?: ConnectionProfile[];
  pacerSession?: PacerSessionDto | null;
  localDriversVersion?: number;
  connHealthByProfile?: Record<
    string,
    { status: 'ok' | 'error' | 'testing'; message?: string; latencyMs?: number }
  >;
  busy: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'open-pacer-server', section?: 'overview' | 'drivers'): void;
  (e: 'open-local-drivers', dbType?: string): void;
  (e: 'save-project', draft: ProjectDraft): void;
  (e: 'delete-project', projectId: string): void;
  (e: 'execute-grid-sql', payload: GridMutationPreviewPayload, editedSql: string): void;
  (e: 'save-connection', draft: ConnectionDraft, password: string | null, closeAfter: boolean): void;
  (e: 'select-edit-profile', profile: ConnectionProfile): void;
  (e: 'new-edit-profile'): void;
  (e: 'duplicate-edit-profile', profile: ConnectionProfile): void;
  (e: 'delete-edit-profile', profile: ConnectionProfile): void;
  (e: 'import-dbeaver-path', path: string, includePasswords: boolean): void;
  (e: 'import-dbeaver-text', text: string): void;
  (e: 'export-dbeaver-json'): void;
  (e: 'export-dbeaver-dbp', includePasswords: boolean): void;
  (e: 'export-dbeaver-folder', includePasswords: boolean): void;
  (e: 'export-connections-xlsx', includePasswords: boolean): void;
  (e: 'export-pacer-bundle', includePasswords: boolean, passphrase: string): void;
  (e: 'import-pacer-bundle', path: string, passphrase: string, mergeMode: 'merge' | 'replace'): void;
  (e: 'test-profile-result', profileId: string, ok: boolean, message: string, latencyMs?: number): void;
  (e: 'reload-encoding', encoding: string): void;
  (e: 'convert-encoding', encoding: string, hasBom: boolean, lineEnding: 'CRLF' | 'LF'): void;
  (e: 'confirm-danger'): void;
  (e: 'confirm-params', boundStatements: string[]): void;
  (e: 'run-params-raw', rawStatements: string[]): void;
  (e: 'submit-password', profileId: string, password: string): void;
  (e: 'select-search-item', item: SearchEverywhereItem): void;
  (e: 'unsaved-save-close'): void;
  (e: 'unsaved-discard-close'): void;
  (e: 'notify', message: string): void;
}>();

const { t, locale } = useI18n();

const ENGINE_OPTIONS = [
  { value: 'tiDb', label: 'TiDB', badge: 'TiDB', defaultPort: 4000, scheme: 'jdbc:mysql' },
  { value: 'mySql', label: 'MySQL', badge: 'MySQL', defaultPort: 3306, scheme: 'jdbc:mysql' },
  { value: 'mariaDb', label: 'MariaDB', badge: 'MariaDB', defaultPort: 3306, scheme: 'jdbc:mariadb' },
  { value: 'postgreSql', label: 'PostgreSQL', badge: 'PG', defaultPort: 5432, scheme: 'jdbc:postgresql' },
  { value: 'oceanBase', label: 'OceanBase (MySQL 模式)', badge: 'OB', defaultPort: 2881, scheme: 'jdbc:oceanbase' },
  { value: 'sqlite', label: 'SQLite (本地嵌入式)', badge: 'SQLite', defaultPort: null, scheme: 'jdbc:sqlite' },
  { value: 'redis', label: 'Redis (原生直连)', badge: 'Redis', defaultPort: 6379, scheme: 'redis' },
  { value: 'kingbase', label: '人大金仓 KingbaseES', badge: 'KB', defaultPort: 54321, scheme: 'jdbc:kingbase8' },
  { value: 'openGauss', label: 'openGauss', badge: 'OG', defaultPort: 5432, scheme: 'jdbc:opengauss' },
  { value: 'oracle', label: 'Oracle（推荐服务端代理）', badge: 'ORA', defaultPort: 1521, scheme: 'jdbc:oracle:thin:@/' },
  { value: 'dameng', label: '达梦 Dameng DM8（推荐服务端代理）', badge: 'DM8', defaultPort: 5236, scheme: 'jdbc:dm' },
  { value: 'mongoDb', label: 'MongoDB (原生直连 / 服务端代理)', badge: 'Mongo', defaultPort: 27017, scheme: 'mongodb' },
  { value: 'duckDb', label: 'DuckDB (本地 Parquet/CSV/JSON 分析)', badge: 'DuckDB', defaultPort: null, scheme: 'duckdb' },
  { value: 'elasticsearch', label: 'Elasticsearch / OpenSearch', badge: 'ES', defaultPort: 9200, scheme: 'http' },
  { value: 'sqlServer', label: 'SQL Server', badge: 'MSSQL', defaultPort: 1433, scheme: 'jdbc:sqlserver' },
  { value: 'clickHouse', label: 'ClickHouse', badge: 'CH', defaultPort: 8123, scheme: 'jdbc:clickhouse' },
];

const COLOR_OPTIONS = [
  { value: '', label: '无颜色 (No color)', env: null as EnvLevel | null },
  { value: '#22C55E', label: '绿色 · DEV 开发', env: 'DEV' as EnvLevel },
  { value: '#F59E0B', label: '琥珀色 · UAT / TEST', env: 'TEST' as EnvLevel },
  { value: '#EF4444', label: '红色 · PROD 生产', env: 'PROD' as EnvLevel },
  { value: '#3B82F6', label: '蓝色 · 默认', env: null as EnvLevel | null },
  { value: '#A855F7', label: '紫色 · 备库/只读', env: null as EnvLevel | null },
  { value: '#06B6D4', label: '青色 · 数据分析/数仓', env: null as EnvLevel | null },
  { value: '#EC4899', label: '玫瑰红 · 核心业务线', env: null as EnvLevel | null },
];

const ENCODING_OPTIONS = [
  { value: 'UTF-8', label: 'UTF-8（推荐 · 无 BOM）', hasBom: false },
  { value: 'UTF-8 BOM', label: 'UTF-8 with BOM（兼容 Excel / Windows 记事本）', hasBom: true },
  { value: 'GBK', label: 'GBK / GB18030（中文旧版 SQL / Windows 经典编码）', hasBom: false },
  { value: 'UTF-16 LE', label: 'UTF-16 LE（Windows Unicode 导出常见）', hasBom: true },
  { value: 'UTF-16 BE', label: 'UTF-16 BE', hasBom: true },
  { value: 'Windows-1252', label: 'Windows-1252 / Latin-1', hasBom: false },
];

// ==================== 1. Connection Settings Dialog State ====================
const connTab = ref<'general' | 'options' | 'ssh' | 'schemas' | 'advanced'>('general');
const showCommentBox = ref(false);
const commentExpanded = ref(false);
const showPasswordPlain = ref(false);
const showSslKeyPasswordPlain = ref(false);
const cloudRegion = ref('us-east-1');
const cloudAccessKeyId = ref('');
const cloudSecretAccessKey = ref('');
const cloudTokenBusy = ref(false);
const cloudTokenMsg = ref('');

const OLAP_QUICK_PRESETS = [
  { key: 'doris', label: 'Apache Doris', dbType: 'mySql', port: '9030', namePrefix: 'Doris 数仓', note: 'MySQL 协议直连 FE (默认 9030)' },
  { key: 'starrocks', label: 'StarRocks', dbType: 'mySql', port: '9030', namePrefix: 'StarRocks 数仓', note: 'MySQL 协议直连 FE (默认 9030)' },
  { key: 'trino', label: 'Trino / Presto', dbType: 'oracle', port: '8080', namePrefix: 'Trino 查询引擎', note: '推荐在驱动中心一键下载 trino-jdbc' },
  { key: 'hive', label: 'Apache Hive', dbType: 'oracle', port: '10000', namePrefix: 'Hive 数仓', note: '通过本地 JDBC / 服务端代理连接' },
  { key: 'db2', label: 'IBM DB2', dbType: 'oracle', port: '50000', namePrefix: 'IBM DB2', note: '推荐在驱动中心一键下载 DB2 JCC 驱动' },
];

function applyOlapQuickPreset(presetKey: string) {
  const preset = OLAP_QUICK_PRESETS.find((p) => p.key === presetKey);
  if (!preset) return;
  connForm.dbType = preset.dbType;
  connForm.port = preset.port;
  if (!connForm.name.trim()) {
    connForm.name = preset.namePrefix;
  }
  connForm.color = '#06B6D4';
  emit('notify', `已应用 ${preset.label} 预设（端口 ${preset.port}）：${preset.note}`);
}

async function handleGenerateCloudAuthTokenTest() {
  if (!connForm.cloudAuthType) return;
  cloudTokenBusy.value = true;
  cloudTokenMsg.value = '';
  try {
    const res = await generateCloudAuthToken({
      provider: connForm.cloudAuthType,
      host: connForm.host.trim() || '127.0.0.1',
      port: Number(connForm.port) || 3306,
      username: connForm.username.trim() || 'db_user',
      region: cloudRegion.value.trim() || 'us-east-1',
      accessKeyId: cloudAccessKeyId.value.trim() || undefined,
      secretAccessKey: cloudSecretAccessKey.value.trim() || undefined,
    });
    if (res.token) {
      connForm.password = res.token;
    }
    cloudTokenMsg.value = `${res.summary}（有效期约 ${Math.round(res.expiresInSecs / 60)} 分钟，已自动填入密码框）`;
    emit('notify', '云数据库动态短期令牌已签发并填充至本次连接密码');
  } catch (err) {
    cloudTokenMsg.value = `签发失败: ${String(err)}`;
  } finally {
    cloudTokenBusy.value = false;
  }
}
const urlExpanded = ref(false);
const startupExpanded = ref(false);
const schemaPatternExpanded = ref(false);
const objectFilterExpanded = ref(false);
const testingDraft = ref(false);
const testResult = ref<{
  ok: boolean;
  text: string;
  proxyHint?: boolean;
  matchedInstanceId?: number | null;
} | null>(null);
const bannerExpanded = ref(false);
const fetchedSchemas = ref<DatabaseMeta[]>([]);
const loadingSchemas = ref(false);
const schemaSearchText = ref('');
const templates = ref<SavedConnTemplate[]>(loadTemplates());

interface SavedSshConfigProfile {
  name: string;
  host: string;
  port: string;
  username: string;
  authType: 'PASSWORD' | 'KEY_PAIR' | 'AGENT';
  keyFile: string;
  localPort: string;
}

function loadSavedSshProfiles(): SavedSshConfigProfile[] {
  try {
    const raw = localStorage.getItem('pacer.sshConfigs.v1');
    return raw ? (JSON.parse(raw) as SavedSshConfigProfile[]) : [];
  } catch {
    return [];
  }
}

const savedSshProfiles = ref<SavedSshConfigProfile[]>(loadSavedSshProfiles());
const localSshConfigHosts = ref<SshConfigHostEntryDto[]>([]);
const loadingSshConfig = ref(false);

function loadTemplates(): SavedConnTemplate[] {
  try {
    const raw = localStorage.getItem('pacergrip.connTemplates');
    return raw ? (JSON.parse(raw) as SavedConnTemplate[]) : [];
  } catch {
    return [];
  }
}

const connForm = reactive<{
  id: string | null;
  projectId: string;
  name: string;
  color: string;
  comment: string;
  dbType: string;
  connectionType: 'default' | 'socket' | 'urlOnly';
  host: string;
  port: string;
  socketPath: string;
  authType: 'userPassword' | 'noAuth';
  username: string;
  password: string;
  passwordSaveMode: 'forever' | 'session' | 'never';
  hasSavedPassword: boolean;
  database: string;
  jdbcUrl: string;
  env: EnvLevel;
  readOnly: boolean;
  // Options
  transactionControl: 'auto' | 'manual';
  switchSchema: 'automatic' | 'manual';
  timeZone: string;
  singleSessionMode: boolean;
  keepAliveEnabled: boolean;
  keepAliveSec: string;
  autoDisconnectEnabled: boolean;
  autoDisconnectSec: string;
  queryTimeoutSec: string;
  startupScript: string;
  autoSync: boolean;
  introspectionLevel: 'auto' | 'level1' | 'level2' | 'level3';
  // SSH
  sshEnabled: boolean;
  sshConfigName: string;
  sshHost: string;
  sshPort: string;
  sshUser: string;
  sshAuthType: 'PASSWORD' | 'KEY_PAIR' | 'AGENT';
  sshKeyFile: string;
  sshPassword: string;
  sshPassphrase: string;
  sshLocalPort: string;
  sshJumpHosts: SshJumpHop[];
  useSshAgent: boolean;
  sshKeepaliveSecs: string;
  proxyUrl: string;
  cloudAuthType: string;
  // SSL
  sslEnabled: boolean;
  sslMode: string;
  sslCaCert: string;
  sslUseIdeTruststore: boolean;
  sslUseSystemTruststore: boolean;
  sslClientCert: string;
  sslClientKey: string;
  sslClientKeyPassword: string;
  sslClientKeyPwdSaveMode: 'forever' | 'session' | 'never';
  // Schemas
  schemaPattern: string;
  objectFilter: string;
  advancedProps: Array<{ key: string; value: string }>;
  // Pacer Server Proxy Routing
  useServerProxy: boolean;
  pacerInstanceId: number | null;
  // Local External Driver Override (JDBC / ODBC)
  driverOverrideMode: LocalDriverOverrideMode;
  externalDriverJar: string;
  externalDriverClass: string;
  odbcDriverName: string;
  odbcConnectionString: string;
}>({
  id: null,
  projectId: '',
  name: '',
  color: '',
  comment: '',
  dbType: 'tiDb',
  connectionType: 'default',
  host: '127.0.0.1',
  port: '4000',
  socketPath: '',
  authType: 'userPassword',
  username: 'root',
  password: '',
  passwordSaveMode: 'forever',
  hasSavedPassword: false,
  database: '',
  jdbcUrl: 'jdbc:mysql://127.0.0.1:4000',
  env: 'DEV',
  readOnly: false,
  transactionControl: 'auto',
  switchSchema: 'automatic',
  timeZone: '',
  singleSessionMode: false,
  keepAliveEnabled: false,
  keepAliveSec: '60',
  autoDisconnectEnabled: false,
  autoDisconnectSec: '300',
  queryTimeoutSec: '',
  startupScript: '',
  autoSync: true,
  introspectionLevel: 'auto',
  sshEnabled: false,
  sshConfigName: '',
  sshHost: '',
  sshPort: '22',
  sshUser: '',
  sshAuthType: 'PASSWORD',
  sshKeyFile: '',
  sshPassword: '',
  sshPassphrase: '',
  sshLocalPort: '',
  sshJumpHosts: [],
  useSshAgent: false,
  sshKeepaliveSecs: '30',
  proxyUrl: '',
  cloudAuthType: '',
  sslEnabled: false,
  sslMode: 'verify_identity',
  sslCaCert: '',
  sslUseIdeTruststore: true,
  sslUseSystemTruststore: true,
  sslClientCert: '',
  sslClientKey: '',
  sslClientKeyPassword: '',
  sslClientKeyPwdSaveMode: 'forever',
  schemaPattern: '',
  objectFilter: '',
  advancedProps: [],
  useServerProxy: false,
  pacerInstanceId: null,
  driverOverrideMode: 'auto',
  externalDriverJar: '',
  externalDriverClass: '',
  odbcDriverName: '',
  odbcConnectionString: '',
});

const isSqliteEngine = computed(() => connForm.dbType === 'sqlite' || connForm.dbType === 'duckDb');
const isRedisEngine = computed(() => connForm.dbType === 'redis');
const isPacerConnected = computed(() => Boolean(props.pacerSession?.connected));
const isServerRecommendedEngine = computed(() =>
  ['oracle', 'dameng'].includes(connForm.dbType),
);
const supportsLocalExternalDriver = computed(
  () => !isSqliteEngine.value && !isRedisEngine.value && connForm.dbType !== 'mongoDb',
);
const canonicalConnDbType = computed(() => normalizeLocalDbType(connForm.dbType));

const localDriverOverview = ref<LocalDriverOverviewDto | null>(null);
const localOdbcManualInput = ref(false);

async function loadLocalDriverOverview() {
  if (!isNativeRuntime()) return;
  try {
    localDriverOverview.value = await localDriversOverview();
  } catch {
    // Non-fatal in pure browser or older runtime
  }
}

const currentGlobalEngineBinding = computed<LocalDriverEngineBindingDto | null>(() => {
  const list = localDriverOverview.value?.engines ?? [];
  const target = canonicalConnDbType.value;
  if (!target) return null;
  return list.find((e) => normalizeLocalDbType(e.dbType) === target) ?? null;
});

const currentEngineHasBuiltin = computed(() => {
  if (currentGlobalEngineBinding.value) {
    return currentGlobalEngineBinding.value.hasBuiltinDirect;
  }
  return !['oracle', 'dameng', 'mongoDb'].includes(connForm.dbType);
});

const hasConfiguredLocalExternal = computed(() => {
  if (!supportsLocalExternalDriver.value) return false;
  if (connForm.driverOverrideMode === 'jdbc' || connForm.driverOverrideMode === 'odbc') {
    return true;
  }
  if (connForm.driverOverrideMode === 'auto' && currentGlobalEngineBinding.value) {
    const b = currentGlobalEngineBinding.value;
    return (b.mode === 'jdbc' || b.mode === 'odbc') && b.status === 'READY';
  }
  return false;
});

const globalBindingSummaryText = computed(() => {
  const b = currentGlobalEngineBinding.value;
  if (!b) {
    return currentEngineHasBuiltin.value
      ? '当前全局：使用客户端内置直连通道'
      : '当前全局尚未配置本地外置驱动，可在「本地驱动目录」中放入官方 JDBC (.jar) 或选用系统 ODBC 驱动';
  }
  if (b.mode === 'jdbc') {
    return `当前全局：本地 JDBC 接管${b.jarFileName ? ` (${b.jarFileName})` : ''}${b.status !== 'READY' && b.statusMessage ? ` · ${b.statusMessage}` : ''}`;
  }
  if (b.mode === 'odbc') {
    return `当前全局：本地 ODBC 接管${b.odbcDriverName ? ` (${b.odbcDriverName})` : ''}${b.status !== 'READY' && b.statusMessage ? ` · ${b.statusMessage}` : ''}`;
  }
  return b.hasBuiltinDirect
    ? '当前全局：内置直连（可在「本地驱动目录」统一切换为外置 JDBC / ODBC）'
    : '当前全局尚未配置外置驱动（请点击右侧「管理本地驱动目录」配置 JDBC / ODBC，或切换至 Pacer 服务端纳管代理）';
});

function localJarMatchesConnEngine(jar: LocalDriverJarDto): boolean {
  const target = canonicalConnDbType.value;
  if (!target) return false;
  if (jar.boundDbTypes.some((t) => normalizeLocalDbType(t) === target)) return true;
  return jar.detectedDrivers.some((d) =>
    d.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target),
  );
}

const sortedLocalJarsForConn = computed<LocalDriverJarDto[]>(() => {
  const jars = localDriverOverview.value?.jars ?? [];
  return [...jars].sort((a, b) => {
    const am = localJarMatchesConnEngine(a) ? 1 : 0;
    const bm = localJarMatchesConnEngine(b) ? 1 : 0;
    if (am !== bm) return bm - am;
    return a.fileName.localeCompare(b.fileName);
  });
});

const selectedLocalJarClasses = computed<string[]>(() => {
  const jarName = connForm.externalDriverJar.trim();
  if (!jarName) return [];
  const jar = (localDriverOverview.value?.jars ?? []).find((j) => j.fileName === jarName);
  if (!jar) return [];
  const target = canonicalConnDbType.value;
  return [...jar.detectedDrivers]
    .sort((a, b) => {
      const am = a.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target) ? 1 : 0;
      const bm = b.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target) ? 1 : 0;
      return bm - am;
    })
    .map((d) => d.className);
});

const discoveredOdbcDrivers = computed(() => localDriverOverview.value?.env.odbcDrivers ?? []);

function onConnDriverOverrideModeChange() {
  if (connForm.driverOverrideMode === 'jdbc' && !connForm.externalDriverJar) {
    const preferred =
      currentGlobalEngineBinding.value?.jarFileName ||
      sortedLocalJarsForConn.value.find((j) => localJarMatchesConnEngine(j))?.fileName ||
      '';
    if (preferred) {
      onConnLocalJarChange(preferred);
    }
  } else if (connForm.driverOverrideMode === 'odbc' && !connForm.odbcDriverName) {
    const preferred =
      currentGlobalEngineBinding.value?.odbcDriverName ||
      discoveredOdbcDrivers.value.find((d) =>
        d.name.toLowerCase().includes(canonicalConnDbType.value),
      )?.name ||
      '';
    if (preferred) {
      connForm.odbcDriverName = preferred;
    }
  }
}

function onConnLocalJarChange(jarFileName: string) {
  connForm.externalDriverJar = jarFileName;
  if (!jarFileName) {
    connForm.externalDriverClass = '';
    return;
  }
  const classes = selectedLocalJarClasses.value;
  if (classes.length > 0) {
    connForm.externalDriverClass = classes[0];
  }
}

interface PacerManagedOption {
  instanceId: number;
  name: string;
  dbType: string;
  env: EnvLevel;
  host: string;
  port: number | null;
  database: string;
  profile: ConnectionProfile;
}

const pacerManagedOptions = computed<PacerManagedOption[]>(() => {
  const list: PacerManagedOption[] = [];
  for (const c of props.connections ?? []) {
    const info = getPacerManagedInfo(c);
    if (!info) continue;
    list.push({
      instanceId: info.instanceId,
      name: c.name,
      dbType: normalizeDbTypeString(c.dbType),
      env: c.env,
      host: c.fingerprint.host ?? '',
      port: c.fingerprint.port ?? null,
      database: c.fingerprint.database ?? '',
      profile: c,
    });
  }
  const curType = connForm.dbType.toLowerCase();
  const curHost = connForm.host.trim().toLowerCase();
  return list.sort((a, b) => {
    const aTypeMatch = a.dbType.toLowerCase() === curType ? 2 : 0;
    const bTypeMatch = b.dbType.toLowerCase() === curType ? 2 : 0;
    const aHostMatch = curHost && a.host.toLowerCase() === curHost ? 1 : 0;
    const bHostMatch = curHost && b.host.toLowerCase() === curHost ? 1 : 0;
    return bTypeMatch + bHostMatch - (aTypeMatch + aHostMatch);
  });
});

const bestMatchingManagedInstance = computed<PacerManagedOption | null>(() => {
  const curType = connForm.dbType.toLowerCase();
  const curHost = connForm.host.trim().toLowerCase();
  const exact = pacerManagedOptions.value.find(
    (item) => item.dbType.toLowerCase() === curType && curHost && item.host.toLowerCase() === curHost,
  );
  if (exact) return exact;
  return pacerManagedOptions.value.find((item) => item.dbType.toLowerCase() === curType) ?? null;
});

const selectedManagedOption = computed<PacerManagedOption | null>(() => {
  if (!connForm.pacerInstanceId) return null;
  return pacerManagedOptions.value.find((o) => o.instanceId === connForm.pacerInstanceId) ?? null;
});

function applyManagedOptionDefaultsIfEmpty(opt: PacerManagedOption) {
  if (!connForm.name.trim()) {
    connForm.name = `${opt.name} (代理)`;
  }
  if (!connForm.id && opt.dbType) {
    connForm.dbType = opt.dbType;
    if (opt.host) connForm.host = opt.host;
    if (opt.port) connForm.port = String(opt.port);
    if (opt.database) connForm.database = opt.database;
    connForm.env = opt.env;
    syncUrlFromFields();
  }
}

function switchToServerProxy(preferredInstanceId?: number | null) {
  connForm.useServerProxy = true;
  const targetId =
    (preferredInstanceId && preferredInstanceId > 0 ? preferredInstanceId : null) ??
    connForm.pacerInstanceId ??
    bestMatchingManagedInstance.value?.instanceId ??
    pacerManagedOptions.value[0]?.instanceId ??
    null;
  connForm.pacerInstanceId = targetId;
  const chosen = pacerManagedOptions.value.find((o) => o.instanceId === targetId);
  if (chosen) {
    applyManagedOptionDefaultsIfEmpty(chosen);
  }
}

function onSelectPacerInstance(rawValue: string) {
  const num = Number(rawValue);
  connForm.pacerInstanceId = Number.isFinite(num) && num > 0 ? num : null;
  if (connForm.pacerInstanceId) {
    const chosen = pacerManagedOptions.value.find((o) => o.instanceId === connForm.pacerInstanceId);
    if (chosen) {
      applyManagedOptionDefaultsIfEmpty(chosen);
    }
  }
}

async function handleOneClickProxyRetry() {
  switchToServerProxy(testResult.value?.matchedInstanceId ?? null);
  if (!connForm.pacerInstanceId) {
    emit('notify', '请先在下方选择要绑定的 Pacer 服务端纳管实例');
    return;
  }
  await runInlineTestConnection();
}

function normalizeDbTypeString(dbType: string | Record<string, string>): string {
  if (typeof dbType === 'string') return dbType;
  return Object.values(dbType)[0] ?? 'mySql';
}

function buildUrlFromFields(): string {
  const h = connForm.host.trim() || 'localhost';
  const p = connForm.port.trim();
  const db = connForm.database.trim();
  const portPart = p ? `:${p}` : '';
  const dbPart = db ? `/${db}` : '';

  let base = '';
  if (connForm.dbType === 'sqlite') {
    base = `jdbc:sqlite:${db}`;
  } else if (connForm.dbType === 'oracle') {
    base = `jdbc:oracle:thin:@//${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'sqlServer') {
    base = db ? `jdbc:sqlserver://${h}${portPart};databaseName=${db}` : `jdbc:sqlserver://${h}${portPart}`;
  } else if (connForm.dbType === 'postgreSql') {
    base = `jdbc:postgresql://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'mariaDb') {
    base = `jdbc:mariadb://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'oceanBase') {
    base = `jdbc:oceanbase://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'kingbase') {
    base = `jdbc:kingbase8://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'openGauss') {
    base = `jdbc:opengauss://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'dameng') {
    base = `jdbc:dm://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'clickHouse') {
    base = `jdbc:clickhouse://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'mongoDb') {
    base = `mongodb://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'duckDb') {
    base = `duckdb:${db || ':memory:'}`;
  } else if (connForm.dbType === 'elasticsearch') {
    const scheme = connForm.sslEnabled ? 'https' : 'http';
    base = `${scheme}://${h}${portPart}${dbPart}`;
  } else if (connForm.dbType === 'redis') {
    const scheme = connForm.sslEnabled ? 'rediss' : 'redis';
    base = `${scheme}://${h}${portPart}${dbPart}`;
  } else {
    // TiDB and MySQL both use standard `jdbc:mysql://host:port[/db]`
    base = `jdbc:mysql://${h}${portPart}${dbPart}`;
  }

  const pairs = connForm.advancedProps
    .map((kv) => ({ k: kv.key.trim(), v: kv.value.trim() }))
    .filter((kv) => kv.k.length > 0);

  if (connForm.connectionType === 'socket' && connForm.socketPath.trim()) {
    if (!pairs.some((kv) => kv.k === 'socket')) {
      pairs.push({ k: 'socket', v: connForm.socketPath.trim() });
    }
  }

  if (pairs.length === 0) return base;
  const sep = connForm.dbType === 'sqlServer' ? ';' : '&';
  const joiner = connForm.dbType === 'sqlServer' ? ';' : base.includes('?') ? '&' : '?';
  return `${base}${joiner}${pairs.map((kv) => `${kv.k}=${kv.v}`).join(sep)}`;
}

function syncUrlFromFields() {
  if (connForm.connectionType === 'urlOnly') return;
  connForm.jdbcUrl = buildUrlFromFields();
}

function onEngineChange() {
  const opt = ENGINE_OPTIONS.find((o) => o.value === connForm.dbType);
  if (opt && opt.defaultPort) {
    connForm.port = String(opt.defaultPort);
  }
  if (connForm.dbType === 'sqlite' || connForm.dbType === 'duckDb') {
    connForm.host = '';
    connForm.port = '';
    connForm.username = '';
    connForm.authType = 'noAuth';
    if (!connForm.database) {
      connForm.database = connForm.dbType === 'duckDb' ? ':memory:' : 'C:/data/sample.db';
    }
  } else if (connForm.dbType === 'redis') {
    if (!connForm.host) connForm.host = '127.0.0.1';
    if (!connForm.port) connForm.port = '6379';
    if (!connForm.database) connForm.database = '0';
    if (connForm.username === 'root') connForm.username = '';
  } else {
    if (!connForm.host) connForm.host = '127.0.0.1';
    if (connForm.authType === 'noAuth') connForm.authType = 'userPassword';
  }
  syncUrlFromFields();
}

function onColorChange() {
  const chosen = COLOR_OPTIONS.find((c) => c.value === connForm.color);
  if (chosen?.env) {
    connForm.env = chosen.env;
  }
}

/**
 * Real-time reverse parser: editing or pasting ANY JDBC URL or native URI
 * (`jdbc:mysql://9.20.160.17:4000`, `mysql://user:pass@host:3306/db?useSSL=false`, etc.)
 * automatically binds back to Host, Port, Database, Driver, User, Password & Advanced params!
 */
function onUrlManualInput() {
  const raw = connForm.jdbcUrl.trim();
  if (!raw) return;

  const afterJdbc = raw.toLowerCase().startsWith('jdbc:') ? raw.slice(5) : raw;

  if (afterJdbc.toLowerCase().startsWith('sqlite:')) {
    connForm.dbType = 'sqlite';
    connForm.database = afterJdbc.slice(7).replace(/^\/\//, '').split('?')[0] ?? '';
    return;
  }

  const schemeIdx = afterJdbc.indexOf('://');
  if (schemeIdx <= 0) return;

  const scheme = afterJdbc.slice(0, schemeIdx).split(':')[0].toLowerCase();
  // Refine driver only if scheme belongs to a different family (preserve TiDB/OceanBase/MariaDB on jdbc:mysql://)
  if (scheme === 'mysql') {
    if (!['tiDb', 'mySql', 'mariaDb', 'oceanBase'].includes(connForm.dbType)) {
      connForm.dbType = 'mySql';
    }
  } else if (scheme === 'mariadb') {
    connForm.dbType = 'mariaDb';
  } else if (scheme === 'tidb') {
    connForm.dbType = 'tiDb';
  } else if (scheme === 'oceanbase') {
    connForm.dbType = 'oceanBase';
  } else if (scheme === 'postgresql' || scheme === 'postgres' || scheme === 'pgsql') {
    if (!['postgreSql', 'kingbase', 'openGauss'].includes(connForm.dbType)) {
      connForm.dbType = 'postgreSql';
    }
  } else if (scheme === 'kingbase8' || scheme === 'kingbase') {
    connForm.dbType = 'kingbase';
  } else if (scheme === 'opengauss') {
    connForm.dbType = 'openGauss';
  } else if (scheme === 'dm') {
    connForm.dbType = 'dameng';
  } else if (scheme === 'clickhouse') {
    connForm.dbType = 'clickHouse';
  } else if (scheme === 'mongodb' || scheme === 'mongodb+srv') {
    connForm.dbType = 'mongoDb';
  } else if (scheme === 'redis' || scheme === 'rediss') {
    connForm.dbType = 'redis';
    if (scheme === 'rediss') {
      connForm.sslEnabled = true;
    }
  } else if (scheme === 'sqlserver') {
    connForm.dbType = 'sqlServer';
  }

  const remainder = afterJdbc.slice(schemeIdx + 3);
  const qIdx = remainder.indexOf('?');
  const beforeQuery = qIdx >= 0 ? remainder.slice(0, qIdx) : remainder;
  const queryStr = qIdx >= 0 ? remainder.slice(qIdx + 1) : '';

  const semiIdx = beforeQuery.indexOf(';');
  const beforeSemi = semiIdx >= 0 ? beforeQuery.slice(0, semiIdx) : beforeQuery;
  const semiStr = semiIdx >= 0 ? beforeQuery.slice(semiIdx + 1) : '';

  const slashIdx = beforeSemi.indexOf('/');
  const authority = slashIdx >= 0 ? beforeSemi.slice(0, slashIdx) : beforeSemi;
  const pathDb = slashIdx >= 0 ? beforeSemi.slice(slashIdx + 1).replace(/\/+$/, '') : '';

  // Parse optional user:pass@host:port
  const firstEndpoint = authority.split(',')[0] ?? '';
  const atIdx = firstEndpoint.lastIndexOf('@');
  let hostPort = firstEndpoint;
  if (atIdx >= 0) {
    const userInfo = firstEndpoint.slice(0, atIdx);
    hostPort = firstEndpoint.slice(atIdx + 1);
    const colonIdx = userInfo.indexOf(':');
    if (colonIdx >= 0) {
      const u = userInfo.slice(0, colonIdx).trim();
      const p = userInfo.slice(colonIdx + 1);
      if (u) connForm.username = u;
      if (p) connForm.password = p;
    } else if (userInfo.trim()) {
      connForm.username = userInfo.trim();
    }
  }

  const lastColon = hostPort.lastIndexOf(':');
  if (lastColon > 0 && /^\d+$/.test(hostPort.slice(lastColon + 1))) {
    connForm.host = hostPort.slice(0, lastColon);
    connForm.port = hostPort.slice(lastColon + 1);
  } else if (hostPort.trim()) {
    connForm.host = hostPort.trim();
  }

  connForm.database = pathDb;

  // Sync query params into Advanced tab
  const parsedProps: Array<{ key: string; value: string }> = [];
  for (const part of [...queryStr.split('&'), ...semiStr.split(';')]) {
    const eq = part.indexOf('=');
    if (eq > 0) {
      const k = part.slice(0, eq).trim();
      const v = part.slice(eq + 1).trim();
      if (k) {
        parsedProps.push({ key: k, value: v });
        if (k.toLowerCase() === 'databasename' && !connForm.database) {
          connForm.database = v;
        }
        if (k === 'socket' || k === 'socketPath') {
          connForm.socketPath = v;
        }
      }
    }
  }
  connForm.advancedProps = parsedProps;
}

function addAdvancedProp() {
  connForm.advancedProps.push({ key: '', value: '' });
}

function removeAdvancedProp(index: number) {
  connForm.advancedProps.splice(index, 1);
  syncUrlFromFields();
}

function saveCurrentAsTemplate() {
  const name = connForm.name.trim() || `${connForm.dbType} 模板`;
  const tpl: SavedConnTemplate = {
    name,
    dbType: connForm.dbType,
    connectionType: connForm.connectionType,
    host: connForm.host,
    port: connForm.port,
    database: connForm.database,
    username: connForm.username,
    jdbcUrl: connForm.jdbcUrl,
    sslMode: connForm.sslMode,
  };
  templates.value = [tpl, ...templates.value.filter((x) => x.name !== name)].slice(0, 12);
  localStorage.setItem('pacergrip.connTemplates', JSON.stringify(templates.value));
  emit('notify', `已保存连接模板: ${name}`);
}

function applyTemplate(tplName: string) {
  const tpl = templates.value.find((x) => x.name === tplName);
  if (!tpl) return;
  connForm.dbType = tpl.dbType;
  connForm.connectionType = tpl.connectionType;
  connForm.host = tpl.host;
  connForm.port = tpl.port;
  connForm.database = tpl.database;
  connForm.username = tpl.username;
  connForm.jdbcUrl = tpl.jdbcUrl;
  connForm.sslMode = tpl.sslMode;
}

function buildDraftPayload(): ConnectionDraft {
  const name =
    connForm.name.trim() ||
    (isSqliteEngine.value
      ? 'SQLite 本地库'
      : `${connForm.dbType}-${connForm.host || 'localhost'}`);
  const parsedPort = connForm.port.trim() ? Number(connForm.port.trim()) : null;
  const propsMap: Record<string, string> = {};
  for (const kv of connForm.advancedProps) {
    const k = kv.key.trim();
    if (k) propsMap[k] = kv.value.trim();
  }

  const sslConfig: SslConfig = {
    enabled: connForm.sslEnabled && connForm.sslMode !== 'disabled',
    mode: connForm.sslEnabled ? connForm.sslMode || 'verify_identity' : 'disabled',
    caCert: connForm.sslCaCert.trim() || null,
    clientCert: connForm.sslClientCert.trim() || null,
    clientKey: connForm.sslClientKey.trim() || null,
    useIdeTruststore: connForm.sslUseIdeTruststore,
    useSystemTruststore: connForm.sslUseSystemTruststore,
    clientKeyPasswordSaveMode: connForm.sslClientKeyPwdSaveMode,
  };

  const optionsConfig: ConnectionOptionsConfig = {
    transactionControl: connForm.transactionControl,
    switchSchema: connForm.switchSchema,
    timeZone: connForm.timeZone.trim() || null,
    singleSessionMode: connForm.singleSessionMode,
    keepAliveEnabled: connForm.keepAliveEnabled,
    keepAliveSec: Math.max(5, Number(connForm.keepAliveSec) || 60),
    autoDisconnectEnabled: connForm.autoDisconnectEnabled,
    autoDisconnectSec: Math.max(10, Number(connForm.autoDisconnectSec) || 300),
    queryTimeoutSec: Number(connForm.queryTimeoutSec) > 0 ? Math.trunc(Number(connForm.queryTimeoutSec)) : null,
    startupScript: connForm.startupScript.trim() || null,
    autoSync: connForm.autoSync,
    introspectionLevel: connForm.introspectionLevel,
  };

  const sshConfig: SshTunnelConfig | null =
    connForm.sshEnabled && connForm.sshHost.trim()
      ? {
          configName: connForm.sshConfigName.trim() || null,
          enabled: true,
          host: connForm.sshHost.trim(),
          port: Number(connForm.sshPort) || 22,
          username: connForm.sshUser.trim(),
          authType: connForm.sshAuthType,
          keyFile: connForm.sshKeyFile.trim() || null,
          localPort: connForm.sshLocalPort.trim() ? Number(connForm.sshLocalPort) || null : null,
          password: connForm.sshPassword.trim() ? connForm.sshPassword : null,
          passphrase: connForm.sshPassphrase.trim() ? connForm.sshPassphrase : null,
          sshJumpHosts: connForm.sshJumpHosts
            .filter((h) => h.host.trim())
            .map((h) => ({
              host: h.host.trim(),
              port: Number(h.port) || 22,
              username: h.username.trim() || connForm.sshUser.trim(),
              keyFile: h.keyFile?.trim() || null,
            })),
          useSshAgent: connForm.sshAuthType === 'AGENT' || connForm.useSshAgent,
          proxyUrl: connForm.proxyUrl.trim() || null,
          keepaliveSecs: Number(connForm.sshKeepaliveSecs) > 0 ? Number(connForm.sshKeepaliveSecs) : 30,
        }
      : null;

  return {
    id: connForm.id,
    projectId: connForm.projectId || props.activeProjectId || null,
    name,
    dbType: connForm.dbType,
    host: isSqliteEngine.value ? null : connForm.host.trim() || null,
    port: isSqliteEngine.value || !parsedPort || Number.isNaN(parsedPort) ? null : parsedPort,
    database: connForm.database.trim() || null,
    jdbcUrl: connForm.jdbcUrl.trim() || null,
    username:
      isSqliteEngine.value || connForm.authType === 'noAuth'
        ? null
        : connForm.username.trim() || null,
    env: connForm.env,
    color: connForm.color || null,
    readOnly: connForm.readOnly,
    comment: connForm.comment.trim() || null,
    connectionType: connForm.connectionType,
    authType: connForm.authType,
    passwordSaveMode: connForm.passwordSaveMode,
    socketPath: connForm.connectionType === 'socket' ? connForm.socketPath.trim() || null : null,
    driverProperties: propsMap,
    sslMode: connForm.sslEnabled ? connForm.sslMode || 'verify_identity' : connForm.sslMode === 'disabled' ? 'disabled' : null,
    ssl: connForm.sslEnabled || connForm.sslCaCert.trim() || connForm.sslClientCert.trim() || connForm.sslMode === 'disabled' ? sslConfig : null,
    ssh: sshConfig,
    schemaPattern: connForm.schemaPattern.trim() || null,
    objectFilter: connForm.objectFilter.trim() || null,
    options: optionsConfig,
    preferServerProxy: connForm.useServerProxy,
    pacerInstanceId: connForm.pacerInstanceId,
    driverOverrideMode:
      !connForm.useServerProxy && supportsLocalExternalDriver.value
        ? connForm.driverOverrideMode
        : null,
    externalDriverJar:
      !connForm.useServerProxy &&
      supportsLocalExternalDriver.value &&
      connForm.driverOverrideMode === 'jdbc'
        ? connForm.externalDriverJar.trim() || null
        : null,
    externalDriverClass:
      !connForm.useServerProxy &&
      supportsLocalExternalDriver.value &&
      connForm.driverOverrideMode === 'jdbc'
        ? connForm.externalDriverClass.trim() || null
        : null,
    odbcDriverName:
      !connForm.useServerProxy &&
      supportsLocalExternalDriver.value &&
      connForm.driverOverrideMode === 'odbc'
        ? connForm.odbcDriverName.trim() || null
        : null,
    odbcConnectionString:
      !connForm.useServerProxy &&
      supportsLocalExternalDriver.value &&
      connForm.driverOverrideMode === 'odbc'
        ? connForm.odbcConnectionString.trim() || null
        : null,
    proxyUrl: connForm.proxyUrl.trim() || null,
    cloudAuthType: connForm.cloudAuthType.trim() || null,
    colorTag: connForm.color || null,
  };
}

const activeEngineMetaLabel = computed(
  () => ENGINE_OPTIONS.find((o) => o.value === connForm.dbType)?.label ?? connForm.dbType,
);

function selectSavedSshProfile(name: string) {
  if (!name) {
    connForm.sshConfigName = '';
    return;
  }
  const found = savedSshProfiles.value.find((p) => p.name === name);
  if (!found) return;
  connForm.sshConfigName = found.name;
  connForm.sshHost = found.host;
  connForm.sshPort = found.port;
  connForm.sshUser = found.username;
  connForm.sshAuthType = found.authType;
  connForm.sshKeyFile = found.keyFile;
  connForm.sshLocalPort = found.localPort;
}

function saveCurrentSshProfile() {
  const host = connForm.sshHost.trim();
  if (!host) {
    emit('notify', '请先填写 SSH 跳板机主机地址');
    return;
  }
  const name = (connForm.sshConfigName.trim() || `${connForm.sshUser.trim() || 'ops'}@${host}`).slice(0, 48);
  const entry: SavedSshConfigProfile = {
    name,
    host,
    port: connForm.sshPort || '22',
    username: connForm.sshUser.trim(),
    authType: connForm.sshAuthType,
    keyFile: connForm.sshKeyFile.trim(),
    localPort: connForm.sshLocalPort.trim(),
  };
  const next = [entry, ...savedSshProfiles.value.filter((p) => p.name !== name)].slice(0, 30);
  savedSshProfiles.value = next;
  connForm.sshConfigName = name;
  localStorage.setItem('pacer.sshConfigs.v1', JSON.stringify(next));
  emit('notify', `已保存 SSH 档案「${name}」`);
}

function duplicateSshProfile() {
  const base = (connForm.sshConfigName.trim() || connForm.sshHost.trim() || 'ssh-profile').replace(/\s+\(副本\)$/, '');
  connForm.sshConfigName = `${base} (副本)`;
  saveCurrentSshProfile();
}

function addSshJumpHop() {
  connForm.sshJumpHosts.push({ host: '', port: 22, username: connForm.sshUser || 'ops', keyFile: '' });
}

function removeSshJumpHop(idx: number) {
  connForm.sshJumpHosts.splice(idx, 1);
}

async function importFromLocalSshConfig() {
  loadingSshConfig.value = true;
  try {
    const entries = await parseLocalSshConfig();
    localSshConfigHosts.value = entries;
    if (entries.length === 0) {
      emit('notify', '未在本机 ~/.ssh/config 中发现可用主机条目');
    } else {
      emit('notify', `已从 ~/.ssh/config 解析 ${entries.length} 个主机，可在下拉框中选择套用`);
    }
  } catch (err) {
    emit('notify', `读取 ~/.ssh/config 失败：${String(err)}`);
  } finally {
    loadingSshConfig.value = false;
  }
}

function applySshConfigHost(alias: string) {
  const entry = localSshConfigHosts.value.find((e) => e.alias === alias);
  if (!entry) return;
  connForm.sshEnabled = true;
  connForm.sshConfigName = entry.alias;
  connForm.sshHost = entry.hostName || entry.alias;
  connForm.sshPort = String(entry.port || 22);
  if (entry.user) connForm.sshUser = entry.user;
  if (entry.identityFile) {
    connForm.sshAuthType = 'KEY_PAIR';
    connForm.sshKeyFile = entry.identityFile;
  }
  if (entry.proxyJump) {
    const hops = entry.proxyJump
      .split(',')
      .map((raw) => raw.trim())
      .filter(Boolean)
      .map((raw) => {
        const [uPart, hpPart] = raw.includes('@') ? raw.split('@', 2) : ['', raw];
        const [h, p] = hpPart.split(':');
        return {
          host: h || hpPart,
          port: Number(p) || 22,
          username: uPart || entry.user || connForm.sshUser || 'ops',
          keyFile: entry.identityFile || '',
        };
      });
    connForm.sshJumpHosts = hops;
  }
  emit('notify', `已套用 ~/.ssh/config 主机「${entry.alias}」`);
}

async function copyGeneratedSshCommand() {
  if (!connForm.sshHost.trim()) {
    emit('notify', '请先填写 SSH 主机地址');
    return;
  }
  const cmd = buildSshTunnelCommand(
    {
      host: connForm.sshHost,
      port: connForm.sshPort,
      username: connForm.sshUser,
      keyFile: connForm.sshAuthType === 'KEY_PAIR' ? connForm.sshKeyFile : '',
      localPort: connForm.sshLocalPort,
    },
    connForm.host || '127.0.0.1',
    connForm.port || 3306,
  );
  try {
    await navigator.clipboard.writeText(cmd);
    emit('notify', '已复制 SSH 端口转发命令 (ssh -N -L ...)');
  } catch {
    emit('notify', cmd);
  }
}

async function browseTlsOrKeyFile(target: 'sshKey' | 'ca' | 'cert' | 'key') {
  try {
    const picked = await pickCertificateOrKeyFile(target === 'sshKey' || target === 'key' ? 'key' : 'cert');
    if (!picked) return;
    if (target === 'sshKey') connForm.sshKeyFile = picked;
    else if (target === 'ca') connForm.sslCaCert = picked;
    else if (target === 'cert') connForm.sslClientCert = picked;
    else connForm.sslClientKey = picked;
  } catch (err) {
    emit('notify', `选择文件失败: ${String(err)}`);
  }
}

const allSchemaNames = computed(() => fetchedSchemas.value.map((d) => d.name));

const filteredSchemaRows = computed(() => {
  const q = schemaSearchText.value.trim().toLowerCase();
  if (!q) return fetchedSchemas.value;
  return fetchedSchemas.value.filter((d) => d.name.toLowerCase().includes(q));
});

const visibleSchemaNames = computed(() => filteredSchemaRows.value.map((d) => d.name));

const allSchemasChecked = computed(() =>
  isAllSchemasChecked(allSchemaNames.value, connForm.schemaPattern, connForm.database),
);

const allSchemasIndeterminate = computed(() =>
  isAllSchemasIndeterminate(allSchemaNames.value, connForm.schemaPattern, connForm.database),
);

const defaultSchemaChecked = computed(() => isDefaultSchemaChecked(connForm.schemaPattern));

const selectedSchemaCount = computed(
  () => getSelectedSchemaNames(allSchemaNames.value, connForm.schemaPattern, connForm.database).length,
);

function isLiveSchemaSelected(name: string): boolean {
  return isSchemaSelected(name, connForm.schemaPattern, connForm.database);
}

function toggleAllSchemasRule(ev?: Event) {
  connForm.schemaPattern = toggleAllSchemasPattern(
    allSchemaNames.value,
    connForm.schemaPattern,
    connForm.database,
  );
  if (ev?.target instanceof HTMLInputElement) {
    ev.target.checked = allSchemasChecked.value;
  }
}

function toggleDefaultSchemaRule(ev?: Event) {
  connForm.schemaPattern = toggleDefaultSchemaPattern(connForm.schemaPattern);
  if (ev?.target instanceof HTMLInputElement) {
    ev.target.checked = defaultSchemaChecked.value;
  }
}

function toggleLiveSchemaCheckbox(schemaName: string, ev?: Event) {
  connForm.schemaPattern = toggleSingleSchemaPattern(
    allSchemaNames.value,
    schemaName,
    connForm.schemaPattern,
    connForm.database,
  );
  if (ev?.target instanceof HTMLInputElement) {
    ev.target.checked = isLiveSchemaSelected(schemaName);
  }
}

function selectAllVisibleSchemas() {
  connForm.schemaPattern = selectAllVisibleSchemasPattern(
    allSchemaNames.value,
    visibleSchemaNames.value,
    Boolean(schemaSearchText.value.trim()),
    connForm.schemaPattern,
    connForm.database,
  );
}

function clearSchemaSelections() {
  connForm.schemaPattern = clearVisibleSchemasPattern(
    allSchemaNames.value,
    visibleSchemaNames.value,
    Boolean(schemaSearchText.value.trim()),
    connForm.schemaPattern,
    connForm.database,
  );
}

function invertSchemaSelections() {
  if (filteredSchemaRows.value.length === 0) return;
  connForm.schemaPattern = invertVisibleSchemasPattern(
    allSchemaNames.value,
    visibleSchemaNames.value,
    Boolean(schemaSearchText.value.trim()),
    connForm.schemaPattern,
    connForm.database,
  );
}

async function refreshLiveSchemas() {
  loadingSchemas.value = true;
  try {
    const draft = buildDraftPayload();
    const pwd = connForm.password.length > 0 ? connForm.password : null;
    fetchedSchemas.value = await listDatabasesDraft(draft, pwd);
    const msg = `已加载 ${fetchedSchemas.value.length} 个数据库 / Schema`;
    testResult.value = { ok: true, text: msg };
    if (connForm.id) {
      emit('test-profile-result', connForm.id, true, msg);
    }
    bannerExpanded.value = false;
  } catch (err) {
    const msg = String(err);
    testResult.value = { ok: false, text: msg };
    if (connForm.id) {
      emit('test-profile-result', connForm.id, false, msg);
    }
    bannerExpanded.value = false;
  } finally {
    loadingSchemas.value = false;
  }
}

function formatServerVersion(version?: string | null, fallback?: string): string {
  if (!version) return fallback || 'Connected';
  const tidbMatch = version.match(/TiDB-v?([0-9.]+)/i);
  if (tidbMatch) return `TiDB ${tidbMatch[1]}`;
  return version.length > 44 ? `${version.slice(0, 44)}...` : version;
}

async function runInlineTestConnection() {
  testingDraft.value = true;
  testResult.value = null;
  try {
    const draft = buildDraftPayload();
    const pwd = connForm.password.length > 0 ? connForm.password : null;
    const ping = await testConnectionDraft(draft, pwd);
    if (ping.success) {
      const label = formatServerVersion(ping.serverVersion, ping.message);
      const text = connForm.useServerProxy
        ? `${label} (${ping.latencyMs} ms) · Pacer 服务端纳管代理`
        : `${label} (${ping.latencyMs} ms)`;
      testResult.value = { ok: true, text };
      if (connForm.id) {
        emit('test-profile-result', connForm.id, true, label, ping.latencyMs);
      }
    } else {
      testResult.value = { ok: false, text: ping.message, proxyHint: !connForm.useServerProxy && isPacerConnected.value };
      if (connForm.id) {
        emit('test-profile-result', connForm.id, false, ping.message);
      }
    }
  } catch (err) {
    const parsed = parsePacerError(err);
    const msg = parsed.kind === 'proxy_recommended' ? parsed.message : String(err);
    const looksAuthOrCompat =
      /auth|protocol|handshake|caching_sha2|plugin|unsupported|driver|驱动|兼容/i.test(msg);
    testResult.value = {
      ok: false,
      text: msg,
      proxyHint:
        !connForm.useServerProxy &&
        (parsed.kind === 'proxy_recommended' || (isPacerConnected.value && looksAuthOrCompat)),
      matchedInstanceId: parsed.matchedInstanceId ?? null,
    };
    if (connForm.id) {
      emit('test-profile-result', connForm.id, false, msg);
    }
  } finally {
    testingDraft.value = false;
  }
}

function submitConnection(closeAfter: boolean) {
  const draft = buildDraftPayload();
  const pwd = connForm.password.length > 0 ? connForm.password : null;
  emit('save-connection', draft, pwd, closeAfter);
}

const connSidebarSearch = ref('');
const filteredSidebarConnections = computed(() => {
  const list = props.connections ?? [];
  const q = connSidebarSearch.value.trim().toLowerCase();
  if (!q) return list;
  return list.filter((c) => {
    const host = c.fingerprint.host ?? '';
    const db = c.fingerprint.database ?? '';
    const eng = normalizeDbTypeString(c.dbType);
    return (
      c.name.toLowerCase().includes(q) ||
      host.toLowerCase().includes(q) ||
      db.toLowerCase().includes(q) ||
      eng.toLowerCase().includes(q)
    );
  });
});

function sidebarEngineShort(dbType: string | Record<string, string>): string {
  const raw = typeof dbType === 'string' ? dbType : Object.values(dbType)[0] ?? 'DB';
  const norm = raw.toLowerCase();
  if (norm.includes('tidb')) return 'TiDB';
  if (norm.includes('sqlite')) return 'SQLite';
  if (norm.includes('redis')) return 'Redis';
  if (norm.includes('mongo')) return 'Mongo';
  if (norm.includes('postgres')) return 'PG';
  if (norm.includes('mysql')) return 'MySQL';
  if (norm.includes('maria')) return 'MariaDB';
  if (norm.includes('oceanbase')) return 'OB';
  if (norm.includes('kingbase')) return 'KB';
  if (norm.includes('gauss')) return 'OG';
  if (norm.includes('oracle')) return 'ORA';
  if (norm.includes('dameng') || norm === 'dm') return 'DM8';
  if (norm.includes('clickhouse')) return 'CH';
  if (norm.includes('sqlserver')) return 'MSSQL';
  return raw;
}

function applyEditingProfileToForm(
  prof: ConnectionProfile | null,
  opts?: { preserveTab?: boolean },
) {
  if (!opts?.preserveTab) {
    connTab.value = 'general';
    schemaSearchText.value = '';
  }
  testResult.value = null;
  bannerExpanded.value = false;
  commentExpanded.value = false;
  startupExpanded.value = false;
  schemaPatternExpanded.value = false;
  objectFilterExpanded.value = false;
  showPasswordPlain.value = false;
  showSslKeyPasswordPlain.value = false;
  urlExpanded.value = false;
  if (prof && props.editingProfileDatabases && props.editingProfileDatabases.length > 0) {
    fetchedSchemas.value = [...props.editingProfileDatabases];
  } else if (!opts?.preserveTab || !prof) {
    fetchedSchemas.value = [];
  }

  if (prof) {
      const cfg = getDirectConfig(prof);
      const hybrid = getHybridProxyInfo(prof);
      const opt = cfg.options ?? {};
      connForm.id = prof.id ? prof.id : null;
      connForm.useServerProxy = Boolean(hybrid?.preferServerProxy);
      connForm.pacerInstanceId = hybrid?.pacerInstanceId ?? null;
      connForm.projectId = prof.projectId || props.activeProjectId || '';
      connForm.name = prof.name;
      connForm.color = prof.color ?? '';
      connForm.comment = prof.comment ?? '';
      showCommentBox.value = Boolean(prof.comment);
      connForm.dbType = normalizeDbTypeString(prof.dbType);
      connForm.connectionType =
        cfg.connectionType === 'socket' || cfg.connectionType === 'urlOnly'
          ? cfg.connectionType
          : 'default';
      connForm.host = cfg.host ?? prof.fingerprint.host ?? '';
      connForm.port =
        cfg.port !== null && cfg.port !== undefined
          ? String(cfg.port)
          : prof.fingerprint.port
            ? String(prof.fingerprint.port)
            : '';
      connForm.socketPath = cfg.socketPath ?? '';
      connForm.authType = cfg.authType === 'noAuth' ? 'noAuth' : 'userPassword';
      connForm.username = cfg.username ?? '';
      connForm.password = '';
      connForm.passwordSaveMode =
        cfg.passwordSaveMode === 'session' || cfg.passwordSaveMode === 'never'
          ? cfg.passwordSaveMode
          : 'forever';
      connForm.hasSavedPassword = prof.id ? Boolean(cfg.hasSavedPassword) : false;
      connForm.database = cfg.database ?? prof.fingerprint.database ?? '';
      connForm.jdbcUrl = cfg.jdbcUrl || buildUrlFromFields();
      connForm.env = prof.env ?? 'DEV';
      connForm.readOnly = Boolean(cfg.readOnly);
      // Options
      connForm.transactionControl = opt.transactionControl === 'manual' ? 'manual' : 'auto';
      connForm.switchSchema = opt.switchSchema === 'manual' ? 'manual' : 'automatic';
      connForm.timeZone = opt.timeZone ?? '';
      connForm.singleSessionMode = Boolean(opt.singleSessionMode);
      connForm.keepAliveEnabled = Boolean(opt.keepAliveEnabled);
      connForm.keepAliveSec = String(opt.keepAliveSec ?? 60);
      connForm.autoDisconnectEnabled = Boolean(opt.autoDisconnectEnabled);
      connForm.autoDisconnectSec = String(opt.autoDisconnectSec ?? 300);
      connForm.queryTimeoutSec = opt.queryTimeoutSec ? String(opt.queryTimeoutSec) : '';
      connForm.startupScript = opt.startupScript ?? '';
      connForm.autoSync = opt.autoSync !== false;
      connForm.introspectionLevel =
        opt.introspectionLevel === 'level1' ||
        opt.introspectionLevel === 'level2' ||
        opt.introspectionLevel === 'level3'
          ? opt.introspectionLevel
          : 'auto';
      // SSH
      connForm.sshEnabled = Boolean(cfg.ssh?.enabled);
      connForm.sshConfigName = cfg.ssh?.configName ?? '';
      connForm.sshHost = cfg.ssh?.host ?? '';
      connForm.sshPort = cfg.ssh?.port ? String(cfg.ssh.port) : '22';
      connForm.sshUser = cfg.ssh?.username ?? '';
      connForm.sshAuthType =
        cfg.ssh?.authType === 'KEY_PAIR' || cfg.ssh?.authType === 'AGENT'
          ? cfg.ssh.authType
          : cfg.ssh?.keyFile
            ? 'KEY_PAIR'
            : 'PASSWORD';
      connForm.sshKeyFile = cfg.ssh?.keyFile ?? '';
      connForm.sshPassword = '';
      connForm.sshPassphrase = '';
      connForm.sshLocalPort = cfg.ssh?.localPort ? String(cfg.ssh.localPort) : '';
      connForm.sshJumpHosts = (cfg.ssh?.sshJumpHosts ?? []).map((h) => ({
        host: h.host,
        port: h.port || 22,
        username: h.username || '',
        keyFile: h.keyFile ?? '',
      }));
      connForm.useSshAgent = Boolean(cfg.ssh?.useSshAgent);
      connForm.sshKeepaliveSecs = cfg.ssh?.keepaliveSecs ? String(cfg.ssh.keepaliveSecs) : '30';
      connForm.proxyUrl = cfg.proxyUrl ?? cfg.ssh?.proxyUrl ?? '';
      connForm.cloudAuthType = cfg.cloudAuthType ?? '';
      // SSL
      connForm.sslEnabled = Boolean(cfg.ssl?.enabled);
      connForm.sslMode = cfg.ssl?.mode ?? (cfg.ssl && !cfg.ssl.enabled ? 'disabled' : 'verify_identity');
      connForm.sslCaCert = cfg.ssl?.caCert ?? '';
      connForm.sslUseIdeTruststore = cfg.ssl?.useIdeTruststore ?? true;
      connForm.sslUseSystemTruststore = cfg.ssl?.useSystemTruststore ?? true;
      connForm.sslClientCert = cfg.ssl?.clientCert ?? '';
      connForm.sslClientKey = cfg.ssl?.clientKey ?? '';
      connForm.sslClientKeyPassword = '';
      connForm.sslClientKeyPwdSaveMode =
        cfg.ssl?.clientKeyPasswordSaveMode === 'session' ||
        cfg.ssl?.clientKeyPasswordSaveMode === 'never'
          ? cfg.ssl.clientKeyPasswordSaveMode
          : 'forever';
      // Schemas
      connForm.schemaPattern = cfg.schemaPattern ?? '';
      connForm.objectFilter = cfg.objectFilter ?? '';
      connForm.advancedProps = Object.entries(cfg.driverProperties ?? {}).map(([key, value]) => ({
        key,
        value,
      }));
      const rawOverride = String(cfg.driverOverrideMode ?? 'auto').trim().toLowerCase();
      connForm.driverOverrideMode =
        rawOverride === 'builtin' || rawOverride === 'jdbc' || rawOverride === 'odbc'
          ? rawOverride
          : 'auto';
      connForm.externalDriverJar = cfg.externalDriverJar ?? '';
      connForm.externalDriverClass = cfg.externalDriverClass ?? '';
      connForm.odbcDriverName = cfg.odbcDriverName ?? '';
      connForm.odbcConnectionString = cfg.odbcConnectionString ?? '';
      localOdbcManualInput.value =
        Boolean(connForm.odbcDriverName) &&
        !discoveredOdbcDrivers.value.some((d) => d.name === connForm.odbcDriverName);
    } else {
      connForm.id = null;
      connForm.projectId = props.activeProjectId || props.projects[0]?.id || '';
      connForm.name = '';
      connForm.color = '';
      connForm.comment = '';
      showCommentBox.value = false;
      connForm.dbType = 'tiDb';
      connForm.connectionType = 'default';
      connForm.host = '127.0.0.1';
      connForm.port = '4000';
      connForm.socketPath = '';
      connForm.authType = 'userPassword';
      connForm.username = 'root';
      connForm.password = '';
      connForm.passwordSaveMode = 'forever';
      connForm.hasSavedPassword = false;
      connForm.database = '';
      connForm.jdbcUrl = 'jdbc:mysql://127.0.0.1:4000';
      connForm.env = 'DEV';
      connForm.readOnly = false;
      connForm.transactionControl = 'auto';
      connForm.switchSchema = 'automatic';
      connForm.timeZone = '';
      connForm.singleSessionMode = false;
      connForm.keepAliveEnabled = false;
      connForm.keepAliveSec = '60';
      connForm.autoDisconnectEnabled = false;
      connForm.autoDisconnectSec = '300';
      connForm.queryTimeoutSec = '';
      connForm.startupScript = '';
      connForm.autoSync = true;
      connForm.introspectionLevel = 'auto';
      connForm.sshEnabled = false;
      connForm.sshConfigName = '';
      connForm.sshHost = '';
      connForm.sshPort = '22';
      connForm.sshUser = '';
      connForm.sshAuthType = 'PASSWORD';
      connForm.sshKeyFile = '';
      connForm.sshPassword = '';
      connForm.sshPassphrase = '';
      connForm.sshLocalPort = '';
      connForm.sshJumpHosts = [];
      connForm.useSshAgent = false;
      connForm.sshKeepaliveSecs = '30';
      connForm.proxyUrl = '';
      connForm.cloudAuthType = '';
      connForm.sslEnabled = false;
      connForm.sslMode = 'verify_identity';
      connForm.sslCaCert = '';
      connForm.sslUseIdeTruststore = true;
      connForm.sslUseSystemTruststore = true;
      connForm.sslClientCert = '';
      connForm.sslClientKey = '';
      connForm.sslClientKeyPassword = '';
      connForm.sslClientKeyPwdSaveMode = 'forever';
      connForm.schemaPattern = '';
      connForm.objectFilter = '';
      connForm.advancedProps = [];
      connForm.useServerProxy = false;
      connForm.pacerInstanceId = null;
      connForm.driverOverrideMode = 'auto';
      connForm.externalDriverJar = '';
      connForm.externalDriverClass = '';
      connForm.odbcDriverName = '';
      connForm.odbcConnectionString = '';
      localOdbcManualInput.value = false;
    }
}

watch(
  () => [props.activeModal, props.editingProfile] as const,
  ([modal, prof], prev) => {
    if (modal !== 'connection') return;
    const prevModal = prev?.[0];
    const prevProf = prev?.[1];
    const preserveTab =
      prevModal === 'connection' &&
      Boolean(prof?.id) &&
      Boolean(prevProf?.id) &&
      prof?.id === prevProf?.id;
    applyEditingProfileToForm(prof, { preserveTab });
    void loadLocalDriverOverview();
  },
);

watch(
  () => props.editingProfileDatabases,
  (dbs) => {
    if (props.activeModal !== 'connection' || !props.editingProfile) return;
    if (dbs && dbs.length > 0) {
      fetchedSchemas.value = [...dbs];
    }
  },
);

watch(connTab, (tab) => {
  if (
    tab === 'schemas' &&
    props.activeModal === 'connection' &&
    connForm.id &&
    fetchedSchemas.value.length === 0 &&
    !loadingSchemas.value &&
    !props.busy
  ) {
    void refreshLiveSchemas();
  }
});

watch(
  () => props.localDriversVersion,
  () => {
    if (props.activeModal === 'connection') {
      void loadLocalDriverOverview();
    }
  },
);

function handleSidebarNewConnection() {
  applyEditingProfileToForm(null);
  emit('new-edit-profile');
}

// ==================== 8. Project Create/Edit & 9. Grid Mutation SQL Preview ====================
const PROJECT_COLORS = ['#3574F0', '#22C55E', '#F59E0B', '#EF4444', '#A855F7', '#06B6D4', '#EC4899'];
const projectForm = reactive<{
  id: string | null;
  name: string;
  description: string;
  color: string;
  rootDir: string;
}>({
  id: null,
  name: '',
  description: '',
  color: '#3574F0',
  rootDir: '',
});

const editableGridSql = ref('');
const gridSqlMergeView = ref<'per_row' | 'merge_pk_in'>('per_row');

function switchGridSqlMergeView(mode: 'per_row' | 'merge_pk_in') {
  const ctx = props.gridSqlContext;
  if (!ctx) return;
  gridSqlMergeView.value = mode;
  if (mode === 'merge_pk_in' && ctx.plan.mergedStatements && ctx.plan.mergedStatements.length > 0) {
    editableGridSql.value = ctx.plan.mergedStatements.join('\n');
  } else {
    editableGridSql.value = (ctx.plan.perRowStatements ?? ctx.plan.statements).join('\n');
  }
}

watch(
  () => [props.activeModal, props.editingProject, props.gridSqlContext] as const,
  ([modal, proj, gridCtx]) => {
    if (modal === 'project') {
      if (proj) {
        projectForm.id = proj.id;
        projectForm.name = proj.name;
        projectForm.description = proj.description ?? '';
        projectForm.color = proj.color ?? '#3574F0';
        projectForm.rootDir = proj.rootDir ?? '';
      } else {
        projectForm.id = null;
        projectForm.name = '';
        projectForm.description = '';
        projectForm.color = PROJECT_COLORS[props.projects.length % PROJECT_COLORS.length];
        projectForm.rootDir = '';
      }
    } else if (modal === 'grid-sql' && gridCtx) {
      const isAlreadyMerged =
        Boolean(gridCtx.plan.mergedStatements) &&
        gridCtx.plan.statements.length === gridCtx.plan.mergedStatements?.length &&
        gridCtx.plan.statements[0] === gridCtx.plan.mergedStatements?.[0];
      gridSqlMergeView.value = isAlreadyMerged ? 'merge_pk_in' : 'per_row';
      editableGridSql.value = gridCtx.plan.statements.join('\n');
    }
  },
);

async function browseProjectRootDir() {
  try {
    const dir = await pickDirectoryToMount();
    if (dir) projectForm.rootDir = dir;
  } catch (err) {
    emit('notify', String(err));
  }
}

function submitProjectForm() {
  if (!projectForm.name.trim()) {
    emit('notify', '请输入项目名称');
    return;
  }
  emit('save-project', {
    id: projectForm.id,
    name: projectForm.name.trim(),
    description: projectForm.description.trim() || null,
    color: projectForm.color || '#3574F0',
    rootDir: projectForm.rootDir.trim() || null,
  });
}

async function copyGridSqlText() {
  if (!editableGridSql.value.trim()) return;
  try {
    await navigator.clipboard.writeText(editableGridSql.value);
    emit('notify', t('copiedNotice'));
  } catch {
    emit('notify', '剪贴板写入失败');
  }
}

function confirmExecuteGridSql() {
  if (!props.gridSqlContext || !editableGridSql.value.trim()) return;
  emit('execute-grid-sql', props.gridSqlContext, editableGridSql.value);
}

// ==================== 2. DBeaver Import / Export Modal State ====================
const importPath = ref('');
const importText = ref('');
const includeDbeaverPasswords = ref(true);
const discoveredDbeaver = ref<DbeaverDiscoveryItem[]>([]);
const scanningDbeaver = ref(false);

async function scanLocalDbeaver() {
  scanningDbeaver.value = true;
  try {
    discoveredDbeaver.value = await discoverDbeaver();
  } catch {
    discoveredDbeaver.value = [];
  } finally {
    scanningDbeaver.value = false;
  }
}

async function browseDbeaverFile() {
  try {
    const picked = await pickDbeaverImportFile();
    if (picked) importPath.value = picked;
  } catch (err) {
    emit('notify', String(err));
  }
}

async function browseDbeaverFolder() {
  try {
    const picked = await pickDbeaverFolder();
    if (picked) importPath.value = picked;
  } catch (err) {
    emit('notify', String(err));
  }
}

const exportIncludePasswords = ref(true);

// Cross-PC Pacer Portable Bundle (.pacer-conn) State
const pacerBundleIncludePasswords = ref(true);
const pacerBundleExportPass = ref('');
const pacerBundleImportPath = ref('');
const pacerBundleImportPass = ref('');
const pacerBundleMergeMode = ref<'merge' | 'replace'>('merge');
const inspectedPacerBundle = ref<PortableBundleInspectDto | null>(null);
const inspectingPacerBundle = ref(false);

async function browsePacerBundleFile() {
  try {
    const picked = await pickPacerBundleFile();
    if (!picked) return;
    pacerBundleImportPath.value = picked;
    pacerBundleImportPass.value = '';
    inspectingPacerBundle.value = true;
    try {
      inspectedPacerBundle.value = await inspectPacerBundle(picked);
    } catch (err) {
      inspectedPacerBundle.value = null;
      emit('notify', String(err));
    } finally {
      inspectingPacerBundle.value = false;
    }
  } catch (err) {
    emit('notify', String(err));
  }
}

function submitImportPacerBundle() {
  const path = pacerBundleImportPath.value.trim();
  if (!path) return;
  emit('import-pacer-bundle', path, pacerBundleImportPass.value, pacerBundleMergeMode.value);
}

async function copyExportedJson() {
  if (!props.exportedJson) return;
  try {
    await navigator.clipboard.writeText(props.exportedJson);
    emit('notify', t('copiedNotice'));
  } catch {
    emit('notify', '剪贴板写入失败');
  }
}

// ==================== 3. Encoding Modal State ====================
const selectedEncoding = ref('UTF-8');
const selectedLineEnding = ref<'CRLF' | 'LF'>('LF');

watch(
  () => [props.activeModal, props.encodingContext] as const,
  ([modal, ctx]) => {
    if (modal === 'encoding' && ctx) {
      selectedEncoding.value = ctx.encoding || 'UTF-8';
      selectedLineEnding.value = ctx.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
    }
  },
);

function triggerConvertEncoding() {
  const opt = ENCODING_OPTIONS.find((o) => o.value === selectedEncoding.value);
  emit(
    'convert-encoding',
    selectedEncoding.value,
    opt ? opt.hasBom : selectedEncoding.value === 'UTF-8 BOM',
    selectedLineEnding.value,
  );
}

// ==================== 4. Password Prompt & Search Everywhere ====================
const sessionPassword = ref('');
const passwordInputRef = ref<HTMLInputElement | null>(null);
const searchQuery = ref('');
const searchActiveIdx = ref(0);
const searchInputRef = ref<HTMLInputElement | null>(null);

const PARAM_HISTORY_KEY = 'pacer.sqlParamHistory.v1';
const paramInputs = reactive<Record<string, SqlParamValueSpec>>({});

function loadParamHistory(): Record<string, SqlParamValueSpec> {
  try {
    const raw = localStorage.getItem(PARAM_HISTORY_KEY);
    return raw ? (JSON.parse(raw) as Record<string, SqlParamValueSpec>) : {};
  } catch {
    return {};
  }
}

function saveParamHistory(entries: Record<string, SqlParamValueSpec>) {
  try {
    const prev = loadParamHistory();
    const merged = { ...prev, ...entries };
    localStorage.setItem(PARAM_HISTORY_KEY, JSON.stringify(merged));
  } catch {
    // non-fatal
  }
}

const substitutedParamPreview = computed(() => {
  const ctx = props.paramContext;
  if (!ctx) return '';
  return ctx.statements
    .map((s) => substituteSqlParameters(s, paramInputs))
    .join(';\n\n');
});

function submitBoundParams() {
  const ctx = props.paramContext;
  if (!ctx) return;
  const toSave: Record<string, SqlParamValueSpec> = {};
  for (const p of ctx.params) {
    toSave[p.name] = {
      value: paramInputs[p.name]?.value ?? '',
      mode: paramInputs[p.name]?.mode ?? 'auto',
    };
  }
  saveParamHistory(toSave);
  const bound = ctx.statements.map((s) => substituteSqlParameters(s, paramInputs));
  emit('confirm-params', bound);
}

watch(
  () => [props.activeModal, props.paramContext] as const,
  ([modal, pCtx]) => {
    if (modal === 'params' && pCtx) {
      const history = loadParamHistory();
      for (const k of Object.keys(paramInputs)) {
        delete paramInputs[k];
      }
      for (const p of pCtx.params) {
        paramInputs[p.name] = {
          value: history[p.name]?.value ?? '',
          mode: history[p.name]?.mode ?? 'auto',
        };
      }
    }
  },
);

watch(
  () => props.activeModal,
  async (modal) => {
    if (modal !== 'shortcuts') {
      cancelRecordingKey();
      editingTemplateId.value = null;
      templateFormVisible.value = false;
      templateImportVisible.value = false;
    } else {
      keymapSearch.value = '';
      templateSearch.value = '';
      shortcutsSubTab.value = props.shortcutsInitialTab ?? 'keymap';
    }
    if (modal === 'import') {
      await scanLocalDbeaver();
    } else if (modal === 'password') {
      sessionPassword.value = '';
      await nextTick();
      passwordInputRef.value?.focus();
    } else if (modal === 'search') {
      searchQuery.value = '';
      searchActiveIdx.value = 0;
      await nextTick();
      searchInputRef.value?.focus();
    }
  },
);

function submitPasswordPrompt() {
  if (!props.passwordProfile) return;
  emit('submit-password', props.passwordProfile.id, sessionPassword.value);
}

const filteredSearchItems = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  if (!q) return props.searchItems.slice(0, 30);
  return props.searchItems
    .filter(
      (item) =>
        item.label.toLowerCase().includes(q) ||
        item.detail.toLowerCase().includes(q) ||
        item.badge.toLowerCase().includes(q),
    )
    .slice(0, 40);
});

watch(filteredSearchItems, () => {
  searchActiveIdx.value = 0;
});

function onSearchKeydown(e: KeyboardEvent) {
  const total = filteredSearchItems.value.length;
  if (e.key === 'Escape') {
    emit('close');
    return;
  }
  if (total === 0) return;
  if (e.key === 'ArrowDown') {
    e.preventDefault();
    searchActiveIdx.value = (searchActiveIdx.value + 1) % total;
  } else if (e.key === 'ArrowUp') {
    e.preventDefault();
    searchActiveIdx.value = (searchActiveIdx.value - 1 + total) % total;
  } else if (e.key === 'Enter') {
    e.preventDefault();
    const chosen = filteredSearchItems.value[searchActiveIdx.value];
    if (chosen) emit('select-search-item', chosen);
  }
}

// ==================== Interactive Keymap Configurator ====================
const userKeymap = useKeymap();
const keymapSearch = ref('');
const keymapCategory = ref<'ALL' | ShortcutCategory>('ALL');
const recordingActionId = ref<ShortcutActionId | null>(null);
const keymapConflict = ref<{
  targetId: ShortcutActionId;
  combo: string;
  conflictWith: ShortcutActionDef;
} | null>(null);

const filteredKeymapActions = computed(() => {
  const q = keymapSearch.value.trim().toLowerCase();
  return SHORTCUT_ACTIONS.filter((act) => {
    if (keymapCategory.value !== 'ALL' && act.category !== keymapCategory.value) return false;
    if (q) {
      const bound = userKeymap.getDisplay(act.id).toLowerCase();
      const hay = `${act.labelZh} ${act.labelEn} ${bound}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

function handleKeymapCaptureKeydown(e: KeyboardEvent) {
  if (!recordingActionId.value) return;
  e.preventDefault();
  e.stopPropagation();

  if (e.key === 'Escape') {
    cancelRecordingKey();
    return;
  }
  if (e.key === 'Backspace' || e.key === 'Delete') {
    const id = recordingActionId.value;
    userKeymap.clearBinding(id);
    cancelRecordingKey();
    emit('notify', '已清空该功能快捷键');
    return;
  }

  const combo = eventToCombo(e);
  if (!combo) return;

  const targetId = recordingActionId.value;
  const conflict = userKeymap.findConflict(combo, targetId);
  if (conflict) {
    keymapConflict.value = { targetId, combo, conflictWith: conflict };
    window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
    recordingActionId.value = null;
    return;
  }

  userKeymap.setBinding(targetId, combo);
  cancelRecordingKey();
  emit('notify', `已更新快捷键: ${formatComboDisplay(combo)}`);
}

function startRecordingKey(actionId: ShortcutActionId) {
  keymapConflict.value = null;
  recordingActionId.value = actionId;
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
  window.addEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
}

function cancelRecordingKey() {
  recordingActionId.value = null;
  keymapConflict.value = null;
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
}

function applyConflictOverwrite() {
  if (!keymapConflict.value) return;
  const { targetId, combo, conflictWith } = keymapConflict.value;
  userKeymap.clearBinding(conflictWith.id);
  userKeymap.setBinding(targetId, combo);
  keymapConflict.value = null;
  emit('notify', `已覆盖并绑定快捷键 ${formatComboDisplay(combo)}`);
}

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
});

// ==================== SQL Live Templates Customizer ====================
const liveTemplates = useLiveTemplates();
const shortcutsSubTab = ref<'keymap' | 'templates'>('keymap');
const templateSearch = ref('');
const templateCategoryFilter = ref<'ALL' | LiveTemplateCategory>('ALL');
const templateFormVisible = ref(false);
const editingTemplateId = ref<string | null>(null);
const templateImportVisible = ref(false);
const templateImportText = ref('');
const templateTextareaRef = ref<HTMLTextAreaElement | null>(null);

const templateForm = reactive<{
  abbrev: string;
  description: string;
  category: LiveTemplateCategory;
  template: string;
  enabled: boolean;
}>({
  abbrev: '',
  description: '',
  category: 'custom',
  template: 'SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}',
  enabled: true,
});

const enabledLiveTemplateCount = computed(
  () => liveTemplates.templates.filter((t) => t.enabled).length,
);

const filteredLiveTemplates = computed(() => {
  const q = templateSearch.value.trim().toLowerCase();
  return liveTemplates.templates.filter((tpl) => {
    if (templateCategoryFilter.value !== 'ALL' && tpl.category !== templateCategoryFilter.value) {
      return false;
    }
    if (q) {
      const hay = `${tpl.abbrev} ${tpl.description} ${tpl.template}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

const templateAbbrevConflict = computed(() => {
  if (!templateFormVisible.value) return null;
  return liveTemplates.findConflict(templateForm.abbrev, editingTemplateId.value ?? undefined) ?? null;
});

function openCreateTemplateForm() {
  editingTemplateId.value = null;
  templateForm.abbrev = '';
  templateForm.description = '';
  templateForm.category = 'custom';
  templateForm.template = 'SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}';
  templateForm.enabled = true;
  templateImportVisible.value = false;
  templateFormVisible.value = true;
}

function openEditTemplateForm(tpl: SqlLiveTemplate) {
  editingTemplateId.value = tpl.id;
  templateForm.abbrev = tpl.abbrev;
  templateForm.description = tpl.description;
  templateForm.category = tpl.category;
  templateForm.template = tpl.template;
  templateForm.enabled = tpl.enabled;
  templateImportVisible.value = false;
  templateFormVisible.value = true;
}

function insertTemplateToken(token: string) {
  const el = templateTextareaRef.value;
  if (!el) {
    templateForm.template += token;
    return;
  }
  const start = el.selectionStart ?? templateForm.template.length;
  const end = el.selectionEnd ?? start;
  templateForm.template =
    templateForm.template.slice(0, start) + token + templateForm.template.slice(end);
  void nextTick(() => {
    el.focus();
    el.selectionStart = start + token.length;
    el.selectionEnd = start + token.length;
  });
}

function saveTemplateForm() {
  const abbr = templateForm.abbrev.trim();
  if (!abbr) {
    emit('notify', '请填写缩写触发词（如 sel / myq）');
    return;
  }
  if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(abbr)) {
    emit('notify', '缩写触发词需以字母或下划线开头，仅含字母/数字/下划线');
    return;
  }
  if (!templateForm.template.trim()) {
    emit('notify', '请填写 SQL 展开模板内容');
    return;
  }
  liveTemplates.upsertTemplate({
    id: editingTemplateId.value ?? undefined,
    abbrev: abbr,
    description: templateForm.description.trim() || abbr,
    category: templateForm.category,
    template: templateForm.template,
    enabled: templateForm.enabled,
  });
  templateFormVisible.value = false;
  editingTemplateId.value = null;
  emit('notify', `已保存 SQL 缩写模板: ${abbr} + Tab`);
}

async function copyLiveTemplatesJson() {
  try {
    await navigator.clipboard.writeText(liveTemplates.exportJson());
    emit('notify', `已复制 ${liveTemplates.templates.length} 条 SQL 缩写模板 JSON`);
  } catch {
    emit('notify', '复制 JSON 失败，请检查剪贴板权限');
  }
}

function runImportLiveTemplates() {
  const raw = templateImportText.value.trim();
  if (!raw) return;
  try {
    const res = liveTemplates.importJson(raw);
    templateImportVisible.value = false;
    templateImportText.value = '';
    emit('notify', `已导入 SQL 缩写模板：新增 ${res.added} 条，更新 ${res.updated} 条`);
  } catch (err) {
    emit('notify', `模板 JSON 解析失败: ${String(err)}`);
  }
}
</script>

<template>
  <!-- 1. IDE Two-Pane Data Sources & Connection Settings Dialog -->
  <div
    v-if="activeModal === 'connection'"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="conn-modal-card with-sidebar">
      <!-- Left Data Sources Sidebar -->
      <aside class="conn-sidebar">
        <div class="conn-sidebar-header">
          <span>数据源配置 ({{ (connections ?? []).length }})</span>
          <div style="display: flex; align-items: center; gap: 2px">
            <button
              class="icon-btn compact"
              type="button"
              title="新建数据源连接"
              @click="handleSidebarNewConnection"
            >
              新建
            </button>
            <button
              v-if="editingProfile && editingProfile.id"
              class="icon-btn compact"
              type="button"
              title="复制当前数据源"
              @click="emit('duplicate-edit-profile', editingProfile)"
            >
              复制
            </button>
            <button
              v-if="editingProfile && editingProfile.id"
              class="icon-btn compact"
              type="button"
              style="color: var(--prod)"
              title="删除当前数据源"
              @click="emit('delete-edit-profile', editingProfile)"
            >
              删除
            </button>
          </div>
        </div>
        <div style="padding: 6px 6px 4px; border-bottom: 1px solid var(--border-subtle)">
          <input
            v-model="connSidebarSearch"
            class="field"
            style="padding: 4px 7px; font-size: 11.5px"
            placeholder="筛选连接名称、主机..."
          />
        </div>
        <div class="conn-sidebar-list">
          <div
            v-if="!editingProfile || !editingProfile.id"
            class="conn-sidebar-item active"
          >
            <span class="conn-status-dot testing" />
            <span class="conn-sidebar-item-name">{{ connForm.name.trim() || '新建数据源（未保存）' }}</span>
            <span class="conn-sidebar-item-meta">{{ sidebarEngineShort(connForm.dbType) }}</span>
          </div>
          <div
            v-for="c in filteredSidebarConnections"
            :key="c.id"
            class="conn-sidebar-item"
            :class="{ active: editingProfile?.id === c.id }"
            :title="`${c.name} (${c.env}) · ${c.fingerprint.host ?? c.fingerprint.database ?? ''}`"
            @click="emit('select-edit-profile', c)"
          >
            <span
              class="conn-status-dot"
              :class="connHealthByProfile?.[c.id]?.status ?? 'unknown'"
            />
            <span class="conn-sidebar-item-name">{{ c.name }}</span>
            <span
              v-if="isServerProxiedProfile(c)"
              class="pill"
              style="font-size: 9px; padding: 0 4px; flex-shrink: 0; background: var(--accent-soft); color: var(--accent)"
              title="Pacer 服务端纳管代理（支持服务端热换驱动）"
            >
              代理
            </span>
            <span
              v-else-if="getLocalDriverBadgeInfo(c)"
              class="pill"
              :style="
                getLocalDriverBadgeInfo(c)?.mode === 'jdbc'
                  ? 'font-size: 9px; padding: 0 4px; flex-shrink: 0; background: var(--dev-bg); color: var(--dev)'
                  : 'font-size: 9px; padding: 0 4px; flex-shrink: 0; background: var(--test-bg); color: var(--test)'
              "
              :title="getLocalDriverBadgeInfo(c)?.detail"
            >
              {{ getLocalDriverBadgeInfo(c)?.shortLabel }}
            </span>
            <span
              v-if="c.env === 'PROD' || c.env === 'TEST'"
              class="pill"
              :class="c.env === 'PROD' ? 'pill-prod' : 'pill-test'"
              style="font-size: 9px; padding: 0 4px; flex-shrink: 0"
            >
              {{ c.env }}
            </span>
            <span class="conn-sidebar-item-meta">{{ sidebarEngineShort(c.dbType) }}</span>
          </div>
          <div
            v-if="filteredSidebarConnections.length === 0"
            style="padding: 14px 8px; text-align: center; font-size: 11px; color: var(--text-muted)"
          >
            无匹配数据源
          </div>
        </div>
      </aside>

      <!-- Right Connection Properties Editor -->
      <div class="conn-main-pane">
      <div class="conn-modal-body">
        <!-- Top Name + Color Row -->
        <div class="conn-top-grid">
          <label class="conn-row-label">{{ t('connName') }}:</label>
          <input
            v-model="connForm.name"
            class="field"
            placeholder="例如：policy-UAT-9.20.160.17"
          />
          <label class="conn-row-label">{{ t('connColor') }}:</label>
          <select v-model="connForm.color" class="field" @change="onColorChange">
            <option v-for="c in COLOR_OPTIONS" :key="c.value" :value="c.value">
              {{ c.label }}
            </option>
          </select>
        </div>

        <div style="padding-left: 82px; margin-top: 4px">
          <button
            v-if="!showCommentBox"
            class="conn-link-btn"
            @click="showCommentBox = true"
          >
            {{ t('connAddComment') }}
          </button>
          <div v-else class="url-input-wrap" style="margin-top: 2px">
            <textarea
              v-if="commentExpanded"
              v-model="connForm.comment"
              class="field"
              rows="2"
              style="resize: vertical"
              placeholder="填写连接备注说明..."
            />
            <input
              v-else
              v-model="connForm.comment"
              class="field"
              placeholder="填写连接备注说明..."
            />
            <button
              class="url-expand-btn"
              type="button"
              title="展开 / 折叠备注框"
              @click="commentExpanded = !commentExpanded"
            >
              ⤢
            </button>
          </div>
        </div>

        <!-- Tabs Row: General | Options | SSH/SSL | Schemas | Advanced  +  Save as Template -->
        <div class="conn-tabs-bar">
          <div class="conn-tab-list">
            <button
              class="conn-tab"
              :class="{ active: connTab === 'general' }"
              @click="connTab = 'general'"
            >
              {{ locale === 'zh-CN' ? '常规 (General)' : 'General' }}
            </button>
            <button
              class="conn-tab"
              :class="{ active: connTab === 'options' }"
              @click="connTab = 'options'"
            >
              {{ locale === 'zh-CN' ? '选项 (Options)' : 'Options' }}
            </button>
            <button
              class="conn-tab"
              :class="{ active: connTab === 'ssh' }"
              @click="connTab = 'ssh'"
            >
              SSH/SSL
            </button>
            <button
              class="conn-tab"
              :class="{ active: connTab === 'schemas' }"
              @click="connTab = 'schemas'"
            >
              {{ locale === 'zh-CN' ? '架构 (Schemas)' : 'Schemas' }}
            </button>
            <button
              class="conn-tab"
              :class="{ active: connTab === 'advanced' }"
              @click="connTab = 'advanced'"
            >
              {{ locale === 'zh-CN' ? '高级 (Advanced)' : 'Advanced' }}
            </button>
          </div>

          <div style="display: flex; align-items: center; gap: 8px">
            <select
              v-if="templates.length > 0"
              class="field"
              style="width: auto; max-width: 120px; padding: 3px 6px; font-size: 11px"
              @change="applyTemplate(($event.target as HTMLSelectElement).value)"
            >
              <option value="">载入模板...</option>
              <option v-for="tpl in templates" :key="tpl.name" :value="tpl.name">
                {{ tpl.name }}
              </option>
            </select>
            <button class="conn-link-btn" @click="saveCurrentAsTemplate">
              {{ t('saveAsTemplate') }}
            </button>
          </div>
        </div>

        <!-- TAB: GENERAL -->
        <div v-if="connTab === 'general'" class="conn-rows">
          <div class="conn-row" style="align-items: center">
            <label class="conn-row-label">数仓快捷预设:</label>
            <div style="display: flex; flex-wrap: wrap; gap: 6px; align-items: center">
              <button
                v-for="preset in OLAP_QUICK_PRESETS"
                :key="preset.key"
                type="button"
                class="btn btn-sm"
                :title="preset.note"
                @click="applyOlapQuickPreset(preset.key)"
              >
                {{ preset.label }}
              </button>
              <button
                type="button"
                class="conn-link-btn"
                title="前往驱动中心一键在线下载官方 JDBC 驱动包"
                @click="emit('open-local-drivers', canonicalConnDbType)"
              >
                一键下载官方驱动 →
              </button>
            </div>
          </div>

          <!-- Gentle Guidance Banner for Oracle / Dameng DM8 / MongoDB -->
          <div
            v-if="isServerRecommendedEngine && !connForm.useServerProxy && !hasConfiguredLocalExternal"
            class="conn-proxy-guide-card"
          >
            <div class="conn-proxy-guide-text">
              <strong>当前引擎未内置原生直连驱动 · 可任选以下方式连接</strong>
              <span>
                <template v-if="supportsLocalExternalDriver">
                  方式 ① 使用 Pacer 服务端纳管代理（免本地配置，服务端热换驱动免重装客户端）；方式 ② 在本地驱动目录放入官方 JDBC (.jar) 或选用系统 ODBC 驱动直接连接。
                </template>
                <template v-else>
                  通过 Pacer 服务端纳管代理即可免配置本地驱动，且数据库升级时由服务端热换驱动，桌面端免重装立即生效。
                </template>
              </span>
            </div>
            <div class="conn-proxy-guide-actions">
              <template v-if="isPacerConnected">
                <button
                  v-if="bestMatchingManagedInstance"
                  type="button"
                  class="btn btn-primary btn-sm"
                  @click="switchToServerProxy(bestMatchingManagedInstance.instanceId)"
                >
                  使用 Pacer 服务端纳管代理（推荐）
                </button>
                <button
                  v-else
                  type="button"
                  class="btn btn-primary btn-sm"
                  @click="switchToServerProxy(null)"
                >
                  使用 Pacer 服务端纳管代理（推荐）
                </button>
              </template>
              <button
                v-else
                type="button"
                class="btn btn-primary btn-sm"
                @click="emit('open-pacer-server', 'overview')"
              >
                使用 Pacer 服务端纳管代理（推荐）
              </button>
              <button
                v-if="supportsLocalExternalDriver"
                type="button"
                class="btn btn-sm"
                @click="emit('open-local-drivers', canonicalConnDbType)"
              >
                配置本地官方 JDBC / ODBC 驱动直连
              </button>
            </div>
          </div>

          <!-- Connection Channel Switcher (when Pacer Server connected or editing Hybrid profile) -->
          <div
            v-if="isPacerConnected || connForm.useServerProxy || connForm.pacerInstanceId"
            class="conn-channel-card"
          >
            <div class="conn-row">
              <label class="conn-row-label">连接通道:</label>
              <div class="seg-group">
                <button
                  type="button"
                  class="seg-btn"
                  :class="{ active: !connForm.useServerProxy }"
                  @click="connForm.useServerProxy = false"
                >
                  本地直连
                </button>
                <button
                  type="button"
                  class="seg-btn"
                  :class="{ active: connForm.useServerProxy }"
                  @click="switchToServerProxy(connForm.pacerInstanceId)"
                >
                  Pacer 服务端纳管代理（推荐）
                </button>
              </div>
            </div>

            <div v-if="connForm.useServerProxy" class="conn-row" style="margin-top: 8px">
              <label class="conn-row-label">纳管实例:</label>
              <div style="display: flex; flex-direction: column; gap: 5px; width: 100%">
                <div style="display: flex; align-items: center; gap: 6px">
                  <select
                    class="field"
                    style="flex: 1"
                    :value="connForm.pacerInstanceId ?? ''"
                    @change="onSelectPacerInstance(($event.target as HTMLSelectElement).value)"
                  >
                    <option value="">请选择已同步的 Pacer 服务端纳管实例...</option>
                    <option
                      v-for="opt in pacerManagedOptions"
                      :key="opt.instanceId"
                      :value="opt.instanceId"
                    >
                      {{ opt.name }} · {{ sidebarEngineShort(opt.dbType) }} · {{ opt.env }}{{ opt.host ? ` (${opt.host}${opt.port ? `:${opt.port}` : ''})` : '' }}
                    </option>
                  </select>
                  <button
                    type="button"
                    class="btn btn-sm"
                    title="打开 Pacer 服务端查看驱动状态与同步实例"
                    @click="emit('open-pacer-server', 'drivers')"
                  >
                    驱动状态
                  </button>
                </div>
                <div class="conn-helper-hint">
                  <template v-if="selectedManagedOption">
                    已绑定「{{ selectedManagedOption.name }}」· 支持 Oracle / 达梦 / 金仓 / openGauss 等全量库，服务端热换驱动免重装客户端，数据库密码由服务端统一保管。
                  </template>
                  <template v-else-if="pacerManagedOptions.length === 0">
                    当前账号尚未同步到可用纳管实例，请先在 Pacer 服务端配置并同步实例。
                  </template>
                  <template v-else>
                    选择服务端纳管实例后，所有查询与元数据探测将通过 Pacer 服务端代理执行（服务端热换驱动免重装客户端）。
                  </template>
                </div>
              </div>
            </div>
            <div v-else class="conn-helper-hint" style="padding-left: 82px; margin-top: 4px">
              直接从本机建立连接；遇到 Oracle / 达梦等引擎或服务端升级认证不兼容时，可一键切换为「Pacer 服务端纳管代理」。
            </div>
          </div>

          <!-- Project Binding (when multiple projects exist or creating new) -->
          <div v-if="projects.length > 0" class="conn-row">
            <label class="conn-row-label">所属项目:</label>
            <select v-model="connForm.projectId" class="field">
              <option v-for="proj in projects" :key="proj.id" :value="proj.id">
                {{ proj.name }}
              </option>
            </select>
          </div>

          <!-- Driver -->
          <div class="conn-row">
            <label class="conn-row-label">{{ t('connEngine') }}:</label>
            <select v-model="connForm.dbType" class="field" @change="onEngineChange">
              <option v-for="opt in ENGINE_OPTIONS" :key="opt.value" :value="opt.value">
                {{ opt.label }}
              </option>
            </select>
          </div>

          <!-- Local Direct Driver Mode (when Local Direct channel selected) -->
          <div
            v-if="!connForm.useServerProxy && supportsLocalExternalDriver"
            class="conn-local-driver-card"
          >
            <div class="conn-row">
              <label class="conn-row-label">直连驱动:</label>
              <div style="display: flex; align-items: center; gap: 6px; width: 100%">
                <select
                  v-model="connForm.driverOverrideMode"
                  class="field"
                  style="flex: 1"
                  @change="onConnDriverOverrideModeChange"
                >
                  <option value="auto">跟随全局本地驱动配置</option>
                  <option value="builtin" :disabled="!currentEngineHasBuiltin">
                    强制内置直连{{ !currentEngineHasBuiltin ? '（该引擎暂未内置）' : '' }}
                  </option>
                  <option value="jdbc">指定本地 JDBC 驱动 (.jar)</option>
                  <option value="odbc">指定本地 ODBC 驱动</option>
                </select>
                <button
                  type="button"
                  class="btn btn-sm"
                  title="打开本地驱动目录管理（导入官方 JDBC .jar 或查看系统 ODBC 驱动）"
                  @click="emit('open-local-drivers', canonicalConnDbType)"
                >
                  管理本地驱动目录
                </button>
              </div>
            </div>

            <div
              v-if="connForm.driverOverrideMode === 'auto'"
              class="conn-helper-hint"
              style="padding-left: 82px; margin-top: 4px"
            >
              {{ globalBindingSummaryText }}
            </div>

            <template v-else-if="connForm.driverOverrideMode === 'jdbc'">
              <div class="conn-row" style="margin-top: 7px">
                <label class="conn-row-label">驱动包 (.jar):</label>
                <div style="display: flex; align-items: center; gap: 6px; width: 100%">
                  <select
                    class="field"
                    style="flex: 1"
                    :value="connForm.externalDriverJar"
                    @change="onConnLocalJarChange(($event.target as HTMLSelectElement).value)"
                  >
                    <option value="">请选择本地驱动目录中的 .jar 包...</option>
                    <option
                      v-for="jar in sortedLocalJarsForConn"
                      :key="jar.fileName"
                      :value="jar.fileName"
                    >
                      {{ jar.fileName }}{{ localJarMatchesConnEngine(jar) ? ' (推荐)' : '' }}{{ jar.manifestVersion ? ` · v${jar.manifestVersion}` : '' }}
                    </option>
                  </select>
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="emit('open-local-drivers', canonicalConnDbType)"
                  >
                    导入 .jar
                  </button>
                </div>
              </div>
              <div class="conn-row" style="margin-top: 6px">
                <label class="conn-row-label">驱动类:</label>
                <div style="width: 100%">
                  <input
                    v-model="connForm.externalDriverClass"
                    list="conn-local-jdbc-classes"
                    class="field"
                    style="font-family: var(--font-mono)"
                    placeholder="可选，留空自动从驱动包识别（如 oracle.jdbc.OracleDriver）"
                  />
                  <datalist id="conn-local-jdbc-classes">
                    <option v-for="cls in selectedLocalJarClasses" :key="cls" :value="cls" />
                  </datalist>
                  <div v-if="sortedLocalJarsForConn.length === 0" class="conn-helper-hint">
                    当前本地驱动目录尚无 .jar 文件，点击右侧「导入 .jar」即可快速添加。
                  </div>
                </div>
              </div>
            </template>

            <template v-else-if="connForm.driverOverrideMode === 'odbc'">
              <div class="conn-row" style="margin-top: 7px">
                <label class="conn-row-label">ODBC 驱动:</label>
                <div style="display: flex; align-items: center; gap: 6px; width: 100%">
                  <select
                    v-if="discoveredOdbcDrivers.length > 0 && !localOdbcManualInput"
                    v-model="connForm.odbcDriverName"
                    class="field"
                    style="flex: 1"
                  >
                    <option value="">请选择系统已安装的 ODBC 驱动...</option>
                    <option
                      v-for="drv in discoveredOdbcDrivers"
                      :key="drv.name"
                      :value="drv.name"
                    >
                      {{ drv.name }}
                    </option>
                  </select>
                  <input
                    v-else
                    v-model="connForm.odbcDriverName"
                    class="field"
                    style="flex: 1"
                    placeholder="输入系统 ODBC 驱动名（如 MySQL ODBC 9.1 Unicode Driver）"
                  />
                  <button
                    v-if="discoveredOdbcDrivers.length > 0"
                    type="button"
                    class="btn btn-sm"
                    @click="localOdbcManualInput = !localOdbcManualInput"
                  >
                    {{ localOdbcManualInput ? '选列表' : '手填' }}
                  </button>
                </div>
              </div>
              <div class="conn-row" style="margin-top: 6px">
                <label class="conn-row-label">连接串:</label>
                <input
                  v-model="connForm.odbcConnectionString"
                  class="field"
                  style="font-family: var(--font-mono)"
                  placeholder="可选，留空按上方主机/端口/库名自动构建 ODBC 连接串"
                />
              </div>
            </template>
          </div>

          <!-- Connection type: default | Unix Socket | URL only -->
          <div v-if="!isSqliteEngine" class="conn-row">
            <label class="conn-row-label">{{ t('connType') }}:</label>
            <div class="seg-group">
              <button
                class="seg-btn"
                :class="{ active: connForm.connectionType === 'default' }"
                @click="connForm.connectionType = 'default'; syncUrlFromFields()"
              >
                default
              </button>
              <button
                class="seg-btn"
                :class="{ active: connForm.connectionType === 'socket' }"
                @click="connForm.connectionType = 'socket'; syncUrlFromFields()"
              >
                Unix Socket
              </button>
              <button
                class="seg-btn"
                :class="{ active: connForm.connectionType === 'urlOnly' }"
                @click="connForm.connectionType = 'urlOnly'"
              >
                URL only
              </button>
            </div>
          </div>

          <!-- SQLite Path -->
          <div v-if="isSqliteEngine" class="conn-row">
            <label class="conn-row-label">{{ t('connSqlitePath') }}:</label>
            <input
              v-model="connForm.database"
              class="field"
              placeholder="C:/data/app.db 或 :memory:"
              @input="syncUrlFromFields"
            />
          </div>

          <template v-else>
            <!-- Host + Port Row (when default) -->
            <div v-if="connForm.connectionType === 'default'" class="conn-row">
              <label class="conn-row-label">{{ t('connHost') }}:</label>
              <div class="conn-inline-pair">
                <input
                  v-model="connForm.host"
                  class="field"
                  placeholder="9.20.160.17"
                  @input="syncUrlFromFields"
                />
                <label class="conn-row-label">{{ t('connPort') }}:</label>
                <input
                  v-model="connForm.port"
                  class="field"
                  placeholder="4000"
                  @input="syncUrlFromFields"
                />
              </div>
            </div>

            <!-- Unix Socket Row -->
            <div v-if="connForm.connectionType === 'socket'" class="conn-row">
              <label class="conn-row-label">Socket:</label>
              <input
                v-model="connForm.socketPath"
                class="field"
                placeholder="/var/run/mysqld/mysqld.sock"
                @input="syncUrlFromFields"
              />
            </div>

            <!-- Authentication -->
            <div class="conn-row">
              <label class="conn-row-label">{{ t('connAuth') }}:</label>
              <select v-model="connForm.authType" class="field">
                <option value="userPassword">User &amp; Password（用户名和密码）</option>
                <option value="noAuth">No Auth（无认证）</option>
              </select>
            </div>

            <!-- User & Password (when userPassword) -->
            <template v-if="connForm.authType === 'userPassword'">
              <div class="conn-row">
                <label class="conn-row-label">{{ t('connUser') }}:</label>
                <input
                  v-model="connForm.username"
                  class="field"
                  style="max-width: 72%"
                  :placeholder="isRedisEngine ? 'default（可选，仅 Redis 6+ ACL 多用户认证需要填写）' : 'policy_d01_uat'"
                />
              </div>

              <div class="conn-row">
                <label class="conn-row-label">{{ t('connPassword') }}:</label>
                <div class="conn-inline-pair">
                  <div class="url-input-wrap">
                    <input
                      v-model="connForm.password"
                      :type="showPasswordPlain ? 'text' : 'password'"
                      class="field"
                      style="font-family: var(--font-ui)"
                      :placeholder="connForm.hasSavedPassword ? '<hidden>' : '请输入数据库密码'"
                    />
                    <button
                      class="url-expand-btn"
                      type="button"
                      title="显示/隐藏密码"
                      @click="showPasswordPlain = !showPasswordPlain"
                    >
                      {{ showPasswordPlain ? '隐藏' : '显示' }}
                    </button>
                  </div>
                  <label class="conn-row-label">{{ t('connSaveMode') }}:</label>
                  <select v-model="connForm.passwordSaveMode" class="field">
                    <option value="forever">Forever（永久）</option>
                    <option value="session">Until restart（会话）</option>
                    <option value="never">Never（不保存）</option>
                  </select>
                </div>
              </div>
            </template>

            <!-- Database (optional, can be left blank!) -->
            <div v-if="connForm.connectionType !== 'urlOnly'" class="conn-row">
              <label class="conn-row-label">{{ t('connDb') }}:</label>
              <input
                v-model="connForm.database"
                class="field"
                :placeholder="isRedisEngine ? '0（默认逻辑库 db0，范围 0 ~ 15）' : '可留空（连接实例后浏览所有数据库）'"
                @input="syncUrlFromFields"
              />
            </div>
          </template>

          <!-- URL (Always visible, bidirectional binding + overrides above) -->
          <div class="conn-row align-start">
            <label class="conn-row-label" style="padding-top: 5px">{{ t('connJdbcUrl') }}:</label>
            <div>
              <div class="url-input-wrap">
                <textarea
                  v-if="urlExpanded"
                  v-model="connForm.jdbcUrl"
                  class="field"
                  rows="3"
                  style="resize: vertical"
                  placeholder="jdbc:mysql://9.20.160.17:4000"
                  @input="onUrlManualInput"
                />
                <input
                  v-else
                  v-model="connForm.jdbcUrl"
                  class="field"
                  placeholder="jdbc:mysql://9.20.160.17:4000"
                  @input="onUrlManualInput"
                />
                <button
                  class="url-expand-btn"
                  type="button"
                  title="展开 / 折叠长 URL 编辑框"
                  @click="urlExpanded = !urlExpanded"
                >
                  ⤢
                </button>
              </div>
              <div class="conn-helper-hint">{{ t('connUrlOverrides') }}</div>
            </div>
          </div>
        </div>

        <!-- TAB: OPTIONS -->
        <div v-else-if="connTab === 'options'" class="conn-rows">
          <div class="conn-row">
            <label class="conn-row-label" />
            <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12.5px">
              <input v-model="connForm.readOnly" type="checkbox" />
              <span>{{ t('connReadOnly') }}</span>
            </label>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">{{ t('connEnv') }}:</label>
            <select v-model="connForm.env" class="field">
              <option value="DEV">DEV（开发环境 · 绿色标签条 · 支持免审留痕）</option>
              <option value="SIT">SIT（集成测试环境 · 琥珀色标签条 · 支持免审留痕）</option>
              <option value="UAT">UAT（用户验收环境 · 琥珀色标签条 · 支持免审留痕）</option>
              <option value="TEST">TEST（测试环境 · 琥珀色标签条 · 支持免审留痕）</option>
              <option value="PROD">PROD（生产环境 · 红色高危写拦截 · 强制审批）</option>
            </select>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">事务控制 (Transaction):</label>
            <select v-model="connForm.transactionControl" class="field" style="max-width: 240px">
              <option value="auto">Auto（自动提交）</option>
              <option value="manual">Manual（手动提交）</option>
            </select>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">切换架构 (Switch schema):</label>
            <select v-model="connForm.switchSchema" class="field" style="max-width: 240px">
              <option value="automatic">Automatic（自动跟随选中库）</option>
              <option value="manual">Manual（手动固定）</option>
            </select>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">会话时区 (Time zone):</label>
            <select v-model="connForm.timeZone" class="field" style="max-width: 240px">
              <option value="">默认（跟随数据库服务器时区）</option>
              <option value="Asia/Shanghai">Asia/Shanghai (+08:00)</option>
              <option value="UTC">UTC (+00:00)</option>
              <option value="Asia/Tokyo">Asia/Tokyo (+09:00)</option>
              <option value="America/New_York">America/New_York</option>
              <option value="Europe/London">Europe/London</option>
            </select>
          </div>

          <div class="conn-row">
            <label class="conn-row-label" />
            <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12.5px">
              <input v-model="connForm.singleSessionMode" type="checkbox" />
              <span>单会话模式（Single session mode · 限制连接池为单连接）</span>
            </label>
          </div>

          <div class="conn-row">
            <label class="conn-row-label" />
            <div class="conn-inline-check-num">
              <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer">
                <input v-model="connForm.keepAliveEnabled" type="checkbox" />
                <span>定时保活检测，间隔</span>
              </label>
              <input
                v-model="connForm.keepAliveSec"
                class="field conn-num-input"
                type="number"
                min="5"
                :disabled="!connForm.keepAliveEnabled"
              />
              <span style="color: var(--text-secondary)">秒 (sec.)</span>
            </div>
          </div>

          <div class="conn-row">
            <label class="conn-row-label" />
            <div class="conn-inline-check-num">
              <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer">
                <input v-model="connForm.autoDisconnectEnabled" type="checkbox" />
                <span>空闲自动断开，超时</span>
              </label>
              <input
                v-model="connForm.autoDisconnectSec"
                class="field conn-num-input"
                type="number"
                min="10"
                :disabled="!connForm.autoDisconnectEnabled"
              />
              <span style="color: var(--text-secondary)">秒 (sec.)</span>
            </div>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">查询执行超时 (Query timeout):</label>
            <div class="conn-inline-check-num">
              <input
                v-model="connForm.queryTimeoutSec"
                class="field conn-num-input"
                type="number"
                min="0"
                placeholder="不限"
              />
              <span style="color: var(--text-secondary)">秒 (0 或留空为不限，超时自动服务端中止)</span>
            </div>
          </div>

          <div class="conn-row align-start">
            <label class="conn-row-label" style="padding-top: 5px">启动脚本 (Startup script):</label>
            <div class="url-input-wrap">
              <textarea
                v-if="startupExpanded"
                v-model="connForm.startupScript"
                class="field"
                rows="3"
                style="font-family: var(--font-mono); resize: vertical"
                placeholder="建立连接后自动执行的 SQL，如: SET SESSION sql_mode='STRICT_TRANS_TABLES'; 或 PRAGMA foreign_keys = ON;"
              />
              <input
                v-else
                v-model="connForm.startupScript"
                class="field"
                style="font-family: var(--font-mono)"
                placeholder="如: PRAGMA foreign_keys = ON; 或 SET time_zone = '+08:00';"
              />
              <button
                class="url-expand-btn"
                type="button"
                title="展开 / 折叠启动 SQL 脚本"
                @click="startupExpanded = !startupExpanded"
              >
                ⤢
              </button>
            </div>
          </div>

          <div class="conn-section-divider">
            <span>元数据内省 (Introspection)</span>
          </div>

          <div class="conn-row">
            <label class="conn-row-label" />
            <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12.5px">
              <input v-model="connForm.autoSync" type="checkbox" />
              <span>自动同步库表结构 (Auto sync)</span>
            </label>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">默认内省级别:</label>
            <select v-model="connForm.introspectionLevel" class="field" style="max-width: 240px">
              <option value="auto">Auto select（自动按库规模选择）</option>
              <option value="level1">Level 1（仅名称与基础库表）</option>
              <option value="level2">Level 2（含列类型与注释）</option>
              <option value="level3">Level 3（全量列、主键与索引）</option>
            </select>
          </div>
        </div>

        <!-- TAB: SSH/SSL -->
        <div v-else-if="connTab === 'ssh'" class="conn-rows">
          <div class="conn-row">
            <label class="conn-row-label" />
            <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12.5px; font-weight: 500">
              <input v-model="connForm.sshEnabled" type="checkbox" />
              <span>启用 SSH 隧道 (Use SSH tunnel)</span>
            </label>
          </div>

          <div class="conn-rows" :class="{ 'conn-section-dim': !connForm.sshEnabled }">
            <div class="conn-row">
              <label class="conn-row-label">SSH 配置档案:</label>
              <div style="display: flex; align-items: center; gap: 6px">
                <select
                  class="field"
                  :value="connForm.sshConfigName"
                  :disabled="!connForm.sshEnabled"
                  @change="selectSavedSshProfile(($event.target as HTMLSelectElement).value)"
                >
                  <option value="">&lt;新建 / 临时 SSH 配置&gt;</option>
                  <option v-for="p in savedSshProfiles" :key="p.name" :value="p.name">
                    {{ p.name }} ({{ p.username }}@{{ p.host }})
                  </option>
                </select>
                <button
                  class="btn btn-sm"
                  type="button"
                  :disabled="!connForm.sshEnabled"
                  title="保存为可复用 SSH 档案"
                  @click="saveCurrentSshProfile"
                >
                  保存
                </button>
                <button
                  class="icon-btn compact"
                  type="button"
                  :disabled="!connForm.sshEnabled"
                  title="复制生成新 SSH 档案"
                  @click="duplicateSshProfile"
                >
                  复制
                </button>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">SSH 主机 / 端口:</label>
              <div class="conn-inline-pair">
                <input
                  v-model="connForm.sshHost"
                  class="field"
                  :disabled="!connForm.sshEnabled"
                  placeholder="bastion.internal"
                />
                <label class="conn-row-label">端口:</label>
                <input
                  v-model="connForm.sshPort"
                  class="field"
                  :disabled="!connForm.sshEnabled"
                  placeholder="22"
                />
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">SSH 用户 / 认证:</label>
              <div class="conn-inline-pair">
                <input
                  v-model="connForm.sshUser"
                  class="field"
                  :disabled="!connForm.sshEnabled"
                  placeholder="ops"
                />
                <label class="conn-row-label">认证:</label>
                <select v-model="connForm.sshAuthType" class="field" :disabled="!connForm.sshEnabled">
                  <option value="PASSWORD">Password</option>
                  <option value="KEY_PAIR">Key pair</option>
                  <option value="AGENT">SSH Agent</option>
                </select>
              </div>
            </div>

            <div v-if="connForm.sshAuthType === 'PASSWORD'" class="conn-row">
              <label class="conn-row-label">SSH 密码:</label>
              <input
                v-model="connForm.sshPassword"
                type="password"
                autocomplete="new-password"
                class="field"
                :disabled="!connForm.sshEnabled"
                :placeholder="connForm.id && connForm.sshEnabled ? '留空沿用 Vault 中已保存的 SSH 密码' : '输入 SSH 登录密码（加密存 Vault）'"
              />
            </div>

            <div v-if="connForm.sshAuthType === 'KEY_PAIR'" class="conn-row">
              <label class="conn-row-label">私钥文件:</label>
              <div class="conn-file-input-wrap">
                <input
                  v-model="connForm.sshKeyFile"
                  class="field"
                  :disabled="!connForm.sshEnabled"
                  placeholder="~/.ssh/id_ed25519 或 id_rsa"
                />
                <button
                  class="icon-btn compact"
                  type="button"
                  :disabled="!connForm.sshEnabled"
                  title="浏览本地私钥文件"
                  @click="browseTlsOrKeyFile('sshKey')"
                >
                  浏览
                </button>
              </div>
            </div>

            <div v-if="connForm.sshAuthType === 'KEY_PAIR'" class="conn-row">
              <label class="conn-row-label">私钥口令:</label>
              <input
                v-model="connForm.sshPassphrase"
                type="password"
                autocomplete="new-password"
                class="field"
                :disabled="!connForm.sshEnabled"
                :placeholder="connForm.id && connForm.sshEnabled ? '无口令或沿用 Vault 中已保存口令请留空' : '私钥解密 Passphrase（可选，加密存 Vault）'"
              />
            </div>

            <div class="conn-row">
              <label class="conn-row-label">本地映射端口:</label>
              <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
                <input
                  v-model="connForm.sshLocalPort"
                  class="field"
                  style="max-width: 140px"
                  :disabled="!connForm.sshEnabled"
                  placeholder="<Dynamic>"
                />
                <label class="conn-row-label" style="min-width: auto">保活(秒):</label>
                <input
                  v-model="connForm.sshKeepaliveSecs"
                  class="field"
                  style="max-width: 72px"
                  :disabled="!connForm.sshEnabled"
                  placeholder="30"
                />
                <button
                  class="conn-link-btn"
                  type="button"
                  :disabled="!connForm.sshEnabled || !connForm.sshHost.trim()"
                  title="生成标准 ssh -N -L 端口转发命令并复制到剪贴板"
                  @click="copyGeneratedSshCommand"
                >
                  复制 ssh -L 命令
                </button>
                <button
                  class="btn btn-sm"
                  type="button"
                  :disabled="loadingSshConfig"
                  title="扫描并导入本机 ~/.ssh/config 主机与 ProxyJump 配置"
                  @click="importFromLocalSshConfig"
                >
                  {{ loadingSshConfig ? '读取中...' : '从 ~/.ssh/config 导入' }}
                </button>
              </div>
            </div>

            <div v-if="localSshConfigHosts.length > 0" class="conn-row">
              <label class="conn-row-label">~/.ssh/config 主机:</label>
              <select
                class="field"
                @change="applySshConfigHost(($event.target as HTMLSelectElement).value)"
              >
                <option value="">选择要套用的本机 SSH 主机...</option>
                <option v-for="entry in localSshConfigHosts" :key="entry.alias" :value="entry.alias">
                  {{ entry.alias }} ({{ entry.user ? `${entry.user}@` : '' }}{{ entry.hostName }}:{{ entry.port }}{{ entry.proxyJump ? ` via ${entry.proxyJump}` : '' }})
                </option>
              </select>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">多跳跳板机 (ProxyJump):</label>
              <div style="display: flex; flex-direction: column; gap: 6px; width: 100%">
                <div
                  v-for="(hop, hIdx) in connForm.sshJumpHosts"
                  :key="hIdx"
                  style="display: grid; grid-template-columns: 1.4fr 70px 1fr 1.2fr auto; gap: 5px; align-items: center"
                >
                  <input v-model="hop.host" class="field" :disabled="!connForm.sshEnabled" placeholder="跳板主机" />
                  <input v-model.number="hop.port" class="field" :disabled="!connForm.sshEnabled" placeholder="22" />
                  <input v-model="hop.username" class="field" :disabled="!connForm.sshEnabled" placeholder="用户" />
                  <input v-model="hop.keyFile" class="field" :disabled="!connForm.sshEnabled" placeholder="私钥路径(可选)" />
                  <button
                    class="icon-btn compact"
                    type="button"
                    :disabled="!connForm.sshEnabled"
                    title="移除此跳板机"
                    @click="removeSshJumpHop(hIdx)"
                  >
                    ×
                  </button>
                </div>
                <div style="display: flex; align-items: center; gap: 10px">
                  <button
                    class="btn btn-sm"
                    type="button"
                    :disabled="!connForm.sshEnabled"
                    @click="addSshJumpHop"
                  >
                    + 添加中转跳板机
                  </button>
                  <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 12px; cursor: pointer">
                    <input v-model="connForm.useSshAgent" type="checkbox" :disabled="!connForm.sshEnabled" />
                    <span>优先尝试本机 SSH Agent</span>
                  </label>
                </div>
              </div>
            </div>
          </div>

          <div class="conn-section-divider">
            <span>网络代理与云数据库短期免密鉴权</span>
          </div>

          <div class="conn-row">
            <label class="conn-row-label">SOCKS5 / HTTP 代理:</label>
            <input
              v-model="connForm.proxyUrl"
              class="field"
              placeholder="可选，如 socks5://127.0.0.1:1080 或 http://proxy.corp:8080"
            />
          </div>

          <div class="conn-row">
            <label class="conn-row-label">云短期鉴权模式:</label>
            <select v-model="connForm.cloudAuthType" class="field">
              <option value="">标准账号密码 / 证书</option>
              <option value="aws_iam">AWS RDS IAM 短期令牌</option>
              <option value="aliyun_ram">阿里云 RDS RAM 鉴权</option>
              <option value="azure_ad">Azure AD / Entra ID 令牌</option>
              <option value="kerberos">企业内网 Kerberos (GSSAPI)</option>
            </select>
          </div>

          <div
            v-if="connForm.cloudAuthType && connForm.cloudAuthType !== 'kerberos'"
            class="conn-rows"
            style="padding: 8px 10px; border: 1px dashed var(--border); border-radius: 6px; margin: 4px 0 8px"
          >
            <div class="conn-row">
              <label class="conn-row-label">区域 / Region:</label>
              <input v-model="cloudRegion" class="field" placeholder="如 us-east-1 / cn-hangzhou" />
            </div>
            <div class="conn-row">
              <label class="conn-row-label">Access Key ID:</label>
              <input v-model="cloudAccessKeyId" class="field" placeholder="仅用于本次动态换取临时令牌（不落盘明文）" />
            </div>
            <div class="conn-row">
              <label class="conn-row-label">Secret Access Key:</label>
              <input v-model="cloudSecretAccessKey" type="password" class="field" placeholder="留空则读取本机环境变量凭据" />
            </div>
            <div class="conn-row">
              <label class="conn-row-label" />
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="cloudTokenBusy"
                  @click="handleGenerateCloudAuthTokenTest"
                >
                  {{ cloudTokenBusy ? '签发中...' : '测试签发云动态令牌' }}
                </button>
                <span v-if="cloudTokenMsg" style="font-size: 11.5px; color: var(--text-secondary)">
                  {{ cloudTokenMsg }}
                </span>
              </div>
            </div>
          </div>

          <div class="conn-section-divider">
            <span>SSL / TLS 安全传输</span>
          </div>

          <div class="conn-row">
            <label class="conn-row-label" />
            <label style="display: inline-flex; align-items: center; gap: 8px; cursor: pointer; font-size: 12.5px; font-weight: 500">
              <input v-model="connForm.sslEnabled" type="checkbox" @change="isRedisEngine && syncUrlFromFields()" />
              <span>启用 SSL / TLS 加密连接 (Use SSL)</span>
            </label>
          </div>

          <div class="conn-rows" :class="{ 'conn-section-dim': !connForm.sslEnabled }">
            <div class="conn-row">
              <label class="conn-row-label">CA 根证书 (CA file):</label>
              <div class="conn-file-input-wrap">
                <input
                  v-model="connForm.sslCaCert"
                  class="field"
                  :disabled="!connForm.sslEnabled"
                  placeholder="可选，选择服务端 CA 证书 (.pem / .crt)"
                />
                <button
                  class="icon-btn compact"
                  type="button"
                  :disabled="!connForm.sslEnabled"
                  title="浏览 CA 证书文件"
                  @click="browseTlsOrKeyFile('ca')"
                >
                  浏览
                </button>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">使用信任库:</label>
              <div style="display: flex; align-items: center; gap: 16px; font-size: 12px">
                <label style="display: inline-flex; align-items: center; gap: 6px; cursor: pointer">
                  <input v-model="connForm.sslUseIdeTruststore" type="checkbox" :disabled="!connForm.sslEnabled" />
                  <span>Pacer 内置</span>
                </label>
                <label style="display: inline-flex; align-items: center; gap: 6px; cursor: pointer">
                  <input v-model="connForm.sslUseSystemTruststore" type="checkbox" :disabled="!connForm.sslEnabled" />
                  <span>操作系统信任库 (System)</span>
                </label>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">客户端证书:</label>
              <div class="conn-file-input-wrap">
                <input
                  v-model="connForm.sslClientCert"
                  class="field"
                  :disabled="!connForm.sslEnabled"
                  placeholder="Client certificate file (.pem / .crt)"
                />
                <button
                  class="icon-btn compact"
                  type="button"
                  :disabled="!connForm.sslEnabled"
                  title="浏览客户端证书文件"
                  @click="browseTlsOrKeyFile('cert')"
                >
                  浏览
                </button>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">客户端私钥:</label>
              <div class="conn-file-input-wrap">
                <input
                  v-model="connForm.sslClientKey"
                  class="field"
                  :disabled="!connForm.sslEnabled"
                  placeholder="Client key file (.key / .pem)"
                />
                <button
                  class="icon-btn compact"
                  type="button"
                  :disabled="!connForm.sslEnabled"
                  title="浏览客户端私钥文件"
                  @click="browseTlsOrKeyFile('key')"
                >
                  浏览
                </button>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">私钥密码:</label>
              <div class="conn-inline-pair">
                <div class="url-input-wrap">
                  <input
                    v-model="connForm.sslClientKeyPassword"
                    :type="showSslKeyPasswordPlain ? 'text' : 'password'"
                    class="field"
                    :disabled="!connForm.sslEnabled"
                    placeholder="可选（无密码留空）"
                  />
                  <button
                    class="url-expand-btn"
                    type="button"
                    :disabled="!connForm.sslEnabled"
                    title="显示 / 隐藏私钥密码"
                    @click="showSslKeyPasswordPlain = !showSslKeyPasswordPlain"
                  >
                    {{ showSslKeyPasswordPlain ? '隐藏' : '显示' }}
                  </button>
                </div>
                <label class="conn-row-label">保存:</label>
                <select v-model="connForm.sslClientKeyPwdSaveMode" class="field" :disabled="!connForm.sslEnabled">
                  <option value="forever">Forever</option>
                  <option value="session">Until restart</option>
                  <option value="never">Never</option>
                </select>
              </div>
            </div>

            <div class="conn-row">
              <label class="conn-row-label">校验模式 (Mode):</label>
              <select v-model="connForm.sslMode" class="field" style="max-width: 240px" :disabled="!connForm.sslEnabled">
                <option value="verify_identity">Verify Identity（严格校验主机名与证书）</option>
                <option value="verify_ca">Verify CA（校验证书链）</option>
                <option value="required">Require（必须加密且校验证书）</option>
                <option value="preferred">Preferred（优先加密且校验证书）</option>
                <option value="insecure">Insecure（跳过证书校验 · 仅限受信任内网）</option>
              </select>
            </div>
          </div>
        </div>

        <!-- TAB: SCHEMAS -->
        <div v-else-if="connTab === 'schemas'" class="conn-rows">
          <div class="schemas-toolbar">
            <div style="display: flex; align-items: center; gap: 4px">
              <button
                class="icon-btn compact"
                type="button"
                :disabled="loadingSchemas || busy"
                title="从目标数据库实时拉取全部数据库 / Schema"
                @click="refreshLiveSchemas"
              >
                <span>{{ loadingSchemas ? '拉取中...' : '刷新架构' }}</span>
              </button>
              <button
                class="icon-btn compact"
                type="button"
                title="勾选当前可见的全部架构"
                @click="selectAllVisibleSchemas"
              >
                全选
              </button>
              <button
                class="icon-btn compact"
                type="button"
                title="取消勾选当前可见架构"
                @click="clearSchemaSelections"
              >
                清空
              </button>
              <button
                class="icon-btn compact"
                type="button"
                :disabled="filteredSchemaRows.length === 0"
                title="反选当前可见架构的勾选状态"
                @click="invertSchemaSelections"
              >
                反选
              </button>
              <span
                v-if="fetchedSchemas.length > 0"
                style="font-size: 11px; color: var(--text-muted); margin-left: 6px; white-space: nowrap"
              >
                已选 {{ selectedSchemaCount }} / {{ fetchedSchemas.length }}
              </span>
            </div>
            <input
              v-model="schemaSearchText"
              class="field"
              style="max-width: 220px; padding: 3px 8px; font-size: 11.5px"
              placeholder="筛选数据库 / Schema 名称..."
            />
          </div>

          <div class="schemas-checklist-box">
            <label class="schema-check-row">
              <input
                type="checkbox"
                :checked="allSchemasChecked"
                :indeterminate.prop="allSchemasIndeterminate"
                @change="toggleAllSchemasRule($event)"
              />
              <span style="font-weight: 600">All schemas</span>
              <span style="font-size: 11px; color: var(--text-muted); margin-left: 6px">
                展示该实例全部可见数据库 / Schema
              </span>
            </label>

            <label class="schema-check-row">
              <input
                type="checkbox"
                :checked="defaultSchemaChecked"
                @change="toggleDefaultSchemaRule($event)"
              />
              <span>Default schema</span>
              <span v-if="connForm.database.trim()" style="font-size: 11px; color: var(--text-muted); margin-left: 6px">
                ({{ connForm.database.trim() }})
              </span>
            </label>

            <template v-if="filteredSchemaRows.length > 0">
              <div class="dropdown-sep" style="margin: 4px 0" />
              <label
                v-for="db in filteredSchemaRows"
                :key="db.name"
                class="schema-check-row"
              >
                <input
                  type="checkbox"
                  :checked="isLiveSchemaSelected(db.name)"
                  @change="toggleLiveSchemaCheckbox(db.name, $event)"
                />
                <span style="font-family: var(--font-mono)">{{ db.name }}</span>
                <span v-if="db.isSystem" class="pill pill-neutral" style="margin-left: auto">系统</span>
              </label>
            </template>
            <div v-else style="padding: 12px 8px; font-size: 11.5px; color: var(--text-secondary)">
              {{
                loadingSchemas
                  ? '⏳ 正在连接实例读取架构清单...'
                  : fetchedSchemas.length > 0 && schemaSearchText.trim()
                    ? `未找到包含「${schemaSearchText.trim()}」的数据库 / Schema`
                    : '尚未加载服务端数据库列表，可点击左上角「刷新架构」实时拉取，或直接在下方输入匹配规则。'
              }}
            </div>
          </div>

          <div class="conn-row align-start">
            <label class="conn-row-label" style="padding-top: 5px">架构模式 (Schema pattern):</label>
            <div class="url-input-wrap">
              <textarea
                v-if="schemaPatternExpanded"
                v-model="connForm.schemaPattern"
                class="field"
                rows="2"
                style="font-family: var(--font-mono); resize: vertical"
                placeholder="例如: app_*, prod_db, -tmp_*（支持通配符与负向排除 -）"
              />
              <input
                v-else
                v-model="connForm.schemaPattern"
                class="field"
                style="font-family: var(--font-mono)"
                placeholder="例如: app_*, prod_db, -tmp_*（留空显示全部）"
              />
              <button
                class="url-expand-btn"
                type="button"
                title="展开 / 折叠 Schema pattern"
                @click="schemaPatternExpanded = !schemaPatternExpanded"
              >
                ⤢
              </button>
            </div>
          </div>

          <div class="conn-row align-start">
            <label class="conn-row-label" style="padding-top: 5px">对象过滤器 (Object filter):</label>
            <div class="url-input-wrap">
              <textarea
                v-if="objectFilterExpanded"
                v-model="connForm.objectFilter"
                class="field"
                rows="2"
                style="font-family: var(--font-mono); resize: vertical"
                placeholder="例如: table:order_*, -*_bak, -tmp_*（支持 - 排除测试/备份表）"
              />
              <input
                v-else
                v-model="connForm.objectFilter"
                class="field"
                style="font-family: var(--font-mono)"
                placeholder="例如: table:order_*, -*_bak（支持过滤数据表与视图）"
              />
              <button
                class="url-expand-btn"
                type="button"
                title="展开 / 折叠 Object filter"
                @click="objectFilterExpanded = !objectFilterExpanded"
              >
                ⤢
              </button>
            </div>
          </div>
        </div>

        <!-- TAB: ADVANCED -->
        <div v-else-if="connTab === 'advanced'" class="conn-rows">
          <div style="display: flex; justify-content: space-between; align-items: center">
            <span style="font-size: 12px; color: var(--text-secondary)">
              JDBC URL 扩展连接参数（修改后自动同步到 URL）
            </span>
            <button class="btn btn-sm" @click="addAdvancedProp">+ 添加参数</button>
          </div>

          <div
            v-for="(kv, idx) in connForm.advancedProps"
            :key="idx"
            style="display: grid; grid-template-columns: 1fr 1fr auto; gap: 6px; align-items: center"
          >
            <input
              v-model="kv.key"
              class="field"
              style="font-family: var(--font-mono)"
              placeholder="参数名 (如 useSSL / serverTimezone)"
              @input="syncUrlFromFields"
            />
            <input
              v-model="kv.value"
              class="field"
              style="font-family: var(--font-mono)"
              placeholder="参数值 (如 false / Asia/Shanghai)"
              @input="syncUrlFromFields"
            />
            <button class="icon-btn compact" title="删除参数" @click="removeAdvancedProp(idx)">
              ×
            </button>
          </div>

          <div v-if="connForm.advancedProps.length === 0" class="empty-state" style="padding: 12px 0">
            暂无额外连接参数。点击右上角「+ 添加参数」，或直接在「常规」页的 URL 中拼接 `?key=value`。
          </div>
        </div>
      </div>

      <!-- Expandable Test / Schema Status Banner -->
      <div
        v-if="testingDraft || testResult"
        class="conn-banner"
        :class="testingDraft ? 'muted' : testResult?.ok ? 'ok' : 'err'"
      >
        <div class="conn-banner-head">
          <span class="conn-banner-summary" style="display: inline-flex; align-items: center; gap: 7px">
            <span
              class="conn-status-dot"
              :class="testingDraft ? 'testing' : testResult?.ok ? 'ok' : 'error'"
            />
            <template v-if="testingDraft">正在测试连接连通性...</template>
            <template v-else-if="testResult?.ok">{{ testResult.text }}</template>
            <template v-else>
              <span><strong>连接失败：</strong>{{ testResult?.text }}</span>
            </template>
          </span>
          <div style="display: inline-flex; align-items: center; gap: 8px; flex-shrink: 0">
            <button
              v-if="testResult && !testResult.ok && testResult.proxyHint && isPacerConnected"
              class="btn btn-primary btn-sm"
              type="button"
              @click="handleOneClickProxyRetry"
            >
              一键切换服务端代理重试
            </button>
            <button
              v-else-if="testResult && !testResult.ok && testResult.proxyHint && !isPacerConnected"
              class="btn btn-primary btn-sm"
              type="button"
              @click="emit('open-pacer-server', 'overview')"
            >
              登录 Pacer 服务端
            </button>
            <button
              v-if="
                testResult &&
                !testResult.ok &&
                !connForm.useServerProxy &&
                supportsLocalExternalDriver &&
                (testResult.proxyHint || /unsupported|driver|驱动|jdbc|odbc|兼容/i.test(testResult.text))
              "
              class="btn btn-sm"
              type="button"
              @click="emit('open-local-drivers', canonicalConnDbType)"
            >
              配置本地驱动
            </button>
            <button
              v-if="testResult && !testResult.ok"
              class="conn-link-btn"
              type="button"
              @click="bannerExpanded = !bannerExpanded"
            >
              {{ bannerExpanded ? '收起详情' : '查看详情' }}
            </button>
            <button
              v-if="testResult"
              class="icon-btn compact"
              type="button"
              title="关闭提示"
              @click="
                testResult = null;
                bannerExpanded = false;
              "
            >
              ×
            </button>
          </div>
        </div>
        <pre v-if="bannerExpanded && testResult" class="conn-banner-detail">{{ testResult.text }}</pre>
      </div>

      <!-- Footer: Left Test Connection + Engine label | Right OK / Cancel / Apply -->
      <div class="conn-modal-footer">
        <div class="conn-test-zone">
          <span
            class="conn-status-dot"
            :class="testingDraft ? 'testing' : testResult ? (testResult.ok ? 'ok' : 'error') : 'unknown'"
            :title="testingDraft ? '正在测试' : testResult ? (testResult.ok ? '连接正常' : '无法连接') : '未测试'"
          />
          <button
            class="conn-link-btn"
            style="font-weight: 600"
            :disabled="testingDraft || busy"
            @click="runInlineTestConnection"
          >
            {{ t('connTestBtn') }}
          </button>
          <span style="font-size: 11.5px; color: var(--text-muted)">
            {{ activeEngineMetaLabel }}
          </span>
        </div>

        <div style="display: flex; align-items: center; gap: 8px">
          <button class="btn btn-primary" :disabled="busy" @click="submitConnection(true)">
            {{ t('btnOk') }}
          </button>
          <button class="btn" @click="emit('close')">
            {{ t('btnCancel') }}
          </button>
          <button class="btn" :disabled="busy" @click="submitConnection(false)">
            {{ t('btnApply') }}
          </button>
        </div>
      </div>
      </div>
    </div>
  </div>

  <!-- 2. DBeaver Connection Import / Export Modal -->
  <div
    v-else-if="activeModal === 'import'"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card">
      <div class="modal-header">
        <span>{{ t('importModalTitle') }}</span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <!-- Cross-PC Pacer Connection Bundle (.pacer-conn): Direct Export & Import -->
      <div
        style="
          margin-bottom: 14px;
          padding: 12px 14px;
          border-radius: 10px;
          border: 1px solid var(--border);
          background: var(--bg-chrome);
        "
      >
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            flex-wrap: wrap;
            gap: 8px;
            margin-bottom: 8px;
          "
        >
          <span style="font-size: 12.5px; font-weight: 600">
            跨电脑迁移：导出 / 导入 Pacer 连接包 (.pacer-conn)
          </span>
          <span class="pill pill-dev">换电脑导入即可直接连接使用</span>
        </div>

        <div style="font-size: 11.5px; color: var(--text-secondary); margin-bottom: 8px">
          完整包含项目分组、主机端口、架构筛选、连接选项、用户名及密码（含跳板机密码），导出单个文件复制到另一台电脑即可一键导入直连。
        </div>

        <div style="display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 10px">
          <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; cursor: pointer">
            <input v-model="pacerBundleIncludePasswords" type="checkbox" />
            <span>包含用户名与密码凭据（默认开启）</span>
          </label>
          <input
            v-model="pacerBundleExportPass"
            type="password"
            autocomplete="off"
            class="field"
            style="flex: 1; min-width: 190px; font-size: 11.5px; padding: 4px 8px"
            placeholder="可选：设置文件传输加密口令（留空则新电脑免密一键导入）"
          />
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="busy"
            @click="emit('export-pacer-bundle', pacerBundleIncludePasswords, pacerBundleExportPass)"
          >
            导出 Pacer 连接包 (.pacer-conn)
          </button>
        </div>

        <div
          style="
            border-top: 1px solid var(--border-subtle);
            padding-top: 9px;
            display: flex;
            flex-direction: column;
            gap: 6px;
          "
        >
          <div style="display: flex; flex-wrap: wrap; align-items: center; gap: 6px">
            <input
              v-model="pacerBundleImportPath"
              class="field"
              style="flex: 1; min-width: 220px; font-size: 11.5px; padding: 4px 8px"
              placeholder="选择其他电脑导出的 .pacer-conn 连接包..."
            />
            <button type="button" class="btn btn-sm" :disabled="busy || inspectingPacerBundle" @click="browsePacerBundleFile">
              {{ inspectingPacerBundle ? '读取中...' : '选择连接包' }}
            </button>
            <select v-model="pacerBundleMergeMode" class="field" style="width: auto; font-size: 11.5px; padding: 4px 8px">
              <option value="merge">合并导入（保留本机已有）</option>
              <option value="replace">覆盖全部本地连接</option>
            </select>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="busy || !pacerBundleImportPath.trim()"
              @click="submitImportPacerBundle"
            >
              立即导入并使用
            </button>
          </div>

          <div
            v-if="inspectedPacerBundle"
            style="
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              gap: 6px;
              font-size: 11.5px;
              color: var(--text-secondary);
            "
          >
            <span class="pill" :class="inspectedPacerBundle.encrypted ? 'pill-test' : 'pill-dev'">
              {{ inspectedPacerBundle.encrypted ? '已设置传输加密口令' : '免密直连包' }}
            </span>
            <template v-if="!inspectedPacerBundle.encrypted">
              <span>
                含 {{ inspectedPacerBundle.projectCount }} 个项目、{{ inspectedPacerBundle.connectionCount }} 个连接、{{ inspectedPacerBundle.credentialCount }} 条凭据
              </span>
              <span v-if="inspectedPacerBundle.deviceName">· 来自 {{ inspectedPacerBundle.deviceName }}</span>
            </template>
            <template v-else>
              <span>请在下方输入导出时设置的传输加密口令以解密导入</span>
            </template>
          </div>

          <input
            v-if="inspectedPacerBundle?.encrypted || pacerBundleImportPass"
            v-model="pacerBundleImportPass"
            type="password"
            autocomplete="off"
            class="field"
            style="max-width: 340px; font-size: 11.5px; padding: 4px 8px"
            placeholder="输入导出连接包时设置的加密口令..."
          />
        </div>
      </div>

      <!-- Auto-Discovered Local DBeaver Workspaces -->
      <div style="margin-bottom: 14px">
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            margin-bottom: 6px;
          "
        >
          <span style="font-size: 12px; font-weight: 600">
            本机自动检测到的 DBeaver 连接文件
          </span>
          <button class="btn btn-sm" :disabled="scanningDbeaver" @click="scanLocalDbeaver">
            {{ scanningDbeaver ? '扫描中...' : t('dbeaverScanBtn') }}
          </button>
        </div>

        <label
          style="
            display: flex;
            align-items: center;
            gap: 6px;
            font-size: 11.5px;
            color: var(--text-secondary);
            margin-bottom: 8px;
            cursor: pointer;
          "
        >
          <input v-model="includeDbeaverPasswords" type="checkbox" />
          <span>{{ t('dbeaverIncludePwd') }}</span>
        </label>

        <div v-if="discoveredDbeaver.length > 0">
          <div v-for="item in discoveredDbeaver" :key="item.path" class="dbeaver-card">
            <div style="min-width: 0; flex: 1">
              <div style="display: flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 600">
                <span>{{ item.workspaceName }}</span>
                <span class="pill pill-dev">{{ item.connectionCount }} 个连接</span>
                <span class="pill pill-neutral">{{ item.format }}</span>
                <span v-if="item.hasCredentialsFile" class="pill pill-test">含密码库</span>
              </div>
              <div
                style="
                  font-size: 11px;
                  color: var(--text-secondary);
                  font-family: var(--font-mono);
                  overflow: hidden;
                  text-overflow: ellipsis;
                  white-space: nowrap;
                  margin-top: 2px;
                "
                :title="item.path"
              >
                {{ item.path }}
              </div>
            </div>
            <button
              class="btn btn-primary btn-sm"
              :disabled="busy"
              @click="emit('import-dbeaver-path', item.path, includeDbeaverPasswords)"
            >
              一键导入
            </button>
          </div>
        </div>
        <div
          v-else
          style="
            padding: 8px 10px;
            border-radius: 6px;
            background: var(--bg-editor);
            border: 1px dashed var(--border);
            font-size: 11.5px;
            color: var(--text-secondary);
          "
        >
          未在默认路径（%APPDATA%\DBeaverData\workspace6）检测到 DBeaver 工作区，可在下方手动选择 DBeaver 导出的 `.dbp` / `data-sources.json` 文件或 `.dbeaver` 目录。
        </div>
      </div>

      <!-- Manual File / Folder Path Import -->
      <div class="form-field" style="margin-bottom: 12px">
        <label>{{ t('importPathLabel') }}</label>
        <div style="display: flex; gap: 6px; flex-wrap: wrap">
          <input
            v-model="importPath"
            class="field"
            style="flex: 1; min-width: 240px"
            placeholder="例如：C:\Users\...\DBeaverData\workspace6\General\.dbeaver\data-sources.json 或 export.dbp"
          />
          <button class="btn" @click="browseDbeaverFile">{{ t('importPickFile') }}</button>
          <button class="btn" @click="browseDbeaverFolder">{{ t('importPickFolder') }}</button>
          <button
            class="btn btn-primary"
            :disabled="busy || !importPath.trim()"
            @click="emit('import-dbeaver-path', importPath.trim(), includeDbeaverPasswords)"
          >
            导入路径
          </button>
        </div>
      </div>

      <!-- Paste JSON / Legacy XML -->
      <div class="form-field" style="margin-bottom: 12px">
        <label>{{ t('importTextLabel') }}</label>
        <textarea
          v-model="importText"
          class="field"
          rows="5"
          style="font-family: var(--font-mono); resize: vertical"
          placeholder='{"connections": {"tidb-1": {"provider": "mysql", "driver": "tidb", "name": "policy-UAT", "configuration": {"url": "jdbc:mysql://9.20.160.17:4000", "user": "policy_d01_uat"}}}}'
        />
        <div style="display: flex; justify-content: flex-end; gap: 8px; margin-top: 6px">
          <button
            class="btn btn-primary"
            :disabled="busy || !importText.trim()"
            @click="emit('import-dbeaver-text', importText)"
          >
            {{ t('importRunBtn') }}
          </button>
        </div>
      </div>

      <!-- Export Pacer Connections & Credentials for DBeaver / Excel -->
      <div style="border-top: 1px solid var(--border); padding-top: 12px">
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            flex-wrap: wrap;
            gap: 8px;
            margin-bottom: 8px;
          "
        >
          <span style="font-size: 12px; font-weight: 600">
            导出 Pacer 数据源与账号凭据（给 DBeaver / Excel 使用）
          </span>
          <label
            style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; cursor: pointer"
          >
            <input v-model="exportIncludePasswords" type="checkbox" />
            <span>包含已保存的账号密码（DBeaver 格式自动加密）</span>
          </label>
        </div>

        <div style="display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px">
          <button
            class="btn btn-sm btn-primary"
            :disabled="busy"
            @click="emit('export-dbeaver-dbp', exportIncludePasswords)"
          >
            导出 DBeaver 项目包 (.dbp)
          </button>
          <button
            class="btn btn-sm"
            :disabled="busy"
            @click="emit('export-dbeaver-folder', exportIncludePasswords)"
          >
            导出 DBeaver 目录 (.dbeaver)
          </button>
          <button
            class="btn btn-sm"
            :disabled="busy"
            @click="emit('export-connections-xlsx', exportIncludePasswords)"
          >
            导出账号清单 Excel (.xlsx)
          </button>
          <button class="btn btn-sm" :disabled="busy" @click="emit('export-dbeaver-json')">
            {{ t('exportGenBtn') }}
          </button>
          <button
            v-if="exportedJson"
            class="btn btn-sm"
            @click="copyExportedJson"
          >
            {{ t('copyJson') }}
          </button>
        </div>

        <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 6px">
          提示：在 DBeaver 中选择「文件 → 导入 → DBeaver → 项目」打开导出的 `.dbp` 归档，即可完整还原连接分组、用户名与密码。
        </div>
        <pre v-if="exportedJson" class="code-viewer" style="max-height: 170px">{{ exportedJson }}</pre>
      </div>
    </div>
  </div>

  <!-- 3. File Encoding & Line Separator Modal -->
  <div
    v-else-if="activeModal === 'encoding' && encodingContext"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(560px, 92vw)">
      <div class="modal-header">
        <span>{{ t('encodingModalTitle') }}</span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <p style="margin: 0 0 12px; font-size: 12px; color: var(--text-secondary)">
        {{ t('encodingDesc') }}
      </p>

      <div
        style="
          padding: 9px 12px;
          background: var(--bg-editor);
          border: 1px solid var(--border);
          border-radius: 6px;
          margin-bottom: 12px;
          font-size: 12px;
          display: flex;
          flex-direction: column;
          gap: 4px;
        "
      >
        <div>
          <strong>文件：</strong>
          <span style="font-family: var(--font-mono)">
            {{ encodingContext.path || encodingContext.title }}
          </span>
        </div>
        <div style="color: var(--text-secondary)">
          当前状态：{{ encodingContext.encoding }}
          · {{ encodingContext.lineEnding }}
          · 共 {{ encodingContext.lineCount }} 行
          · {{ formatBytes(encodingContext.byteSize) }}
        </div>
      </div>

      <div class="form-grid" style="margin-bottom: 14px">
        <div class="form-field" style="grid-column: 1 / -1">
          <label>目标字符编码</label>
          <select v-model="selectedEncoding" class="field">
            <option v-for="enc in ENCODING_OPTIONS" :key="enc.value" :value="enc.value">
              {{ enc.label }}
            </option>
          </select>
        </div>

        <div class="form-field" style="grid-column: 1 / -1">
          <label>行尾换行符 (Line Separator)</label>
          <div style="display: flex; gap: 8px">
            <button
              class="btn"
              :class="{ 'btn-primary': selectedLineEnding === 'LF' }"
              @click="selectedLineEnding = 'LF'"
            >
              LF (\n · Unix / macOS / Git 推荐)
            </button>
            <button
              class="btn"
              :class="{ 'btn-primary': selectedLineEnding === 'CRLF' }"
              @click="selectedLineEnding = 'CRLF'"
            >
              CRLF (\r\n · Windows)
            </button>
          </div>
        </div>
      </div>

      <div style="display: flex; justify-content: space-between; gap: 8px; flex-wrap: wrap">
        <button
          class="btn"
          :disabled="!encodingContext.path || busy"
          :title="encodingContext.path ? '' : '仅磁盘文件支持重新解码'"
          @click="emit('reload-encoding', selectedEncoding)"
        >
          {{ t('encodingReload') }}
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
          <button class="btn btn-primary" @click="triggerConvertEncoding">
            {{ t('encodingConvert') }}
          </button>
        </div>
      </div>
    </div>
  </div>

  <!-- 4. High-Risk SQL Safety Guard Modal -->
  <div
    v-else-if="activeModal === 'danger' && dangerContext"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(620px, 92vw)">
      <div class="modal-header" style="color: var(--prod)">
        <span>{{ t('dangerTitle') }}</span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <p style="margin: 0 0 10px; font-size: 12px">{{ t('dangerDesc') }}</p>

      <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 10px">
        <span
          class="pill"
          :class="
            dangerContext.env === 'PROD'
              ? 'pill-prod'
              : dangerContext.env === 'TEST'
                ? 'pill-test'
                : 'pill-dev'
          "
        >
          {{ dangerContext.env }}
        </span>
        <strong>{{ dangerContext.profileName }}</strong>
        <span v-if="dangerContext.dbName" style="color: var(--text-secondary)">
          / {{ dangerContext.dbName }}
        </span>
      </div>

      <div
        v-for="(w, idx) in dangerContext.warnings"
        :key="idx"
        style="
          padding: 7px 10px;
          margin-bottom: 6px;
          border-radius: 5px;
          background: var(--prod-bg);
          border: 1px solid rgba(247, 84, 100, 0.35);
          font-size: 12px;
        "
      >
        <span class="pill pill-prod" style="margin-right: 6px">{{ w.level }}</span>
        <strong>{{ w.code }}</strong> — {{ w.message }}
      </div>

      <pre class="code-viewer" style="max-height: 200px; margin: 10px 0">{{ dangerContext.sql }}</pre>

      <div style="display: flex; justify-content: flex-end; gap: 8px; margin-top: 12px">
        <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
        <button class="btn btn-danger" @click="emit('confirm-danger')">
          {{ t('dangerConfirm') }}
        </button>
      </div>
    </div>
  </div>

  <!-- 4b. Parameterized SQL Execution Modal -->
  <div
    v-else-if="activeModal === 'params' && paramContext"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(700px, 94vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 7px">
          <span>SQL 参数绑定执行</span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <p style="margin: 0 0 10px; font-size: 12px; color: var(--text-secondary)">
        目标：<strong>{{ paramContext.profileName }}</strong>
        <template v-if="paramContext.dbName"> / {{ paramContext.dbName }}</template>
        · 检测到 <strong>{{ paramContext.params.length }}</strong> 个 SQL 参数（<code>:name</code> / <code>${name}</code> / <code>#{name}</code>），上次输入值已自动记忆：
      </p>

      <div
        style="
          max-height: 220px;
          overflow-y: auto;
          border: 1px solid var(--border);
          border-radius: 6px;
          margin-bottom: 10px;
        "
      >
        <table class="dg-grid" style="width: 100%">
          <thead>
            <tr>
              <th style="width: 150px">参数名</th>
              <th>绑定值（空值按 NULL）</th>
              <th style="width: 135px">类型转换</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="prm in paramContext.params" :key="prm.name">
              <td>
                <span class="pill pill-dev" style="font-family: var(--font-mono)">
                  {{ prm.rawSamples[0] || `:${prm.name}` }}
                </span>
              </td>
              <td>
                <input
                  v-model="paramInputs[prm.name].value"
                  class="field"
                  style="font-family: var(--font-mono); padding: 4px 7px"
                  placeholder="输入参数值（如 1001 或 VIP）"
                  @keydown.enter.prevent="submitBoundParams"
                />
              </td>
              <td>
                <select v-model="paramInputs[prm.name].mode" class="field" style="padding: 4px 6px">
                  <option value="auto">自动识别</option>
                  <option value="string">强制字符串</option>
                  <option value="raw">原样 SQL 片段</option>
                </select>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="form-field" style="margin-bottom: 12px">
        <label>参数替换后 SQL 实时预览：</label>
        <pre class="code-viewer" style="max-height: 150px; margin: 0">{{ substitutedParamPreview }}</pre>
      </div>

      <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
        <button
          class="btn btn-sm"
          @click="emit('run-params-raw', paramContext.statements)"
        >
          忽略参数 · 原样执行
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
          <button class="btn btn-primary" :disabled="busy" @click="submitBoundParams">
            绑定参数并执行
          </button>
        </div>
      </div>
    </div>
  </div>

  <!-- 5. Search Everywhere (Ctrl+K) Modal -->
  <div
    v-else-if="activeModal === 'search'"
    class="modal-backdrop"
    style="align-items: flex-start; padding-top: 12vh"
    @click.self="emit('close')"
  >
    <div class="search-modal">
      <div class="search-input-bar">
        <span style="color: var(--text-secondary)">⌘</span>
        <input
          ref="searchInputRef"
          v-model="searchQuery"
          placeholder="搜索数据源、数据表、打开的标签页、Markdown SQL 块或快捷操作..."
          @keydown="onSearchKeydown"
        />
        <span class="shortcut-hint">ESC</span>
      </div>
      <div class="search-results">
        <div
          v-for="(item, idx) in filteredSearchItems"
          :key="item.id"
          class="search-row"
          :class="{ active: idx === searchActiveIdx }"
          @mouseenter="searchActiveIdx = idx"
          @click="emit('select-search-item', item)"
        >
          <div style="min-width: 0">
            <div style="font-size: 12.5px; font-weight: 500">{{ item.label }}</div>
            <div style="font-size: 11px; opacity: 0.72">{{ item.detail }}</div>
          </div>
          <span class="pill pill-neutral">{{ item.badge }}</span>
        </div>
        <div v-if="filteredSearchItems.length === 0" class="empty-state">
          未找到匹配项，请尝试其他关键字。
        </div>
      </div>
    </div>
  </div>

  <!-- 6. Session Password Prompt Modal -->
  <div
    v-else-if="activeModal === 'password' && passwordProfile"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(440px, 90vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 6px">
          {{ t('passwordPromptTitle') }}
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <p style="margin: 0 0 8px; font-size: 12px">
        连接目标：<strong>{{ passwordProfile.name }}</strong>
      </p>
      <p style="margin: 0 0 12px; font-size: 11px; color: var(--text-secondary)">
        {{ t('passwordPromptHint') }}
      </p>

      <input
        ref="passwordInputRef"
        v-model="sessionPassword"
        type="password"
        class="field"
        placeholder="请输入数据库访问密码..."
        @keydown.enter="submitPasswordPrompt"
      />

      <div style="display: flex; justify-content: flex-end; gap: 8px; margin-top: 14px">
        <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitPasswordPrompt">
          {{ t('btnConnect') }}
        </button>
      </div>
    </div>
  </div>

  <!-- 7. Interactive Keymap & SQL Live Templates Modal -->
  <div
    v-else-if="activeModal === 'shortcuts'"
    class="modal-backdrop"
    @click.self="
      cancelRecordingKey();
      emit('close');
    "
  >
    <div class="modal-card" style="width: min(820px, 95vw)">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <span style="display: inline-flex; align-items: center; gap: 7px">
            <span>{{ shortcutsSubTab === 'keymap' ? '快捷键配置 (Keymap)' : 'SQL 缩写模板 (Tab 展开)' }}</span>
          </span>
          <div style="display: inline-flex; gap: 4px">
            <button
              class="btn btn-sm"
              :class="{ 'btn-primary': shortcutsSubTab === 'keymap' }"
              @click="shortcutsSubTab = 'keymap'"
            >
              键盘快捷键 (Keymap)
            </button>
            <button
              class="btn btn-sm"
              :class="{ 'btn-primary': shortcutsSubTab === 'templates' }"
              @click="shortcutsSubTab = 'templates'"
            >
              SQL 缩写模板 (sel + Tab) · {{ enabledLiveTemplateCount }}
            </button>
          </div>
        </div>
        <button
          class="icon-btn compact"
          @click="
            cancelRecordingKey();
            emit('close');
          "
        >
          ×
        </button>
      </div>

      <template v-if="shortcutsSubTab === 'keymap'">
      <!-- Preset & Search Controls -->
      <div
        style="
          display: flex;
          align-items: center;
          justify-content: space-between;
          gap: 8px;
          flex-wrap: wrap;
          margin-bottom: 10px;
        "
      >
        <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
          <input
            v-model="keymapSearch"
            class="field"
            style="width: 210px; padding: 4px 8px"
            placeholder="搜索功能名称或快捷键..."
          />
          <button
            class="btn btn-sm"
            :class="{ 'btn-primary': userKeymap.activePreset.value === 'idea' }"
            @click="
              userKeymap.applyPreset('idea');
              emit('notify', '已切换为 JetBrains IDEA 默认快捷键方案');
            "
          >
            JetBrains IDEA 默认
          </button>
          <button
            class="btn btn-sm"
            :class="{ 'btn-primary': userKeymap.activePreset.value === 'vscode' }"
            @click="
              userKeymap.applyPreset('vscode');
              emit('notify', '已切换为 VS Code / DBeaver 快捷方案');
            "
          >
            VS Code / DBeaver
          </button>
        </div>

        <div style="display: flex; align-items: center; gap: 10px">
          <label
            style="
              display: inline-flex;
              align-items: center;
              gap: 5px;
              font-size: 11.5px;
              color: var(--text-secondary);
              cursor: pointer;
            "
          >
            <input
              type="checkbox"
              :checked="userKeymap.doubleShiftSearch.value"
              @change="userKeymap.setDoubleShiftSearch(($event.target as HTMLInputElement).checked)"
            />
            <span>双击 Shift 随处搜索</span>
          </label>
          <button
            class="btn btn-sm"
            @click="
              userKeymap.resetAllBindings();
              emit('notify', '已恢复全部默认快捷键');
            "
          >
            恢复默认
          </button>
        </div>
      </div>

      <!-- Category Filter Tabs -->
      <div style="display: flex; gap: 5px; flex-wrap: wrap; margin-bottom: 10px">
        <button
          class="icon-btn compact"
          :class="{ active: keymapCategory === 'ALL' }"
          @click="keymapCategory = 'ALL'"
        >
          全部 ({{ SHORTCUT_ACTIONS.length }})
        </button>
        <button
          v-for="(meta, catKey) in SHORTCUT_CATEGORY_LABELS"
          :key="catKey"
          class="icon-btn compact"
          :class="{ active: keymapCategory === catKey }"
          @click="keymapCategory = catKey"
        >
          {{ locale === 'zh-CN' ? meta.zh : meta.en }}
        </button>
      </div>

      <!-- Conflict Prompt Banner -->
      <div
        v-if="keymapConflict"
        style="
          display: flex;
          align-items: center;
          justify-content: space-between;
          gap: 8px;
          padding: 8px 10px;
          margin-bottom: 10px;
          border-radius: 6px;
          background: var(--test-bg);
          border: 1px solid rgba(224, 168, 46, 0.45);
          font-size: 12px;
        "
      >
        <span>
          快捷键 <strong style="font-family: var(--font-mono)">{{ formatComboDisplay(keymapConflict.combo) }}</strong>
          已被「<strong>{{ keymapConflict.conflictWith.labelZh }}</strong>」占用，是否覆盖？
        </span>
        <div style="display: flex; gap: 6px; flex-shrink: 0">
          <button class="btn btn-sm" @click="keymapConflict = null">取消</button>
          <button class="btn btn-sm btn-primary" @click="applyConflictOverwrite">
            覆盖并清空原绑定
          </button>
        </div>
      </div>

      <!-- Action List Table -->
      <div style="max-height: 360px; overflow-y: auto; border: 1px solid var(--border); border-radius: 6px">
        <table class="dg-grid" style="border: none">
          <thead>
            <tr>
              <th>功能说明</th>
              <th style="width: 105px">分组</th>
              <th style="width: 205px">当前快捷键</th>
              <th style="width: 120px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="act in filteredKeymapActions" :key="act.id">
              <td style="white-space: normal; font-family: var(--font-ui)">
                {{ locale === 'zh-CN' ? act.labelZh : act.labelEn }}
              </td>
              <td>
                <span class="pill pill-neutral">
                  {{ locale === 'zh-CN' ? SHORTCUT_CATEGORY_LABELS[act.category].zh : SHORTCUT_CATEGORY_LABELS[act.category].en }}
                </span>
              </td>
              <td>
                <span v-if="recordingActionId === act.id" class="keymap-record-box">
                  请按下新组合键 (Esc 取消 / Backspace 清空)...
                </span>
                <button
                  v-else
                  class="pill pill-neutral"
                  style="
                    font-family: var(--font-mono);
                    cursor: pointer;
                    border: 1px solid var(--border);
                  "
                  title="点击录制新快捷键"
                  @click="startRecordingKey(act.id)"
                >
                  {{ userKeymap.getDisplay(act.id) }}
                </button>
              </td>
              <td>
                <div style="display: flex; align-items: center; gap: 4px">
                  <button
                    v-if="recordingActionId === act.id"
                    class="btn btn-sm"
                    @click="cancelRecordingKey"
                  >
                    取消
                  </button>
                  <button
                    v-else
                    class="btn btn-sm"
                    @click="startRecordingKey(act.id)"
                  >
                    修改
                  </button>
                  <button
                    v-if="userKeymap.getCombo(act.id) !== act.defaultCombo"
                    class="btn btn-sm"
                    title="恢复此项默认快捷键"
                    @click="userKeymap.resetBinding(act.id)"
                  >
                    重置
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div
        style="
          display: flex;
          align-items: center;
          justify-content: space-between;
          margin-top: 12px;
          font-size: 11px;
          color: var(--text-secondary);
        "
      >
        <span>
          提示：点击任意快捷键徽章后直接按组合键即可生效（如
          {{ IS_MAC ? '⌘+Q、F5、⌥+L' : 'Ctrl+Q、F5、Alt+L' }}），修改立即自动保存。
        </span>
        <button
          class="btn btn-primary"
          @click="
            cancelRecordingKey();
            emit('close');
          "
        >
          {{ t('btnClose') }}
        </button>
      </div>
      </template>

      <!-- Subtab 2: SQL Live Templates Manager -->
      <template v-else>
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 8px;
            flex-wrap: wrap;
            margin-bottom: 8px;
          "
        >
          <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
            <input
              v-model="templateSearch"
              class="field"
              style="width: 220px; padding: 4px 8px"
              placeholder="搜索缩写词、说明或 SQL..."
            />
            <button class="btn btn-sm btn-primary" @click="openCreateTemplateForm">
              + 新建缩写模板
            </button>
          </div>
          <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
            <button class="btn btn-sm" @click="copyLiveTemplatesJson">
              导出 JSON
            </button>
            <button
              class="btn btn-sm"
              @click="
                templateImportVisible = !templateImportVisible;
                templateFormVisible = false;
              "
            >
              导入 JSON
            </button>
            <button
              class="btn btn-sm"
              @click="
                liveTemplates.resetToDefaults();
                emit('notify', '已恢复全部内置 SQL 缩写模板');
              "
            >
              恢复默认
            </button>
          </div>
        </div>

        <div style="display: flex; gap: 5px; flex-wrap: wrap; margin-bottom: 10px">
          <button
            class="icon-btn compact"
            :class="{ active: templateCategoryFilter === 'ALL' }"
            @click="templateCategoryFilter = 'ALL'"
          >
            全部 ({{ liveTemplates.templates.length }})
          </button>
          <button
            v-for="(meta, catKey) in LIVE_TEMPLATE_CATEGORY_LABELS"
            :key="catKey"
            class="icon-btn compact"
            :class="{ active: templateCategoryFilter === catKey }"
            @click="templateCategoryFilter = catKey"
          >
            {{ meta.zh }}
          </button>
        </div>

        <!-- Inline Add / Edit Live Template Form -->
        <div
          v-if="templateFormVisible"
          style="
            padding: 10px 12px;
            margin-bottom: 10px;
            border: 1px solid var(--accent);
            border-radius: 6px;
            background: var(--bg-chrome);
          "
        >
          <div
            style="
              display: grid;
              grid-template-columns: 150px 1fr 130px;
              gap: 8px;
              margin-bottom: 8px;
            "
          >
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">
                缩写词 (Tab 触发)
              </div>
              <input
                v-model="templateForm.abbrev"
                class="field"
                style="font-family: var(--font-mono)"
                placeholder="如: sel / myq"
              />
            </div>
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">
                模板说明
              </div>
              <input
                v-model="templateForm.description"
                class="field"
                placeholder="如: 按状态分组统计最近订单"
              />
            </div>
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">
                分类
              </div>
              <select v-model="templateForm.category" class="field">
                <option v-for="(meta, cKey) in LIVE_TEMPLATE_CATEGORY_LABELS" :key="cKey" :value="cKey">
                  {{ meta.zh }}
                </option>
              </select>
            </div>
          </div>

          <div
            v-if="templateAbbrevConflict"
            style="
              padding: 4px 8px;
              margin-bottom: 6px;
              border-radius: 4px;
              background: var(--test-bg);
              color: var(--test);
              font-size: 11px;
            "
          >
            注意：缩写 <code>{{ templateForm.abbrev }}</code> 已被另一条模板「{{ templateAbbrevConflict.description }}」使用，保存将优先命中列表靠前的模板。
          </div>

          <div
            style="
              display: flex;
              align-items: center;
              justify-content: space-between;
              gap: 6px;
              flex-wrap: wrap;
              margin-bottom: 5px;
            "
          >
            <span style="font-size: 11px; color: var(--text-secondary)">
              SQL 展开模板（支持 <code>${1:table}</code> / <code>${2:column}</code> / <code>${LIMIT_CLAUSE}</code> 同步顶部行数限制 / <code>$END$</code>）：
            </span>
            <div style="display: flex; gap: 4px; flex-wrap: wrap">
              <button class="icon-btn compact" @click="insertTemplateToken('${1:table}')">+ 表占位 ${1:table}</button>
              <button class="icon-btn compact" @click="insertTemplateToken('${2:column}')">+ 列占位 ${2:column}</button>
              <button class="icon-btn compact" @click="insertTemplateToken('${3:value}')">+ 值占位 ${3:value}</button>
              <button class="icon-btn compact" @click="insertTemplateToken('${LIMIT_CLAUSE}')">+ 行数限制 ${LIMIT_CLAUSE}</button>
              <button class="icon-btn compact" @click="insertTemplateToken('${0}')">+ 结束光标 ${0}</button>
            </div>
          </div>

          <textarea
            ref="templateTextareaRef"
            v-model="templateForm.template"
            class="field"
            rows="4"
            style="font-family: var(--font-mono); font-size: 12px; margin-bottom: 6px"
            placeholder="SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}"
          />

          <div
            style="
              display: flex;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
              flex-wrap: wrap;
            "
          >
            <span style="font-size: 11px; color: var(--text-secondary); font-family: var(--font-mono)">
              展开预览：{{ formatTemplatePreview(templateForm.template, props.engineKey || 'mysql', props.maxRowsLimit) }}
            </span>
            <div style="display: flex; gap: 6px">
              <button
                class="btn btn-sm"
                @click="
                  templateFormVisible = false;
                  editingTemplateId = null;
                "
              >
                {{ t('btnCancel') }}
              </button>
              <button class="btn btn-sm btn-primary" @click="saveTemplateForm">
                保存模板
              </button>
            </div>
          </div>
        </div>

        <!-- Inline Import JSON Box -->
        <div
          v-if="templateImportVisible"
          style="
            padding: 10px 12px;
            margin-bottom: 10px;
            border: 1px solid var(--border);
            border-radius: 6px;
            background: var(--bg-chrome);
          "
        >
          <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 5px">
            粘贴 Pacer SQL 缩写模板 JSON 数组（同缩写自动更新，新缩写自动新增）：
          </div>
          <textarea
            v-model="templateImportText"
            class="field"
            rows="4"
            style="font-family: var(--font-mono); font-size: 11.5px; margin-bottom: 6px"
            placeholder='[{"abbrev":"sel20","description":"查询前20行","category":"query","template":"SELECT * FROM ${1:table} LIMIT 20;${0}"}]'
          />
          <div style="display: flex; justify-content: flex-end; gap: 6px">
            <button class="btn btn-sm" @click="templateImportVisible = false">{{ t('btnCancel') }}</button>
            <button class="btn btn-sm btn-primary" @click="runImportLiveTemplates">确认导入</button>
          </div>
        </div>

        <!-- Template List Table -->
        <div
          style="
            max-height: 360px;
            overflow-y: auto;
            border: 1px solid var(--border);
            border-radius: 6px;
          "
        >
          <table class="dg-grid" style="width: 100%">
            <thead>
              <tr>
                <th style="width: 44px">启用</th>
                <th style="width: 110px">缩写 + Tab</th>
                <th style="width: 190px">说明</th>
                <th>SQL 展开模板</th>
                <th style="width: 100px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="tpl in filteredLiveTemplates" :key="tpl.id">
                <td style="text-align: center">
                  <input
                    type="checkbox"
                    :checked="tpl.enabled"
                    @change="liveTemplates.toggleTemplate(tpl.id)"
                  />
                </td>
                <td>
                  <span
                    class="pill pill-dev"
                    style="font-family: var(--font-mono); font-weight: 700"
                  >
                    {{ tpl.abbrev }}
                  </span>
                  <span style="font-size: 10px; color: var(--text-muted); margin-left: 3px">Tab</span>
                </td>
                <td style="font-size: 12px">{{ tpl.description }}</td>
                <td
                  style="
                    font-family: var(--font-mono);
                    font-size: 11.5px;
                    color: var(--text-secondary);
                    max-width: 280px;
                    overflow: hidden;
                    text-overflow: ellipsis;
                    white-space: nowrap;
                  "
                  :title="tpl.template"
                >
                  {{ formatTemplatePreview(tpl.template, props.engineKey || 'mysql', props.maxRowsLimit) }}
                </td>
                <td>
                  <div style="display: flex; gap: 4px">
                    <button class="btn btn-sm" @click="openEditTemplateForm(tpl)">编辑</button>
                    <button
                      class="btn btn-sm"
                      @click="
                        liveTemplates.deleteTemplate(tpl.id);
                        emit('notify', `已删除模板: ${tpl.abbrev}`);
                      "
                    >
                      删除
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            margin-top: 12px;
            font-size: 11px;
            color: var(--text-secondary);
          "
        >
          <span>
            用法：在 SQL 编辑器输入 <code>sel</code> 后按 <kbd>Tab</kbd>，立即展开并弹出当前数据库可选表；选择表后再按 <kbd>Tab</kbd> 自动跳转到字段位置并提示该表字段。
          </span>
          <button
            class="btn btn-primary"
            @click="
              cancelRecordingKey();
              emit('close');
            "
          >
            {{ t('btnClose') }}
          </button>
        </div>
      </template>
    </div>
  </div>

  <!-- 8. Project Create / Edit Modal -->
  <div
    v-else-if="activeModal === 'project'"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(520px, 92vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 7px">
          <span
            class="project-dot"
            :style="{ background: projectForm.color || 'var(--accent)', width: '9px', height: '9px' }"
          />
          {{ editingProject ? t('projectModalEdit') : t('projectModalCreate') }}
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <div class="conn-rows">
        <div class="conn-row">
          <label class="conn-row-label">{{ t('projectName') }}:</label>
          <input
            v-model="projectForm.name"
            class="field"
            placeholder="例如：保险核心 UAT / 订单微服务集群"
            @keydown.enter="submitProjectForm"
          />
        </div>

        <div class="conn-row">
          <label class="conn-row-label">{{ t('projectColor') }}:</label>
          <div style="display: flex; align-items: center; gap: 8px">
            <button
              v-for="clr in PROJECT_COLORS"
              :key="clr"
              type="button"
              style="
                width: 22px;
                height: 22px;
                border-radius: 5px;
                border: 2px solid transparent;
                cursor: pointer;
              "
              :style="{
                background: clr,
                borderColor: projectForm.color === clr ? 'var(--text-primary)' : 'transparent',
              }"
              @click="projectForm.color = clr"
            />
          </div>
        </div>

        <div class="conn-row">
          <label class="conn-row-label">{{ t('projectDesc') }}:</label>
          <input
            v-model="projectForm.description"
            class="field"
            placeholder="可选，说明该项目包含的业务库与环境"
          />
        </div>

        <div class="conn-row">
          <label class="conn-row-label">绑定目录:</label>
          <div style="display: flex; gap: 6px">
            <input
              v-model="projectForm.rootDir"
              class="field"
              placeholder="可选，切换项目时自动挂载该目录的 .md / .sql 文件"
            />
            <button class="btn btn-sm" @click="browseProjectRootDir">选择...</button>
          </div>
        </div>
      </div>

      <div
        style="
          display: flex;
          align-items: center;
          justify-content: space-between;
          margin-top: 16px;
          padding-top: 12px;
          border-top: 1px solid var(--border);
        "
      >
        <button
          v-if="editingProject && projects.length > 1"
          class="btn btn-danger"
          :disabled="busy"
          @click="emit('delete-project', editingProject.id)"
        >
          {{ t('deleteProject') }}
        </button>
        <span v-else />
        <div style="display: flex; gap: 8px">
          <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
          <button class="btn btn-primary" :disabled="busy || !projectForm.name.trim()" @click="submitProjectForm">
            {{ t('btnSave') }}
          </button>
        </div>
      </div>
    </div>
  </div>

  <!-- 9. Editable Result Grid -> Generated SQL Preview & Confirm Execute Modal -->
  <div
    v-else-if="activeModal === 'grid-sql' && gridSqlContext"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(740px, 94vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 6px">
          预览并执行数据修改 SQL
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
        <span
          class="pill"
          :class="
            gridSqlContext.profileEnv === 'PROD'
              ? 'pill-prod'
              : gridSqlContext.profileEnv === 'TEST'
                ? 'pill-test'
                : 'pill-dev'
          "
        >
          {{ gridSqlContext.profileEnv }}
        </span>
        <strong>{{ gridSqlContext.profileName }}</strong>
        <span style="color: var(--text-secondary)">
          / {{ gridSqlContext.dbName || 'default' }} · 表
          <code style="font-family: var(--font-mono)">{{ gridSqlContext.tableName }}</code>
        </span>
        <span
          v-if="gridSqlContext.plan.keyStrategy === 'primary_key' || (gridSqlContext.plan.usedPrimaryKey && !gridSqlContext.plan.keyStrategy)"
          class="pill pill-dev"
          title="每条修改均按表主键生成 WHERE，确保单条数据唯一性"
        >
          主键唯一锁定: {{ gridSqlContext.plan.keyColumns.join(', ') }}
        </span>
        <span
          v-else-if="gridSqlContext.plan.keyStrategy === 'unique_index'"
          class="pill pill-dev"
          title="该表无主键，已自动按唯一索引列定位单条数据"
        >
          唯一索引锁定: {{ gridSqlContext.plan.keyColumns.join(', ') }}
        </span>
        <span
          v-else-if="gridSqlContext.plan.keyStrategy === 'custom_key'"
          class="pill pill-test"
        >
          自定义定位列: {{ gridSqlContext.plan.keyColumns.join(', ') }}
        </span>
        <span v-else class="pill pill-test">
          无主键（全列精确匹配）
        </span>
      </div>

      <div
        v-if="gridSqlContext.profileEnv === 'PROD'"
        style="
          padding: 8px 10px;
          margin-bottom: 10px;
          border-radius: 6px;
          background: var(--prod-bg);
          border: 1px solid rgba(247, 84, 100, 0.45);
          color: var(--prod);
          font-size: 12px;
        "
      >
        当前目标属于 <strong>PROD 生产环境</strong>，请仔细确认以下生成的 SQL 与 WHERE 条件无误后再点击「确认执行」！
      </div>

      <div
        v-if="gridSqlContext.plan.warning"
        style="
          padding: 7px 10px;
          margin-bottom: 10px;
          border-radius: 6px;
          background: var(--test-bg);
          border: 1px solid rgba(224, 168, 46, 0.4);
          color: var(--test);
          font-size: 11.5px;
        "
      >
        {{ gridSqlContext.plan.warning }}
      </div>

      <div class="form-field">
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 8px;
            flex-wrap: wrap;
            margin-bottom: 5px;
          "
        >
          <label style="margin: 0">
            以下为根据表格修改自动生成的 SQL（支持执行前手工微调，按分号逐条执行）：
          </label>
          <div
            v-if="gridSqlContext.plan.canMergePkIn && gridSqlContext.plan.mergedStatements"
            style="display: inline-flex; gap: 4px"
          >
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': gridSqlMergeView === 'per_row' }"
              title="每条记录独立一条带主键 WHERE 的 UPDATE（推荐，单条可审可删）"
              @click="switchGridSqlMergeView('per_row')"
            >
              逐条按主键 UPDATE
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': gridSqlMergeView === 'merge_pk_in' }"
              title="将同值批量更新合并为单条 WHERE pk IN (...)"
              @click="switchGridSqlMergeView('merge_pk_in')"
            >
              合并为主键 IN (...)
            </button>
          </div>
        </div>
        <textarea
          v-model="editableGridSql"
          class="field"
          rows="9"
          style="font-family: var(--font-mono); font-size: 12px; line-height: 1.55; resize: vertical"
        />
      </div>

      <div
        style="
          display: flex;
          align-items: center;
          justify-content: space-between;
          margin-top: 14px;
          padding-top: 10px;
          border-top: 1px solid var(--border);
        "
      >
        <button class="btn" @click="copyGridSqlText">
          复制 SQL
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
          <button
            class="btn"
            :class="gridSqlContext.profileEnv === 'PROD' ? 'btn-danger' : 'btn-primary'"
            :disabled="busy || !editableGridSql.trim()"
            @click="confirmExecuteGridSql"
          >
            确认执行并刷新结果集
          </button>
        </div>
      </div>
    </div>
  </div>

  <!-- 10. Unsaved Disk Document Close Confirmation Modal -->
  <div
    v-else-if="activeModal === 'unsaved' && unsavedContext"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div class="modal-card" style="width: min(460px, 92vw)">
      <div class="modal-header" style="color: var(--test)">
        <span style="display: inline-flex; align-items: center; gap: 6px">
          <span>保存文件更改？</span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <p style="margin: 0 0 8px; font-size: 12.5px">
        文档 <strong>{{ unsavedContext.title }}</strong> 包含尚未保存的修改，关闭前是否保存？
      </p>
      <p
        v-if="unsavedContext.path"
        style="
          margin: 0 0 14px;
          font-size: 11px;
          color: var(--text-secondary);
          font-family: var(--font-mono);
          word-break: break-all;
        "
      >
        {{ unsavedContext.path }}
      </p>

      <div style="display: flex; justify-content: flex-end; gap: 8px; margin-top: 12px">
        <button class="btn" @click="emit('close')">{{ t('btnCancel') }}</button>
        <button class="btn btn-danger" @click="emit('unsaved-discard-close')">
          不保存并关闭
        </button>
        <button class="btn btn-primary" :disabled="busy" @click="emit('unsaved-save-close')">
          保存并关闭
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.conn-proxy-guide-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--accent-soft);
  border: 1px solid rgba(0, 122, 255, 0.24);
}
.conn-proxy-guide-text {
  display: flex;
  flex-direction: column;
  gap: 3px;
  flex: 1;
  min-width: 220px;
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--text-secondary);
}
.conn-proxy-guide-text strong {
  font-size: 12.5px;
  color: var(--accent);
}
.conn-proxy-guide-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  flex-shrink: 0;
}
.conn-channel-card,
.conn-local-driver-card {
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
</style>
