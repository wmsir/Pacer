<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';
import {
  duckdbQueryLocalFile,
  duckdbQueryMultiFiles,
  esQueryEndpoint,
  isNativeRuntime,
  mongoAggregate,
  mongoFindDocuments,
  mongoGridfsList,
  mongoListCollections,
  mongoListIndexes,
  mongoMutateDocument,
  mongoWatchChangesPoll,
  pickDataImportFile,
  type ConnectionProfile,
  type DatabaseMeta,
  type MongoCollectionInfoDto,
  type MongoGridFsFileDto,
} from '../api/ipc';
import { flattenJsonTree } from '../utils/redisVisual';
import {
  downloadTextFile,
  getEngineDisplayName,
  isConnectionProfileReadOnly,
} from '../utils/sqlTools';
import {
  MONGO_AGG_STAGE_LIBRARY,
  analyzeMongoCollectionSchema,
  buildMongoStagePreviewPipeline,
  type MongoCollectionSchemaAnalysis,
} from '../utils/competitorStudioTools';

type StudioMode = 'mongodb' | 'duckdb' | 'elasticsearch';
type MongoSubTab = 'documents' | 'aggregate' | 'schema' | 'indexes' | 'gridfs' | 'changes';
type DocViewMode = 'json' | 'tree' | 'table';
type AggOperator = '$match' | '$group' | '$sort' | '$project' | '$limit' | '$unwind' | '$lookup';

interface AggStageItem {
  id: string;
  operator: AggOperator;
  enabled: boolean;
  bodyJson: string;
}

interface EsIndexSummary {
  index: string;
  health: string;
  status: string;
  docsCount: string;
  storeSize: string;
}

const props = defineProps<{
  profile?: ConnectionProfile | null;
  dbName?: string;
  databases?: DatabaseMeta[];
  initialMode?: StudioMode;
}>();

const emit = defineEmits<{
  (e: 'update:dbName', db: string): void;
  (e: 'switch-to-console'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'copy-text', text: string): void;
}>();

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mongodb';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mongodb';
}

function detectDefaultMode(): StudioMode {
  if (props.initialMode) return props.initialMode;
  const eng = engineKeyOfProfile(props.profile).toLowerCase();
  if (eng.includes('elastic') || eng.includes('opensearch')) return 'elasticsearch';
  if (eng.includes('duck')) return 'duckdb';
  return 'mongodb';
}

const activeMode = ref<StudioMode>(detectDefaultMode());
const isReadOnly = computed(() => isConnectionProfileReadOnly(props.profile));

// ==================== 1. MongoDB State ====================
const mongoDb = ref(props.dbName || 'admin');
const mongoSubTab = ref<MongoSubTab>('documents');
const collectionFilter = ref('');
const collections = ref<MongoCollectionInfoDto[]>([]);
const collectionsLoading = ref(false);
const selectedCollection = ref('');

const filterJson = ref('{}');
const sortJson = ref('{}');
const projectionJson = ref('{}');
const skipNum = ref(0);
const limitNum = ref(50);

const docsLoading = ref(false);
const docsError = ref('');
const docs = ref<Record<string, unknown>[]>([]);
const totalEstimated = ref(0);
const lastDurationMs = ref(0);
const docViewMode = ref<DocViewMode>('json');
const expandedTreePaths = ref<Set<string>>(new Set(['$']));
const treeSearch = ref('');

// Document Editor Modal
const docModal = reactive<{
  open: boolean;
  mode: 'insert' | 'edit';
  filterJson: string;
  bodyText: string;
  saving: boolean;
  error: string;
}>({
  open: false,
  mode: 'insert',
  filterJson: '',
  bodyText: '{\n  \n}',
  saving: false,
  error: '',
});

const pendingDeleteDocIdx = ref<number | null>(null);

// Aggregation Pipeline Builder
const AGG_STAGE_TEMPLATES: Record<AggOperator, string> = {
  $match: '{\n  "status": "ACTIVE"\n}',
  $group: '{\n  "_id": "$category",\n  "count": { "$sum": 1 }\n}',
  $sort: '{\n  "count": -1\n}',
  $project: '{\n  "_id": 1,\n  "count": 1\n}',
  $limit: '50',
  $unwind: '"$tags"',
  $lookup: '{\n  "from": "other_collection",\n  "localField": "refId",\n  "foreignField": "_id",\n  "as": "joined"\n}',
};

const aggStages = ref<AggStageItem[]>([
  { id: 'st-1', operator: '$match', enabled: true, bodyJson: '{}' },
  { id: 'st-2', operator: '$limit', enabled: true, bodyJson: '50' },
]);
const aggRunning = ref(false);
const aggError = ref('');
const aggResults = ref<Record<string, unknown>[]>([]);
const aggDurationMs = ref(0);
const aggViewMode = ref<DocViewMode>('json');

// Polish #8: Stage-by-Stage Intermediate Output Previews (Compass-grade)
interface StagePreviewState {
  loading: boolean;
  error: string;
  docs: Record<string, unknown>[];
  durationMs: number;
  expanded: boolean;
}
const stagePreviews = reactive<Record<string, StagePreviewState>>({});
const autoPreviewingStages = ref(false);

// Polish #8: Collection Schema Field Type Distribution Sampler
const schemaSampleSize = ref(100);
const schemaLoading = ref(false);
const schemaError = ref('');
const schemaSearch = ref('');
const schemaAnalysis = ref<MongoCollectionSchemaAnalysis | null>(null);

const BSON_TYPE_COLORS: Record<string, string> = {
  String: '#3574f0',
  Int32: '#10b981',
  Int64: '#059669',
  Double: '#14b8a6',
  Decimal128: '#0d9488',
  Boolean: '#8b5cf6',
  ObjectId: '#f59e0b',
  ISODate: '#ec4899',
  Object: '#6366f1',
  Array: '#06b6d4',
  Null: '#9ca3af',
};

function bsonColorOf(bType: string): string {
  return BSON_TYPE_COLORS[bType] || '#64748b';
}

const filteredSchemaFields = computed(() => {
  const fields = schemaAnalysis.value?.fields ?? [];
  const q = schemaSearch.value.trim().toLowerCase();
  if (!q) return fields;
  return fields.filter(
    (f) =>
      f.path.toLowerCase().includes(q) ||
      f.types.some((t) => t.bsonType.toLowerCase().includes(q)),
  );
});

function stageTemplateMeta(op: AggOperator) {
  return MONGO_AGG_STAGE_LIBRARY.find((t) => t.operator === op);
}

function applyStagePreset(stage: AggStageItem, body: string) {
  stage.bodyJson = body;
}

async function previewUpToAggStage(stageIdx: number) {
  if (!props.profile || !selectedCollection.value) return;
  const stage = aggStages.value[stageIdx];
  if (!stage) return;
  const built = buildMongoStagePreviewPipeline(aggStages.value, stageIdx, 10);
  if (!stagePreviews[stage.id]) {
    stagePreviews[stage.id] = { loading: false, error: '', docs: [], durationMs: 0, expanded: true };
  }
  const slot = stagePreviews[stage.id];
  slot.expanded = true;
  if (!built.ok) {
    slot.error = built.error || '阶段语法错误';
    slot.docs = [];
    return;
  }
  slot.loading = true;
  slot.error = '';
  try {
    const res = await mongoAggregate(
      props.profile.id,
      mongoDb.value,
      selectedCollection.value,
      built.pipelineJson,
    );
    slot.docs = res.documents.slice(0, 10);
    slot.durationMs = res.durationMs;
  } catch (err) {
    slot.error = `阶段预览失败：${String(err)}`;
  } finally {
    slot.loading = false;
  }
}

async function previewAllAggStagesSequentially() {
  if (!props.profile || !selectedCollection.value) return;
  autoPreviewingStages.value = true;
  try {
    for (let i = 0; i < aggStages.value.length; i += 1) {
      if (aggStages.value[i].enabled) {
        await previewUpToAggStage(i);
      }
    }
    emit('notify', '已完成全部启用的聚合阶段前 10 条中间结果预览');
  } finally {
    autoPreviewingStages.value = false;
  }
}

async function runSchemaSampling(useLoadedDocsOnly = false) {
  schemaError.value = '';
  if (useLoadedDocsOnly) {
    if (docs.value.length === 0) {
      schemaError.value = '当前列表暂无已加载文档，请先点击「在线采样分析 Schema」';
      return;
    }
    schemaAnalysis.value = analyzeMongoCollectionSchema(docs.value);
    return;
  }
  if (!props.profile || !selectedCollection.value) {
    schemaError.value = '请先选择 MongoDB 数据源与集合';
    return;
  }
  schemaLoading.value = true;
  try {
    const res = await mongoFindDocuments({
      profileId: props.profile.id,
      dbName: mongoDb.value,
      collection: selectedCollection.value,
      filterJson: '{}',
      sortJson: '{"_id": -1}',
      projectionJson: '{}',
      skip: 0,
      limit: Math.max(10, Math.min(1000, Number(schemaSampleSize.value) || 100)),
    });
    schemaAnalysis.value = analyzeMongoCollectionSchema(res.documents);
    emit(
      'notify',
      `已完成 ${selectedCollection.value} Schema 采样：${schemaAnalysis.value.sampledDocs} 篇文档，${schemaAnalysis.value.totalFields} 个字段路径`,
    );
  } catch (err) {
    schemaError.value = `采样分析集合 Schema 失败：${String(err)}`;
  } finally {
    schemaLoading.value = false;
  }
}

function filterDocsBySchemaSample(fieldPath: string, sampleVal: string) {
  const cleanField = fieldPath.replace(/\[\]/g, '');
  const numeric = /^-?\d+(\.\d+)?$/.test(sampleVal) ? Number(sampleVal) : null;
  const val = sampleVal === 'null' ? null : sampleVal === 'true' ? true : sampleVal === 'false' ? false : numeric !== null ? numeric : sampleVal;
  filterJson.value = JSON.stringify({ [cleanField]: val });
  mongoSubTab.value = 'documents';
  void runMongoFind(true);
}

// Indexes
const indexesLoading = ref(false);
const indexesError = ref('');
const indexes = ref<Array<{ name: string; key: Record<string, unknown>; unique: boolean }>>([]);
const newIndexSpec = ref('{"createdAt": -1}');
const newIndexName = ref('');
const creatingIndex = ref(false);

// GridFS Files
const gridfsBucket = ref('fs');
const gridfsLimit = ref(100);
const gridfsFilter = ref('');
const gridfsLoading = ref(false);
const gridfsError = ref('');
const gridfsFiles = ref<MongoGridFsFileDto[]>([]);

const filteredGridfsFiles = computed(() => {
  const q = gridfsFilter.value.trim().toLowerCase();
  if (!q) return gridfsFiles.value;
  return gridfsFiles.value.filter(
    (f) =>
      f.filename.toLowerCase().includes(q) ||
      (f.contentType ?? '').toLowerCase().includes(q) ||
      f.id.toLowerCase().includes(q),
  );
});

// Change Streams Polling
const changesScope = ref<'collection' | 'db'>('collection');
const changesLimit = ref(50);
const changesLoading = ref(false);
const changesError = ref('');
const changeEvents = ref<Array<Record<string, unknown>>>([]);
const changesAutoPoll = ref(false);
let changesPollTimer: ReturnType<typeof setInterval> | null = null;

const filteredCollections = computed(() => {
  const q = collectionFilter.value.trim().toLowerCase();
  if (!q) return collections.value;
  return collections.value.filter((c) => c.name.toLowerCase().includes(q));
});

const flatTableColumns = computed(() => {
  const cols = new Set<string>();
  for (const d of docs.value.slice(0, 100)) {
    for (const k of Object.keys(d)) cols.add(k);
  }
  const arr = Array.from(cols);
  arr.sort((a, b) => (a === '_id' ? -1 : b === '_id' ? 1 : a.localeCompare(b)));
  return arr;
});

const aggTableColumns = computed(() => {
  const cols = new Set<string>();
  for (const d of aggResults.value.slice(0, 100)) {
    for (const k of Object.keys(d)) cols.add(k);
  }
  return Array.from(cols);
});

const docsTreeRows = computed(() =>
  flattenJsonTree(docs.value, expandedTreePaths.value, treeSearch.value, 1800),
);

const aggTreeRows = computed(() =>
  flattenJsonTree(aggResults.value, expandedTreePaths.value, '', 1800),
);

const compiledPipeline = computed<{ ok: boolean; json: string; error?: string }>(() => {
  try {
    const stages = aggStages.value
      .filter((s) => s.enabled)
      .map((s) => {
        const parsed = JSON.parse(s.bodyJson);
        return { [s.operator]: parsed };
      });
    return { ok: true, json: JSON.stringify(stages, null, 2) };
  } catch (err) {
    return { ok: false, json: '[]', error: err instanceof Error ? err.message : String(err) };
  }
});

function toggleTreePath(path: string) {
  const next = new Set(expandedTreePaths.value);
  if (next.has(path)) next.delete(path);
  else next.add(path);
  expandedTreePaths.value = next;
}

function formatCellShort(val: unknown): string {
  if (val === null || val === undefined) return 'null';
  if (typeof val === 'object') {
    const s = JSON.stringify(val);
    return s.length > 90 ? `${s.slice(0, 87)}...` : s;
  }
  const s = String(val);
  return s.length > 90 ? `${s.slice(0, 87)}...` : s;
}

async function loadMongoCollections() {
  if (!props.profile) return;
  collectionsLoading.value = true;
  docsError.value = '';
  try {
    const list = await mongoListCollections(props.profile.id, mongoDb.value);
    collections.value = list;
    if (list.length > 0 && !list.some((c) => c.name === selectedCollection.value)) {
      selectedCollection.value = list[0].name;
      await runMongoFind(true);
    }
  } catch (err) {
    docsError.value = `加载集合列表失败：${String(err)}`;
  } finally {
    collectionsLoading.value = false;
  }
}

async function selectCollection(name: string) {
  selectedCollection.value = name;
  skipNum.value = 0;
  pendingDeleteDocIdx.value = null;
  if (mongoSubTab.value === 'indexes') {
    await loadMongoIndexes();
  } else if (mongoSubTab.value === 'documents') {
    await runMongoFind(true);
  }
}

async function runMongoFind(resetSkip = false) {
  if (!props.profile || !selectedCollection.value) return;
  if (resetSkip) skipNum.value = 0;
  docsLoading.value = true;
  docsError.value = '';
  pendingDeleteDocIdx.value = null;
  try {
    const res = await mongoFindDocuments({
      profileId: props.profile.id,
      dbName: mongoDb.value,
      collection: selectedCollection.value,
      filterJson: filterJson.value.trim() || '{}',
      sortJson: sortJson.value.trim() || '{}',
      projectionJson: projectionJson.value.trim() || '{}',
      skip: Math.max(0, Math.floor(skipNum.value || 0)),
      limit: Math.max(1, Math.min(1000, Math.floor(limitNum.value || 50))),
    });
    docs.value = res.documents;
    totalEstimated.value = res.totalEstimated;
    lastDurationMs.value = res.durationMs;
    expandedTreePaths.value = new Set(['$', '$.[0]']);
  } catch (err) {
    docsError.value = `查询文档失败：${String(err)}`;
  } finally {
    docsLoading.value = false;
  }
}

function paginateMongo(delta: number) {
  const step = Math.max(1, Math.floor(limitNum.value || 50));
  skipNum.value = Math.max(0, skipNum.value + delta * step);
  void runMongoFind(false);
}

function openInsertDocModal() {
  docModal.open = true;
  docModal.mode = 'insert';
  docModal.filterJson = '';
  docModal.bodyText = '{\n  "name": "",\n  "createdAt": "' + new Date().toISOString() + '"\n}';
  docModal.error = '';
}

function openEditDocModal(doc: Record<string, unknown>) {
  docModal.open = true;
  docModal.mode = 'edit';
  docModal.filterJson = JSON.stringify({ _id: doc._id });
  docModal.bodyText = JSON.stringify(doc, null, 2);
  docModal.error = '';
}

function formatDocModalJson() {
  try {
    docModal.bodyText = JSON.stringify(JSON.parse(docModal.bodyText), null, 2);
    docModal.error = '';
  } catch (err) {
    docModal.error = `JSON 语法错误：${err instanceof Error ? err.message : String(err)}`;
  }
}

async function saveDocModal() {
  if (!props.profile || !selectedCollection.value) return;
  let parsed: Record<string, unknown>;
  try {
    const raw = JSON.parse(docModal.bodyText);
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
      docModal.error = '文档内容必须是 JSON 对象 {...}';
      return;
    }
    parsed = raw as Record<string, unknown>;
  } catch (err) {
    docModal.error = `JSON 格式错误：${err instanceof Error ? err.message : String(err)}`;
    return;
  }

  docModal.saving = true;
  docModal.error = '';
  try {
    if (docModal.mode === 'insert') {
      const res = await mongoMutateDocument({
        profileId: props.profile.id,
        dbName: mongoDb.value,
        collection: selectedCollection.value,
        action: 'insert_one',
        documentJson: JSON.stringify(parsed),
      });
      if (!res.ok) throw new Error(res.message);
      emit('notify', `文档新增成功（${res.message || '1 条'}）`);
    } else {
      const clone = { ...parsed };
      delete clone._id;
      const res = await mongoMutateDocument({
        profileId: props.profile.id,
        dbName: mongoDb.value,
        collection: selectedCollection.value,
        action: 'update_one',
        filterJson: docModal.filterJson,
        documentJson: JSON.stringify({ $set: clone }),
      });
      if (!res.ok) throw new Error(res.message);
      emit('notify', `文档更新成功（影响 ${res.affected} 条）`);
    }
    docModal.open = false;
    await runMongoFind(false);
  } catch (err) {
    docModal.error = String(err);
  } finally {
    docModal.saving = false;
  }
}

async function confirmDeleteDoc(doc: Record<string, unknown>) {
  if (!props.profile || !selectedCollection.value) return;
  try {
    const filter = doc._id !== undefined ? { _id: doc._id } : doc;
    const res = await mongoMutateDocument({
      profileId: props.profile.id,
      dbName: mongoDb.value,
      collection: selectedCollection.value,
      action: 'delete_one',
      filterJson: JSON.stringify(filter),
    });
    if (!res.ok) throw new Error(res.message);
    pendingDeleteDocIdx.value = null;
    emit('notify', `已删除文档（影响 ${res.affected} 条）`);
    await runMongoFind(false);
  } catch (err) {
    docsError.value = `删除文档失败：${String(err)}`;
  }
}

function addAggStage(op: AggOperator) {
  aggStages.value.push({
    id: `st-${Date.now().toString(36)}-${aggStages.value.length}`,
    operator: op,
    enabled: true,
    bodyJson: AGG_STAGE_TEMPLATES[op],
  });
}

function moveAggStage(idx: number, delta: number) {
  const next = idx + delta;
  if (next < 0 || next >= aggStages.value.length) return;
  const arr = [...aggStages.value];
  const [item] = arr.splice(idx, 1);
  arr.splice(next, 0, item);
  aggStages.value = arr;
}

function removeAggStage(idx: number) {
  aggStages.value.splice(idx, 1);
}

function onAggOpChange(stage: AggStageItem, op: AggOperator) {
  stage.operator = op;
  stage.bodyJson = AGG_STAGE_TEMPLATES[op];
}

async function runMongoAggregation() {
  if (!props.profile || !selectedCollection.value) return;
  if (!compiledPipeline.value.ok) {
    aggError.value = `聚合阶段 JSON 无效：${compiledPipeline.value.error}`;
    return;
  }
  aggRunning.value = true;
  aggError.value = '';
  try {
    const res = await mongoAggregate(
      props.profile.id,
      mongoDb.value,
      selectedCollection.value,
      compiledPipeline.value.json,
    );
    aggResults.value = res.documents;
    aggDurationMs.value = res.durationMs;
  } catch (err) {
    aggError.value = `执行聚合管道失败：${String(err)}`;
  } finally {
    aggRunning.value = false;
  }
}

async function loadMongoIndexes() {
  if (!props.profile || !selectedCollection.value) return;
  indexesLoading.value = true;
  indexesError.value = '';
  try {
    indexes.value = await mongoListIndexes(
      props.profile.id,
      mongoDb.value,
      selectedCollection.value,
    );
  } catch (err) {
    indexesError.value = `加载索引列表失败：${String(err)}`;
  } finally {
    indexesLoading.value = false;
  }
}

async function createMongoIndex() {
  if (!props.profile || !selectedCollection.value) return;
  try {
    JSON.parse(newIndexSpec.value);
  } catch (err) {
    indexesError.value = `索引键 JSON 无效：${err instanceof Error ? err.message : String(err)}`;
    return;
  }
  creatingIndex.value = true;
  indexesError.value = '';
  try {
    const res = await mongoMutateDocument({
      profileId: props.profile.id,
      dbName: mongoDb.value,
      collection: selectedCollection.value,
      action: 'create_index',
      indexSpecJson: newIndexSpec.value.trim(),
      indexName: newIndexName.value.trim() || undefined,
    });
    if (!res.ok) throw new Error(res.message);
    newIndexName.value = '';
    emit('notify', 'MongoDB 索引创建成功');
    await loadMongoIndexes();
  } catch (err) {
    indexesError.value = `创建索引失败：${String(err)}`;
  } finally {
    creatingIndex.value = false;
  }
}

async function dropMongoIndex(indexName: string) {
  if (!props.profile || !selectedCollection.value || indexName === '_id_') return;
  try {
    const res = await mongoMutateDocument({
      profileId: props.profile.id,
      dbName: mongoDb.value,
      collection: selectedCollection.value,
      action: 'drop_index',
      indexName,
    });
    if (!res.ok) throw new Error(res.message);
    emit('notify', `已删除索引 ${indexName}`);
    await loadMongoIndexes();
  } catch (err) {
    indexesError.value = `删除索引失败：${String(err)}`;
  }
}

function formatGridfsBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

async function loadMongoGridfsFiles() {
  if (!props.profile) {
    gridfsError.value = '请先选择 MongoDB 数据源';
    return;
  }
  gridfsLoading.value = true;
  gridfsError.value = '';
  try {
    gridfsFiles.value = await mongoGridfsList(
      props.profile.id,
      mongoDb.value,
      gridfsBucket.value.trim() || 'fs',
      Math.max(1, Math.min(500, Math.floor(gridfsLimit.value || 100))),
    );
  } catch (err) {
    gridfsError.value = `加载 GridFS 文件列表失败：${String(err)}`;
  } finally {
    gridfsLoading.value = false;
  }
}

async function pollMongoChanges() {
  if (!props.profile) {
    changesError.value = '请先选择 MongoDB 数据源';
    return;
  }
  changesLoading.value = true;
  changesError.value = '';
  try {
    const colArg =
      changesScope.value === 'collection' && selectedCollection.value
        ? selectedCollection.value
        : null;
    changeEvents.value = await mongoWatchChangesPoll(
      props.profile.id,
      mongoDb.value,
      colArg,
      Math.max(1, Math.min(200, Math.floor(changesLimit.value || 50))),
    );
  } catch (err) {
    changesError.value = `拉取变更流事件失败：${String(err)}`;
  } finally {
    changesLoading.value = false;
  }
}

function stopChangesAutoPoll() {
  if (changesPollTimer) {
    clearInterval(changesPollTimer);
    changesPollTimer = null;
  }
}

function toggleChangesAutoPoll(enabled: boolean) {
  changesAutoPoll.value = enabled;
  stopChangesAutoPoll();
  if (enabled) {
    void pollMongoChanges();
    changesPollTimer = setInterval(() => {
      if (activeMode.value === 'mongodb' && mongoSubTab.value === 'changes') {
        void pollMongoChanges();
      }
    }, 5000);
  }
}

// ==================== 2. DuckDB Local File Analytics (Single & Multi-File Cross-JOIN) ====================
interface DuckFileEntry {
  path: string;
  alias: string;
  ext: string;
}

const duckFilePath = ref('');
const duckFiles = ref<DuckFileEntry[]>([]);
const duckSql = ref('SELECT * FROM data LIMIT 100;');
const duckLimit = ref(500);
const duckRunning = ref(false);
const duckError = ref('');
const duckResult = ref<{
  columns: string[];
  rows: Record<string, unknown>[];
  durationMs: number;
  engineUsed: string;
} | null>(null);

function extractFileExt(p: string): string {
  const m = /\.([A-Za-z0-9]+)$/.exec(p.trim());
  return m ? m[1].toUpperCase() : 'FILE';
}

function sanitizeDuckAlias(filePath: string, existingAliases: string[]): string {
  const fileName = filePath.split(/[/\\]/).pop() || 'data';
  const stem = fileName.replace(/\.[^.]+$/, '');
  let base = stem
    .toLowerCase()
    .replace(/[^a-z0-9_]+/g, '_')
    .replace(/^_+|_+$/g, '');
  if (!base || /^\d/.test(base)) base = `t_${base || 'file'}`;
  const used = new Set(existingAliases.map((a) => a.toLowerCase()));
  if (!used.has(base)) return base;
  let seq = 2;
  while (used.has(`${base}_${seq}`)) seq += 1;
  return `${base}_${seq}`;
}

function addDuckPathToList(rawPath: string) {
  const cleaned = rawPath.trim();
  if (!cleaned) return;
  if (duckFiles.value.some((f) => f.path === cleaned)) {
    emit('notify', '该本地文件已在多文件分析列表中');
    return;
  }
  const alias = sanitizeDuckAlias(
    cleaned,
    duckFiles.value.map((f) => f.alias),
  );
  duckFiles.value.push({ path: cleaned, alias, ext: extractFileExt(cleaned) });
  duckFilePath.value = cleaned;
  if (duckFiles.value.length === 2 && duckSql.value.trim() === 'SELECT * FROM data LIMIT 100;') {
    applyDuckTemplate('join');
  }
}

function removeDuckFile(idx: number) {
  duckFiles.value.splice(idx, 1);
  if (duckFiles.value.length === 1) {
    duckFilePath.value = duckFiles.value[0].path;
  }
}

function insertDuckJoinSnippet(alias: string) {
  const current = duckSql.value.trim().replace(/;+\s*$/, '');
  if (!current || current === 'SELECT * FROM data LIMIT 100;') {
    duckSql.value = `SELECT * FROM ${alias} LIMIT 100;`;
    return;
  }
  const firstAlias = duckFiles.value[0]?.alias || 'data';
  const snippet = `\nINNER JOIN ${alias} ON ${firstAlias}.id = ${alias}.id`;
  const limitIdx = current.search(/\bLIMIT\b/i);
  if (limitIdx > 0) {
    duckSql.value = `${current.slice(0, limitIdx).trimEnd()}${snippet}\n${current.slice(limitIdx)};`;
  } else {
    duckSql.value = `${current}${snippet};`;
  }
}

const duckFileExt = computed(() => extractFileExt(duckFilePath.value));

async function pickDuckLocalFile() {
  if (!isNativeRuntime()) {
    emit('notify', '请在桌面端选择本地 Parquet / CSV / JSON / XLSX 文件');
    return;
  }
  try {
    const picked = await pickDataImportFile();
    if (picked) {
      addDuckPathToList(picked);
    }
  } catch (err) {
    duckError.value = String(err);
  }
}

function applyDuckTemplate(kind: 'preview' | 'count' | 'schema' | 'groupby' | 'join') {
  const primaryAlias = duckFiles.value.length >= 2 ? duckFiles.value[0].alias : 'data';
  if (kind === 'preview') duckSql.value = `SELECT * FROM ${primaryAlias} LIMIT 100;`;
  else if (kind === 'count') duckSql.value = `SELECT COUNT(*) AS total_rows FROM ${primaryAlias};`;
  else if (kind === 'schema') duckSql.value = `DESCRIBE SELECT * FROM ${primaryAlias};`;
  else if (kind === 'join' && duckFiles.value.length >= 2) {
    const a = duckFiles.value[0].alias;
    const b = duckFiles.value[1].alias;
    duckSql.value = `SELECT a.*, b.*\nFROM ${a} a\nINNER JOIN ${b} b ON a.id = b.id\nLIMIT 100;`;
  } else {
    duckSql.value = `SELECT 1 AS group_key, COUNT(*) AS cnt FROM ${primaryAlias} GROUP BY 1 LIMIT 50;`;
  }
}

async function runDuckQuery() {
  const activePaths =
    duckFiles.value.length > 0
      ? duckFiles.value.map((f) => f.path)
      : duckFilePath.value.trim()
        ? [duckFilePath.value.trim()]
        : [];
  if (activePaths.length === 0) {
    duckError.value = '请先添加或输入本地 Parquet / CSV / JSON / XLSX 文件路径';
    return;
  }
  if (!duckSql.value.trim()) {
    duckError.value = '请输入分析 SQL 语句';
    return;
  }
  duckRunning.value = true;
  duckError.value = '';
  try {
    if (activePaths.length >= 2) {
      const multi = await duckdbQueryMultiFiles(activePaths, duckSql.value.trim(), duckLimit.value);
      duckResult.value = {
        columns: multi.columns,
        rows: multi.rows,
        durationMs: multi.durationMs,
        engineUsed: multi.engineUsed,
      };
      if (Array.isArray(multi.aliases) && multi.aliases.length > 0) {
        duckFiles.value = multi.aliases.map((item) => ({
          alias: item.alias,
          path: item.path,
          ext: extractFileExt(item.path),
        }));
      }
    } else {
      duckResult.value = await duckdbQueryLocalFile(
        activePaths[0],
        duckSql.value.trim(),
        duckLimit.value,
      );
    }
  } catch (err) {
    duckError.value = `本地文件查询失败：${String(err)}`;
  } finally {
    duckRunning.value = false;
  }
}

function exportDuckCsv() {
  const res = duckResult.value;
  if (!res || res.columns.length === 0) return;
  const esc = (v: unknown) => {
    const s = v === null || v === undefined ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v);
    return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const lines = [
    res.columns.map(esc).join(','),
    ...res.rows.map((r) => res.columns.map((c) => esc(r[c])).join(',')),
  ];
  downloadTextFile('local-file-analytics.csv', '\uFEFF' + lines.join('\n'), 'text/csv;charset=utf-8');
  emit('notify', `已导出 ${res.rows.length} 行 CSV 分析结果`);
}

// ==================== 3. Elasticsearch REST & Search State ====================
const esMethod = ref<'GET' | 'POST' | 'PUT' | 'DELETE'>('GET');
const esPath = ref('/_cat/indices?format=json');
const esBody = ref('{\n  "query": {\n    "match_all": {}\n  },\n  "size": 20\n}');
const esRunning = ref(false);
const esError = ref('');
const esStatus = ref<number | null>(null);
const esDurationMs = ref(0);
const esResponseRaw = ref('');
const esResponseView = ref<'json' | 'hits'>('json');
const esIndices = ref<EsIndexSummary[]>([]);
const esIndexFilter = ref('');

const filteredEsIndices = computed(() => {
  const q = esIndexFilter.value.trim().toLowerCase();
  if (!q) return esIndices.value;
  return esIndices.value.filter((ix) => ix.index.toLowerCase().includes(q));
});

const esResponsePretty = computed(() => {
  if (!esResponseRaw.value) return '';
  try {
    return JSON.stringify(JSON.parse(esResponseRaw.value), null, 2);
  } catch {
    return esResponseRaw.value;
  }
});

const esHitsRows = computed<Record<string, unknown>[]>(() => {
  if (!esResponseRaw.value) return [];
  try {
    const parsed = JSON.parse(esResponseRaw.value) as {
      hits?: { hits?: Array<{ _id?: string; _index?: string; _score?: number; _source?: Record<string, unknown> }> };
    };
    const hits = parsed?.hits?.hits;
    if (!Array.isArray(hits)) return [];
    return hits.map((h) => ({
      _index: h._index ?? '',
      _id: h._id ?? '',
      _score: h._score ?? '',
      ...(h._source ?? {}),
    }));
  } catch {
    return [];
  }
});

const esHitsCols = computed(() => {
  const set = new Set<string>();
  for (const r of esHitsRows.value.slice(0, 50)) {
    for (const k of Object.keys(r)) set.add(k);
  }
  return Array.from(set);
});

async function runEsRequest() {
  if (!props.profile) {
    esError.value = '请先连接 Elasticsearch / OpenSearch 数据源';
    return;
  }
  esRunning.value = true;
  esError.value = '';
  try {
    const sendBody =
      esMethod.value === 'GET' || esMethod.value === 'DELETE'
        ? null
        : esBody.value.trim() || null;
    const res = await esQueryEndpoint(props.profile.id, esMethod.value, esPath.value.trim() || '/', sendBody);
    esStatus.value = res.status;
    esDurationMs.value = res.durationMs;
    esResponseRaw.value = res.bodyText;
    if (esHitsRows.value.length > 0) {
      esResponseView.value = 'hits';
    } else {
      esResponseView.value = 'json';
    }
  } catch (err) {
    esError.value = `REST 请求失败：${String(err)}`;
  } finally {
    esRunning.value = false;
  }
}

async function loadEsIndices() {
  if (!props.profile) {
    esError.value = '请先选择 Elasticsearch 数据源';
    return;
  }
  esRunning.value = true;
  esError.value = '';
  try {
    const res = await esQueryEndpoint(props.profile.id, 'GET', '/_cat/indices?format=json', null);
    esStatus.value = res.status;
    esDurationMs.value = res.durationMs;
    esResponseRaw.value = res.bodyText;
    const arr = JSON.parse(res.bodyText) as Array<Record<string, unknown>>;
    if (Array.isArray(arr)) {
      esIndices.value = arr
        .map((row) => ({
          index: String(row.index ?? ''),
          health: String(row.health ?? 'unknown'),
          status: String(row.status ?? ''),
          docsCount: String(row['docs.count'] ?? '0'),
          storeSize: String(row['store.size'] ?? '-'),
        }))
        .filter((x) => x.index)
        .sort((a, b) => a.index.localeCompare(b.index));
    }
  } catch (err) {
    esError.value = `加载索引清单失败：${String(err)}`;
  } finally {
    esRunning.value = false;
  }
}

function applyEsPreset(preset: 'health' | 'indices' | 'search' | 'mapping' | 'aggs', indexName?: string) {
  const idx = indexName || esIndices.value[0]?.index || '_all';
  if (preset === 'health') {
    esMethod.value = 'GET';
    esPath.value = '/_cluster/health?pretty';
  } else if (preset === 'indices') {
    esMethod.value = 'GET';
    esPath.value = '/_cat/indices?format=json';
  } else if (preset === 'mapping') {
    esMethod.value = 'GET';
    esPath.value = `/${idx}/_mapping`;
  } else if (preset === 'aggs') {
    esMethod.value = 'POST';
    esPath.value = `/${idx}/_search`;
    esBody.value = JSON.stringify(
      { size: 0, aggs: { sample_terms: { terms: { field: '_index', size: 10 } } } },
      null,
      2,
    );
  } else {
    esMethod.value = 'POST';
    esPath.value = `/${idx}/_search`;
    esBody.value = JSON.stringify({ query: { match_all: {} }, size: 20 }, null, 2);
  }
}

function formatEsBody() {
  try {
    esBody.value = JSON.stringify(JSON.parse(esBody.value), null, 2);
    esError.value = '';
  } catch (err) {
    esError.value = `请求体 JSON 语法错误：${err instanceof Error ? err.message : String(err)}`;
  }
}

async function copyText(text: string, label: string) {
  if (!text) return;
  emit('copy-text', text);
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', label);
  } catch {
    emit('notify', label);
  }
}

watch(
  () => props.dbName,
  (next) => {
    if (next && next !== mongoDb.value) {
      mongoDb.value = next;
      if (activeMode.value === 'mongodb') void loadMongoCollections();
    }
  },
);

watch(
  () => props.profile?.id,
  () => {
    activeMode.value = detectDefaultMode();
    if (activeMode.value === 'mongodb' && props.profile) {
      void loadMongoCollections();
    } else if (activeMode.value === 'elasticsearch' && props.profile) {
      void loadEsIndices();
    }
  },
  { immediate: true },
);

watch(mongoSubTab, (tab) => {
  if (tab !== 'changes' && changesAutoPoll.value) {
    toggleChangesAutoPoll(false);
  }
  if (tab === 'indexes' && selectedCollection.value) {
    void loadMongoIndexes();
  } else if (tab === 'schema' && selectedCollection.value && !schemaAnalysis.value) {
    if (docs.value.length > 0) {
      schemaAnalysis.value = analyzeMongoCollectionSchema(docs.value);
    } else if (props.profile) {
      void runSchemaSampling(false);
    }
  } else if (tab === 'gridfs' && props.profile) {
    void loadMongoGridfsFiles();
  } else if (tab === 'changes' && props.profile) {
    void pollMongoChanges();
  }
});

onBeforeUnmount(() => {
  stopChangesAutoPoll();
});
</script>

<template>
  <div class="mw-root">
    <!-- Top Multi-Engine Mode Bar -->
    <div class="mw-topbar">
      <div class="mw-mode-pills">
        <button
          type="button"
          class="mw-mode-btn"
          :class="{ active: activeMode === 'mongodb' }"
          @click="activeMode = 'mongodb'"
        >
          MongoDB 文档工作台
        </button>
        <button
          type="button"
          class="mw-mode-btn"
          :class="{ active: activeMode === 'duckdb' }"
          @click="activeMode = 'duckdb'"
        >
          本地文件分析 (DuckDB / Parquet / CSV / JSON)
        </button>
        <button
          type="button"
          class="mw-mode-btn"
          :class="{ active: activeMode === 'elasticsearch' }"
          @click="activeMode = 'elasticsearch'"
        >
          Elasticsearch 检索与 REST 调试
        </button>
      </div>

      <div class="mw-topbar-right">
        <span v-if="profile" class="pill pill-neutral">
          {{ profile.name }} · {{ getEngineDisplayName(engineKeyOfProfile(profile)) }}
        </span>
        <button type="button" class="btn btn-sm" @click="emit('switch-to-console')">
          切换命令控制台
        </button>
      </div>
    </div>

    <!-- ==================== MODE 1: MONGODB ==================== -->
    <div v-if="activeMode === 'mongodb'" class="mw-mongo-layout">
      <!-- Left Collections Sidebar -->
      <aside class="mw-sidebar">
        <div class="mw-sidebar-head">
          <select
            v-if="databases && databases.length > 0"
            v-model="mongoDb"
            class="field"
            style="flex: 1"
            @change="emit('update:dbName', mongoDb); loadMongoCollections()"
          >
            <option v-for="d in databases" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
          <input
            v-else
            v-model="mongoDb"
            class="field"
            style="flex: 1"
            placeholder="数据库名"
            @keyup.enter="emit('update:dbName', mongoDb); loadMongoCollections()"
          />
          <button
            type="button"
            class="btn btn-sm"
            :disabled="collectionsLoading || !profile"
            @click="loadMongoCollections"
          >
            刷新
          </button>
        </div>

        <input
          v-model="collectionFilter"
          class="field"
          style="margin: 6px 0"
          placeholder="筛选集合名..."
        />

        <div class="mw-coll-list">
          <div
            v-for="c in filteredCollections"
            :key="c.name"
            class="mw-coll-item"
            :class="{ active: selectedCollection === c.name }"
            @click="selectCollection(c.name)"
          >
            <span class="mw-coll-name mono">{{ c.name }}</span>
            <span v-if="c.capped" class="mw-mini-tag">CAPPED</span>
            <span v-if="c.approxCount != null" class="mw-coll-cnt">{{ c.approxCount }}</span>
          </div>
          <div v-if="!collectionsLoading && filteredCollections.length === 0" class="mw-empty-side">
            {{ profile ? '未发现集合，请点击刷新或切换库名' : '请先选择 MongoDB 数据源' }}
          </div>
        </div>
      </aside>

      <!-- Right Mongo Main Panel -->
      <section class="mw-main">
        <div class="mw-subtabs">
          <div style="display: flex; gap: 4px">
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'documents' }"
              @click="mongoSubTab = 'documents'"
            >
              文档浏览 ({{ docs.length }})
            </button>
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'aggregate' }"
              @click="mongoSubTab = 'aggregate'"
            >
              聚合管道构建器 ({{ aggStages.length }})
            </button>
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'schema' }"
              @click="mongoSubTab = 'schema'"
            >
              Schema 字段分析
              <template v-if="schemaAnalysis"> ({{ schemaAnalysis.totalFields }})</template>
            </button>
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'indexes' }"
              @click="mongoSubTab = 'indexes'"
            >
              索引管理 ({{ indexes.length }})
            </button>
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'gridfs' }"
              @click="mongoSubTab = 'gridfs'"
            >
              GridFS 文件 ({{ gridfsFiles.length }})
            </button>
            <button
              type="button"
              class="mw-subtab-btn"
              :class="{ active: mongoSubTab === 'changes' }"
              @click="mongoSubTab = 'changes'"
            >
              Change Streams 变更流 ({{ changeEvents.length }})
            </button>
          </div>
          <span v-if="selectedCollection" class="mw-muted mono">
            {{ mongoDb }}.{{ selectedCollection }}
          </span>
        </div>

        <!-- Mongo Subtab 1: Documents -->
        <div v-if="mongoSubTab === 'documents'" class="mw-pane">
          <div class="mw-query-bar">
            <div class="mw-q-field" style="flex: 2">
              <label>Filter</label>
              <input v-model="filterJson" class="field mono" placeholder='{"status":"ACTIVE"}' @keyup.enter="runMongoFind(true)" />
            </div>
            <div class="mw-q-field" style="flex: 1.2">
              <label>Sort</label>
              <input v-model="sortJson" class="field mono" placeholder='{"_id":-1}' @keyup.enter="runMongoFind(true)" />
            </div>
            <div class="mw-q-field" style="flex: 1.2">
              <label>Projection</label>
              <input v-model="projectionJson" class="field mono" placeholder='{"password":0}' @keyup.enter="runMongoFind(true)" />
            </div>
            <div class="mw-q-field" style="width: 72px">
              <label>Skip</label>
              <input v-model.number="skipNum" type="number" min="0" class="field mono" />
            </div>
            <div class="mw-q-field" style="width: 72px">
              <label>Limit</label>
              <input v-model.number="limitNum" type="number" min="1" max="1000" class="field mono" />
            </div>
            <div class="mw-q-actions">
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="docsLoading || !selectedCollection"
                @click="runMongoFind(false)"
              >
                {{ docsLoading ? '查询中...' : '执行查询' }}
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!selectedCollection || isReadOnly"
                @click="openInsertDocModal"
              >
                + 新增文档
              </button>
            </div>
          </div>

          <div class="mw-view-bar">
            <div style="display: flex; align-items: center; gap: 5px">
              <button type="button" class="commercial-chip" :class="{ active: docViewMode === 'json' }" @click="docViewMode = 'json'">
                JSON 视图
              </button>
              <button type="button" class="commercial-chip" :class="{ active: docViewMode === 'tree' }" @click="docViewMode = 'tree'">
                树形结构
              </button>
              <button type="button" class="commercial-chip" :class="{ active: docViewMode === 'table' }" @click="docViewMode = 'table'">
                扁平表格
              </button>
              <input
                v-if="docViewMode === 'tree'"
                v-model="treeSearch"
                class="field"
                style="width: 170px; height: 24px; padding: 2px 7px; font-size: 11.5px"
                placeholder="筛选树节点键/值..."
              />
            </div>
            <div style="display: flex; align-items: center; gap: 8px">
              <span class="mw-muted">
                估算总数 {{ totalEstimated }} · 返回 {{ docs.length }} 条 · {{ lastDurationMs }} ms
              </span>
              <button type="button" class="btn btn-sm" :disabled="skipNum <= 0 || docsLoading" @click="paginateMongo(-1)">
                上一页
              </button>
              <button type="button" class="btn btn-sm" :disabled="docs.length < limitNum || docsLoading" @click="paginateMongo(1)">
                下一页
              </button>
            </div>
          </div>

          <div v-if="docsError" class="status-banner-error">{{ docsError }}</div>

          <!-- JSON View -->
          <div v-if="docViewMode === 'json'" class="mw-doc-scroll">
            <div v-for="(doc, idx) in docs" :key="idx" class="mw-doc-card">
              <div class="mw-doc-card-head">
                <span class="mono mw-muted">#{{ skipNum + idx + 1 }} · _id: {{ formatCellShort(doc._id) }}</span>
                <div style="display: flex; gap: 6px">
                  <button type="button" class="btn btn-sm" @click="copyText(JSON.stringify(doc, null, 2), '已复制文档 JSON')">
                    复制
                  </button>
                  <button type="button" class="btn btn-sm" :disabled="isReadOnly" @click="openEditDocModal(doc)">
                    编辑
                  </button>
                  <template v-if="pendingDeleteDocIdx === idx">
                    <button type="button" class="btn btn-sm mw-danger-btn" @click="confirmDeleteDoc(doc)">
                      确认删除
                    </button>
                    <button type="button" class="btn btn-sm" @click="pendingDeleteDocIdx = null">
                      取消
                    </button>
                  </template>
                  <button
                    v-else
                    type="button"
                    class="btn btn-sm"
                    :disabled="isReadOnly"
                    @click="pendingDeleteDocIdx = idx"
                  >
                    删除
                  </button>
                </div>
              </div>
              <pre class="mw-json-pre">{{ JSON.stringify(doc, null, 2) }}</pre>
            </div>
            <div v-if="!docsLoading && docs.length === 0" class="mw-empty-main">
              暂无文档记录，请调整 Filter 条件后点击「执行查询」
            </div>
          </div>

          <!-- Tree View -->
          <div v-else-if="docViewMode === 'tree'" class="mw-doc-scroll">
            <div
              v-for="row in docsTreeRows"
              :key="row.path"
              class="mw-tree-row mono"
              :style="{ paddingLeft: `${row.depth * 16 + 8}px` }"
              @click="row.isExpandable && toggleTreePath(row.path)"
            >
              <span class="mw-tree-toggle">{{ row.isExpandable ? (row.isExpanded ? '▾' : '▸') : '·' }}</span>
              <span class="mw-tree-key">{{ row.keyLabel }}</span>
              <span class="mw-tree-colon">:</span>
              <span class="mw-tree-val" :class="`kind-${row.kind}`">{{ row.valueText }}</span>
            </div>
          </div>

          <!-- Flat Table View -->
          <div v-else class="mw-doc-scroll">
            <table class="designer-table">
              <thead>
                <tr>
                  <th v-for="col in flatTableColumns" :key="col">{{ col }}</th>
                  <th style="width: 112px; text-align: right">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(doc, idx) in docs" :key="idx">
                  <td v-for="col in flatTableColumns" :key="col" class="mono mw-td-clip" :title="formatCellShort(doc[col])">
                    {{ formatCellShort(doc[col]) }}
                  </td>
                  <td style="text-align: right; white-space: nowrap">
                    <button type="button" class="cell-inline-btn" :disabled="isReadOnly" @click="openEditDocModal(doc)">
                      编辑
                    </button>
                    <button
                      type="button"
                      class="cell-inline-btn"
                      style="color: var(--prod); margin-left: 6px"
                      :disabled="isReadOnly"
                      @click="confirmDeleteDoc(doc)"
                    >
                      删除
                    </button>
                  </td>
                </tr>
                <tr v-if="docs.length === 0">
                  <td :colspan="Math.max(1, flatTableColumns.length + 1)" class="mw-empty-main">暂无记录</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Mongo Subtab 2: Compass-Grade Visual Stage-by-Stage Aggregation Pipeline Builder -->
        <div v-else-if="mongoSubTab === 'aggregate'" class="mw-pane">
          <div class="mw-agg-toolbar">
            <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
              <span class="mw-muted">添加可视化阶段：</span>
              <button
                v-for="tpl in MONGO_AGG_STAGE_LIBRARY"
                :key="tpl.operator"
                type="button"
                class="commercial-chip"
                :title="tpl.summary"
                @click="addAggStage(tpl.operator)"
              >
                + {{ tpl.operator }} · {{ tpl.label }}
              </button>
            </div>
            <div style="display: flex; gap: 6px; margin-left: auto">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="autoPreviewingStages || !selectedCollection"
                @click="previewAllAggStagesSequentially"
              >
                {{ autoPreviewingStages ? '逐阶段采样中...' : '逐阶段预览前 10 条' }}
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="aggRunning || !selectedCollection || !compiledPipeline.ok"
                @click="runMongoAggregation"
              >
                {{ aggRunning ? '执行聚合中...' : '执行完整聚合管道' }}
              </button>
            </div>
          </div>

          <div v-if="aggError || !compiledPipeline.ok" class="status-banner-error">
            {{ aggError || `管道语法错误：${compiledPipeline.error}` }}
          </div>

          <div class="mw-agg-split">
            <div class="mw-agg-stages">
              <div v-for="(stage, idx) in aggStages" :key="stage.id" class="mw-stage-card" :class="{ disabled: !stage.enabled }">
                <div class="mw-stage-head">
                  <label class="commercial-check">
                    <input v-model="stage.enabled" type="checkbox" />
                    <span class="mono">阶段 #{{ idx + 1 }}</span>
                  </label>
                  <select
                    :value="stage.operator"
                    class="field mono"
                    style="width: 118px; height: 24px; padding: 1px 6px"
                    @change="onAggOpChange(stage, ($event.target as HTMLSelectElement).value as AggOperator)"
                  >
                    <option v-for="tpl in MONGO_AGG_STAGE_LIBRARY" :key="tpl.operator" :value="tpl.operator">
                      {{ tpl.operator }}
                    </option>
                  </select>
                  <span class="mw-muted" style="font-size: 11px">{{ stageTemplateMeta(stage.operator)?.label }}</span>
                  <div style="margin-left: auto; display: flex; gap: 4px">
                    <button
                      type="button"
                      class="btn btn-sm"
                      :disabled="!stage.enabled || !selectedCollection || stagePreviews[stage.id]?.loading"
                      title="仅执行至此阶段并附带 $limit: 10 实时预览中间输出文档"
                      @click="previewUpToAggStage(idx)"
                    >
                      {{ stagePreviews[stage.id]?.loading ? '预览中...' : '预览前 10 条' }}
                    </button>
                    <button type="button" class="btn btn-sm" :disabled="idx === 0" @click="moveAggStage(idx, -1)">↑</button>
                    <button type="button" class="btn btn-sm" :disabled="idx === aggStages.length - 1" @click="moveAggStage(idx, 1)">↓</button>
                    <button type="button" class="btn btn-sm" @click="removeAggStage(idx)">移除</button>
                  </div>
                </div>
                <div v-if="stageTemplateMeta(stage.operator)?.presets?.length" class="mw-stage-presets">
                  <span class="mw-muted">模板：</span>
                  <button
                    v-for="pr in stageTemplateMeta(stage.operator)!.presets"
                    :key="pr.name"
                    type="button"
                    class="cell-inline-btn"
                    @click="applyStagePreset(stage, pr.body)"
                  >
                    {{ pr.name }}
                  </button>
                </div>
                <textarea v-model="stage.bodyJson" class="field mono mw-stage-editor" rows="3" />

                <!-- Real-Time Per-Stage Intermediate Preview (Top 10 Docs) -->
                <div v-if="stagePreviews[stage.id]" class="mw-stage-preview-box">
                  <div class="mw-stage-preview-head">
                    <span>
                      阶段 #{{ idx + 1 }} 中间输出预览：
                      <b>{{ stagePreviews[stage.id].docs.length }} 条</b>
                      <template v-if="stagePreviews[stage.id].durationMs"> · {{ stagePreviews[stage.id].durationMs }} ms</template>
                    </span>
                    <button
                      type="button"
                      class="cell-inline-btn"
                      @click="stagePreviews[stage.id].expanded = !stagePreviews[stage.id].expanded"
                    >
                      {{ stagePreviews[stage.id].expanded ? '收起' : '展开' }}
                    </button>
                  </div>
                  <div v-if="stagePreviews[stage.id].error" class="status-banner-error" style="margin-top: 4px">
                    {{ stagePreviews[stage.id].error }}
                  </div>
                  <pre
                    v-else-if="stagePreviews[stage.id].expanded"
                    class="mw-stage-preview-pre"
                  >{{ JSON.stringify(stagePreviews[stage.id].docs, null, 2) }}</pre>
                </div>
              </div>
              <details class="mw-pipeline-preview">
                <summary>查看合成聚合管道 JSON</summary>
                <pre class="mw-json-pre">{{ compiledPipeline.json }}</pre>
              </details>
            </div>

            <div class="mw-agg-output">
              <div class="mw-view-bar">
                <div style="display: flex; gap: 5px">
                  <button type="button" class="commercial-chip" :class="{ active: aggViewMode === 'json' }" @click="aggViewMode = 'json'">JSON</button>
                  <button type="button" class="commercial-chip" :class="{ active: aggViewMode === 'tree' }" @click="aggViewMode = 'tree'">树形</button>
                  <button type="button" class="commercial-chip" :class="{ active: aggViewMode === 'table' }" @click="aggViewMode = 'table'">表格</button>
                </div>
                <span class="mw-muted">{{ aggResults.length }} 条结果 · {{ aggDurationMs }} ms</span>
              </div>
              <div class="mw-doc-scroll">
                <pre v-if="aggViewMode === 'json'" class="mw-json-pre">{{ JSON.stringify(aggResults, null, 2) }}</pre>
                <div v-else-if="aggViewMode === 'tree'">
                  <div
                    v-for="row in aggTreeRows"
                    :key="row.path"
                    class="mw-tree-row mono"
                    :style="{ paddingLeft: `${row.depth * 14 + 8}px` }"
                    @click="row.isExpandable && toggleTreePath(row.path)"
                  >
                    <span class="mw-tree-toggle">{{ row.isExpandable ? (row.isExpanded ? '▾' : '▸') : '·' }}</span>
                    <span class="mw-tree-key">{{ row.keyLabel }}</span>:
                    <span class="mw-tree-val" :class="`kind-${row.kind}`">{{ row.valueText }}</span>
                  </div>
                </div>
                <table v-else class="designer-table">
                  <thead>
                    <tr><th v-for="c in aggTableColumns" :key="c">{{ c }}</th></tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, i) in aggResults" :key="i">
                      <td v-for="c in aggTableColumns" :key="c" class="mono mw-td-clip">{{ formatCellShort(r[c]) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </div>

        <!-- Mongo Subtab 2.5: Collection Polymorphic Schema Field Type Sampler -->
        <div v-else-if="mongoSubTab === 'schema'" class="mw-pane">
          <div class="mw-index-create-bar">
            <span class="mw-muted">采样文档数</span>
            <select v-model.number="schemaSampleSize" class="field" style="width: 112px">
              <option :value="50">50 篇文档</option>
              <option :value="100">100 篇文档</option>
              <option :value="200">200 篇文档</option>
              <option :value="500">500 篇文档</option>
            </select>
            <input
              v-model="schemaSearch"
              class="field"
              style="flex: 1; max-width: 260px"
              placeholder="筛选字段路径或 BSON 类型..."
            />
            <button
              type="button"
              class="btn btn-sm"
              :disabled="docs.length === 0"
              @click="runSchemaSampling(true)"
            >
              分析已加载文档 ({{ docs.length }})
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="schemaLoading || !selectedCollection"
              @click="runSchemaSampling(false)"
            >
              {{ schemaLoading ? '采样分析中...' : '在线采样分析 Schema' }}
            </button>
          </div>

          <div v-if="schemaError" class="status-banner-error">{{ schemaError }}</div>

          <div v-if="schemaAnalysis" class="mw-view-bar">
            <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
              <span class="pill pill-neutral">已采样 {{ schemaAnalysis.sampledDocs }} 篇文档</span>
              <span class="pill pill-neutral">发现 {{ schemaAnalysis.totalFields }} 个字段路径</span>
              <span
                class="pill"
                :class="schemaAnalysis.polymorphicFieldCount > 0 ? 'pill-test' : 'pill-dev'"
              >
                多态异构字段 {{ schemaAnalysis.polymorphicFieldCount }} 个
              </span>
            </div>
            <span class="mw-muted">点击任意采样值即可快速跳转到文档列表按该值筛选</span>
          </div>

          <div class="mw-doc-scroll">
            <div v-if="!schemaAnalysis" class="mw-empty-main">
              选择集合后点击「在线采样分析 Schema」自动统计各嵌套字段存在率与多态 BSON 类型分布。
            </div>
            <div v-else class="mw-schema-list">
              <div
                v-for="field in filteredSchemaFields"
                :key="field.path"
                class="mw-schema-row"
                :style="{ marginLeft: `${Math.min(4, field.depth) * 16}px` }"
              >
                <div class="mw-schema-row-head">
                  <strong class="mono">{{ field.path }}</strong>
                  <span v-if="field.isPolymorphic" class="pill pill-test">多态类型</span>
                  <span class="mw-muted" style="margin-left: auto">
                    存在率 {{ field.presencePct }}% ({{ field.presentCount }}/{{ schemaAnalysis.sampledDocs }})
                  </span>
                </div>
                <div class="mw-type-stack-bar">
                  <div
                    v-for="ts in field.types"
                    :key="ts.bsonType"
                    class="mw-type-seg"
                    :style="{ width: `${Math.max(3, ts.pct)}%`, background: bsonColorOf(ts.bsonType) }"
                    :title="`${ts.bsonType}: ${ts.pct}% (${ts.count})`"
                  />
                </div>
                <div class="mw-schema-meta-row">
                  <div class="mw-schema-type-badges">
                    <span v-for="ts in field.types" :key="ts.bsonType" class="mw-schema-type-chip mono">
                      <span class="mw-type-dot" :style="{ background: bsonColorOf(ts.bsonType) }" />
                      {{ ts.bsonType }} {{ ts.pct }}%
                    </span>
                  </div>
                  <div v-if="field.sampleValues.length > 0" class="mw-schema-samples">
                    <button
                      v-for="(sv, sIdx) in field.sampleValues"
                      :key="sIdx"
                      type="button"
                      class="commercial-chip mono"
                      :title="`点击以 { '${field.path}': ${sv} } 筛选文档`"
                      @click="filterDocsBySchemaSample(field.path, sv)"
                    >
                      {{ sv }}
                    </button>
                  </div>
                </div>
              </div>
              <div v-if="filteredSchemaFields.length === 0" class="mw-empty-main">无匹配的字段路径</div>
            </div>
          </div>
        </div>

        <!-- Mongo Subtab 3: Indexes -->
        <div v-else-if="mongoSubTab === 'indexes'" class="mw-pane">
          <div class="mw-index-create-bar">
            <input v-model="newIndexSpec" class="field mono" style="flex: 2" placeholder='索引键 JSON，如 {"email": 1}' />
            <input v-model="newIndexName" class="field" style="flex: 1" placeholder="自定义索引名（可选）" />
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="creatingIndex || !selectedCollection || isReadOnly"
              @click="createMongoIndex"
            >
              {{ creatingIndex ? '创建中...' : '+ 创建索引' }}
            </button>
            <button type="button" class="btn btn-sm" :disabled="indexesLoading" @click="loadMongoIndexes">
              刷新索引
            </button>
          </div>
          <div v-if="indexesError" class="status-banner-error">{{ indexesError }}</div>
          <div class="mw-doc-scroll">
            <table class="designer-table">
              <thead>
                <tr>
                  <th>索引名称</th>
                  <th>键定义 (Key Spec)</th>
                  <th style="width: 90px">唯一约束</th>
                  <th style="width: 84px; text-align: right">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="ix in indexes" :key="ix.name">
                  <td class="mono">{{ ix.name }}</td>
                  <td class="mono">{{ JSON.stringify(ix.key) }}</td>
                  <td>{{ ix.unique ? 'UNIQUE' : '普通' }}</td>
                  <td style="text-align: right">
                    <button
                      type="button"
                      class="cell-inline-btn"
                      style="color: var(--prod)"
                      :disabled="ix.name === '_id_' || isReadOnly"
                      @click="dropMongoIndex(ix.name)"
                    >
                      删除
                    </button>
                  </td>
                </tr>
                <tr v-if="!indexesLoading && indexes.length === 0">
                  <td colspan="4" class="mw-empty-main">暂无索引数据</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Mongo Subtab 4: GridFS Files -->
        <div v-else-if="mongoSubTab === 'gridfs'" class="mw-pane">
          <div class="mw-index-create-bar">
            <span class="mw-muted">Bucket：</span>
            <input v-model="gridfsBucket" class="field mono" style="width: 110px" placeholder="fs" />
            <input v-model="gridfsFilter" class="field" style="flex: 1" placeholder="筛选文件名 / Content-Type / ID..." />
            <select v-model.number="gridfsLimit" class="field" style="width: 105px">
              <option :value="50">Limit 50</option>
              <option :value="100">Limit 100</option>
              <option :value="200">Limit 200</option>
            </select>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="gridfsLoading || !profile"
              @click="loadMongoGridfsFiles"
            >
              {{ gridfsLoading ? '加载中...' : '刷新 GridFS 文件' }}
            </button>
          </div>
          <div v-if="gridfsError" class="status-banner-error">{{ gridfsError }}</div>
          <div class="mw-doc-scroll">
            <table class="designer-table">
              <thead>
                <tr>
                  <th>文件名</th>
                  <th style="width: 96px">大小</th>
                  <th style="width: 96px">分块大小</th>
                  <th>Content-Type</th>
                  <th style="width: 165px">上传时间</th>
                  <th style="width: 72px; text-align: right">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="f in filteredGridfsFiles" :key="f.id">
                  <td class="mono" :title="`${f.filename} (${f.id})`">{{ f.filename }}</td>
                  <td class="mono">{{ formatGridfsBytes(f.length) }}</td>
                  <td class="mono">{{ formatGridfsBytes(f.chunkSize) }}</td>
                  <td class="mono">{{ f.contentType || 'application/octet-stream' }}</td>
                  <td class="mono">{{ f.uploadDate }}</td>
                  <td style="text-align: right">
                    <button
                      type="button"
                      class="cell-inline-btn"
                      @click="copyText(JSON.stringify(f, null, 2), '已复制 GridFS 文件元数据')"
                    >
                      复制
                    </button>
                  </td>
                </tr>
                <tr v-if="!gridfsLoading && filteredGridfsFiles.length === 0">
                  <td colspan="6" class="mw-empty-main">
                    当前 Bucket ({{ gridfsBucket || 'fs' }}.files) 暂无 GridFS 文件
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Mongo Subtab 5: Change Streams -->
        <div v-else class="mw-pane">
          <div class="mw-index-create-bar">
            <select v-model="changesScope" class="field" style="width: 150px">
              <option value="collection">当前选中集合</option>
              <option value="db">整个数据库</option>
            </select>
            <select v-model.number="changesLimit" class="field" style="width: 105px">
              <option :value="20">最近 20 条</option>
              <option :value="50">最近 50 条</option>
              <option :value="100">最近 100 条</option>
            </select>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="changesLoading || !profile"
              @click="pollMongoChanges"
            >
              {{ changesLoading ? '拉取中...' : '拉取最新变更' }}
            </button>
            <label class="commercial-check">
              <input
                type="checkbox"
                :checked="changesAutoPoll"
                @change="toggleChangesAutoPoll(($event.target as HTMLInputElement).checked)"
              />
              <span>每 5 秒自动轮询</span>
            </label>
          </div>
          <div v-if="changesError" class="status-banner-error">{{ changesError }}</div>
          <div class="mw-doc-scroll">
            <div v-for="(ev, idx) in changeEvents" :key="idx" class="mw-doc-card">
              <div class="mw-doc-card-head">
                <div style="display: flex; align-items: center; gap: 8px">
                  <span class="pill pill-neutral mono">
                    {{ String(ev.operationType || ev.op || 'event') }}
                  </span>
                  <span class="mono mw-muted">
                    {{ String(ev.ns || ev.namespace || `${mongoDb}.${selectedCollection || '*'}`) }}
                  </span>
                </div>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="copyText(JSON.stringify(ev, null, 2), '已复制变更事件 JSON')"
                >
                  复制事件
                </button>
              </div>
              <pre class="mw-json-pre">{{ JSON.stringify(ev, null, 2) }}</pre>
            </div>
            <div v-if="!changesLoading && changeEvents.length === 0" class="mw-empty-main">
              暂未捕获变更流事件，点击「拉取最新变更」或开启自动轮询查看实时变更记录
            </div>
          </div>
        </div>
      </section>
    </div>

    <!-- ==================== MODE 2: DUCKDB LOCAL FILE ANALYTICS ==================== -->
    <div v-else-if="activeMode === 'duckdb'" class="mw-pane mw-single-pane">
      <div class="mw-file-bar">
        <span class="pill pill-neutral">{{ duckFiles.length >= 2 ? `多表 (${duckFiles.length})` : duckFileExt }}</span>
        <input
          v-model="duckFilePath"
          class="field mono"
          style="flex: 1"
          placeholder="选择或粘贴本地 Parquet / CSV / JSON / XLSX 文件路径..."
          @keyup.enter="addDuckPathToList(duckFilePath)"
        />
        <button type="button" class="btn btn-sm" @click="addDuckPathToList(duckFilePath)">
          + 加入列表
        </button>
        <button type="button" class="btn btn-sm" @click="pickDuckLocalFile">
          + 添加本地文件...
        </button>
        <select v-model.number="duckLimit" class="field" style="width: 100px">
          <option :value="100">Limit 100</option>
          <option :value="500">Limit 500</option>
          <option :value="2000">Limit 2000</option>
          <option :value="5000">Limit 5000</option>
        </select>
        <button type="button" class="btn btn-sm btn-primary" :disabled="duckRunning" @click="runDuckQuery">
          {{ duckRunning ? '分析中...' : duckFiles.length >= 2 ? '执行多文件 Cross-JOIN' : '执行 SQL 分析' }}
        </button>
      </div>

      <!-- Active Multi-File Cross-JOIN Table -->
      <div v-if="duckFiles.length > 0" class="mw-duck-files-box">
        <div class="mw-duck-files-head">
          <strong>已加载本地数据文件 ({{ duckFiles.length }}) — 点击 SQL 别名即可插入 JOIN 片段</strong>
          <button type="button" class="btn btn-sm" @click="duckFiles = []">清空文件</button>
        </div>
        <div class="mw-duck-files-list">
          <div v-for="(f, fIdx) in duckFiles" :key="`${f.alias}-${fIdx}`" class="mw-duck-file-row">
            <button
              type="button"
              class="commercial-chip mono active"
              title="点击将此文件别名作为 JOIN 片段插入 SQL 编辑器"
              @click="insertDuckJoinSnippet(f.alias)"
            >
              {{ f.alias }} + JOIN
            </button>
            <span class="pill pill-neutral">{{ f.ext }}</span>
            <span class="mono mw-duck-path" :title="f.path">{{ f.path }}</span>
            <button type="button" class="cell-inline-btn" style="color: var(--prod)" @click="removeDuckFile(fIdx)">
              移除
            </button>
          </div>
        </div>
      </div>

      <div class="mw-template-bar">
        <span class="mw-muted">
          快捷分析模板（单文件别名 <code>data</code>，多文件请使用上方表别名跨表 JOIN）：
        </span>
        <button type="button" class="commercial-chip" @click="applyDuckTemplate('preview')">预览前 100 行</button>
        <button type="button" class="commercial-chip" @click="applyDuckTemplate('count')">统计总行数</button>
        <button type="button" class="commercial-chip" @click="applyDuckTemplate('schema')">查看列结构</button>
        <button type="button" class="commercial-chip" @click="applyDuckTemplate('groupby')">分组聚合模板</button>
        <button
          v-if="duckFiles.length >= 2"
          type="button"
          class="commercial-chip active"
          @click="applyDuckTemplate('join')"
        >
          多表 Cross-JOIN 模板
        </button>
        <button
          v-if="duckResult && duckResult.rows.length > 0"
          type="button"
          class="btn btn-sm"
          style="margin-left: auto"
          @click="exportDuckCsv"
        >
          导出结果 CSV
        </button>
      </div>

      <textarea
        v-model="duckSql"
        class="field mono mw-sql-box"
        rows="4"
        placeholder="输入标准 SQL 对本地 Parquet / CSV / JSON 文件执行即席分析..."
      />

      <div v-if="duckError" class="status-banner-error">{{ duckError }}</div>

      <div v-if="duckResult" class="mw-view-bar">
        <span class="mw-muted">
          分析引擎：<b>{{ duckResult.engineUsed }}</b> · 返回 {{ duckResult.rows.length }} 行 · {{ duckResult.columns.length }} 列 · 耗时 {{ duckResult.durationMs }} ms
        </span>
      </div>

      <div class="mw-doc-scroll" style="flex: 1">
        <table v-if="duckResult && duckResult.columns.length > 0" class="designer-table">
          <thead>
            <tr>
              <th style="width: 44px">#</th>
              <th v-for="col in duckResult.columns" :key="col">{{ col }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, rIdx) in duckResult.rows" :key="rIdx">
              <td class="mw-muted">{{ rIdx + 1 }}</td>
              <td v-for="col in duckResult.columns" :key="col" class="mono mw-td-clip" :title="formatCellShort(row[col])">
                {{ formatCellShort(row[col]) }}
              </td>
            </tr>
          </tbody>
        </table>
        <div v-else class="mw-empty-main">
          选择本地 Parquet、CSV、JSON 或 XLSX 文件后，无需建库即可直接运行 SQL 聚合与过滤分析
        </div>
      </div>
    </div>

    <!-- ==================== MODE 3: ELASTICSEARCH ==================== -->
    <div v-else class="mw-mongo-layout">
      <aside class="mw-sidebar">
        <div class="mw-sidebar-head">
          <strong style="font-size: 12px; flex: 1">索引列表 ({{ esIndices.length }})</strong>
          <button type="button" class="btn btn-sm" :disabled="esRunning || !profile" @click="loadEsIndices">
            加载索引
          </button>
        </div>
        <input v-model="esIndexFilter" class="field" style="margin: 6px 0" placeholder="筛选索引名..." />
        <div class="mw-coll-list">
          <div
            v-for="ix in filteredEsIndices"
            :key="ix.index"
            class="mw-es-index-item"
            @click="applyEsPreset('search', ix.index)"
          >
            <div style="display: flex; align-items: center; gap: 6px">
              <span class="mw-health-dot" :class="`h-${ix.health}`" />
              <span class="mw-coll-name mono">{{ ix.index }}</span>
            </div>
            <div class="mw-es-index-meta">
              <span>{{ ix.docsCount }} docs · {{ ix.storeSize }}</span>
              <button type="button" class="cell-inline-btn" @click.stop="applyEsPreset('mapping', ix.index); runEsRequest()">
                映射
              </button>
            </div>
          </div>
          <div v-if="filteredEsIndices.length === 0" class="mw-empty-side">
            点击「加载索引」获取集群索引与文档统计
          </div>
        </div>
      </aside>

      <section class="mw-main mw-pane">
        <div class="mw-template-bar">
          <button type="button" class="commercial-chip" @click="applyEsPreset('health'); runEsRequest()">集群健康</button>
          <button type="button" class="commercial-chip" @click="applyEsPreset('indices'); runEsRequest()">索引清单</button>
          <button type="button" class="commercial-chip" @click="applyEsPreset('search')">条件检索</button>
          <button type="button" class="commercial-chip" @click="applyEsPreset('aggs')">聚合统计</button>
          <button type="button" class="commercial-chip" @click="applyEsPreset('mapping')">查看映射</button>
        </div>

        <div class="mw-es-req-bar">
          <select v-model="esMethod" class="field mono" style="width: 96px">
            <option value="GET">GET</option>
            <option value="POST">POST</option>
            <option value="PUT">PUT</option>
            <option value="DELETE">DELETE</option>
          </select>
          <input v-model="esPath" class="field mono" style="flex: 1" placeholder="/my_index/_search" @keyup.enter="runEsRequest" />
          <button type="button" class="btn btn-sm" @click="formatEsBody">格式化 Body</button>
          <button type="button" class="btn btn-sm btn-primary" :disabled="esRunning || !profile" @click="runEsRequest">
            {{ esRunning ? '请求中...' : '发送请求' }}
          </button>
        </div>

        <div v-if="esError" class="status-banner-error">{{ esError }}</div>

        <div class="mw-es-split">
          <div class="mw-es-col">
            <div class="mw-col-title">请求体 (JSON Body)</div>
            <textarea
              v-model="esBody"
              class="field mono mw-es-textarea"
              :disabled="esMethod === 'GET' || esMethod === 'DELETE'"
            />
          </div>
          <div class="mw-es-col">
            <div class="mw-col-title">
              <span>响应结果</span>
              <div style="display: flex; align-items: center; gap: 6px">
                <span v-if="esStatus != null" class="pill" :class="esStatus < 300 ? 'pill-dev' : 'pill-prod'">
                  HTTP {{ esStatus }} · {{ esDurationMs }}ms
                </span>
                <button
                  v-if="esHitsRows.length > 0"
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esResponseView === 'hits' }"
                  @click="esResponseView = 'hits'"
                >
                  Hits 表格 ({{ esHitsRows.length }})
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: esResponseView === 'json' }"
                  @click="esResponseView = 'json'"
                >
                  JSON
                </button>
                <button
                  v-if="esResponsePretty"
                  type="button"
                  class="btn btn-sm"
                  @click="copyText(esResponsePretty, '已复制响应 JSON')"
                >
                  复制
                </button>
              </div>
            </div>
            <div class="mw-doc-scroll" style="flex: 1">
              <table v-if="esResponseView === 'hits' && esHitsRows.length > 0" class="designer-table">
                <thead>
                  <tr><th v-for="c in esHitsCols" :key="c">{{ c }}</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(r, i) in esHitsRows" :key="i">
                    <td v-for="c in esHitsCols" :key="c" class="mono mw-td-clip">{{ formatCellShort(r[c]) }}</td>
                  </tr>
                </tbody>
              </table>
              <pre v-else class="mw-json-pre">{{ esResponsePretty || '点击「发送请求」查看 Elasticsearch REST 响应' }}</pre>
            </div>
          </div>
        </div>
      </section>
    </div>

    <!-- Insert / Edit MongoDB Document Modal -->
    <div v-if="docModal.open" class="modal-backdrop" @click.self="docModal.open = false">
      <div class="modal-card" style="width: min(680px, 94vw)">
        <div class="modal-header">
          <span>{{ docModal.mode === 'insert' ? '新增文档' : '编辑文档' }} — {{ selectedCollection }}</span>
          <button type="button" class="icon-btn compact" @click="docModal.open = false">×</button>
        </div>
        <div v-if="docModal.mode === 'edit'" class="mw-muted mono" style="margin-bottom: 6px">
          匹配过滤条件：{{ docModal.filterJson }}
        </div>
        <div v-if="docModal.error" class="status-banner-error" style="margin-bottom: 8px">
          {{ docModal.error }}
        </div>
        <textarea v-model="docModal.bodyText" class="field mono" rows="14" style="width: 100%" />
        <div class="modal-footer" style="margin-top: 10px">
          <button type="button" class="btn btn-sm" @click="formatDocModalJson">格式化 JSON</button>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" :disabled="docModal.saving" @click="docModal.open = false">取消</button>
            <button type="button" class="btn btn-sm btn-primary" :disabled="docModal.saving" @click="saveDocModal">
              {{ docModal.saving ? '提交中...' : '保存文档' }}
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mw-root {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--bg-island);
  color: var(--text-primary);
}

.mw-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  flex-wrap: wrap;
}

.mw-mode-pills {
  display: inline-flex;
  gap: 3px;
  padding: 2px;
  border-radius: 7px;
  background: var(--bg-control);
}

.mw-mode-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 4px 11px;
  border-radius: 5px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.mw-mode-btn.active {
  background: var(--bg-island);
  color: var(--accent);
}

.mw-topbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.mw-mongo-layout {
  display: grid;
  grid-template-columns: 240px minmax(0, 1fr);
  flex: 1;
  min-height: 0;
}

.mw-sidebar {
  border-right: 1px solid var(--border-subtle);
  padding: 8px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--bg-raised);
}

.mw-sidebar-head {
  display: flex;
  align-items: center;
  gap: 6px;
}

.mw-coll-list {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.mw-coll-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 8px;
  border-radius: 6px;
  cursor: pointer;
  font-size: 12px;
}

.mw-coll-item:hover {
  background: var(--bg-hover);
}

.mw-coll-item.active {
  background: var(--bg-selection);
  color: var(--text-on-selection);
  font-weight: 600;
}

.mw-coll-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mw-coll-cnt {
  font-size: 10.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}

.mw-mini-tag {
  font-size: 9.5px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--test-bg);
  color: var(--test);
}

.mw-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

.mw-subtabs {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border-subtle);
}

.mw-subtab-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 4px 10px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.mw-subtab-btn.active {
  background: var(--accent-soft);
  color: var(--accent);
}

.mw-pane {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  flex: 1;
  min-height: 0;
}

.mw-single-pane {
  overflow: hidden;
}

.mw-query-bar {
  display: flex;
  align-items: flex-end;
  gap: 7px;
  flex-wrap: wrap;
}

.mw-q-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 68px;
}

.mw-q-field label {
  font-size: 10.5px;
  font-weight: 600;
  color: var(--text-muted);
}

.mw-q-actions {
  display: flex;
  gap: 6px;
}

.mw-view-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.mw-doc-scroll {
  flex: 1;
  overflow: auto;
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-editor);
  padding: 8px;
}

.mw-doc-card {
  border: 1px solid var(--border-subtle);
  border-radius: 7px;
  margin-bottom: 8px;
  overflow: hidden;
}

.mw-doc-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 5px 10px;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border-subtle);
  font-size: 11.5px;
}

.mw-json-pre {
  margin: 0;
  padding: 8px 10px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}

.mw-tree-row {
  display: flex;
  align-items: baseline;
  gap: 4px;
  padding: 2px 6px;
  font-size: 11.5px;
  border-radius: 4px;
  cursor: pointer;
}

.mw-tree-row:hover {
  background: var(--bg-hover);
}

.mw-tree-toggle {
  width: 12px;
  color: var(--text-muted);
}

.mw-tree-key {
  color: var(--accent);
  font-weight: 600;
}

.mw-tree-colon {
  color: var(--text-muted);
}

.mw-tree-val.kind-string {
  color: var(--dev);
}

.mw-tree-val.kind-number {
  color: var(--test);
}

.mw-tree-val.kind-null {
  color: var(--text-muted);
  font-style: italic;
}

.mw-td-clip {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mw-agg-toolbar,
.mw-template-bar,
.mw-file-bar,
.mw-es-req-bar,
.mw-index-create-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mw-agg-split {
  display: grid;
  grid-template-columns: minmax(280px, 1fr) minmax(320px, 1.2fr);
  gap: 10px;
  flex: 1;
  min-height: 0;
}

.mw-agg-stages {
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.mw-stage-card {
  border: 1px solid var(--border-control);
  border-radius: 8px;
  padding: 8px;
  background: var(--bg-raised);
}

.mw-stage-card.disabled {
  opacity: 0.5;
}

.mw-stage-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
}

.mw-stage-editor {
  width: 100%;
  font-size: 11.5px;
}

.mw-pipeline-preview {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.mw-agg-output {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-height: 0;
}

.mw-sql-box {
  width: 100%;
  font-size: 12px;
  min-height: 82px;
}

.mw-duck-files-box {
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-raised);
  padding: 7px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.mw-duck-files-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
}

.mw-duck-files-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 112px;
  overflow-y: auto;
}

.mw-duck-file-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
}

.mw-duck-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-secondary);
}

.mw-es-index-item {
  padding: 6px 8px;
  border-radius: 6px;
  cursor: pointer;
  border: 1px solid transparent;
}

.mw-es-index-item:hover {
  background: var(--bg-hover);
  border-color: var(--border-subtle);
}

.mw-es-index-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 10.5px;
  color: var(--text-muted);
  margin-top: 2px;
}

.mw-health-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-faint);
}

.mw-health-dot.h-green {
  background: var(--dev);
}

.mw-health-dot.h-yellow {
  background: var(--test);
}

.mw-health-dot.h-red {
  background: var(--prod);
}

.mw-es-split {
  display: grid;
  grid-template-columns: minmax(240px, 1fr) minmax(320px, 1.3fr);
  gap: 10px;
  flex: 1;
  min-height: 0;
}

.mw-es-col {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-height: 0;
}

.mw-col-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.mw-es-textarea {
  flex: 1;
  min-height: 240px;
  font-size: 12px;
  resize: none;
}

.mw-danger-btn {
  color: var(--prod);
  border-color: var(--prod);
}

.mw-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mw-empty-side,
.mw-empty-main {
  padding: 20px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

.mw-stage-presets {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 5px;
  font-size: 11px;
}

.mw-stage-preview-box {
  margin-top: 6px;
  padding: 6px 8px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.mw-stage-preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-secondary);
}

.mw-stage-preview-pre {
  margin: 5px 0 0;
  padding: 6px 8px;
  max-height: 150px;
  overflow: auto;
  border-radius: 5px;
  background: var(--bg-raised);
  font-family: var(--font-mono);
  font-size: 10.5px;
  line-height: 1.45;
  white-space: pre-wrap;
  word-break: break-word;
}

.mw-schema-list {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.mw-schema-row {
  padding: 8px 10px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.mw-schema-row-head {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
}

.mw-type-stack-bar {
  display: flex;
  height: 7px;
  border-radius: 99px;
  overflow: hidden;
  background: var(--bg-control);
}

.mw-type-seg {
  height: 100%;
}

.mw-schema-meta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.mw-schema-type-badges,
.mw-schema-samples {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.mw-schema-type-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 10.5px;
  color: var(--text-secondary);
}

.mw-type-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}
</style>
