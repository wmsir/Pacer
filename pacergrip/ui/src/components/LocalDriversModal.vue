<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue';
import {
  downloadOfficialJdbcDriver,
  listDownloadableJdbcDrivers,
  localDriversBindEngine,
  localDriversDeleteJar,
  localDriversImportJar,
  localDriversOpenDir,
  localDriversOverview,
  localDriversRescan,
  localDriversSetConfig,
  localDriversTest,
  normalizeLocalDbType,
  parsePacerError,
  pickJdbcDriverJar,
  pickLocalDriversDir,
  type DownloadableJdbcDriverDto,
  type LocalDriverEngineBindingDto,
  type LocalDriverJarDto,
  type LocalDriverOverviewDto,
  type LocalDriverTestResultDto,
} from '../api/ipc';

const props = defineProps<{
  visible: boolean;
  initialDbType?: string | null;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'updated'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

interface EngineRowDraft {
  mode: 'builtin' | 'jdbc' | 'odbc';
  jarFileName: string;
  driverClassName: string;
  odbcDriverName: string;
  odbcConnectionString: string;
}

interface EngineLiveTestDraft {
  jdbcUrl: string;
  username: string;
  password: string;
}

const DEFAULT_URL_PLACEHOLDERS: Record<string, string> = {
  mysql: 'jdbc:mysql://127.0.0.1:3306/mysql',
  mariadb: 'jdbc:mariadb://127.0.0.1:3306/mysql',
  tidb: 'jdbc:mysql://127.0.0.1:4000/test',
  oceanbase: 'jdbc:oceanbase://127.0.0.1:2881/test',
  postgresql: 'jdbc:postgresql://127.0.0.1:5432/postgres',
  opengauss: 'jdbc:opengauss://127.0.0.1:5432/postgres',
  kingbase: 'jdbc:kingbase8://127.0.0.1:54321/test',
  oracle: 'jdbc:oracle:thin:@//127.0.0.1:1521/ORCL',
  dameng: 'jdbc:dm://127.0.0.1:5236/DAMENG',
  sqlserver: 'jdbc:sqlserver://127.0.0.1:1433;databaseName=master',
  clickhouse: 'jdbc:clickhouse://127.0.0.1:8123/default',
};

const overview = ref<LocalDriverOverviewDto | null>(null);
const loading = ref(false);
const rescanning = ref(false);
const configBusy = ref(false);
const errorMsg = ref('');
const noticeMsg = ref('');

const showOdbcDrawer = ref(false);

// Inline JAR import strip state
const pendingImportPath = ref('');
const pendingImportDbType = ref('');
const pendingImportDriverClass = ref('');
const importingJar = ref(false);

// Per-engine editable row drafts & operations
const rowDrafts = reactive<Record<string, EngineRowDraft>>({});
const manualOdbcByDb = reactive<Record<string, boolean>>({});
const savingDbType = ref<string | null>(null);
const testingDbType = ref<string | null>(null);
const expandedLiveTestDb = ref<string | null>(null);
const liveTestDrafts = reactive<Record<string, EngineLiveTestDraft>>({});
const testResultsByDb = ref<Record<string, LocalDriverTestResultDto>>({});

// JAR deletion inline confirm
const confirmDeleteJar = ref<string | null>(null);
const deletingJarName = ref<string | null>(null);

// Official online JDBC driver catalog
const downloadableDrivers = ref<DownloadableJdbcDriverDto[]>([]);
const loadingCatalog = ref(false);
const downloadingDriverKey = ref<string | null>(null);

// Highlighted engine when opened from connection form
const highlightedDbType = ref('');

const normalizedFocusDb = computed(() => normalizeLocalDbType(props.initialDbType));

const activeTakeoverCount = computed(() => {
  const list = overview.value?.engines ?? [];
  return list.filter((e) => e.mode === 'jdbc' || e.mode === 'odbc').length;
});

const readyEngineCount = computed(() => {
  const list = overview.value?.engines ?? [];
  return list.filter((e) => e.status === 'READY').length;
});

const odbcBridgeLabel = computed(() => {
  const env = overview.value?.env;
  if (!env) return '';
  if (!env.odbcBridgeAvailable) return '未检测到系统 ODBC 桥接';
  const kind = (env.odbcBridgeKind || '').toLowerCase();
  if (kind.includes('dotnet') || kind.includes('windows')) return '系统 ODBC 桥接就绪';
  if (kind.includes('pyodbc')) return 'ODBC 桥接就绪 (pyodbc)';
  if (kind.includes('isql')) return 'ODBC 桥接就绪 (isql)';
  return 'ODBC 桥接就绪';
});

const javaStatusSummary = computed(() => {
  const env = overview.value?.env;
  if (!env) return { tone: 'neutral', text: '正在检测本地 Java 环境...' };
  if (env.javaAvailable && env.javacAvailable) {
    return {
      tone: 'ready',
      text: `Java 已就绪${env.javaVersion ? ` (${env.javaVersion})` : ''}`,
    };
  }
  if (env.javaAvailable && !env.javacAvailable) {
    return {
      tone: 'warn',
      text: `检测到 JRE，缺少编译器${env.javaVersion ? ` (${env.javaVersion})` : ''} · 建议指定 JDK 目录`,
    };
  }
  return {
    tone: 'missing',
    text: '未检测到 Java 环境（使用本地 JDBC 驱动需安装 JDK 8+）',
  };
});

function formatBytes(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return '—';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function baseFileName(path: string): string {
  const parts = path.split(/[/\\]/);
  return parts[parts.length - 1] || path;
}

function normalizeMode(raw?: string | null, hasBuiltin?: boolean): 'builtin' | 'jdbc' | 'odbc' {
  const m = (raw || '').trim().toLowerCase();
  if (m === 'jdbc') return 'jdbc';
  if (m === 'odbc') return 'odbc';
  if (m === 'builtin') return 'builtin';
  return hasBuiltin ? 'builtin' : 'jdbc';
}

function syncDraftsFromOverview(data: LocalDriverOverviewDto) {
  for (const eng of data.engines) {
    const key = eng.dbType;
    rowDrafts[key] = {
      mode: normalizeMode(eng.mode, eng.hasBuiltinDirect),
      jarFileName: eng.jarFileName ?? '',
      driverClassName: eng.driverClassName ?? '',
      odbcDriverName: eng.odbcDriverName ?? '',
      odbcConnectionString: eng.odbcConnectionString ?? '',
    };
    if (!liveTestDrafts[key]) {
      liveTestDrafts[key] = {
        jdbcUrl: '',
        username: '',
        password: '',
      };
    }
  }
}

function getRowDraft(eng: LocalDriverEngineBindingDto): EngineRowDraft {
  if (!rowDrafts[eng.dbType]) {
    rowDrafts[eng.dbType] = {
      mode: normalizeMode(eng.mode, eng.hasBuiltinDirect),
      jarFileName: eng.jarFileName ?? '',
      driverClassName: eng.driverClassName ?? '',
      odbcDriverName: eng.odbcDriverName ?? '',
      odbcConnectionString: eng.odbcConnectionString ?? '',
    };
  }
  return rowDrafts[eng.dbType];
}

function getLiveTestDraft(dbType: string): EngineLiveTestDraft {
  if (!liveTestDrafts[dbType]) {
    liveTestDrafts[dbType] = { jdbcUrl: '', username: '', password: '' };
  }
  return liveTestDrafts[dbType];
}

function isRowDirty(eng: LocalDriverEngineBindingDto): boolean {
  const d = getRowDraft(eng);
  const origMode = normalizeMode(eng.mode, eng.hasBuiltinDirect);
  if (d.mode !== origMode) return true;
  if (d.mode === 'jdbc') {
    return (
      d.jarFileName.trim() !== (eng.jarFileName ?? '').trim() ||
      d.driverClassName.trim() !== (eng.driverClassName ?? '').trim()
    );
  }
  if (d.mode === 'odbc') {
    return (
      d.odbcDriverName.trim() !== (eng.odbcDriverName ?? '').trim() ||
      d.odbcConnectionString.trim() !== (eng.odbcConnectionString ?? '').trim()
    );
  }
  return false;
}

function jarMatchesEngine(jar: LocalDriverJarDto, dbType: string): boolean {
  const target = normalizeLocalDbType(dbType);
  if (jar.boundDbTypes.some((t) => normalizeLocalDbType(t) === target)) return true;
  return jar.detectedDrivers.some((d) =>
    d.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target),
  );
}

function sortedJarsForEngine(dbType: string): LocalDriverJarDto[] {
  const jars = overview.value?.jars ?? [];
  return [...jars].sort((a, b) => {
    const am = jarMatchesEngine(a, dbType) ? 1 : 0;
    const bm = jarMatchesEngine(b, dbType) ? 1 : 0;
    if (am !== bm) return bm - am;
    return a.fileName.localeCompare(b.fileName);
  });
}

function candidateDriverClasses(jarFileName: string, dbType: string): string[] {
  if (!jarFileName) return [];
  const jar = (overview.value?.jars ?? []).find((j) => j.fileName === jarFileName);
  if (!jar) return [];
  const target = normalizeLocalDbType(dbType);
  const sorted = [...jar.detectedDrivers].sort((a, b) => {
    const am = a.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target) ? 1 : 0;
    const bm = b.inferredDbTypes.some((t) => normalizeLocalDbType(t) === target) ? 1 : 0;
    return bm - am;
  });
  return sorted.map((d) => d.className);
}

function onSelectRowMode(eng: LocalDriverEngineBindingDto, mode: 'builtin' | 'jdbc' | 'odbc') {
  const d = getRowDraft(eng);
  d.mode = mode;
  if (mode === 'jdbc' && !d.jarFileName) {
    const matching = sortedJarsForEngine(eng.dbType).find((j) => jarMatchesEngine(j, eng.dbType));
    if (matching) {
      d.jarFileName = matching.fileName;
      const classes = candidateDriverClasses(matching.fileName, eng.dbType);
      if (classes.length > 0 && !d.driverClassName) {
        d.driverClassName = classes[0];
      }
    }
  } else if (mode === 'odbc' && !d.odbcDriverName) {
    const drivers = overview.value?.env.odbcDrivers ?? [];
    const target = normalizeLocalDbType(eng.dbType);
    const matched = drivers.find((item) => item.name.toLowerCase().includes(target));
    if (matched) {
      d.odbcDriverName = matched.name;
    }
  }
}

function onRowJarChange(eng: LocalDriverEngineBindingDto, jarFileName: string) {
  const d = getRowDraft(eng);
  d.jarFileName = jarFileName;
  if (!jarFileName) {
    d.driverClassName = '';
    return;
  }
  const classes = candidateDriverClasses(jarFileName, eng.dbType);
  d.driverClassName = classes[0] ?? '';
}

function engineStatusMeta(eng: LocalDriverEngineBindingDto): { label: string; cls: string } {
  const st = (eng.status || '').toUpperCase();
  if (st === 'READY') return { label: '已就绪', cls: 'ld-pill-ready' };
  if (st === 'NEEDS_RUNTIME') return { label: '缺运行环境', cls: 'ld-pill-warn' };
  return { label: '待配置驱动', cls: 'ld-pill-missing' };
}

function isCustomOdbcDriver(dbType: string, name: string): boolean {
  if (manualOdbcByDb[dbType]) return true;
  const trimmed = name.trim();
  if (!trimmed) return false;
  return !(overview.value?.env.odbcDrivers ?? []).some((d) => d.name === trimmed);
}

async function loadDownloadableCatalog() {
  loadingCatalog.value = true;
  try {
    downloadableDrivers.value = await listDownloadableJdbcDrivers();
  } catch {
    downloadableDrivers.value = [];
  } finally {
    loadingCatalog.value = false;
  }
}

async function handleDownloadOfficialDriver(drv: DownloadableJdbcDriverDto) {
  if (downloadingDriverKey.value) return;
  downloadingDriverKey.value = drv.key;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const res = await downloadOfficialJdbcDriver(drv.key);
    const shortHash = res.sha256 ? res.sha256.slice(0, 12) : '';
    const msg = `已下载「${res.fileName}」（${formatBytes(res.bytes)}${shortHash ? ` · SHA256 ${shortHash}...` : ''}）并自动绑定至 ${res.boundEngine.toUpperCase()}`;
    await loadOverview(true);
    noticeMsg.value = msg;
    emit('updated');
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = `下载官方驱动「${drv.name}」失败：${parsePacerError(err).message}`;
  } finally {
    downloadingDriverKey.value = null;
  }
}

async function loadOverview(isRescan = false) {
  if (isRescan) rescanning.value = true;
  else loading.value = true;
  errorMsg.value = '';
  try {
    const [data] = await Promise.all([
      isRescan ? localDriversRescan() : localDriversOverview(),
      loadDownloadableCatalog(),
    ]);
    overview.value = data;
    syncDraftsFromOverview(data);
    if (isRescan) {
      noticeMsg.value = `已完成目录扫描：发现 ${data.jars.length} 个驱动包、${data.env.odbcDrivers.length} 个系统 ODBC 驱动`;
      emit('updated');
    }
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    loading.value = false;
    rescanning.value = false;
  }
}

async function handleChangeDriversDir() {
  errorMsg.value = '';
  try {
    const picked = await pickLocalDriversDir('选择本地数据库驱动目录');
    if (!picked) return;
    configBusy.value = true;
    const data = await localDriversSetConfig({
      driversDir: picked,
      customJavaHome: overview.value?.env.customJavaHome ?? null,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    noticeMsg.value = `已切换本地驱动目录至：${data.driversDir}`;
    emit('updated');
    emit('notify', '已切换本地驱动目录并重新扫描', 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    configBusy.value = false;
  }
}

async function handleResetDefaultDriversDir() {
  errorMsg.value = '';
  configBusy.value = true;
  try {
    const data = await localDriversSetConfig({
      driversDir: '',
      customJavaHome: overview.value?.env.customJavaHome ?? null,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    noticeMsg.value = `已恢复默认本地驱动目录：${data.driversDir}`;
    emit('updated');
    emit('notify', '已恢复默认本地驱动目录', 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    configBusy.value = false;
  }
}

async function handlePickCustomJavaHome() {
  errorMsg.value = '';
  try {
    const picked = await pickLocalDriversDir('选择本地 JDK / Java 安装目录 (JAVA_HOME)');
    if (!picked) return;
    configBusy.value = true;
    const data = await localDriversSetConfig({
      driversDir: overview.value?.isCustomDir ? overview.value.driversDir : null,
      customJavaHome: picked,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    noticeMsg.value = data.env.javaAvailable
      ? `已指定 Java 目录并检测就绪${data.env.javaVersion ? ` (${data.env.javaVersion})` : ''}`
      : '已保存 Java 目录，但未在其中找到可执行 java/javac，请确认选择的是 JDK 根目录';
    emit('updated');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    configBusy.value = false;
  }
}

async function handleClearCustomJavaHome() {
  errorMsg.value = '';
  configBusy.value = true;
  try {
    const data = await localDriversSetConfig({
      driversDir: overview.value?.isCustomDir ? overview.value.driversDir : null,
      customJavaHome: '',
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    noticeMsg.value = '已恢复自动探测系统 Java 环境';
    emit('updated');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    configBusy.value = false;
  }
}

async function handleOpenDriversDir() {
  errorMsg.value = '';
  try {
    const dir = await localDriversOpenDir();
    emit('notify', `已在系统文件管理器中打开：${dir}`, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  }
}

async function handlePickJarForImport(presetDbType = '') {
  errorMsg.value = '';
  try {
    const picked = await pickJdbcDriverJar();
    if (!picked) return;
    pendingImportPath.value = picked;
    pendingImportDbType.value = presetDbType;
    pendingImportDriverClass.value = '';
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  }
}

function cancelPendingImport() {
  pendingImportPath.value = '';
  pendingImportDbType.value = '';
  pendingImportDriverClass.value = '';
}

async function handleConfirmImportJar() {
  if (!pendingImportPath.value) return;
  importingJar.value = true;
  errorMsg.value = '';
  noticeMsg.value = '';
  const targetDb = pendingImportDbType.value.trim() || null;
  const jarLabel = baseFileName(pendingImportPath.value);
  try {
    const data = await localDriversImportJar({
      sourcePath: pendingImportPath.value,
      dbType: targetDb,
      driverClassName: pendingImportDriverClass.value.trim() || null,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    cancelPendingImport();
    const msg = targetDb
      ? `已导入「${jarLabel}」并应用至 ${targetDb.toUpperCase()}，重新连接立即生效`
      : `已导入本地驱动包「${jarLabel}」，可在下方为对应数据库选择启用`;
    noticeMsg.value = msg;
    emit('updated');
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    importingJar.value = false;
  }
}

async function handleQuickImportForEngine(eng: LocalDriverEngineBindingDto) {
  errorMsg.value = '';
  try {
    const picked = await pickJdbcDriverJar();
    if (!picked) return;
    importingJar.value = true;
    const jarLabel = baseFileName(picked);
    const data = await localDriversImportJar({
      sourcePath: picked,
      dbType: eng.dbType,
      driverClassName: null,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    const msg = `已导入「${jarLabel}」并自动绑定至 ${eng.displayName}（本地 JDBC 接管直连）`;
    noticeMsg.value = msg;
    emit('updated');
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    importingJar.value = false;
  }
}

async function handleSaveEngineBinding(eng: LocalDriverEngineBindingDto) {
  const d = getRowDraft(eng);
  if (d.mode === 'jdbc' && !d.jarFileName.trim()) {
    errorMsg.value = `请先为 ${eng.displayName} 选择或导入一个 .jar 驱动包`;
    return;
  }
  if (d.mode === 'odbc' && !d.odbcDriverName.trim() && !d.odbcConnectionString.trim()) {
    errorMsg.value = `请为 ${eng.displayName} 选择系统 ODBC 驱动或填写 ODBC 连接串模板`;
    return;
  }
  savingDbType.value = eng.dbType;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const data = await localDriversBindEngine({
      dbType: eng.dbType,
      mode: d.mode,
      jarFileName: d.mode === 'jdbc' ? d.jarFileName.trim() || null : null,
      driverClassName: d.mode === 'jdbc' ? d.driverClassName.trim() || null : null,
      odbcDriverName: d.mode === 'odbc' ? d.odbcDriverName.trim() || null : null,
      odbcConnectionString: d.mode === 'odbc' ? d.odbcConnectionString.trim() || null : null,
    });
    overview.value = data;
    syncDraftsFromOverview(data);
    const modeLabel =
      d.mode === 'jdbc'
        ? `本地 JDBC (${d.jarFileName})`
        : d.mode === 'odbc'
          ? `本地 ODBC (${d.odbcDriverName || '自定义连接串'})`
          : eng.hasBuiltinDirect
            ? '内置直连'
            : '未配置（已清除外置驱动绑定）';
    const msg = `已更新 ${eng.displayName} 直连策略为「${modeLabel}」，旧连接缓存已自动刷新`;
    noticeMsg.value = msg;
    emit('updated');
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    savingDbType.value = null;
  }
}

async function handleTestEngine(eng: LocalDriverEngineBindingDto, withLiveCredentials = false) {
  const d = getRowDraft(eng);
  const live = getLiveTestDraft(eng.dbType);
  testingDbType.value = eng.dbType;
  errorMsg.value = '';
  try {
    const res = await localDriversTest({
      dbType: eng.dbType,
      mode: d.mode,
      jarFileName: d.mode === 'jdbc' ? d.jarFileName.trim() || null : null,
      driverClassName: d.mode === 'jdbc' ? d.driverClassName.trim() || null : null,
      odbcDriverName: d.mode === 'odbc' ? d.odbcDriverName.trim() || null : null,
      odbcConnectionString: d.mode === 'odbc' ? d.odbcConnectionString.trim() || null : null,
      jdbcUrl: withLiveCredentials ? live.jdbcUrl.trim() || null : null,
      username: withLiveCredentials ? live.username.trim() || null : null,
      password: withLiveCredentials ? live.password || null : null,
    });
    testResultsByDb.value = { ...testResultsByDb.value, [eng.dbType]: res };
    if (res.success) {
      emit(
        'notify',
        `${eng.displayName} ${withLiveCredentials ? '实库连通测试' : '驱动探测'}通过 (${res.latencyMs}ms)`,
        'info',
      );
    } else {
      emit('notify', `${eng.displayName} 探测未通过：${res.message}`, 'warn');
    }
  } catch (err) {
    const msg = parsePacerError(err).message;
    testResultsByDb.value = {
      ...testResultsByDb.value,
      [eng.dbType]: {
        success: false,
        mode: d.mode,
        dbType: eng.dbType,
        latencyMs: 0,
        message: msg,
      },
    };
  } finally {
    testingDbType.value = null;
  }
}

async function handleDeleteJar(fileName: string) {
  deletingJarName.value = fileName;
  errorMsg.value = '';
  noticeMsg.value = '';
  try {
    const data = await localDriversDeleteJar(fileName);
    overview.value = data;
    syncDraftsFromOverview(data);
    confirmDeleteJar.value = null;
    const msg = `已移除本地驱动包「${fileName}」并刷新受影响的连接缓存`;
    noticeMsg.value = msg;
    emit('updated');
    emit('notify', msg, 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    deletingJarName.value = null;
  }
}

function toggleLiveTestRow(dbType: string) {
  expandedLiveTestDb.value = expandedLiveTestDb.value === dbType ? null : dbType;
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) {
      confirmDeleteJar.value = null;
      return;
    }
    errorMsg.value = '';
    noticeMsg.value = '';
    confirmDeleteJar.value = null;
    highlightedDbType.value = normalizedFocusDb.value;
    await loadOverview(false);
    if (highlightedDbType.value) {
      await nextTick();
      const rowEl = document.getElementById(`ld-engine-row-${highlightedDbType.value}`);
      rowEl?.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop ld-backdrop" @click.self="emit('close')">
    <div class="modal-card ld-modal">
      <div class="modal-header">
        <div class="ld-header-title">
          <span>本地驱动目录 · JDBC / ODBC 接管直连</span>
          <span v-if="overview" class="pill pill-neutral">
            就绪 {{ readyEngineCount }}/{{ overview.engines.length }}
          </span>
          <span v-if="activeTakeoverCount > 0" class="pill pill-dev">
            外置接管 {{ activeTakeoverCount }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <div class="modal-body ld-body">
        <!-- 1. Top Directory & Action Bar -->
        <div class="ld-dir-bar">
          <div class="ld-dir-info">
            <div class="ld-dir-label-row">
              <span class="ld-dir-label">驱动目录</span>
              <span v-if="overview" class="ld-tag">
                {{ overview.isCustomDir ? '自定义目录' : '默认目录' }}
              </span>
              <span v-if="overview?.lastScannedAt" class="ld-muted-meta">
                上次扫描：{{ overview.lastScannedAt }}
              </span>
            </div>
            <div class="ld-dir-path-row">
              <code class="ld-path-code">{{ overview?.driversDir || '正在读取本地驱动目录...' }}</code>
            </div>
          </div>

          <div class="ld-dir-actions">
            <button
              type="button"
              class="btn btn-sm"
              :disabled="loading || configBusy"
              @click="handleChangeDriversDir"
            >
              更改目录
            </button>
            <button
              v-if="overview?.isCustomDir"
              type="button"
              class="btn btn-sm"
              :disabled="loading || configBusy"
              title="恢复使用应用默认本地驱动目录"
              @click="handleResetDefaultDriversDir"
            >
              恢复默认
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="loading"
              @click="handleOpenDriversDir"
            >
              打开目录
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="loading || rescanning"
              @click="loadOverview(true)"
            >
              {{ rescanning ? '扫描中...' : '扫描刷新' }}
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="loading || importingJar"
              @click="handlePickJarForImport(highlightedDbType || '')"
            >
              导入驱动包 (.jar)
            </button>
          </div>
        </div>

        <!-- 2. Runtime Environment Strip (Java & System ODBC) -->
        <div v-if="overview" class="ld-env-card">
          <div class="ld-env-strip">
            <div class="ld-env-item">
              <span
                class="ld-env-dot"
                :class="
                  javaStatusSummary.tone === 'ready'
                    ? 'ok'
                    : javaStatusSummary.tone === 'warn'
                      ? 'warn'
                      : 'off'
                "
              />
              <div class="ld-env-text">
                <span class="ld-env-title">{{ javaStatusSummary.text }}</span>
                <span v-if="overview.env.customJavaHome" class="ld-env-sub">
                  已指定：<code>{{ overview.env.customJavaHome }}</code>
                </span>
                <span v-else-if="overview.env.javaExecutable" class="ld-env-sub">
                  {{ overview.env.javaExecutable }}
                </span>
              </div>
              <div class="ld-env-btns">
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="configBusy"
                  @click="handlePickCustomJavaHome"
                >
                  指定 Java 目录
                </button>
                <button
                  v-if="overview.env.customJavaHome"
                  type="button"
                  class="btn btn-sm"
                  :disabled="configBusy"
                  @click="handleClearCustomJavaHome"
                >
                  恢复自动
                </button>
              </div>
            </div>

            <div class="ld-env-sep" />

            <div class="ld-env-item">
              <span
                class="ld-env-dot"
                :class="
                  overview.env.odbcBridgeAvailable && overview.env.odbcDrivers.length > 0
                    ? 'ok'
                    : overview.env.odbcBridgeAvailable
                      ? 'warn'
                      : 'off'
                "
              />
              <div class="ld-env-text">
                <span class="ld-env-title">
                  已发现 {{ overview.env.odbcDrivers.length }} 个系统 ODBC 驱动
                  <template v-if="overview.env.odbcDsns.length > 0">
                    · {{ overview.env.odbcDsns.length }} 个 DSN
                  </template>
                </span>
                <span class="ld-env-sub">{{ odbcBridgeLabel }}</span>
              </div>
              <button
                type="button"
                class="btn btn-sm"
                @click="showOdbcDrawer = !showOdbcDrawer"
              >
                {{ showOdbcDrawer ? '收起清单 ▴' : '查看清单 ▾' }}
              </button>
            </div>
          </div>

          <!-- Expandable System ODBC Drivers & DSNs Drawer -->
          <div v-if="showOdbcDrawer" class="ld-odbc-drawer">
            <div class="ld-odbc-col">
              <div class="ld-odbc-col-title">
                系统已安装 ODBC 驱动 ({{ overview.env.odbcDrivers.length }})
              </div>
              <div v-if="overview.env.odbcDrivers.length === 0" class="ld-odbc-empty">
                当前系统暂未发现已注册的 ODBC 驱动。安装目标数据库官方 ODBC 驱动后点击「扫描刷新」即可识别。
              </div>
              <div v-else class="ld-odbc-list">
                <div
                  v-for="drv in overview.env.odbcDrivers"
                  :key="`${drv.name}-${drv.platform}`"
                  class="ld-odbc-row"
                >
                  <span class="ld-odbc-name">{{ drv.name }}</span>
                  <span class="ld-tag">{{ drv.platform }}</span>
                </div>
              </div>
            </div>

            <div class="ld-odbc-col">
              <div class="ld-odbc-col-title">
                已配置系统 / 用户 DSN ({{ overview.env.odbcDsns.length }})
              </div>
              <div v-if="overview.env.odbcDsns.length === 0" class="ld-odbc-empty">
                未检测到已命名的系统或用户 DSN（可直接使用驱动名或连接串直连，无需提前创建 DSN）。
              </div>
              <div v-else class="ld-odbc-list">
                <div
                  v-for="dsn in overview.env.odbcDsns"
                  :key="`${dsn.scope}-${dsn.name}`"
                  class="ld-odbc-row"
                >
                  <span class="ld-odbc-name">{{ dsn.name }}</span>
                  <span class="ld-muted-meta">{{ dsn.driver || '—' }}</span>
                  <span class="ld-tag">{{ dsn.scope }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Inline Feedback Banners -->
        <div v-if="errorMsg" class="ld-banner tone-error">{{ errorMsg }}</div>
        <div v-if="noticeMsg" class="ld-banner tone-info">{{ noticeMsg }}</div>

        <!-- Inline JAR Import Strip -->
        <div v-if="pendingImportPath && overview" class="ld-import-strip">
          <div class="ld-import-head">
            <div>
              <strong>待导入驱动包：</strong>
              <code class="ld-jar-code">{{ baseFileName(pendingImportPath) }}</code>
            </div>
            <button type="button" class="conn-link-btn" @click="cancelPendingImport">取消</button>
          </div>
          <div class="ld-import-fields">
            <select v-model="pendingImportDbType" class="field" style="width: 190px">
              <option value="">仅导入目录（自动识别）</option>
              <option v-for="eng in overview.engines" :key="eng.dbType" :value="eng.dbType">
                导入并绑定至 {{ eng.displayName }}
              </option>
            </select>
            <input
              v-model="pendingImportDriverClass"
              class="field"
              style="flex: 1; min-width: 210px; font-family: var(--font-mono)"
              placeholder="驱动类名（可选，留空自动从 JAR 读取）"
            />
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="importingJar"
              @click="handleConfirmImportJar"
            >
              {{ importingJar ? '正在导入...' : '确认导入' }}
            </button>
          </div>
        </div>

        <!-- 2.5 Official JDBC Drivers 1-Click Online Download -->
        <div class="ld-section">
          <div class="ld-section-head">
            <div>
              <strong>官方驱动一键在线下载</strong>
              <span class="ld-pill ld-pill-accent">国内镜像加速</span>
              <span class="ld-muted-meta">
                自动校验官方安装包完整性并绑定对应数据库引擎，国内网络自动优先加速通道
              </span>
            </div>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="loadingCatalog"
              @click="loadDownloadableCatalog"
            >
              {{ loadingCatalog ? '刷新清单...' : '刷新驱动源' }}
            </button>
          </div>

          <div v-if="loadingCatalog && downloadableDrivers.length === 0" class="ld-empty-box">
            正在读取官方驱动清单...
          </div>
          <div v-else-if="downloadableDrivers.length === 0" class="ld-empty-box">
            当前运行环境未提供在线驱动清单，可使用上方「导入驱动包 (.jar)」手动添加。
          </div>
          <div v-else class="ld-dl-grid">
            <div
              v-for="drv in downloadableDrivers"
              :key="drv.key"
              class="ld-dl-card"
              :class="{
                'is-highlighted':
                  highlightedDbType && normalizeLocalDbType(drv.engine) === highlightedDbType,
              }"
            >
              <div class="ld-dl-main">
                <div class="ld-dl-head">
                  <strong class="ld-dl-name">{{ drv.name }}</strong>
                  <span class="ld-tag">v{{ drv.version }}</span>
                  <span class="ld-pill" :class="drv.installed ? 'ld-pill-ready' : 'ld-pill-missing'">
                    {{ drv.installed ? '已安装' : '未安装' }}
                  </span>
                </div>
                <div class="ld-dl-meta">
                  <code class="ld-jar-code">{{ drv.fileName }}</code>
                  <span class="ld-muted-meta ld-mono">{{ drv.driverClass }}</span>
                </div>
              </div>
              <div class="ld-dl-ops">
                <span class="ld-mirror-badge" title="优先国内加速镜像，异常时自动切换官方主源">
                  国内镜像优先
                </span>
                <button
                  type="button"
                  class="btn btn-sm"
                  :class="{ 'btn-primary': !drv.installed }"
                  :disabled="downloadingDriverKey !== null"
                  @click="handleDownloadOfficialDriver(drv)"
                >
                  {{
                    downloadingDriverKey === drv.key
                      ? '下载校验中...'
                      : drv.installed
                        ? '重新下载'
                        : '一键下载'
                  }}
                </button>
              </div>
            </div>
          </div>
        </div>

        <!-- 3. Engine Takeover Strategy Matrix -->
        <div class="ld-section">
          <div class="ld-section-head">
            <div>
              <strong>各数据库直连驱动接管策略</strong>
              <span class="ld-muted-meta">
                放入官方新版 JDBC (.jar) 或选用系统 ODBC 驱动即可接管本地直连，无需等待客户端发版
              </span>
            </div>
          </div>

          <div v-if="loading && !overview" class="ld-empty-box">正在加载本地驱动配置与环境状态...</div>

          <div v-else-if="overview" class="ld-table-wrap">
            <table class="ld-table">
              <thead>
                <tr>
                  <th style="width: 185px">数据库引擎</th>
                  <th style="width: 215px">直连接管模式</th>
                  <th>驱动配置</th>
                  <th style="width: 175px; text-align: right">操作</th>
                </tr>
              </thead>
              <tbody>
                <template v-for="eng in overview.engines" :key="eng.dbType">
                  <tr
                    :id="`ld-engine-row-${normalizeLocalDbType(eng.dbType)}`"
                    :class="{
                      'is-highlighted':
                        highlightedDbType && normalizeLocalDbType(eng.dbType) === highlightedDbType,
                    }"
                  >
                    <!-- Col 1: Engine Name & Status -->
                    <td>
                      <div class="ld-eng-name-line">
                        <span class="ld-eng-name">{{ eng.displayName }}</span>
                        <span
                          class="ld-pill"
                          :class="engineStatusMeta(eng).cls"
                          :title="eng.statusMessage"
                        >
                          {{ engineStatusMeta(eng).label }}
                        </span>
                      </div>
                      <div class="ld-eng-sub" :title="eng.statusMessage">
                        {{ eng.statusMessage || eng.dbType }}
                      </div>
                    </td>

                    <!-- Col 2: Mode Switcher -->
                    <td>
                      <div class="seg-group ld-mode-seg">
                        <button
                          type="button"
                          class="seg-btn"
                          :class="{ active: getRowDraft(eng).mode === 'builtin' }"
                          :title="
                            eng.hasBuiltinDirect
                              ? '使用客户端内置原生直连通道'
                              : '该引擎未内置原生直连，选择此项将清除外置驱动绑定'
                          "
                          @click="onSelectRowMode(eng, 'builtin')"
                        >
                          {{ eng.hasBuiltinDirect ? '内置直连' : '未配置' }}
                        </button>
                        <button
                          type="button"
                          class="seg-btn"
                          :class="{ active: getRowDraft(eng).mode === 'jdbc' }"
                          title="使用本地驱动目录中的官方 JDBC .jar 包接管直连"
                          @click="onSelectRowMode(eng, 'jdbc')"
                        >
                          本地 JDBC
                        </button>
                        <button
                          type="button"
                          class="seg-btn"
                          :class="{ active: getRowDraft(eng).mode === 'odbc' }"
                          title="使用本机系统已安装的 ODBC 驱动接管直连"
                          @click="onSelectRowMode(eng, 'odbc')"
                        >
                          本地 ODBC
                        </button>
                      </div>
                    </td>

                    <!-- Col 3: Contextual Driver Configuration -->
                    <td>
                      <div v-if="getRowDraft(eng).mode === 'builtin'" class="ld-builtin-note">
                        <template v-if="eng.hasBuiltinDirect">
                          使用客户端内置直连通道（零外部依赖）
                        </template>
                        <div v-else class="ld-no-builtin-hint">
                          <span>暂未内置直连驱动，可选择「本地 JDBC / ODBC」或快速导入官方驱动包</span>
                          <button
                            type="button"
                            class="btn btn-sm"
                            :disabled="importingJar"
                            @click="handleQuickImportForEngine(eng)"
                          >
                            + 导入 .jar
                          </button>
                        </div>
                      </div>

                      <div v-else-if="getRowDraft(eng).mode === 'jdbc'" class="ld-cfg-stack">
                        <div class="ld-cfg-row">
                          <select
                            class="field ld-compact-field"
                            style="flex: 1; min-width: 150px"
                            :value="getRowDraft(eng).jarFileName"
                            @change="onRowJarChange(eng, ($event.target as HTMLSelectElement).value)"
                          >
                            <option value="">请选择本地驱动包 (.jar)...</option>
                            <option
                              v-for="jar in sortedJarsForEngine(eng.dbType)"
                              :key="jar.fileName"
                              :value="jar.fileName"
                            >
                              {{ jar.fileName }}{{ jarMatchesEngine(jar, eng.dbType) ? ' (推荐)' : '' }}{{ jar.manifestVersion ? ` · v${jar.manifestVersion}` : '' }}
                            </option>
                          </select>
                          <button
                            type="button"
                            class="btn btn-sm"
                            :disabled="importingJar"
                            title="导入新的 .jar 驱动包并直接绑定到此引擎"
                            @click="handleQuickImportForEngine(eng)"
                          >
                            + 导入
                          </button>
                        </div>
                        <input
                          v-model="getRowDraft(eng).driverClassName"
                          :list="`ld-cls-${eng.dbType}`"
                          class="field ld-compact-field ld-mono"
                          placeholder="驱动类名（留空自动识别，如 oracle.jdbc.OracleDriver）"
                        />
                        <datalist :id="`ld-cls-${eng.dbType}`">
                          <option
                            v-for="cls in candidateDriverClasses(getRowDraft(eng).jarFileName, eng.dbType)"
                            :key="cls"
                            :value="cls"
                          />
                        </datalist>
                      </div>

                      <div v-else class="ld-cfg-stack">
                        <div class="ld-cfg-row">
                          <select
                            v-if="overview.env.odbcDrivers.length > 0 && !isCustomOdbcDriver(eng.dbType, getRowDraft(eng).odbcDriverName)"
                            v-model="getRowDraft(eng).odbcDriverName"
                            class="field ld-compact-field"
                            style="flex: 1"
                          >
                            <option value="">请选择系统 ODBC 驱动（或下方填连接串）...</option>
                            <option
                              v-for="drv in overview.env.odbcDrivers"
                              :key="drv.name"
                              :value="drv.name"
                            >
                              {{ drv.name }}
                            </option>
                          </select>
                          <input
                            v-else
                            v-model="getRowDraft(eng).odbcDriverName"
                            :list="`ld-odbc-${eng.dbType}`"
                            class="field ld-compact-field"
                            style="flex: 1"
                            placeholder="ODBC 驱动名称（如 MySQL ODBC 9.1 Unicode Driver）"
                          />
                          <button
                            v-if="overview.env.odbcDrivers.length > 0"
                            type="button"
                            class="btn btn-sm"
                            @click="manualOdbcByDb[eng.dbType] = !isCustomOdbcDriver(eng.dbType, getRowDraft(eng).odbcDriverName)"
                          >
                            {{ isCustomOdbcDriver(eng.dbType, getRowDraft(eng).odbcDriverName) ? '选列表' : '手填' }}
                          </button>
                          <datalist :id="`ld-odbc-${eng.dbType}`">
                            <option
                              v-for="drv in overview.env.odbcDrivers"
                              :key="drv.name"
                              :value="drv.name"
                            />
                          </datalist>
                        </div>
                        <input
                          v-model="getRowDraft(eng).odbcConnectionString"
                          class="field ld-compact-field ld-mono"
                          placeholder="自定义 ODBC 连接串模板（可选，留空自动按主机/端口拼装）"
                        />
                      </div>

                      <!-- Inline test result feedback -->
                      <div
                        v-if="testResultsByDb[eng.dbType]"
                        class="ld-test-inline"
                        :class="testResultsByDb[eng.dbType].success ? 'ok' : 'fail'"
                      >
                        {{
                          testResultsByDb[eng.dbType].success
                            ? `通过 (${testResultsByDb[eng.dbType].latencyMs}ms)${testResultsByDb[eng.dbType].driverInfo ? ` · ${testResultsByDb[eng.dbType].driverInfo}` : ''}${testResultsByDb[eng.dbType].serverVersion ? ` · ${testResultsByDb[eng.dbType].serverVersion}` : ''}`
                            : `失败：${testResultsByDb[eng.dbType].message}`
                        }}
                      </div>
                    </td>

                    <!-- Col 4: Row Actions -->
                    <td class="ld-ops-cell">
                      <button
                        type="button"
                        class="btn btn-sm"
                        :class="{ 'btn-primary': isRowDirty(eng) }"
                        :disabled="savingDbType === eng.dbType"
                        @click="handleSaveEngineBinding(eng)"
                      >
                        {{ savingDbType === eng.dbType ? '保存中...' : '保存生效' }}
                      </button>
                      <button
                        type="button"
                        class="btn btn-sm"
                        :disabled="testingDbType === eng.dbType"
                        title="验证当前模式下的驱动包或系统运行环境是否可用"
                        @click="handleTestEngine(eng, false)"
                      >
                        {{ testingDbType === eng.dbType ? '探测中...' : '探测驱动' }}
                      </button>
                      <button
                        type="button"
                        class="conn-link-btn ld-live-toggle"
                        :title="
                          expandedLiveTestDb === eng.dbType
                            ? '收起实库连通测试面板'
                            : '展开输入目标 URL / 凭据进行实库连通测试'
                        "
                        @click="toggleLiveTestRow(eng.dbType)"
                      >
                        {{ expandedLiveTestDb === eng.dbType ? '收起' : '实库测试' }}
                      </button>
                    </td>
                  </tr>

                  <!-- Expandable Live Connectivity Test Sub-Row -->
                  <tr v-if="expandedLiveTestDb === eng.dbType" class="ld-live-test-row">
                    <td colspan="4">
                      <div class="ld-live-test-box">
                        <span class="ld-live-test-label">实库连通测试 ({{ eng.displayName }})：</span>
                        <input
                          v-model="getLiveTestDraft(eng.dbType).jdbcUrl"
                          class="field ld-compact-field ld-mono"
                          style="flex: 2; min-width: 220px"
                          :placeholder="
                            getRowDraft(eng).mode === 'odbc'
                              ? '可选：自定义 ODBC 连接串（留空复用上方配置）'
                              : DEFAULT_URL_PLACEHOLDERS[normalizeLocalDbType(eng.dbType)] || 'jdbc:...'
                          "
                        />
                        <input
                          v-model="getLiveTestDraft(eng.dbType).username"
                          class="field ld-compact-field"
                          style="width: 115px"
                          placeholder="用户名"
                        />
                        <input
                          v-model="getLiveTestDraft(eng.dbType).password"
                          type="password"
                          class="field ld-compact-field"
                          style="width: 115px"
                          placeholder="密码"
                        />
                        <button
                          type="button"
                          class="btn btn-sm btn-primary"
                          :disabled="testingDbType === eng.dbType"
                          @click="handleTestEngine(eng, true)"
                        >
                          {{ testingDbType === eng.dbType ? '测试中...' : '执行测试' }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </template>
              </tbody>
            </table>
          </div>
        </div>

        <!-- 4. Scanned Local Driver Packages (.jar) -->
        <div v-if="overview" class="ld-section">
          <div class="ld-section-head">
            <div>
              <strong>目录内驱动包清单 ({{ overview.jars.length }})</strong>
              <span class="ld-muted-meta">
                仅扫描当前本地驱动目录中的 .jar 文件，支持自动识别标准 JDBC 驱动类与清单版本
              </span>
            </div>
          </div>

          <div v-if="overview.jars.length === 0" class="ld-empty-box">
            当前驱动目录暂无外置 <code>.jar</code> 驱动包。可点击右上角「导入驱动包 (.jar)」，或点击「打开目录」将官方驱动包放入后点击「扫描刷新」。
          </div>

          <div v-else class="ld-jars-list">
            <div v-for="jar in overview.jars" :key="jar.fileName" class="ld-jar-row">
              <div class="ld-jar-main">
                <div class="ld-jar-title-line">
                  <code class="ld-jar-code">{{ jar.fileName }}</code>
                  <span class="ld-muted-meta">{{ formatBytes(jar.sizeBytes) }}</span>
                  <span v-if="jar.manifestVersion" class="ld-tag">v{{ jar.manifestVersion }}</span>
                  <span
                    v-for="bt in jar.boundDbTypes"
                    :key="bt"
                    class="ld-pill ld-pill-accent"
                  >
                    已绑定 {{ bt.toUpperCase() }}
                  </span>
                </div>
                <div class="ld-jar-sub-line">
                  <template v-if="jar.detectedDrivers.length > 0">
                    识别驱动：
                    <span
                      v-for="(drv, idx) in jar.detectedDrivers.slice(0, 3)"
                      :key="drv.className"
                      class="ld-mono"
                    >
                      {{ drv.className }}<template v-if="drv.inferredDbTypes.length > 0"> ({{ drv.inferredDbTypes.join('/') }})</template><template v-if="idx < Math.min(jar.detectedDrivers.length, 3) - 1">；</template>
                    </span>
                    <span v-if="jar.detectedDrivers.length > 3">
                      等 {{ jar.detectedDrivers.length }} 个
                    </span>
                  </template>
                  <template v-else>
                    未在包清单中声明标准驱动入口（仍可作为依赖包或手动指定驱动类名使用）
                  </template>
                </div>
              </div>

              <div class="ld-jar-ops">
                <template v-if="confirmDeleteJar === jar.fileName">
                  <button
                    type="button"
                    class="btn btn-sm btn-danger"
                    :disabled="deletingJarName === jar.fileName"
                    @click="handleDeleteJar(jar.fileName)"
                  >
                    {{ deletingJarName === jar.fileName ? '删除中...' : '确认删除' }}
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="confirmDeleteJar = null"
                  >
                    取消
                  </button>
                </template>
                <button
                  v-else
                  type="button"
                  class="btn btn-sm"
                  style="color: var(--prod)"
                  @click="confirmDeleteJar = jar.fileName"
                >
                  删除
                </button>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ld-backdrop {
  z-index: 108;
}
.ld-modal {
  width: min(880px, 95vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}
.ld-header-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
}
.ld-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  padding: 14px 16px 16px;
}
.ld-dir-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 11px 13px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.ld-dir-info {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  flex: 1;
}
.ld-dir-label-row {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.ld-dir-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}
.ld-dir-path-row {
  min-width: 0;
}
.ld-path-code,
.ld-jar-code {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 6px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
  word-break: break-all;
}
.ld-dir-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  flex-shrink: 0;
}
.ld-env-card {
  border-radius: 10px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  overflow: hidden;
}
.ld-env-strip {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 9px 13px;
}
.ld-env-item {
  display: flex;
  align-items: center;
  gap: 9px;
  flex: 1;
  min-width: 260px;
}
.ld-env-sep {
  width: 1px;
  height: 26px;
  background: var(--border);
  flex-shrink: 0;
}
.ld-env-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.ld-env-dot.ok {
  background: var(--dev);
  box-shadow: 0 0 0 3px var(--dev-bg);
}
.ld-env-dot.warn {
  background: var(--test);
  box-shadow: 0 0 0 3px var(--test-bg);
}
.ld-env-dot.off {
  background: var(--text-muted);
}
.ld-env-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}
.ld-env-title {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
}
.ld-env-sub {
  font-size: 11px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ld-env-sub code {
  font-family: var(--font-mono);
  font-size: 10.5px;
}
.ld-env-btns {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}
.ld-odbc-drawer {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  padding: 10px 13px 12px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}
.ld-odbc-col {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.ld-odbc-col-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}
.ld-odbc-empty {
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 1.5;
}
.ld-odbc-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 150px;
  overflow-y: auto;
}
.ld-odbc-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 8px;
  border-radius: 7px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  font-size: 11.5px;
}
.ld-odbc-name {
  color: var(--text-primary);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ld-banner {
  padding: 9px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
  border: 1px solid var(--border);
}
.ld-banner.tone-error {
  background: var(--prod-bg);
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.25);
}
.ld-banner.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.24);
}
.ld-import-strip {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--accent-soft);
  border: 1px solid rgba(0, 122, 255, 0.24);
}
.ld-import-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.ld-import-fields {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ld-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.ld-section-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
}
.ld-section-head > div {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}
.ld-muted-meta {
  font-size: 11px;
  color: var(--text-muted);
}
.ld-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 10px;
  background: var(--bg-control);
  color: var(--text-secondary);
  flex-shrink: 0;
}
.ld-pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 500;
  white-space: nowrap;
}
.ld-pill-ready {
  background: var(--dev-bg);
  color: var(--dev);
}
.ld-pill-warn {
  background: var(--test-bg);
  color: var(--test);
}
.ld-pill-missing {
  background: var(--bg-control);
  color: var(--text-muted);
}
.ld-pill-accent {
  background: var(--accent-soft);
  color: var(--accent);
}
.ld-table-wrap {
  border: 1px solid var(--border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--bg-elevated);
}
.ld-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.ld-table th {
  text-align: left;
  font-weight: 600;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-chrome);
  padding: 8px 10px;
  border-bottom: 1px solid var(--border);
}
.ld-table td {
  padding: 9px 10px;
  border-bottom: 1px solid var(--border-subtle);
  vertical-align: top;
}
.ld-table tbody tr:last-child td {
  border-bottom: none;
}
.ld-table tbody tr.is-highlighted {
  background: var(--accent-soft);
}
.ld-eng-name-line {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ld-eng-name {
  font-weight: 600;
  color: var(--text-primary);
}
.ld-eng-sub {
  margin-top: 3px;
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.35;
}
.ld-mode-seg {
  display: inline-flex;
}
.ld-mode-seg .seg-btn {
  padding: 3px 7px;
  font-size: 11px;
}
.ld-mode-seg .seg-btn:disabled {
  opacity: 0.42;
  cursor: not-allowed;
}
.ld-builtin-note {
  font-size: 11.5px;
  color: var(--text-muted);
  padding-top: 4px;
}
.ld-no-builtin-hint {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  line-height: 1.45;
}
.ld-cfg-stack {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.ld-cfg-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.ld-compact-field {
  height: 27px;
  padding: 2px 8px;
  font-size: 11.5px;
}
.ld-mono {
  font-family: var(--font-mono);
}
.ld-ops-cell {
  text-align: right;
  white-space: nowrap;
}
.ld-ops-cell > * + * {
  margin-left: 5px;
}
.ld-live-toggle {
  display: inline-block;
  margin-top: 5px;
  font-size: 11px;
}
.ld-test-inline {
  margin-top: 5px;
  font-size: 11px;
  line-height: 1.4;
}
.ld-test-inline.ok {
  color: var(--dev);
}
.ld-test-inline.fail {
  color: var(--prod);
}
.ld-live-test-row td {
  background: var(--bg-chrome);
  padding: 8px 12px;
}
.ld-live-test-box {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.ld-live-test-label {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
}
.ld-empty-box {
  padding: 20px 14px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
  border-radius: 10px;
  border: 1px dashed var(--border);
  background: var(--bg-chrome);
  line-height: 1.6;
}
.ld-jars-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.ld-jar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 11px;
  border-radius: 9px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
}
.ld-jar-main {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.ld-jar-title-line {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.ld-jar-sub-line {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.4;
  word-break: break-all;
}
.ld-jar-ops {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}
.ld-dl-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.ld-dl-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 11px;
  border-radius: 9px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
}
.ld-dl-card.is-highlighted {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.ld-dl-main {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.ld-dl-head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ld-dl-name {
  font-size: 12px;
  color: var(--text-primary);
}
.ld-dl-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  overflow: hidden;
}
.ld-dl-ops {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 4px;
  flex-shrink: 0;
}
.ld-mirror-badge {
  font-size: 10px;
  color: var(--dev);
  background: var(--dev-bg);
  padding: 1px 6px;
  border-radius: 999px;
}
@media (max-width: 720px) {
  .ld-dl-grid {
    grid-template-columns: 1fr;
  }
  .ld-env-sep {
    display: none;
  }
  .ld-odbc-drawer {
    grid-template-columns: 1fr;
  }
}
</style>
