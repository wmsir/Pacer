<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  listDatabases,
  mppLakeStreamInspect,
  type ConnectionProfile,
  type DatabaseMeta,
  type MppLakeStreamResultDto,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';
import { buildNotebookSvgChart } from '../utils/sqlNotebookTools';

export type MppLakeStreamTab = 'mpp' | 'cloud' | 'es' | 'stream';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialTab?: MppLakeStreamTab;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'open-sql-in-console', payload: { sql: string; profileId: string; dbName: string }): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
}>();

const activeTab = ref<MppLakeStreamTab>('mpp');
const localDbs = ref<Record<string, DatabaseMeta[]>>({});

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

function dbsForProfile(pid: string): DatabaseMeta[] {
  if (!pid) return [];
  if (props.databasesByProfile?.[pid]?.length) return props.databasesByProfile[pid];
  return localDbs.value[pid] ?? [];
}

async function ensureDbs(pid: string) {
  if (!pid || dbsForProfile(pid).length > 0) return;
  try {
    const dbs = await listDatabases(pid);
    localDbs.value = { ...localDbs.value, [pid]: dbs };
  } catch {
    // Non-fatal
  }
}

// ==================== Tab 1: Doris / StarRocks MPP Ops ====================
const mppProfileId = ref('');
const mppDbName = ref('');
const mppVendor = ref<'auto' | 'doris' | 'starrocks'>('auto');
const mppSubView = ref<'nodes' | 'jobs' | 'rows'>('nodes');
const mppLoading = ref(false);
const mppError = ref('');
const mppResult = ref<MppLakeStreamResultDto | null>(null);

// ==================== Tab 2: Cloud Warehouse REST SQL ====================
const cloudVendor = ref<'snowflake' | 'databricks' | 'bigquery' | 'trino'>('snowflake');
const cloudEndpoint = ref('https://<account>.snowflakecomputing.com/api/v2/statements');
const cloudAuthHeader = ref('');
const cloudSql = ref('SELECT CURRENT_TIMESTAMP() AS ts, CURRENT_WAREHOUSE() AS wh;');
const cloudLimit = ref(200);
const cloudLoading = ref(false);
const cloudError = ref('');
const cloudResult = ref<MppLakeStreamResultDto | null>(null);

const CLOUD_PRESETS: Record<
  'snowflake' | 'databricks' | 'bigquery' | 'trino',
  { label: string; endpoint: string; sql: string }
> = {
  snowflake: {
    label: 'Snowflake SQL API',
    endpoint: 'https://<account>.snowflakecomputing.com/api/v2/statements',
    sql: 'SELECT CURRENT_TIMESTAMP() AS ts, CURRENT_WAREHOUSE() AS wh;',
  },
  databricks: {
    label: 'Databricks SQL Warehouse',
    endpoint: 'https://<workspace>.cloud.databricks.com/api/2.0/sql/statements',
    sql: 'SHOW CATALOGS;',
  },
  bigquery: {
    label: 'Google BigQuery REST',
    endpoint: 'https://bigquery.googleapis.com/bigquery/v2/projects/<project>/queries',
    sql: 'SELECT CURRENT_DATE() AS today, 1 AS ok;',
  },
  trino: {
    label: 'Trino / Presto HTTP',
    endpoint: 'http://127.0.0.1:8080/v1/statement',
    sql: 'SHOW SCHEMAS FROM memory;',
  },
};

function applyCloudVendorPreset(vendor: 'snowflake' | 'databricks' | 'bigquery' | 'trino') {
  cloudVendor.value = vendor;
  cloudEndpoint.value = CLOUD_PRESETS[vendor].endpoint;
  cloudSql.value = CLOUD_PRESETS[vendor].sql;
}

// ==================== Tab 3: Elasticsearch Deep Inspector ====================
const esEndpoint = ref('http://127.0.0.1:9200');
const esAuthHeader = ref('');
const esIndexName = ref('logs-*');
const esQueryText = ref(
  JSON.stringify(
    {
      size: 20,
      query: { match_all: {} },
      aggs: {
        by_level: { terms: { field: 'level.keyword', size: 10 } },
      },
    },
    null,
    2,
  ),
);
const esSubView = ref<'rows' | 'shards' | 'ilm' | 'raw'>('rows');
const esLoading = ref(false);
const esError = ref('');
const esResult = ref<MppLakeStreamResultDto | null>(null);

function applyEsPreset(kind: 'sql' | 'dsl_agg' | 'match_all') {
  if (kind === 'sql') {
    esQueryText.value = `SELECT level, COUNT(*) AS doc_cnt FROM "${esIndexName.value || 'logs-*'}" GROUP BY level LIMIT 50`;
  } else if (kind === 'dsl_agg') {
    esQueryText.value = JSON.stringify(
      {
        size: 0,
        aggs: {
          status_buckets: { terms: { field: 'status', size: 10 } },
        },
      },
      null,
      2,
    );
  } else {
    esQueryText.value = JSON.stringify({ size: 20, query: { match_all: {} } }, null, 2);
  }
}

function insertMappingFieldToEsQuery(fieldName: string) {
  const cur = esQueryText.value;
  esQueryText.value = cur.endsWith('\n') || !cur ? `${cur}${fieldName}` : `${cur} ${fieldName}`;
  emit('notify', `已插入映射字段：${fieldName}`);
}

// ==================== Tab 4: Kafka Topic Sampler & TimeSeries Downsample ====================
const streamSubMode = ref<'kafka' | 'timeseries'>('kafka');
const kafkaEndpoint = ref('http://127.0.0.1:8082');
const kafkaAuthHeader = ref('');
const kafkaTopic = ref('orders.events');
const kafkaLimit = ref(50);

const tsVendor = ref<'tdengine' | 'influxdb'>('tdengine');
const tsProfileId = ref('');
const tsDbName = ref('');
const tsEndpoint = ref('http://127.0.0.1:6041/rest/sql');
const tsAuthHeader = ref('');
const tsBucketInterval = ref('5m');
const tsQuery = ref('SELECT _wstart AS ts, AVG(value) AS avg_val, MAX(value) AS max_val FROM metrics INTERVAL(5m);');
const streamLoading = ref(false);
const streamError = ref('');
const streamResult = ref<MppLakeStreamResultDto | null>(null);

function applyTsVendorPreset(v: 'tdengine' | 'influxdb') {
  tsVendor.value = v;
  if (v === 'tdengine') {
    tsEndpoint.value = 'http://127.0.0.1:6041/rest/sql';
    tsQuery.value = `SELECT _wstart AS ts, AVG(value) AS avg_val, MAX(value) AS max_val FROM metrics INTERVAL(${tsBucketInterval.value});`;
  } else {
    tsEndpoint.value = 'http://127.0.0.1:8086/api/v2/query';
    tsQuery.value = `from(bucket: "metrics") |> range(start: -1h) |> aggregateWindow(every: ${tsBucketInterval.value}, fn: mean)`;
  }
}

const tsChartSvg = computed(() => {
  if (streamSubMode.value !== 'timeseries' || !streamResult.value) return '';
  const cols = streamResult.value.columns;
  const rows = streamResult.value.rows;
  if (cols.length < 2 || rows.length === 0) return '';
  return buildNotebookSvgChart(cols, rows, {
    type: 'line',
    labelColumn: cols[0],
    valueColumn: cols[1],
    title: `${tsVendor.value.toUpperCase()} 降采样曲线 (${tsBucketInterval.value})`,
  }).svg;
});

function columnsOfObjects(list: Record<string, unknown>[]): string[] {
  const set = new Set<string>();
  for (const r of list.slice(0, 50)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
}

// ==================== IPC Runners ====================
async function runMppInspect() {
  if (!mppProfileId.value) {
    mppError.value = '请先选择 Apache Doris / StarRocks 数据源连接';
    return;
  }
  mppLoading.value = true;
  mppError.value = '';
  try {
    mppResult.value = await mppLakeStreamInspect({
      mode: 'doris_starrocks_ops',
      profileId: mppProfileId.value,
      dbName: mppDbName.value || null,
      engineVendor: mppVendor.value,
      limit: 200,
    });
  } catch (err) {
    mppError.value = `拉取 MPP 集群状态失败：${String(err)}`;
  } finally {
    mppLoading.value = false;
  }
}

async function runCloudWarehouseSql() {
  if (!cloudEndpoint.value.trim() || !cloudSql.value.trim()) {
    cloudError.value = '请填写云数仓 REST 端点与 SQL 语句';
    return;
  }
  cloudLoading.value = true;
  cloudError.value = '';
  try {
    cloudResult.value = await mppLakeStreamInspect({
      mode: 'cloud_warehouse_sql',
      endpointUrl: cloudEndpoint.value.trim(),
      authHeader: cloudAuthHeader.value.trim() || null,
      engineVendor: cloudVendor.value,
      sqlOrDsl: cloudSql.value.trim(),
      limit: Math.max(10, Math.min(5000, Math.floor(cloudLimit.value || 200))),
    });
  } catch (err) {
    cloudError.value = `云数仓 REST SQL 执行失败：${String(err)}`;
  } finally {
    cloudLoading.value = false;
  }
}

async function runEsInspect() {
  if (!esEndpoint.value.trim()) {
    esError.value = '请填写 Elasticsearch HTTP 端点地址';
    return;
  }
  esLoading.value = true;
  esError.value = '';
  try {
    esResult.value = await mppLakeStreamInspect({
      mode: 'elasticsearch_deep',
      endpointUrl: esEndpoint.value.trim(),
      authHeader: esAuthHeader.value.trim() || null,
      engineVendor: 'elasticsearch',
      indexOrTopic: esIndexName.value.trim() || '*',
      sqlOrDsl: esQueryText.value.trim() || null,
      limit: 200,
    });
  } catch (err) {
    esError.value = `Elasticsearch 探测执行失败：${String(err)}`;
  } finally {
    esLoading.value = false;
  }
}

async function runStreamInspect() {
  streamLoading.value = true;
  streamError.value = '';
  try {
    if (streamSubMode.value === 'kafka') {
      if (!kafkaEndpoint.value.trim() || !kafkaTopic.value.trim()) {
        streamError.value = '请填写 Kafka REST / Broker 端点与 Topic 名称';
        return;
      }
      streamResult.value = await mppLakeStreamInspect({
        mode: 'kafka_topic_browse',
        endpointUrl: kafkaEndpoint.value.trim(),
        authHeader: kafkaAuthHeader.value.trim() || null,
        engineVendor: 'kafka',
        indexOrTopic: kafkaTopic.value.trim(),
        limit: Math.max(1, Math.min(500, Math.floor(kafkaLimit.value || 50))),
      });
    } else {
      streamResult.value = await mppLakeStreamInspect({
        mode: 'timeseries_downsample',
        profileId: tsProfileId.value || null,
        dbName: tsDbName.value || null,
        endpointUrl: tsEndpoint.value.trim() || null,
        authHeader: tsAuthHeader.value.trim() || null,
        engineVendor: tsVendor.value,
        sqlOrDsl: tsQuery.value.trim(),
        bucketInterval: tsBucketInterval.value,
        limit: 500,
      });
    }
  } catch (err) {
    streamError.value = `流式 / 时序引擎查询失败：${String(err)}`;
  } finally {
    streamLoading.value = false;
  }
}

function openResultInMainGrid(title: string, res: MppLakeStreamResultDto | null) {
  if (!res || res.columns.length === 0) return;
  emit('open-virtual-result-tab', {
    title,
    columns: res.columns,
    rows: res.rows,
    format: res.vendor || res.mode,
  });
}

function onMppProfileChanged() {
  void ensureDbs(mppProfileId.value);
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    const defPid = props.initialProfileId || sqlConnections.value[0]?.id || '';
    if (!mppProfileId.value) mppProfileId.value = defPid;
    if (!mppDbName.value) mppDbName.value = props.initialDbName || '';
    if (!tsProfileId.value) tsProfileId.value = defPid;
    if (!tsDbName.value) tsDbName.value = props.initialDbName || '';
    if (mppProfileId.value) void ensureDbs(mppProfileId.value);
  },
  { immediate: true },
);
</script>

<template>
  <div
    v-if="visible"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop mls-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div
      :class="docked ? 'studio-docked-card mls-modal' : 'modal-card mls-modal'"
      :role="docked ? 'region' : 'dialog'"
      :aria-modal="docked ? undefined : 'true'"
      aria-label="多引擎数仓与流式时序工作台"
    >
      <!-- Header -->
      <div class="modal-header mls-header">
        <div class="mls-head-left">
          <strong>数仓 · 检索 · 流式与时序工作台</strong>
          <div class="seg-group">
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'mpp' }"
              @click="activeTab = 'mpp'"
            >
              Doris / StarRocks
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'cloud' }"
              @click="activeTab = 'cloud'"
            >
              云数仓 REST SQL
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'es' }"
              @click="activeTab = 'es'"
            >
              Elasticsearch 深度检索
            </button>
            <button
              type="button"
              class="seg-btn"
              :class="{ active: activeTab === 'stream' }"
              @click="activeTab = 'stream'"
            >
              Kafka &amp; 时序降采样
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">×</button>
      </div>

      <div class="mls-body">
        <!-- ==================== TAB 1: Doris / StarRocks ==================== -->
        <div v-if="activeTab === 'mpp'" class="mls-stack">
          <div class="mls-card">
            <div class="mls-row">
              <select v-model="mppProfileId" class="field mls-sm" @change="onMppProfileChanged">
                <option value="">选择 Doris / StarRocks 连接...</option>
                <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                  {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
                </option>
              </select>
              <select v-model="mppDbName" class="field mls-sm" style="max-width: 170px">
                <option value="">默认库</option>
                <option v-for="d in dbsForProfile(mppProfileId)" :key="d.name" :value="d.name">
                  {{ d.name }}
                </option>
              </select>
              <select v-model="mppVendor" class="field mls-sm" style="width: 135px">
                <option value="auto">自动识别引擎</option>
                <option value="doris">Apache Doris</option>
                <option value="starrocks">StarRocks</option>
              </select>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="mppLoading"
                @click="runMppInspect"
              >
                {{ mppLoading ? '采集中...' : '探测 FE/BE · Routine Load · 物化视图' }}
              </button>
            </div>
            <div v-if="mppError" class="status-banner-error" style="margin-top: 8px">{{ mppError }}</div>
            <div v-if="mppResult" class="mls-summary-bar">
              <span>{{ mppResult.summary }}</span>
              <span class="mono">{{ mppResult.durationMs }} ms</span>
            </div>
          </div>

          <div v-if="mppResult" class="mls-card mls-grow">
            <div class="mls-row" style="justify-content: space-between; margin-bottom: 8px">
              <div class="mls-row">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: mppSubView === 'nodes' }"
                  @click="mppSubView = 'nodes'"
                >
                  FE / BE 节点 ({{ mppResult.shardsOrNodes.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: mppSubView === 'jobs' }"
                  @click="mppSubView = 'jobs'"
                >
                  Routine Load &amp; 物化视图 ({{ mppResult.jobsOrPolicies.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: mppSubView === 'rows' }"
                  @click="mppSubView = 'rows'"
                >
                  汇总明细 ({{ mppResult.rows.length }})
                </button>
              </div>
              <button
                v-if="mppResult.columns.length > 0"
                type="button"
                class="btn btn-sm"
                @click="openResultInMainGrid('MPP 集群明细', mppResult)"
              >
                在结果网格打开
              </button>
            </div>

            <div class="mls-table-scroll">
              <template v-if="mppSubView === 'nodes'">
                <table v-if="mppResult.shardsOrNodes.length > 0" class="designer-table">
                  <thead>
                    <tr>
                      <th v-for="c in columnsOfObjects(mppResult.shardsOrNodes)" :key="`mn-${c}`">{{ c }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in mppResult.shardsOrNodes" :key="`mnr-${idx}`">
                      <td v-for="c in columnsOfObjects(mppResult.shardsOrNodes)" :key="`mnc-${idx}-${c}`" class="mono">
                        {{ r[c] ?? '' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无 FE / BE 节点记录</div>
              </template>

              <template v-else-if="mppSubView === 'jobs'">
                <table v-if="mppResult.jobsOrPolicies.length > 0" class="designer-table">
                  <thead>
                    <tr>
                      <th v-for="c in columnsOfObjects(mppResult.jobsOrPolicies)" :key="`mj-${c}`">{{ c }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in mppResult.jobsOrPolicies" :key="`mjr-${idx}`">
                      <td v-for="c in columnsOfObjects(mppResult.jobsOrPolicies)" :key="`mjc-${idx}-${c}`" class="mono">
                        {{ r[c] ?? '' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无 Routine Load 作业或物化视图记录</div>
              </template>

              <template v-else>
                <table v-if="mppResult.columns.length > 0" class="designer-table">
                  <thead>
                    <tr><th v-for="c in mppResult.columns" :key="`mr-${c}`">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in mppResult.rows" :key="`mrr-${idx}`">
                      <td v-for="c in mppResult.columns" :key="`mrc-${idx}-${c}`" class="mono">
                        {{ r[c] ?? '' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无汇总明细</div>
              </template>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 2: Cloud Warehouse REST SQL ==================== -->
        <div v-else-if="activeTab === 'cloud'" class="mls-stack">
          <div class="mls-card">
            <div class="mls-row" style="margin-bottom: 8px">
              <button
                v-for="(meta, key) in CLOUD_PRESETS"
                :key="key"
                type="button"
                class="commercial-chip"
                :class="{ active: cloudVendor === key }"
                @click="applyCloudVendorPreset(key)"
              >
                {{ meta.label }}
              </button>
            </div>
            <div class="mls-grid-2">
              <div class="form-field">
                <label>云数仓 REST SQL 端点</label>
                <input v-model="cloudEndpoint" class="field mls-sm mono" />
              </div>
              <div class="form-field">
                <label>认证头 (Authorization / Bearer Token / X-Trino-User)</label>
                <input
                  v-model="cloudAuthHeader"
                  type="password"
                  class="field mls-sm mono"
                  placeholder="Bearer eyJ... 或 Basic ..."
                />
              </div>
            </div>
            <div class="form-field" style="margin-top: 8px">
              <label>云数仓 SQL 查询语句</label>
              <textarea v-model="cloudSql" class="field mono" rows="4" />
            </div>
            <div class="mls-row" style="justify-content: space-between; margin-top: 8px">
              <div class="mls-row">
                <span class="mls-muted">返回行数上限</span>
                <input v-model.number="cloudLimit" type="number" class="field mls-sm" style="width: 84px" />
              </div>
              <div class="mls-row">
                <button
                  v-if="cloudResult && cloudResult.columns.length > 0"
                  type="button"
                  class="btn btn-sm"
                  @click="openResultInMainGrid(`Cloud · ${cloudVendor}`, cloudResult)"
                >
                  在新结果页打开
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="cloudLoading"
                  @click="runCloudWarehouseSql"
                >
                  {{ cloudLoading ? '执行中...' : '▶ 执行云数仓 SQL' }}
                </button>
              </div>
            </div>
            <div v-if="cloudError" class="status-banner-error" style="margin-top: 8px">{{ cloudError }}</div>
          </div>

          <div v-if="cloudResult" class="mls-card mls-grow">
            <div class="mls-summary-bar" style="margin-top: 0; margin-bottom: 8px">
              <span>{{ cloudResult.summary }}</span>
              <span class="mono">{{ cloudResult.rows.length }} 行 · {{ cloudResult.durationMs }} ms</span>
            </div>
            <div class="mls-table-scroll">
              <table v-if="cloudResult.columns.length > 0" class="designer-table">
                <thead>
                  <tr><th v-for="c in cloudResult.columns" :key="`cl-${c}`">{{ c }}</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(r, idx) in cloudResult.rows" :key="`clr-${idx}`">
                    <td v-for="c in cloudResult.columns" :key="`clc-${idx}-${c}`" class="mono">
                      {{ r[c] === null || r[c] === undefined ? 'NULL' : String(r[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-else class="mls-empty">云数仓返回空结果集</div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 3: Elasticsearch Deep ==================== -->
        <div v-else-if="activeTab === 'es'" class="mls-stack">
          <div class="mls-card">
            <div class="mls-grid-3">
              <div class="form-field">
                <label>Elasticsearch 端点 URL</label>
                <input v-model="esEndpoint" class="field mls-sm mono" placeholder="http://127.0.0.1:9200" />
              </div>
              <div class="form-field">
                <label>索引模式 / 别名</label>
                <input v-model="esIndexName" class="field mls-sm mono" placeholder="logs-* 或 orders" />
              </div>
              <div class="form-field">
                <label>认证头 (可选)</label>
                <input
                  v-model="esAuthHeader"
                  type="password"
                  class="field mls-sm mono"
                  placeholder="ApiKey ... 或 Basic ..."
                />
              </div>
            </div>

            <div class="mls-row" style="margin-top: 8px; justify-content: space-between">
              <div class="mls-row">
                <span class="mls-muted">查询模板:</span>
                <button type="button" class="commercial-chip" @click="applyEsPreset('sql')">_sql 聚合查询</button>
                <button type="button" class="commercial-chip" @click="applyEsPreset('dsl_agg')">DSL 嵌套聚合</button>
                <button type="button" class="commercial-chip" @click="applyEsPreset('match_all')">match_all 采样</button>
              </div>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="esLoading"
                @click="runEsInspect"
              >
                {{ esLoading ? '检索中...' : '▶ 拉取 _mapping · 执行查询 · 分片/ILM 体检' }}
              </button>
            </div>

            <!-- _mapping field completion pills -->
            <div v-if="esResult && esResult.mappingFields.length > 0" class="mls-mapping-bar">
              <span class="mls-muted">_mapping 字段补全（点击插入）：</span>
              <button
                v-for="field in esResult.mappingFields.slice(0, 48)"
                :key="field"
                type="button"
                class="mls-field-chip mono"
                @click="insertMappingFieldToEsQuery(field)"
              >
                {{ field }}
              </button>
            </div>

            <textarea
              v-model="esQueryText"
              class="field mono"
              rows="4"
              style="margin-top: 8px; width: 100%"
              placeholder="输入 ES _sql 语句或 JSON DSL 查询体..."
            />
            <div v-if="esError" class="status-banner-error" style="margin-top: 8px">{{ esError }}</div>
          </div>

          <div v-if="esResult" class="mls-card mls-grow">
            <div class="mls-row" style="justify-content: space-between; margin-bottom: 8px">
              <div class="mls-row">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esSubView === 'rows' }"
                  @click="esSubView = 'rows'"
                >
                  扁平化查询 / 聚合结果 ({{ esResult.rows.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esSubView === 'shards' }"
                  @click="esSubView = 'shards'"
                >
                  分片健康 Shards ({{ esResult.shardsOrNodes.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esSubView === 'ilm' }"
                  @click="esSubView = 'ilm'"
                >
                  ILM 生命周期策略 ({{ esResult.jobsOrPolicies.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esSubView === 'raw' }"
                  @click="esSubView = 'raw'"
                >
                  原始 JSON
                </button>
              </div>
              <button
                v-if="esResult.columns.length > 0"
                type="button"
                class="btn btn-sm"
                @click="openResultInMainGrid(`ES · ${esIndexName}`, esResult)"
              >
                在结果网格打开
              </button>
            </div>

            <div class="mls-table-scroll">
              <pre v-if="esSubView === 'raw'" class="mls-pre mono">{{ esResult.rawJsonPreview || '(无原始响应)' }}</pre>
              <template v-else-if="esSubView === 'shards'">
                <table v-if="esResult.shardsOrNodes.length > 0" class="designer-table">
                  <thead>
                    <tr><th v-for="c in columnsOfObjects(esResult.shardsOrNodes)" :key="`esh-${c}`">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in esResult.shardsOrNodes" :key="`eshr-${idx}`">
                      <td v-for="c in columnsOfObjects(esResult.shardsOrNodes)" :key="`eshc-${idx}-${c}`" class="mono">
                        {{ r[c] ?? '' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无分片健康数据</div>
              </template>
              <template v-else-if="esSubView === 'ilm'">
                <table v-if="esResult.jobsOrPolicies.length > 0" class="designer-table">
                  <thead>
                    <tr><th v-for="c in columnsOfObjects(esResult.jobsOrPolicies)" :key="`eil-${c}`">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in esResult.jobsOrPolicies" :key="`eilr-${idx}`">
                      <td v-for="c in columnsOfObjects(esResult.jobsOrPolicies)" :key="`eilc-${idx}-${c}`" class="mono">
                        {{ r[c] ?? '' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无 ILM 生命周期策略</div>
              </template>
              <template v-else>
                <table v-if="esResult.columns.length > 0" class="designer-table">
                  <thead>
                    <tr><th v-for="c in esResult.columns" :key="`er-${c}`">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in esResult.rows" :key="`err-${idx}`">
                      <td v-for="c in esResult.columns" :key="`erc-${idx}-${c}`" class="mono">
                        {{ r[c] === null || r[c] === undefined ? '' : typeof r[c] === 'object' ? JSON.stringify(r[c]) : String(r[c]) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="mls-empty">暂无匹配文档或聚合桶</div>
              </template>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 4: Kafka & TimeSeries ==================== -->
        <div v-else class="mls-stack">
          <div class="mls-card">
            <div class="mls-row" style="justify-content: space-between; margin-bottom: 8px">
              <div class="mls-row">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: streamSubMode === 'kafka' }"
                  @click="streamSubMode = 'kafka'"
                >
                  Kafka Topic 消息采样器
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: streamSubMode === 'timeseries' }"
                  @click="streamSubMode = 'timeseries'"
                >
                  TDengine / InfluxDB 时序降采样
                </button>
              </div>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="streamLoading"
                @click="runStreamInspect"
              >
                {{ streamLoading ? '采集中...' : streamSubMode === 'kafka' ? '▶ 采样最新消息' : '▶ 执行时序降采样' }}
              </button>
            </div>

            <template v-if="streamSubMode === 'kafka'">
              <div class="mls-grid-3">
                <div class="form-field">
                  <label>Kafka REST Proxy / 代理端点</label>
                  <input v-model="kafkaEndpoint" class="field mls-sm mono" placeholder="http://127.0.0.1:8082" />
                </div>
                <div class="form-field">
                  <label>Topic 名称</label>
                  <input v-model="kafkaTopic" class="field mls-sm mono" placeholder="orders.events" />
                </div>
                <div class="form-field">
                  <label>采样条数 / 认证头</label>
                  <div class="mls-row">
                    <input v-model.number="kafkaLimit" type="number" class="field mls-sm" style="width: 72px" />
                    <input v-model="kafkaAuthHeader" type="password" class="field mls-sm mono" style="flex: 1" placeholder="可选认证头" />
                  </div>
                </div>
              </div>
            </template>

            <template v-else>
              <div class="mls-row" style="margin-bottom: 8px">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: tsVendor === 'tdengine' }"
                  @click="applyTsVendorPreset('tdengine')"
                >
                  TDengine
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: tsVendor === 'influxdb' }"
                  @click="applyTsVendorPreset('influxdb')"
                >
                  InfluxDB
                </button>
                <select v-model="tsBucketInterval" class="field mls-sm" style="width: 110px">
                  <option value="1m">粒度 1m</option>
                  <option value="5m">粒度 5m</option>
                  <option value="15m">粒度 15m</option>
                  <option value="1h">粒度 1h</option>
                  <option value="1d">粒度 1d</option>
                </select>
                <input v-model="tsEndpoint" class="field mls-sm mono" style="flex: 1" placeholder="时序 HTTP REST 端点" />
                <input v-model="tsAuthHeader" type="password" class="field mls-sm mono" style="width: 180px" placeholder="Token / Basic 认证" />
              </div>
              <textarea v-model="tsQuery" class="field mono" rows="3" style="width: 100%" />
            </template>

            <div v-if="streamError" class="status-banner-error" style="margin-top: 8px">{{ streamError }}</div>
          </div>

          <div v-if="streamResult" class="mls-card mls-grow">
            <div class="mls-row" style="justify-content: space-between; margin-bottom: 8px">
              <span class="mls-muted">{{ streamResult.summary }}（{{ streamResult.durationMs }} ms）</span>
              <button
                v-if="streamResult.columns.length > 0"
                type="button"
                class="btn btn-sm"
                @click="openResultInMainGrid(streamSubMode === 'kafka' ? `Kafka · ${kafkaTopic}` : `${tsVendor} 时序`, streamResult)"
              >
                在结果网格打开
              </button>
            </div>

            <div v-if="tsChartSvg" class="mls-chart-box" v-html="tsChartSvg" />

            <div class="mls-table-scroll">
              <table v-if="streamResult.columns.length > 0" class="designer-table">
                <thead>
                  <tr><th v-for="c in streamResult.columns" :key="`sr-${c}`">{{ c }}</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(r, idx) in streamResult.rows" :key="`srr-${idx}`">
                    <td v-for="c in streamResult.columns" :key="`src-${idx}-${c}`" class="mono">
                      {{ r[c] === null || r[c] === undefined ? '' : typeof r[c] === 'object' ? JSON.stringify(r[c]) : String(r[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-else class="mls-empty">暂无采样数据</div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mls-backdrop {
  z-index: 112;
}

.mls-modal {
  width: min(1240px, 96vw);
  height: min(860px, 92dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.mls-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 10px;
  flex-wrap: wrap;
}

.mls-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.mls-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
  background: var(--bg-editor);
}

.mls-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 100%;
}

.mls-card {
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--bg-island);
  padding: 10px 12px;
}

.mls-grow {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 260px;
}

.mls-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mls-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.mls-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.mls-sm {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
}

.mls-summary-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 8px;
  padding: 6px 10px;
  border-radius: 7px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
}

.mls-mapping-bar {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  margin-top: 8px;
  padding: 6px 8px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  max-height: 82px;
  overflow-y: auto;
}

.mls-field-chip {
  border: 1px solid var(--border-control);
  background: var(--bg-island);
  color: var(--text-primary);
  border-radius: 4px;
  padding: 1px 6px;
  font-size: 11px;
  cursor: pointer;
}

.mls-field-chip:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.mls-chart-box {
  margin-bottom: 10px;
  padding: 8px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.mls-table-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  max-height: 360px;
}

.mls-pre {
  margin: 0;
  padding: 10px;
  border-radius: 7px;
  background: var(--bg-editor);
  font-size: 11.5px;
  white-space: pre-wrap;
  word-break: break-word;
}

.mls-empty {
  padding: 24px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12px;
}

.mls-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 860px) {
  .mls-grid-2,
  .mls-grid-3 {
    grid-template-columns: 1fr;
  }
}
</style>
