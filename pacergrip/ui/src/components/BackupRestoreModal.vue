<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  enhancedSqlDump,
  enhancedSqlRestore,
  isNativeRuntime,
  listDatabases,
  listRoutines,
  listTables,
  parallelChunkedBackup,
  pickDirectoryToMount,
  pickSaveSqlDumpPath,
  pickSqlScriptFile,
  selectiveTableRestore,
  type ConnectionProfile,
  type DatabaseMeta,
  type EnhancedSqlDumpResultDto,
  type EnhancedSqlRestoreResultDto,
  type ParallelBackupResultDto,
  type RoutineMeta,
  type SelectiveRestoreResultDto,
  type TableMeta,
} from '../api/ipc';
import {
  getEngineDisplayName,
  isConnectionProfileReadOnly,
  isRedisEngineKey,
} from '../utils/sqlTools';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  tablesByKey?: Record<string, TableMeta[]>;
  routinesByKey?: Record<string, RoutineMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialTab?: 'backup' | 'restore' | 'parallel_backup' | 'selective_restore';
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'restored', profileId: string, dbName: string): void;
}>();

const activeTab = ref<'backup' | 'restore' | 'parallel_backup' | 'selective_restore'>('backup');

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const localTables = reactive<Record<string, TableMeta[]>>({});
const localRoutines = reactive<Record<string, RoutineMeta[]>>({});

// Backup state
const bkProfileId = ref('');
const bkDbName = ref('');
const bkDbs = ref<DatabaseMeta[]>([]);
const bkAllTables = ref<TableMeta[]>([]);
const bkRoutines = ref<RoutineMeta[]>([]);
const bkObjectFilter = ref('');
const bkSelectedObjects = ref<string[]>([]);
const bkMode = ref<'both' | 'schema_only' | 'data_only'>('both');
const bkBatchInsertSize = ref(200);
const bkGzip = ref(false);
const bkIncludeDrop = ref(true);
const bkIncludeRoutines = ref(true);
const bkOutputPath = ref('');
const bkRunning = ref(false);
const bkError = ref('');
const bkResult = ref<EnhancedSqlDumpResultDto | null>(null);

// Restore state
const rsProfileId = ref('');
const rsDbName = ref('');
const rsDbs = ref<DatabaseMeta[]>([]);
const rsFilePath = ref('');
const rsContinueOnError = ref(false);
const rsUseTransaction = ref(true);
const rsProdConfirmed = ref(false);
const rsRunning = ref(false);
const rsError = ref('');
const rsResult = ref<EnhancedSqlRestoreResultDto | null>(null);

// Parallel Chunked Backup (.pacer-bk + S3 Presigned Upload) state
const pbOutputDir = ref('');
const pbConcurrency = ref(4);
const pbChunkRows = ref(5000);
const pbCompressGzip = ref(true);
const pbPresignedUrl = ref('');
const pbRunning = ref(false);
const pbError = ref('');
const pbResult = ref<ParallelBackupResultDto | null>(null);

// Selective Table Restore state
const srManifestPath = ref('');
const srTablesText = ref('');
const srTruncateBefore = ref(false);
const srDryRun = ref(true);
const srRunning = ref(false);
const srError = ref('');
const srResult = ref<SelectiveRestoreResultDto | null>(null);

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const bkProfile = computed(
  () => sqlConnections.value.find((c) => c.id === bkProfileId.value) ?? null,
);
const rsProfile = computed(
  () => sqlConnections.value.find((c) => c.id === rsProfileId.value) ?? null,
);

const rsIsReadOnly = computed(() => isConnectionProfileReadOnly(rsProfile.value));
const rsIsProd = computed(() => rsProfile.value?.env === 'PROD');

const bkBaseTables = computed(() =>
  bkAllTables.value.filter((t) => !(t.tableType ?? '').toUpperCase().includes('VIEW')),
);
const bkViews = computed(() =>
  bkAllTables.value.filter((t) => (t.tableType ?? '').toUpperCase().includes('VIEW')),
);

const filteredBkTables = computed(() => {
  const q = bkObjectFilter.value.trim().toLowerCase();
  if (!q) return bkBaseTables.value;
  return bkBaseTables.value.filter((t) => t.name.toLowerCase().includes(q));
});

const filteredBkViews = computed(() => {
  const q = bkObjectFilter.value.trim().toLowerCase();
  if (!q) return bkViews.value;
  return bkViews.value.filter((t) => t.name.toLowerCase().includes(q));
});

const filteredBkRoutines = computed(() => {
  const q = bkObjectFilter.value.trim().toLowerCase();
  if (!q) return bkRoutines.value;
  return bkRoutines.value.filter((r) => r.name.toLowerCase().includes(q));
});

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function defaultDumpFileName(dbName: string, gzip: boolean): string {
  const safeDb = (dbName || 'database').replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  const d = new Date();
  const stamp = `${d.getFullYear()}${String(d.getMonth() + 1).padStart(2, '0')}${String(d.getDate()).padStart(2, '0')}`;
  return `${safeDb}_backup_${stamp}.${gzip ? 'sql.gz' : 'sql'}`;
}

async function fetchDbsCached(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) return props.databasesByProfile[profileId];
  if (localDbs[profileId]?.length) return localDbs[profileId];
  const dbs = await listDatabases(profileId);
  localDbs[profileId] = dbs;
  return dbs;
}

async function fetchTablesCached(profileId: string, dbName: string): Promise<TableMeta[]> {
  if (!profileId || !dbName) return [];
  const k = `${profileId}:${dbName}`;
  if (props.tablesByKey?.[k]?.length) return props.tablesByKey[k];
  if (localTables[k]?.length) return localTables[k];
  const tbls = await listTables(profileId, dbName);
  localTables[k] = tbls;
  return tbls;
}

async function fetchRoutinesCached(profileId: string, dbName: string): Promise<RoutineMeta[]> {
  if (!profileId || !dbName) return [];
  const k = `${profileId}:${dbName}`;
  if (props.routinesByKey?.[k]) return props.routinesByKey[k];
  if (localRoutines[k]) return localRoutines[k];
  try {
    const list = await listRoutines(profileId, dbName);
    localRoutines[k] = list;
    return list;
  } catch {
    return [];
  }
}

async function onBackupTargetChange(level: 'profile' | 'db') {
  bkError.value = '';
  bkResult.value = null;
  if (level === 'profile') {
    bkDbs.value = await fetchDbsCached(bkProfileId.value).catch(() => []);
    if (!bkDbs.value.some((d) => d.name === bkDbName.value)) {
      bkDbName.value = bkDbs.value[0]?.name ?? '';
    }
  }
  if (bkProfileId.value && bkDbName.value) {
    const [tables, routines] = await Promise.all([
      fetchTablesCached(bkProfileId.value, bkDbName.value).catch(() => []),
      fetchRoutinesCached(bkProfileId.value, bkDbName.value).catch(() => []),
    ]);
    bkAllTables.value = tables;
    bkRoutines.value = routines;
    bkSelectedObjects.value = tables.map((t) => t.name);
    if (!bkOutputPath.value || !bkOutputPath.value.includes('/') && !bkOutputPath.value.includes('\\')) {
      bkOutputPath.value = defaultDumpFileName(bkDbName.value, bkGzip.value);
    }
  } else {
    bkAllTables.value = [];
    bkRoutines.value = [];
    bkSelectedObjects.value = [];
  }
}

async function onRestoreProfileChange() {
  rsError.value = '';
  rsResult.value = null;
  rsProdConfirmed.value = false;
  rsDbs.value = await fetchDbsCached(rsProfileId.value).catch(() => []);
  if (!rsDbs.value.some((d) => d.name === rsDbName.value)) {
    rsDbName.value = rsDbs.value[0]?.name ?? '';
  }
}

function toggleBkObject(name: string) {
  if (bkSelectedObjects.value.includes(name)) {
    bkSelectedObjects.value = bkSelectedObjects.value.filter((n) => n !== name);
  } else {
    bkSelectedObjects.value = [...bkSelectedObjects.value, name];
  }
}

function selectAllBkObjects(selectAll: boolean) {
  const visible = [
    ...filteredBkTables.value.map((t) => t.name),
    ...filteredBkViews.value.map((v) => v.name),
  ];
  if (!bkObjectFilter.value.trim()) {
    bkSelectedObjects.value = selectAll ? visible : [];
    return;
  }
  const set = new Set(bkSelectedObjects.value);
  for (const name of visible) {
    if (selectAll) set.add(name);
    else set.delete(name);
  }
  bkSelectedObjects.value = Array.from(set);
}

function invertBkObjects() {
  const visible = [
    ...filteredBkTables.value.map((t) => t.name),
    ...filteredBkViews.value.map((v) => v.name),
  ];
  const set = new Set(bkSelectedObjects.value);
  for (const name of visible) {
    if (set.has(name)) set.delete(name);
    else set.add(name);
  }
  bkSelectedObjects.value = Array.from(set);
}

watch(bkGzip, (isGz) => {
  const cur = bkOutputPath.value.trim();
  if (!cur) return;
  if (isGz && cur.toLowerCase().endsWith('.sql')) {
    bkOutputPath.value = `${cur}.gz`;
  } else if (!isGz && cur.toLowerCase().endsWith('.sql.gz')) {
    bkOutputPath.value = cur.slice(0, -3);
  }
});

async function browseBackupOutputPath() {
  if (!isNativeRuntime()) {
    emit('notify', '请在桌面客户端中使用系统文件保存对话框，或直接输入目标路径');
    return;
  }
  try {
    const def = bkOutputPath.value.trim() || defaultDumpFileName(bkDbName.value, bkGzip.value);
    const picked = await pickSaveSqlDumpPath(def);
    if (!picked) return;
    bkOutputPath.value =
      bkGzip.value && !picked.toLowerCase().endsWith('.gz') ? `${picked}.gz` : picked;
  } catch (err) {
    bkError.value = String(err);
  }
}

async function browseRestoreFilePath() {
  if (!isNativeRuntime()) {
    emit('notify', '请在桌面客户端中选择本地 .sql / .sql.gz 备份文件');
    return;
  }
  try {
    const picked = await pickSqlScriptFile();
    if (picked) rsFilePath.value = picked;
  } catch (err) {
    rsError.value = String(err);
  }
}

async function executeBackupDump() {
  if (!bkProfileId.value || !bkDbName.value) {
    bkError.value = '请选择需要备份的连接和数据库';
    return;
  }
  if (!bkOutputPath.value.trim()) {
    bkError.value = '请指定备份文件保存路径';
    return;
  }
  if (bkSelectedObjects.value.length === 0 && !bkIncludeRoutines.value) {
    bkError.value = '请至少勾选 1 张表/视图或勾选导出存储过程';
    return;
  }
  bkRunning.value = true;
  bkError.value = '';
  bkResult.value = null;
  try {
    const res = await enhancedSqlDump({
      profileId: bkProfileId.value,
      dbName: bkDbName.value,
      outputPath: bkOutputPath.value.trim(),
      tables: bkSelectedObjects.value.length > 0 ? bkSelectedObjects.value : undefined,
      mode: bkMode.value,
      batchInsertSize: Math.max(1, Math.min(5000, Math.floor(bkBatchInsertSize.value || 200))),
      gzip: bkGzip.value,
      includeDropTable: bkIncludeDrop.value,
      includeRoutines: bkIncludeRoutines.value,
    });
    bkResult.value = res;
    emit(
      'notify',
      `数据库备份成功：导出 ${res.tableCount} 张表、${res.rowCount.toLocaleString()} 行 -> ${res.outputPath}`,
    );
  } catch (err) {
    bkError.value = `备份导出失败：${String(err)}`;
  } finally {
    bkRunning.value = false;
  }
}

async function executeSqlRestore() {
  if (!rsProfileId.value || !rsDbName.value) {
    rsError.value = '请选择还原目标连接与数据库';
    return;
  }
  if (!rsFilePath.value.trim()) {
    rsError.value = '请选择或输入待还原的 .sql / .sql.gz 文件路径';
    return;
  }
  if (rsIsReadOnly.value) {
    rsError.value = '目标连接为只读模式，禁止执行还原写入';
    return;
  }
  if (rsIsProd.value && !rsProdConfirmed.value) {
    rsError.value = '目标连接为 PROD 生产环境，请先勾选下方生产环境还原确认';
    return;
  }
  rsRunning.value = true;
  rsError.value = '';
  rsResult.value = null;
  try {
    const res = await enhancedSqlRestore({
      profileId: rsProfileId.value,
      dbName: rsDbName.value,
      filePath: rsFilePath.value.trim(),
      continueOnError: rsContinueOnError.value,
      useTransaction: rsUseTransaction.value,
    });
    rsResult.value = res;
    emit(
      'notify',
      res.failedStatements === 0
        ? `SQL 还原完成：成功执行 ${res.executedStatements} 条语句（${res.durationMs} ms）`
        : `SQL 还原结束：执行 ${res.executedStatements} 条，失败 ${res.failedStatements} 条`,
      res.failedStatements > 0,
    );
    emit('restored', rsProfileId.value, rsDbName.value);
  } catch (err) {
    rsError.value = `还原导入失败：${String(err)}`;
  } finally {
    rsRunning.value = false;
  }
}

async function copyRestoreErrors() {
  if (!rsResult.value || rsResult.value.errors.length === 0) return;
  const text = rsResult.value.errors
    .map((e) => `[#${e.statementIndex}] ${e.message}\nSQL: ${e.snippet}`)
    .join('\n\n');
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', `已复制 ${rsResult.value.errors.length} 条错误详情`);
  } catch {
    emit('notify', '复制错误详情失败', true);
  }
}

async function browseParallelBackupDir() {
  if (!isNativeRuntime()) {
    emit('notify', '请在桌面端选择 .pacer-bk 归档输出目录');
    return;
  }
  try {
    const picked = await pickDirectoryToMount(pbOutputDir.value || undefined);
    if (picked) pbOutputDir.value = picked;
  } catch (err) {
    pbError.value = String(err);
  }
}

async function executeParallelBackup() {
  if (!bkProfileId.value || !bkDbName.value) {
    pbError.value = '请选择需要并行备份的连接与数据库';
    return;
  }
  if (bkSelectedObjects.value.length === 0) {
    pbError.value = '请至少勾选 1 张需要并行分块备份的数据表';
    return;
  }
  if (!pbOutputDir.value.trim()) {
    pbError.value = '请选择或填写 .pacer-bk 归档输出目录';
    return;
  }
  pbRunning.value = true;
  pbError.value = '';
  pbResult.value = null;
  try {
    const res = await parallelChunkedBackup({
      profileId: bkProfileId.value,
      dbName: bkDbName.value,
      tables: [...bkSelectedObjects.value],
      outputDir: pbOutputDir.value.trim(),
      concurrency: Math.max(1, Math.min(16, Math.floor(pbConcurrency.value || 4))),
      chunkRows: Math.max(200, Math.min(50000, Math.floor(pbChunkRows.value || 5000))),
      compressGzip: pbCompressGzip.value,
      presignedUploadUrl: pbPresignedUrl.value.trim() || null,
    });
    pbResult.value = res;
    srManifestPath.value = res.manifestPath;
    srTablesText.value = res.tables.map((t) => t.tableName).join(', ');
    emit(
      'notify',
      `并行分块备份完成：${res.totalTables} 表 / ${res.totalRows.toLocaleString()} 行（${res.durationMs} ms）`,
    );
  } catch (err) {
    pbError.value = `并行分块备份失败：${String(err)}`;
  } finally {
    pbRunning.value = false;
  }
}

function jumpToSelectiveRestoreWithManifest() {
  if (pbResult.value) {
    srManifestPath.value = pbResult.value.manifestPath;
    srTablesText.value = pbResult.value.tables.map((t) => t.tableName).join(', ');
  }
  activeTab.value = 'selective_restore';
}

async function executeSelectiveRestore() {
  if (!rsProfileId.value || !rsDbName.value) {
    srError.value = '请选择目标连接与数据库';
    return;
  }
  if (!srManifestPath.value.trim()) {
    srError.value = '请填写 .pacer-bk 备份清单路径 (manifest.json)';
    return;
  }
  const tables = srTablesText.value
    .split(/[,，\n]/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (tables.length === 0) {
    srError.value = '请指定至少 1 张需要选择性恢复的表名';
    return;
  }
  if (!srDryRun.value && rsIsReadOnly.value) {
    srError.value = '目标连接为只读模式，仅允许 Dry-Run 校验';
    return;
  }
  if (!srDryRun.value && rsIsProd.value && !rsProdConfirmed.value) {
    srError.value = '目标连接为 PROD 生产环境，请先勾选下方生产环境确认';
    return;
  }
  srRunning.value = true;
  srError.value = '';
  srResult.value = null;
  try {
    const res = await selectiveTableRestore({
      profileId: rsProfileId.value,
      dbName: rsDbName.value,
      manifestPath: srManifestPath.value.trim(),
      tables,
      truncateBeforeRestore: srTruncateBefore.value,
      dryRun: srDryRun.value,
    });
    srResult.value = res;
    emit(
      'notify',
      res.dryRun
        ? `选择性恢复预检通过：校验 ${res.restoredTables.length} 张表（SHA-256 ${res.verifiedChecksums ? '一致' : '异常'}）`
        : `单表选择性恢复完成：恢复 ${res.restoredTables.length} 表 / ${res.totalRowsRestored.toLocaleString()} 行（${res.durationMs} ms）`,
    );
    if (!res.dryRun) {
      emit('restored', rsProfileId.value, rsDbName.value);
    }
  } catch (err) {
    srError.value = `单表选择性恢复失败：${String(err)}`;
  } finally {
    srRunning.value = false;
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    activeTab.value = props.initialTab || 'backup';
    const defProf = props.initialProfileId || sqlConnections.value[0]?.id || '';
    bkProfileId.value = defProf;
    bkDbName.value = props.initialDbName || '';
    rsProfileId.value = defProf;
    rsDbName.value = props.initialDbName || '';
    bkResult.value = null;
    rsResult.value = null;
    bkError.value = '';
    rsError.value = '';
    await Promise.all([onBackupTargetChange('profile'), onRestoreProfileChange()]);
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card br-modal-card">
      <div class="modal-header">
        <div class="br-header-left">
          <span>可视化备份与还原向导</span>
          <div class="br-tab-switch">
            <button
              type="button"
              class="br-tab-btn"
              :class="{ active: activeTab === 'backup' }"
              @click="activeTab = 'backup'"
            >
              备份导出 SQL
            </button>
            <button
              type="button"
              class="br-tab-btn"
              :class="{ active: activeTab === 'restore' }"
              @click="activeTab = 'restore'"
            >
              还原导入 SQL
            </button>
            <button
              type="button"
              class="br-tab-btn"
              :class="{ active: activeTab === 'parallel_backup' }"
              @click="activeTab = 'parallel_backup'"
            >
              多表并行分块备份 (.pacer-bk)
            </button>
            <button
              type="button"
              class="br-tab-btn"
              :class="{ active: activeTab === 'selective_restore' }"
              @click="activeTab = 'selective_restore'"
            >
              单表秒级选择性恢复
            </button>
          </div>
        </div>
        <button class="icon-btn compact" type="button" @click="emit('close')">×</button>
      </div>

      <!-- TAB 1: BACKUP -->
      <div v-if="activeTab === 'backup'" class="br-body">
        <div class="br-grid-2">
          <div class="form-field">
            <label>源数据库连接</label>
            <select v-model="bkProfileId" class="field" @change="onBackupTargetChange('profile')">
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
              </option>
            </select>
          </div>
          <div class="form-field">
            <label>源数据库 / Schema</label>
            <select v-model="bkDbName" class="field" @change="onBackupTargetChange('db')">
              <option v-for="d in bkDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
            </select>
          </div>
        </div>

        <div class="br-toolbar">
          <div class="br-toolbar-left">
            <input
              v-model="bkObjectFilter"
              class="field"
              style="width: 220px"
              placeholder="筛选表、视图或存储过程..."
            />
            <button type="button" class="btn btn-sm" @click="selectAllBkObjects(true)">全选</button>
            <button type="button" class="btn btn-sm" @click="selectAllBkObjects(false)">清空</button>
            <button type="button" class="btn btn-sm" @click="invertBkObjects">反选</button>
            <span class="br-muted">
              已选 {{ bkSelectedObjects.length }}/{{ bkAllTables.length }} 项（表 {{ bkBaseTables.length }} · 视图 {{ bkViews.length }} · 例程 {{ bkRoutines.length }}）
            </span>
          </div>
        </div>

        <div class="br-objects-panel">
          <div class="br-obj-group">
            <div class="br-obj-group-title">数据表 ({{ filteredBkTables.length }})</div>
            <div class="commercial-checklist-box" style="max-height: 145px">
              <label v-for="t in filteredBkTables" :key="t.name" class="commercial-check-item">
                <input
                  type="checkbox"
                  :checked="bkSelectedObjects.includes(t.name)"
                  @change="toggleBkObject(t.name)"
                />
                <span class="br-ellipsis">{{ t.name }}</span>
              </label>
              <span v-if="filteredBkTables.length === 0" class="br-muted">无匹配数据表</span>
            </div>
          </div>

          <div v-if="filteredBkViews.length > 0 || filteredBkRoutines.length > 0" class="br-grid-2" style="margin-top: 8px">
            <div v-if="filteredBkViews.length > 0" class="br-obj-group">
              <div class="br-obj-group-title">视图 ({{ filteredBkViews.length }})</div>
              <div class="commercial-checklist-box" style="max-height: 100px">
                <label v-for="v in filteredBkViews" :key="v.name" class="commercial-check-item">
                  <input
                    type="checkbox"
                    :checked="bkSelectedObjects.includes(v.name)"
                    @change="toggleBkObject(v.name)"
                  />
                  <span class="br-ellipsis">{{ v.name }}</span>
                </label>
              </div>
            </div>

            <div v-if="filteredBkRoutines.length > 0" class="br-obj-group">
              <div class="br-obj-group-title">
                <span>存储过程 / 函数 / 触发器 ({{ filteredBkRoutines.length }})</span>
                <label class="commercial-check" style="font-weight: 500">
                  <input v-model="bkIncludeRoutines" type="checkbox" />
                  <span>随备份导出</span>
                </label>
              </div>
              <div class="br-routine-chips">
                <span v-for="r in filteredBkRoutines.slice(0, 30)" :key="r.name" class="br-routine-pill">
                  {{ r.name }} <em>{{ r.kind }}</em>
                </span>
              </div>
            </div>
          </div>
        </div>

        <!-- Dump Options -->
        <div class="br-options-card">
          <div class="br-options-row">
            <span class="br-opt-label">导出内容</span>
            <label class="commercial-check">
              <input v-model="bkMode" type="radio" value="both" />
              <span>结构 + 数据</span>
            </label>
            <label class="commercial-check">
              <input v-model="bkMode" type="radio" value="schema_only" />
              <span>仅结构 (DDL)</span>
            </label>
            <label class="commercial-check">
              <input v-model="bkMode" type="radio" value="data_only" />
              <span>仅数据 (INSERT)</span>
            </label>
          </div>

          <div class="br-options-row">
            <span class="br-opt-label">高级选项</span>
            <label class="commercial-check">
              <input v-model="bkGzip" type="checkbox" />
              <span>启用 .sql.gz 压缩</span>
            </label>
            <label class="commercial-check">
              <input v-model="bkIncludeDrop" type="checkbox" />
              <span>包含 DROP TABLE IF EXISTS</span>
            </label>
            <label class="commercial-check">
              <input v-model="bkIncludeRoutines" type="checkbox" />
              <span>包含存储过程与函数</span>
            </label>
            <span class="br-inline-num">
              <span>批量 INSERT 行数</span>
              <input
                v-model.number="bkBatchInsertSize"
                type="number"
                min="1"
                max="5000"
                class="field"
                style="width: 78px; padding: 3px 6px"
                :disabled="bkMode === 'schema_only'"
              />
            </span>
          </div>

          <div class="br-path-row">
            <span class="br-opt-label">导出路径</span>
            <input
              v-model="bkOutputPath"
              type="text"
              class="field"
              style="flex: 1"
              placeholder="选择或输入输出 .sql / .sql.gz 文件路径"
            />
            <button type="button" class="btn btn-sm" @click="browseBackupOutputPath">
              选择保存路径...
            </button>
          </div>
        </div>

        <div v-if="bkError" class="status-banner-error">{{ bkError }}</div>

        <div v-if="bkResult" class="br-success-card">
          <div class="br-result-kpis">
            <div><span>导出表数</span><strong>{{ bkResult.tableCount }}</strong></div>
            <div><span>导出行数</span><strong>{{ bkResult.rowCount.toLocaleString() }}</strong></div>
            <div><span>文件体积</span><strong>{{ formatBytes(bkResult.bytesWritten) }}</strong></div>
            <div><span>压缩模式</span><strong>{{ bkResult.compressed ? 'GZIP (.sql.gz)' : '纯文本 (.sql)' }}</strong></div>
            <div><span>耗时</span><strong>{{ bkResult.durationMs }} ms</strong></div>
          </div>
          <div class="br-path-echo">输出文件：{{ bkResult.outputPath }}</div>
        </div>

        <div class="modal-footer" style="margin-top: 10px">
          <span class="br-muted">
            {{ bkProfile ? `${bkProfile.name} · ${bkDbName || '-'}` : '' }}
          </span>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" :disabled="bkRunning" @click="emit('close')">
              关闭
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="bkRunning || busy || !bkProfileId || !bkDbName || !bkOutputPath.trim()"
              @click="executeBackupDump"
            >
              {{ bkRunning ? '正在备份导出...' : '开始备份导出' }}
            </button>
          </div>
        </div>
      </div>

      <!-- TAB 2: RESTORE -->
      <div v-else-if="activeTab === 'restore'" class="br-body">
        <div class="br-grid-2">
          <div class="form-field">
            <label>目标数据库连接</label>
            <select v-model="rsProfileId" class="field" @change="onRestoreProfileChange">
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }} · {{ c.env }})
              </option>
            </select>
          </div>
          <div class="form-field">
            <label>目标数据库 / Schema</label>
            <select v-model="rsDbName" class="field">
              <option v-for="d in rsDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
            </select>
          </div>
        </div>

        <div class="br-options-card" style="margin-top: 10px">
          <div class="br-path-row">
            <span class="br-opt-label">备份文件</span>
            <input
              v-model="rsFilePath"
              type="text"
              class="field"
              style="flex: 1"
              placeholder="选择本地 .sql 或 .sql.gz 备份文件"
            />
            <button type="button" class="btn btn-sm" @click="browseRestoreFilePath">
              选择文件...
            </button>
          </div>

          <div class="br-options-row" style="margin-top: 8px">
            <span class="br-opt-label">执行策略</span>
            <label class="commercial-check">
              <input v-model="rsContinueOnError" type="checkbox" />
              <span>遇错继续执行（跳过单条失败语句并汇总错误列表）</span>
            </label>
            <label class="commercial-check">
              <input v-model="rsUseTransaction" type="checkbox" />
              <span>单事务执行（失败时保持事务一致性）</span>
            </label>
          </div>
        </div>

        <div v-if="rsIsProd" class="commercial-prod-guard">
          <label class="commercial-check" style="color: var(--prod); font-weight: 600">
            <input v-model="rsProdConfirmed" type="checkbox" />
            <span>
              目标连接「{{ rsProfile?.name }}」为 PROD 生产环境，还原脚本可能覆盖现有表与数据，我已确认继续执行
            </span>
          </label>
        </div>

        <div v-if="rsError" class="status-banner-error" style="margin-top: 10px">{{ rsError }}</div>

        <div v-if="rsResult" class="br-restore-report">
          <div class="br-result-kpis">
            <div>
              <span>已执行语句</span>
              <strong style="color: var(--dev)">{{ rsResult.executedStatements }}</strong>
            </div>
            <div>
              <span>失败语句</span>
              <strong :style="{ color: rsResult.failedStatements > 0 ? 'var(--prod)' : 'var(--dev)' }">
                {{ rsResult.failedStatements }}
              </strong>
            </div>
            <div>
              <span>总耗时</span>
              <strong>{{ rsResult.durationMs }} ms</strong>
            </div>
          </div>

          <div v-if="rsResult.errors.length > 0" class="br-error-list-wrap">
            <div class="br-err-head">
              <strong>错误明细 ({{ rsResult.errors.length }} 条)</strong>
              <button type="button" class="btn btn-sm" @click="copyRestoreErrors">
                复制错误报告
              </button>
            </div>
            <div class="br-err-scroll">
              <table class="designer-table">
                <thead>
                  <tr>
                    <th style="width: 68px">语句 #</th>
                    <th style="width: 42%">SQL 片段</th>
                    <th>错误原因</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(item, idx) in rsResult.errors" :key="idx">
                    <td class="mono">#{{ item.statementIndex }}</td>
                    <td class="mono" style="word-break: break-all">{{ item.snippet }}</td>
                    <td style="color: var(--prod)">{{ item.message }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <div class="modal-footer" style="margin-top: 12px">
          <span class="br-muted">支持纯文本 .sql 与压缩 .sql.gz 备份文件</span>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" :disabled="rsRunning" @click="emit('close')">
              关闭
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="
                rsRunning ||
                busy ||
                rsIsReadOnly ||
                !rsProfileId ||
                !rsDbName ||
                !rsFilePath.trim() ||
                (rsIsProd && !rsProdConfirmed)
              "
              @click="executeSqlRestore"
            >
              {{ rsRunning ? '正在还原执行...' : '开始还原导入' }}
            </button>
          </div>
        </div>
      </div>

      <!-- TAB 3: PARALLEL CHUNKED BACKUP (.pacer-bk + S3 Presigned Upload) -->
      <div v-else-if="activeTab === 'parallel_backup'" class="br-body">
        <div class="br-grid-2">
          <div class="form-field">
            <label>源数据库连接</label>
            <select v-model="bkProfileId" class="field" @change="onBackupTargetChange('profile')">
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
              </option>
            </select>
          </div>
          <div class="form-field">
            <label>源数据库 / Schema</label>
            <select v-model="bkDbName" class="field" @change="onBackupTargetChange('db')">
              <option v-for="d in bkDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
            </select>
          </div>
        </div>

        <div class="br-toolbar">
          <div class="br-toolbar-left">
            <button type="button" class="btn btn-sm" @click="selectAllBkObjects(true)">全选数据表</button>
            <button type="button" class="btn btn-sm" @click="selectAllBkObjects(false)">清空</button>
            <span class="br-muted">已勾选 {{ bkSelectedObjects.length }} 张表进行并行分块归档</span>
          </div>
        </div>

        <div class="commercial-checklist-box" style="max-height: 120px">
          <label v-for="t in bkBaseTables" :key="`pb-${t.name}`" class="commercial-check-item">
            <input
              type="checkbox"
              :checked="bkSelectedObjects.includes(t.name)"
              @change="toggleBkObject(t.name)"
            />
            <span class="br-ellipsis">{{ t.name }}</span>
          </label>
        </div>

        <div class="br-options-card">
          <div class="br-options-row">
            <span class="br-opt-label">并行参数</span>
            <span class="br-inline-num">
              <span>并发线程</span>
              <input v-model.number="pbConcurrency" type="number" min="1" max="16" class="field" style="width: 68px; padding: 3px 6px" />
            </span>
            <span class="br-inline-num">
              <span>每块行数</span>
              <input v-model.number="pbChunkRows" type="number" min="200" max="50000" class="field" style="width: 88px; padding: 3px 6px" />
            </span>
            <label class="commercial-check">
              <input v-model="pbCompressGzip" type="checkbox" />
              <span>启用 Gzip 分块压缩与 SHA-256 完整性校验</span>
            </label>
          </div>

          <div class="br-path-row">
            <span class="br-opt-label">归档目录</span>
            <input
              v-model="pbOutputDir"
              type="text"
              class="field mono"
              style="flex: 1"
              placeholder="选择 .pacer-bk 多表并行归档输出目录..."
            />
            <button type="button" class="btn btn-sm" @click="browseParallelBackupDir">选择目录...</button>
          </div>

          <div class="br-path-row">
            <span class="br-opt-label">S3 上传</span>
            <input
              v-model="pbPresignedUrl"
              type="text"
              class="field mono"
              style="flex: 1"
              placeholder="可选：S3 / 对象存储预签名上传 URL (PUT Presigned URL)"
            />
          </div>
        </div>

        <div v-if="pbError" class="status-banner-error">{{ pbError }}</div>

        <div v-if="pbResult" class="br-success-card">
          <div class="br-result-kpis">
            <div><span>归档表数</span><strong>{{ pbResult.totalTables }}</strong></div>
            <div><span>总行数</span><strong>{{ pbResult.totalRows.toLocaleString() }}</strong></div>
            <div><span>压缩体积</span><strong>{{ formatBytes(pbResult.totalBytes) }}</strong></div>
            <div><span>S3 上传</span><strong>{{ pbResult.uploadedRemote ? '已上传' : '仅本地' }}</strong></div>
            <div><span>耗时</span><strong>{{ pbResult.durationMs }} ms</strong></div>
          </div>
          <div class="br-path-echo">清单路径：{{ pbResult.manifestPath }}</div>
          <div v-if="pbResult.tables.length > 0" class="br-err-scroll" style="margin-top: 8px; max-height: 140px">
            <table class="designer-table mono">
              <thead>
                <tr>
                  <th>表名</th>
                  <th>分块文件</th>
                  <th>行数</th>
                  <th>体积</th>
                  <th>SHA-256</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="tb in pbResult.tables" :key="tb.tableName">
                  <td>{{ tb.tableName }}</td>
                  <td>{{ tb.fileName }}</td>
                  <td>{{ tb.rowCount.toLocaleString() }}</td>
                  <td>{{ formatBytes(tb.bytesWritten) }}</td>
                  <td>{{ tb.sha256.slice(0, 16) }}…</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div class="modal-footer" style="margin-top: 8px">
          <button
            v-if="pbResult"
            type="button"
            class="btn btn-sm"
            @click="jumpToSelectiveRestoreWithManifest"
          >
            前往单表选择性恢复 →
          </button>
          <span v-else class="br-muted">支持按表并行分块归档，生成含 SHA-256 校验的 .pacer-bk 清单</span>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" @click="emit('close')">关闭</button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="pbRunning || !bkProfileId || !bkDbName || !pbOutputDir.trim()"
              @click="executeParallelBackup"
            >
              {{ pbRunning ? '并行归档中...' : '开始多表并行备份' }}
            </button>
          </div>
        </div>
      </div>

      <!-- TAB 4: SELECTIVE TABLE RESTORE -->
      <div v-else class="br-body">
        <div class="br-grid-2">
          <div class="form-field">
            <label>目标数据库连接</label>
            <select v-model="rsProfileId" class="field" @change="onRestoreProfileChange">
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }} · {{ c.env }})
              </option>
            </select>
          </div>
          <div class="form-field">
            <label>目标数据库 / Schema</label>
            <select v-model="rsDbName" class="field">
              <option v-for="d in rsDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
            </select>
          </div>
        </div>

        <div class="br-options-card">
          <div class="br-path-row">
            <span class="br-opt-label">清单文件</span>
            <input
              v-model="srManifestPath"
              type="text"
              class="field mono"
              style="flex: 1"
              placeholder="输入 .pacer-bk 备份清单绝对路径（manifest.json）"
            />
          </div>
          <div class="form-field">
            <label>选择性恢复表清单（逗号或换行分隔，仅恢复指定表）</label>
            <textarea
              v-model="srTablesText"
              class="field mono"
              rows="2"
              placeholder="例如：orders, order_items"
            />
          </div>
          <div class="br-options-row">
            <label class="commercial-check">
              <input v-model="srDryRun" type="checkbox" />
              <span>Dry-Run 预检模式（校验 SHA-256 与分块可读性，不写入目标表）</span>
            </label>
            <label class="commercial-check">
              <input v-model="srTruncateBefore" type="checkbox" />
              <span>恢复前先 TRUNCATE 目标表</span>
            </label>
          </div>
        </div>

        <div v-if="rsIsProd && !srDryRun" class="commercial-prod-guard">
          <label class="commercial-check" style="color: var(--prod); font-weight: 600">
            <input v-model="rsProdConfirmed" type="checkbox" />
            <span>目标连接「{{ rsProfile?.name }}」为 PROD 生产环境，我已确认执行单表选择性恢复</span>
          </label>
        </div>

        <div v-if="srError" class="status-banner-error">{{ srError }}</div>

        <div v-if="srResult" class="br-restore-report">
          <div class="br-result-kpis">
            <div><span>恢复表数</span><strong>{{ srResult.restoredTables.length }}</strong></div>
            <div><span>恢复行数</span><strong>{{ srResult.totalRowsRestored.toLocaleString() }}</strong></div>
            <div><span>SHA-256 校验</span><strong>{{ srResult.verifiedChecksums ? '通过' : '失败' }}</strong></div>
            <div><span>执行模式</span><strong>{{ srResult.dryRun ? 'Dry-Run 预检' : '真实写入' }}</strong></div>
            <div><span>耗时</span><strong>{{ srResult.durationMs }} ms</strong></div>
          </div>
          <div class="br-path-echo">{{ srResult.summary }}</div>
        </div>

        <div class="modal-footer" style="margin-top: 8px">
          <span class="br-muted">从 .pacer-bk 并行分块清单中精准定位单表秒级恢复</span>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" @click="emit('close')">关闭</button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="srRunning || !rsProfileId || !rsDbName || !srManifestPath.trim() || (!srDryRun && rsIsProd && !rsProdConfirmed)"
              @click="executeSelectiveRestore"
            >
              {{ srRunning ? '恢复执行中...' : srDryRun ? '运行 SHA-256 预检' : '立即单表秒级恢复' }}
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.br-modal-card {
  width: min(980px, 95vw);
  max-height: 90dvh;
  display: flex;
  flex-direction: column;
}

.br-header-left {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

.br-tab-switch {
  display: inline-flex;
  padding: 2px;
  border-radius: 7px;
  background: var(--bg-control);
  gap: 2px;
}

.br-tab-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 4px 12px;
  border-radius: 5px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.br-tab-btn.active {
  background: var(--bg-island);
  color: var(--accent);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.br-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.br-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.br-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.br-toolbar-left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.br-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.br-obj-group-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 4px;
}

.br-ellipsis {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.br-routine-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  max-height: 100px;
  overflow-y: auto;
  padding: 7px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
}

.br-routine-pill {
  font-size: 11px;
  font-family: var(--font-mono);
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-primary);
}

.br-routine-pill em {
  font-style: normal;
  color: var(--text-muted);
  margin-left: 3px;
}

.br-options-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.br-options-row {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

.br-opt-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
  min-width: 60px;
}

.br-inline-num {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.br-path-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.br-success-card,
.br-restore-report {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control);
  background: var(--bg-editor);
}

.br-result-kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: 8px;
}

.br-result-kpis > div {
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.br-result-kpis span {
  font-size: 11px;
  color: var(--text-muted);
}

.br-result-kpis strong {
  font-size: 14px;
  font-variant-numeric: tabular-nums;
}

.br-path-echo {
  margin-top: 8px;
  font-size: 11.5px;
  font-family: var(--font-mono);
  color: var(--text-secondary);
  word-break: break-all;
}

.br-error-list-wrap {
  margin-top: 10px;
}

.br-err-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
  font-size: 12px;
  color: var(--prod);
}

.br-err-scroll {
  max-height: 200px;
  overflow: auto;
  border: 1px solid var(--border-subtle);
  border-radius: 6px;
}

.mono {
  font-family: var(--font-mono);
  font-size: 11.5px;
}
</style>
