<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  analyzeColumnLineageLocal,
  graphAndClickhouseOps,
  isNativeRuntime,
  listColumns,
  listDatabases,
  listTables,
  vectorSemanticExplore,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type GraphAndClickhouseResultDto,
  type GraphVisualEdgeDto,
  type GraphVisualNodeDto,
  type LocalColumnLineageResultDto,
  type TableMeta,
  type VectorPointProjectionDto,
  type VectorSemanticExploreResultDto,
} from '../api/ipc';
import {
  buildLineageDagFromEdges,
  buildVectorIndexDdl,
  computeForceGraphLayout,
  computePca2DProjection,
  computeVectorMetrics,
  parseSqlColumnLineageClient,
  parseVectorLiteral,
  type ClientColumnLineageEdge,
  type LineageDagEdge,
  type LineageDagNode,
  type LineageImpactSeverity,
  type VectorDistanceMetric,
  type VectorIndexType,
  type VectorVendorKind,
} from '../utils/vectorAndLineageTools';

export type VectorGraphTab = 'vector' | 'graph' | 'clickhouse' | 'lineage';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialSql?: string;
  initialTab?: VectorGraphTab;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'open-sql-in-console', payload: { sql: string; profileId?: string; dbName?: string }): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
}>();

const activeTab = ref<VectorGraphTab>('vector');
const localDbsByProfile = ref<Record<string, DatabaseMeta[]>>({});
const localTablesByKey = ref<Record<string, TableMeta[]>>({});
const localColsByKey = ref<Record<string, ColumnMeta[]>>({});

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return '';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? '';
}

function handleBackdropClick() {
  if (!props.docked) {
    emit('close');
  }
}

function closeStudio() {
  emit('close');
}

function selectStudioTab(tab: VectorGraphTab) {
  activeTab.value = tab;
}

function dbsForProfile(profileId: string): DatabaseMeta[] {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) {
    return props.databasesByProfile[profileId];
  }
  return localDbsByProfile.value[profileId] ?? [];
}

async function ensureDatabases(profileId: string) {
  if (!profileId || dbsForProfile(profileId).length > 0 || !isNativeRuntime()) return;
  try {
    const dbs = await listDatabases(profileId);
    localDbsByProfile.value = { ...localDbsByProfile.value, [profileId]: dbs };
  } catch {
    // Non-fatal metadata preload
  }
}

async function ensureTables(profileId: string, dbName: string) {
  if (!profileId || !dbName || !isNativeRuntime()) return;
  const key = `${profileId}::${dbName}`;
  if (localTablesByKey.value[key]?.length) return;
  try {
    const tables = await listTables(profileId, dbName);
    localTablesByKey.value = { ...localTablesByKey.value, [key]: tables };
  } catch {
    // Non-fatal metadata preload
  }
}

async function ensureColumns(profileId: string, dbName: string, tableName: string) {
  if (!profileId || !dbName || !tableName || !isNativeRuntime()) return;
  const key = `${profileId}::${dbName}::${tableName}`;
  if (localColsByKey.value[key]?.length) return;
  try {
    const cols = await listColumns(profileId, dbName, tableName);
    localColsByKey.value = { ...localColsByKey.value, [key]: cols };
  } catch {
    // Non-fatal metadata preload
  }
}

async function copyText(text: string, label: string) {
  const val = text.trim();
  if (!val) return;
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(val);
      emit('notify', `已复制${label}`);
      return;
    }
  } catch {
    // Fallback notification below
  }
  emit('notify', `复制${label}失败，请手动选中复制`, true);
}

function formatCellValue(v: unknown): string {
  if (v === null || v === undefined) return '';
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v);
    } catch {
      return String(v);
    }
  }
  return String(v);
}

function formatByteSize(raw: unknown): string {
  const bytes = Number(raw);
  if (!Number.isFinite(bytes) || bytes < 0) return '-';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

// ============================================================================
// TAB 1: Vector Semantic Retrieval, 2D PCA Scatter & Index DDL Builder
// ============================================================================

const vectorVendor = ref<VectorVendorKind>('pgvector');
const vectorProfileId = ref('');
const vectorDbName = ref('');
const vectorTableName = ref('knowledge_chunks');
const vectorColumn = ref('embedding');
const vectorIdColumn = ref('id');
const vectorLabelColumn = ref('title');
const vectorMetric = ref<VectorDistanceMetric>('cosine');
const vectorTopK = ref(12);
const vectorEndpointUrl = ref('http://127.0.0.1:6333');
const vectorAuthHeader = ref('');
const vectorCollectionName = ref('knowledge_chunks');
const vectorQueryInput = ref('[0.82, 0.14, -0.35, 0.61, -0.18, 0.44, 0.29, -0.52]');
const vectorCompareInput = ref('[0.79, 0.19, -0.31, 0.58, -0.11, 0.41, 0.24, -0.49]');

const ddlIndexType = ref<VectorIndexType>('hnsw');
const ddlHnswM = ref(16);
const ddlHnswEf = ref(64);
const ddlIvfLists = ref(100);
const ddlDimension = ref(1536);
const ddlCustomIndexName = ref('');
const serverGeneratedDdl = ref('');

const vectorLoading = ref(false);
const vectorError = ref('');
const vectorResult = ref<VectorSemanticExploreResultDto | null>(null);
const vectorProjections = ref<VectorPointProjectionDto[]>([]);
const hoveredPointId = ref<string | null>(null);
const selectedPointId = ref<string | null>(null);

const isRestVectorVendor = computed(
  () => vectorVendor.value === 'milvus' || vectorVendor.value === 'qdrant',
);

const vectorAvailableTables = computed<TableMeta[]>(() => {
  if (!vectorProfileId.value || !vectorDbName.value) return [];
  return localTablesByKey.value[`${vectorProfileId.value}::${vectorDbName.value}`] ?? [];
});

const vectorAvailableColumns = computed<ColumnMeta[]>(() => {
  if (!vectorProfileId.value || !vectorDbName.value || !vectorTableName.value) return [];
  return (
    localColsByKey.value[
      `${vectorProfileId.value}::${vectorDbName.value}::${vectorTableName.value}`
    ] ?? []
  );
});

const parsedQueryVector = computed(() => parseVectorLiteral(vectorQueryInput.value));
const parsedCompareVector = computed(() => parseVectorLiteral(vectorCompareInput.value));

const pairVectorMetrics = computed(() => {
  if (parsedQueryVector.value.length === 0 || parsedCompareVector.value.length === 0) {
    return null;
  }
  return computeVectorMetrics(parsedQueryVector.value, parsedCompareVector.value);
});

const effectiveIndexDdl = computed(() => {
  if (serverGeneratedDdl.value.trim()) return serverGeneratedDdl.value.trim();
  return buildVectorIndexDdl({
    vendor: vectorVendor.value,
    tableName: isRestVectorVendor.value ? vectorCollectionName.value : vectorTableName.value,
    vectorColumn: vectorColumn.value,
    indexType: ddlIndexType.value,
    metric: vectorMetric.value,
    hnswM: ddlHnswM.value,
    hnswEfConstruction: ddlHnswEf.value,
    ivfLists: ddlIvfLists.value,
    dimension: parsedQueryVector.value.length > 0 ? parsedQueryVector.value.length : ddlDimension.value,
    indexName: ddlCustomIndexName.value.trim() || undefined,
  });
});

const SAMPLE_EMBEDDINGS: Array<{ id: string; label: string; values: number[] }> = [
  { id: 'doc-101', label: '订单分库分表方案', values: [0.86, 0.12, -0.34, 0.62, -0.15, 0.45, 0.31, -0.49] },
  { id: 'doc-102', label: '高并发库存扣减设计', values: [0.81, 0.18, -0.28, 0.59, -0.21, 0.39, 0.25, -0.54] },
  { id: 'doc-103', label: '分布式事务补偿实践', values: [0.74, 0.23, -0.41, 0.54, -0.12, 0.48, 0.19, -0.44] },
  { id: 'doc-104', label: 'SQL 执行计划索引调优', values: [0.69, 0.09, -0.22, 0.68, -0.29, 0.35, 0.41, -0.38] },
  { id: 'doc-201', label: '向量召回 HNSW 参数调优', values: [-0.42, 0.78, 0.51, -0.19, 0.64, -0.22, 0.55, 0.33] },
  { id: 'doc-202', label: '混合检索 BM25+语义融合', values: [-0.36, 0.82, 0.46, -0.14, 0.59, -0.18, 0.62, 0.28] },
  { id: 'doc-203', label: 'RAG 知识切片召回评估', values: [-0.48, 0.71, 0.58, -0.25, 0.68, -0.31, 0.49, 0.37] },
  { id: 'doc-301', label: '实时风控图谱资金追踪', values: [0.15, -0.68, 0.72, -0.55, -0.41, 0.69, -0.48, 0.61] },
  { id: 'doc-302', label: '反欺诈团伙社区发现', values: [0.21, -0.61, 0.67, -0.49, -0.47, 0.74, -0.42, 0.57] },
  { id: 'doc-303', label: 'ClickHouse 物化视图链路', values: [0.09, -0.74, 0.63, -0.61, -0.35, 0.62, -0.53, 0.66] },
];

const PCA_SVG_W = 540;
const PCA_SVG_H = 310;
const PCA_PAD = 36;

interface PcaPlottedPoint extends VectorPointProjectionDto {
  sx: number;
  sy: number;
  color: string;
}

const plottedPcaPoints = computed<PcaPlottedPoint[]>(() => {
  const pts = vectorProjections.value;
  if (pts.length === 0) return [];
  const validDists = pts
    .map((p) => p.distance)
    .filter((d): d is number => typeof d === 'number' && Number.isFinite(d));
  const minDist = validDists.length > 0 ? Math.min(...validDists) : 0;
  const maxDist = validDists.length > 0 ? Math.max(...validDists) : 1;
  const span = Math.max(1e-6, maxDist - minDist);

  return pts.map((p, idx) => {
    const nx = Math.max(-1, Math.min(1, Number.isFinite(p.x) ? p.x : 0));
    const ny = Math.max(-1, Math.min(1, Number.isFinite(p.y) ? p.y : 0));
    const sx = PCA_PAD + ((nx + 1) / 2) * (PCA_SVG_W - PCA_PAD * 2);
    const sy = PCA_SVG_H - PCA_PAD - ((ny + 1) / 2) * (PCA_SVG_H - PCA_PAD * 2);

    let color = '#3871e1';
    if (typeof p.distance === 'number' && Number.isFinite(p.distance)) {
      const ratio = Math.max(0, Math.min(1, (p.distance - minDist) / span));
      if (ratio < 0.33) color = '#10b981';
      else if (ratio < 0.66) color = '#3871e1';
      else color = '#f59e0b';
    } else {
      const palette = ['#3871e1', '#10b981', '#8b5cf6', '#f59e0b', '#06b6d4', '#ec4899'];
      color = palette[idx % palette.length];
    }

    return {
      ...p,
      sx: Math.round(sx * 10) / 10,
      sy: Math.round(sy * 10) / 10,
      color,
    };
  });
});

const inspectedPcaPoint = computed<PcaPlottedPoint | null>(() => {
  const id = hoveredPointId.value || selectedPointId.value;
  if (!id) return plottedPcaPoints.value[0] ?? null;
  return plottedPcaPoints.value.find((p) => p.id === id) ?? null;
});

function selectVectorVendor(v: VectorVendorKind) {
  vectorVendor.value = v;
  serverGeneratedDdl.value = '';
  if (v === 'qdrant' && !vectorEndpointUrl.value.includes('6333')) {
    vectorEndpointUrl.value = 'http://127.0.0.1:6333';
  } else if (v === 'milvus' && !vectorEndpointUrl.value.includes('19530')) {
    vectorEndpointUrl.value = 'http://127.0.0.1:19530';
  }
}

function setDdlIndexType(t: VectorIndexType) {
  ddlIndexType.value = t;
  serverGeneratedDdl.value = '';
}

function clearServerDdlOverride() {
  serverGeneratedDdl.value = '';
}

async function onVectorProfileChanged() {
  await ensureDatabases(vectorProfileId.value);
  const dbs = dbsForProfile(vectorProfileId.value);
  if (dbs.length > 0 && !dbs.some((d) => d.name === vectorDbName.value)) {
    vectorDbName.value = dbs[0].name;
  }
  if (vectorDbName.value) {
    await ensureTables(vectorProfileId.value, vectorDbName.value);
  }
}

async function onVectorDbChanged() {
  await ensureTables(vectorProfileId.value, vectorDbName.value);
}

async function onVectorTableChanged() {
  await ensureColumns(vectorProfileId.value, vectorDbName.value, vectorTableName.value);
}

function loadSampleVectorsAndProject() {
  vectorError.value = '';
  const queryVec = parsedQueryVector.value.length > 0
    ? parsedQueryVector.value
    : SAMPLE_EMBEDDINGS[0].values;
  const enriched = SAMPLE_EMBEDDINGS.map((item) => {
    const metrics = computeVectorMetrics(queryVec, item.values);
    const dist =
      vectorMetric.value === 'l2'
        ? metrics.l2Distance
        : vectorMetric.value === 'ip'
          ? -metrics.innerProduct
          : metrics.cosineDistance;
    return {
      ...item,
      distance: Number(dist.toFixed(5)),
    };
  });
  const projected = computePca2DProjection(enriched);
  vectorProjections.value = projected;
  selectedPointId.value = projected[0]?.id ?? null;
  vectorResult.value = {
    mode: 'pca_projection',
    vendor: vectorVendor.value,
    dimension: queryVec.length,
    avgNorm: Number(
      (
        projected.reduce((acc, p) => acc + p.norm, 0) / Math.max(1, projected.length)
      ).toFixed(4),
    ),
    sparsityRatio: 0,
    generatedDdl: effectiveIndexDdl.value,
    executedSql: '',
    columns: ['id', 'label', 'distance', 'x_pc1', 'y_pc2', 'l2_norm'],
    rows: projected.map((p) => ({
      id: p.id,
      label: p.label,
      distance: p.distance,
      x_pc1: Number(p.x.toFixed(4)),
      y_pc2: Number(p.y.toFixed(4)),
      l2_norm: Number(p.norm.toFixed(4)),
    })),
    projections: projected,
    summary: `本地示例语义簇 2D PCA 投影完成（${projected.length} 个向量点，${queryVec.length} 维）`,
    durationMs: 2,
  };
  emit('notify', '已生成 10 个示例向量的 2D PCA 语义分布图');
}

async function runVectorExplore(
  mode: 'knn_search' | 'inspect_stats' | 'build_index_ddl' | 'pca_projection',
) {
  vectorError.value = '';
  const actualMode =
    mode === 'knn_search' && isRestVectorVendor.value ? 'external_rest_search' : mode;

  if (mode === 'build_index_ddl') {
    serverGeneratedDdl.value = '';
    if (!isNativeRuntime()) {
      emit('notify', '已在本地实时生成向量索引 DDL / 配置');
      return;
    }
  }

  if (mode === 'pca_projection' && !isNativeRuntime()) {
    loadSampleVectorsAndProject();
    return;
  }

  if (
    !isRestVectorVendor.value &&
    actualMode !== 'build_index_ddl' &&
    actualMode !== 'pca_projection' &&
    !vectorProfileId.value
  ) {
    vectorError.value = '请先选择目标 SQL 数据库连接，或点击「示例 Embedding 投影」离线体验';
    return;
  }

  vectorLoading.value = true;
  try {
    const qVec = parsedQueryVector.value;
    const res = await vectorSemanticExplore({
      mode: actualMode,
      vendor: vectorVendor.value,
      profileId: isRestVectorVendor.value ? null : vectorProfileId.value || null,
      dbName: isRestVectorVendor.value ? null : vectorDbName.value || null,
      tableName: vectorTableName.value.trim() || null,
      vectorColumn: vectorColumn.value.trim() || null,
      idColumn: vectorIdColumn.value.trim() || null,
      labelColumn: vectorLabelColumn.value.trim() || null,
      metric: vectorMetric.value,
      indexType: ddlIndexType.value,
      hnswM: ddlHnswM.value,
      hnswEfConstruction: ddlHnswEf.value,
      ivfLists: ddlIvfLists.value,
      queryVector: qVec.length > 0 ? qVec : undefined,
      sampleVectors:
        actualMode === 'pca_projection' && !vectorProfileId.value
          ? SAMPLE_EMBEDDINGS
          : undefined,
      topK: Math.max(1, Math.min(500, Math.floor(vectorTopK.value || 10))),
      endpointUrl: isRestVectorVendor.value ? vectorEndpointUrl.value.trim() || null : null,
      authHeader: isRestVectorVendor.value ? vectorAuthHeader.value.trim() || null : null,
      collectionName: isRestVectorVendor.value
        ? vectorCollectionName.value.trim() || null
        : null,
    });
    vectorResult.value = res;
    if (res.generatedDdl && res.generatedDdl.trim()) {
      serverGeneratedDdl.value = res.generatedDdl.trim();
    }
    if (res.projections && res.projections.length > 0) {
      vectorProjections.value = res.projections;
      selectedPointId.value = res.projections[0].id;
    } else if (actualMode === 'pca_projection') {
      const localProj = computePca2DProjection(SAMPLE_EMBEDDINGS);
      vectorProjections.value = localProj;
      selectedPointId.value = localProj[0]?.id ?? null;
    }
    if (res.dimension > 0) {
      ddlDimension.value = res.dimension;
    }
    emit('notify', res.summary || '向量检索任务执行完成');
  } catch (err) {
    vectorError.value = `向量操作执行失败：${String(err)}`;
  } finally {
    vectorLoading.value = false;
  }
}

function sendVectorDdlToEditor() {
  const ddl = effectiveIndexDdl.value.trim();
  if (!ddl) return;
  emit('open-sql-in-console', {
    sql: ddl,
    profileId: vectorProfileId.value || undefined,
    dbName: vectorDbName.value || undefined,
  });
  emit('notify', '已将向量索引 DDL 发送至 SQL 编辑器');
}

function sendVectorExecutedSqlToEditor() {
  const sql = vectorResult.value?.executedSql?.trim();
  if (!sql) return;
  emit('open-sql-in-console', {
    sql,
    profileId: vectorProfileId.value || undefined,
    dbName: vectorDbName.value || undefined,
  });
}

function openVectorRowsInGrid() {
  if (!vectorResult.value || vectorResult.value.columns.length === 0) return;
  emit('open-virtual-result-tab', {
    title: `向量检索 · ${vectorVendor.value}`,
    columns: vectorResult.value.columns,
    rows: vectorResult.value.rows,
    format: vectorVendor.value,
  });
}

function hoverPcaPoint(id: string | null) {
  hoveredPointId.value = id;
}

function selectPcaPoint(id: string) {
  selectedPointId.value = id;
}

// ============================================================================
// TAB 2: Graph Database Topology (Neo4j Cypher & NebulaGraph nGQL)
// ============================================================================

const graphEngineMode = ref<'neo4j_cypher' | 'nebulagraph_ngql'>('neo4j_cypher');
const graphEndpointUrl = ref('http://127.0.0.1:7474/db/neo4j/tx/commit');
const graphUsername = ref('neo4j');
const graphPassword = ref('');
const graphLimit = ref(80);
const graphQueryText = ref(
  'MATCH (u:Customer)-[r:PLACED|REFERRED]->(o:Order)-[p:CONTAINS]->(i:Product)\nRETURN u, r, o, p, i\nLIMIT 50;',
);
const graphViewMode = ref<'canvas' | 'table'>('canvas');
const graphLoading = ref(false);
const graphError = ref('');
const graphResult = ref<GraphAndClickhouseResultDto | null>(null);
const graphNodesRaw = ref<GraphVisualNodeDto[]>([]);
const graphEdgesRaw = ref<GraphVisualEdgeDto[]>([]);
const selectedGraphNodeId = ref<string | null>(null);

// Pan & Zoom state for interactive SVG canvas
const graphZoom = ref(1);
const graphPanX = ref(0);
const graphPanY = ref(0);
const isGraphPanning = ref(false);
const panStartClientX = ref(0);
const panStartClientY = ref(0);
const panOriginX = ref(0);
const panOriginY = ref(0);

const GRAPH_W = 780;
const GRAPH_H = 440;

const graphLayout = computed(() =>
  computeForceGraphLayout(
    graphNodesRaw.value.map((n) => ({
      id: n.id,
      labels: n.labels,
      displayLabel: n.displayLabel,
    })),
    graphEdgesRaw.value.map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      relationType: e.relationType,
    })),
    GRAPH_W,
    GRAPH_H,
    100,
  ),
);

const graphTransformAttr = computed(
  () =>
    `translate(${graphPanX.value.toFixed(1)} ${graphPanY.value.toFixed(1)}) scale(${graphZoom.value.toFixed(3)})`,
);

const graphLegendItems = computed(() => {
  const map = new Map<string, { label: string; color: string; count: number }>();
  for (const n of graphLayout.value.nodes) {
    const cur = map.get(n.primaryLabel);
    if (cur) cur.count += 1;
    else map.set(n.primaryLabel, { label: n.primaryLabel, color: n.color, count: 1 });
  }
  return Array.from(map.values());
});

const selectedGraphNode = computed<GraphVisualNodeDto | null>(() => {
  if (!selectedGraphNodeId.value) return null;
  return graphNodesRaw.value.find((n) => n.id === selectedGraphNodeId.value) ?? null;
});

const selectedGraphNodeEdges = computed(() => {
  const id = selectedGraphNodeId.value;
  if (!id) return [];
  const labelById = new Map(graphNodesRaw.value.map((n) => [n.id, n.displayLabel || n.id]));
  return graphEdgesRaw.value
    .filter((e) => e.source === id || e.target === id)
    .map((e) => ({
      id: e.id,
      direction: e.source === id ? 'out' : 'in',
      relationType: e.relationType,
      neighborId: e.source === id ? e.target : e.source,
      neighborLabel: labelById.get(e.source === id ? e.target : e.source) ?? '',
    }));
});

const connectedNodeIds = computed(() => {
  const set = new Set<string>();
  const id = selectedGraphNodeId.value;
  if (!id) return set;
  set.add(id);
  for (const e of graphEdgesRaw.value) {
    if (e.source === id) set.add(e.target);
    if (e.target === id) set.add(e.source);
  }
  return set;
});

function switchGraphEngine(mode: 'neo4j_cypher' | 'nebulagraph_ngql') {
  graphEngineMode.value = mode;
  if (mode === 'neo4j_cypher') {
    graphEndpointUrl.value = 'http://127.0.0.1:7474/db/neo4j/tx/commit';
    graphUsername.value = 'neo4j';
    graphQueryText.value =
      'MATCH (u:Customer)-[r:PLACED|REFERRED]->(o:Order)-[p:CONTAINS]->(i:Product)\nRETURN u, r, o, p, i\nLIMIT 50;';
  } else {
    graphEndpointUrl.value = 'http://127.0.0.1:9669';
    graphUsername.value = 'root';
    graphQueryText.value =
      'USE commerce_graph;\nGO 2 STEPS FROM "cust_1001" OVER placed, contains, transferred\nYIELD src(edge) AS s, dst(edge) AS d, type(edge) AS rel;';
  }
}

function setGraphViewMode(mode: 'canvas' | 'table') {
  graphViewMode.value = mode;
}

function loadGraphSamplePreset(kind: 'ecommerce' | 'risk') {
  if (kind === 'ecommerce') {
    if (graphEngineMode.value === 'neo4j_cypher') {
      graphQueryText.value =
        'MATCH (c:Customer)-[r:PLACED]->(o:Order)-[x:CONTAINS]->(p:Product)\nRETURN c, r, o, x, p LIMIT 50;';
    } else {
      graphQueryText.value =
        'USE commerce_graph;\nGO 2 STEPS FROM "c1" OVER PLACED, CONTAINS YIELD edge AS e;';
    }
    graphNodesRaw.value = [
      { id: 'c1', labels: ['Customer', 'VIP'], displayLabel: '林清源 (VIP)', properties: { tier: 'Diamond', city: '上海', ltv: 84200 } },
      { id: 'c2', labels: ['Customer'], displayLabel: '陈默然', properties: { tier: 'Gold', city: '杭州', ltv: 19500 } },
      { id: 'o1', labels: ['Order'], displayLabel: 'ORD-20260401', properties: { amount: 4299, status: 'PAID' } },
      { id: 'o2', labels: ['Order'], displayLabel: 'ORD-20260409', properties: { amount: 1899, status: 'SHIPPED' } },
      { id: 'p1', labels: ['Product'], displayLabel: '企业版数据库工作台', properties: { sku: 'SKU-DB-PRO', stock: 120 } },
      { id: 'p2', labels: ['Product'], displayLabel: '云原生隧道加速套件', properties: { sku: 'SKU-TUN-01', stock: 64 } },
      { id: 'w1', labels: ['Warehouse'], displayLabel: '华东一号仓', properties: { region: 'cn-east-1', capacity: 0.78 } },
    ];
    graphEdgesRaw.value = [
      { id: 'e1', source: 'c1', target: 'o1', relationType: 'PLACED', properties: { ts: '2026-04-01' } },
      { id: 'e2', source: 'c2', target: 'o2', relationType: 'PLACED', properties: { ts: '2026-04-09' } },
      { id: 'e3', source: 'c1', target: 'c2', relationType: 'REFERRED', properties: { bonus: 200 } },
      { id: 'e4', source: 'o1', target: 'p1', relationType: 'CONTAINS', properties: { qty: 1 } },
      { id: 'e5', source: 'o1', target: 'p2', relationType: 'CONTAINS', properties: { qty: 2 } },
      { id: 'e6', source: 'o2', target: 'p1', relationType: 'CONTAINS', properties: { qty: 1 } },
      { id: 'e7', source: 'p1', target: 'w1', relationType: 'STORED_AT', properties: { aisle: 'A-12' } },
      { id: 'e8', source: 'p2', target: 'w1', relationType: 'STORED_AT', properties: { aisle: 'B-04' } },
    ];
  } else {
    if (graphEngineMode.value === 'neo4j_cypher') {
      graphQueryText.value =
        'MATCH path = (a:Account)-[:TRANSFERRED*1..3]->(b:Account)\nWHERE a.risk_score > 80\nRETURN path LIMIT 60;';
    } else {
      graphQueryText.value =
        'USE antifraud_graph;\nGO 3 STEPS FROM "acct_8801" OVER TRANSFERRED, SHARES_DEVICE YIELD edge AS e;';
    }
    graphNodesRaw.value = [
      { id: 'a1', labels: ['Account', 'HighRisk'], displayLabel: 'ACCT-8801', properties: { riskScore: 94, country: 'CN' } },
      { id: 'a2', labels: ['Account'], displayLabel: 'ACCT-4420', properties: { riskScore: 68, country: 'CN' } },
      { id: 'a3', labels: ['Account'], displayLabel: 'ACCT-7719', properties: { riskScore: 81, country: 'SG' } },
      { id: 'a4', labels: ['Account', 'Merchant'], displayLabel: 'MCH-0912', properties: { riskScore: 32, mcc: '5734' } },
      { id: 'd1', labels: ['Device'], displayLabel: 'DEV-FP-9A2F', properties: { os: 'iOS', jailbroken: true } },
      { id: 'ip1', labels: ['IP'], displayLabel: '198.51.100.42', properties: { asn: 'AS64512', proxy: true } },
    ];
    graphEdgesRaw.value = [
      { id: 're1', source: 'a1', target: 'a2', relationType: 'TRANSFERRED', properties: { amount: 48000 } },
      { id: 're2', source: 'a2', target: 'a3', relationType: 'TRANSFERRED', properties: { amount: 47500 } },
      { id: 're3', source: 'a3', target: 'a4', relationType: 'SETTLED_TO', properties: { amount: 47000 } },
      { id: 're4', source: 'a1', target: 'd1', relationType: 'USES_DEVICE', properties: {} },
      { id: 're5', source: 'a3', target: 'd1', relationType: 'USES_DEVICE', properties: {} },
      { id: 're6', source: 'a1', target: 'ip1', relationType: 'LOGIN_FROM', properties: {} },
      { id: 're7', source: 'a2', target: 'ip1', relationType: 'LOGIN_FROM', properties: {} },
    ];
  }
  resetGraphViewport();
  selectedGraphNodeId.value = graphNodesRaw.value[0]?.id ?? null;
  graphResult.value = {
    mode: graphEngineMode.value,
    nodes: graphNodesRaw.value,
    edges: graphEdgesRaw.value,
    partsStats: [],
    replicationQueue: [],
    mvPipelineEdges: [],
    columns: ['source', 'relationType', 'target', 'properties'],
    rows: graphEdgesRaw.value.map((e) => ({
      source: e.source,
      relationType: e.relationType,
      target: e.target,
      properties: JSON.stringify(e.properties),
    })),
    summary: `已加载演示图谱拓扑（${graphNodesRaw.value.length} 节点 / ${graphEdgesRaw.value.length} 关系边）`,
    durationMs: 1,
  };
}

async function runGraphQuery() {
  graphError.value = '';
  if (!graphEndpointUrl.value.trim() || !graphQueryText.value.trim()) {
    graphError.value = '请填写图数据库服务端点与 Cypher / nGQL 查询语句';
    return;
  }
  graphLoading.value = true;
  try {
    const res = await graphAndClickhouseOps({
      mode: graphEngineMode.value,
      endpointUrl: graphEndpointUrl.value.trim(),
      username: graphUsername.value.trim() || null,
      password: graphPassword.value || null,
      queryText: graphQueryText.value.trim(),
      limit: Math.max(10, Math.min(500, Math.floor(graphLimit.value || 80))),
    });
    graphResult.value = res;
    graphNodesRaw.value = res.nodes ?? [];
    graphEdgesRaw.value = res.edges ?? [];
    selectedGraphNodeId.value = graphNodesRaw.value[0]?.id ?? null;
    resetGraphViewport();
    emit('notify', res.summary || '图谱查询执行完成');
  } catch (err) {
    graphError.value = `图数据库查询失败：${String(err)}`;
  } finally {
    graphLoading.value = false;
  }
}

function zoomGraphIn() {
  graphZoom.value = Math.min(3, Number((graphZoom.value * 1.2).toFixed(2)));
}

function zoomGraphOut() {
  graphZoom.value = Math.max(0.35, Number((graphZoom.value / 1.2).toFixed(2)));
}

function resetGraphViewport() {
  graphZoom.value = 1;
  graphPanX.value = 0;
  graphPanY.value = 0;
}

function onGraphWheel(ev: WheelEvent) {
  ev.preventDefault();
  if (ev.deltaY < 0) zoomGraphIn();
  else zoomGraphOut();
}

function onGraphMouseDown(ev: MouseEvent) {
  if (ev.button !== 0) return;
  isGraphPanning.value = true;
  panStartClientX.value = ev.clientX;
  panStartClientY.value = ev.clientY;
  panOriginX.value = graphPanX.value;
  panOriginY.value = graphPanY.value;
}

function onGraphMouseMove(ev: MouseEvent) {
  if (!isGraphPanning.value) return;
  graphPanX.value = panOriginX.value + (ev.clientX - panStartClientX.value);
  graphPanY.value = panOriginY.value + (ev.clientY - panStartClientY.value);
}

function stopGraphPanning() {
  isGraphPanning.value = false;
}

function selectGraphNode(nodeId: string) {
  selectedGraphNodeId.value = nodeId;
}

function openGraphRowsInGrid() {
  if (!graphResult.value || graphResult.value.columns.length === 0) return;
  emit('open-virtual-result-tab', {
    title: graphEngineMode.value === 'neo4j_cypher' ? 'Neo4j 图谱结果' : 'NebulaGraph 图谱结果',
    columns: graphResult.value.columns,
    rows: graphResult.value.rows,
    format: graphEngineMode.value,
  });
}

// ============================================================================
// TAB 3: ClickHouse Deep Observability (Parts, Replication Queue, MV Cascade DAG)
// ============================================================================

const chProfileId = ref('');
const chDbName = ref('');
const chLimit = ref(100);
const chSubTab = ref<'parts' | 'replication' | 'mv_dag'>('parts');
const chLoading = ref(false);
const chError = ref('');
const chResult = ref<GraphAndClickhouseResultDto | null>(null);
const hoveredMvName = ref<string | null>(null);
const selectedMvName = ref<string | null>(null);

const chPartsCols = computed(() => {
  const rows = chResult.value?.partsStats ?? [];
  const set = new Set<string>();
  for (const r of rows.slice(0, 40)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
});

const chReplicationCols = computed(() => {
  const rows = chResult.value?.replicationQueue ?? [];
  const set = new Set<string>();
  for (const r of rows.slice(0, 40)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
});

const chKpis = computed(() => {
  const parts = chResult.value?.partsStats ?? [];
  let totalParts = 0;
  let totalRows = 0;
  let totalBytes = 0;
  let highPressurePartitions = 0;

  for (const p of parts) {
    const partCount = Number(p.active_parts ?? p.parts_count ?? p.parts ?? 1);
    const rows = Number(p.total_rows ?? p.rows ?? 0);
    const bytes = Number(p.bytes_on_disk ?? p.total_bytes ?? p.bytes ?? 0);
    if (Number.isFinite(partCount)) {
      totalParts += partCount;
      if (partCount >= 150) highPressurePartitions += 1;
    }
    if (Number.isFinite(rows)) totalRows += rows;
    if (Number.isFinite(bytes)) totalBytes += bytes;
  }

  return {
    totalParts,
    totalRows,
    totalBytes,
    highPressurePartitions,
    replicationCount: chResult.value?.replicationQueue?.length ?? 0,
    mvCount: chResult.value?.mvPipelineEdges?.length ?? 0,
  };
});

interface MvDagNode {
  id: string;
  label: string;
  sublabel: string;
  col: 0 | 1 | 2;
  x: number;
  y: number;
}

interface MvDagEdge {
  id: string;
  fromX: number;
  fromY: number;
  toX: number;
  toY: number;
  mvName: string;
}

const mvCascadeLayout = computed(() => {
  const pipelines = chResult.value?.mvPipelineEdges ?? [];
  if (pipelines.length === 0) {
    return { width: 820, height: 220, nodes: [] as MvDagNode[], edges: [] as MvDagEdge[] };
  }
  const srcList: string[] = [];
  const mvList: Array<{ name: string; engine: string }> = [];
  const tgtList: string[] = [];
  const mvSeen = new Set<string>();

  for (const p of pipelines) {
    if (p.sourceTable && !srcList.includes(p.sourceTable)) srcList.push(p.sourceTable);
    if (p.viewName && !mvSeen.has(p.viewName)) {
      mvSeen.add(p.viewName);
      mvList.push({ name: p.viewName, engine: p.engine || 'MaterializedView' });
    }
    if (p.targetTable && !tgtList.includes(p.targetTable)) tgtList.push(p.targetTable);
  }

  const maxRows = Math.max(1, srcList.length, mvList.length, tgtList.length);
  const pitch = 68;
  const topPad = 48;
  const span = (maxRows - 1) * pitch;
  const height = Math.max(220, topPad * 2 + span + 28);

  const nodes: MvDagNode[] = [];
  const coordMap = new Map<string, { x: number; y: number }>();

  const placeColumn = (
    items: Array<{ id: string; label: string; sublabel: string }>,
    col: 0 | 1 | 2,
    x: number,
  ) => {
    const colSpan = Math.max(0, (items.length - 1) * pitch);
    const startY = topPad + (span - colSpan) / 2;
    items.forEach((it, idx) => {
      const y = Math.round(startY + idx * pitch);
      nodes.push({ id: it.id, label: it.label, sublabel: it.sublabel, col, x, y });
      coordMap.set(it.id, { x, y });
    });
  };

  placeColumn(
    srcList.map((s) => ({ id: `src:${s}`, label: s, sublabel: '源表 (Source)' })),
    0,
    115,
  );
  placeColumn(
    mvList.map((m) => ({ id: `mv:${m.name}`, label: m.name, sublabel: m.engine })),
    1,
    410,
  );
  placeColumn(
    tgtList.map((t) => ({ id: `tgt:${t}`, label: t, sublabel: '目标落表 (Target)' })),
    2,
    705,
  );

  const edges: MvDagEdge[] = [];
  pipelines.forEach((p, idx) => {
    const s = coordMap.get(`src:${p.sourceTable}`);
    const m = coordMap.get(`mv:${p.viewName}`);
    const t = coordMap.get(`tgt:${p.targetTable}`);
    if (s && m) {
      edges.push({
        id: `mve-sm-${idx}`,
        fromX: s.x + 88,
        fromY: s.y,
        toX: m.x - 94,
        toY: m.y,
        mvName: p.viewName,
      });
    }
    if (m && t) {
      edges.push({
        id: `mve-mt-${idx}`,
        fromX: m.x + 94,
        fromY: m.y,
        toX: t.x - 88,
        toY: t.y,
        mvName: p.viewName,
      });
    }
  });

  return { width: 820, height, nodes, edges };
});

function setChSubTab(tab: 'parts' | 'replication' | 'mv_dag') {
  chSubTab.value = tab;
}

function hoverMvPipeline(mvName: string | null) {
  hoveredMvName.value = mvName;
}

function selectMvPipeline(mvName: string) {
  selectedMvName.value = mvName;
}

async function onChProfileChanged() {
  await ensureDatabases(chProfileId.value);
  const dbs = dbsForProfile(chProfileId.value);
  if (dbs.length > 0 && !dbs.some((d) => d.name === chDbName.value)) {
    chDbName.value = dbs[0].name;
  }
}

function isPartHighPressure(row: Record<string, unknown>): boolean {
  const n = Number(row.active_parts ?? row.parts_count ?? row.parts ?? 0);
  return Number.isFinite(n) && n >= 150;
}

function loadClickhouseSampleDemo() {
  chError.value = '';
  chResult.value = {
    mode: 'clickhouse_deep_ops',
    nodes: [],
    edges: [],
    partsStats: [
      { database: 'analytics', table: 'events_raw', partition: '202604', active_parts: 184, total_rows: 48920110, bytes_on_disk: 4128940120, health: 'MERGE_PRESSURE' },
      { database: 'analytics', table: 'events_raw', partition: '202603', active_parts: 32, total_rows: 112400890, bytes_on_disk: 9412008400, health: 'HEALTHY' },
      { database: 'analytics', table: 'dws_funnel_hourly', partition: '202604', active_parts: 18, total_rows: 4120390, bytes_on_disk: 318204100, health: 'HEALTHY' },
      { database: 'analytics', table: 'dws_revenue_daily', partition: '202604', active_parts: 9, total_rows: 890120, bytes_on_disk: 64210900, health: 'HEALTHY' },
    ],
    replicationQueue: [
      { database: 'analytics', table: 'events_raw', replica_name: 'ch-node-02', type: 'MERGE_PARTS', create_time: '2026-04-12 10:18:22', num_tries: 3, last_exception: '' },
      { database: 'analytics', table: 'events_raw', replica_name: 'ch-node-03', type: 'GET_PART', create_time: '2026-04-12 10:17:05', num_tries: 5, last_exception: 'Connection timed out while fetching part 202604_118_125_2' },
    ],
    mvPipelineEdges: [
      { sourceTable: 'analytics.events_raw', viewName: 'mv_funnel_hourly', targetTable: 'analytics.dws_funnel_hourly', engine: 'AggregatingMergeTree' },
      { sourceTable: 'analytics.events_raw', viewName: 'mv_revenue_daily', targetTable: 'analytics.dws_revenue_daily', engine: 'SummingMergeTree' },
      { sourceTable: 'analytics.dws_funnel_hourly', viewName: 'mv_executive_kpi', targetTable: 'analytics.ads_kpi_board', engine: 'ReplacingMergeTree' },
    ],
    columns: ['database', 'table', 'partition', 'active_parts', 'total_rows', 'bytes_on_disk'],
    rows: [],
    summary: '已加载 ClickHouse 深度观测演示视图（含高合并压力分区、副本异常队列与 3 条物化视图级联链路）',
    durationMs: 2,
  };
  chSubTab.value = 'mv_dag';
}

async function runClickhouseDeepOps() {
  chError.value = '';
  if (!chProfileId.value) {
    chError.value = '请先选择 ClickHouse 数据源连接，或点击「加载演示观测」体验';
    return;
  }
  chLoading.value = true;
  try {
    const res = await graphAndClickhouseOps({
      mode: 'clickhouse_deep_ops',
      profileId: chProfileId.value,
      dbName: chDbName.value || null,
      limit: Math.max(10, Math.min(500, Math.floor(chLimit.value || 100))),
    });
    chResult.value = res;
    emit('notify', res.summary || 'ClickHouse 深度观测刷新完成');
  } catch (err) {
    chError.value = `拉取 ClickHouse 深度指标失败：${String(err)}`;
  } finally {
    chLoading.value = false;
  }
}

function openClickhouseDiagnosticSql() {
  const dbFilter = chDbName.value ? ` AND database = '${chDbName.value.replace(/'/g, "''")}'` : '';
  const sql = `-- ClickHouse system.parts 分区合并健康巡检\nSELECT database, table, partition, count() AS active_parts, sum(rows) AS total_rows, sum(bytes_on_disk) AS bytes_on_disk\nFROM system.parts\nWHERE active = 1${dbFilter}\nGROUP BY database, table, partition\nORDER BY active_parts DESC\nLIMIT 100;`;
  emit('open-sql-in-console', {
    sql,
    profileId: chProfileId.value || undefined,
    dbName: chDbName.value || undefined,
  });
}

function openClickhousePartsInGrid() {
  const parts = chResult.value?.partsStats ?? [];
  if (parts.length === 0 || chPartsCols.value.length === 0) return;
  emit('open-virtual-result-tab', {
    title: 'ClickHouse system.parts',
    columns: chPartsCols.value,
    rows: parts,
    format: 'clickhouse',
  });
}

// ============================================================================
// TAB 4: Column-Level Lineage & Blast-Radius Impact Analyzer
// ============================================================================

const DEFAULT_LINEAGE_SQL = `CREATE VIEW v_customer_ltv AS
WITH paid_orders AS (
  SELECT
    o.user_id,
    o.amount - o.discount_amount AS net_amount,
    o.created_at
  FROM orders o
  WHERE o.status = 'PAID'
)
SELECT
  u.id AS customer_id,
  u.region,
  COUNT(p.user_id) AS order_cnt,
  SUM(p.net_amount) AS total_gmv
FROM users u
JOIN paid_orders p ON u.id = p.user_id
GROUP BY u.id, u.region;`;

const lineageSql = ref(DEFAULT_LINEAGE_SQL);
const lineageDialect = ref('standard');
const lineageTargetObject = ref('');
const lineageAlteredColumn = ref('orders.amount');
const lineageLoading = ref(false);
const lineageError = ref('');

const lineageEdges = ref<ClientColumnLineageEdge[]>([]);
const lineageImpactedOutputs = ref<string[]>([]);
const lineageReferencedTables = ref<string[]>([]);
const lineageWarnings = ref<string[]>([]);
const lineageSeverity = ref<LineageImpactSeverity>('none');
const lineageDagNodes = ref<LineageDagNode[]>([]);
const lineageDagEdges = ref<LineageDagEdge[]>([]);
const lineageSummary = ref('');
const selectedLineageNodeId = ref<string | null>(null);

const lineageSvgHeight = computed(() => {
  if (lineageDagNodes.value.length === 0) return 220;
  const maxY = Math.max(...lineageDagNodes.value.map((n) => n.y));
  return Math.max(240, maxY + 66);
});

const lineageNodeCoordById = computed(() => {
  const m = new Map<string, LineageDagNode>();
  for (const n of lineageDagNodes.value) m.set(n.id, n);
  return m;
});

const selectedLineageNode = computed<LineageDagNode | null>(() => {
  if (!selectedLineageNodeId.value) return null;
  return lineageNodeCoordById.value.get(selectedLineageNodeId.value) ?? null;
});

function buildLineageEdgePath(edge: LineageDagEdge): string {
  const from = lineageNodeCoordById.value.get(edge.fromId);
  const to = lineageNodeCoordById.value.get(edge.toId);
  if (!from || !to) return '';
  const x1 = from.x + 86;
  const y1 = from.y;
  const x2 = to.x - 86;
  const y2 = to.y;
  const midX = (x1 + x2) / 2;
  return `M ${x1} ${y1} C ${midX.toFixed(1)} ${y1}, ${midX.toFixed(1)} ${y2}, ${x2} ${y2}`;
}

function severityLabelText(sev: LineageImpactSeverity): string {
  if (sev === 'high') return '高风险影响 (HIGH)';
  if (sev === 'medium') return '中等影响 (MEDIUM)';
  if (sev === 'low') return '低风险影响 (LOW)';
  return '无下游波及 (SAFE)';
}

function relationKindLabel(kind: string): string {
  if (kind === 'direct') return '直通映射';
  if (kind === 'aggregate') return '聚合汇总';
  if (kind === 'expression') return '表达式计算';
  if (kind === 'cte') return 'CTE 传递';
  return kind;
}

function loadLineagePreset(kind: 'cte_view' | 'insert_dws' | 'join_select') {
  if (kind === 'cte_view') {
    lineageSql.value = DEFAULT_LINEAGE_SQL;
    lineageTargetObject.value = '';
    lineageAlteredColumn.value = 'orders.amount';
  } else if (kind === 'insert_dws') {
    lineageSql.value = `INSERT INTO dws_sku_daily (sku_id, category_name, sold_qty, gross_revenue)\nSELECT\n  i.sku_id,\n  p.category_name,\n  SUM(i.qty) AS sold_qty,\n  SUM(i.qty * i.unit_price) AS gross_revenue\nFROM order_items i\nJOIN products p ON i.sku_id = p.sku_id\nGROUP BY i.sku_id, p.category_name;`;
    lineageTargetObject.value = 'dws_sku_daily';
    lineageAlteredColumn.value = 'order_items.unit_price';
  } else {
    lineageSql.value = `SELECT\n  a.order_id,\n  a.customer_id,\n  b.channel_name,\n  ROUND(a.pay_amount * 0.98, 2) AS net_settled_amount\nFROM trade_orders a\nLEFT JOIN pay_channels b ON a.channel_id = b.id;`;
    lineageTargetObject.value = 'settlement_export';
    lineageAlteredColumn.value = 'trade_orders.pay_amount';
  }
  void runLineageAnalysis();
}

function simulateAlterSelectedNode() {
  const node = selectedLineageNode.value;
  if (!node || node.tier !== 0) return;
  lineageAlteredColumn.value = `${node.table}.${node.column}`;
  void runLineageAnalysis();
}

function selectLineageNode(nodeId: string) {
  selectedLineageNodeId.value = nodeId;
}

function isLineageEdgeImpacted(edge: ClientColumnLineageEdge): boolean {
  const key = `${edge.targetName}.${edge.targetColumn}`.toLowerCase();
  return lineageImpactedOutputs.value.some((o) => o.toLowerCase() === key);
}

async function runLineageAnalysis() {
  lineageError.value = '';
  const sql = lineageSql.value.trim();
  if (!sql) {
    lineageError.value = '请输入需要分析字段血缘的 SQL 语句';
    return;
  }

  lineageLoading.value = true;
  try {
    // 1. Always run pure client parser for instant deterministic analysis & 3-tier DAG
    const clientRes = parseSqlColumnLineageClient(
      sql,
      lineageTargetObject.value.trim() || null,
      lineageAlteredColumn.value.trim() || null,
    );

    let mergedEdges: ClientColumnLineageEdge[] = [...clientRes.edges];
    const mergedTables = new Set<string>(clientRes.referencedTables);
    const mergedWarnings = [...clientRes.warnings];
    const mergedImpacted = new Set<string>(clientRes.impactedOutputs);
    let summary = `解析出 ${clientRes.edges.length} 条字段血缘边，涉及 ${clientRes.referencedTables.length} 张源表`;

    // 2. When running on desktop native host, enrich with local analyzer engine
    if (isNativeRuntime()) {
      try {
        const nativeRes: LocalColumnLineageResultDto = await analyzeColumnLineageLocal({
          sql,
          dialect: lineageDialect.value,
          targetObjectName: lineageTargetObject.value.trim() || null,
          droppedOrAlteredColumn: lineageAlteredColumn.value.trim() || null,
        });
        if (nativeRes.edges && nativeRes.edges.length > 0) {
          const existingKeys = new Set(
            mergedEdges.map(
              (e) =>
                `${e.sourceTable.toLowerCase()}.${e.sourceColumn.toLowerCase()}->${e.targetName.toLowerCase()}.${e.targetColumn.toLowerCase()}`,
            ),
          );
          for (const ne of nativeRes.edges) {
            const k = `${ne.sourceTable.toLowerCase()}.${ne.sourceColumn.toLowerCase()}->${ne.targetName.toLowerCase()}.${ne.targetColumn.toLowerCase()}`;
            if (!existingKeys.has(k)) {
              mergedEdges.push({
                sourceTable: ne.sourceTable,
                sourceColumn: ne.sourceColumn,
                targetName: ne.targetName,
                targetColumn: ne.targetColumn,
                transformExpr: ne.transformExpr,
                relationKind: ne.relationKind,
              });
              existingKeys.add(k);
            }
          }
        }
        for (const t of nativeRes.referencedTables ?? []) mergedTables.add(t);
        for (const imp of nativeRes.impactedOutputs ?? []) mergedImpacted.add(imp);
        for (const w of nativeRes.warnings ?? []) {
          if (w && !mergedWarnings.includes(w)) mergedWarnings.push(w);
        }
        if (nativeRes.summary) summary = nativeRes.summary;
      } catch {
        // Gracefully retain client-side lineage result
      }
    }

    const dagBuilt = buildLineageDagFromEdges(
      mergedEdges,
      lineageAlteredColumn.value.trim() || null,
      Array.from(mergedImpacted),
    );

    lineageEdges.value = mergedEdges;
    lineageImpactedOutputs.value = dagBuilt.impactedOutputs;
    lineageReferencedTables.value = Array.from(mergedTables);
    lineageWarnings.value = mergedWarnings;
    lineageSeverity.value = dagBuilt.impactSeverity;
    lineageDagNodes.value = dagBuilt.dagNodes;
    lineageDagEdges.value = dagBuilt.dagEdges;
    lineageSummary.value = summary;
    selectedLineageNodeId.value = dagBuilt.dagNodes[0]?.id ?? null;
  } catch (err) {
    lineageError.value = `字段血缘分析失败：${String(err)}`;
  } finally {
    lineageLoading.value = false;
  }
}

function sendLineageSqlToEditor() {
  if (!lineageSql.value.trim()) return;
  emit('open-sql-in-console', {
    sql: lineageSql.value.trim(),
    profileId: props.initialProfileId || vectorProfileId.value || undefined,
    dbName: props.initialDbName || vectorDbName.value || undefined,
  });
}

function openLineageEdgesInGrid() {
  if (lineageEdges.value.length === 0) return;
  emit('open-virtual-result-tab', {
    title: '字段血缘与影响半径清单',
    columns: ['sourceTable', 'sourceColumn', 'relationKind', 'targetName', 'targetColumn', 'transformExpr', 'impacted'],
    rows: lineageEdges.value.map((e) => ({
      sourceTable: e.sourceTable,
      sourceColumn: e.sourceColumn,
      relationKind: e.relationKind,
      targetName: e.targetName,
      targetColumn: e.targetColumn,
      transformExpr: e.transformExpr,
      impacted: isLineageEdgeImpacted(e) ? 'YES' : 'NO',
    })),
    format: 'lineage',
  });
}

// ============================================================================
// Lifecycle & Props Sync
// ============================================================================

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    if (props.initialSql && props.initialSql.trim()) {
      lineageSql.value = props.initialSql.trim();
    }

    const defPid = props.initialProfileId || props.connections[0]?.id || '';
    if (!vectorProfileId.value && defPid) vectorProfileId.value = defPid;
    if (!vectorDbName.value && props.initialDbName) vectorDbName.value = props.initialDbName;

    // Prefer ClickHouse connection for ClickHouse tab
    const chCandidate = props.connections.find((c) =>
      engineKeyOfProfile(c).toLowerCase().includes('clickhouse'),
    );
    if (!chProfileId.value) chProfileId.value = chCandidate?.id || defPid;
    if (!chDbName.value && props.initialDbName) chDbName.value = props.initialDbName;

    if (vectorProfileId.value) void ensureDatabases(vectorProfileId.value);
    if (chProfileId.value) void ensureDatabases(chProfileId.value);

    // Ensure lineage DAG is pre-analyzed on first entry
    if (lineageEdges.value.length === 0 && lineageSql.value.trim()) {
      void runLineageAnalysis();
    }
  },
  { immediate: true },
);

watch(
  () => props.initialTab,
  (tab) => {
    if (tab && props.visible) activeTab.value = tab;
  },
);

watch(
  () => props.initialSql,
  (sql) => {
    if (sql && sql.trim() && props.visible) {
      lineageSql.value = sql.trim();
      if (activeTab.value === 'lineage') {
        void runLineageAnalysis();
      }
    }
  },
);
</script>

<template>
  <div
    v-if="visible"
    :class="docked ? 'vg-docked-shell' : 'modal-backdrop vg-backdrop'"
    @click.self="handleBackdropClick"
  >
    <div
      :class="docked ? 'vg-docked-inner' : 'modal-card vg-modal'"
      :role="docked ? undefined : 'dialog'"
      :aria-modal="docked ? undefined : 'true'"
      aria-label="向量检索 · 图数据库 · ClickHouse · 字段血缘工作台"
    >
      <!-- Top Studio Header -->
      <div class="modal-header vg-header">
        <div class="vg-head-left">
          <span class="pill vg-badge-primary">新一代数据智能工作台</span>
          <div class="vg-seg-group" role="tablist">
            <button
              type="button"
              role="tab"
              class="vg-seg-btn"
              :class="{ active: activeTab === 'vector' }"
              @click="selectStudioTab('vector')"
            >
              向量语义检索
            </button>
            <button
              type="button"
              role="tab"
              class="vg-seg-btn"
              :class="{ active: activeTab === 'graph' }"
              @click="selectStudioTab('graph')"
            >
              图数据库拓扑
            </button>
            <button
              type="button"
              role="tab"
              class="vg-seg-btn"
              :class="{ active: activeTab === 'clickhouse' }"
              @click="selectStudioTab('clickhouse')"
            >
              ClickHouse 深度观测
            </button>
            <button
              type="button"
              role="tab"
              class="vg-seg-btn"
              :class="{ active: activeTab === 'lineage' }"
              @click="selectStudioTab('lineage')"
            >
              字段血缘与影响半径
            </button>
          </div>
        </div>
        <button
          v-if="!docked"
          type="button"
          class="vg-close-btn"
          aria-label="关闭"
          @click="closeStudio"
        >
          ×
        </button>
      </div>

      <div class="vg-body">
        <!-- ==================== TAB 1: VECTOR SEMANTIC STUDIO ==================== -->
        <div v-if="activeTab === 'vector'" class="vg-stack">
          <div class="vg-card">
            <div class="vg-row vg-between" style="margin-bottom: 8px">
              <div class="vg-row">
                <span class="vg-section-title">向量引擎</span>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: vectorVendor === 'pgvector' }"
                  @click="selectVectorVendor('pgvector')"
                >
                  pgvector
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: vectorVendor === 'oceanbase' }"
                  @click="selectVectorVendor('oceanbase')"
                >
                  OceanBase
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: vectorVendor === 'tidb' }"
                  @click="selectVectorVendor('tidb')"
                >
                  TiDB Vector
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: vectorVendor === 'milvus' }"
                  @click="selectVectorVendor('milvus')"
                >
                  Milvus
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: vectorVendor === 'qdrant' }"
                  @click="selectVectorVendor('qdrant')"
                >
                  Qdrant
                </button>
              </div>
              <div class="vg-row">
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="vectorLoading"
                  @click="loadSampleVectorsAndProject"
                >
                  示例 Embedding 投影
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="vectorLoading"
                  @click="runVectorExplore('inspect_stats')"
                >
                  向量统计
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="vectorLoading"
                  @click="runVectorExplore('pca_projection')"
                >
                  2D PCA 投影
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="vectorLoading"
                  @click="runVectorExplore('knn_search')"
                >
                  {{ vectorLoading ? '检索中...' : '执行 KNN 检索' }}
                </button>
              </div>
            </div>

            <!-- SQL-backed vector target vs REST vector target -->
            <div v-if="!isRestVectorVendor" class="vg-grid-4">
              <div class="form-field">
                <label>数据库连接</label>
                <select
                  v-model="vectorProfileId"
                  class="field vg-sm"
                  @change="onVectorProfileChanged"
                >
                  <option value="">选择向量数据库连接...</option>
                  <option v-for="c in connections" :key="c.id" :value="c.id">
                    {{ c.name }} ({{ engineKeyOfProfile(c) || 'SQL' }})
                  </option>
                </select>
              </div>
              <div class="form-field">
                <label>目标库 / Schema</label>
                <select v-model="vectorDbName" class="field vg-sm" @change="onVectorDbChanged">
                  <option value="">默认库</option>
                  <option v-for="d in dbsForProfile(vectorProfileId)" :key="d.name" :value="d.name">
                    {{ d.name }}
                  </option>
                </select>
              </div>
              <div class="form-field">
                <label>向量表名</label>
                <input
                  v-model="vectorTableName"
                  list="vg-vector-tables-list"
                  class="field vg-sm mono"
                  placeholder="knowledge_chunks"
                  @change="onVectorTableChanged"
                  @input="clearServerDdlOverride"
                />
                <datalist id="vg-vector-tables-list">
                  <option v-for="t in vectorAvailableTables" :key="t.name" :value="t.name" />
                </datalist>
              </div>
              <div class="form-field">
                <label>向量列名 / 距离度量 / TopK</label>
                <div class="vg-row" style="flex-wrap: nowrap">
                  <input
                    v-model="vectorColumn"
                    list="vg-vector-cols-list"
                    class="field vg-sm mono"
                    style="flex: 1; min-width: 80px"
                    placeholder="embedding"
                    @input="clearServerDdlOverride"
                  />
                  <datalist id="vg-vector-cols-list">
                    <option v-for="col in vectorAvailableColumns" :key="col.name" :value="col.name" />
                  </datalist>
                  <select
                    v-model="vectorMetric"
                    class="field vg-sm"
                    style="width: 92px"
                    @change="clearServerDdlOverride"
                  >
                    <option value="cosine">Cosine</option>
                    <option value="l2">L2</option>
                    <option value="ip">InnerProd</option>
                  </select>
                  <input
                    v-model.number="vectorTopK"
                    type="number"
                    min="1"
                    max="500"
                    class="field vg-sm"
                    style="width: 64px"
                    title="Top-K 返回条数"
                  />
                </div>
              </div>
            </div>

            <div v-else class="vg-grid-4">
              <div class="form-field">
                <label>{{ vectorVendor === 'milvus' ? 'Milvus HTTP 端点' : 'Qdrant HTTP 端点' }}</label>
                <input
                  v-model="vectorEndpointUrl"
                  class="field vg-sm mono"
                  :placeholder="vectorVendor === 'milvus' ? 'http://127.0.0.1:19530' : 'http://127.0.0.1:6333'"
                />
              </div>
              <div class="form-field">
                <label>Collection 名称</label>
                <input
                  v-model="vectorCollectionName"
                  class="field vg-sm mono"
                  placeholder="knowledge_chunks"
                  @input="clearServerDdlOverride"
                />
              </div>
              <div class="form-field">
                <label>认证头 (Bearer / API-Key)</label>
                <input
                  v-model="vectorAuthHeader"
                  type="password"
                  class="field vg-sm mono"
                  placeholder="可选 Authorization / api-key"
                />
              </div>
              <div class="form-field">
                <label>距离度量 / Top-K</label>
                <div class="vg-row" style="flex-wrap: nowrap">
                  <select
                    v-model="vectorMetric"
                    class="field vg-sm"
                    style="flex: 1"
                    @change="clearServerDdlOverride"
                  >
                    <option value="cosine">Cosine</option>
                    <option value="l2">L2</option>
                    <option value="ip">Inner Product</option>
                  </select>
                  <input
                    v-model.number="vectorTopK"
                    type="number"
                    min="1"
                    max="500"
                    class="field vg-sm"
                    style="width: 72px"
                  />
                </div>
              </div>
            </div>

            <div class="vg-grid-2" style="margin-top: 8px">
              <div class="form-field">
                <label>
                  查询向量 Query Embedding
                  <span class="vg-muted mono" style="margin-left: 6px">
                    ({{ parsedQueryVector.length }} 维)
                  </span>
                </label>
                <textarea
                  v-model="vectorQueryInput"
                  class="field mono vg-textarea-sm"
                  rows="2"
                  placeholder="[0.12, -0.45, 0.78, ...]"
                />
              </div>
              <div class="form-field">
                <label>
                  实时向量相似度比对（对比向量 B）
                  <span v-if="pairVectorMetrics" class="vg-metric-inline mono">
                    CosSim: {{ pairVectorMetrics.cosineSimilarity.toFixed(4) }} · L2:
                    {{ pairVectorMetrics.l2Distance.toFixed(4) }} · IP:
                    {{ pairVectorMetrics.innerProduct.toFixed(4) }}
                  </span>
                </label>
                <textarea
                  v-model="vectorCompareInput"
                  class="field mono vg-textarea-sm"
                  rows="2"
                  placeholder="输入另一条向量实时测算余弦相似度与 L2 距离..."
                />
              </div>
            </div>

            <div v-if="vectorError" class="status-banner-error" style="margin-top: 8px">
              {{ vectorError }}
            </div>
          </div>

          <!-- Middle Split: 2D PCA Scatter Plot + HNSW/IVFFlat DDL Builder -->
          <div class="vg-split-equal">
            <!-- Interactive 2D PCA Scatter Plot -->
            <div class="vg-card vg-flex-col">
              <div class="vg-row vg-between" style="margin-bottom: 6px">
                <div class="vg-row">
                  <span class="vg-section-title">2D PCA 向量语义投影分布</span>
                  <span class="pill pill-neutral mono">{{ plottedPcaPoints.length }} 点</span>
                </div>
                <span v-if="vectorResult && vectorResult.dimension > 0" class="vg-muted mono">
                  Dim {{ vectorResult.dimension }} · AvgNorm {{ vectorResult.avgNorm.toFixed(3) }} ·
                  Sparsity {{ (vectorResult.sparsityRatio * 100).toFixed(1) }}%
                </span>
              </div>

              <div class="vg-pca-stage">
                <svg
                  v-if="plottedPcaPoints.length > 0"
                  :viewBox="`0 0 ${PCA_SVG_W} ${PCA_SVG_H}`"
                  class="vg-pca-svg"
                  role="img"
                  aria-label="2D PCA Embedding 散点图"
                >
                  <!-- Grid lines -->
                  <line
                    :x1="PCA_PAD"
                    :y1="PCA_SVG_H / 2"
                    :x2="PCA_SVG_W - PCA_PAD"
                    :y2="PCA_SVG_H / 2"
                    class="vg-axis-line"
                  />
                  <line
                    :x1="PCA_SVG_W / 2"
                    :y1="PCA_PAD"
                    :x2="PCA_SVG_W / 2"
                    :y2="PCA_SVG_H - PCA_PAD"
                    class="vg-axis-line"
                  />
                  <rect
                    :x="PCA_PAD"
                    :y="PCA_PAD"
                    :width="PCA_SVG_W - PCA_PAD * 2"
                    :height="PCA_SVG_H - PCA_PAD * 2"
                    class="vg-plot-frame"
                  />
                  <text :x="PCA_SVG_W - PCA_PAD" :y="PCA_SVG_H / 2 - 6" text-anchor="end" class="vg-axis-lbl">
                    PC1 (+1)
                  </text>
                  <text :x="PCA_SVG_W / 2 + 6" :y="PCA_PAD + 12" class="vg-axis-lbl">
                    PC2 (+1)
                  </text>

                  <!-- Scatter points -->
                  <g
                    v-for="pt in plottedPcaPoints"
                    :key="pt.id"
                    class="vg-pca-pt-group"
                    @mouseenter="hoverPcaPoint(pt.id)"
                    @mouseleave="hoverPcaPoint(null)"
                    @click="selectPcaPoint(pt.id)"
                  >
                    <circle
                      v-if="selectedPointId === pt.id || hoveredPointId === pt.id"
                      :cx="pt.sx"
                      :cy="pt.sy"
                      r="12"
                      :fill="pt.color"
                      fill-opacity="0.2"
                    />
                    <circle
                      :cx="pt.sx"
                      :cy="pt.sy"
                      :r="selectedPointId === pt.id ? 7 : 5.5"
                      :fill="pt.color"
                      stroke="var(--bg-island)"
                      stroke-width="1.6"
                    />
                    <text
                      :x="pt.sx + 9"
                      :y="pt.sy + 3"
                      class="vg-pt-label"
                    >
                      {{ pt.label.length > 14 ? `${pt.label.slice(0, 14)}…` : pt.label }}
                    </text>
                  </g>
                </svg>
                <div v-else class="vg-empty">
                  点击「2D PCA 投影」或「示例 Embedding 投影」即可渲染高维向量二维语义散点图。
                </div>
              </div>

              <!-- Point Inspector Strip -->
              <div v-if="inspectedPcaPoint" class="vg-inspector-bar">
                <div class="vg-row" style="gap: 10px">
                  <span class="vg-dot" :style="{ background: inspectedPcaPoint.color }" />
                  <strong>{{ inspectedPcaPoint.label }}</strong>
                  <span class="vg-muted mono">ID: {{ inspectedPcaPoint.id }}</span>
                </div>
                <div class="vg-row mono vg-muted" style="gap: 12px">
                  <span>PC1: {{ inspectedPcaPoint.x.toFixed(4) }}</span>
                  <span>PC2: {{ inspectedPcaPoint.y.toFixed(4) }}</span>
                  <span>Norm: {{ inspectedPcaPoint.norm.toFixed(4) }}</span>
                  <span>Dim: {{ inspectedPcaPoint.dimension }}</span>
                  <span v-if="inspectedPcaPoint.distance !== null && inspectedPcaPoint.distance !== undefined">
                    Dist: {{ inspectedPcaPoint.distance.toFixed(5) }}
                  </span>
                </div>
              </div>
            </div>

            <!-- HNSW / IVFFlat Index DDL Builder -->
            <div class="vg-card vg-flex-col">
              <div class="vg-row vg-between" style="margin-bottom: 8px">
                <span class="vg-section-title">HNSW / IVFFlat 向量索引 DDL 构建器</span>
                <div class="vg-row">
                  <button
                    type="button"
                    class="commercial-chip"
                    :class="{ active: ddlIndexType === 'hnsw' }"
                    @click="setDdlIndexType('hnsw')"
                  >
                    HNSW
                  </button>
                  <button
                    type="button"
                    class="commercial-chip"
                    :class="{ active: ddlIndexType === 'ivfflat' }"
                    @click="setDdlIndexType('ivfflat')"
                  >
                    IVFFlat
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="vectorLoading"
                    @click="runVectorExplore('build_index_ddl')"
                  >
                    引擎校验生成
                  </button>
                </div>
              </div>

              <div class="vg-grid-3" style="margin-bottom: 8px">
                <div v-if="ddlIndexType === 'hnsw'" class="form-field">
                  <label>HNSW M（图最大出度）</label>
                  <input
                    v-model.number="ddlHnswM"
                    type="number"
                    min="4"
                    max="128"
                    class="field vg-sm mono"
                    @input="clearServerDdlOverride"
                  />
                </div>
                <div v-if="ddlIndexType === 'hnsw'" class="form-field">
                  <label>ef_construction</label>
                  <input
                    v-model.number="ddlHnswEf"
                    type="number"
                    min="16"
                    max="2048"
                    class="field vg-sm mono"
                    @input="clearServerDdlOverride"
                  />
                </div>
                <div v-else class="form-field">
                  <label>IVF Lists / nlist</label>
                  <input
                    v-model.number="ddlIvfLists"
                    type="number"
                    min="1"
                    max="65536"
                    class="field vg-sm mono"
                    @input="clearServerDdlOverride"
                  />
                </div>
                <div class="form-field">
                  <label>自定义索引名（可选）</label>
                  <input
                    v-model="ddlCustomIndexName"
                    class="field vg-sm mono"
                    placeholder="自动命名 idx_..."
                    @input="clearServerDdlOverride"
                  />
                </div>
              </div>

              <pre class="vg-code-box mono">{{ effectiveIndexDdl }}</pre>

              <div class="vg-row vg-between" style="margin-top: 8px">
                <span class="vg-muted">
                  目标引擎：{{ vectorVendor }} · 度量：{{ vectorMetric }}
                </span>
                <div class="vg-row">
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="copyText(effectiveIndexDdl, '向量索引 DDL')"
                  >
                    复制 DDL
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm btn-primary"
                    @click="sendVectorDdlToEditor"
                  >
                    发送到编辑器
                  </button>
                </div>
              </div>
            </div>
          </div>

          <!-- Vector Query Results Table -->
          <div v-if="vectorResult" class="vg-card">
            <div class="vg-row vg-between" style="margin-bottom: 6px">
              <span class="vg-muted">
                {{ vectorResult.summary }}（{{ vectorResult.durationMs }} ms）
              </span>
              <div class="vg-row">
                <button
                  v-if="vectorResult.executedSql"
                  type="button"
                  class="btn btn-sm"
                  @click="sendVectorExecutedSqlToEditor"
                >
                  打开执行 SQL
                </button>
                <button
                  v-if="vectorResult.columns.length > 0"
                  type="button"
                  class="btn btn-sm"
                  @click="openVectorRowsInGrid"
                >
                  在结果网格打开
                </button>
              </div>
            </div>
            <div v-if="vectorResult.columns.length > 0" class="vg-table-scroll">
              <table class="designer-table">
                <thead>
                  <tr>
                    <th v-for="col in vectorResult.columns" :key="`vc-${col}`">{{ col }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(row, rIdx) in vectorResult.rows" :key="`vr-${rIdx}`">
                    <td v-for="col in vectorResult.columns" :key="`vrc-${rIdx}-${col}`" class="mono">
                      {{ formatCellValue(row[col]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 2: GRAPH TOPOLOGY STUDIO ==================== -->
        <div v-if="activeTab === 'graph'" class="vg-stack">
          <div class="vg-card">
            <div class="vg-row vg-between" style="margin-bottom: 8px">
              <div class="vg-row">
                <span class="vg-section-title">图数据库引擎</span>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: graphEngineMode === 'neo4j_cypher' }"
                  @click="switchGraphEngine('neo4j_cypher')"
                >
                  Neo4j Cypher
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: graphEngineMode === 'nebulagraph_ngql' }"
                  @click="switchGraphEngine('nebulagraph_ngql')"
                >
                  NebulaGraph nGQL
                </button>
              </div>
              <div class="vg-row">
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="loadGraphSamplePreset('ecommerce')"
                >
                  电商图谱示例
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="loadGraphSamplePreset('risk')"
                >
                  风控链路示例
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="graphLoading"
                  @click="runGraphQuery"
                >
                  {{ graphLoading ? '执行中...' : '运行图谱查询' }}
                </button>
              </div>
            </div>

            <div class="vg-grid-4" style="margin-bottom: 8px">
              <div class="form-field" style="grid-column: span 2">
                <label>服务端点 URL</label>
                <input
                  v-model="graphEndpointUrl"
                  class="field vg-sm mono"
                  placeholder="http://127.0.0.1:7474/db/neo4j/tx/commit"
                />
              </div>
              <div class="form-field">
                <label>用户名 / 密码</label>
                <div class="vg-row" style="flex-wrap: nowrap">
                  <input v-model="graphUsername" class="field vg-sm" placeholder="用户名" style="width: 48%" />
                  <input v-model="graphPassword" type="password" class="field vg-sm" placeholder="密码" style="width: 52%" />
                </div>
              </div>
              <div class="form-field">
                <label>节点上限</label>
                <input v-model.number="graphLimit" type="number" min="10" max="500" class="field vg-sm mono" />
              </div>
            </div>

            <textarea
              v-model="graphQueryText"
              class="field mono vg-textarea-sm"
              rows="3"
              placeholder="输入 Cypher 或 nGQL 查询..."
            />

            <div v-if="graphError" class="status-banner-error" style="margin-top: 8px">
              {{ graphError }}
            </div>
          </div>

          <!-- Graph Canvas + Node Inspector Split -->
          <div class="vg-graph-split">
            <div class="vg-card vg-flex-col" style="min-height: 460px">
              <div class="vg-row vg-between" style="margin-bottom: 8px">
                <div class="vg-row">
                  <button
                    type="button"
                    class="commercial-chip"
                    :class="{ active: graphViewMode === 'canvas' }"
                    @click="setGraphViewMode('canvas')"
                  >
                    力导向拓扑图 ({{ graphLayout.nodes.length }})
                  </button>
                  <button
                    type="button"
                    class="commercial-chip"
                    :class="{ active: graphViewMode === 'table' }"
                    @click="setGraphViewMode('table')"
                  >
                    表格结果 ({{ graphResult?.rows.length ?? 0 }})
                  </button>
                  <span
                    v-for="item in graphLegendItems"
                    :key="`leg-${item.label}`"
                    class="vg-legend-chip"
                  >
                    <span class="vg-dot" :style="{ background: item.color }" />
                    {{ item.label }} ({{ item.count }})
                  </span>
                </div>
                <div class="vg-row">
                  <button type="button" class="btn btn-sm" @click="zoomGraphOut">−</button>
                  <span class="vg-muted mono">{{ Math.round(graphZoom * 100) }}%</span>
                  <button type="button" class="btn btn-sm" @click="zoomGraphIn">+</button>
                  <button type="button" class="btn btn-sm" @click="resetGraphViewport">重置</button>
                  <button
                    v-if="graphResult && graphResult.columns.length > 0"
                    type="button"
                    class="btn btn-sm"
                    @click="openGraphRowsInGrid"
                  >
                    在结果网格打开
                  </button>
                </div>
              </div>

              <!-- Interactive Force-Directed SVG Canvas -->
              <div
                v-if="graphViewMode === 'canvas'"
                class="vg-graph-canvas-wrap"
                :class="{ panning: isGraphPanning }"
                @wheel="onGraphWheel"
                @mousedown="onGraphMouseDown"
                @mousemove="onGraphMouseMove"
                @mouseup="stopGraphPanning"
                @mouseleave="stopGraphPanning"
              >
                <svg
                  v-if="graphLayout.nodes.length > 0"
                  :viewBox="`0 0 ${GRAPH_W} ${GRAPH_H}`"
                  class="vg-graph-svg"
                  role="img"
                  aria-label="图数据库力导向节点关系拓扑画布"
                >
                  <defs>
                    <marker
                      id="vg-arrow-head"
                      viewBox="0 0 10 10"
                      refX="22"
                      refY="5"
                      markerWidth="6"
                      markerHeight="6"
                      orient="auto-start-reverse"
                    >
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--text-muted)" />
                    </marker>
                    <marker
                      id="vg-arrow-active"
                      viewBox="0 0 10 10"
                      refX="22"
                      refY="5"
                      markerWidth="6"
                      markerHeight="6"
                      orient="auto-start-reverse"
                    >
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--accent)" />
                    </marker>
                  </defs>

                  <g :transform="graphTransformAttr">
                    <!-- Edges -->
                    <g v-for="edge in graphLayout.edges" :key="edge.id">
                      <path
                        :d="`M ${edge.x1} ${edge.y1} Q ${edge.mx} ${edge.my} ${edge.x2} ${edge.y2}`"
                        class="vg-graph-edge"
                        :class="{
                          active:
                            selectedGraphNodeId === edge.source ||
                            selectedGraphNodeId === edge.target,
                        }"
                        :marker-end="
                          selectedGraphNodeId === edge.source ||
                          selectedGraphNodeId === edge.target
                            ? 'url(#vg-arrow-active)'
                            : 'url(#vg-arrow-head)'
                        "
                      />
                      <rect
                        :x="edge.mx - 34"
                        :y="edge.my - 9"
                        width="68"
                        height="16"
                        rx="4"
                        class="vg-edge-pill-bg"
                      />
                      <text
                        :x="edge.mx"
                        :y="edge.my + 2.5"
                        text-anchor="middle"
                        class="vg-edge-pill-txt"
                      >
                        {{
                          edge.relationType.length > 11
                            ? `${edge.relationType.slice(0, 10)}…`
                            : edge.relationType
                        }}
                      </text>
                    </g>

                    <!-- Nodes -->
                    <g
                      v-for="node in graphLayout.nodes"
                      :key="node.id"
                      class="vg-graph-node"
                      :class="{
                        selected: selectedGraphNodeId === node.id,
                        dimmed:
                          Boolean(selectedGraphNodeId) && !connectedNodeIds.has(node.id),
                      }"
                      @click.stop="selectGraphNode(node.id)"
                    >
                      <circle
                        v-if="selectedGraphNodeId === node.id"
                        :cx="node.x"
                        :cy="node.y"
                        :r="18 + Math.min(8, node.degree * 1.5) + 5"
                        :fill="node.color"
                        fill-opacity="0.22"
                      />
                      <circle
                        :cx="node.x"
                        :cy="node.y"
                        :r="15 + Math.min(7, node.degree * 1.4)"
                        :fill="node.color"
                        stroke="var(--bg-island)"
                        stroke-width="2"
                      />
                      <text
                        :x="node.x"
                        :y="node.y + 3"
                        text-anchor="middle"
                        class="vg-node-badge-txt"
                      >
                        {{ node.primaryLabel.slice(0, 4) }}
                      </text>
                      <text
                        :x="node.x"
                        :y="node.y + 28 + Math.min(7, node.degree * 1.4)"
                        text-anchor="middle"
                        class="vg-node-caption"
                      >
                        {{
                          node.displayLabel.length > 16
                            ? `${node.displayLabel.slice(0, 16)}…`
                            : node.displayLabel
                        }}
                      </text>
                    </g>
                  </g>
                </svg>
                <div v-else class="vg-empty">
                  执行 Cypher / nGQL 查询，或点击上方「电商图谱示例 / 风控链路示例」即可交互浏览力导向拓扑图（支持拖拽平移与滚轮缩放）。
                </div>
              </div>

              <!-- Tabular Graph Results -->
              <div v-else class="vg-table-scroll" style="max-height: 410px">
                <table v-if="graphResult && graphResult.columns.length > 0" class="designer-table">
                  <thead>
                    <tr>
                      <th v-for="c in graphResult.columns" :key="`gc-${c}`">{{ c }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, idx) in graphResult.rows" :key="`gr-${idx}`">
                      <td v-for="c in graphResult.columns" :key="`grc-${idx}-${c}`" class="mono">
                        {{ formatCellValue(r[c]) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="vg-empty">暂无表格数据</div>
              </div>
            </div>

            <!-- Right Node Inspector Panel -->
            <aside class="vg-card vg-flex-col vg-inspector-pane">
              <div class="vg-section-title" style="margin-bottom: 8px">节点属性检查器</div>
              <template v-if="selectedGraphNode">
                <div class="vg-node-insp-head">
                  <strong>{{ selectedGraphNode.displayLabel }}</strong>
                  <span class="vg-muted mono">ID: {{ selectedGraphNode.id }}</span>
                </div>
                <div class="vg-row" style="margin: 6px 0 10px">
                  <span
                    v-for="lbl in selectedGraphNode.labels"
                    :key="`nl-${lbl}`"
                    class="pill pill-neutral"
                  >
                    :{{ lbl }}
                  </span>
                </div>

                <div class="vg-sub-label">属性键值 (Properties)</div>
                <div class="vg-kv-list">
                  <div
                    v-for="(val, key) in selectedGraphNode.properties"
                    :key="`np-${key}`"
                    class="vg-kv-row"
                  >
                    <span class="vg-kv-key mono">{{ key }}</span>
                    <span class="vg-kv-val mono">{{ formatCellValue(val) }}</span>
                  </div>
                  <div
                    v-if="Object.keys(selectedGraphNode.properties || {}).length === 0"
                    class="vg-muted"
                  >
                    无扩展属性
                  </div>
                </div>

                <div class="vg-sub-label" style="margin-top: 12px">
                  关联关系 ({{ selectedGraphNodeEdges.length }})
                </div>
                <div class="vg-neighbor-list">
                  <button
                    v-for="edge in selectedGraphNodeEdges"
                    :key="`ne-${edge.id}`"
                    type="button"
                    class="vg-neighbor-btn"
                    @click="selectGraphNode(edge.neighborId)"
                  >
                    <span class="vg-dir-tag">{{ edge.direction === 'out' ? '→' : '←' }}</span>
                    <span class="mono vg-rel-name">{{ edge.relationType }}</span>
                    <span class="vg-neighbor-name">{{ edge.neighborLabel }}</span>
                  </button>
                </div>
              </template>
              <div v-else class="vg-empty">点击画布中任意节点查看其标签、属性与关联邻居。</div>
            </aside>
          </div>
        </div>

        <!-- ==================== TAB 3: CLICKHOUSE DEEP OPS ==================== -->
        <div v-if="activeTab === 'clickhouse'" class="vg-stack">
          <div class="vg-card">
            <div class="vg-row vg-between">
              <div class="vg-row">
                <select v-model="chProfileId" class="field vg-sm" @change="onChProfileChanged">
                  <option value="">选择 ClickHouse 连接...</option>
                  <option v-for="c in connections" :key="c.id" :value="c.id">
                    {{ c.name }} ({{ engineKeyOfProfile(c) || 'SQL' }})
                  </option>
                </select>
                <select v-model="chDbName" class="field vg-sm" style="max-width: 170px">
                  <option value="">全部数据库</option>
                  <option v-for="d in dbsForProfile(chProfileId)" :key="d.name" :value="d.name">
                    {{ d.name }}
                  </option>
                </select>
                <input
                  v-model.number="chLimit"
                  type="number"
                  min="10"
                  max="500"
                  class="field vg-sm mono"
                  style="width: 82px"
                  title="最大采集行数"
                />
              </div>
              <div class="vg-row">
                <button type="button" class="btn btn-sm" @click="loadClickhouseSampleDemo">
                  加载演示观测
                </button>
                <button type="button" class="btn btn-sm" @click="openClickhouseDiagnosticSql">
                  发送诊断 SQL
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="chLoading"
                  @click="runClickhouseDeepOps"
                >
                  {{ chLoading ? '采集中...' : '刷新深度指标' }}
                </button>
              </div>
            </div>
            <div v-if="chError" class="status-banner-error" style="margin-top: 8px">
              {{ chError }}
            </div>
          </div>

          <!-- KPI Strip -->
          <div class="vg-kpi-grid">
            <div class="vg-kpi-card">
              <span class="vg-muted">活跃 Parts 总数</span>
              <strong class="mono">{{ chKpis.totalParts.toLocaleString() }}</strong>
              <span
                v-if="chKpis.highPressurePartitions > 0"
                class="pill pill-prod"
                style="margin-top: 4px"
              >
                {{ chKpis.highPressurePartitions }} 分区高合并压力
              </span>
            </div>
            <div class="vg-kpi-card">
              <span class="vg-muted">活跃分区总行数</span>
              <strong class="mono">{{ chKpis.totalRows.toLocaleString() }}</strong>
            </div>
            <div class="vg-kpi-card">
              <span class="vg-muted">磁盘占用总量</span>
              <strong class="mono">{{ formatByteSize(chKpis.totalBytes) }}</strong>
            </div>
            <div class="vg-kpi-card">
              <span class="vg-muted">副本同步队列 / 物化视图链路</span>
              <strong class="mono">
                {{ chKpis.replicationCount }} 队列 · {{ chKpis.mvCount }} MV
              </strong>
            </div>
          </div>

          <!-- Sub-view Switcher & Content -->
          <div class="vg-card vg-flex-col" style="flex: 1; min-height: 360px">
            <div class="vg-row vg-between" style="margin-bottom: 10px">
              <div class="vg-row">
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: chSubTab === 'parts' }"
                  @click="setChSubTab('parts')"
                >
                  system.parts 合并监控 ({{ chResult?.partsStats.length ?? 0 }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: chSubTab === 'replication' }"
                  @click="setChSubTab('replication')"
                >
                  system.replication_queue 副本队列 ({{ chResult?.replicationQueue.length ?? 0 }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: chSubTab === 'mv_dag' }"
                  @click="setChSubTab('mv_dag')"
                >
                  物化视图级联 DAG ({{ chResult?.mvPipelineEdges.length ?? 0 }})
                </button>
              </div>
              <button
                v-if="chSubTab === 'parts' && chPartsCols.length > 0"
                type="button"
                class="btn btn-sm"
                @click="openClickhousePartsInGrid"
              >
                在结果网格打开
              </button>
            </div>

            <!-- Sub-tab 1: system.parts -->
            <div v-if="chSubTab === 'parts'" class="vg-table-scroll" style="max-height: 360px">
              <table v-if="chPartsCols.length > 0" class="designer-table">
                <thead>
                  <tr>
                    <th>状态</th>
                    <th v-for="c in chPartsCols" :key="`chp-${c}`">{{ c }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(r, idx) in chResult?.partsStats ?? []" :key="`chpr-${idx}`">
                    <td>
                      <span
                        class="pill"
                        :class="isPartHighPressure(r) ? 'pill-prod' : 'pill-dev'"
                      >
                        {{ isPartHighPressure(r) ? '待合并' : '健康' }}
                      </span>
                    </td>
                    <td v-for="c in chPartsCols" :key="`chprc-${idx}-${c}`" class="mono">
                      {{
                        c.includes('bytes')
                          ? formatByteSize(r[c])
                          : formatCellValue(r[c])
                      }}
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-else class="vg-empty">
                请选择 ClickHouse 连接点击「刷新深度指标」，或点击「加载演示观测」预览。
              </div>
            </div>

            <!-- Sub-tab 2: system.replication_queue -->
            <div v-else-if="chSubTab === 'replication'" class="vg-table-scroll" style="max-height: 360px">
              <table v-if="chReplicationCols.length > 0" class="designer-table">
                <thead>
                  <tr>
                    <th v-for="c in chReplicationCols" :key="`chr-${c}`">{{ c }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="(r, idx) in chResult?.replicationQueue ?? []"
                    :key="`chrr-${idx}`"
                    :class="{ 'vg-row-danger': Boolean(r.last_exception) }"
                  >
                    <td v-for="c in chReplicationCols" :key="`chrrc-${idx}-${c}`" class="mono">
                      {{ formatCellValue(r[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-else class="vg-empty">当前无待处理副本同步队列积压。</div>
            </div>

            <!-- Sub-tab 3: Materialized View Cascade DAG SVG -->
            <div v-else class="vg-dag-wrap">
              <svg
                v-if="mvCascadeLayout.nodes.length > 0"
                :viewBox="`0 0 ${mvCascadeLayout.width} ${mvCascadeLayout.height}`"
                class="vg-dag-svg"
                role="img"
                aria-label="ClickHouse 物化视图级联链路 DAG"
              >
                <defs>
                  <marker
                    id="vg-mv-arrow"
                    viewBox="0 0 10 10"
                    refX="9"
                    refY="5"
                    markerWidth="6"
                    markerHeight="6"
                    orient="auto"
                  >
                    <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--accent)" />
                  </marker>
                </defs>

                <!-- Column Headers -->
                <text x="115" y="20" text-anchor="middle" class="vg-tier-hdr">源表 (Source Table)</text>
                <text x="410" y="20" text-anchor="middle" class="vg-tier-hdr">物化视图 (Materialized View)</text>
                <text x="705" y="20" text-anchor="middle" class="vg-tier-hdr">目标表 (Target Table)</text>

                <!-- Cascade Flow Edges -->
                <path
                  v-for="edge in mvCascadeLayout.edges"
                  :key="edge.id"
                  :d="`M ${edge.fromX} ${edge.fromY} C ${((edge.fromX + edge.toX) / 2).toFixed(1)} ${edge.fromY}, ${((edge.fromX + edge.toX) / 2).toFixed(1)} ${edge.toY}, ${edge.toX} ${edge.toY}`"
                  class="vg-mv-edge"
                  :class="{
                    highlighted:
                      hoveredMvName === edge.mvName || selectedMvName === edge.mvName,
                  }"
                  marker-end="url(#vg-mv-arrow)"
                />

                <!-- Cascade Nodes -->
                <g
                  v-for="n in mvCascadeLayout.nodes"
                  :key="n.id"
                  class="vg-dag-node-g"
                  @mouseenter="hoverMvPipeline(n.col === 1 ? n.label : null)"
                  @mouseleave="hoverMvPipeline(null)"
                  @click="selectMvPipeline(n.label)"
                >
                  <rect
                    :x="n.x - (n.col === 1 ? 94 : 88)"
                    :y="n.y - 22"
                    :width="n.col === 1 ? 188 : 176"
                    height="44"
                    rx="8"
                    class="vg-dag-rect"
                    :class="[
                      `tier-${n.col}`,
                      {
                        highlighted:
                          n.col === 1 &&
                          (hoveredMvName === n.label || selectedMvName === n.label),
                      },
                    ]"
                  />
                  <text :x="n.x" :y="n.y - 3" text-anchor="middle" class="vg-dag-title mono">
                    {{ n.label.length > 22 ? `${n.label.slice(0, 21)}…` : n.label }}
                  </text>
                  <text :x="n.x" :y="n.y + 13" text-anchor="middle" class="vg-dag-sub">
                    {{ n.sublabel }}
                  </text>
                </g>
              </svg>
              <div v-else class="vg-empty">
                当前未检测到物化视图级联关系，可点击「加载演示观测」查看 MV 级联 DAG。
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 4: COLUMN LINEAGE & BLAST RADIUS ==================== -->
        <div v-if="activeTab === 'lineage'" class="vg-stack">
          <div class="vg-card">
            <div class="vg-row vg-between" style="margin-bottom: 8px">
              <div class="vg-row">
                <span class="vg-section-title">SQL 字段级血缘与变更影响半径</span>
                <button type="button" class="btn btn-sm" @click="loadLineagePreset('cte_view')">
                  CTE + VIEW 示例
                </button>
                <button type="button" class="btn btn-sm" @click="loadLineagePreset('insert_dws')">
                  INSERT 加工示例
                </button>
                <button type="button" class="btn btn-sm" @click="loadLineagePreset('join_select')">
                  多表 JOIN 示例
                </button>
              </div>
              <div class="vg-row">
                <button type="button" class="btn btn-sm" @click="sendLineageSqlToEditor">
                  发送到编辑器
                </button>
                <button
                  v-if="lineageEdges.length > 0"
                  type="button"
                  class="btn btn-sm"
                  @click="openLineageEdgesInGrid"
                >
                  导出血缘清单
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="lineageLoading"
                  @click="runLineageAnalysis"
                >
                  {{ lineageLoading ? '分析中...' : '解析字段血缘' }}
                </button>
              </div>
            </div>

            <div class="vg-grid-3" style="margin-bottom: 8px">
              <div class="form-field">
                <label>目标视图 / 输出对象名（可选）</label>
                <input
                  v-model="lineageTargetObject"
                  class="field vg-sm mono"
                  placeholder="自动识别 VIEW/INSERT 或默认 query_output"
                />
              </div>
              <div class="form-field">
                <label>模拟变更 / 删除列 (DROP / MODIFY COLUMN 影响半径)</label>
                <input
                  v-model="lineageAlteredColumn"
                  class="field vg-sm mono"
                  placeholder="例如 orders.amount 或 amount"
                />
              </div>
              <div class="form-field">
                <label>SQL 方言</label>
                <select v-model="lineageDialect" class="field vg-sm">
                  <option value="standard">标准 SQL</option>
                  <option value="mysql">MySQL / TiDB</option>
                  <option value="postgresql">PostgreSQL</option>
                  <option value="clickhouse">ClickHouse</option>
                  <option value="oracle">Oracle / 达梦</option>
                </select>
              </div>
            </div>

            <textarea
              v-model="lineageSql"
              class="field mono vg-textarea-sm"
              rows="5"
              placeholder="粘贴 WITH CTE / CREATE VIEW / INSERT INTO ... SELECT ... 语句..."
            />

            <div v-if="lineageError" class="status-banner-error" style="margin-top: 8px">
              {{ lineageError }}
            </div>
          </div>

          <!-- Risk Summary Banner -->
          <div class="vg-risk-banner" :class="`sev-${lineageSeverity}`">
            <div class="vg-row vg-between">
              <div class="vg-row">
                <strong class="vg-risk-title">{{ severityLabelText(lineageSeverity) }}</strong>
                <span>{{ lineageSummary }}</span>
              </div>
              <div class="vg-row">
                <span class="vg-muted">引用源表：</span>
                <span
                  v-for="tbl in lineageReferencedTables"
                  :key="`rt-${tbl}`"
                  class="pill pill-neutral mono"
                >
                  {{ tbl }}
                </span>
              </div>
            </div>
            <div v-if="lineageImpactedOutputs.length > 0" class="vg-row" style="margin-top: 6px">
              <span class="vg-risk-sub">受波及下游字段 ({{ lineageImpactedOutputs.length }})：</span>
              <span
                v-for="out in lineageImpactedOutputs"
                :key="`imp-${out}`"
                class="pill pill-prod mono"
              >
                {{ out }}
              </span>
            </div>
            <div v-if="lineageWarnings.length > 0" class="vg-warning-lines">
              <div v-for="(w, idx) in lineageWarnings" :key="`lw-${idx}`" class="vg-warning-item">
                • {{ w }}
              </div>
            </div>
          </div>

          <!-- 3-Tier Column Lineage SVG DAG -->
          <div class="vg-card">
            <div class="vg-row vg-between" style="margin-bottom: 6px">
              <div class="vg-row">
                <span class="vg-section-title">三层字段级血缘与影响半径 DAG</span>
                <span class="vg-muted">
                  源表字段 → CTE / 表达式转换 → 目标输出字段（点击源表字段可模拟变更影响）
                </span>
              </div>
              <button
                v-if="selectedLineageNode && selectedLineageNode.tier === 0"
                type="button"
                class="btn btn-sm"
                @click="simulateAlterSelectedNode"
              >
                模拟变更 {{ selectedLineageNode.table }}.{{ selectedLineageNode.column }}
              </button>
            </div>

            <div class="vg-dag-wrap">
              <svg
                v-if="lineageDagNodes.length > 0"
                :viewBox="`0 0 800 ${lineageSvgHeight}`"
                class="vg-dag-svg"
                role="img"
                aria-label="三层字段级血缘 DAG 图"
              >
                <defs>
                  <marker
                    id="vg-lin-arrow"
                    viewBox="0 0 10 10"
                    refX="9"
                    refY="5"
                    markerWidth="6"
                    markerHeight="6"
                    orient="auto"
                  >
                    <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--text-muted)" />
                  </marker>
                  <marker
                    id="vg-lin-arrow-imp"
                    viewBox="0 0 10 10"
                    refX="9"
                    refY="5"
                    markerWidth="6"
                    markerHeight="6"
                    orient="auto"
                  >
                    <path d="M 0 1 L 10 5 L 0 9 z" fill="#dc2626" />
                  </marker>
                </defs>

                <text x="110" y="20" text-anchor="middle" class="vg-tier-hdr">源表字段 (Tier 0)</text>
                <text x="400" y="20" text-anchor="middle" class="vg-tier-hdr">CTE / 表达式转换 (Tier 1)</text>
                <text x="690" y="20" text-anchor="middle" class="vg-tier-hdr">目标输出字段 (Tier 2)</text>

                <!-- Lineage Edges -->
                <path
                  v-for="edge in lineageDagEdges"
                  :key="edge.id"
                  :d="buildLineageEdgePath(edge)"
                  class="vg-lin-edge"
                  :class="{ impacted: edge.impacted }"
                  :marker-end="edge.impacted ? 'url(#vg-lin-arrow-imp)' : 'url(#vg-lin-arrow)'"
                />

                <!-- Lineage Nodes -->
                <g
                  v-for="node in lineageDagNodes"
                  :key="node.id"
                  class="vg-dag-node-g"
                  @click="selectLineageNode(node.id)"
                >
                  <rect
                    :x="node.x - 86"
                    :y="node.y - 21"
                    width="172"
                    height="42"
                    rx="7"
                    class="vg-dag-rect"
                    :class="[
                      `tier-${node.tier}`,
                      {
                        impacted: node.impacted,
                        selected: selectedLineageNodeId === node.id,
                      },
                    ]"
                  />
                  <text :x="node.x" :y="node.y - 4" text-anchor="middle" class="vg-dag-sub mono">
                    {{ node.table.length > 22 ? `${node.table.slice(0, 21)}…` : node.table }}
                  </text>
                  <text :x="node.x" :y="node.y + 13" text-anchor="middle" class="vg-dag-title mono">
                    {{ node.column.length > 20 ? `${node.column.slice(0, 19)}…` : node.column }}
                  </text>
                </g>
              </svg>
              <div v-else class="vg-empty">点击「解析字段血缘」生成三层字段血缘拓扑图。</div>
            </div>
          </div>

          <!-- Lineage Edge Detail Table -->
          <div v-if="lineageEdges.length > 0" class="vg-card">
            <div class="vg-table-scroll" style="max-height: 260px">
              <table class="designer-table">
                <thead>
                  <tr>
                    <th>源表.字段</th>
                    <th>关系类型</th>
                    <th>目标对象.字段</th>
                    <th>转换表达式</th>
                    <th>变更影响</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="(edge, idx) in lineageEdges"
                    :key="`le-${idx}`"
                    :class="{ 'vg-row-danger': isLineageEdgeImpacted(edge) }"
                  >
                    <td class="mono">{{ edge.sourceTable }}.{{ edge.sourceColumn }}</td>
                    <td>
                      <span class="vg-kind-badge" :class="`kind-${edge.relationKind}`">
                        {{ relationKindLabel(edge.relationKind) }}
                      </span>
                    </td>
                    <td class="mono">{{ edge.targetName }}.{{ edge.targetColumn }}</td>
                    <td class="mono">{{ edge.transformExpr }}</td>
                    <td>
                      <span
                        class="pill"
                        :class="isLineageEdgeImpacted(edge) ? 'pill-prod' : 'pill-neutral'"
                      >
                        {{ isLineageEdgeImpacted(edge) ? '受波及' : '正常' }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.vg-backdrop {
  z-index: 114;
}

.vg-modal {
  width: min(1320px, 96vw);
  height: min(880px, 93dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.vg-docked-shell {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--bg-island);
  overflow: hidden;
}

.vg-docked-inner {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.vg-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-island);
  flex-wrap: wrap;
}

.vg-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.vg-badge-primary {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.vg-seg-group {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px;
  border-radius: 7px;
  background: var(--bg-control);
  border: 1px solid var(--border-subtle);
}

.vg-seg-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  border-radius: 5px;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.14s, color 0.14s;
}

.vg-seg-btn:hover {
  color: var(--text-primary);
  background: var(--bg-hover);
}

.vg-seg-btn.active {
  background: var(--bg-island);
  color: var(--accent);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.vg-close-btn {
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  width: 26px;
  height: 26px;
  border-radius: 6px;
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.vg-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.vg-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
  background: var(--bg-editor);
}

.vg-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 100%;
}

.vg-card {
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--bg-island);
  padding: 10px 12px;
}

.vg-flex-col {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.vg-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.vg-between {
  justify-content: space-between;
}

.vg-section-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.vg-sub-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 5px;
}

.vg-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.vg-sm {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
}

.vg-textarea-sm {
  width: 100%;
  font-size: 12px;
  padding: 6px 8px;
  resize: vertical;
}

.vg-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.vg-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.vg-grid-4 {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.vg-split-equal {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 0.85fr);
  gap: 10px;
}

.vg-metric-inline {
  margin-left: 8px;
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
}

.vg-pca-stage {
  flex: 1;
  min-height: 250px;
  border: 1px solid var(--border-subtle);
  border-radius: 7px;
  background: var(--bg-raised);
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
}

.vg-pca-svg {
  width: 100%;
  height: 100%;
  max-height: 310px;
}

.vg-axis-line {
  stroke: var(--border-control);
  stroke-width: 1;
  stroke-dasharray: 3 3;
}

.vg-plot-frame {
  fill: none;
  stroke: var(--border-subtle);
  stroke-width: 1;
}

.vg-axis-lbl {
  fill: var(--text-muted);
  font-size: 10px;
  font-family: var(--font-mono);
}

.vg-pca-pt-group {
  cursor: pointer;
}

.vg-pt-label {
  fill: var(--text-secondary);
  font-size: 10.5px;
  pointer-events: none;
}

.vg-inspector-bar {
  margin-top: 8px;
  padding: 6px 10px;
  border-radius: 7px;
  background: var(--bg-raised);
  border: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.vg-dot {
  width: 9px;
  height: 9px;
  border-radius: 999px;
  display: inline-block;
  flex-shrink: 0;
}

.vg-code-box {
  margin: 0;
  flex: 1;
  min-height: 165px;
  padding: 10px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  color: var(--text-primary);
  font-size: 11.5px;
  line-height: 1.5;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}

/* Graph Canvas */
.vg-graph-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 290px;
  gap: 10px;
}

.vg-graph-canvas-wrap {
  flex: 1;
  min-height: 390px;
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-raised);
  overflow: hidden;
  cursor: grab;
  display: flex;
  align-items: center;
  justify-content: center;
}

.vg-graph-canvas-wrap.panning {
  cursor: grabbing;
}

.vg-graph-svg {
  width: 100%;
  height: 410px;
  user-select: none;
}

.vg-graph-edge {
  fill: none;
  stroke: var(--border-strong);
  stroke-width: 1.5;
  transition: stroke 0.15s, stroke-width 0.15s;
}

.vg-graph-edge.active {
  stroke: var(--accent);
  stroke-width: 2.3;
}

.vg-edge-pill-bg {
  fill: var(--bg-island);
  stroke: var(--border-subtle);
  stroke-width: 1;
}

.vg-edge-pill-txt {
  fill: var(--text-secondary);
  font-size: 9px;
  font-family: var(--font-mono);
}

.vg-graph-node {
  cursor: pointer;
  transition: opacity 0.15s;
}

.vg-graph-node.dimmed {
  opacity: 0.32;
}

.vg-node-badge-txt {
  fill: #ffffff;
  font-size: 9.5px;
  font-weight: 600;
  pointer-events: none;
}

.vg-node-caption {
  fill: var(--text-primary);
  font-size: 10.5px;
  font-weight: 500;
  pointer-events: none;
}

.vg-legend-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--bg-raised);
  border: 1px solid var(--border-subtle);
  font-size: 11px;
  color: var(--text-secondary);
}

.vg-inspector-pane {
  max-height: 500px;
  overflow-y: auto;
}

.vg-node-insp-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.vg-kv-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  border: 1px solid var(--border-subtle);
  border-radius: 6px;
  padding: 6px 8px;
  background: var(--bg-raised);
}

.vg-kv-row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 11.5px;
  border-bottom: 1px dashed var(--border-subtle);
  padding-bottom: 3px;
}

.vg-kv-row:last-child {
  border-bottom: none;
  padding-bottom: 0;
}

.vg-kv-key {
  color: var(--text-secondary);
}

.vg-kv-val {
  color: var(--text-primary);
  text-align: right;
  word-break: break-all;
}

.vg-neighbor-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.vg-neighbor-btn {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  text-align: left;
  padding: 5px 8px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}

.vg-neighbor-btn:hover {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.vg-dir-tag {
  color: var(--accent);
  font-weight: 700;
}

.vg-rel-name {
  font-size: 10.5px;
  color: var(--text-secondary);
}

.vg-neighbor-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ClickHouse KPI & DAG */
.vg-kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.vg-kpi-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--bg-island);
}

.vg-kpi-card strong {
  font-size: 16px;
  color: var(--text-primary);
}

.vg-dag-wrap {
  width: 100%;
  overflow-x: auto;
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-raised);
  padding: 8px;
}

.vg-dag-svg {
  width: 100%;
  min-width: 680px;
  height: auto;
  display: block;
}

.vg-tier-hdr {
  fill: var(--text-muted);
  font-size: 11px;
  font-weight: 600;
}

.vg-mv-edge {
  fill: none;
  stroke: var(--border-strong);
  stroke-width: 1.8;
}

.vg-mv-edge.highlighted {
  stroke: var(--accent);
  stroke-width: 2.8;
}

.vg-lin-edge {
  fill: none;
  stroke: var(--border-strong);
  stroke-width: 1.6;
}

.vg-lin-edge.impacted {
  stroke: #dc2626;
  stroke-width: 2.6;
}

.vg-dag-node-g {
  cursor: pointer;
}

.vg-dag-rect {
  fill: var(--bg-island);
  stroke: var(--border-control);
  stroke-width: 1.4;
}

.vg-dag-rect.tier-0 {
  stroke: #3871e1;
}

.vg-dag-rect.tier-1 {
  stroke: #8b5cf6;
}

.vg-dag-rect.tier-2 {
  stroke: #10b981;
}

.vg-dag-rect.highlighted,
.vg-dag-rect.selected {
  stroke-width: 2.4;
  fill: var(--accent-soft);
}

.vg-dag-rect.impacted {
  fill: var(--prod-bg);
  stroke: #dc2626;
  stroke-width: 2.4;
}

.vg-dag-title {
  fill: var(--text-primary);
  font-size: 11px;
  font-weight: 600;
}

.vg-dag-sub {
  fill: var(--text-muted);
  font-size: 9.5px;
}

/* Lineage Risk Banner & Badges */
.vg-risk-banner {
  border-radius: 9px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  background: var(--bg-island);
  font-size: 12px;
}

.vg-risk-banner.sev-none {
  border-color: var(--dev);
  background: var(--dev-bg);
}

.vg-risk-banner.sev-low {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.vg-risk-banner.sev-medium {
  border-color: var(--test);
  background: var(--test-bg);
}

.vg-risk-banner.sev-high {
  border-color: var(--prod);
  background: var(--prod-bg);
}

.vg-risk-title {
  font-size: 12.5px;
}

.vg-risk-sub {
  font-weight: 600;
  color: var(--text-primary);
}

.vg-warning-lines {
  margin-top: 6px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.vg-kind-badge {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
}

.vg-kind-badge.kind-direct {
  background: var(--dev-bg);
  color: var(--dev);
}

.vg-kind-badge.kind-expression {
  background: var(--test-bg);
  color: var(--test);
}

.vg-kind-badge.kind-aggregate {
  background: var(--prod-bg);
  color: var(--prod);
}

.vg-kind-badge.kind-cte {
  background: var(--accent-soft);
  color: var(--accent);
}

.vg-row-danger td {
  background: var(--prod-bg);
}

.vg-table-scroll {
  width: 100%;
  overflow: auto;
  max-height: 300px;
}

.vg-empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12px;
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 980px) {
  .vg-grid-4,
  .vg-grid-3,
  .vg-grid-2,
  .vg-split-equal,
  .vg-graph-split,
  .vg-kpi-grid {
    grid-template-columns: 1fr;
  }
}
</style>
