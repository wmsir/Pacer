<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  crossDbTableDataSync,
  exportSqlLintSarif,
  logicalShardQueryStudio,
  runSqlUnitTestSuite,
  type ConnectionProfile,
  type CrossDbColumnMappingDto,
  type CrossDbTableSyncResultDto,
  type DatabaseMeta,
  type StudioLogicalShardQueryResultDto,
  type StudioLogicalShardTargetDto,
  type StudioSarifExportResultDto,
  type StudioSqlUnitTestCaseDto,
  type StudioSqlUnitTestSuiteResultDto,
  type TableMeta,
} from '../api/ipc';
import { useI18n } from '../i18n';

export type DataSyncReconcilerTab = 'sync' | 'shard' | 'unittest';

const props = defineProps<{
  visible: boolean;
  initialTab?: DataSyncReconcilerTab;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  initialProfileId: string;
  initialDbName: string;
  initialTableName?: string;
  initialSql?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', payload: { sql: string; profileId?: string; dbName?: string }): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const { t } = useI18n();

const activeTab = ref<DataSyncReconcilerTab>('sync');

// ==================== Tab 1: Cross-DB Live Table Data Sync & Upsert Reconciler ====================
const sourceProfileId = ref('');
const sourceDb = ref('');
const sourceTable = ref('');
const targetProfileId = ref('');
const targetDb = ref('');
const targetTable = ref('');
const keyColumnsText = ref('id');
const includeInserts = ref(true);
const includeUpdates = ref(true);
const includeDeletes = ref(false);
const maxSyncRows = ref(5000);
const syncBatchSize = ref(200);
const columnMappings = ref<CrossDbColumnMappingDto[]>([]);
const syncRunning = ref(false);
const syncResult = ref<CrossDbTableSyncResultDto | null>(null);

const sourceDbs = computed(() => props.databasesByProfile[sourceProfileId.value] ?? []);
const targetDbs = computed(() => props.databasesByProfile[targetProfileId.value] ?? []);
const sourceTables = computed(
  () => props.tablesByKey[`${sourceProfileId.value}:${sourceDb.value}`] ?? [],
);
const targetTables = computed(
  () => props.tablesByKey[`${targetProfileId.value}:${targetDb.value}`] ?? [],
);

function addMaskMappingRow() {
  columnMappings.value.push({
    sourceColumn: 'phone',
    targetColumn: 'phone',
    maskTransform: 'phone',
  });
}

async function runCrossDbSync(mode: 'preview' | 'apply') {
  if (!sourceProfileId.value || !targetProfileId.value || !sourceTable.value.trim() || !targetTable.value.trim()) {
    emit('notify', '请选择完整的源端与目标端数据源、数据库及表名', true);
    return;
  }
  const keys = keyColumnsText.value
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  if (keys.length === 0) {
    emit('notify', '请至少填写一个比对主键列（如 id）', true);
    return;
  }
  syncRunning.value = true;
  try {
    const res = await crossDbTableDataSync({
      mode,
      sourceProfileId: sourceProfileId.value,
      sourceDb: sourceDb.value,
      sourceTable: sourceTable.value.trim(),
      targetProfileId: targetProfileId.value,
      targetDb: targetDb.value,
      targetTable: targetTable.value.trim(),
      keyColumns: keys,
      columnMappings: columnMappings.value.filter((m) => m.sourceColumn.trim() && m.targetColumn.trim()),
      includeInserts: includeInserts.value,
      includeUpdates: includeUpdates.value,
      includeDeletes: includeDeletes.value,
      maxRows: maxSyncRows.value,
      batchSize: syncBatchSize.value,
    });
    syncResult.value = res;
    emit('notify', res.summary);
  } catch (err) {
    emit('notify', `跨库数据比对同步失败：${String(err)}`, true);
  } finally {
    syncRunning.value = false;
  }
}

// ==================== Tab 2: Desktop Logical Shard Broadcast Query ====================
const logicalTable = ref('orders');
const shardSql = ref('SELECT status, COUNT(*) AS cnt FROM orders GROUP BY status');
const shards = ref<StudioLogicalShardTargetDto[]>([]);
const maxRowsPerShard = ref(200);
const maxTotalRows = ref(2000);
const shardRunning = ref(false);
const shardResult = ref<StudioLogicalShardQueryResultDto | null>(null);

function addShardTarget() {
  const pid = sourceProfileId.value || props.connections[0]?.id || '';
  const db = (props.databasesByProfile[pid] ?? [])[0]?.name || '';
  const idx = shards.value.length;
  shards.value.push({
    shardId: `shard_${String(idx).padStart(2, '0')}`,
    profileId: pid,
    database: db,
    physicalTable: `${logicalTable.value}_${idx}`,
  });
}

function autoPopulateShardsFromDbs() {
  const pid = sourceProfileId.value || props.connections[0]?.id || '';
  const dbs = props.databasesByProfile[pid] ?? [];
  if (dbs.length === 0) {
    addShardTarget();
    return;
  }
  shards.value = dbs.slice(0, 16).map((d, i) => ({
    shardId: `shard_${String(i).padStart(2, '0')}`,
    profileId: pid,
    database: d.name,
    physicalTable: logicalTable.value,
  }));
}

async function handleRunLogicalShardQuery() {
  if (!shardSql.value.trim() || shards.value.length === 0) {
    emit('notify', '请配置至少 1 个逻辑分片目标并输入查询 SQL', true);
    return;
  }
  shardRunning.value = true;
  try {
    const res = await logicalShardQueryStudio({
      logicalTable: logicalTable.value.trim() || 'logical_table',
      sql: shardSql.value,
      shards: shards.value,
      maxRowsPerShard: maxRowsPerShard.value,
      maxTotalRows: maxTotalRows.value,
    });
    shardResult.value = res;
    emit('notify', res.summary);
  } catch (err) {
    emit('notify', `逻辑分片广播查询失败：${String(err)}`, true);
  } finally {
    shardRunning.value = false;
  }
}

function openShardRowsInResultGrid() {
  const res = shardResult.value;
  if (!res || res.columns.length === 0) return;
  const objs = res.rows.map((arr) => {
    const rec: Record<string, unknown> = {};
    res.columns.forEach((col, i) => {
      rec[col] = arr[i] ?? null;
    });
    return rec;
  });
  emit('open-virtual-result-tab', {
    title: `分片聚合 · ${logicalTable.value}`,
    columns: res.columns,
    rows: objs,
    format: 'SHARD',
  });
}

// ==================== Tab 3: Transactional SQL Unit Test Runner & SARIF 2.1.0 Exporter ====================
const testProfileId = ref('');
const testDatabase = ref('');
const suiteName = ref('核心账务与订单约束回归测试集');
const junitOutputPath = ref('');
const unitCases = ref<StudioSqlUnitTestCaseDto[]>([
  {
    name: '订单金额非负断言',
    setupSql: '',
    actSql: 'SELECT 1',
    assertionMode: 'EXPECTED_SCALAR',
    expectedValue: '1',
  },
  {
    name: '连接连通性与语法零报错校验',
    setupSql: '',
    actSql: 'SELECT CURRENT_TIMESTAMP',
    assertionMode: 'NOT_EMPTY',
    expectedValue: '',
  },
]);
const runningSuite = ref(false);
const suiteResult = ref<StudioSqlUnitTestSuiteResultDto | null>(null);

const sarifSqlInput = ref('');
const sarifDialect = ref('mysql');
const sarifSourceUri = ref('migrations/V2027__schema_check.sql');
const sarifOutputPath = ref('');
const runningSarif = ref(false);
const sarifResult = ref<StudioSarifExportResultDto | null>(null);

function addUnitTestCase() {
  unitCases.value.push({
    name: `测试用例 #${unitCases.value.length + 1}`,
    setupSql: '',
    actSql: 'SELECT 1',
    assertionMode: 'NO_ERROR',
    expectedValue: '',
  });
}

async function handleRunUnitTestSuite() {
  if (!testProfileId.value || unitCases.value.length === 0) {
    emit('notify', '请选择测试目标数据源并至少保留 1 条断言用例', true);
    return;
  }
  runningSuite.value = true;
  try {
    const res = await runSqlUnitTestSuite({
      profileId: testProfileId.value,
      database: testDatabase.value || null,
      suiteName: suiteName.value.trim() || 'SQL 单元测试集',
      cases: unitCases.value,
      junitOutputPath: junitOutputPath.value.trim() || null,
    });
    suiteResult.value = res;
    emit('notify', res.summary, res.failed > 0);
  } catch (err) {
    emit('notify', `执行 SQL 单元测试失败：${String(err)}`, true);
  } finally {
    runningSuite.value = false;
  }
}

async function handleExportSarif() {
  if (!sarifSqlInput.value.trim()) {
    emit('notify', '请输入待扫描的 SQL 脚本内容', true);
    return;
  }
  runningSarif.value = true;
  try {
    const res = await exportSqlLintSarif({
      sql: sarifSqlInput.value,
      dialect: sarifDialect.value,
      sourceUri: sarifSourceUri.value.trim() || 'query.sql',
      outputPath: sarifOutputPath.value.trim() || null,
    });
    sarifResult.value = res;
    emit('notify', res.summary);
  } catch (err) {
    emit('notify', `导出 SARIF 报告失败：${String(err)}`, true);
  } finally {
    runningSarif.value = false;
  }
}

function downloadTextArtifact(content: string, filename: string, mime: string) {
  if (!content) return;
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
  emit('notify', `已导出 ${filename}`);
}

watch(
  () => [props.visible, props.initialTab, props.initialProfileId, props.initialDbName] as const,
  ([vis]) => {
    if (!vis) return;
    activeTab.value = props.initialTab ?? 'sync';
    const pid = props.initialProfileId || props.connections[0]?.id || '';
    sourceProfileId.value = pid;
    targetProfileId.value = props.connections[1]?.id || pid;
    testProfileId.value = pid;
    const db = props.initialDbName || (props.databasesByProfile[pid] ?? [])[0]?.name || '';
    sourceDb.value = db;
    targetDb.value = (props.databasesByProfile[targetProfileId.value] ?? [])[0]?.name || db;
    testDatabase.value = db;
    sourceTable.value = props.initialTableName || '';
    targetTable.value = props.initialTableName || '';
    sarifSqlInput.value = props.initialSql?.trim() || 'SELECT * FROM orders;\nDELETE FROM temp_logs;';
    if (shards.value.length === 0 && pid) {
      shards.value = [
        { shardId: 'shard_00', profileId: pid, database: db, physicalTable: props.initialTableName || 'orders_0' },
      ];
    }
  },
  { immediate: true },
);
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop"
    role="dialog"
    aria-modal="true"
    :aria-label="t('dataSyncReconcilerTitle')"
    @click.self="emit('close')"
  >
    <div class="modal-card dsr-card">
      <div class="modal-header">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <strong>{{ t('dataSyncReconcilerTitle') }}</strong>
          <span class="pill pill-accent">跨库同步 · 逻辑分片直查 · 事务单元测试 &amp; SARIF 2.1.0</span>
        </div>
        <button type="button" class="icon-btn" aria-label="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="modal-body dsr-body">
        <div class="dsr-tabs">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'sync' }"
            @click="activeTab = 'sync'"
          >
            跨库表数据比对与脱敏同步
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'shard' }"
            @click="activeTab = 'shard'"
          >
            多库逻辑分片广播查询
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'unittest' }"
            @click="activeTab = 'unittest'"
          >
            事务沙盒单元测试 &amp; SARIF 报告
          </button>
        </div>

        <!-- TAB 1: Cross-DB Table Data Sync -->
        <div v-if="activeTab === 'sync'" class="dsr-pane">
          <div class="dsr-endpoints-grid">
            <div class="dsr-endpoint-box">
              <div class="dsr-box-title">源端基准表 (Source)</div>
              <select v-model="sourceProfileId" class="field">
                <option v-for="c in connections" :key="`sp-${c.id}`" :value="c.id">{{ c.name }}</option>
              </select>
              <select v-model="sourceDb" class="field">
                <option v-for="d in sourceDbs" :key="`sd-${d.name}`" :value="d.name">{{ d.name }}</option>
              </select>
              <input v-model="sourceTable" list="dsr-src-tables" class="field" placeholder="源表名，如 users" />
              <datalist id="dsr-src-tables">
                <option v-for="tb in sourceTables" :key="tb.name" :value="tb.name" />
              </datalist>
            </div>

            <div class="dsr-endpoint-box">
              <div class="dsr-box-title">目标端待同步表 (Target)</div>
              <select v-model="targetProfileId" class="field">
                <option v-for="c in connections" :key="`tp-${c.id}`" :value="c.id">{{ c.name }} ({{ c.env }})</option>
              </select>
              <select v-model="targetDb" class="field">
                <option v-for="d in targetDbs" :key="`td-${d.name}`" :value="d.name">{{ d.name }}</option>
              </select>
              <input v-model="targetTable" list="dsr-tgt-tables" class="field" placeholder="目标表名，如 users" />
              <datalist id="dsr-tgt-tables">
                <option v-for="tb in targetTables" :key="tb.name" :value="tb.name" />
              </datalist>
            </div>
          </div>

          <div class="dsr-sync-opts">
            <label style="font-size: 11.5px">
              比对主键列:
              <input v-model="keyColumnsText" class="field" style="width: 150px; display: inline-block; margin-left: 4px" placeholder="id" />
            </label>
            <label class="schema-check-row"><input v-model="includeInserts" type="checkbox" /><span>新增缺失行 (INSERT)</span></label>
            <label class="schema-check-row"><input v-model="includeUpdates" type="checkbox" /><span>更新差异行 (UPDATE)</span></label>
            <label class="schema-check-row"><input v-model="includeDeletes" type="checkbox" /><span>清理多余行 (DELETE)</span></label>
            <button type="button" class="btn btn-sm" @click="addMaskMappingRow">+ 添加字段脱敏规则</button>
            <div style="margin-left: auto; display: flex; gap: 6px">
              <button type="button" class="btn btn-sm" :disabled="syncRunning" @click="runCrossDbSync('preview')">
                {{ syncRunning ? '比对中...' : '预览差异与同步 SQL' }}
              </button>
              <button type="button" class="btn btn-sm btn-primary" :disabled="syncRunning" @click="runCrossDbSync('apply')">
                执行增量同步
              </button>
            </div>
          </div>

          <div v-if="columnMappings.length > 0" class="dsr-mappings">
            <div v-for="(m, idx) in columnMappings" :key="`cm-${idx}`" class="dsr-map-row">
              <input v-model="m.sourceColumn" class="field" placeholder="源列名" />
              <span>→</span>
              <input v-model="m.targetColumn" class="field" placeholder="目标列名" />
              <select v-model="m.maskTransform" class="field">
                <option value="none">原值直传</option>
                <option value="phone">手机号中间脱敏</option>
                <option value="email">邮箱前缀脱敏</option>
                <option value="id_card">证件号脱敏</option>
                <option value="hash">不可逆哈希摘要</option>
              </select>
              <button type="button" class="btn btn-sm" @click="columnMappings.splice(idx, 1)">移除</button>
            </div>
          </div>

          <div v-if="syncResult" class="dsr-result-box">
            <div class="dsr-kpis">
              <span class="pill pill-neutral">源行数: {{ syncResult.sourceCount }} · 目标行数: {{ syncResult.targetCount }}</span>
              <span class="pill pill-dev">待新增: +{{ syncResult.toInsert }}</span>
              <span class="pill pill-test">待更新: Δ{{ syncResult.toUpdate }}</span>
              <span class="pill pill-prod">待删除: -{{ syncResult.toDelete }}</span>
              <span class="pill pill-neutral">一致: {{ syncResult.unchanged }}</span>
              <span v-if="syncResult.mode === 'apply'" class="pill pill-accent">已写入 {{ syncResult.appliedRows }} 行</span>
              <button
                v-if="syncResult.previewSql"
                type="button"
                class="btn btn-sm"
                style="margin-left: auto"
                @click="emit('send-sql-to-editor', { sql: syncResult.previewSql, profileId: targetProfileId, dbName: targetDb })"
              >
                推送同步 SQL 至编辑器
              </button>
            </div>
            <pre v-if="syncResult.previewSql" class="dsr-code">{{ syncResult.previewSql }}</pre>
          </div>
        </div>

        <!-- TAB 2: Logical Shard Broadcast Query -->
        <div v-else-if="activeTab === 'shard'" class="dsr-pane">
          <div class="dsr-sync-opts">
            <label style="font-size: 11.5px">
              逻辑表名:
              <input v-model="logicalTable" class="field" style="width: 150px; display: inline-block; margin-left: 4px" />
            </label>
            <button type="button" class="btn btn-sm" @click="addShardTarget">+ 添加分片节点</button>
            <button type="button" class="btn btn-sm" @click="autoPopulateShardsFromDbs">按当前实例库列表自动生成分片</button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              style="margin-left: auto"
              :disabled="shardRunning"
              @click="handleRunLogicalShardQuery"
            >
              {{ shardRunning ? '并发广播查询中...' : `广播执行 (${shards.length} 个分片)` }}
            </button>
          </div>

          <div class="dsr-shard-list">
            <div v-for="(sh, idx) in shards" :key="`sh-${idx}`" class="dsr-shard-row">
              <input v-model="sh.shardId" class="field" style="width: 110px" placeholder="分片 ID" />
              <select v-model="sh.profileId" class="field" style="width: 180px">
                <option v-for="c in connections" :key="`sc-${c.id}`" :value="c.id">{{ c.name }}</option>
              </select>
              <input v-model="sh.database" class="field" style="width: 150px" placeholder="物理库名" />
              <input v-model="sh.physicalTable" class="field" style="flex: 1" placeholder="物理分表名 (如 orders_00)" />
              <button type="button" class="btn btn-sm" @click="shards.splice(idx, 1)">移除</button>
            </div>
          </div>

          <textarea
            v-model="shardSql"
            class="field dsr-textarea"
            rows="3"
            placeholder="输入基于逻辑表名的查询 SQL，执行时自动改写为各物理分表并发汇聚结果..."
          />

          <div v-if="shardResult" class="dsr-result-box">
            <div class="dsr-kpis">
              <span class="pill pill-accent">汇总返回: {{ shardResult.totalRows }} 行 · {{ shardResult.durationMs }} ms</span>
              <span
                v-for="st in shardResult.shardStats"
                :key="st.shardId"
                class="pill"
                :class="st.error ? 'pill-prod' : 'pill-dev'"
                :title="st.error || `${st.database} (${st.durationMs} ms)`"
              >
                {{ st.shardId }}: {{ st.error ? '失败' : `${st.rowCount} 行` }}
              </span>
              <button
                v-if="shardResult.columns.length > 0"
                type="button"
                class="btn btn-sm btn-primary"
                style="margin-left: auto"
                @click="openShardRowsInResultGrid"
              >
                在结果集网格打开完整数据
              </button>
            </div>
          </div>
        </div>

        <!-- TAB 3: SQL Unit Test Runner & SARIF 2.1.0 CI Exporter -->
        <div v-else class="dsr-pane">
          <div class="dsr-sync-opts">
            <select v-model="testProfileId" class="field" style="width: 185px">
              <option v-for="c in connections" :key="`up-${c.id}`" :value="c.id">{{ c.name }}</option>
            </select>
            <input v-model="testDatabase" class="field" style="width: 140px" placeholder="数据库名" />
            <input v-model="suiteName" class="field" style="flex: 1" placeholder="测试套件名称" />
            <button type="button" class="btn btn-sm" @click="addUnitTestCase">+ 新增断言用例</button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="runningSuite"
              @click="handleRunUnitTestSuite"
            >
              {{ runningSuite ? '沙盒执行中...' : '运行事务回滚单元测试' }}
            </button>
          </div>

          <div class="dsr-shard-list">
            <div v-for="(tc, idx) in unitCases" :key="`tc-${idx}`" class="dsr-testcase-card">
              <div style="display: flex; gap: 6px; align-items: center">
                <input v-model="tc.name" class="field" style="width: 190px" placeholder="用例名" />
                <select v-model="tc.assertionMode" class="field" style="width: 170px">
                  <option value="EXPECTED_SCALAR">标量值等于</option>
                  <option value="EXPECTED_ROW_COUNT">返回行数等于</option>
                  <option value="NOT_EMPTY">结果非空 (&gt;=1 行)</option>
                  <option value="ZERO_ROWS">零违规行 (=0 行)</option>
                  <option value="NO_ERROR">执行无报错</option>
                </select>
                <input
                  v-if="tc.assertionMode === 'EXPECTED_SCALAR' || tc.assertionMode === 'EXPECTED_ROW_COUNT'"
                  v-model="tc.expectedValue"
                  class="field"
                  style="width: 120px"
                  placeholder="期望值"
                />
                <input v-model="tc.setupSql" class="field" style="flex: 1" placeholder="可选前置构造 SQL (自动回滚)" />
                <button type="button" class="btn btn-sm" @click="unitCases.splice(idx, 1)">删除</button>
              </div>
              <input v-model="tc.actSql" class="field" style="font-family: var(--font-mono)" placeholder="待测查询或断言 SQL..." />
            </div>
          </div>

          <div v-if="suiteResult" class="dsr-result-box">
            <div class="dsr-kpis">
              <span class="pill pill-dev">通过: {{ suiteResult.passed }} / {{ suiteResult.total }}</span>
              <span v-if="suiteResult.failed > 0" class="pill pill-prod">失败: {{ suiteResult.failed }}</span>
              <span class="pill pill-accent">
                {{ suiteResult.rolledBackCleanly ? '事务沙盒已无损回滚' : '非事务引擎' }} · {{ suiteResult.durationMs }} ms
              </span>
              <button
                v-if="suiteResult.junitXml"
                type="button"
                class="btn btn-sm"
                style="margin-left: auto"
                @click="downloadTextArtifact(suiteResult.junitXml, 'sql-unit-test-junit.xml', 'application/xml')"
              >
                导出 JUnit XML 报告
              </button>
            </div>
            <div v-for="out in suiteResult.outcomes" :key="out.name" class="dsr-outcome-row">
              <span class="pill" :class="out.passed ? 'pill-dev' : 'pill-prod'">{{ out.passed ? 'PASS' : 'FAIL' }}</span>
              <strong>{{ out.name }}</strong>
              <span style="color: var(--text-secondary)">{{ out.message || out.actualSummary }}</span>
              <span style="margin-left: auto; font-family: var(--font-mono)">{{ out.durationMs }} ms</span>
            </div>
          </div>

          <!-- SARIF 2.1.0 Static Audit Exporter -->
          <div class="dsr-sarif-box">
            <div class="dsr-sync-opts">
              <strong>SQL 静态审查 SARIF 2.1.0 标准报告导出（对接持续集成流水线）</strong>
              <select v-model="sarifDialect" class="field" style="width: 120px; margin-left: auto">
                <option value="mysql">MySQL</option>
                <option value="postgres">PostgreSQL</option>
                <option value="oracle">Oracle</option>
                <option value="mssql">SQL Server</option>
                <option value="sqlite">SQLite</option>
              </select>
              <input v-model="sarifSourceUri" class="field" style="width: 210px" placeholder="脚本相对路径" />
              <button type="button" class="btn btn-sm btn-primary" :disabled="runningSarif" @click="handleExportSarif">
                {{ runningSarif ? '分析中...' : '生成 SARIF 2.1.0' }}
              </button>
            </div>
            <textarea v-model="sarifSqlInput" class="field dsr-textarea" rows="3" />
            <div v-if="sarifResult" class="dsr-kpis" style="margin-top: 6px">
              <span class="pill pill-neutral">规则命中: {{ sarifResult.issueCount }}</span>
              <span class="pill pill-prod">高危错误: {{ sarifResult.errorCount }}</span>
              <span class="pill pill-test">规范警告: {{ sarifResult.warningCount }}</span>
              <button
                type="button"
                class="btn btn-sm"
                style="margin-left: auto"
                @click="downloadTextArtifact(sarifResult.sarifJson, 'pacer-sql-audit.sarif.json', 'application/sarif+json')"
              >
                下载 .sarif.json 报告
              </button>
            </div>
          </div>
        </div>
      </div>

      <div class="modal-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.dsr-card {
  width: min(980px, 95vw);
  max-height: 90vh;
  display: flex;
  flex-direction: column;
}
.dsr-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  overflow-y: auto;
}
.dsr-tabs {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.dsr-pane {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.dsr-endpoints-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.dsr-endpoint-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-surface);
}
.dsr-box-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}
.dsr-sync-opts {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.dsr-mappings,
.dsr-shard-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
  max-height: 155px;
  overflow-y: auto;
}
.dsr-map-row,
.dsr-shard-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.dsr-testcase-card {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 6px 8px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-surface);
}
.dsr-textarea {
  font-family: var(--font-mono);
  font-size: 12px;
  resize: vertical;
}
.dsr-result-box,
.dsr-sarif-box {
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.dsr-kpis {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.dsr-code {
  margin: 0;
  max-height: 140px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
}
.dsr-outcome-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}
</style>
