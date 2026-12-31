<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';
import {
  listColumns,
  listDatabases,
  listForeignKeys,
  listTables,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type ForeignKeyMeta,
  type TableMeta,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';
import {
  allocateTableAlias,
  createEmptyVisualQueryModel,
  generateVisualQuerySql,
  parseSelectSqlToVisualModel,
  suggestJoinsForTables,
  type SuggestedVisualJoin,
  type VisualAggregateFn,
  type VisualHavingOp,
  type VisualJoinType,
  type VisualQueryColumn,
  type VisualQueryCondition,
  type VisualQueryHaving,
  type VisualQueryJoin,
  type VisualQueryModel,
  type VisualQueryOrderBy,
  type VisualQueryProjection,
  type VisualQueryTable,
  type VisualWhereOp,
} from '../utils/visualQueryBuilder';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (e: 'run-sql', sql: string, profileId: string, dbName: string): void;
  (e: 'notify', message: string): void;
}>();

const CARD_WIDTH = 228;
const CARD_HEADER_HEIGHT = 36;
const CARD_ROW_HEIGHT = 25;

const WHERE_OPS: VisualWhereOp[] = [
  '=',
  '!=',
  '>',
  '>=',
  '<',
  '<=',
  'LIKE',
  'NOT LIKE',
  'IN',
  'NOT IN',
  'IS NULL',
  'IS NOT NULL',
  'BETWEEN',
];

const AGG_FUNCS: Array<{ value: VisualAggregateFn; label: string }> = [
  { value: '', label: '无聚合' },
  { value: 'COUNT', label: 'COUNT' },
  { value: 'SUM', label: 'SUM' },
  { value: 'AVG', label: 'AVG' },
  { value: 'MIN', label: 'MIN' },
  { value: 'MAX', label: 'MAX' },
];

const JOIN_TYPES: VisualJoinType[] = ['INNER', 'LEFT', 'RIGHT', 'FULL'];
const HAVING_OPS: VisualHavingOp[] = ['>', '>=', '=', '!=', '<', '<='];

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const selectedProfileId = ref('');
const selectedDbName = ref('');
const tableSearch = ref('');
const loadingMeta = ref(false);
const activeBottomTab = ref<'select' | 'joins' | 'where' | 'group' | 'sql'>('sql');

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const localTables = reactive<Record<string, TableMeta[]>>({});
const localColumns = reactive<Record<string, ColumnMeta[]>>({});
const localFks = reactive<Record<string, ForeignKeyMeta[]>>({});

const model = ref<VisualQueryModel>(createEmptyVisualQueryModel());
const editableSql = ref('');
const sqlDirty = ref(false);
const parseWarnings = ref<string[]>([]);

// Canvas interaction states
const canvasRef = ref<HTMLDivElement | null>(null);
const dragCardState = ref<{
  tableId: string;
  startClientX: number;
  startClientY: number;
  origX: number;
  origY: number;
} | null>(null);
const pendingLinkSource = ref<{ tableId: string; col: string } | null>(null);
const draggedPort = ref<{ tableId: string; col: string } | null>(null);

const activeProfile = computed(
  () => sqlConnections.value.find((c) => c.id === selectedProfileId.value) ?? null,
);

const activeEngineKey = computed(() => engineKeyOfProfile(activeProfile.value));

const availableDbs = computed<DatabaseMeta[]>(() => {
  const pid = selectedProfileId.value;
  if (!pid) return [];
  return props.databasesByProfile[pid]?.length
    ? props.databasesByProfile[pid]
    : (localDbs[pid] ?? []);
});

const dbKey = computed(() => `${selectedProfileId.value}:${selectedDbName.value}`);

const availableTables = computed<TableMeta[]>(() => {
  const k = dbKey.value;
  if (!selectedProfileId.value || !selectedDbName.value) return [];
  return props.tablesByKey[k]?.length ? props.tablesByKey[k] : (localTables[k] ?? []);
});

const filteredPaletteTables = computed(() => {
  const q = tableSearch.value.trim().toLowerCase();
  if (!q) return availableTables.value;
  return availableTables.value.filter(
    (t) =>
      t.name.toLowerCase().includes(q) || (t.comment ?? '').toLowerCase().includes(q),
  );
});

const mergedForeignKeysByKey = computed<Record<string, ForeignKeyMeta[]>>(() => ({
  ...(props.foreignKeysByKey ?? {}),
  ...localFks,
}));

const generatedSql = computed(() => generateVisualQuerySql(model.value, activeEngineKey.value));

const joinSuggestions = computed<SuggestedVisualJoin[]>(() =>
  suggestJoinsForTables(model.value.tables, {
    foreignKeysByKey: mergedForeignKeysByKey.value,
    keyPrefix: dbKey.value,
    existingJoins: model.value.joins,
  }),
);

const canvasSize = computed(() => {
  let maxX = 820;
  let maxY = 360;
  for (const t of model.value.tables) {
    maxX = Math.max(maxX, t.x + CARD_WIDTH + 90);
    const estH = CARD_HEADER_HEIGHT + Math.min(14, Math.max(3, t.columns.length)) * CARD_ROW_HEIGHT + 36;
    maxY = Math.max(maxY, t.y + estH + 60);
  }
  return { width: maxX, height: maxY };
});

const joinLineGeometries = computed(() => {
  const byId = new Map(model.value.tables.map((t) => [t.id, t]));
  return model.value.joins
    .map((j) => {
      const left = byId.get(j.leftTableId);
      const right = byId.get(j.rightTableId);
      if (!left || !right) return null;

      const leftIdx = Math.max(
        0,
        left.columns.findIndex((c) => c.name.toLowerCase() === j.leftCol.toLowerCase()),
      );
      const rightIdx = Math.max(
        0,
        right.columns.findIndex((c) => c.name.toLowerCase() === j.rightCol.toLowerCase()),
      );

      const leftOnLeft = left.x <= right.x;
      const x1 = leftOnLeft ? left.x + CARD_WIDTH : left.x;
      const x2 = leftOnLeft ? right.x : right.x + CARD_WIDTH;
      const y1 = left.y + CARD_HEADER_HEIGHT + Math.min(leftIdx, 12) * CARD_ROW_HEIGHT + 13;
      const y2 = right.y + CARD_HEADER_HEIGHT + Math.min(rightIdx, 12) * CARD_ROW_HEIGHT + 13;
      const dx = Math.max(46, Math.abs(x2 - x1) * 0.45);
      const c1x = leftOnLeft ? x1 + dx : x1 - dx;
      const c2x = leftOnLeft ? x2 - dx : x2 + dx;
      const pathD = `M ${x1} ${y1} C ${c1x} ${y1}, ${c2x} ${y2}, ${x2} ${y2}`;
      const midX = (x1 + x2) / 2;
      const midY = (y1 + y2) / 2;
      return { join: j, pathD, midX, midY, left, right };
    })
    .filter((item): item is NonNullable<typeof item> => Boolean(item));
});

watch(
  generatedSql,
  (nextSql) => {
    if (!sqlDirty.value) {
      editableSql.value = nextSql;
    }
  },
  { immediate: true },
);

function getColumnsForTableName(tableName: string): VisualQueryColumn[] {
  const tk = `${selectedProfileId.value}:${selectedDbName.value}:${tableName}`;
  const raw = props.columnsByKey[tk]?.length ? props.columnsByKey[tk] : (localColumns[tk] ?? []);
  return raw.map((c) => ({
    name: c.name,
    dataType: c.dataType,
    nullable: c.nullable,
    isPrimaryKey: c.isPrimaryKey,
    comment: c.comment ?? null,
  }));
}

async function ensureDatabasesLoaded(profileId: string) {
  if (!profileId) return;
  if (props.databasesByProfile[profileId]?.length || localDbs[profileId]?.length) return;
  try {
    const dbs = await listDatabases(profileId);
    localDbs[profileId] = dbs;
  } catch {
    localDbs[profileId] = [];
  }
}

async function ensureTablesLoaded(profileId: string, dbName: string) {
  if (!profileId || !dbName) return;
  const k = `${profileId}:${dbName}`;
  if (props.tablesByKey[k]?.length || localTables[k]?.length) return;
  loadingMeta.value = true;
  try {
    const tbls = await listTables(profileId, dbName);
    localTables[k] = tbls;
  } catch {
    localTables[k] = [];
  } finally {
    loadingMeta.value = false;
  }
}

async function ensureTableDetailsLoaded(tableName: string): Promise<VisualQueryColumn[]> {
  const pid = selectedProfileId.value;
  const db = selectedDbName.value;
  if (!pid || !db) return [];
  const tk = `${pid}:${db}:${tableName}`;
  if (!props.columnsByKey[tk]?.length && !localColumns[tk]?.length) {
    try {
      localColumns[tk] = await listColumns(pid, db, tableName);
    } catch {
      localColumns[tk] = [];
    }
  }
  if (!props.foreignKeysByKey?.[tk]?.length && !localFks[tk]?.length) {
    try {
      localFks[tk] = await listForeignKeys(pid, db, tableName);
    } catch {
      localFks[tk] = [];
    }
  }
  return getColumnsForTableName(tableName);
}

async function onProfileChange() {
  await ensureDatabasesLoaded(selectedProfileId.value);
  const dbs = availableDbs.value;
  if (!dbs.some((d) => d.name === selectedDbName.value)) {
    selectedDbName.value = dbs[0]?.name ?? '';
  }
  if (selectedDbName.value) {
    await ensureTablesLoaded(selectedProfileId.value, selectedDbName.value);
  }
}

async function onDbChange() {
  await ensureTablesLoaded(selectedProfileId.value, selectedDbName.value);
}

async function addTableToCanvas(tableName: string, pos?: { x: number; y: number }) {
  const cols = await ensureTableDetailsLoaded(tableName);
  const idx = model.value.tables.length;
  const alias = allocateTableAlias(tableName, model.value.tables);
  const newTable: VisualQueryTable = {
    id: `vq-t-${Date.now().toString(36)}-${idx}`,
    name: tableName,
    alias,
    x: pos ? Math.max(16, Math.round(pos.x)) : 32 + (idx % 3) * 268,
    y: pos ? Math.max(16, Math.round(pos.y)) : 28 + Math.floor(idx / 3) * 240,
    columns: cols,
  };
  model.value.tables.push(newTable);

  // Auto-select first 5 columns of the first added table for fast onboarding
  if (model.value.tables.length === 1 && model.value.projections.length === 0) {
    for (const c of cols.slice(0, 5)) {
      model.value.projections.push({ tableId: newTable.id, col: c.name, aggregate: '' });
    }
  }

  // Auto-apply high-confidence physical/virtual FK join when connecting a new table
  const freshSuggestions = suggestJoinsForTables(model.value.tables, {
    foreignKeysByKey: mergedForeignKeysByKey.value,
    keyPrefix: dbKey.value,
    existingJoins: model.value.joins,
  });
  const directMatch = freshSuggestions.find(
    (s) =>
      (s.origin === 'physical_fk' || s.origin === 'virtual_fk') &&
      (s.leftTableId === newTable.id || s.rightTableId === newTable.id),
  );
  if (directMatch) {
    applySuggestedJoin(directMatch);
  }
  sqlDirty.value = false;
}

function removeTableFromCanvas(tableId: string) {
  model.value.tables = model.value.tables.filter((t) => t.id !== tableId);
  model.value.joins = model.value.joins.filter(
    (j) => j.leftTableId !== tableId && j.rightTableId !== tableId,
  );
  model.value.projections = model.value.projections.filter((p) => p.tableId !== tableId);
  model.value.whereConditions = model.value.whereConditions.filter((w) => w.tableId !== tableId);
  model.value.groupBy = model.value.groupBy.filter((g) => g.tableId !== tableId);
  model.value.having = model.value.having.filter((h) => h.tableId !== tableId);
  model.value.orderBy = model.value.orderBy.filter((o) => o.tableId !== tableId);
  if (pendingLinkSource.value?.tableId === tableId) pendingLinkSource.value = null;
  sqlDirty.value = false;
}

function isColumnProjected(tableId: string, colName: string): boolean {
  return model.value.projections.some(
    (p) => p.tableId === tableId && p.col === colName && !p.aggregate,
  );
}

function toggleColumnProjection(tableId: string, colName: string) {
  const idx = model.value.projections.findIndex(
    (p) => p.tableId === tableId && p.col === colName && !p.aggregate,
  );
  if (idx >= 0) {
    model.value.projections.splice(idx, 1);
  } else {
    model.value.projections.push({ tableId, col: colName, aggregate: '' });
  }
  sqlDirty.value = false;
}

function selectAllColumnsOfTable(table: VisualQueryTable) {
  for (const col of table.columns) {
    if (!isColumnProjected(table.id, col.name)) {
      model.value.projections.push({ tableId: table.id, col: col.name, aggregate: '' });
    }
  }
  sqlDirty.value = false;
}

function addManualJoin(
  leftTableId: string,
  leftCol: string,
  rightTableId: string,
  rightCol: string,
  joinType: VisualJoinType = 'INNER',
) {
  if (leftTableId === rightTableId) return;
  const duplicate = model.value.joins.some(
    (j) =>
      (j.leftTableId === leftTableId &&
        j.leftCol === leftCol &&
        j.rightTableId === rightTableId &&
        j.rightCol === rightCol) ||
      (j.leftTableId === rightTableId &&
        j.leftCol === rightCol &&
        j.rightTableId === leftTableId &&
        j.rightCol === leftCol),
  );
  if (duplicate) return;
  model.value.joins.push({
    id: `vq-j-${Date.now().toString(36)}-${model.value.joins.length}`,
    leftTableId,
    leftCol,
    rightTableId,
    rightCol,
    joinType,
  });
  sqlDirty.value = false;
}

function applySuggestedJoin(s: SuggestedVisualJoin) {
  addManualJoin(s.leftTableId, s.leftCol, s.rightTableId, s.rightCol, s.joinType);
  emit('notify', `已应用关联：${s.leftTableName}.${s.leftCol} = ${s.rightTableName}.${s.rightCol}`);
}

function applyAllSuggestedJoins() {
  const list = [...joinSuggestions.value];
  if (list.length === 0) {
    emit('notify', '当前画布暂无新的推荐关联关系');
    return;
  }
  for (const s of list) {
    addManualJoin(s.leftTableId, s.leftCol, s.rightTableId, s.rightCol, s.joinType);
  }
  emit('notify', `已一键应用 ${list.length} 条推荐表关联`);
}

function cycleJoinType(join: VisualQueryJoin) {
  const idx = JOIN_TYPES.indexOf(join.joinType);
  join.joinType = JOIN_TYPES[(idx + 1) % JOIN_TYPES.length];
  sqlDirty.value = false;
}

function removeJoin(joinId: string) {
  model.value.joins = model.value.joins.filter((j) => j.id !== joinId);
  sqlDirty.value = false;
}

function handlePortClick(tableId: string, col: string) {
  if (!pendingLinkSource.value) {
    pendingLinkSource.value = { tableId, col };
    return;
  }
  if (pendingLinkSource.value.tableId === tableId) {
    pendingLinkSource.value =
      pendingLinkSource.value.col === col ? null : { tableId, col };
    return;
  }
  addManualJoin(pendingLinkSource.value.tableId, pendingLinkSource.value.col, tableId, col, 'INNER');
  pendingLinkSource.value = null;
}

// Drag & Drop from table palette onto canvas
function onPaletteDragStart(ev: DragEvent, tableName: string) {
  ev.dataTransfer?.setData('application/x-pacer-vq-table', tableName);
  ev.dataTransfer?.setData('text/plain', tableName);
}

function onCanvasDragOver(ev: DragEvent) {
  ev.preventDefault();
}

function onCanvasDrop(ev: DragEvent) {
  ev.preventDefault();
  const tableName = ev.dataTransfer?.getData('application/x-pacer-vq-table');
  if (!tableName || !canvasRef.value) return;
  const rect = canvasRef.value.getBoundingClientRect();
  const x = ev.clientX - rect.left + canvasRef.value.scrollLeft - 80;
  const y = ev.clientY - rect.top + canvasRef.value.scrollTop - 16;
  void addTableToCanvas(tableName, { x, y });
}

// Drag-to-join between column ports
function onColumnPortDragStart(ev: DragEvent, tableId: string, col: string) {
  draggedPort.value = { tableId, col };
  ev.dataTransfer?.setData('application/x-pacer-vq-port', JSON.stringify({ tableId, col }));
}

function onColumnPortDrop(ev: DragEvent, targetTableId: string, targetCol: string) {
  ev.preventDefault();
  ev.stopPropagation();
  const src = draggedPort.value;
  draggedPort.value = null;
  if (!src || src.tableId === targetTableId) return;
  addManualJoin(src.tableId, src.col, targetTableId, targetCol, 'INNER');
}

// Dragging table cards on canvas
function startCardDrag(ev: MouseEvent, table: VisualQueryTable) {
  if ((ev.target as HTMLElement).closest('input,button')) return;
  ev.preventDefault();
  dragCardState.value = {
    tableId: table.id,
    startClientX: ev.clientX,
    startClientY: ev.clientY,
    origX: table.x,
    origY: table.y,
  };
  window.addEventListener('mousemove', onWindowMouseMove);
  window.addEventListener('mouseup', onWindowMouseUp);
}

function onWindowMouseMove(ev: MouseEvent) {
  const st = dragCardState.value;
  if (!st) return;
  const tbl = model.value.tables.find((t) => t.id === st.tableId);
  if (!tbl) return;
  tbl.x = Math.max(12, Math.round(st.origX + (ev.clientX - st.startClientX)));
  tbl.y = Math.max(12, Math.round(st.origY + (ev.clientY - st.startClientY)));
}

function onWindowMouseUp() {
  dragCardState.value = null;
  window.removeEventListener('mousemove', onWindowMouseMove);
  window.removeEventListener('mouseup', onWindowMouseUp);
}

onBeforeUnmount(() => {
  window.removeEventListener('mousemove', onWindowMouseMove);
  window.removeEventListener('mouseup', onWindowMouseUp);
});

// Clauses CRUD
function addProjectionRow() {
  const first = model.value.tables[0];
  if (!first) return;
  model.value.projections.push({
    tableId: first.id,
    col: first.columns[0]?.name ?? '*',
    aggregate: '',
    alias: '',
  });
  sqlDirty.value = false;
}

function removeProjectionRow(idx: number) {
  model.value.projections.splice(idx, 1);
  sqlDirty.value = false;
}

function addWhereRow() {
  const first = model.value.tables[0];
  if (!first) return;
  const cond: VisualQueryCondition = {
    id: `vq-w-${Date.now().toString(36)}-${model.value.whereConditions.length}`,
    combinator: 'AND',
    tableId: first.id,
    col: first.columns[0]?.name ?? 'id',
    op: '=',
    value: '',
  };
  model.value.whereConditions.push(cond);
  sqlDirty.value = false;
}

function addGroupByRow() {
  const first = model.value.tables[0];
  if (!first) return;
  model.value.groupBy.push({
    tableId: first.id,
    col: first.columns[0]?.name ?? 'id',
  });
  sqlDirty.value = false;
}

function addHavingRow() {
  const first = model.value.tables[0];
  if (!first) return;
  const item: VisualQueryHaving = {
    id: `vq-h-${Date.now().toString(36)}-${model.value.having.length}`,
    combinator: 'AND',
    aggregate: 'COUNT',
    tableId: first.id,
    col: first.columns[0]?.name ?? '*',
    op: '>',
    value: '1',
  };
  model.value.having.push(item);
  sqlDirty.value = false;
}

function addOrderByRow() {
  const first = model.value.tables[0];
  if (!first) return;
  const item: VisualQueryOrderBy = {
    id: `vq-o-${Date.now().toString(36)}-${model.value.orderBy.length}`,
    tableId: first.id,
    col: first.columns[0]?.name ?? 'id',
    direction: 'DESC',
  };
  model.value.orderBy.push(item);
  sqlDirty.value = false;
}

function columnsOfTableId(tableId: string): VisualQueryColumn[] {
  return model.value.tables.find((t) => t.id === tableId)?.columns ?? [];
}

function labelOfTableId(tableId: string): string {
  const t = model.value.tables.find((x) => x.id === tableId);
  return t ? `${t.name} (${t.alias})` : tableId;
}

function originBadgeText(origin: SuggestedVisualJoin['origin']): string {
  if (origin === 'physical_fk') return '物理外键';
  if (origin === 'virtual_fk') return '虚拟外键';
  return '命名推导';
}

function clearCanvas() {
  model.value = createEmptyVisualQueryModel();
  pendingLinkSource.value = null;
  parseWarnings.value = [];
  sqlDirty.value = false;
  editableSql.value = '';
}

async function reverseSyncFromSql() {
  const catalog = availableTables.value.map((t) => ({
    name: t.name,
    columns: getColumnsForTableName(t.name),
  }));
  const { model: parsed, warnings } = parseSelectSqlToVisualModel(editableSql.value, catalog);
  parseWarnings.value = warnings;
  if (parsed.tables.length === 0) {
    emit('notify', warnings[0] || '未能从 SQL 解析出数据表，请检查语法');
    return;
  }
  // Hydrate columns for any parsed table whose metadata has not been fetched yet
  for (const tbl of parsed.tables) {
    if (tbl.columns.length === 0) {
      tbl.columns = await ensureTableDetailsLoaded(tbl.name);
    }
  }
  model.value = parsed;
  sqlDirty.value = false;
  emit('notify', `已从 SQL 反向同步 ${parsed.tables.length} 张表、${parsed.joins.length} 条关联`);
}

function handleSendToEditor() {
  const sql = (editableSql.value || generatedSql.value).trim();
  if (!sql) {
    emit('notify', '请先拖入数据表并构建查询 SQL');
    return;
  }
  emit('send-sql-to-editor', sql, selectedProfileId.value || undefined, selectedDbName.value || undefined);
}

function handleRunSql() {
  const sql = (editableSql.value || generatedSql.value).trim();
  if (!sql) {
    emit('notify', '请先拖入数据表并构建查询 SQL');
    return;
  }
  if (!selectedProfileId.value) {
    emit('notify', '请先选择目标数据库连接');
    return;
  }
  emit('run-sql', sql, selectedProfileId.value, selectedDbName.value);
}

async function copySql() {
  const sql = (editableSql.value || generatedSql.value).trim();
  if (!sql) return;
  try {
    await navigator.clipboard.writeText(sql);
    emit('notify', '已复制查询 SQL');
  } catch {
    emit('notify', 'SQL 已生成，可直接发送至编辑器');
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    selectedProfileId.value =
      props.initialProfileId || selectedProfileId.value || sqlConnections.value[0]?.id || '';
    await ensureDatabasesLoaded(selectedProfileId.value);
    selectedDbName.value =
      props.initialDbName ||
      selectedDbName.value ||
      availableDbs.value[0]?.name ||
      '';
    if (selectedProfileId.value && selectedDbName.value) {
      await ensureTablesLoaded(selectedProfileId.value, selectedDbName.value);
    }
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop vqb-backdrop" @click.self="emit('close')">
    <div class="modal-card vqb-modal">
      <!-- Top Header -->
      <div class="modal-header vqb-header">
        <div class="vqb-title-wrap">
          <span>可视化拖拽查询构建器</span>
          <span class="pill pill-neutral">
            {{ getEngineDisplayName(activeEngineKey) }}
          </span>
          <span class="pill pill-neutral">
            {{ model.tables.length }} 表 · {{ model.joins.length }} 关联
          </span>
        </div>

        <div class="vqb-top-controls">
          <select v-model="selectedProfileId" class="field vqb-compact-select" @change="onProfileChange">
            <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
              {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
            </option>
          </select>
          <select v-model="selectedDbName" class="field vqb-compact-select" @change="onDbChange">
            <option value="">(选择数据库)</option>
            <option v-for="d in availableDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="joinSuggestions.length === 0"
            title="自动识别物理外键、虚拟外键及命名规范关联"
            @click="applyAllSuggestedJoins"
          >
            智能推荐关联 ({{ joinSuggestions.length }})
          </button>
          <button type="button" class="btn btn-sm" @click="clearCanvas">清空</button>
          <button type="button" class="btn btn-sm" @click="handleSendToEditor">发送至编辑器</button>
          <button type="button" class="btn btn-sm btn-primary" @click="handleRunSql">
            立即执行
          </button>
          <button type="button" class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Main Split: Left Palette + Right Canvas & Clauses -->
      <div class="vqb-body">
        <!-- Left Table Palette -->
        <aside class="vqb-palette">
          <div class="vqb-palette-head">
            <strong>数据表清单 ({{ filteredPaletteTables.length }})</strong>
            <span class="vqb-muted">拖拽或点击添加</span>
          </div>
          <input
            v-model="tableSearch"
            class="field vqb-search"
            placeholder="搜索表名或表注释..."
          />
          <div class="vqb-palette-list">
            <div
              v-for="tbl in filteredPaletteTables"
              :key="tbl.name"
              class="vqb-palette-item"
              draggable="true"
              @dragstart="onPaletteDragStart($event, tbl.name)"
              @dblclick="addTableToCanvas(tbl.name)"
            >
              <div class="vqb-palette-item-main">
                <span class="mono vqb-tbl-name">{{ tbl.name }}</span>
                <span v-if="tbl.comment" class="vqb-tbl-comment">{{ tbl.comment }}</span>
              </div>
              <button
                type="button"
                class="btn btn-sm vqb-add-btn"
                title="添加到画布"
                @click.stop="addTableToCanvas(tbl.name)"
              >
                +
              </button>
            </div>
            <div v-if="loadingMeta" class="vqb-empty-side">正在加载表元数据...</div>
            <div v-else-if="filteredPaletteTables.length === 0" class="vqb-empty-side">
              当前库暂无可选数据表
            </div>
          </div>
        </aside>

        <!-- Right Workspace -->
        <section class="vqb-workspace">
          <!-- Suggested Joins Banner -->
          <div v-if="joinSuggestions.length > 0" class="vqb-suggest-strip">
            <span class="vqb-suggest-label">发现推荐关联：</span>
            <button
              v-for="(s, idx) in joinSuggestions.slice(0, 5)"
              :key="idx"
              type="button"
              class="vqb-suggest-chip"
              :title="s.reason"
              @click="applySuggestedJoin(s)"
            >
              <span class="vqb-origin-tag" :class="`origin-${s.origin}`">{{ originBadgeText(s.origin) }}</span>
              <span class="mono">{{ s.leftTableName }}.{{ s.leftCol }} = {{ s.rightTableName }}.{{ s.rightCol }}</span>
              <span>+ 应用</span>
            </button>
          </div>

          <!-- Interactive Drag-and-Drop Canvas -->
          <div
            ref="canvasRef"
            class="vqb-canvas"
            @dragover="onCanvasDragOver"
            @drop="onCanvasDrop"
          >
            <div
              class="vqb-canvas-stage"
              :style="{ width: `${canvasSize.width}px`, height: `${canvasSize.height}px` }"
            >
              <!-- SVG Join Lines Layer -->
              <svg
                class="vqb-svg-layer"
                :width="canvasSize.width"
                :height="canvasSize.height"
              >
                <g v-for="line in joinLineGeometries" :key="line.join.id">
                  <path
                    :d="line.pathD"
                    class="vqb-join-path"
                    :class="`jt-${line.join.joinType.toLowerCase()}`"
                  />
                  <g
                    class="vqb-join-badge"
                    :transform="`translate(${line.midX}, ${line.midY})`"
                    @click="cycleJoinType(line.join)"
                  >
                    <rect x="-32" y="-11" width="64" height="22" rx="11" />
                    <text text-anchor="middle" y="4">{{ line.join.joinType }}</text>
                    <title>点击切换关联类型 (INNER / LEFT / RIGHT / FULL)</title>
                  </g>
                </g>
              </svg>

              <!-- Draggable Table Cards -->
              <div
                v-for="tbl in model.tables"
                :key="tbl.id"
                class="vqb-table-card"
                :style="{ left: `${tbl.x}px`, top: `${tbl.y}px`, width: `${CARD_WIDTH}px` }"
              >
                <div class="vqb-card-head" @mousedown="startCardDrag($event, tbl)">
                  <strong class="mono vqb-card-title" :title="tbl.name">{{ tbl.name }}</strong>
                  <input
                    v-model="tbl.alias"
                    class="vqb-alias-input mono"
                    title="表别名"
                    @input="sqlDirty = false"
                  />
                  <button
                    type="button"
                    class="vqb-card-mini-btn"
                    title="全选该表字段"
                    @click.stop="selectAllColumnsOfTable(tbl)"
                  >
                    全选
                  </button>
                  <button
                    type="button"
                    class="vqb-card-mini-btn danger"
                    title="从画布移除"
                    @click.stop="removeTableFromCanvas(tbl.id)"
                  >
                    ×
                  </button>
                </div>

                <div class="vqb-card-cols">
                  <div
                    v-for="col in tbl.columns"
                    :key="col.name"
                    class="vqb-col-row"
                    :class="{
                      linking:
                        pendingLinkSource?.tableId === tbl.id && pendingLinkSource?.col === col.name,
                    }"
                    @dragover.prevent
                    @drop="onColumnPortDrop($event, tbl.id, col.name)"
                  >
                    <label class="vqb-col-check">
                      <input
                        type="checkbox"
                        :checked="isColumnProjected(tbl.id, col.name)"
                        @change="toggleColumnProjection(tbl.id, col.name)"
                      />
                      <span v-if="col.isPrimaryKey" class="vqb-pk-pill">PK</span>
                      <span class="mono vqb-col-name" :title="col.comment || col.name">
                        {{ col.name }}
                      </span>
                    </label>
                    <span class="vqb-col-type">{{ col.dataType || '' }}</span>
                    <button
                      type="button"
                      class="vqb-port-btn"
                      draggable="true"
                      title="拖拽到另一张表字段或先后点击两个字段以建立 JOIN 关联"
                      @dragstart="onColumnPortDragStart($event, tbl.id, col.name)"
                      @click.stop="handlePortClick(tbl.id, col.name)"
                    >
                      ○
                    </button>
                  </div>
                  <div v-if="tbl.columns.length === 0" class="vqb-empty-cols">无字段元数据</div>
                </div>
              </div>

              <div v-if="model.tables.length === 0" class="vqb-canvas-placeholder">
                从左侧拖拽或双击数据表到画布中，勾选字段、拖拽字段圆点即可可视化生成多表 JOIN 查询；也可直接在下方编辑 SQL 后反向同步画布。
              </div>
            </div>
          </div>

          <!-- Bottom Clause Builder & Bidirectional SQL Tabs -->
          <div class="vqb-bottom-panel">
            <div class="vqb-tabs-bar">
              <div style="display: flex; gap: 4px; flex-wrap: wrap">
                <button
                  type="button"
                  class="vqb-tab-btn"
                  :class="{ active: activeBottomTab === 'sql' }"
                  @click="activeBottomTab = 'sql'"
                >
                  双向 SQL 预览
                </button>
                <button
                  type="button"
                  class="vqb-tab-btn"
                  :class="{ active: activeBottomTab === 'select' }"
                  @click="activeBottomTab = 'select'"
                >
                  输出列 ({{ model.projections.length }})
                </button>
                <button
                  type="button"
                  class="vqb-tab-btn"
                  :class="{ active: activeBottomTab === 'joins' }"
                  @click="activeBottomTab = 'joins'"
                >
                  表关联 ({{ model.joins.length }})
                </button>
                <button
                  type="button"
                  class="vqb-tab-btn"
                  :class="{ active: activeBottomTab === 'where' }"
                  @click="activeBottomTab = 'where'"
                >
                  筛选 WHERE ({{ model.whereConditions.length }})
                </button>
                <button
                  type="button"
                  class="vqb-tab-btn"
                  :class="{ active: activeBottomTab === 'group' }"
                  @click="activeBottomTab = 'group'"
                >
                  分组 / 排序 ({{ model.groupBy.length + model.orderBy.length }})
                </button>
              </div>

              <div class="vqb-quick-flags">
                <label class="commercial-check">
                  <input v-model="model.distinct" type="checkbox" @change="sqlDirty = false" />
                  <span>DISTINCT</span>
                </label>
                <span class="vqb-muted">LIMIT</span>
                <input
                  v-model.number="model.limit"
                  type="number"
                  min="1"
                  class="field vqb-limit-input mono"
                  placeholder="不限"
                  @input="sqlDirty = false"
                />
              </div>
            </div>

            <!-- Tab: Bidirectional SQL -->
            <div v-if="activeBottomTab === 'sql'" class="vqb-tab-content">
              <div class="vqb-sql-toolbar">
                <span class="vqb-muted">
                  画布与 SQL 实时双向联动：修改下方 SELECT SQL 后可反向同步至画布
                </span>
                <div style="display: flex; gap: 6px">
                  <button
                    type="button"
                    class="btn btn-sm btn-primary"
                    @click="reverseSyncFromSql"
                  >
                    从 SQL 反向同步画布
                  </button>
                  <button type="button" class="btn btn-sm" @click="copySql">复制 SQL</button>
                </div>
              </div>
              <div v-if="parseWarnings.length > 0" class="vqb-warn-strip">
                {{ parseWarnings.join('；') }}
              </div>
              <textarea
                v-model="editableSql"
                class="field mono vqb-sql-editor"
                rows="5"
                placeholder="拖入数据表自动生成 SQL，或在此粘贴 SELECT SQL 后点击「从 SQL 反向同步画布」..."
                @input="sqlDirty = true"
              />
            </div>

            <!-- Tab: Projections -->
            <div v-else-if="activeBottomTab === 'select'" class="vqb-tab-content">
              <div class="vqb-sub-head">
                <span class="vqb-muted">配置输出字段、聚合函数与列别名</span>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="model.tables.length === 0"
                  @click="addProjectionRow"
                >
                  + 添加输出列
                </button>
              </div>
              <div class="vqb-clause-list">
                <div v-for="(p, idx) in model.projections" :key="idx" class="vqb-clause-row">
                  <select v-model="p.tableId" class="field vqb-sm" @change="sqlDirty = false">
                    <option v-for="t in model.tables" :key="t.id" :value="t.id">
                      {{ labelOfTableId(t.id) }}
                    </option>
                  </select>
                  <select v-model="p.col" class="field vqb-sm mono" @change="sqlDirty = false">
                    <option value="*">*</option>
                    <option v-for="c in columnsOfTableId(p.tableId)" :key="c.name" :value="c.name">
                      {{ c.name }}
                    </option>
                  </select>
                  <select v-model="p.aggregate" class="field vqb-sm" style="width: 110px" @change="sqlDirty = false">
                    <option v-for="a in AGG_FUNCS" :key="a.value" :value="a.value">
                      {{ a.label }}
                    </option>
                  </select>
                  <input
                    v-model="p.alias"
                    class="field vqb-sm mono"
                    placeholder="列别名 (AS)"
                    @input="sqlDirty = false"
                  />
                  <button type="button" class="btn btn-sm" @click="removeProjectionRow(idx)">
                    移除
                  </button>
                </div>
                <div v-if="model.projections.length === 0" class="vqb-empty-clause">
                  未指定列时默认输出 <code>*</code>，可在画布卡片中勾选字段或点击「+ 添加输出列」
                </div>
              </div>
            </div>

            <!-- Tab: Joins -->
            <div v-else-if="activeBottomTab === 'joins'" class="vqb-tab-content">
              <div class="vqb-sub-head">
                <span class="vqb-muted">管理表间 JOIN 类型与 ON 关联列</span>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="model.tables.length < 2"
                  @click="
                    addManualJoin(
                      model.tables[0].id,
                      model.tables[0].columns[0]?.name ?? 'id',
                      model.tables[1].id,
                      model.tables[1].columns[0]?.name ?? 'id',
                      'INNER',
                    )
                  "
                >
                  + 手动添加关联
                </button>
              </div>
              <div class="vqb-clause-list">
                <div v-for="j in model.joins" :key="j.id" class="vqb-clause-row">
                  <select v-model="j.joinType" class="field vqb-sm" style="width: 100px" @change="sqlDirty = false">
                    <option v-for="jt in JOIN_TYPES" :key="jt" :value="jt">{{ jt }} JOIN</option>
                  </select>
                  <select v-model="j.leftTableId" class="field vqb-sm" @change="sqlDirty = false">
                    <option v-for="t in model.tables" :key="t.id" :value="t.id">{{ labelOfTableId(t.id) }}</option>
                  </select>
                  <select v-model="j.leftCol" class="field vqb-sm mono" @change="sqlDirty = false">
                    <option v-for="c in columnsOfTableId(j.leftTableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                  </select>
                  <span>=</span>
                  <select v-model="j.rightTableId" class="field vqb-sm" @change="sqlDirty = false">
                    <option v-for="t in model.tables" :key="t.id" :value="t.id">{{ labelOfTableId(t.id) }}</option>
                  </select>
                  <select v-model="j.rightCol" class="field vqb-sm mono" @change="sqlDirty = false">
                    <option v-for="c in columnsOfTableId(j.rightTableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                  </select>
                  <button type="button" class="btn btn-sm" @click="removeJoin(j.id)">删除</button>
                </div>
                <div v-if="model.joins.length === 0" class="vqb-empty-clause">
                  暂无关联连线，可拖拽画布字段右侧圆点连接两张表，或点击上方「智能推荐关联」
                </div>
              </div>
            </div>

            <!-- Tab: WHERE -->
            <div v-else-if="activeBottomTab === 'where'" class="vqb-tab-content">
              <div class="vqb-sub-head">
                <span class="vqb-muted">支持字面量、逗号分隔 IN 列表、BETWEEN 及 :param 参数占位符</span>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="model.tables.length === 0"
                  @click="addWhereRow"
                >
                  + 添加条件
                </button>
              </div>
              <div class="vqb-clause-list">
                <div v-for="(w, idx) in model.whereConditions" :key="w.id" class="vqb-clause-row">
                  <select
                    v-if="idx > 0"
                    v-model="w.combinator"
                    class="field vqb-sm"
                    style="width: 72px"
                    @change="sqlDirty = false"
                  >
                    <option value="AND">AND</option>
                    <option value="OR">OR</option>
                  </select>
                  <span v-else class="vqb-where-lead">WHERE</span>
                  <select v-model="w.tableId" class="field vqb-sm" @change="sqlDirty = false">
                    <option v-for="t in model.tables" :key="t.id" :value="t.id">{{ labelOfTableId(t.id) }}</option>
                  </select>
                  <select v-model="w.col" class="field vqb-sm mono" @change="sqlDirty = false">
                    <option v-for="c in columnsOfTableId(w.tableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                  </select>
                  <select v-model="w.op" class="field vqb-sm mono" style="width: 112px" @change="sqlDirty = false">
                    <option v-for="op in WHERE_OPS" :key="op" :value="op">{{ op }}</option>
                  </select>
                  <input
                    v-if="w.op !== 'IS NULL' && w.op !== 'IS NOT NULL'"
                    v-model="w.value"
                    class="field vqb-sm mono"
                    style="flex: 1"
                    :placeholder="w.op === 'BETWEEN' ? '如 10, 100' : w.op.includes('IN') ? '如 1, 2, 3' : '值或 :param'"
                    @input="sqlDirty = false"
                  />
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="model.whereConditions.splice(idx, 1); sqlDirty = false"
                  >
                    移除
                  </button>
                </div>
                <div v-if="model.whereConditions.length === 0" class="vqb-empty-clause">
                  暂无 WHERE 过滤条件
                </div>
              </div>
            </div>

            <!-- Tab: GROUP / HAVING / ORDER -->
            <div v-else class="vqb-tab-content">
              <div class="vqb-three-col">
                <div class="vqb-sub-box">
                  <div class="vqb-sub-head">
                    <strong>GROUP BY</strong>
                    <button type="button" class="btn btn-sm" :disabled="model.tables.length === 0" @click="addGroupByRow">+</button>
                  </div>
                  <div v-for="(g, idx) in model.groupBy" :key="idx" class="vqb-clause-row">
                    <select v-model="g.tableId" class="field vqb-sm" @change="sqlDirty = false">
                      <option v-for="t in model.tables" :key="t.id" :value="t.id">{{ t.alias }}</option>
                    </select>
                    <select v-model="g.col" class="field vqb-sm mono" style="flex: 1" @change="sqlDirty = false">
                      <option v-for="c in columnsOfTableId(g.tableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                    </select>
                    <button type="button" class="btn btn-sm" @click="model.groupBy.splice(idx, 1); sqlDirty = false">×</button>
                  </div>
                </div>

                <div class="vqb-sub-box">
                  <div class="vqb-sub-head">
                    <strong>HAVING</strong>
                    <button type="button" class="btn btn-sm" :disabled="model.tables.length === 0" @click="addHavingRow">+</button>
                  </div>
                  <div v-for="(h, idx) in model.having" :key="h.id" class="vqb-clause-row">
                    <select v-model="h.aggregate" class="field vqb-sm" style="width: 78px" @change="sqlDirty = false">
                      <option value="COUNT">COUNT</option>
                      <option value="SUM">SUM</option>
                      <option value="AVG">AVG</option>
                      <option value="MIN">MIN</option>
                      <option value="MAX">MAX</option>
                    </select>
                    <select v-model="h.col" class="field vqb-sm mono" style="width: 90px" @change="sqlDirty = false">
                      <option value="*">*</option>
                      <option v-for="c in columnsOfTableId(h.tableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                    </select>
                    <select v-model="h.op" class="field vqb-sm mono" style="width: 58px" @change="sqlDirty = false">
                      <option v-for="op in HAVING_OPS" :key="op" :value="op">{{ op }}</option>
                    </select>
                    <input v-model="h.value" class="field vqb-sm mono" style="width: 64px" @input="sqlDirty = false" />
                    <button type="button" class="btn btn-sm" @click="model.having.splice(idx, 1); sqlDirty = false">×</button>
                  </div>
                </div>

                <div class="vqb-sub-box">
                  <div class="vqb-sub-head">
                    <strong>ORDER BY</strong>
                    <button type="button" class="btn btn-sm" :disabled="model.tables.length === 0" @click="addOrderByRow">+</button>
                  </div>
                  <div v-for="(o, idx) in model.orderBy" :key="o.id" class="vqb-clause-row">
                    <select v-model="o.tableId" class="field vqb-sm" @change="sqlDirty = false">
                      <option v-for="t in model.tables" :key="t.id" :value="t.id">{{ t.alias }}</option>
                    </select>
                    <select v-model="o.col" class="field vqb-sm mono" style="flex: 1" @change="sqlDirty = false">
                      <option v-for="c in columnsOfTableId(o.tableId)" :key="c.name" :value="c.name">{{ c.name }}</option>
                    </select>
                    <select v-model="o.direction" class="field vqb-sm" style="width: 70px" @change="sqlDirty = false">
                      <option value="ASC">ASC</option>
                      <option value="DESC">DESC</option>
                    </select>
                    <button type="button" class="btn btn-sm" @click="model.orderBy.splice(idx, 1); sqlDirty = false">×</button>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.vqb-backdrop {
  z-index: 109;
}

.vqb-modal {
  width: min(1240px, 96vw);
  height: min(860px, 92dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.vqb-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 10px;
  flex-wrap: wrap;
}

.vqb-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
}

.vqb-top-controls {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.vqb-compact-select {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
  max-width: 175px;
}

.vqb-body {
  display: grid;
  grid-template-columns: 245px minmax(0, 1fr);
  flex: 1;
  min-height: 0;
}

.vqb-palette {
  border-right: 1px solid var(--border);
  background: var(--bg-raised);
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 7px;
  min-height: 0;
}

.vqb-palette-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  font-size: 12px;
}

.vqb-search {
  height: 28px;
  font-size: 12px;
}

.vqb-palette-list {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.vqb-palette-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 8px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  cursor: grab;
}

.vqb-palette-item:hover {
  border-color: var(--accent);
}

.vqb-palette-item-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.vqb-tbl-name {
  font-size: 12px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vqb-tbl-comment {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vqb-add-btn {
  padding: 1px 7px;
  min-width: 24px;
}

.vqb-workspace {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

.vqb-suggest-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  background: var(--accent-soft);
  border-bottom: 1px solid var(--border-subtle);
  overflow-x: auto;
}

.vqb-suggest-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--accent);
  white-space: nowrap;
}

.vqb-suggest-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  color: var(--text-primary);
  border-radius: 999px;
  padding: 2px 9px;
  font-size: 11px;
  cursor: pointer;
  white-space: nowrap;
}

.vqb-suggest-chip:hover {
  border-color: var(--accent);
}

.vqb-origin-tag {
  padding: 0 5px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 600;
}

.vqb-origin-tag.origin-physical_fk {
  background: var(--dev-bg);
  color: var(--dev);
}

.vqb-origin-tag.origin-virtual_fk {
  background: var(--accent-soft);
  color: var(--accent);
}

.vqb-origin-tag.origin-convention {
  background: var(--test-bg);
  color: var(--test);
}

.vqb-canvas {
  flex: 1;
  min-height: 230px;
  overflow: auto;
  position: relative;
  background-color: var(--bg-editor);
  background-image: radial-gradient(var(--border-subtle) 1px, transparent 1px);
  background-size: 18px 18px;
}

.vqb-canvas-stage {
  position: relative;
}

.vqb-svg-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
}

.vqb-join-path {
  fill: none;
  stroke: var(--accent);
  stroke-width: 2;
}

.vqb-join-path.jt-left {
  stroke: #10b981;
}

.vqb-join-path.jt-right {
  stroke: #f59e0b;
}

.vqb-join-path.jt-full {
  stroke: #8b5cf6;
  stroke-dasharray: 5, 3;
}

.vqb-join-badge {
  pointer-events: all;
  cursor: pointer;
}

.vqb-join-badge rect {
  fill: var(--bg-elevated);
  stroke: var(--accent);
  stroke-width: 1.4;
}

.vqb-join-badge text {
  fill: var(--accent);
  font-size: 10px;
  font-weight: 700;
}

.vqb-table-card {
  position: absolute;
  border-radius: 9px;
  border: 1px solid var(--border-strong);
  background: var(--bg-elevated);
  box-shadow: 0 6px 18px rgba(0, 0, 0, 0.14);
  overflow: hidden;
}

.vqb-card-head {
  height: 36px;
  padding: 0 8px;
  display: flex;
  align-items: center;
  gap: 5px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border-subtle);
  cursor: move;
}

.vqb-card-title {
  flex: 1;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vqb-alias-input {
  width: 36px;
  height: 20px;
  font-size: 11px;
  text-align: center;
  border: 1px solid var(--border);
  border-radius: 4px;
  background: var(--bg-editor);
  color: var(--accent);
  padding: 0 2px;
}

.vqb-card-mini-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11px;
  cursor: pointer;
  padding: 2px 4px;
  border-radius: 4px;
}

.vqb-card-mini-btn:hover {
  background: var(--bg-hover);
}

.vqb-card-mini-btn.danger:hover {
  color: var(--prod);
}

.vqb-card-cols {
  max-height: 260px;
  overflow-y: auto;
}

.vqb-col-row {
  height: 25px;
  padding: 0 7px;
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  border-bottom: 1px solid var(--border-subtle);
}

.vqb-col-row:last-child {
  border-bottom: none;
}

.vqb-col-row.linking {
  background: var(--accent-soft);
}

.vqb-col-check {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex: 1;
  min-width: 0;
  cursor: pointer;
}

.vqb-pk-pill {
  font-size: 9px;
  font-weight: 700;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--test-bg);
  color: var(--test);
}

.vqb-col-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vqb-col-type {
  font-size: 10px;
  color: var(--text-muted);
  max-width: 62px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vqb-port-btn {
  border: none;
  background: transparent;
  color: var(--accent);
  cursor: crosshair;
  font-size: 12px;
  line-height: 1;
  padding: 0 3px;
}

.vqb-canvas-placeholder {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 28px;
  text-align: center;
  font-size: 13px;
  color: var(--text-muted);
  pointer-events: none;
}

.vqb-bottom-panel {
  border-top: 1px solid var(--border);
  background: var(--bg-raised);
  height: 245px;
  display: flex;
  flex-direction: column;
}

.vqb-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.vqb-tab-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 4px 10px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.vqb-tab-btn.active {
  background: var(--accent-soft);
  color: var(--accent);
}

.vqb-quick-flags {
  display: flex;
  align-items: center;
  gap: 8px;
}

.vqb-limit-input {
  width: 74px;
  height: 24px;
  padding: 1px 6px;
  font-size: 11.5px;
}

.vqb-tab-content {
  flex: 1;
  padding: 8px 12px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.vqb-sql-toolbar,
.vqb-sub-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}

.vqb-warn-strip {
  padding: 5px 9px;
  border-radius: 6px;
  background: var(--test-bg);
  color: var(--test);
  font-size: 11.5px;
}

.vqb-sql-editor {
  flex: 1;
  width: 100%;
  font-size: 12px;
  resize: none;
}

.vqb-clause-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.vqb-clause-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.vqb-sm {
  height: 26px;
  padding: 2px 7px;
  font-size: 11.5px;
}

.vqb-where-lead {
  width: 72px;
  text-align: center;
  font-size: 11px;
  font-weight: 700;
  color: var(--accent);
}

.vqb-three-col {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.vqb-sub-box {
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  padding: 7px;
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.vqb-empty-side,
.vqb-empty-cols,
.vqb-empty-clause {
  padding: 14px;
  text-align: center;
  font-size: 11.5px;
  color: var(--text-muted);
}

.vqb-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 900px) {
  .vqb-body {
    grid-template-columns: 1fr;
  }
  .vqb-three-col {
    grid-template-columns: 1fr;
  }
}
</style>
