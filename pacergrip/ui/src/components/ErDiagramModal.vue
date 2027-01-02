<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import type { ColumnMeta, ConnectionProfile, ForeignKeyMeta, TableMeta } from '../api/ipc';
import {
  downloadTextFile,
  getEngineDisplayName,
  inferErRelationships,
  type ErEdge,
  type ErNodeLayout,
} from '../utils/sqlTools';
import {
  computeForceDirectedErdLayout,
  computeLayeredErdLayout,
  estimateErdCardHeight,
  generateErdForwardDdl,
  generateErdMermaid,
  generateErdPlantUml,
  splitDdlStatements,
  type ErdColumnModel,
  type ErdForeignKeyModel,
  type ErdTableModel,
  type FkCascadeAction,
} from '../utils/erdForwardDdl';
import { loadVirtualFkRules } from '../utils/virtualFkAndDict';
import {
  exportErToDbml,
  getCrowsFootMarkerDefs,
  inferEdgeCardinality,
  parseDbmlToErModel,
  resolveCrowsFootEdgeMarkers,
  type CrowsFootCardinality,
  type ErStickyNote,
  type ErSubjectArea,
} from '../utils/competitorStudioTools';
import {
  deleteErModelSnapshot,
  diffErModelWithSchema,
  loadErModelSnapshots,
  parseErModelSnapshot,
  saveErModelSnapshot,
  serializeErModelSnapshot,
  type ErSchemaDiffResult,
  type PacerErModelSnapshot,
} from '../utils/zenithStudioTools';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  profile: ConnectionProfile | null;
  dbName: string;
  tables: TableMeta[];
  columnsByKey: Record<string, ColumnMeta[]>;
  foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'query-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (
    e: 'run-statements',
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb?: boolean,
  ): void;
  (e: 'notify', message: string): void;
}>();

function engineKeyOf(prof: ConnectionProfile | null | undefined): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const svgRef = ref<SVGSVGElement | null>(null);
const filterText = ref('');
const onlyKeysMode = ref(false);
const zoom = ref(1);
const panX = ref(0);
const panY = ref(0);
const selectedTable = ref('');
const customPositions = reactive<Record<string, { x: number; y: number }>>({});

// Forward modeling local state (layered non-destructively over props metadata)
const draftTables = ref<ErdTableModel[]>([]);
const editedColumnsByTable = reactive<Record<string, ErdColumnModel[]>>({});
const editedCommentByTable = reactive<Record<string, string>>({});
const draftForeignKeys = ref<ErdForeignKeyModel[]>([]);

// Interactive panels / modes
const sidePanelMode = ref<'none' | 'new-table' | 'edit-table' | 'add-fk' | 'export' | 'dbml' | 'annotations' | 'versions'>('none');
const exportTab = ref<'ddl' | 'mermaid' | 'plantuml' | 'dbml'>('ddl');
const ddlDropIfExists = ref(false);
const ddlIncludeFks = ref(true);
const ddlIncludeComments = ref(true);
const ddlDialectOverride = ref('');

// v0.10.29 Model-First .pacer-model.json snapshots & Model <-> Live two-way ALTER sync
const modelSnapshots = ref<PacerErModelSnapshot[]>([]);
const snapshotTagInput = ref('');
const snapshotNotesInput = ref('');
const compareSnapshotId = ref('');
const twoWaySyncDirection = ref<'model_to_live' | 'live_to_model'>('model_to_live');
const modelFileInputRef = ref<HTMLInputElement | null>(null);

// Polish #9: Crow's Foot / Logical-Physical View / Subject Areas / Sticky Notes / DBML Bidirectional
const edgeStyle = ref<'standard' | 'crows-foot'>('crows-foot');
const modelViewMode = ref<'physical' | 'logical'>('physical');
const subjectAreas = ref<ErSubjectArea[]>([]);
const stickyNotes = ref<ErStickyNote[]>([]);
const edgeCardinalityOverrides = reactive<Record<string, CrowsFootCardinality>>({});
const dbmlEditorText = ref('');
const dbmlParseWarnings = ref<string[]>([]);

const SUBJECT_AREA_COLORS = ['#3574f0', '#2ea043', '#d29922', '#8b5cf6', '#ec4899', '#06b6d4'];
const STICKY_NOTE_COLORS = ['#fef3c7', '#dbeafe', '#dcfce7', '#fce7f3', '#ede9fe'];

const newAreaDraft = reactive({ name: '核心交易域', color: '#3574f0', width: 580, height: 340 });
const newNoteDraft = reactive({ title: '架构说明', content: '记录关键索引策略或拆分边界说明', color: '#fef3c7' });

const crowsFootMarkers = computed(() =>
  getCrowsFootMarkerDefs({ normal: '#6f737a', highlight: '#3574f0', draft: '#338555' }),
);

// Connect-to-create-FK mode on canvas
const fkLinkMode = ref(false);
const fkLinkSourceTable = ref('');

// New table form
const newTableName = ref('');
const newTableComment = ref('');
const newTableCols = ref<ErdColumnModel[]>([]);

// FK creation form
const fkDraft = reactive<{
  name: string;
  fromTable: string;
  fromColumn: string;
  toTable: string;
  toColumn: string;
  cardinality: CrowsFootCardinality;
  onDelete: FkCascadeAction;
  onUpdate: FkCascadeAction;
}>({
  name: '',
  fromTable: '',
  fromColumn: '',
  toTable: '',
  toColumn: '',
  cardinality: '1:N',
  onDelete: 'RESTRICT',
  onUpdate: 'CASCADE',
});

const dragState = ref<{
  mode: 'pan' | 'node' | 'area' | 'note';
  startX: number;
  startY: number;
  origX: number;
  origY: number;
  tableName?: string;
  itemId?: string;
} | null>(null);

const activeEngineKey = computed(
  () => ddlDialectOverride.value || engineKeyOf(props.profile),
);

const COMMON_TYPES = [
  'BIGINT',
  'INT',
  'TINYINT',
  'VARCHAR(64)',
  'VARCHAR(128)',
  'VARCHAR(255)',
  'TEXT',
  'DECIMAL(18,2)',
  'DATETIME',
  'TIMESTAMP',
  'DATE',
  'BOOLEAN',
  'JSON',
];

const mergedModels = computed<{ tables: ErdTableModel[]; fks: ErdForeignKeyModel[] }>(() => {
  if (!props.profile || !props.dbName) {
    return { tables: [], fks: [] };
  }
  const q = filterText.value.trim().toLowerCase();
  const baseTables = props.tables
    .filter((t) => !q || t.name.toLowerCase().includes(q))
    .slice(0, 48);

  const tables: ErdTableModel[] = baseTables.map((tbl) => {
    const rawCols =
      props.columnsByKey[`${props.profile!.id}:${props.dbName}:${tbl.name}`] ?? [];
    const overridden = editedColumnsByTable[tbl.name];
    return {
      tableName: tbl.name,
      comment: editedCommentByTable[tbl.name] ?? tbl.comment,
      estimatedRows: tbl.estimatedRows,
      columns: overridden
        ? overridden
        : rawCols.map((c) => ({
            name: c.name,
            dataType: c.dataType,
            nullable: c.nullable,
            isPrimaryKey: c.isPrimaryKey,
            defaultValue: c.defaultValue,
            comment: c.comment,
          })),
      isDraft: false,
    };
  });

  const existingLower = new Set(tables.map((t) => t.tableName.toLowerCase()));
  for (const dt of draftTables.value) {
    if (q && !dt.tableName.toLowerCase().includes(q)) continue;
    if (existingLower.has(dt.tableName.toLowerCase())) continue;
    tables.push({
      ...dt,
      columns: editedColumnsByTable[dt.tableName] ?? dt.columns,
      comment: editedCommentByTable[dt.tableName] ?? dt.comment,
      isDraft: true,
    });
    existingLower.add(dt.tableName.toLowerCase());
  }

  const inferred = inferErRelationships(
    tables.map((t) => ({
      tableName: t.tableName,
      comment: t.comment,
      estimatedRows: t.estimatedRows,
      columns: t.columns.map((c) => ({
        name: c.name,
        dataType: c.dataType,
        nullable: c.nullable,
        isPrimaryKey: c.isPrimaryKey,
        defaultValue: c.defaultValue ?? null,
        comment: c.comment ?? null,
      })),
    })),
  );

  const seen = new Set<string>();
  const fks: ErdForeignKeyModel[] = [];

  // 1. Explicit DB foreign keys
  for (const tbl of baseTables) {
    const dbFks =
      props.foreignKeysByKey?.[`${props.profile!.id}:${props.dbName}:${tbl.name}`] ?? [];
    for (const fk of dbFks) {
      if (!existingLower.has(fk.referencedTable.toLowerCase())) continue;
      const sig = `${tbl.name.toLowerCase()}->${fk.columnName.toLowerCase()}->${fk.referencedTable.toLowerCase()}`;
      if (seen.has(sig)) continue;
      seen.add(sig);
      fks.push({
        id: `fk:${tbl.name}:${fk.name}:${fk.columnName}`,
        name: fk.name,
        fromTable: tbl.name,
        fromColumn: fk.columnName,
        toTable: fk.referencedTable,
        toColumn: fk.referencedColumn,
        onDelete: (fk.onDelete as FkCascadeAction) || 'RESTRICT',
        onUpdate: (fk.onUpdate as FkCascadeAction) || 'RESTRICT',
        inferredReason: `外键约束 ${fk.name}`,
        isDraft: false,
      });
    }
  }

  // 2. User-drawn draft foreign keys
  for (const dfk of draftForeignKeys.value) {
    if (
      !existingLower.has(dfk.fromTable.toLowerCase()) ||
      !existingLower.has(dfk.toTable.toLowerCase())
    ) {
      continue;
    }
    const sig = `${dfk.fromTable.toLowerCase()}->${dfk.fromColumn.toLowerCase()}->${dfk.toTable.toLowerCase()}`;
    if (seen.has(sig)) continue;
    seen.add(sig);
    fks.push({ ...dfk, isDraft: true });
  }

  // 2.5 Client-side Virtual Foreign Key rules (enables ER links on physical-FK-free schemas)
  const virtualRules = loadVirtualFkRules().filter((r) => r.enabled);
  const tableNameByLower = new Map<string, string>();
  for (const tbl of tables) {
    tableNameByLower.set(tbl.tableName.toLowerCase(), tbl.tableName);
  }
  for (const tbl of tables) {
    const colLowerSet = new Set(tbl.columns.map((c) => c.name.toLowerCase()));
    for (const rule of virtualRules) {
      const pat = rule.sourceTablePattern.trim().toLowerCase();
      const tblMatch =
        pat === '*' ||
        pat === tbl.tableName.toLowerCase() ||
        (pat.includes('*') &&
          new RegExp(`^${pat.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*')}$`, 'i').test(
            tbl.tableName,
          ));
      if (!tblMatch) continue;
      if (!colLowerSet.has(rule.sourceColumn.toLowerCase())) continue;
      const targetCanonical = tableNameByLower.get(rule.targetTable.toLowerCase());
      if (!targetCanonical || targetCanonical.toLowerCase() === tbl.tableName.toLowerCase()) continue;
      const sig = `${tbl.tableName.toLowerCase()}->${rule.sourceColumn.toLowerCase()}->${targetCanonical.toLowerCase()}`;
      if (seen.has(sig)) continue;
      seen.add(sig);
      fks.push({
        id: `vfk:${rule.id}:${tbl.tableName}:${rule.sourceColumn}`,
        fromTable: tbl.tableName,
        fromColumn: rule.sourceColumn,
        toTable: targetCanonical,
        toColumn: rule.targetColumn,
        onDelete: 'RESTRICT',
        onUpdate: 'CASCADE',
        inferredReason: `虚拟外键${rule.note ? ` (${rule.note})` : ''}`,
        isDraft: false,
      });
    }
  }

  // 3. Inferred naming-convention relationships
  for (const inf of inferred.edges) {
    const sig = `${inf.fromTable.toLowerCase()}->${inf.fromColumn.toLowerCase()}->${inf.toTable.toLowerCase()}`;
    if (seen.has(sig)) continue;
    seen.add(sig);
    fks.push({
      id: inf.id,
      fromTable: inf.fromTable,
      fromColumn: inf.fromColumn,
      toTable: inf.toTable,
      toColumn: inf.toColumn,
      onDelete: 'RESTRICT',
      onUpdate: 'CASCADE',
      inferredReason: `推断关联: ${inf.inferredReason}`,
      isDraft: false,
    });
  }

  return { tables, fks };
});

interface CanvasNode extends ErNodeLayout {
  isDraft?: boolean;
}

const positionedNodes = computed<CanvasNode[]>(() => {
  const tables = mergedModels.value.tables;
  const cardWidth = 256;
  const colGap = 68;
  const rowGap = 52;
  const colsPerRow = tables.length <= 4 ? 2 : tables.length <= 9 ? 3 : 4;
  let curY = 48;
  let rowMaxH = 0;

  return tables.map((tbl, i) => {
    const gridCol = i % colsPerRow;
    if (gridCol === 0 && i > 0) {
      curY += rowMaxH + rowGap;
      rowMaxH = 0;
    }
    const h = estimateErdCardHeight(tbl.columns.length);
    rowMaxH = Math.max(rowMaxH, h);
    const defaultX = 48 + gridCol * (cardWidth + colGap);
    const defaultY = curY;
    const custom = customPositions[tbl.tableName];

    return {
      tableName: tbl.tableName,
      comment: tbl.comment,
      estimatedRows: tbl.estimatedRows,
      columns: tbl.columns.map((c) => ({
        name: c.name,
        dataType: c.dataType,
        nullable: c.nullable,
        isPrimaryKey: c.isPrimaryKey,
        defaultValue: c.defaultValue ?? null,
        comment: c.comment ?? null,
      })),
      x: custom ? custom.x : defaultX,
      y: custom ? custom.y : defaultY,
      width: cardWidth,
      height: h,
      isDraft: tbl.isDraft,
    };
  });
});

const nodeMap = computed(() => {
  const map = new Map<string, CanvasNode>();
  for (const n of positionedNodes.value) map.set(n.tableName, n);
  return map;
});

const baseGraph = computed(() => ({
  nodes: positionedNodes.value,
  edges: mergedModels.value.fks,
}));

const selectedTableModel = computed(
  () => mergedModels.value.tables.find((t) => t.tableName === selectedTable.value) ?? null,
);

function displayedColumns(node: ErNodeLayout): ColumnMeta[] {
  const cols = onlyKeysMode.value
    ? node.columns.filter(
        (c) =>
          c.isPrimaryKey ||
          c.name.toLowerCase().endsWith('_id') ||
          c.name.toLowerCase() === 'id',
      )
    : node.columns;
  return cols.slice(0, 10);
}

function edgePathD(edge: ErEdge | ErdForeignKeyModel): string {
  const from = nodeMap.value.get(edge.fromTable);
  const to = nodeMap.value.get(edge.toTable);
  if (!from || !to) return '';
  if (from.tableName === to.tableName) {
    const sx = from.x + from.width;
    const sy = from.y + 42;
    return `M ${sx} ${sy} C ${sx + 52} ${sy - 28}, ${sx + 52} ${sy + 48}, ${sx} ${sy + 20}`;
  }
  const fromRight = from.x + from.width / 2 < to.x + to.width / 2;
  const x1 = fromRight ? from.x + from.width : from.x;
  const y1 = from.y + Math.min(from.height / 2, 70);
  const x2 = fromRight ? to.x : to.x + to.width;
  const y2 = to.y + Math.min(to.height / 2, 70);
  const dx = Math.max(48, Math.abs(x2 - x1) * 0.45);
  const cx1 = fromRight ? x1 + dx : x1 - dx;
  const cx2 = fromRight ? x2 - dx : x2 + dx;
  return `M ${x1} ${y1} C ${cx1} ${y1}, ${cx2} ${y2}, ${x2} ${y2}`;
}

function isEdgeHighlighted(edge: ErdForeignKeyModel): boolean {
  if (!selectedTable.value) return false;
  return edge.fromTable === selectedTable.value || edge.toTable === selectedTable.value;
}

function getEdgeCardinality(edge: ErdForeignKeyModel): CrowsFootCardinality {
  const override = edgeCardinalityOverrides[edge.id];
  if (override) return override;
  return inferEdgeCardinality(edge, mergedModels.value.tables);
}

function getEdgeTone(edge: ErdForeignKeyModel): 'normal' | 'highlight' | 'draft' {
  if (edge.isDraft) return 'draft';
  if (isEdgeHighlighted(edge)) return 'highlight';
  return 'normal';
}

function getEdgeMarkerStart(edge: ErdForeignKeyModel): string | undefined {
  if (edgeStyle.value !== 'crows-foot') return undefined;
  return resolveCrowsFootEdgeMarkers(getEdgeCardinality(edge), getEdgeTone(edge)).markerStart;
}

function getEdgeMarkerEnd(edge: ErdForeignKeyModel): string {
  const tone = getEdgeTone(edge);
  if (edgeStyle.value === 'crows-foot') {
    return resolveCrowsFootEdgeMarkers(getEdgeCardinality(edge), tone).markerEnd;
  }
  if (tone === 'draft') return 'url(#pacer-er-arrow-draft)';
  if (tone === 'highlight') return 'url(#pacer-er-arrow-hi)';
  return 'url(#pacer-er-arrow)';
}

function edgeMidpoint(edge: ErdForeignKeyModel): { x: number; y: number } | null {
  const from = nodeMap.value.get(edge.fromTable);
  const to = nodeMap.value.get(edge.toTable);
  if (!from || !to) return null;
  if (from.tableName === to.tableName) {
    return { x: from.x + from.width + 44, y: from.y + 52 };
  }
  const fromRight = from.x + from.width / 2 < to.x + to.width / 2;
  const x1 = fromRight ? from.x + from.width : from.x;
  const y1 = from.y + Math.min(from.height / 2, 70);
  const x2 = fromRight ? to.x : to.x + to.width;
  const y2 = to.y + Math.min(to.height / 2, 70);
  return { x: Math.round((x1 + x2) / 2), y: Math.round((y1 + y2) / 2) - 5 };
}

function logicalTableTitle(node: CanvasNode): string {
  if (modelViewMode.value === 'logical' && node.comment?.trim()) {
    return node.comment.trim().slice(0, 22);
  }
  return node.tableName;
}

function logicalColName(col: ColumnMeta): string {
  if (modelViewMode.value === 'logical' && col.comment?.trim()) {
    return col.comment.trim().slice(0, 18);
  }
  return col.name;
}

function logicalColType(col: ColumnMeta): string {
  if (modelViewMode.value !== 'logical') return col.dataType;
  const dt = (col.dataType || '').toLowerCase();
  if (dt.includes('int') || dt.includes('serial')) return '整数';
  if (dt.includes('dec') || dt.includes('num') || dt.includes('float') || dt.includes('double')) return '数值';
  if (dt.includes('date') || dt.includes('time')) return '日期时间';
  if (dt.includes('bool') || dt.includes('bit')) return '布尔';
  if (dt.includes('json')) return '结构文档';
  if (dt.includes('text') || dt.includes('char') || dt.includes('clob')) return '文本';
  return col.dataType;
}

const canvasExtent = computed(() => {
  let maxX = 1140;
  let maxY = 740;
  for (const n of positionedNodes.value) {
    maxX = Math.max(maxX, n.x + n.width + 96);
    maxY = Math.max(maxY, n.y + n.height + 96);
  }
  for (const a of subjectAreas.value) {
    maxX = Math.max(maxX, a.x + a.width + 80);
    maxY = Math.max(maxY, a.y + a.height + 80);
  }
  for (const note of stickyNotes.value) {
    maxX = Math.max(maxX, note.x + note.width + 80);
    maxY = Math.max(maxY, note.y + note.height + 80);
  }
  return { width: maxX, height: maxY };
});

// ==================== Layout Engines ====================

function applyLayeredLayout() {
  const layout = computeLayeredErdLayout(mergedModels.value.tables, mergedModels.value.fks);
  for (const k of Object.keys(customPositions)) delete customPositions[k];
  for (const [tbl, pos] of Object.entries(layout)) {
    customPositions[tbl] = { x: pos.x, y: pos.y };
  }
  panX.value = 0;
  panY.value = 0;
  emit('notify', '已应用外键依赖自动分层布局');
}

function applyForceLayout() {
  const layout = computeForceDirectedErdLayout(mergedModels.value.tables, mergedModels.value.fks);
  for (const k of Object.keys(customPositions)) delete customPositions[k];
  for (const [tbl, pos] of Object.entries(layout)) {
    customPositions[tbl] = { x: pos.x, y: pos.y };
  }
  panX.value = 0;
  panY.value = 0;
  emit('notify', '已应用力导向关系聚类布局');
}

function resetView() {
  zoom.value = 1;
  panX.value = 0;
  panY.value = 0;
  for (const k of Object.keys(customPositions)) delete customPositions[k];
}

// ==================== Forward Modeling Actions ====================

function openNewTableDrawer() {
  fkLinkMode.value = false;
  fkLinkSourceTable.value = '';
  newTableName.value = `biz_entity_${draftTables.value.length + 1}`;
  newTableComment.value = '';
  newTableCols.value = [
    {
      name: 'id',
      dataType: 'BIGINT',
      nullable: false,
      isPrimaryKey: true,
      autoIncrement: true,
      defaultValue: '',
      comment: '主键ID',
    },
    {
      name: 'name',
      dataType: 'VARCHAR(128)',
      nullable: false,
      isPrimaryKey: false,
      autoIncrement: false,
      defaultValue: '',
      comment: '名称',
    },
    {
      name: 'created_at',
      dataType: 'DATETIME',
      nullable: false,
      isPrimaryKey: false,
      autoIncrement: false,
      defaultValue: 'CURRENT_TIMESTAMP',
      comment: '创建时间',
    },
  ];
  sidePanelMode.value = 'new-table';
}

function commitNewTable() {
  const tName = newTableName.value.trim();
  if (!tName) {
    emit('notify', '请填写新建表名');
    return;
  }
  if (mergedModels.value.tables.some((t) => t.tableName.toLowerCase() === tName.toLowerCase())) {
    emit('notify', `数据表 ${tName} 已存在`);
    return;
  }
  const cols = newTableCols.value.filter((c) => c.name.trim());
  if (cols.length === 0) {
    emit('notify', '请至少保留一个有效字段');
    return;
  }
  draftTables.value.push({
    tableName: tName,
    comment: newTableComment.value.trim(),
    columns: cols.map((c) => ({ ...c, name: c.name.trim() })),
    isDraft: true,
  });
  selectedTable.value = tName;
  customPositions[tName] = {
    x: Math.round(90 + (draftTables.value.length % 4) * 290),
    y: Math.round(80 + Math.floor(draftTables.value.length / 4) * 240),
  };
  sidePanelMode.value = 'none';
  emit('notify', `已在 ER 画布新建模型表 ${tName}`);
}

function openEditSelectedTable() {
  if (!selectedTableModel.value) {
    emit('notify', '请先在画布单击选中一张数据表');
    return;
  }
  const tName = selectedTableModel.value.tableName;
  if (!editedColumnsByTable[tName]) {
    editedColumnsByTable[tName] = selectedTableModel.value.columns.map((c) => ({ ...c }));
  }
  if (editedCommentByTable[tName] === undefined) {
    editedCommentByTable[tName] = selectedTableModel.value.comment ?? '';
  }
  fkLinkMode.value = false;
  sidePanelMode.value = 'edit-table';
}

function addColumnToEditingTable() {
  const tName = selectedTable.value;
  if (!tName || !editedColumnsByTable[tName]) return;
  editedColumnsByTable[tName].push({
    name: `col_${editedColumnsByTable[tName].length + 1}`,
    dataType: 'VARCHAR(128)',
    nullable: true,
    isPrimaryKey: false,
    autoIncrement: false,
    defaultValue: '',
    comment: '',
  });
}

function deleteDraftTable(tableName: string) {
  draftTables.value = draftTables.value.filter((t) => t.tableName !== tableName);
  draftForeignKeys.value = draftForeignKeys.value.filter(
    (fk) => fk.fromTable !== tableName && fk.toTable !== tableName,
  );
  delete editedColumnsByTable[tableName];
  delete editedCommentByTable[tableName];
  if (selectedTable.value === tableName) {
    selectedTable.value = '';
    sidePanelMode.value = 'none';
  }
  emit('notify', `已移除画布模型表 ${tableName}`);
}

function toggleFkLinkMode() {
  fkLinkMode.value = !fkLinkMode.value;
  fkLinkSourceTable.value = '';
  if (fkLinkMode.value) {
    const first = selectedTable.value || mergedModels.value.tables[0]?.tableName || '';
    const second =
      mergedModels.value.tables.find((t) => t.tableName !== first)?.tableName || first;
    prefillFkForm(first, second);
    sidePanelMode.value = 'add-fk';
  } else if (sidePanelMode.value === 'add-fk') {
    sidePanelMode.value = 'none';
  }
}

function prefillFkForm(fromTbl: string, toTbl: string) {
  fkDraft.fromTable = fromTbl;
  fkDraft.toTable = toTbl;
  const fromModel = mergedModels.value.tables.find((t) => t.tableName === fromTbl);
  const toModel = mergedModels.value.tables.find((t) => t.tableName === toTbl);
  const suggestedFromCol =
    fromModel?.columns.find((c) => c.name.toLowerCase().endsWith('_id'))?.name ??
    fromModel?.columns[0]?.name ??
    `${toTbl}_id`;
  const suggestedToCol =
    toModel?.columns.find((c) => c.isPrimaryKey)?.name ??
    toModel?.columns[0]?.name ??
    'id';
  fkDraft.fromColumn = suggestedFromCol;
  fkDraft.toColumn = suggestedToCol;
  fkDraft.name = `fk_${fromTbl}_${suggestedFromCol}`;
}

function columnsOfTable(tableName: string): ErdColumnModel[] {
  return mergedModels.value.tables.find((t) => t.tableName === tableName)?.columns ?? [];
}

function commitNewForeignKey() {
  if (!fkDraft.fromTable || !fkDraft.toTable || !fkDraft.fromColumn || !fkDraft.toColumn) {
    emit('notify', '请完整选择子表、外键列、引用主表与主表列');
    return;
  }
  const fkName = fkDraft.name.trim() || `fk_${fkDraft.fromTable}_${fkDraft.fromColumn}`;
  const fkId = `draft-fk:${Date.now()}:${fkName}`;
  edgeCardinalityOverrides[fkId] = fkDraft.cardinality;
  draftForeignKeys.value.push({
    id: fkId,
    name: fkName,
    fromTable: fkDraft.fromTable,
    fromColumn: fkDraft.fromColumn,
    toTable: fkDraft.toTable,
    toColumn: fkDraft.toColumn,
    onDelete: fkDraft.onDelete,
    onUpdate: fkDraft.onUpdate,
    inferredReason: `模型外键 ${fkName} [${fkDraft.cardinality}] (ON DELETE ${fkDraft.onDelete})`,
    isDraft: true,
  });
  // Ensure the child table actually contains the FK column if it didn't exist yet
  const fromModel = mergedModels.value.tables.find((t) => t.tableName === fkDraft.fromTable);
  if (
    fromModel &&
    !fromModel.columns.some((c) => c.name.toLowerCase() === fkDraft.fromColumn.toLowerCase())
  ) {
    const existing = editedColumnsByTable[fkDraft.fromTable] ?? fromModel.columns.map((c) => ({ ...c }));
    existing.push({
      name: fkDraft.fromColumn,
      dataType: 'BIGINT',
      nullable: false,
      isPrimaryKey: false,
      comment: `关联 ${fkDraft.toTable}.${fkDraft.toColumn}`,
    });
    editedColumnsByTable[fkDraft.fromTable] = existing;
  }
  fkLinkSourceTable.value = '';
  emit('notify', `已添加外键关系 ${fkDraft.fromTable}.${fkDraft.fromColumn} → ${fkDraft.toTable}.${fkDraft.toColumn}`);
}

function removeDraftFk(id: string) {
  draftForeignKeys.value = draftForeignKeys.value.filter((f) => f.id !== id);
}

// ==================== Canvas Drag / Pan / Click ====================

function startCanvasPan(ev: MouseEvent) {
  dragState.value = {
    mode: 'pan',
    startX: ev.clientX,
    startY: ev.clientY,
    origX: panX.value,
    origY: panY.value,
  };
}

function startNodeDrag(ev: MouseEvent, node: CanvasNode) {
  selectedTable.value = node.tableName;

  if (fkLinkMode.value) {
    if (!fkLinkSourceTable.value) {
      fkLinkSourceTable.value = node.tableName;
      fkDraft.fromTable = node.tableName;
      emit('notify', `已选中子表「${node.tableName}」，请点击要引用的主表卡片`);
    } else {
      prefillFkForm(fkLinkSourceTable.value, node.tableName);
      fkLinkSourceTable.value = '';
      sidePanelMode.value = 'add-fk';
      emit('notify', `已连线 ${fkDraft.fromTable} → ${fkDraft.toTable}，请在右侧确认字段与级联规则`);
    }
    return;
  }

  dragState.value = {
    mode: 'node',
    tableName: node.tableName,
    startX: ev.clientX,
    startY: ev.clientY,
    origX: node.x,
    origY: node.y,
  };
}

function startAreaDrag(ev: MouseEvent, area: ErSubjectArea) {
  dragState.value = {
    mode: 'area',
    itemId: area.id,
    startX: ev.clientX,
    startY: ev.clientY,
    origX: area.x,
    origY: area.y,
  };
}

function startNoteDrag(ev: MouseEvent, note: ErStickyNote) {
  dragState.value = {
    mode: 'note',
    itemId: note.id,
    startX: ev.clientX,
    startY: ev.clientY,
    origX: note.x,
    origY: note.y,
  };
}

function onPointerMove(ev: MouseEvent) {
  const st = dragState.value;
  if (!st) return;
  const scale = Math.max(0.25, zoom.value);
  if (st.mode === 'pan') {
    panX.value = st.origX + (ev.clientX - st.startX);
    panY.value = st.origY + (ev.clientY - st.startY);
  } else if (st.mode === 'node' && st.tableName) {
    customPositions[st.tableName] = {
      x: Math.round(st.origX + (ev.clientX - st.startX) / scale),
      y: Math.round(st.origY + (ev.clientY - st.startY) / scale),
    };
  } else if (st.mode === 'area' && st.itemId) {
    const target = subjectAreas.value.find((a) => a.id === st.itemId);
    if (target) {
      target.x = Math.round(st.origX + (ev.clientX - st.startX) / scale);
      target.y = Math.round(st.origY + (ev.clientY - st.startY) / scale);
    }
  } else if (st.mode === 'note' && st.itemId) {
    const target = stickyNotes.value.find((n) => n.id === st.itemId);
    if (target) {
      target.x = Math.round(st.origX + (ev.clientX - st.startX) / scale);
      target.y = Math.round(st.origY + (ev.clientY - st.startY) / scale);
    }
  }
}

function addSubjectArea() {
  const name = newAreaDraft.name.trim() || `业务域 ${subjectAreas.value.length + 1}`;
  const idx = subjectAreas.value.length;
  subjectAreas.value.push({
    id: `area-${Date.now()}-${idx}`,
    name,
    color: newAreaDraft.color || SUBJECT_AREA_COLORS[idx % SUBJECT_AREA_COLORS.length],
    x: 24 + (idx % 3) * 60,
    y: 24 + Math.floor(idx / 3) * 60,
    width: Math.max(260, Number(newAreaDraft.width) || 580),
    height: Math.max(180, Number(newAreaDraft.height) || 340),
  });
  emit('notify', `已在画布添加业务主题域「${name}」（拖拽标题栏可调整位置）`);
}

function removeSubjectArea(id: string) {
  subjectAreas.value = subjectAreas.value.filter((a) => a.id !== id);
}

function addStickyNote() {
  const title = newNoteDraft.title.trim() || `架构便签 #${stickyNotes.value.length + 1}`;
  const idx = stickyNotes.value.length;
  stickyNotes.value.push({
    id: `note-${Date.now()}-${idx}`,
    title,
    content: newNoteDraft.content.trim() || '在此记录模型设计决策...',
    color: newNoteDraft.color || STICKY_NOTE_COLORS[idx % STICKY_NOTE_COLORS.length],
    x: 680 + (idx % 3) * 32,
    y: 52 + idx * 36,
    width: 220,
    height: 112,
  });
  emit('notify', `已添加架构便签「${title}」（可在画布中自由拖动）`);
}

function removeStickyNote(id: string) {
  stickyNotes.value = stickyNotes.value.filter((n) => n.id !== id);
}

function openDbmlDrawer() {
  dbmlEditorText.value = dbmlText.value;
  dbmlParseWarnings.value = [];
  sidePanelMode.value = 'dbml';
}

function importDbmlToCanvas() {
  const parsed = parseDbmlToErModel(dbmlEditorText.value);
  dbmlParseWarnings.value = parsed.warnings;
  if (parsed.tables.length === 0 && parsed.refs.length === 0) {
    emit('notify', '未从 DBML 中解析出任何数据表或关联关系，请检查语法');
    return;
  }
  const existingLower = new Set(mergedModels.value.tables.map((t) => t.tableName.toLowerCase()));
  let addedTables = 0;
  for (const tbl of parsed.tables) {
    if (existingLower.has(tbl.tableName.toLowerCase())) {
      editedColumnsByTable[tbl.tableName] = tbl.columns.map((c) => ({ ...c }));
      if (tbl.comment) editedCommentByTable[tbl.tableName] = tbl.comment;
    } else {
      draftTables.value.push({
        tableName: tbl.tableName,
        comment: tbl.comment ?? '',
        columns: tbl.columns.map((c) => ({ ...c })),
        isDraft: true,
      });
      existingLower.add(tbl.tableName.toLowerCase());
      addedTables += 1;
    }
  }
  let addedRefs = 0;
  for (const refItem of parsed.refs) {
    const id = `dbml-${Date.now()}-${addedRefs}`;
    if (refItem.cardinality) edgeCardinalityOverrides[id] = refItem.cardinality;
    draftForeignKeys.value.push({
      id,
      name: refItem.name,
      fromTable: refItem.fromTable,
      fromColumn: refItem.fromColumn,
      toTable: refItem.toTable,
      toColumn: refItem.toColumn,
      onDelete: (refItem.onDelete as FkCascadeAction) || 'RESTRICT',
      onUpdate: (refItem.onUpdate as FkCascadeAction) || 'CASCADE',
      inferredReason: `DBML 导入外键 (${refItem.cardinality || '1:N'})`,
      isDraft: true,
    });
    addedRefs += 1;
  }
  for (const grp of parsed.subjectAreas) {
    if (!subjectAreas.value.some((a) => a.name === grp.name)) {
      const idx = subjectAreas.value.length;
      subjectAreas.value.push({
        id: `area-dbml-${Date.now()}-${idx}`,
        name: grp.name,
        color: SUBJECT_AREA_COLORS[idx % SUBJECT_AREA_COLORS.length],
        x: 32 + idx * 45,
        y: 32 + idx * 45,
        width: 560,
        height: 320,
        tables: grp.tables,
      });
    }
  }
  for (const nt of parsed.notes) {
    const idx = stickyNotes.value.length;
    stickyNotes.value.push({
      id: `note-dbml-${Date.now()}-${idx}`,
      title: nt.title,
      content: nt.content,
      color: STICKY_NOTE_COLORS[idx % STICKY_NOTE_COLORS.length],
      x: 680 + idx * 24,
      y: 60 + idx * 32,
      width: 230,
      height: 112,
    });
  }
  applyLayeredLayout();
  emit('notify', `DBML 导入成功：同步 ${parsed.tables.length} 张表（新增 ${addedTables}）、${addedRefs} 条关系`);
}

function downloadDbmlFile() {
  const base = props.dbName || 'er-model';
  downloadTextFile(`${base}.dbml`, dbmlEditorText.value || dbmlText.value, 'text/plain;charset=utf-8');
  emit('notify', `已导出 ${base}.dbml`);
}

function stopDrag() {
  dragState.value = null;
}

function handleWheel(ev: WheelEvent) {
  const delta = ev.deltaY < 0 ? 0.1 : -0.1;
  zoom.value = Number(Math.min(2.2, Math.max(0.35, zoom.value + delta)).toFixed(2));
}

// ==================== Multi-Format Exports ====================

const forwardDdlResult = computed(() =>
  generateErdForwardDdl(mergedModels.value.tables, mergedModels.value.fks, {
    engineKey: activeEngineKey.value,
    dbName: props.dbName,
    dropIfExists: ddlDropIfExists.value,
    includeForeignKeys: ddlIncludeFks.value,
    includeComments: ddlIncludeComments.value,
  }),
);

const mermaidText = computed(() =>
  generateErdMermaid(mergedModels.value.tables, mergedModels.value.fks),
);

const plantUmlText = computed(() =>
  generateErdPlantUml(mergedModels.value.tables, mergedModels.value.fks),
);

const dbmlText = computed(() =>
  exportErToDbml(
    mergedModels.value.tables.map((t) => ({
      tableName: t.tableName,
      comment: t.comment,
      columns: t.columns.map((c) => ({
        name: c.name,
        dataType: c.dataType,
        nullable: c.nullable,
        isPrimaryKey: c.isPrimaryKey,
        autoIncrement: c.autoIncrement,
        defaultValue: c.defaultValue,
        comment: c.comment,
      })),
    })),
    mergedModels.value.fks.map((fk) => ({
      id: fk.id,
      name: fk.name,
      fromTable: fk.fromTable,
      fromColumn: fk.fromColumn,
      toTable: fk.toTable,
      toColumn: fk.toColumn,
      cardinality: getEdgeCardinality(fk),
      onDelete: fk.onDelete,
      onUpdate: fk.onUpdate,
    })),
    {
      subjectAreas: subjectAreas.value.map((a) => ({ name: a.name, tables: a.tables })),
      stickyNotes: stickyNotes.value.map((n) => ({ title: n.title, content: n.content })),
    },
  ),
);

const currentExportText = computed(() => {
  if (exportTab.value === 'ddl') return forwardDdlResult.value.sql;
  if (exportTab.value === 'mermaid') return mermaidText.value;
  if (exportTab.value === 'dbml') return dbmlText.value;
  return plantUmlText.value;
});

const snapshotScopeKey = computed(() =>
  `${props.profile?.id || 'local'}:${props.dbName || 'default'}`,
);

const liveDbTables = computed<ErdTableModel[]>(() => {
  if (!props.profile || !props.dbName) return [];
  return props.tables.slice(0, 48).map((tbl) => {
    const rawCols =
      props.columnsByKey[`${props.profile!.id}:${props.dbName}:${tbl.name}`] ?? [];
    return {
      tableName: tbl.name,
      comment: tbl.comment,
      estimatedRows: tbl.estimatedRows,
      columns: rawCols.map((c) => ({
        name: c.name,
        dataType: c.dataType,
        nullable: c.nullable,
        isPrimaryKey: c.isPrimaryKey,
        defaultValue: c.defaultValue,
        comment: c.comment,
      })),
      isDraft: false,
    };
  });
});

const twoWayAlterDiff = computed<ErSchemaDiffResult>(() =>
  diffErModelWithSchema(mergedModels.value.tables, liveDbTables.value, {
    direction: twoWaySyncDirection.value,
    dialect: activeEngineKey.value,
  }),
);

const snapshotCompareDiff = computed<ErSchemaDiffResult | null>(() => {
  if (!compareSnapshotId.value) return null;
  const snap = modelSnapshots.value.find((s) => s.id === compareSnapshotId.value);
  if (!snap) return null;
  return diffErModelWithSchema(mergedModels.value.tables, snap.tables, {
    direction: 'model_to_live',
    dialect: activeEngineKey.value,
  });
});

function openVersionsDrawer() {
  modelSnapshots.value = loadErModelSnapshots(snapshotScopeKey.value);
  sidePanelMode.value = sidePanelMode.value === 'versions' ? 'none' : 'versions';
}

function saveCurrentModelSnapshot() {
  const snap = serializeErModelSnapshot({
    versionTag: snapshotTagInput.value || `v${modelSnapshots.value.length + 1}.0`,
    dbName: props.dbName || 'default',
    dialect: activeEngineKey.value,
    notes: snapshotNotesInput.value,
    tables: mergedModels.value.tables,
    foreignKeys: mergedModels.value.fks,
    positions: { ...customPositions },
  });
  modelSnapshots.value = saveErModelSnapshot(snapshotScopeKey.value, snap);
  snapshotTagInput.value = '';
  snapshotNotesInput.value = '';
  emit('notify', `已保存模型版本快照「${snap.versionTag}」(.pacer-model.json)`);
}

function downloadModelSnapshotFile(snap?: PacerErModelSnapshot) {
  const target =
    snap ??
    serializeErModelSnapshot({
      versionTag: snapshotTagInput.value || 'working-draft',
      dbName: props.dbName || 'default',
      dialect: activeEngineKey.value,
      notes: snapshotNotesInput.value,
      tables: mergedModels.value.tables,
      foreignKeys: mergedModels.value.fks,
      positions: { ...customPositions },
    });
  const base = (props.dbName || 'er-model').replace(/[^a-zA-Z0-9_-]/g, '_');
  downloadTextFile(
    `${base}-${target.versionTag}.pacer-model.json`,
    JSON.stringify(target, null, 2),
    'application/json;charset=utf-8',
  );
  emit('notify', `已导出 ${base}-${target.versionTag}.pacer-model.json`);
}

function restoreModelSnapshot(snap: PacerErModelSnapshot) {
  const liveSet = new Set(props.tables.map((t) => t.name.toLowerCase()));
  draftTables.value = [];
  for (const k of Object.keys(editedColumnsByTable)) delete editedColumnsByTable[k];
  for (const k of Object.keys(editedCommentByTable)) delete editedCommentByTable[k];
  for (const t of snap.tables) {
    if (liveSet.has(t.tableName.toLowerCase())) {
      editedColumnsByTable[t.tableName] = t.columns.map((c) => ({ ...c }));
      if (t.comment) editedCommentByTable[t.tableName] = t.comment;
    } else {
      draftTables.value.push({ ...t, isDraft: true });
    }
  }
  draftForeignKeys.value = snap.foreignKeys.filter((f) => f.isDraft).map((f) => ({ ...f }));
  if (snap.positions) {
    for (const [k, pos] of Object.entries(snap.positions)) {
      customPositions[k] = { ...pos };
    }
  }
  emit('notify', `已还原版本快照「${snap.versionTag}」（${snap.tables.length} 张表）`);
}

function removeModelSnapshot(id: string) {
  modelSnapshots.value = deleteErModelSnapshot(snapshotScopeKey.value, id);
  if (compareSnapshotId.value === id) compareSnapshotId.value = '';
  emit('notify', '已删除所选模型版本快照');
}

function triggerImportModelJson() {
  modelFileInputRef.value?.click();
}

async function onModelJsonFileSelected(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  try {
    const text = await file.text();
    const parsed = parseErModelSnapshot(text);
    if (!parsed) {
      emit('notify', '无法解析 .pacer-model.json 快照文件');
      return;
    }
    modelSnapshots.value = saveErModelSnapshot(snapshotScopeKey.value, parsed);
    restoreModelSnapshot(parsed);
  } catch (err) {
    emit('notify', `导入模型快照失败：${String(err)}`);
  }
}

function sendTwoWayAlterToEditor() {
  if (!props.profile || !twoWayAlterDiff.value.fullSql) return;
  emit('send-sql-to-editor', `${twoWayAlterDiff.value.fullSql}\n`, props.profile.id, props.dbName);
  emit('close');
}

function executeTwoWayAlter() {
  if (!props.profile || twoWayAlterDiff.value.statements.length === 0) return;
  emit(
    'run-statements',
    twoWayAlterDiff.value.statements,
    `ER 模型双向同步 (${twoWaySyncDirection.value})`,
    props.profile.id,
    props.dbName,
    true,
  );
  emit('close');
}

function pullLiveSchemaToModel() {
  draftTables.value = [];
  draftForeignKeys.value = [];
  for (const k of Object.keys(editedColumnsByTable)) delete editedColumnsByTable[k];
  for (const k of Object.keys(editedCommentByTable)) delete editedCommentByTable[k];
  emit('notify', '已将实时库最新表结构拉取覆盖至当前模型画布');
}

function openExportDrawer(tab: 'ddl' | 'mermaid' | 'plantuml' | 'dbml') {
  exportTab.value = tab;
  sidePanelMode.value = 'export';
}

async function copyExportText() {
  try {
    await navigator.clipboard.writeText(currentExportText.value);
    emit('notify', `已复制 ${exportTab.value.toUpperCase()} 导出内容`);
  } catch {
    emit('notify', '复制失败');
  }
}

function downloadExportText() {
  const base = props.dbName || 'er-model';
  if (exportTab.value === 'ddl') {
    downloadTextFile(`${base}-forward-ddl.sql`, currentExportText.value, 'text/sql;charset=utf-8');
  } else if (exportTab.value === 'mermaid') {
    downloadTextFile(`${base}-erd.mmd`, currentExportText.value, 'text/plain;charset=utf-8');
  } else if (exportTab.value === 'dbml') {
    downloadTextFile(`${base}-erd.dbml`, currentExportText.value, 'text/plain;charset=utf-8');
  } else {
    downloadTextFile(`${base}-erd.puml`, currentExportText.value, 'text/plain;charset=utf-8');
  }
  emit('notify', `已下载 ${exportTab.value.toUpperCase()} 文件`);
}

function sendForwardDdlToEditor() {
  if (!props.profile) return;
  emit('send-sql-to-editor', `${forwardDdlResult.value.sql}\n`, props.profile.id, props.dbName);
  emit('close');
}

function executeForwardDdl() {
  if (!props.profile) return;
  const stmts = splitDdlStatements(forwardDdlResult.value.sql);
  if (stmts.length === 0) return;
  emit(
    'run-statements',
    stmts,
    `ER 正向建表 ${props.dbName}`,
    props.profile.id,
    props.dbName,
    true,
  );
  emit('close');
}

function buildStandaloneSvgMarkup(): string | null {
  const el = svgRef.value;
  if (!el) return null;
  const clone = el.cloneNode(true) as SVGSVGElement;
  const cs = getComputedStyle(document.documentElement);
  const vars: Record<string, string> = {
    'var(--bg-chrome, #2b2d30)': cs.getPropertyValue('--bg-chrome').trim() || '#2b2d30',
    'var(--bg-elevated, #35383e)': cs.getPropertyValue('--bg-elevated').trim() || '#35383e',
    'var(--bg-selection, #2e436e)': cs.getPropertyValue('--bg-selection').trim() || '#2e436e',
    'var(--bg-editor, #1e1f22)': cs.getPropertyValue('--bg-editor').trim() || '#1e1f22',
    'var(--border, #4a4d54)': cs.getPropertyValue('--border-strong').trim() || '#4a4d54',
    'var(--accent, #3574f0)': cs.getPropertyValue('--accent').trim() || '#3574f0',
    'var(--text-primary, #dfe1e5)': cs.getPropertyValue('--text-primary').trim() || '#dfe1e5',
    'var(--text-secondary, #868a91)': cs.getPropertyValue('--text-secondary').trim() || '#868a91',
    'var(--text-muted, #868a91)': cs.getPropertyValue('--text-muted').trim() || '#868a91',
    'var(--test, #e0a82e)': cs.getPropertyValue('--test').trim() || '#e0a82e',
  };
  clone.setAttribute('width', String(canvasExtent.value.width));
  clone.setAttribute('height', String(canvasExtent.value.height));
  let markup = new XMLSerializer().serializeToString(clone);
  for (const [k, v] of Object.entries(vars)) {
    markup = markup.split(k).join(v);
  }
  return markup;
}

function exportErSvg() {
  const markup = buildStandaloneSvgMarkup();
  if (!markup) return;
  downloadTextFile(
    `${props.dbName || 'database'}-er-diagram.svg`,
    markup,
    'image/svg+xml;charset=utf-8',
  );
  emit('notify', `已导出 ${props.dbName} ER 关系图 (.svg)`);
}

function exportErPng() {
  const markup = buildStandaloneSvgMarkup();
  if (!markup) return;
  const svgBlob = new Blob([markup], { type: 'image/svg+xml;charset=utf-8' });
  const url = URL.createObjectURL(svgBlob);
  const img = new Image();
  img.onload = () => {
    const scale = 2;
    const w = Math.min(4096, Math.max(800, canvasExtent.value.width));
    const h = Math.min(4096, Math.max(600, canvasExtent.value.height));
    const canvas = document.createElement('canvas');
    canvas.width = w * scale;
    canvas.height = h * scale;
    const ctx = canvas.getContext('2d');
    if (ctx) {
      const bg = getComputedStyle(document.documentElement).getPropertyValue('--bg-editor').trim() || '#ffffff';
      ctx.fillStyle = bg;
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.scale(scale, scale);
      ctx.drawImage(img, 0, 0, w, h);
      canvas.toBlob((pngBlob) => {
        if (pngBlob) {
          const pngUrl = URL.createObjectURL(pngBlob);
          const a = document.createElement('a');
          a.href = pngUrl;
          a.download = `${props.dbName || 'database'}-er-diagram.png`;
          a.click();
          URL.revokeObjectURL(pngUrl);
          emit('notify', `已导出高清 ER 关系图 (.png)`);
        }
      }, 'image/png');
    }
    URL.revokeObjectURL(url);
  };
  img.onerror = () => {
    URL.revokeObjectURL(url);
    emit('notify', '导出 PNG 失败，请先尝试导出 SVG');
  };
  img.src = url;
}

function exportErPrintPdf() {
  const markup = buildStandaloneSvgMarkup();
  if (!markup) return;
  const iframe = document.createElement('iframe');
  iframe.style.position = 'fixed';
  iframe.style.right = '0';
  iframe.style.bottom = '0';
  iframe.style.width = '0';
  iframe.style.height = '0';
  iframe.style.border = '0';
  document.body.appendChild(iframe);
  const doc = iframe.contentDocument;
  if (!doc) {
    document.body.removeChild(iframe);
    return;
  }
  doc.open();
  doc.write(`<!doctype html><html><head><meta charset="utf-8"><title>${props.dbName || 'ER'} 模型打印</title><style>@page{size:landscape;margin:10mm;}body{margin:0;padding:12px;font-family:sans-serif;}h3{margin:0 0 8px;font-size:14px;}svg{max-width:100%;height:auto;}</style></head><body><h3>${props.profile?.name ?? ''} / ${props.dbName} — ER 实体关系模型</h3>${markup}</body></html>`);
  doc.close();
  iframe.contentWindow?.focus();
  iframe.contentWindow?.print();
  window.setTimeout(() => {
    if (iframe.parentNode) iframe.parentNode.removeChild(iframe);
  }, 1500);
  emit('notify', '已调起打印 / 另存为 PDF 预览');
}

watch(
  () => [props.visible, props.dbName],
  ([vis]) => {
    if (vis) {
      selectedTable.value = '';
      sidePanelMode.value = 'none';
      fkLinkMode.value = false;
      fkLinkSourceTable.value = '';
      draftTables.value = [];
      draftForeignKeys.value = [];
      for (const k of Object.keys(editedColumnsByTable)) delete editedColumnsByTable[k];
      for (const k of Object.keys(editedCommentByTable)) delete editedCommentByTable[k];
      ddlDialectOverride.value = '';
      resetView();
    }
  },
);
</script>

<template>
  <div
    v-if="visible && profile"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div :class="docked ? 'studio-docked-card er-full-modal' : 'modal-card er-full-modal'">
      <div class="modal-header" style="margin-bottom: 6px">
        <span style="display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>数据库 ER 双向建模与关系图谱</span>
          <span class="pill pill-neutral">
            {{ profile.name }} / {{ dbName }} · {{ positionedNodes.length }} 张表 · {{ baseGraph.edges.length }} 条关联
          </span>
          <span v-if="draftTables.length > 0 || draftForeignKeys.length > 0" class="pill pill-dev">
            模型草稿：+{{ draftTables.length }} 表 / +{{ draftForeignKeys.length }} 外键
          </span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <!-- Forward Modeling & Multi-Format Export Toolbar -->
      <div class="er-model-toolbar">
        <div class="er-tb-group">
          <button type="button" class="btn btn-primary btn-sm" @click="openNewTableDrawer">
            + 新建表
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="!selectedTableModel"
            @click="openEditSelectedTable"
          >
            编辑选中表字段
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': fkLinkMode }"
            @click="toggleFkLinkMode"
          >
            {{ fkLinkMode ? '连线外键模式中 (点击表)' : '连线新增外键' }}
          </button>
          <span class="er-tb-sep" />
          <button type="button" class="btn btn-sm" @click="applyLayeredLayout">
            自动分层布局
          </button>
          <button type="button" class="btn btn-sm" @click="applyForceLayout">
            力导向布局
          </button>
          <button type="button" class="btn btn-sm" @click="resetView">重置</button>
          <span class="er-tb-sep" />
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': edgeStyle === 'crows-foot' }"
            title="切换标准箭头连线或 Crow's Foot 乌鸦脚基数连线 (1:1 / 1:N / 0..N)"
            @click="edgeStyle = edgeStyle === 'crows-foot' ? 'standard' : 'crows-foot'"
          >
            {{ edgeStyle === 'crows-foot' ? '乌鸦脚 (1:1·1:N·0..N)' : '标准连线' }}
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': modelViewMode === 'logical' }"
            title="切换物理字段视图与业务注释逻辑模型视图"
            @click="modelViewMode = modelViewMode === 'physical' ? 'logical' : 'physical'"
          >
            {{ modelViewMode === 'logical' ? '逻辑模型视图' : '物理模型视图' }}
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': sidePanelMode === 'annotations' }"
            @click="sidePanelMode = sidePanelMode === 'annotations' ? 'none' : 'annotations'"
          >
            主题域 / 便签 ({{ subjectAreas.length + stickyNotes.length }})
          </button>
        </div>

        <div class="er-tb-group">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': sidePanelMode === 'versions' }"
            @click="openVersionsDrawer"
          >
            版本快照 (.pacer-model.json) &amp; 双向同步
          </button>
          <button type="button" class="btn btn-sm btn-primary" @click="openDbmlDrawer">
            DBML 双向导入导出
          </button>
          <button type="button" class="btn btn-sm" @click="openExportDrawer('ddl')">
            导出建表与外键 DDL
          </button>
          <button type="button" class="btn btn-sm" @click="openExportDrawer('mermaid')">
            Mermaid
          </button>
          <button type="button" class="btn btn-sm" @click="openExportDrawer('plantuml')">
            PlantUML
          </button>
          <button type="button" class="btn btn-sm" @click="exportErSvg">SVG</button>
          <button type="button" class="btn btn-sm" @click="exportErPng">PNG</button>
          <button type="button" class="btn btn-sm" @click="exportErPrintPdf">打印 / PDF</button>
        </div>
      </div>

      <!-- Filter & Zoom Row -->
      <div class="er-toolbar">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <input
            v-model="filterText"
            class="field"
            style="width: 185px; padding: 3px 8px"
            placeholder="筛选数据表..."
          />
          <label style="display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; cursor: pointer">
            <input v-model="onlyKeysMode" type="checkbox" /> 仅显示主键/外键列
          </label>
          <span v-if="fkLinkMode" class="pill pill-test">
            {{
              fkLinkSourceTable
                ? `已选子表 ${fkLinkSourceTable} → 请点击引用的主表`
                : '请先点击子表（含外键列的表），再点击主表'
            }}
          </span>
          <span v-else style="font-size: 11px; color: var(--text-secondary)">
            拖拽空白平移 · 滚轮缩放 · 拖拽卡片调位 · 双击表查前100行
          </span>
        </div>
        <div style="display: flex; align-items: center; gap: 5px">
          <button class="btn btn-sm" @click="zoom = Math.max(0.35, Number((zoom - 0.15).toFixed(2)))">－</button>
          <span style="font-size: 11px; min-width: 44px; text-align: center">{{ Math.round(zoom * 100) }}%</span>
          <button class="btn btn-sm" @click="zoom = Math.min(2.2, Number((zoom + 0.15).toFixed(2)))">＋</button>
        </div>
      </div>

      <!-- Canvas + Optional Side Inspector / Export Drawer -->
      <div class="er-workspace" :class="{ 'has-drawer': sidePanelMode !== 'none' }">
        <div
          class="er-canvas-wrap"
          @mousedown="startCanvasPan"
          @mousemove="onPointerMove"
          @mouseup="stopDrag"
          @mouseleave="stopDrag"
          @wheel.prevent="handleWheel"
        >
          <svg
            ref="svgRef"
            class="er-svg"
            xmlns="http://www.w3.org/2000/svg"
            :viewBox="`0 0 ${canvasExtent.width} ${canvasExtent.height}`"
          >
            <defs>
              <marker
                id="pacer-er-arrow"
                markerWidth="8"
                markerHeight="8"
                refX="7"
                refY="4"
                orient="auto"
              >
                <path d="M0,1 L7,4 L0,7 Z" fill="#6f737a" />
              </marker>
              <marker
                id="pacer-er-arrow-hi"
                markerWidth="8"
                markerHeight="8"
                refX="7"
                refY="4"
                orient="auto"
              >
                <path d="M0,1 L7,4 L0,7 Z" fill="#3574f0" />
              </marker>
              <marker
                id="pacer-er-arrow-draft"
                markerWidth="8"
                markerHeight="8"
                refX="7"
                refY="4"
                orient="auto"
              >
                <path d="M0,1 L7,4 L0,7 Z" fill="#338555" />
              </marker>
              <!-- Standard Crow's Foot Markers (1:1 / 1:N / 0..N) -->
              <marker
                v-for="mk in crowsFootMarkers"
                :id="mk.id"
                :key="mk.id"
                :markerWidth="mk.markerWidth"
                :markerHeight="mk.markerHeight"
                :refX="mk.refX"
                :refY="mk.refY"
                :orient="mk.orient"
                markerUnits="userSpaceOnUse"
              >
                <path
                  v-for="(p, pi) in mk.paths"
                  :key="pi"
                  :d="p"
                  fill="none"
                  :stroke="mk.color"
                  stroke-width="1.6"
                  stroke-linecap="round"
                />
                <circle
                  v-for="(c, ci) in mk.circles"
                  :key="ci"
                  :cx="c.cx"
                  :cy="c.cy"
                  :r="c.r"
                  :fill="c.fill"
                  :stroke="mk.color"
                  stroke-width="1.5"
                />
              </marker>
            </defs>

            <g :transform="`translate(${panX}, ${panY}) scale(${zoom})`">
              <!-- Subject Area Swimlane Boxes (Behind Tables) -->
              <g
                v-for="area in subjectAreas"
                :key="area.id"
                :transform="`translate(${area.x}, ${area.y})`"
                style="cursor: move"
                @mousedown.stop="startAreaDrag($event, area)"
              >
                <rect
                  :width="area.width"
                  :height="area.height"
                  rx="10"
                  ry="10"
                  :fill="area.color"
                  fill-opacity="0.09"
                  :stroke="area.color"
                  stroke-width="1.6"
                  stroke-dasharray="6 4"
                />
                <rect
                  :width="Math.min(area.width, 210)"
                  height="24"
                  rx="6"
                  ry="6"
                  :fill="area.color"
                  fill-opacity="0.88"
                />
                <text
                  x="10"
                  y="16"
                  fill="#ffffff"
                  font-size="11.5"
                  font-weight="700"
                >
                  业务域 · {{ area.name }}
                </text>
              </g>

              <!-- Relationship Edges -->
              <g v-for="edge in baseGraph.edges" :key="edge.id">
                <path
                  :d="edgePathD(edge)"
                  fill="none"
                  :stroke="
                    edge.isDraft
                      ? '#338555'
                      : isEdgeHighlighted(edge)
                        ? '#3574f0'
                        : '#6f737a'
                  "
                  :stroke-width="edge.isDraft || isEdgeHighlighted(edge) ? 2.2 : 1.4"
                  :stroke-dasharray="edge.isDraft ? '6 3' : undefined"
                  :stroke-opacity="selectedTable && !isEdgeHighlighted(edge) && !edge.isDraft ? 0.25 : 0.88"
                  :marker-start="getEdgeMarkerStart(edge)"
                  :marker-end="getEdgeMarkerEnd(edge)"
                >
                  <title>{{ edge.inferredReason || `${edge.fromTable}.${edge.fromColumn} -> ${edge.toTable}.${edge.toColumn}` }} [{{ getEdgeCardinality(edge) }}]</title>
                </path>
                <text
                  v-if="edgeStyle === 'crows-foot' && edgeMidpoint(edge)"
                  :x="edgeMidpoint(edge)!.x"
                  :y="edgeMidpoint(edge)!.y"
                  text-anchor="middle"
                  font-size="9.5"
                  font-weight="600"
                  font-family="JetBrains Mono, Consolas, monospace"
                  :fill="isEdgeHighlighted(edge) ? '#3574f0' : 'var(--text-secondary, #868a91)'"
                >
                  {{ getEdgeCardinality(edge) }}
                </text>
              </g>

              <!-- Table Entity Cards -->
              <g
                v-for="node in positionedNodes"
                :key="node.tableName"
                :transform="`translate(${node.x}, ${node.y})`"
                :style="{ cursor: fkLinkMode ? 'crosshair' : 'grab' }"
                @mousedown.stop="startNodeDrag($event, node)"
                @dblclick.stop="!node.isDraft && emit('query-table', profile, dbName, node.tableName)"
              >
                <rect
                  :width="node.width"
                  :height="node.height"
                  rx="7"
                  ry="7"
                  fill="var(--bg-chrome, #2b2d30)"
                  :stroke="
                    fkLinkSourceTable === node.tableName
                      ? '#338555'
                      : selectedTable === node.tableName
                        ? 'var(--accent, #3574f0)'
                        : node.isDraft
                          ? '#338555'
                          : 'var(--border, #4a4d54)'
                  "
                  :stroke-width="selectedTable === node.tableName || fkLinkSourceTable === node.tableName ? 2.2 : 1.2"
                />
                <rect
                  :width="node.width"
                  height="28"
                  rx="7"
                  ry="7"
                  :fill="selectedTable === node.tableName ? 'var(--bg-selection, #2e436e)' : 'var(--bg-elevated, #35383e)'"
                />
                <text
                  x="10"
                  y="18"
                  fill="var(--text-primary, #dfe1e5)"
                  font-size="12"
                  font-weight="700"
                  font-family="JetBrains Mono, Consolas, monospace"
                >
                  {{ node.isDraft ? '★ ' : '' }}{{ logicalTableTitle(node) }}
                </text>

                <g
                  v-for="(col, cIdx) in displayedColumns(node)"
                  :key="col.name"
                  :transform="`translate(0, ${34 + cIdx * 22})`"
                >
                  <text
                    x="10"
                    y="14"
                    :fill="col.isPrimaryKey ? 'var(--test, #e0a82e)' : 'var(--text-primary, #dfe1e5)'"
                    font-size="11"
                    font-family="JetBrains Mono, Consolas, monospace"
                  >
                    {{ col.isPrimaryKey ? 'PK ' : '' }}{{ logicalColName(col) }}
                  </text>
                  <text
                    :x="node.width - 10"
                    y="14"
                    text-anchor="end"
                    fill="var(--text-secondary, #868a91)"
                    font-size="10.5"
                    font-family="JetBrains Mono, Consolas, monospace"
                  >
                    {{ logicalColType(col) }}
                  </text>
                </g>
                <text
                  v-if="node.columns.length > displayedColumns(node).length"
                  x="10"
                  :y="node.height - 8"
                  fill="var(--text-muted, #868a91)"
                  font-size="10"
                >
                  + 还有 {{ node.columns.length - displayedColumns(node).length }} 个字段...
                </text>
              </g>

              <!-- Architecture Sticky Notes -->
              <g
                v-for="note in stickyNotes"
                :key="note.id"
                :transform="`translate(${note.x}, ${note.y})`"
                style="cursor: move"
                @mousedown.stop="startNoteDrag($event, note)"
              >
                <rect
                  :width="note.width"
                  :height="note.height"
                  rx="6"
                  ry="6"
                  :fill="note.color"
                  stroke="#d97706"
                  stroke-width="1.2"
                />
                <text x="10" y="18" fill="#1f2937" font-size="11.5" font-weight="700">
                  📌 {{ note.title }}
                </text>
                <text x="10" y="38" fill="#374151" font-size="10.5">
                  {{ note.content.slice(0, 26) }}
                </text>
                <text v-if="note.content.length > 26" x="10" y="56" fill="#374151" font-size="10.5">
                  {{ note.content.slice(26, 52) }}
                </text>
                <text v-if="note.content.length > 52" x="10" y="74" fill="#374151" font-size="10.5">
                  {{ note.content.slice(52, 78) }}
                </text>
              </g>
            </g>
          </svg>
        </div>

        <!-- Side Drawer: New Table / Edit Table / Add FK / Export -->
        <div v-if="sidePanelMode !== 'none'" class="er-side-drawer">
          <!-- 1. New Table Drawer -->
          <template v-if="sidePanelMode === 'new-table'">
            <div class="er-drawer-head">
              <span>正向建模：新建数据表</span>
              <button class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div class="form-field" style="margin-bottom: 6px">
                <label>表名</label>
                <input v-model="newTableName" class="field" style="font-family: var(--font-mono)" />
              </div>
              <div class="form-field" style="margin-bottom: 8px">
                <label>表注释</label>
                <input v-model="newTableComment" class="field" placeholder="可选说明" />
              </div>
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px">
                <span style="font-size: 11.5px; font-weight: 600">字段列表 ({{ newTableCols.length }})</span>
                <button
                  type="button"
                  class="cell-inline-btn"
                  @click="
                    newTableCols.push({
                      name: `col_${newTableCols.length + 1}`,
                      dataType: 'VARCHAR(128)',
                      nullable: true,
                      isPrimaryKey: false,
                      comment: '',
                    })
                  "
                >
                  + 加列
                </button>
              </div>
              <div v-for="(c, idx) in newTableCols" :key="idx" class="er-col-mini-row">
                <input v-model="c.name" class="field" style="width: 105px; font-family: var(--font-mono); padding: 2px 5px" placeholder="列名" />
                <input v-model="c.dataType" list="er-col-type-opts" class="field" style="flex: 1; font-family: var(--font-mono); padding: 2px 5px" />
                <label title="主键" style="font-size: 10.5px"><input v-model="c.isPrimaryKey" type="checkbox" />PK</label>
                <label title="非空" style="font-size: 10.5px"><input type="checkbox" :checked="!c.nullable" @change="c.nullable = !c.nullable" />NN</label>
                <button
                  type="button"
                  class="icon-btn compact"
                  :disabled="newTableCols.length <= 1"
                  @click="newTableCols.splice(idx, 1)"
                >
                  ×
                </button>
              </div>
              <datalist id="er-col-type-opts">
                <option v-for="tOpt in COMMON_TYPES" :key="tOpt" :value="tOpt" />
              </datalist>
            </div>
            <div class="er-drawer-foot">
              <button type="button" class="btn btn-sm" @click="sidePanelMode = 'none'">取消</button>
              <button type="button" class="btn btn-primary btn-sm" @click="commitNewTable">添加到画布</button>
            </div>
          </template>

          <!-- 2. Edit Selected Table Columns Drawer -->
          <template v-else-if="sidePanelMode === 'edit-table' && selectedTableModel">
            <div class="er-drawer-head">
              <span style="font-family: var(--font-mono)">编辑：{{ selectedTableModel.tableName }}</span>
              <button class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div class="form-field" style="margin-bottom: 8px">
                <label>表注释</label>
                <input v-model="editedCommentByTable[selectedTableModel.tableName]" class="field" />
              </div>
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px">
                <span style="font-size: 11.5px; font-weight: 600">
                  字段 ({{ editedColumnsByTable[selectedTableModel.tableName]?.length ?? 0 }})
                </span>
                <button type="button" class="cell-inline-btn" @click="addColumnToEditingTable">+ 新增字段</button>
              </div>
              <div
                v-for="(c, idx) in editedColumnsByTable[selectedTableModel.tableName] ?? []"
                :key="idx"
                class="er-col-mini-row"
              >
                <input v-model="c.name" class="field" style="width: 105px; font-family: var(--font-mono); padding: 2px 5px" />
                <input v-model="c.dataType" list="er-col-type-opts" class="field" style="flex: 1; font-family: var(--font-mono); padding: 2px 5px" />
                <label title="主键" style="font-size: 10.5px"><input v-model="c.isPrimaryKey" type="checkbox" />PK</label>
                <label title="非空" style="font-size: 10.5px"><input type="checkbox" :checked="!c.nullable" @change="c.nullable = !c.nullable" />NN</label>
                <button
                  type="button"
                  class="icon-btn compact"
                  @click="editedColumnsByTable[selectedTableModel.tableName]?.splice(idx, 1)"
                >
                  ×
                </button>
              </div>
            </div>
            <div class="er-drawer-foot">
              <button
                v-if="selectedTableModel.isDraft"
                type="button"
                class="btn btn-sm"
                style="color: var(--prod)"
                @click="deleteDraftTable(selectedTableModel.tableName)"
              >
                删除草稿表
              </button>
              <button type="button" class="btn btn-primary btn-sm" @click="sidePanelMode = 'none'">
                完成编辑
              </button>
            </div>
          </template>

          <!-- 3. Add Foreign Key Relation Drawer -->
          <template v-else-if="sidePanelMode === 'add-fk'">
            <div class="er-drawer-head">
              <span>连线新增外键关系</span>
              <button class="icon-btn compact" @click="fkLinkMode = false; sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div class="form-field" style="margin-bottom: 6px">
                <label>外键约束名</label>
                <input v-model="fkDraft.name" class="field" style="font-family: var(--font-mono)" />
              </div>
              <div class="form-field" style="margin-bottom: 6px">
                <label>子表（外键所在表）</label>
                <select v-model="fkDraft.fromTable" class="field" style="font-family: var(--font-mono)">
                  <option v-for="t in mergedModels.tables" :key="t.tableName" :value="t.tableName">
                    {{ t.tableName }}
                  </option>
                </select>
              </div>
              <div class="form-field" style="margin-bottom: 6px">
                <label>子表字段（可选择或手填新列）</label>
                <input
                  v-model="fkDraft.fromColumn"
                  list="er-fk-from-cols"
                  class="field"
                  style="font-family: var(--font-mono)"
                />
                <datalist id="er-fk-from-cols">
                  <option v-for="c in columnsOfTable(fkDraft.fromTable)" :key="c.name" :value="c.name" />
                </datalist>
              </div>
              <div class="form-field" style="margin-bottom: 6px">
                <label>引用主表（父表）</label>
                <select v-model="fkDraft.toTable" class="field" style="font-family: var(--font-mono)">
                  <option v-for="t in mergedModels.tables" :key="t.tableName" :value="t.tableName">
                    {{ t.tableName }}
                  </option>
                </select>
              </div>
              <div class="form-field" style="margin-bottom: 6px">
                <label>主表引用列</label>
                <select v-model="fkDraft.toColumn" class="field" style="font-family: var(--font-mono)">
                  <option v-for="c in columnsOfTable(fkDraft.toTable)" :key="c.name" :value="c.name">
                    {{ c.name }} ({{ c.dataType }})
                  </option>
                </select>
              </div>
              <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 6px; margin-bottom: 8px">
                <div class="form-field">
                  <label>基数关系 (Crow's Foot)</label>
                  <select v-model="fkDraft.cardinality" class="field">
                    <option value="1:N">1 : N (一对多)</option>
                    <option value="0..N">0..N (零或多)</option>
                    <option value="1:1">1 : 1 (一对一)</option>
                  </select>
                </div>
                <div class="form-field">
                  <label>ON DELETE</label>
                  <select v-model="fkDraft.onDelete" class="field">
                    <option value="RESTRICT">RESTRICT</option>
                    <option value="CASCADE">CASCADE</option>
                    <option value="SET NULL">SET NULL</option>
                    <option value="NO ACTION">NO ACTION</option>
                  </select>
                </div>
              </div>
              <div class="form-field" style="margin-bottom: 8px">
                <label>ON UPDATE</label>
                <select v-model="fkDraft.onUpdate" class="field">
                  <option value="CASCADE">CASCADE</option>
                  <option value="RESTRICT">RESTRICT</option>
                  <option value="SET NULL">SET NULL</option>
                  <option value="NO ACTION">NO ACTION</option>
                </select>
              </div>

              <div v-if="draftForeignKeys.length > 0" style="margin-top: 8px">
                <div style="font-size: 11px; font-weight: 600; margin-bottom: 4px">
                  已新增外键 ({{ draftForeignKeys.length }})
                </div>
                <div v-for="dfk in draftForeignKeys" :key="dfk.id" class="er-fk-chip">
                  <span style="font-family: var(--font-mono)">
                    {{ dfk.fromTable }}.{{ dfk.fromColumn }} → {{ dfk.toTable }}.{{ dfk.toColumn }}
                  </span>
                  <button type="button" class="icon-btn compact" @click="removeDraftFk(dfk.id)">×</button>
                </div>
              </div>
            </div>
            <div class="er-drawer-foot">
              <button type="button" class="btn btn-sm" @click="fkLinkMode = false; sidePanelMode = 'none'">完成</button>
              <button type="button" class="btn btn-primary btn-sm" @click="commitNewForeignKey">添加外键</button>
            </div>
          </template>

          <!-- 4. Export DDL / Mermaid / PlantUML Drawer -->
          <template v-else-if="sidePanelMode === 'export'">
            <div class="er-drawer-head">
              <span>模型正向导出</span>
              <button class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div class="conn-tab-list" style="margin-bottom: 8px">
                <button type="button" class="conn-tab" :class="{ active: exportTab === 'ddl' }" @click="exportTab = 'ddl'">
                  SQL DDL
                </button>
                <button type="button" class="conn-tab" :class="{ active: exportTab === 'mermaid' }" @click="exportTab = 'mermaid'">
                  Mermaid
                </button>
                <button type="button" class="conn-tab" :class="{ active: exportTab === 'plantuml' }" @click="exportTab = 'plantuml'">
                  PlantUML
                </button>
                <button type="button" class="conn-tab" :class="{ active: exportTab === 'dbml' }" @click="exportTab = 'dbml'">
                  DBML
                </button>
              </div>

              <div v-if="exportTab === 'ddl'" class="er-ddl-opts">
                <select v-model="ddlDialectOverride" class="field" style="width: 100%; font-size: 11.5px">
                  <option value="">当前方言 ({{ getEngineDisplayName(engineKeyOf(profile)) }})</option>
                  <option value="mysql">MySQL / TiDB</option>
                  <option value="postgres">PostgreSQL / openGauss</option>
                  <option value="sqlite">SQLite</option>
                  <option value="mssql">SQL Server</option>
                  <option value="oracle">Oracle / DM8</option>
                </select>
                <div style="display: flex; gap: 8px; flex-wrap: wrap; font-size: 11px; margin-top: 4px">
                  <label><input v-model="ddlIncludeFks" type="checkbox" /> 含外键约束</label>
                  <label><input v-model="ddlIncludeComments" type="checkbox" /> 含表/列注释</label>
                  <label><input v-model="ddlDropIfExists" type="checkbox" /> DROP IF EXISTS</label>
                </div>
                <div v-if="forwardDdlResult.warnings.length > 0" class="diff-warning-box" style="margin-top: 6px">
                  <div v-for="(w, wi) in forwardDdlResult.warnings" :key="wi">{{ w }}</div>
                </div>
              </div>

              <pre class="code-viewer er-export-preview">{{ currentExportText }}</pre>
            </div>
            <div class="er-drawer-foot" style="flex-wrap: wrap">
              <button type="button" class="btn btn-sm" @click="copyExportText">复制</button>
              <button type="button" class="btn btn-sm" @click="downloadExportText">下载文件</button>
              <button v-if="exportTab === 'ddl'" type="button" class="btn btn-sm" @click="sendForwardDdlToEditor">
                发送到编辑器
              </button>
              <button v-if="exportTab === 'ddl'" type="button" class="btn btn-primary btn-sm" @click="executeForwardDdl">
                执行建表 DDL
              </button>
            </div>
          </template>

          <!-- 5. DBML Bidirectional Import / Export Drawer -->
          <template v-else-if="sidePanelMode === 'dbml'">
            <div class="er-drawer-head">
              <span>DBML (dbdiagram.io) 双向导入导出</span>
              <button class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 6px">
                支持直接编辑或粘贴 DBML（含 <code>Table</code> / <code>Ref</code> / <code>TableGroup</code> / <code>Note</code>），一键导入渲染至画布，或反向导出标准 DBML。
              </div>
              <textarea
                v-model="dbmlEditorText"
                class="field"
                rows="16"
                style="width: 100%; font-family: var(--font-mono); font-size: 11px; line-height: 1.45"
                placeholder="Table users { id bigint [pk] }"
              />
              <div v-if="dbmlParseWarnings.length > 0" class="diff-warning-box" style="margin-top: 6px">
                <div v-for="(w, wi) in dbmlParseWarnings" :key="wi">{{ w }}</div>
              </div>
            </div>
            <div class="er-drawer-foot" style="flex-wrap: wrap">
              <button type="button" class="btn btn-sm" @click="dbmlEditorText = dbmlText">刷新当前模型 DBML</button>
              <button type="button" class="btn btn-sm" @click="downloadDbmlFile">下载 .dbml</button>
              <button type="button" class="btn btn-primary btn-sm" @click="importDbmlToCanvas">
                解析并导入画布
              </button>
            </div>
          </template>

          <!-- 6. Subject Areas & Architecture Sticky Notes Drawer -->
          <template v-else-if="sidePanelMode === 'annotations'">
            <div class="er-drawer-head">
              <span>业务主题域泳道与架构便签</span>
              <button class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <div style="font-size: 11.5px; font-weight: 700; margin-bottom: 5px">业务主题域色块框 (Subject Areas)</div>
              <div class="form-field" style="margin-bottom: 5px">
                <label>域名称</label>
                <input v-model="newAreaDraft.name" class="field" placeholder="如：用户权限域 / 订单交易域" />
              </div>
              <div style="display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 5px; margin-bottom: 6px">
                <select v-model="newAreaDraft.color" class="field">
                  <option value="#3574f0">主题蓝</option>
                  <option value="#2ea043">业务绿</option>
                  <option value="#d29922">琥珀黄</option>
                  <option value="#8b5cf6">架构紫</option>
                  <option value="#ec4899">运营粉</option>
                </select>
                <input v-model.number="newAreaDraft.width" type="number" class="field" placeholder="宽" />
                <input v-model.number="newAreaDraft.height" type="number" class="field" placeholder="高" />
              </div>
              <button type="button" class="btn btn-sm btn-primary" style="width: 100%; margin-bottom: 8px" @click="addSubjectArea">
                + 添加业务主题域框
              </button>
              <div v-for="a in subjectAreas" :key="a.id" class="er-fk-chip" :style="{ background: 'var(--bg-raised)', color: 'var(--text-primary)' }">
                <span>{{ a.name }} ({{ a.width }}×{{ a.height }})</span>
                <button type="button" class="icon-btn compact" @click="removeSubjectArea(a.id)">×</button>
              </div>

              <hr style="border: none; border-top: 1px solid var(--border-subtle); margin: 10px 0" />

              <div style="font-size: 11.5px; font-weight: 700; margin-bottom: 5px">架构便签 (Sticky Notes)</div>
              <div class="form-field" style="margin-bottom: 5px">
                <label>便签标题</label>
                <input v-model="newNoteDraft.title" class="field" placeholder="如：分表策略说明" />
              </div>
              <div class="form-field" style="margin-bottom: 6px">
                <label>便签内容</label>
                <textarea v-model="newNoteDraft.content" class="field" rows="3" />
              </div>
              <button type="button" class="btn btn-sm btn-primary" style="width: 100%; margin-bottom: 8px" @click="addStickyNote">
                + 添加架构便签
              </button>
              <div v-for="nt in stickyNotes" :key="nt.id" class="er-fk-chip" :style="{ background: 'var(--bg-raised)', color: 'var(--text-primary)' }">
                <span>📌 {{ nt.title }}</span>
                <button type="button" class="icon-btn compact" @click="removeStickyNote(nt.id)">×</button>
              </div>
            </div>
          </template>

          <!-- 7. Model-First .pacer-model.json Version Snapshots & Two-Way ALTER Sync -->
          <template v-else-if="sidePanelMode === 'versions'">
            <div class="er-drawer-head">
              <span>模型版本快照 (.pacer-model.json) &amp; 双向同步</span>
              <button type="button" class="icon-btn compact" @click="sidePanelMode = 'none'">×</button>
            </div>
            <div class="er-drawer-body">
              <input
                ref="modelFileInputRef"
                type="file"
                accept=".json,.pacer-model.json"
                style="display: none"
                @change="onModelJsonFileSelected"
              />
              <div style="font-size: 11.5px; font-weight: 700; margin-bottom: 5px">保存 / 导入 .pacer-model.json 快照</div>
              <div class="er-col-mini-row">
                <input v-model="snapshotTagInput" class="field" style="flex: 1" placeholder="版本号 (如 v1.2-orders)" />
                <button type="button" class="btn btn-sm btn-primary" @click="saveCurrentModelSnapshot">存快照</button>
              </div>
              <input v-model="snapshotNotesInput" class="field" style="margin-bottom: 6px" placeholder="版本变更说明（可选）" />
              <div class="er-col-mini-row" style="margin-bottom: 8px">
                <button type="button" class="btn btn-sm" @click="downloadModelSnapshotFile()">导出 .pacer-model.json</button>
                <button type="button" class="btn btn-sm" @click="triggerImportModelJson">导入 .pacer-model.json</button>
              </div>

              <div v-if="modelSnapshots.length > 0" style="margin-bottom: 10px">
                <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 4px">
                  已存版本 ({{ modelSnapshots.length }}) · 点击对比查看差异
                </div>
                <div
                  v-for="snap in modelSnapshots"
                  :key="snap.id"
                  class="er-fk-chip"
                  style="flex-direction: column; align-items: stretch; gap: 4px; background: var(--bg-raised); color: var(--text-primary); padding: 6px"
                >
                  <div style="display: flex; justify-content: space-between; align-items: center">
                    <strong>{{ snap.versionTag }}</strong>
                    <span style="font-size: 10px; color: var(--text-muted)">{{ snap.tables.length }} 表</span>
                  </div>
                  <div style="display: flex; gap: 4px; flex-wrap: wrap">
                    <button type="button" class="btn btn-sm" @click="restoreModelSnapshot(snap)">还原</button>
                    <button
                      type="button"
                      class="btn btn-sm"
                      :class="{ 'btn-primary': compareSnapshotId === snap.id }"
                      @click="compareSnapshotId = compareSnapshotId === snap.id ? '' : snap.id"
                    >
                      差异对比
                    </button>
                    <button type="button" class="btn btn-sm" @click="downloadModelSnapshotFile(snap)">导出</button>
                    <button type="button" class="btn btn-sm" @click="removeModelSnapshot(snap.id)">删</button>
                  </div>
                </div>
              </div>

              <div v-if="snapshotCompareDiff" style="margin-bottom: 10px; padding: 6px; border: 1px solid var(--border); border-radius: 5px">
                <div style="font-size: 11px; font-weight: 600; margin-bottom: 4px">
                  快照对比结果：{{ snapshotCompareDiff.summary }}
                </div>
                <pre class="code-viewer er-export-preview" style="max-height: 110px">{{ snapshotCompareDiff.fullSql || '-- 与所选快照结构完全一致' }}</pre>
              </div>

              <hr style="border: none; border-top: 1px solid var(--border-subtle); margin: 8px 0" />

              <div style="font-size: 11.5px; font-weight: 700; margin-bottom: 5px">Model ↔ Live DB 双向 ALTER 同步</div>
              <div class="er-col-mini-row" style="margin-bottom: 6px">
                <button
                  type="button"
                  class="btn btn-sm"
                  :class="{ 'btn-primary': twoWaySyncDirection === 'model_to_live' }"
                  @click="twoWaySyncDirection = 'model_to_live'"
                >
                  模型 → 实时库
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :class="{ 'btn-primary': twoWaySyncDirection === 'live_to_model' }"
                  @click="twoWaySyncDirection = 'live_to_model'"
                >
                  实时库 → 模型
                </button>
              </div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 5px">
                {{ twoWayAlterDiff.summary }}
              </div>
              <pre class="code-viewer er-export-preview" style="max-height: 165px">{{ twoWayAlterDiff.fullSql || '-- 当前模型与实时库结构一致，无需执行 ALTER' }}</pre>
              <div class="er-col-mini-row" style="margin-top: 6px; flex-wrap: wrap">
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="!twoWayAlterDiff.fullSql"
                  @click="sendTwoWayAlterToEditor"
                >
                  发送 ALTER 至编辑器
                </button>
                <button
                  v-if="twoWaySyncDirection === 'model_to_live'"
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="twoWayAlterDiff.statements.length === 0"
                  @click="executeTwoWayAlter"
                >
                  执行正向 ALTER
                </button>
                <button
                  v-else
                  type="button"
                  class="btn btn-sm btn-primary"
                  @click="pullLiveSchemaToModel"
                >
                  同步覆盖本地模型
                </button>
              </div>
            </div>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.er-full-modal {
  width: min(1220px, 97vw);
  padding: 14px;
}

.er-model-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 6px 8px;
  margin-bottom: 6px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-raised);
}

.er-tb-group {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.er-tb-sep {
  width: 1px;
  height: 16px;
  background: var(--border-strong);
  margin: 0 2px;
}

.er-workspace {
  display: grid;
  grid-template-columns: 1fr;
  gap: 10px;
}

.er-workspace.has-drawer {
  grid-template-columns: 1fr 370px;
}

.er-side-drawer {
  display: flex;
  flex-direction: column;
  height: min(64vh, 560px);
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-editor);
  overflow: hidden;
}

.er-drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 10px;
  font-size: 12px;
  font-weight: 700;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.er-drawer-body {
  flex: 1;
  overflow-y: auto;
  padding: 8px 10px;
}

.er-drawer-foot {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
  padding: 8px 10px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-raised);
}

.er-col-mini-row {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-bottom: 4px;
}

.er-fk-chip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 3px 6px;
  margin-bottom: 4px;
  border-radius: 4px;
  background: var(--dev-bg);
  color: var(--dev);
  font-size: 11px;
}

.er-ddl-opts {
  margin-bottom: 8px;
}

.er-export-preview {
  max-height: 330px;
  font-size: 11px;
  white-space: pre;
}
</style>
