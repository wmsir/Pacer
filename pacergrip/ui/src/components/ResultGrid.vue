<script setup lang="ts">
import { computed, getCurrentInstance, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  getCoreRowModel,
  getSortedRowModel,
  useVueTable,
  type ColumnDef,
  type ColumnOrderState,
  type SortingState,
  type VisibilityState,
} from '@tanstack/vue-table';
import { useVirtualizer } from '@tanstack/vue-virtual';
import { useI18n } from '../i18n';
import CellPreviewDrawer, { type DrawerColumnMetaItem } from './CellPreviewDrawer.vue';
import EditCommitBar from './EditCommitBar.vue';
import ResultCompareModal from './ResultCompareModal.vue';
import VirtualFkDictModal from './VirtualFkDictModal.vue';
import GeoPreviewSvg, { type MultiGeoFeatureProp } from './GeoPreviewSvg.vue';
import RelatedRowsMasterDetailPane from './grid/RelatedRowsMasterDetailPane.vue';
import PinnedResultDiffModal from './grid/PinnedResultDiffModal.vue';
import GridToolbarStrip from './grid/GridToolbarStrip.vue';
import GridChartAndPivotPanel from './grid/GridChartAndPivotPanel.vue';
import GridServiceAuxTabs from './grid/GridServiceAuxTabs.vue';
import {
  formatGridCell,
  formatGridWhitespaceHint,
  useResultGridExports,
} from '../composables/useResultGridExports';
import {
  createPinnedResultSnapshot,
  type PinnedResultSnapshot,
} from '../utils/pinnedResultDiffTools';
import { useGridEditStore } from '../stores/gridEditStore';
import {
  executeSql,
  type ConnectionProfile,
  type ColumnMeta,
  type EnvLevel,
  type ForeignKeyMeta,
  type QueryChunk,
  type QueryHistoryEntry,
  type QuerySummary,
  type RelatedRowsLinkResultDto,
  type ScriptAnalysis,
  type WorkspaceProject,
} from '../api/ipc';
import BatchColumnEditModal, {
  type BatchColumnEditResult,
  type BatchColumnRowItem,
} from './BatchColumnEditModal.vue';
import { IS_MAC } from '../utils/keymap';
import {
  appendWhereCondition,
  buildTablePageQuerySql,
  computeWatchResultDiff,
  decodeBase64Safe,
  decodeHexToUtf8,
  decodeJwtToken,
  decodeUrlSafe,
  detectImageDataUri,
  formatHexDump,
  isExplainResult,
  matchesColumnFilter,
  parseSpreadsheetPasteMatrix,
  type ColumnFilterOp,
} from '../utils/commercialTools';
import {
  computeFixedVirtualRange,
  computeGridColumnWidths,
  decodeUnixTimestampHint,
  generateGridMutationSql,
  generateSingleCellUpdatePlan,
  quoteIdentifier,
  type GridMutationPlan,
  type GridUpdateMergeMode,
} from '../utils/sqlTools';
import {
  computeFillDownChanges,
  computeFillHandleChanges,
  computeFillHandlePreviewBounds,
  computeFillRightChanges,
  expandPasteMatrixToSelection,
  getSelectedRangeColumns,
  getSelectedRangeRowIndices,
  isCoordInsideBounds,
  normalizeSelectionBounds,
  type ColumnNameCopyMode,
  type GridCellChangeItem,
  type GridSelectionBounds,
} from '../utils/gridRangeTools';
import {
  createGridUndoStack,
  type GridDraftSnapshot,
} from '../utils/gridUndoStack';
import {
  applyColumnOrder,
  bytesToBase64String,
  bytesToHexString,
  computeDataBarMetric,
  computeNumericColumnBounds,
  computeRangeSelectionMetrics,
  detectColumnEditorSpec,
  formatLocalDateTime,
  fromDateTimeInputValue,
  isColumnOrderCustomized,
  moveColumnInOrder,
  toDateTimeInputValue,
  type DataBarMetric,
} from '../utils/gridPivotTools';
import {
  VIRTUAL_FK_DICT_UPDATED_EVENT,
  computeHorizontalColumnWindow,
  estimateColumnAutoFitWidth,
  evaluateConditionalFormats,
  exportRowsAsCode,
  inspectCellWhitespace,
  loadColumnEnumDictOverrides,
  loadVirtualFkRules,
  lookupEnumLabel,
  resolveChildRelationsForTable,
  resolveColumnEnumDict,
  resolveParentFkForColumn,
  sortRowsMultiColumn,
  type CellWhitespaceInfo,
  type ChildTableRelation,
  type CodeExportKind,
  type ColumnEnumDictOverride,
  type ConditionalFormatColor,
  type ConditionalFormatOp,
  type ConditionalFormatRule,
  type EnumDictEntry,
  type MultiSortSpec,
  type VirtualFkRule,
} from '../utils/virtualFkAndDict';
import {
  SQL_DEFAULT_SENTINEL,
  applyClauseSuggestion,
  buildBidirectionalRelations,
  clearTableFilterHistory,
  cloneRowForInsert,
  extractFkCandidatesFromRows,
  filterAndRankColumns,
  filterFkCandidateRecords,
  formatNowSqlTimestamp,
  generateUuidV4,
  generateUuidV7,
  getOrderBySuggestions,
  getWhereSuggestions,
  loadTableFilterHistory,
  parseClipboardToInsertRows,
  recordTableFilterHistory,
  renderCustomExtractor,
  replaceDefaultSentinelsInSql,
  splitHighlightSegments,
  type BidirectionalRelationsResult,
  type ClauseSuggestionItem,
  type ColumnJumpDescriptor,
  type FkCandidateRecord,
  type RelatedNavigationTarget,
  type WhereHistoryEntry,
} from '../utils/datagripGridTools';

export interface ResultTabItem {
  id: string;
  title: string;
  sql: string;
  profileId: string;
  profileName: string;
  profileEnv: EnvLevel;
  engineKey: string;
  dbName: string;
  readOnly: boolean;
  pinned?: boolean;
  sourceTable: string | null;
  sourceIsView?: boolean;
  sourceTableType?: string | null;
  availableTables: string[];
  viewNames?: string[];
  primaryKeys: string[];
  uniqueKeys?: string[][];
  foreignKeys?: ForeignKeyMeta[];
  /** Column metadata (type / comment) of `sourceTable`, used for header tooltips. */
  columnMeta?: ColumnMeta[];
  columns: string[];
  rows: Record<string, unknown>[];
  summary: QuerySummary | null;
  serverWhere?: string;
  serverOrderBy?: string;
  pageIndex?: number;
  pageSize?: number;
  totalRowCount?: number | null;
  errorSourceTabId?: string;
  errorFrom?: number;
  errorTo?: number;
  frozenAt?: number | null;
  shedRowCount?: number;
}

export interface ConsoleLogEntry {
  id: string;
  timestamp: string;
  projectId: string;
  profileId?: string;
  profileName: string;
  dbName?: string;
  level: 'info' | 'success' | 'warn' | 'error' | 'sql';
  summary: string;
  detail?: string;
  durationMs?: number;
  sourceTabId?: string;
  errorFrom?: number;
  errorTo?: number;
}

export interface GridMutationPreviewPayload {
  resultTabId: string;
  profileId: string;
  profileName: string;
  profileEnv: EnvLevel;
  dbName: string;
  tableName: string;
  plan: GridMutationPlan;
}

interface TabEditDraft {
  modified: Record<number, Record<string, unknown>>;
  deleted: number[];
  inserted: Array<Record<string, unknown>>;
  overrideTable: string;
  preferredKeyColumns?: string[];
}

const props = defineProps<{
  resultTabs: ResultTabItem[];
  activeResultTabId: string;
  activeServiceTab: 'result' | 'output' | 'ddl' | 'history' | 'problems';
  projects: WorkspaceProject[];
  activeProjectId: string;
  activeProjectName: string;
  activeProfileName?: string;
  activeDbName?: string;
  connections: ConnectionProfile[];
  consoleLogs: ConsoleLogEntry[];
  ddlText: string;
  ddlTitle: string;
  historyEntries: QueryHistoryEntry[];
  astAnalysis: ScriptAnalysis | null;
  executing?: boolean;
  minimized?: boolean;
  maximized?: boolean;
  toggleShortcutHint?: string;
  allForeignKeysByKey?: Record<string, ForeignKeyMeta[]>;
}>();

const emit = defineEmits<{
  (e: 'update:activeServiceTab', tab: 'result' | 'output' | 'ddl' | 'history' | 'problems'): void;
  (e: 'select-service-tab', tab: 'result' | 'output' | 'ddl' | 'history' | 'problems'): void;
  (e: 'toggle-minimize'): void;
  (e: 'toggle-maximize'): void;
  (e: 'update:activeResultTabId', id: string): void;
  (e: 'close-result-tab', id: string): void;
  (e: 'toggle-pin-result-tab', id: string): void;
  (e: 'close-other-result-tabs', id: string): void;
  (e: 'load-history-sql', entry: QueryHistoryEntry): void;
  (e: 'preview-grid-mutations', payload: GridMutationPreviewPayload): void;
  (
    e: 'execute-grid-sql-direct',
    payload: GridMutationPreviewPayload,
    sql: string,
    opts?: {
      inPlaceCell?: { origIdx: number; col: string; newVal: unknown };
      onDone?: (ok: boolean, errorMessage?: string) => void;
    },
  ): void;
  (e: 'clear-console-logs', projectId: string): void;
  (e: 'run-console-sql', sql: string): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (e: 'jump-to-editor-range', payload: { tabId?: string; from: number; to: number }): void;
  (e: 'rerun-result', tab: ResultTabItem, silent?: boolean): void;
  (
    e: 'server-query-page',
    tab: ResultTabItem,
    opts: { where: string; orderBy: string; pageIndex: number; pageSize: number },
  ): void;
  (e: 'server-count-rows', tab: ResultTabItem): void;
  (e: 'jump-foreign-key', tab: ResultTabItem, fk: ForeignKeyMeta, cellValue: unknown): void;
  (
    e: 'navigate-related-rows',
    payload: {
      tab: ResultTabItem;
      direction: 'parent' | 'child';
      sourceTable: string;
      sourceColumn: string;
      targetTable: string;
      targetColumn: string;
      value: unknown;
      origin: 'physical' | 'virtual' | 'convention';
    },
  ): void;
  (e: 'open-data-diff', tab: ResultTabItem): void;
  (e: 'open-virtual-fk-modal'): void;
  (e: 'open-data-profiling', tab: ResultTabItem): void;
  (e: 'export-full-query', tab: ResultTabItem, format: 'xlsx' | 'csv' | 'json'): void;
  (e: 'toggle-history-pin', entry: QueryHistoryEntry): void;
  (e: 'delete-history-entry', entry: QueryHistoryEntry): void;
  (e: 'rerun-history-sql', entry: QueryHistoryEntry): void;
  (e: 'archive-history-sql', entry: QueryHistoryEntry, projectName: string): void;
  (e: 'resolve-table-keys', tab: ResultTabItem, tableName: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const { t } = useI18n();
const currentInstance = getCurrentInstance();

// ==================== Grid State ====================
const panelRootRef = ref<HTMLDivElement | null>(null);
const filterText = ref('');
const debouncedFilterText = ref('');
let filterDebounceTimer: number | null = null;
watch(filterText, (next) => {
  if (filterDebounceTimer !== null) {
    window.clearTimeout(filterDebounceTimer);
    filterDebounceTimer = null;
  }
  if (!next.trim()) {
    debouncedFilterText.value = '';
    return;
  }
  filterDebounceTimer = window.setTimeout(() => {
    filterDebounceTimer = null;
    debouncedFilterText.value = filterText.value;
  }, 160);
});
const serverWhereInput = ref('');
const serverOrderByInput = ref('');
const sortSpecs = ref<MultiSortSpec[]>([]);
const sortBadgeMap = computed(() => {
  const m = new Map<string, { order: number; dir: 'asc' | 'desc' }>();
  sortSpecs.value.forEach((s, idx) => {
    m.set(s.col, { order: idx + 1, dir: s.dir });
  });
  return m;
});
const transposeMode = ref(false);
const recordFieldFilter = ref('');
const visualExplainMode = ref(false);
const chartMode = ref(false);
const showValueViewer = ref(false);
const showCellPreviewDrawer = ref(false);
const gridEditStore = useGridEditStore();
const selectedRowOrigIdx = ref<number>(0);
const selectedIsInserted = ref<boolean>(false);
const selectedColName = ref<string>('');
const valueViewerDraft = ref<string>('');
const selectedRowIndices = ref<number[]>([]);
const lastClickedDisplayIdx = ref<number | null>(null);
const pinnedColsByTab = reactive<Record<string, string[]>>({});
const pinnedRightColsByTab = reactive<Record<string, string[]>>({});

// ==================== Pro v2: Virtual FK, Enum Dict, Master-Detail, Conditional Formatting, Whitespace ====================
const virtualFkRules = ref<VirtualFkRule[]>(loadVirtualFkRules());
const enumDictOverrides = ref<ColumnEnumDictOverride[]>(loadColumnEnumDictOverrides());
const showLocalVirtualFkModal = ref(false);
const enumDictUserToggle = ref<boolean | null>(null);
const showWhitespaceMode = ref(false);
const showCondFormatPopover = ref(false);
const showCellCodeSubmenu = ref(false);

const conditionalFormatRules = ref<ConditionalFormatRule[]>([]);
const newCfCol = ref('');
const newCfOp = ref<ConditionalFormatOp>('=');
const newCfVal = ref('');
const newCfScope = ref<'cell' | 'row'>('cell');
const newCfColor = ref<ConditionalFormatColor>('amber');

const masterDetailOpen = ref(false);
const masterDetailDirection = ref<'both' | 'parents' | 'children'>('both');
const pinnedSnapshots = ref<PinnedResultSnapshot[]>([]);
const showPinnedDiffModal = ref(false);
const selectedPinnedDiffId = ref<string | null>(null);

function pinCurrentResultSnapshot() {
  const res = currentResult.value;
  if (!res || res.columns.length === 0) {
    emit('notify', '当前结果集为空，无法钉住快照', 'warn');
    return;
  }
  const snap = createPinnedResultSnapshot({
    label: `${res.sourceTable || res.title} #${pinnedSnapshots.value.length + 1}`,
    sourceTabId: res.id,
    sourceTable: res.sourceTable,
    columns: res.columns,
    rows: res.rows,
    primaryKeys: res.primaryKeys,
  });
  pinnedSnapshots.value = [snap, ...pinnedSnapshots.value].slice(0, 12);
  selectedPinnedDiffId.value = snap.id;
  emit('notify', `已钉住结果快照「${snap.label}」（${snap.rowCount} 行），重新查询后可点击「快照对比」逐格比对`, 'info');
}

function openPinnedResultDiffModal() {
  if (pinnedSnapshots.value.length === 0) {
    emit('notify', '请先点击「钉住结果」捕获至少一份基线快照', 'warn');
    return;
  }
  showPinnedDiffModal.value = true;
}

function deletePinnedSnapshot(snapshotId: string) {
  pinnedSnapshots.value = pinnedSnapshots.value.filter((s) => s.id !== snapshotId);
  if (selectedPinnedDiffId.value === snapshotId) {
    selectedPinnedDiffId.value = pinnedSnapshots.value[0]?.id ?? null;
  }
}

function handleOpenRelatedDrillLinkAsTab(link: RelatedRowsLinkResultDto) {
  const res = currentResult.value;
  if (!res) return;
  emit(
    'jump-foreign-key',
    res,
    {
      name: link.constraintName || `related_${link.targetTable}`,
      columnName: link.sourceColumn,
      referencedTable: link.targetTable,
      referencedColumn: link.targetColumn,
    },
    link.matchValue,
  );
}

function reloadVirtualFkAndDicts() {
  virtualFkRules.value = loadVirtualFkRules();
  enumDictOverrides.value = loadColumnEnumDictOverrides();
}

function openVirtualFkModal() {
  const vProps = currentInstance?.vnode.props as Record<string, unknown> | null | undefined;
  const hasParentHandler = Boolean(
    vProps && (vProps.onOpenVirtualFkModal || vProps['onOpen-virtual-fk-modal']),
  );
  emit('open-virtual-fk-modal');
  if (!hasParentHandler) {
    showLocalVirtualFkModal.value = true;
  }
}

const showMultiGeoLayerModal = ref(false);
const multiGeoLayerFeatures = ref<MultiGeoFeatureProp[]>([]);
const multiGeoLayerColName = ref('');

function openMultiGeoLayerModal() {
  const tab = currentResult.value;
  if (!tab || tab.rows.length === 0) {
    emit('notify', '当前结果集没有可叠加预览的行数据', 'warn');
    return;
  }
  const geoRe = /^\s*(?:SRID=\d+;)?(?:POINT|LINESTRING|POLYGON|MULTIPOINT|MULTILINESTRING|MULTIPOLYGON|GEOMETRYCOLLECTION)\s*\(|\{\s*"type"\s*:\s*"(?:Point|LineString|Polygon|MultiPoint|MultiLineString|MultiPolygon|Feature|FeatureCollection)"/i;
  let pickedCol = '';
  for (const col of tab.columns) {
    const sample = tab.rows.slice(0, 50).find((r) => typeof r[col] === 'string' && geoRe.test(r[col] as string));
    if (sample) {
      pickedCol = col;
      break;
    }
  }
  if (!pickedCol) {
    emit('notify', '当前结果集中未检测到 WKT 或 GeoJSON 空间地理字段', 'warn');
    return;
  }
  const feats: MultiGeoFeatureProp[] = [];
  for (let i = 0; i < tab.rows.length && feats.length < 200; i += 1) {
    const row = tab.rows[i];
    const raw = row[pickedCol];
    if (typeof raw === 'string' && geoRe.test(raw)) {
      const labelCol = tab.columns.find((c) => c !== pickedCol && row[c] !== null && row[c] !== undefined);
      const label = labelCol ? `${String(row[labelCol])} (#${i + 1})` : `要素 #${i + 1}`;
      feats.push({ label, wktOrGeoJson: raw, row });
    }
  }
  multiGeoLayerColName.value = pickedCol;
  multiGeoLayerFeatures.value = feats;
  showMultiGeoLayerModal.value = true;
}

interface FloatingCellEditorState {
  isInserted: boolean;
  rowIdx: number;
  col: string;
  draftText: string;
  setNullFlag: boolean;
  multiline: boolean;
  customSqlMode: boolean;
  customSqlText: string;
  top: number;
  left: number;
  width: number;
  submitting: boolean;
  errorMsg: string | null;
}

const instantEditExecute = ref<boolean>(localStorage.getItem('pacer.gridInstantExecute') !== '0');
function toggleInstantEditExecute() {
  instantEditExecute.value = !instantEditExecute.value;
  localStorage.setItem('pacer.gridInstantExecute', instantEditExecute.value ? '1' : '0');
}

const savedFlashCellKey = ref<string>('');
let savedFlashTimer: number | null = null;
function triggerSavedFlash(origIdx: number, col: string) {
  savedFlashCellKey.value = `${origIdx}:${col}`;
  if (savedFlashTimer !== null) {
    window.clearTimeout(savedFlashTimer);
  }
  savedFlashTimer = window.setTimeout(() => {
    savedFlashCellKey.value = '';
    savedFlashTimer = null;
  }, 1300);
}

// Floating inline cell editor state (single mounted input ref outside v-for)
const editingCell = ref<FloatingCellEditorState | null>(null);
const cellEditorInputRef = ref<HTMLInputElement | HTMLTextAreaElement | null>(null);

// Column visibility, order & drag-width state
const hiddenColsByTab = reactive<Record<string, string[]>>({});
const colWidths = reactive<Record<string, number>>({});
const tanstackColumnOrder = ref<ColumnOrderState>([]);
const showColPicker = ref(false);
const colPickerSearch = ref('');
const showExportMenu = ref(false);
const showResultCompare = ref(false);
const showDataBars = ref(false);
const pivotMode = ref(false);

// Column drag-to-reorder state
const reorderingCol = ref<string | null>(null);
const reorderDropTarget = ref<{ col: string; position: 'before' | 'after' } | null>(null);
const reorderGhostPos = reactive<{ x: number; y: number }>({ x: 0, y: 0 });
let reorderMouseMoveCleanup: (() => void) | null = null;

// Per-result-tab undo/redo stack (up to 100 steps)
const gridUndo = createGridUndoStack(100);
const undoVersion = ref(0);

interface ColumnFilterRule {
  id: string;
  col: string;
  op: ColumnFilterOp;
  value: string;
}

const showColumnFilterBar = ref(false);
const columnFilters = ref<ColumnFilterRule[]>([]);
const newFilterCol = ref('');
const newFilterOp = ref<ColumnFilterOp>('contains');
const newFilterVal = ref('');

const watchIntervalSec = ref<number>(0);
let watchTimerHandle: number | null = null;
const watchPrevRowsByTab: Record<string, Array<Record<string, unknown>>> = {};
const watchDiffByTab = reactive<
  Record<
    string,
    {
      addedIndices: Set<number>;
      changedCells: Set<string>;
      addedCount: number;
      changedCount: number;
      truncated?: boolean;
    }
  >
>({});

const rangeAnchor = ref<{ dispRow: number; colIdx: number } | null>(null);
const rangeEnd = ref<{ dispRow: number; colIdx: number } | null>(null);
const isDraggingRange = ref(false);
const isDraggingFillHandle = ref(false);
const fillPreview = ref<{
  axis: 'down' | 'up' | 'right' | 'left';
  targetBounds: GridSelectionBounds;
} | null>(null);
const selectedHeaderCols = ref<string[]>([]);
const isDraggingHeaders = ref(false);
const headerDragAnchorColIdx = ref<number | null>(null);
const headerDragMoved = ref(false);
const suppressNextHeaderClick = ref(false);
const rangeBatchValue = ref('');
const rangeBatchTargetCol = ref('__ALL__');
const rangeBatchInputRef = ref<HTMLInputElement | null>(null);
const viewerDecoderTab = ref<'raw' | 'base64' | 'url' | 'jwt' | 'hex' | 'image'>('raw');

// Per-result-tab mutation drafts
const draftsByTab = reactive<Record<string, TabEditDraft>>({});

function ensureDraft(tabId: string): TabEditDraft {
  if (!draftsByTab[tabId]) {
    draftsByTab[tabId] = {
      modified: {},
      deleted: [],
      inserted: [],
      overrideTable: '',
    };
  }
  return draftsByTab[tabId];
}

function clearDraft(tabId: string) {
  draftsByTab[tabId] = {
    modified: {},
    deleted: [],
    inserted: [],
    overrideTable: draftsByTab[tabId]?.overrideTable ?? '',
  };
  editingCell.value = null;
  gridUndo.clear(tabId);
  undoVersion.value += 1;
}

function captureDraftSnapshot(draft: TabEditDraft): GridDraftSnapshot {
  return {
    modified: draft.modified,
    deleted: draft.deleted,
    inserted: draft.inserted,
  };
}

function applyDraftSnapshot(tabId: string, snapshot: GridDraftSnapshot) {
  const existing = ensureDraft(tabId);
  draftsByTab[tabId] = {
    modified: snapshot.modified,
    deleted: snapshot.deleted,
    inserted: snapshot.inserted,
    overrideTable: existing.overrideTable,
    preferredKeyColumns: existing.preferredKeyColumns,
  };
  editingCell.value = null;
  syncValueViewerDraft();
}

function runUndoableDraftMutation(label: string, mutator: (draft: TabEditDraft) => void): boolean {
  const res = currentResult.value;
  if (!res) return false;
  const draft = ensureDraft(res.id);
  const before = captureDraftSnapshot(draft);
  mutator(draft);
  const after = captureDraftSnapshot(draft);
  const recorded = gridUndo.record(res.id, label, before, after);
  if (recorded) {
    undoVersion.value += 1;
  }
  return recorded;
}

const currentUndoStatus = computed(() => {
  void undoVersion.value;
  const id = currentResult.value?.id;
  if (!id) {
    return {
      canUndo: false,
      canRedo: false,
      undoCount: 0,
      redoCount: 0,
      lastUndoLabel: '',
      lastRedoLabel: '',
    };
  }
  return gridUndo.getStatus(id);
});

function performGridUndo() {
  const res = currentResult.value;
  if (!res) return;
  const popped = gridUndo.undo(res.id);
  if (!popped) return;
  applyDraftSnapshot(res.id, popped.snapshot);
  undoVersion.value += 1;
  emit('notify', `已撤销：${popped.label}`);
}

function performGridRedo() {
  const res = currentResult.value;
  if (!res) return;
  const restored = gridUndo.redo(res.id);
  if (!restored) return;
  applyDraftSnapshot(res.id, restored.snapshot);
  undoVersion.value += 1;
  emit('notify', `已重做：${restored.label}`);
}

function pruneTabState(validTabIds: string[]) {
  const valid = new Set(validTabIds);
  for (const key of Object.keys(draftsByTab)) {
    if (!valid.has(key)) delete draftsByTab[key];
  }
  for (const key of Object.keys(hiddenColsByTab)) {
    if (!valid.has(key)) delete hiddenColsByTab[key];
  }
  for (const key of Object.keys(pinnedColsByTab)) {
    if (!valid.has(key)) delete pinnedColsByTab[key];
  }
  for (const key of Object.keys(pinnedRightColsByTab)) {
    if (!valid.has(key)) delete pinnedRightColsByTab[key];
  }
  for (const key of Object.keys(watchPrevRowsByTab)) {
    if (!valid.has(key)) delete watchPrevRowsByTab[key];
  }
  for (const key of Object.keys(watchDiffByTab)) {
    if (!valid.has(key)) delete watchDiffByTab[key];
  }
  for (const key of Object.keys(colWidths)) {
    if (!validTabIds.some((id) => key.startsWith(`${id}:`))) {
      delete colWidths[key];
    }
  }
  gridUndo.prune(validTabIds);
  undoVersion.value += 1;
}

defineExpose({ clearDraft, pruneTabState });

const currentResult = computed(
  () =>
    props.resultTabs.find((tab) => tab.id === props.activeResultTabId) ??
    props.resultTabs[0] ??
    null,
);

const activeDraft = computed<TabEditDraft | null>(() => {
  const res = currentResult.value;
  if (!res) return null;
  return ensureDraft(res.id);
});

const hiddenColsSet = computed(() => {
  const res = currentResult.value;
  if (!res) return new Set<string>();
  return new Set(hiddenColsByTab[res.id] ?? []);
});

const orderedAllColumns = computed(() => {
  const res = currentResult.value;
  if (!res) return [];
  return applyColumnOrder(res.columns, tanstackColumnOrder.value);
});

const hasCustomColumnOrder = computed(() => {
  const res = currentResult.value;
  if (!res) return false;
  return isColumnOrderCustomized(res.columns, tanstackColumnOrder.value);
});

const visibleColumns = computed(() => {
  const res = currentResult.value;
  if (!res) return [];
  const hidden = hiddenColsSet.value;
  const ordered = orderedAllColumns.value;
  const shown = ordered.filter((c) => !hidden.has(c));
  return shown.length > 0 ? shown : ordered;
});

function resetColumnOrder() {
  if (!currentResult.value) return;
  tanstackColumnOrder.value = [];
  emit('notify', '已恢复默认列顺序');
}

function startColReorderDrag(ev: MouseEvent, col: string) {
  if (ev.button !== 0 || !currentResult.value) return;
  ev.preventDefault();
  ev.stopPropagation();
  headerCtxMenu.visible = false;
  cellCtxMenu.visible = false;
  reorderingCol.value = col;
  reorderDropTarget.value = null;
  reorderGhostPos.x = ev.clientX + 12;
  reorderGhostPos.y = ev.clientY + 10;

  reorderMouseMoveCleanup?.();
  const onMove = (mv: MouseEvent) => {
    reorderGhostPos.x = mv.clientX + 12;
    reorderGhostPos.y = mv.clientY + 10;
  };
  window.addEventListener('mousemove', onMove);
  reorderMouseMoveCleanup = () => {
    window.removeEventListener('mousemove', onMove);
    reorderMouseMoveCleanup = null;
  };
}

function onHeaderReorderMouseMove(ev: MouseEvent, col: string) {
  if (!reorderingCol.value || reorderingCol.value === col) return;
  const el = ev.currentTarget as HTMLElement | null;
  if (!el) return;
  const rect = el.getBoundingClientRect();
  const position: 'before' | 'after' = ev.clientX < rect.left + rect.width / 2 ? 'before' : 'after';
  reorderDropTarget.value = { col, position };
}

function finishColReorderDrag() {
  const fromCol = reorderingCol.value;
  const target = reorderDropTarget.value;
  reorderingCol.value = null;
  reorderDropTarget.value = null;
  reorderMouseMoveCleanup?.();
  if (!fromCol || !target || fromCol === target.col) return;
  const res = currentResult.value;
  if (!res) return;

  const currentOrder = orderedAllColumns.value;
  tanstackColumnOrder.value = moveColumnInOrder(currentOrder, fromCol, target.col, target.position);

  const pinned = pinnedColsByTab[res.id] ?? [];
  if (pinned.includes(fromCol) && pinned.includes(target.col)) {
    pinnedColsByTab[res.id] = moveColumnInOrder(pinned, fromCol, target.col, target.position);
  }

  suppressNextHeaderClick.value = true;
  window.setTimeout(() => {
    suppressNextHeaderClick.value = false;
  }, 0);
  emit('notify', `已将列 [${fromCol}] 移动至 [${target.col}] ${target.position === 'before' ? '左侧' : '右侧'}`);
}

const filteredPickerColumns = computed(() => {
  const cols = orderedAllColumns.value;
  if (cols.length === 0) return [];
  const q = colPickerSearch.value.trim().toLowerCase();
  if (!q) return cols;
  return cols.filter((c) => c.toLowerCase().includes(q));
});

function toggleResultColumnVisible(col: string) {
  const res = currentResult.value;
  if (!res) return;
  const hidden = new Set(hiddenColsByTab[res.id] ?? []);
  if (hidden.has(col)) {
    hidden.delete(col);
  } else if (res.columns.length - hidden.size > 1) {
    hidden.add(col);
  } else {
    emit('notify', '至少保留一列可见');
    return;
  }
  hiddenColsByTab[res.id] = [...hidden];
}

function hideSpecificColumn(col: string) {
  const res = currentResult.value;
  if (!res) return;
  const hidden = new Set(hiddenColsByTab[res.id] ?? []);
  if (res.columns.length - hidden.size <= 1) {
    emit('notify', '至少保留一列可见');
    return;
  }
  hidden.add(col);
  hiddenColsByTab[res.id] = [...hidden];
  emit('notify', `已隐藏列 [${col}]，可在顶部「列」菜单恢复`);
}

function resetVisibleColumns() {
  const res = currentResult.value;
  if (!res) return;
  delete hiddenColsByTab[res.id];
}

function showOnlyFirst10Columns() {
  const res = currentResult.value;
  if (!res) return;
  hiddenColsByTab[res.id] = res.columns.slice(10);
}

const currentPinnedCols = computed(() => {
  const res = currentResult.value;
  if (!res) return [];
  const visSet = new Set(visibleColumns.value);
  return (pinnedColsByTab[res.id] ?? []).filter((c) => visSet.has(c));
});

const pinnedColumnsSet = computed(() => new Set(currentPinnedCols.value));

const currentPinnedRightCols = computed(() => {
  const res = currentResult.value;
  if (!res) return [];
  const visSet = new Set(visibleColumns.value);
  const leftSet = pinnedColumnsSet.value;
  return (pinnedRightColsByTab[res.id] ?? []).filter((c) => visSet.has(c) && !leftSet.has(c));
});

const pinnedRightColumnsSet = computed(() => new Set(currentPinnedRightCols.value));

const totalPinnedColCount = computed(
  () => currentPinnedCols.value.length + currentPinnedRightCols.value.length,
);

const scrollableColumns = computed(() =>
  visibleColumns.value.filter(
    (c) => !pinnedColumnsSet.value.has(c) && !pinnedRightColumnsSet.value.has(c),
  ),
);

const fkByColMap = computed(() => {
  const map = new Map<string, ForeignKeyMeta>();
  for (const fk of currentResult.value?.foreignKeys ?? []) {
    if (!map.has(fk.columnName.toLowerCase())) {
      map.set(fk.columnName.toLowerCase(), fk);
    }
  }
  return map;
});

function getFkForCol(col: string): ForeignKeyMeta | undefined {
  const phys = fkByColMap.value.get(col.toLowerCase());
  if (phys) return phys;
  const res = currentResult.value;
  if (!res || virtualFkRules.value.length === 0) return undefined;
  const resolved = resolveParentFkForColumn(
    effectiveTargetTable.value || res.sourceTable || '',
    col,
    [],
    virtualFkRules.value,
  );
  if (!resolved || resolved.origin !== 'virtual') return undefined;
  return {
    name: resolved.name,
    columnName: resolved.columnName,
    referencedTable: resolved.referencedTable,
    referencedColumn: resolved.referencedColumn,
  };
}

function pinColumnLeft(col: string) {
  const res = currentResult.value;
  if (!res || !col) return;
  const rightList = pinnedRightColsByTab[res.id] ?? [];
  if (rightList.includes(col)) {
    pinnedRightColsByTab[res.id] = rightList.filter((c) => c !== col);
  }
  const leftList = [...(pinnedColsByTab[res.id] ?? [])];
  if (!leftList.includes(col)) {
    leftList.push(col);
    pinnedColsByTab[res.id] = leftList;
  }
  emit('notify', `已固定列 [${col}] 到左侧`);
}

function pinColumnRight(col: string) {
  const res = currentResult.value;
  if (!res || !col) return;
  const leftList = pinnedColsByTab[res.id] ?? [];
  if (leftList.includes(col)) {
    pinnedColsByTab[res.id] = leftList.filter((c) => c !== col);
  }
  const rightList = [...(pinnedRightColsByTab[res.id] ?? [])];
  if (!rightList.includes(col)) {
    rightList.push(col);
    pinnedRightColsByTab[res.id] = rightList;
  }
  emit('notify', `已固定列 [${col}] 到右侧`);
}

function unpinColumn(col: string) {
  const res = currentResult.value;
  if (!res || !col) return;
  const leftList = pinnedColsByTab[res.id] ?? [];
  const rightList = pinnedRightColsByTab[res.id] ?? [];
  let changed = false;
  if (leftList.includes(col)) {
    pinnedColsByTab[res.id] = leftList.filter((c) => c !== col);
    changed = true;
  }
  if (rightList.includes(col)) {
    pinnedRightColsByTab[res.id] = rightList.filter((c) => c !== col);
    changed = true;
  }
  if (changed) {
    emit('notify', `已取消固定列 [${col}]`);
  }
}

function togglePinColumn(col: string) {
  const res = currentResult.value;
  if (!res || !col) return;
  if (pinnedColumnsSet.value.has(col) || pinnedRightColumnsSet.value.has(col)) {
    unpinColumn(col);
  } else {
    pinColumnLeft(col);
  }
}

function clearPinnedColumns() {
  const res = currentResult.value;
  if (!res) return;
  delete pinnedColsByTab[res.id];
  delete pinnedRightColsByTab[res.id];
}

// ==================== Enum Dictionary, Conditional Formatting, Whitespace & Master-Detail ====================
const columnEnumDictMap = computed<Record<string, EnumDictEntry[]>>(() => {
  const res = currentResult.value;
  if (!res) return {};
  const tbl = effectiveTargetTable.value || res.sourceTable || '';
  const metaMap = new Map<string, ColumnMeta>();
  for (const m of res.columnMeta ?? []) {
    metaMap.set(m.name.toLowerCase(), m);
  }
  const out: Record<string, EnumDictEntry[]> = {};
  for (const col of res.columns) {
    const meta = metaMap.get(col.toLowerCase());
    const dict = resolveColumnEnumDict(tbl, col, meta?.comment, enumDictOverrides.value);
    if (dict.length > 0) {
      out[col] = dict;
    }
  }
  return out;
});

const enumDictColCount = computed(() => Object.keys(columnEnumDictMap.value).length);
const hasAnyEnumDict = computed(() => enumDictColCount.value > 0);
const showEnumDictBadges = computed(() =>
  enumDictUserToggle.value !== null ? enumDictUserToggle.value : hasAnyEnumDict.value,
);

function toggleEnumDictBadges() {
  enumDictUserToggle.value = !showEnumDictBadges.value;
}

function getEnumLabelAlways(col: string, val: unknown): string | null {
  const dict = columnEnumDictMap.value[col];
  if (!dict || dict.length === 0) return null;
  return lookupEnumLabel(val, dict);
}

function getEnumLabelForCell(col: string, val: unknown): string | null {
  if (!showEnumDictBadges.value) return null;
  return getEnumLabelAlways(col, val);
}

const enabledCondFormatRules = computed(() =>
  conditionalFormatRules.value.filter((r) => r.enabled),
);

function addConditionalFormatRule() {
  const res = currentResult.value;
  const col = newCfCol.value || res?.columns[0] || '';
  if (!col) return;
  conditionalFormatRules.value.push({
    id: `cfmt-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    column: col,
    op: newCfOp.value,
    value: newCfVal.value,
    scope: newCfScope.value,
    color: newCfColor.value,
    enabled: true,
  });
  newCfVal.value = '';
}

function toggleConditionalFormatRule(id: string) {
  conditionalFormatRules.value = conditionalFormatRules.value.map((r) =>
    r.id === id ? { ...r, enabled: !r.enabled } : r,
  );
}

function removeConditionalFormatRule(id: string) {
  conditionalFormatRules.value = conditionalFormatRules.value.filter((r) => r.id !== id);
}

function clearConditionalFormatRules() {
  conditionalFormatRules.value = [];
}

function getCellCondFormatClass(row: Record<string, unknown>, col: string, val: unknown): string {
  const rules = enabledCondFormatRules.value;
  if (rules.length === 0) return '';
  const hit = evaluateConditionalFormats(rules, row, col, val);
  return hit ? `cf-${hit.scope}-${hit.color}` : '';
}

function getCellWhitespace(val: unknown): CellWhitespaceInfo | null {
  if (!showWhitespaceMode.value) return null;
  return inspectCellWhitespace(val);
}

const formatWhitespaceHint = formatGridWhitespaceHint;

const scopedAllForeignKeys = computed<Record<string, ForeignKeyMeta[]>>(() => {
  const all = props.allForeignKeysByKey;
  const res = currentResult.value;
  if (!all || !res) return {};
  const out: Record<string, ForeignKeyMeta[]> = {};
  const profPrefix = `${res.profileId}:`;
  const profDbPrefix = res.dbName ? `${res.profileId}:${res.dbName}:` : '';
  const profDbPrefix2 = res.dbName ? `${res.profileId}::${res.dbName}::` : '';
  for (const [k, list] of Object.entries(all)) {
    if (!Array.isArray(list) || list.length === 0) continue;
    const isScopedKey = k.includes(':');
    if (isScopedKey) {
      if (
        (profDbPrefix && k.startsWith(profDbPrefix)) ||
        (profDbPrefix2 && k.startsWith(profDbPrefix2)) ||
        (!res.dbName && k.startsWith(profPrefix))
      ) {
        out[k] = list;
      }
    } else {
      out[k] = list;
    }
  }
  return out;
});

const childRelations = computed<ChildTableRelation[]>(() => {
  const res = currentResult.value;
  if (!res) return [];
  const masterTable = (effectiveTargetTable.value || res.sourceTable || '').trim();
  if (!masterTable) return [];
  return resolveChildRelationsForTable(
    masterTable,
    res.availableTables ?? [],
    scopedAllForeignKeys.value,
    virtualFkRules.value,
  );
});

const activeMasterRowObj = computed<Record<string, unknown> | null>(() => {
  const res = currentResult.value;
  if (!res) return null;
  if (selectedIsInserted.value) {
    return activeDraft.value?.inserted[selectedRowOrigIdx.value] ?? null;
  }
  const mods = activeDraft.value?.modified[selectedRowOrigIdx.value];
  const orig = res.rows[selectedRowOrigIdx.value] ?? displayedRows.value[0]?.row ?? null;
  if (!orig) return null;
  return mods ? { ...orig, ...mods } : orig;
});

function openMasterDetailPanel(direction: 'both' | 'parents' | 'children' = 'both') {
  masterDetailDirection.value = direction;
  masterDetailOpen.value = true;
  chartMode.value = false;
  pivotMode.value = false;
  visualExplainMode.value = false;
}

function toggleMasterDetailPanel() {
  if (masterDetailOpen.value) {
    masterDetailOpen.value = false;
  } else {
    openMasterDetailPanel('both');
  }
}

function openRelatedDrillPaneFromNav() {
  selectedIsInserted.value = false;
  selectedRowOrigIdx.value = relatedNavMenu.origIdx;
  relatedNavMenu.visible = false;
  openMasterDetailPanel('both');
}

const isCurrentExplain = computed(() => {
  const res = currentResult.value;
  return Boolean(res && isExplainResult(res.columns, res.sql));
});

const recordFormColumns = computed(() => {
  const q = recordFieldFilter.value.trim().toLowerCase();
  if (!q) return visibleColumns.value;
  return visibleColumns.value.filter((c) => c.toLowerCase().includes(q));
});

const currentTransposeDisplayPos = computed(() => {
  const pos = displayedRows.value.findIndex((r) => r.origIdx === selectedRowOrigIdx.value);
  return pos >= 0 ? pos : 0;
});

function stepTransposeRow(delta: -1 | 1) {
  const list = displayedRows.value;
  if (list.length === 0) return;
  const nextPos = Math.max(0, Math.min(list.length - 1, currentTransposeDisplayPos.value + delta));
  const item = list[nextPos];
  if (!item) return;
  selectCell(false, item.origIdx, selectedColName.value || visibleColumns.value[0] || '');
}

function colStyle(col: string) {
  const res = currentResult.value;
  if (!res) return undefined;
  const w = colWidths[`${res.id}:${col}`];
  return w ? { width: `${w}px`, minWidth: `${w}px`, maxWidth: `${w}px` } : undefined;
}

let activeColResizeCleanup: (() => void) | null = null;

function startColResize(e: MouseEvent, col: string) {
  const res = currentResult.value;
  if (!res) return;
  activeColResizeCleanup?.();
  const th = (e.currentTarget as HTMLElement)?.parentElement;
  const startX = e.clientX;
  const key = `${res.id}:${col}`;
  const startWidth = colWidths[key] ?? (th ? Math.round(th.getBoundingClientRect().width) : 140);
  let rafId: number | null = null;
  let pendingWidth = startWidth;

  const onMove = (mv: MouseEvent) => {
    pendingWidth = Math.max(52, Math.min(680, startWidth + (mv.clientX - startX)));
    if (rafId === null) {
      rafId = window.requestAnimationFrame(() => {
        rafId = null;
        colWidths[key] = pendingWidth;
      });
    }
  };
  const cleanup = () => {
    if (rafId !== null) {
      window.cancelAnimationFrame(rafId);
      rafId = null;
      colWidths[key] = pendingWidth;
    }
    window.removeEventListener('mousemove', onMove);
    window.removeEventListener('mouseup', cleanup);
    if (activeColResizeCleanup === cleanup) {
      activeColResizeCleanup = null;
    }
  };
  activeColResizeCleanup = cleanup;
  window.addEventListener('mousemove', onMove);
  window.addEventListener('mouseup', cleanup);
}

function resetColWidth(col: string) {
  const res = currentResult.value;
  if (!res) return;
  delete colWidths[`${res.id}:${col}`];
}

function autoFitColumnWidth(col: string, silent = false) {
  const res = currentResult.value;
  if (!res || !col) return;
  const sampleValues = displayedRows.value.slice(0, 100).map((item) => item.row[col]);
  const fitted = estimateColumnAutoFitWidth(col, sampleValues, {
    comment: headerComment(col),
    enumDict: showEnumDictBadges.value ? columnEnumDictMap.value[col] : undefined,
  });
  colWidths[`${res.id}:${col}`] = fitted;
  if (!silent) {
    emit('notify', `已自适应列 [${col}] 宽度 (${fitted}px)`);
  }
}

function autoFitAllColumns() {
  const cols = visibleColumns.value;
  if (cols.length === 0) return;
  for (const col of cols) {
    autoFitColumnWidth(col, true);
  }
  emit('notify', `已自适应全部 ${cols.length} 列宽度`);
}

const effectiveTargetTable = computed(() => {
  const res = currentResult.value;
  if (!res) return '';
  return activeDraft.value?.overrideTable || res.sourceTable || '';
});

function isTableNameAView(res: ResultTabItem, tableName: string): boolean {
  const clean = tableName.trim().replace(/^[`"\[]|[`"\]]$/g, '').toLowerCase();
  const views = res.viewNames ?? [];
  if (clean && views.length > 0) {
    const bare = clean.includes('.') ? clean.split('.').pop() ?? clean : clean;
    const hit = views.some((v) => {
      const vl = v.toLowerCase();
      return vl === clean || vl === bare || vl.endsWith(`.${bare}`);
    });
    if (hit) return true;
  }
  if (res.sourceIsView) {
    if (!clean) return true;
    const src = (res.sourceTable ?? '').trim().toLowerCase();
    return clean === src;
  }
  return false;
}

const isTargetView = computed(() => {
  const res = currentResult.value;
  if (!res) return false;
  const tgt = effectiveTargetTable.value.trim();
  if (tgt) return isTableNameAView(res, tgt);
  return Boolean(res.sourceIsView);
});

function notifyViewReadOnly(actionDesc = '修改数据') {
  const target = effectiveTargetTable.value.trim() || currentResult.value?.sourceTable || '当前对象';
  emit('notify', `「${target}」是数据库视图，不能${actionDesc}！`, 'warn');
}

interface IndexedRow {
  origIdx: number;
  row: Record<string, unknown>;
}

const displayedRows = computed<IndexedRow[]>(() => {
  const res = currentResult.value;
  if (!res) return [];
  const draft = activeDraft.value;
  const q = debouncedFilterText.value.trim().toLowerCase();

  let list: IndexedRow[] = res.rows.map((orig, idx) => {
    const mods = draft?.modified[idx];
    const merged = mods ? { ...orig, ...mods } : orig;
    return { origIdx: idx, row: merged };
  });

  if (q) {
    list = list.filter((item) =>
      res.columns.some((col) =>
        String(item.row[col] ?? '')
          .toLowerCase()
          .includes(q),
      ),
    );
  }

  if (columnFilters.value.length > 0) {
    const activeRules = columnFilters.value;
    list = list.filter((item) =>
      activeRules.every((rule) => matchesColumnFilter(item.row[rule.col], rule.op, rule.value)),
    );
  }

  if (sortSpecs.value.length > 0) {
    list = sortRowsMultiColumn(list, sortSpecs.value, (item, col) => item.row[col]);
  }
  return list;
});

const pendingStats = computed(() => {
  const draft = activeDraft.value;
  if (!draft) return { modifiedRows: 0, insertedRows: 0, deletedRows: 0, total: 0 };
  const deletedSet = new Set(draft.deleted);
  const modifiedRows = Object.entries(draft.modified).filter(
    ([idx, cols]) => !deletedSet.has(Number(idx)) && Object.keys(cols).length > 0,
  ).length;
  const insertedRows = draft.inserted.length;
  const deletedRows = draft.deleted.length;
  return {
    modifiedRows,
    insertedRows,
    deletedRows,
    total: modifiedRows + insertedRows + deletedRows,
  };
});

function isCellModified(origIdx: number, col: string): boolean {
  const draft = activeDraft.value;
  if (!draft || !draft.modified[origIdx]) return false;
  return Object.prototype.hasOwnProperty.call(draft.modified[origIdx], col);
}

const deletedRowSet = computed(() => new Set(activeDraft.value?.deleted ?? []));

function isRowDeleted(origIdx: number): boolean {
  return deletedRowSet.value.has(origIdx);
}

function onCellMouseEnter(ev: MouseEvent, origIdx: number, col: string, dispRow?: number) {
  const el = ev.currentTarget as HTMLElement | null;
  if (el) {
    el.title = originalCellTooltip(origIdx, col);
  }
  if (dispRow === undefined) return;
  const colIdx = colOrderIndexMap.value.get(col);
  if (colIdx === undefined) return;
  if (isDraggingRange.value && rangeAnchor.value) {
    rangeEnd.value = { dispRow, colIdx };
    return;
  }
  if (isDraggingFillHandle.value && selectionBounds.value) {
    fillPreview.value = computeFillHandlePreviewBounds(selectionBounds.value, dispRow, colIdx);
  }
}

function onCellMouseDown(ev: MouseEvent, origIdx: number, col: string, dispRow: number) {
  if (ev.button !== 0) return;
  const target = ev.target as HTMLElement | null;
  if (target?.closest('button, input, textarea, select, .cell-fill-handle')) return;
  const colIdx = colOrderIndexMap.value.get(col);
  if (colIdx === undefined) return;

  cellCtxMenu.visible = false;
  headerCtxMenu.visible = false;
  selectedHeaderCols.value = [];
  selectedIsInserted.value = false;
  selectedRowOrigIdx.value = origIdx;
  selectedColName.value = col;
  syncValueViewerDraft();

  if (ev.shiftKey && rangeAnchor.value) {
    rangeEnd.value = { dispRow, colIdx };
  } else {
    rangeAnchor.value = { dispRow, colIdx };
    rangeEnd.value = { dispRow, colIdx };
    isDraggingRange.value = true;
  }
}

function startFillHandleMouseDown(ev: MouseEvent) {
  if (ev.button !== 0) return;
  const res = currentResult.value;
  if (!res || !selectionBounds.value) return;
  if (isTargetView.value) {
    notifyViewReadOnly('填充修改数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法拖拽填充', 'warn');
    return;
  }
  ev.preventDefault();
  ev.stopPropagation();
  isDraggingFillHandle.value = true;
  fillPreview.value = null;
}

function finishGlobalGridDrags() {
  if (reorderingCol.value) {
    finishColReorderDrag();
  }
  if (isDraggingRange.value) {
    isDraggingRange.value = false;
  }
  if (isDraggingHeaders.value) {
    isDraggingHeaders.value = false;
    headerDragAnchorColIdx.value = null;
    if (headerDragMoved.value) {
      suppressNextHeaderClick.value = true;
      window.setTimeout(() => {
        suppressNextHeaderClick.value = false;
      }, 0);
    }
    headerDragMoved.value = false;
  }
  if (isDraggingFillHandle.value) {
    isDraggingFillHandle.value = false;
    const preview = fillPreview.value;
    const src = selectionBounds.value;
    fillPreview.value = null;
    if (preview && src) {
      const changes = computeFillHandleChanges(
        src,
        preview.axis,
        preview.targetBounds,
        orderedDisplayCols.value,
        displayedRows.value,
      );
      stageCellChanges(changes, '已拖拽填充');
      rangeAnchor.value = {
        dispRow: Math.min(src.r1, preview.targetBounds.r1),
        colIdx: Math.min(src.c1, preview.targetBounds.c1),
      };
      rangeEnd.value = {
        dispRow: Math.max(src.r2, preview.targetBounds.r2),
        colIdx: Math.max(src.c2, preview.targetBounds.c2),
      };
    }
  }
}

function originalCellTooltip(origIdx: number, col: string): string {
  const res = currentResult.value;
  if (!res) return '';
  const origVal = res.rows[origIdx]?.[col];
  const tsHint = decodeUnixTimestampHint(origVal);
  if (isTargetView.value) {
    return tsHint ? `Unix 时间解析: ${tsHint}\n当前为数据库视图，不能修改数据` : '当前为数据库视图，不能修改数据';
  }
  if (!isCellModified(origIdx, col)) {
    return tsHint ? `Unix 时间解析: ${tsHint}\n双击编辑单元格` : '双击编辑单元格';
  }
  const newVal = activeDraft.value?.modified[origIdx]?.[col];
  return `已修改：${formatCell(origVal)} → ${formatCell(newVal)}（双击继续编辑）${
    tsHint ? `\n原值时间: ${tsHint}` : ''
  }`;
}

function coerceInputValue(rawText: string, originalSample: unknown): unknown {
  if (typeof originalSample === 'number') {
    const trimmed = rawText.trim();
    if (trimmed !== '' && !Number.isNaN(Number(trimmed))) {
      return Number(trimmed);
    }
  } else if (typeof originalSample === 'boolean') {
    const low = rawText.trim().toLowerCase();
    if (low === 'true') return true;
    if (low === 'false') return false;
  }
  return rawText;
}

async function startEditCell(
  isInserted: boolean,
  rowIdx: number,
  col: string,
  ev?: MouseEvent,
) {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('修改单元格数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改结果集', 'warn');
    return;
  }
  const draft = ensureDraft(res.id);
  const currentVal = isInserted
    ? draft.inserted[rowIdx]?.[col]
    : Object.prototype.hasOwnProperty.call(draft.modified[rowIdx] ?? {}, col)
      ? draft.modified[rowIdx][col]
      : res.rows[rowIdx]?.[col];

  const draftText =
    currentVal === null || currentVal === undefined
      ? ''
      : typeof currentVal === 'object'
        ? JSON.stringify(currentVal, null, 2)
        : String(currentVal);

  let anchorRect: DOMRect | null = null;
  if (ev?.currentTarget instanceof HTMLElement) {
    anchorRect = ev.currentTarget.getBoundingClientRect();
  } else if (gridScrollRef.value) {
    const sel = gridScrollRef.value.querySelector('td.selected-cell');
    if (sel instanceof HTMLElement) {
      anchorRect = sel.getBoundingClientRect();
    } else {
      anchorRect = gridScrollRef.value.getBoundingClientRect();
    }
  }

  const vw = typeof window !== 'undefined' ? window.innerWidth : 1280;
  const vh = typeof window !== 'undefined' ? window.innerHeight : 800;
  const colMeta = res.columnMeta?.find((c) => c.name.toLowerCase() === col.toLowerCase());
  const colSpec = detectColumnEditorSpec(colMeta?.dataType, currentVal);
  const colFk = getFkForCol(col);
  const hasRichControl = colSpec.kind !== 'text' || Boolean(colFk);
  const multiline = draftText.includes('\n') || draftText.length > 80;
  const popW = Math.min(540, Math.max(420, (anchorRect?.width ?? 160) + 200));
  const estH = (multiline ? 350 : 285) + (hasRichControl ? 95 : 0);
  const rawLeft = anchorRect ? anchorRect.left : Math.round((vw - popW) / 2);
  const left = Math.max(12, Math.min(rawLeft, Math.max(12, vw - popW - 14)));
  let top = anchorRect ? anchorRect.bottom + 6 : Math.round((vh - estH) / 2);
  if (top + estH > vh - 14 && anchorRect && anchorRect.top > estH + 14) {
    top = Math.max(12, anchorRect.top - estH - 6);
  } else {
    top = Math.max(12, Math.min(top, Math.max(12, vh - estH - 14)));
  }

  binaryLoadedFileInfo.value = '';
  showBinaryImportPanel.value = false;
  fkLookupState.error = null;
  fkLookupState.filterText = '';
  fkLookupActiveIdx.value = 0;
  if (colFk) {
    const cacheKey = makeFkCacheKey(res, colFk);
    const cached = fkLookupCache.get(cacheKey);
    if (cached && cached.length > 0) {
      fkLookupState.loadedKey = cacheKey;
      fkLookupState.options = [...cached];
    } else {
      const fromTabs = findLoadedParentCandidatesInTabs(res, colFk);
      fkLookupState.loadedKey = fromTabs.length > 0 ? cacheKey : '';
      fkLookupState.options = fromTabs;
    }
    showFkLookupPopover.value = true;
  } else {
    fkLookupState.loadedKey = '';
    fkLookupState.options = [];
    showFkLookupPopover.value = false;
  }

  editingCell.value = {
    isInserted,
    rowIdx,
    col,
    draftText,
    setNullFlag: currentVal === null || currentVal === undefined,
    multiline,
    customSqlMode: false,
    customSqlText: '',
    top,
    left,
    width: popW,
    submitting: false,
    errorMsg: null,
  };
  await nextTick();
  cellEditorInputRef.value?.focus();
  cellEditorInputRef.value?.select();
  if (colFk && fkLookupState.options.length === 0) {
    void loadFkLookupOptions(false);
  }
}

// ==================== Type-Aware Inline Cell Editor Helpers ====================
const binaryFileInputRef = ref<HTMLInputElement | null>(null);
const binaryEncodeMode = ref<'hex' | 'base64'>('hex');
const binaryLoadedFileInfo = ref('');
const showBinaryImportPanel = ref(false);
const showFkLookupPopover = ref(false);
const fkLookupActiveIdx = ref(0);

type FkLookupOption = FkCandidateRecord;

const fkLookupCache = new Map<string, FkLookupOption[]>();
const fkLookupState = reactive<{
  loading: boolean;
  loadedKey: string;
  error: string | null;
  filterText: string;
  options: FkLookupOption[];
}>({
  loading: false,
  loadedKey: '',
  error: null,
  filterText: '',
  options: [],
});

function findLoadedParentCandidatesInTabs(res: ResultTabItem, fk: ForeignKeyMeta): FkLookupOption[] {
  const refBare = fk.referencedTable.trim().split('.').pop()?.toLowerCase() ?? '';
  if (!refBare) return [];
  for (const tab of props.resultTabs) {
    if (tab.profileId !== res.profileId) continue;
    const tabTbl = (tab.sourceTable ?? '').trim().split('.').pop()?.toLowerCase() ?? '';
    if (tabTbl === refBare && tab.rows.length > 0) {
      return extractFkCandidatesFromRows(tab.rows, tab.columns, fk.referencedColumn, 150);
    }
  }
  return [];
}

function toggleFkLookupPopover() {
  showFkLookupPopover.value = !showFkLookupPopover.value;
  if (showFkLookupPopover.value && fkLookupState.options.length === 0 && editingColumnFk.value) {
    void loadFkLookupOptions(false);
  }
}

const fkLookupPopoverStyle = computed(() => {
  const ed = editingCell.value;
  if (!ed) return undefined;
  const popW = 296;
  const vw = typeof window !== 'undefined' ? window.innerWidth : 1280;
  const rightSpace = vw - (ed.left + ed.width + 12);
  const left =
    rightSpace >= popW + 8
      ? ed.left + ed.width + 8
      : Math.max(12, ed.left - popW - 8);
  return {
    top: `${ed.top}px`,
    left: `${left}px`,
    width: `${popW}px`,
  };
});

function onFkLookupSearchKeydown(ev: KeyboardEvent) {
  const list = filteredFkLookupOptions.value;
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    if (list.length > 0) {
      fkLookupActiveIdx.value = (fkLookupActiveIdx.value + 1) % list.length;
    }
    return;
  }
  if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    if (list.length > 0) {
      fkLookupActiveIdx.value = (fkLookupActiveIdx.value - 1 + list.length) % list.length;
    }
    return;
  }
  if (ev.key === 'Enter' && !ev.isComposing) {
    ev.preventDefault();
    const chosen = list[fkLookupActiveIdx.value];
    if (chosen) selectFkLookupOption(chosen);
    return;
  }
  if (ev.key === 'Escape') {
    ev.preventDefault();
    showFkLookupPopover.value = false;
  }
}

function makeFkCacheKey(res: ResultTabItem, fk: ForeignKeyMeta): string {
  return `${res.profileId}:${res.dbName}:${fk.referencedTable}:${fk.referencedColumn}`;
}

const editingColumnMeta = computed<ColumnMeta | null>(() => {
  const ed = editingCell.value;
  const res = currentResult.value;
  if (!ed || !res?.columnMeta) return null;
  return res.columnMeta.find((c) => c.name.toLowerCase() === ed.col.toLowerCase()) ?? null;
});

const editingColumnSpec = computed(() => {
  const ed = editingCell.value;
  const res = currentResult.value;
  if (!ed || !res) return detectColumnEditorSpec(null, null);
  const sampleVal = ed.isInserted
    ? activeDraft.value?.inserted[ed.rowIdx]?.[ed.col]
    : res.rows[ed.rowIdx]?.[ed.col];
  return detectColumnEditorSpec(editingColumnMeta.value?.dataType, sampleVal);
});

const editingColumnFk = computed<ForeignKeyMeta | undefined>(() => {
  const ed = editingCell.value;
  if (!ed) return undefined;
  return getFkForCol(ed.col);
});

const editingColumnEnumDict = computed<EnumDictEntry[]>(() => {
  const ed = editingCell.value;
  if (!ed) return [];
  return columnEnumDictMap.value[ed.col] ?? [];
});

const editingEnumMergedOptions = computed<Array<{ code: string; label: string | null }>>(() => {
  const spec = editingColumnSpec.value;
  const dict = editingColumnEnumDict.value;
  if (spec.kind === 'enum' && spec.enumValues.length > 0) {
    const dictMap = new Map(dict.map((d) => [d.code.toLowerCase(), d.label]));
    const out: Array<{ code: string; label: string | null }> = [];
    const seen = new Set<string>();
    for (const ev of spec.enumValues) {
      seen.add(ev.toLowerCase());
      out.push({ code: ev, label: dictMap.get(ev.toLowerCase()) ?? null });
    }
    for (const d of dict) {
      if (!seen.has(d.code.toLowerCase())) {
        seen.add(d.code.toLowerCase());
        out.push({ code: d.code, label: d.label });
      }
    }
    return out;
  }
  if (dict.length > 0 && spec.kind !== 'set') {
    return dict.map((d) => ({ code: d.code, label: d.label }));
  }
  return [];
});

const editingDateTimeInputVal = computed(() => {
  const ed = editingCell.value;
  if (!ed || ed.setNullFlag) return '';
  return toDateTimeInputValue(ed.draftText, editingColumnSpec.value.kind === 'date');
});

function onEditingDateTimePickerInput(ev: Event) {
  const ed = editingCell.value;
  if (!ed) return;
  const val = (ev.target as HTMLInputElement).value;
  ed.draftText = fromDateTimeInputValue(val, editingColumnSpec.value.kind === 'date');
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

function applyEditingNow() {
  const ed = editingCell.value;
  if (!ed) return;
  ed.draftText = formatLocalDateTime(new Date(), editingColumnSpec.value.kind === 'date');
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

function applyEditingTodayMidnight() {
  const ed = editingCell.value;
  if (!ed) return;
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  ed.draftText = formatLocalDateTime(today, editingColumnSpec.value.kind === 'date');
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

const editingSetSelectedSet = computed(() => {
  const ed = editingCell.value;
  if (!ed || ed.setNullFlag || !ed.draftText.trim()) return new Set<string>();
  return new Set(
    ed.draftText
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean),
  );
});

function selectEditingEnumValue(val: string) {
  const ed = editingCell.value;
  if (!ed) return;
  ed.draftText = val;
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

function toggleEditingSetValue(val: string) {
  const ed = editingCell.value;
  if (!ed) return;
  const list = ed.setNullFlag
    ? []
    : ed.draftText
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean);
  const idx = list.indexOf(val);
  if (idx >= 0) list.splice(idx, 1);
  else list.push(val);
  ed.draftText = list.join(',');
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

const editingBoolActive = computed<'true' | 'false' | null>(() => {
  const ed = editingCell.value;
  if (!ed || ed.setNullFlag) return null;
  const low = ed.draftText.trim().toLowerCase();
  if (low === 'true' || low === '1' || low === 't' || low === 'yes') return 'true';
  if (low === 'false' || low === '0' || low === 'f' || low === 'no') return 'false';
  return null;
});

function setEditingBoolValue(truthy: boolean) {
  const ed = editingCell.value;
  if (!ed) return;
  const numeric = editingColumnSpec.value.boolStyle === 'numeric';
  ed.draftText = numeric ? (truthy ? '1' : '0') : truthy ? 'true' : 'false';
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

const filteredFkLookupOptions = computed(() =>
  filterFkCandidateRecords(fkLookupState.options, fkLookupState.filterText),
);

watch(filteredFkLookupOptions, (list) => {
  if (fkLookupActiveIdx.value >= list.length) {
    fkLookupActiveIdx.value = Math.max(0, list.length - 1);
  }
});

async function loadFkLookupOptions(forceRefresh = false) {
  const res = currentResult.value;
  const fk = editingColumnFk.value;
  if (!res || !fk || fkLookupState.loading) return;

  const cacheKey = makeFkCacheKey(res, fk);
  if (!forceRefresh && fkLookupCache.has(cacheKey)) {
    fkLookupState.loadedKey = cacheKey;
    fkLookupState.options = [...fkLookupCache.get(cacheKey)!];
    fkLookupState.error = null;
    return;
  }

  fkLookupState.loading = true;
  fkLookupState.error = null;
  try {
    let refDb: string | undefined = res.dbName || undefined;
    let refTable = fk.referencedTable.trim();
    if (refTable.includes('.')) {
      const segs = refTable.split('.');
      refDb = segs.slice(0, -1).join('.');
      refTable = segs[segs.length - 1];
    }
    const sql = buildTablePageQuerySql({
      dbName: refDb,
      tableName: refTable,
      engineKey: res.engineKey,
      limit: 100,
      offset: 0,
    });
    const collectedRows: Record<string, unknown>[] = [];
    let cols: string[] = [];
    const summary = await executeSql(
      res.profileId,
      res.dbName || null,
      sql,
      100,
      (chunk: QueryChunk) => {
        if (cols.length === 0 && chunk.columns?.length) cols = chunk.columns;
        if (chunk.rows?.length && collectedRows.length < 100) {
          const remain = 100 - collectedRows.length;
          collectedRows.push(...chunk.rows.slice(0, remain));
        }
      },
      undefined,
      15,
      true,
    );
    if (!summary.success) {
      fkLookupState.error = summary.errorMessage || '拉取关联表参考数据失败';
      return;
    }

    const options = extractFkCandidatesFromRows(collectedRows, cols, fk.referencedColumn, 150);
    fkLookupCache.set(cacheKey, options);
    fkLookupState.loadedKey = cacheKey;
    fkLookupState.options = options;
    if (options.length === 0) {
      fkLookupState.error = `关联表 ${fk.referencedTable} 暂无可选记录`;
    }
  } catch (err) {
    fkLookupState.error = err instanceof Error ? err.message : String(err);
  } finally {
    fkLookupState.loading = false;
  }
}

function selectFkLookupOption(opt: FkLookupOption) {
  const ed = editingCell.value;
  if (!ed) return;
  ed.draftText = opt.valueText;
  ed.setNullFlag = false;
  ed.errorMsg = null;
}

function triggerBinaryFilePicker() {
  binaryFileInputRef.value?.click();
}

async function onBinaryFileSelected(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  const ed = editingCell.value;
  if (!file || !ed) return;

  const MAX_BYTES = 4 * 1024 * 1024;
  if (file.size > MAX_BYTES) {
    ed.errorMsg = `文件大小超过 4 MB（当前 ${(file.size / 1024 / 1024).toFixed(2)} MB），请选择较小文件写入单元格`;
    return;
  }
  try {
    const buf = await file.arrayBuffer();
    const bytes = new Uint8Array(buf);
    ed.draftText =
      binaryEncodeMode.value === 'hex'
        ? bytesToHexString(bytes, true)
        : bytesToBase64String(bytes);
    ed.setNullFlag = false;
    ed.errorMsg = null;
    binaryLoadedFileInfo.value = `${file.name} (${bytes.length.toLocaleString()} B · ${
      binaryEncodeMode.value === 'hex' ? 'Hex' : 'Base64'
    })`;
  } catch (err) {
    ed.errorMsg = `读取本地文件失败: ${String(err)}`;
  }
}

const editingCellLivePreview = computed(() => {
  const ed = editingCell.value;
  const res = currentResult.value;
  if (!ed || !res || ed.isInserted) return null;
  const origRow = res.rows[ed.rowIdx];
  if (!origRow) return null;
  const origVal = origRow[ed.col];
  const nextVal = ed.setNullFlag ? null : coerceInputValue(ed.draftText, origVal);
  const tableName = effectiveTargetTable.value.trim();
  const rawPlan = generateSingleCellUpdatePlan({
    tableName: tableName || 'target_table',
    dbName: res.dbName,
    engineKey: res.engineKey,
    columns: res.columns,
    primaryKeys: res.primaryKeys,
    uniqueKeys: res.uniqueKeys,
    preferredKeyColumns: activeDraft.value?.preferredKeyColumns,
    originalRow: origRow,
    targetColumn: ed.col,
    newValue: nextVal,
  });
  const plan = rawPlan
    ? { ...rawPlan, sql: replaceDefaultSentinelsInSql(rawPlan.sql) }
    : null;
  return {
    hasTargetTable: Boolean(tableName),
    unchanged: nextVal === origVal,
    nextVal,
    plan,
  };
});

function toggleEditingCellCustomSql() {
  const ed = editingCell.value;
  if (!ed) return;
  if (!ed.customSqlMode) {
    ed.customSqlText = editingCellLivePreview.value?.plan?.sql ?? '';
    ed.customSqlMode = true;
  } else {
    ed.customSqlMode = false;
  }
}

function commitInlineEdit(setNull?: boolean) {
  const ed = editingCell.value;
  const res = currentResult.value;
  if (!ed || !res) return;
  const useNull = setNull ?? ed.setNullFlag;
  const label = useNull ? `置 NULL [${ed.col}]` : `编辑单元格 [${ed.col}]`;

  runUndoableDraftMutation(label, (draft) => {
    if (ed.isInserted) {
      const targetRow = draft.inserted[ed.rowIdx];
      if (targetRow) {
        targetRow[ed.col] = useNull ? null : ed.draftText;
      }
    } else {
      const origVal = res.rows[ed.rowIdx]?.[ed.col];
      const nextVal = useNull ? null : coerceInputValue(ed.draftText, origVal);
      if (nextVal === origVal) {
        if (draft.modified[ed.rowIdx]) {
          delete draft.modified[ed.rowIdx][ed.col];
          if (Object.keys(draft.modified[ed.rowIdx]).length === 0) {
            delete draft.modified[ed.rowIdx];
          }
        }
      } else {
        if (!draft.modified[ed.rowIdx]) draft.modified[ed.rowIdx] = {};
        draft.modified[ed.rowIdx][ed.col] = nextVal;
      }
    }
  });
  editingCell.value = null;
  syncValueViewerDraft();
}

function confirmEditingCell(forceStageOnly = false) {
  const ed = editingCell.value;
  const res = currentResult.value;
  if (!ed || !res || ed.submitting) return;
  if (ed.isInserted || !instantEditExecute.value || forceStageOnly) {
    commitInlineEdit();
    return;
  }

  const tableName = effectiveTargetTable.value.trim();
  if (!tableName) {
    ed.errorMsg = '当前为自定义 SQL 结果，请先在上方下拉框选择或输入目标表名，再执行更新 SQL';
    return;
  }
  if (isTableNameAView(res, tableName)) {
    ed.errorMsg = `「${tableName}」是数据库视图，不能修改数据！`;
    notifyViewReadOnly('修改数据');
    return;
  }

  const preview = editingCellLivePreview.value;
  const sqlToRun = (ed.customSqlMode ? ed.customSqlText : preview?.plan?.sql ?? '').trim();
  if (!sqlToRun) {
    if (preview?.unchanged) {
      editingCell.value = null;
      return;
    }
    ed.errorMsg = '未能生成可执行的 UPDATE SQL，请检查目标表与单元格值';
    return;
  }

  const nextVal = preview?.nextVal;
  const rowIdx = ed.rowIdx;
  const col = ed.col;
  const singlePlan = preview?.plan ?? {
    statements: [sqlToRun],
    usedPrimaryKey: res.primaryKeys.length > 0,
    keyColumns: res.primaryKeys,
    warning: null,
  };

  ed.submitting = true;
  ed.errorMsg = null;

  emit(
    'execute-grid-sql-direct',
    {
      resultTabId: res.id,
      profileId: res.profileId,
      profileName: res.profileName,
      profileEnv: res.profileEnv,
      dbName: res.dbName,
      tableName,
      plan: {
        statements: [sqlToRun],
        usedPrimaryKey: singlePlan.usedPrimaryKey,
        keyColumns: singlePlan.keyColumns,
        warning: singlePlan.warning,
      },
    },
    sqlToRun,
    {
      inPlaceCell: ed.customSqlMode ? undefined : { origIdx: rowIdx, col, newVal: nextVal },
      onDone: (ok, errMsg) => {
        if (ok) {
          const draft = ensureDraft(res.id);
          if (draft.modified[rowIdx]) {
            delete draft.modified[rowIdx][col];
            if (Object.keys(draft.modified[rowIdx]).length === 0) {
              delete draft.modified[rowIdx];
            }
          }
          editingCell.value = null;
          syncValueViewerDraft();
          triggerSavedFlash(rowIdx, col);
        } else if (editingCell.value) {
          editingCell.value.submitting = false;
          editingCell.value.errorMsg = errMsg || 'SQL 执行失败';
        }
      },
    },
  );
}

function cancelInlineEdit() {
  if (editingCell.value?.submitting) return;
  editingCell.value = null;
}

function addNewRow() {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('新增数据行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法新增行', 'warn');
    return;
  }
  let newIdx = 0;
  runUndoableDraftMutation('新增行', (draft) => {
    const blank: Record<string, unknown> = {};
    for (const col of res.columns) {
      blank[col] = '';
    }
    draft.inserted.push(blank);
    newIdx = draft.inserted.length - 1;
  });
  selectedIsInserted.value = true;
  selectedRowOrigIdx.value = newIdx;
  selectedColName.value = res.columns[0] ?? '';
  if (res.columns[0]) {
    void startEditCell(true, newIdx, res.columns[0]);
  }
}

function toggleDeleteSelectedRow() {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('删除数据行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法删除行', 'warn');
    return;
  }
  if (selectedIsInserted.value) {
    runUndoableDraftMutation('移除新增行', (draft) => {
      if (selectedRowOrigIdx.value >= 0 && selectedRowOrigIdx.value < draft.inserted.length) {
        draft.inserted.splice(selectedRowOrigIdx.value, 1);
      }
    });
    selectedIsInserted.value = false;
    selectedRowOrigIdx.value = 0;
    return;
  }
  const idx = selectedRowOrigIdx.value;
  if (idx < 0 || idx >= res.rows.length) return;
  runUndoableDraftMutation('标记/取消删除行', (draft) => {
    const pos = draft.deleted.indexOf(idx);
    if (pos >= 0) {
      draft.deleted.splice(pos, 1);
    } else {
      draft.deleted.push(idx);
    }
  });
}

const selectedRowSet = computed(() => new Set(selectedRowIndices.value));

function onRowNumClick(ev: MouseEvent, origIdx: number, displayIdx: number) {
  selectedIsInserted.value = false;
  selectedRowOrigIdx.value = origIdx;
  if (selectedColName.value) {
    syncValueViewerDraft();
  }
  const rows = displayedRows.value;
  if (ev.shiftKey && lastClickedDisplayIdx.value !== null) {
    const start = Math.min(lastClickedDisplayIdx.value, displayIdx);
    const end = Math.max(lastClickedDisplayIdx.value, displayIdx);
    const merged = new Set(selectedRowIndices.value);
    for (let i = start; i <= end; i += 1) {
      if (rows[i]) merged.add(rows[i].origIdx);
    }
    selectedRowIndices.value = [...merged];
  } else if (ev.ctrlKey || ev.metaKey) {
    const idx = selectedRowIndices.value.indexOf(origIdx);
    if (idx >= 0) {
      selectedRowIndices.value = selectedRowIndices.value.filter((x) => x !== origIdx);
    } else {
      selectedRowIndices.value = [...selectedRowIndices.value, origIdx];
    }
    lastClickedDisplayIdx.value = displayIdx;
  } else {
    if (selectedRowIndices.value.length === 1 && selectedRowIndices.value[0] === origIdx) {
      selectedRowIndices.value = [];
    } else {
      selectedRowIndices.value = [origIdx];
    }
    lastClickedDisplayIdx.value = displayIdx;
  }
}

function toggleSelectAllDisplayedRows() {
  if (displayedRows.value.length === 0) return;
  if (selectedRowIndices.value.length === displayedRows.value.length) {
    selectedRowIndices.value = [];
  } else {
    selectedRowIndices.value = displayedRows.value.map((r) => r.origIdx);
  }
}

function duplicateRowsByIndices(indices: number[]) {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('复制新增行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法新增复制行', 'warn');
    return;
  }
  const unique = Array.from(new Set(indices)).filter((i) => i >= 0 && i < res.rows.length);
  if (unique.length === 0) {
    emit('notify', '请先选择要复制的数据行');
    return;
  }
  let lastIdx = 0;
  runUndoableDraftMutation(`克隆新增 ${unique.length} 行`, (draft) => {
    for (const idx of unique) {
      const src = res.rows[idx] ?? {};
      const merged = draft.modified[idx] ? { ...src, ...draft.modified[idx] } : { ...src };
      const clone: Record<string, unknown> = {};
      for (const col of res.columns) {
        clone[col] = merged[col] ?? null;
      }
      draft.inserted.push(clone);
    }
    lastIdx = draft.inserted.length - 1;
  });
  selectedIsInserted.value = true;
  selectedRowOrigIdx.value = lastIdx;
  emit('notify', `已克隆 ${unique.length} 行为待新增记录，可在底部查看或提交`);
}

function markSelectedRowsDeleted() {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('标记删除行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法标记删除', 'warn');
    return;
  }
  if (selectedRowIndices.value.length === 0) return;
  runUndoableDraftMutation(`标记删除 ${selectedRowIndices.value.length} 行`, (draft) => {
    const delSet = new Set(draft.deleted);
    for (const idx of selectedRowIndices.value) {
      delSet.add(idx);
    }
    draft.deleted = [...delSet];
  });
  emit('notify', `已将选中的 ${selectedRowIndices.value.length} 行标记为删除`);
}

function submitServerQuery(pageIndex = 0, pageSizeOverride?: number) {
  const res = currentResult.value;
  if (!res || !res.sourceTable) return;
  const where = serverWhereInput.value.trim();
  const orderBy = serverOrderByInput.value.trim();
  whereSuggestOpen.value = false;
  orderSuggestOpen.value = false;
  showFilterHistoryMenu.value = false;
  if (currentFilterHistoryKey.value && (where || orderBy)) {
    tableFilterHistory.value = recordTableFilterHistory(
      currentFilterHistoryKey.value,
      where,
      orderBy,
      20,
    );
  }
  emit('server-query-page', res, {
    where,
    orderBy,
    pageIndex: Math.max(0, pageIndex),
    pageSize: Math.max(1, pageSizeOverride ?? res.pageSize ?? 100),
  });
}

function resetServerQuery() {
  serverWhereInput.value = '';
  serverOrderByInput.value = '';
  submitServerQuery(0);
}

function applyCellServerFilter(operator: '=' | '!=' | 'IS NULL' | 'LIKE') {
  const res = currentResult.value;
  if (!res || !cellCtxMenu.col) return;
  const val = getContextCellRaw();
  serverWhereInput.value = appendWhereCondition(
    serverWhereInput.value,
    cellCtxMenu.col,
    operator,
    val,
    res.engineKey,
  );
  if (res.sourceTable) {
    submitServerQuery(0);
  } else {
    emit('notify', '当前为自定义 SQL 结果，已生成 WHERE 片段（仅单表查询支持一键重查）');
  }
}

function buildCurrentMutationPlan(opts?: {
  mergeMode?: GridUpdateMergeMode;
  preferredKeyColumns?: string[];
}): GridMutationPlan | null {
  const res = currentResult.value;
  const draft = activeDraft.value;
  if (!res || !draft) return null;
  const tableName = effectiveTargetTable.value.trim();
  if (!tableName) {
    emit('notify', '请先在变更栏中选择目标表名，再生成修改 SQL', 'warn');
    return null;
  }
  if (isTableNameAView(res, tableName)) {
    notifyViewReadOnly('提交数据变更');
    return null;
  }
  const rawPlan = generateGridMutationSql({
    tableName,
    dbName: res.dbName,
    engineKey: res.engineKey,
    columns: res.columns,
    primaryKeys: res.primaryKeys,
    uniqueKeys: res.uniqueKeys,
    preferredKeyColumns: opts?.preferredKeyColumns ?? draft.preferredKeyColumns,
    mergeMode: opts?.mergeMode ?? 'per_row',
    originalRows: res.rows,
    modifiedCells: draft.modified,
    deletedRowIndices: draft.deleted,
    insertedRows: draft.inserted,
  });
  const plan: GridMutationPlan = {
    ...rawPlan,
    statements: rawPlan.statements.map(replaceDefaultSentinelsInSql),
    perRowStatements: rawPlan.perRowStatements?.map(replaceDefaultSentinelsInSql),
    mergedStatements: rawPlan.mergedStatements?.map(replaceDefaultSentinelsInSql),
  };
  if (plan.statements.length === 0) {
    emit('notify', '当前没有可提交的有效变更');
    return null;
  }
  return plan;
}

function triggerPreviewMutations(opts?: {
  mergeMode?: GridUpdateMergeMode;
  preferredKeyColumns?: string[];
}) {
  const res = currentResult.value;
  if (!res) return;
  const plan = buildCurrentMutationPlan(opts);
  if (!plan) return;
  emit('preview-grid-mutations', {
    resultTabId: res.id,
    profileId: res.profileId,
    profileName: res.profileName,
    profileEnv: res.profileEnv,
    dbName: res.dbName,
    tableName: effectiveTargetTable.value.trim(),
    plan,
  });
}

// ==================== Whole-Page / Range Batch Column Edit ====================
const batchColModal = reactive<{
  visible: boolean;
  initialCol: string;
  initialValue: string;
  initialSetNull: boolean;
  initialScope: 'page' | 'selected' | 'range';
}>({
  visible: false,
  initialCol: '',
  initialValue: '',
  initialSetNull: false,
  initialScope: 'page',
});

const hasEditablePageRows = computed<boolean>(() => {
  const res = currentResult.value;
  if (!res || displayedRows.value.length === 0) return false;
  const delCount = activeDraft.value?.deleted.length ?? 0;
  if (delCount === 0) return true;
  const deletedSet = deletedRowSet.value;
  return displayedRows.value.some((item) => !deletedSet.has(item.origIdx));
});

const batchEditablePageRows = computed<BatchColumnRowItem[]>(() => {
  if (!batchColModal.visible) return [];
  const res = currentResult.value;
  if (!res) return [];
  const deletedSet = deletedRowSet.value;
  // 使用原始行数据作为 WHERE 锚点（保证主键/原值严格对应数据库当前记录）
  return displayedRows.value
    .filter((item) => !deletedSet.has(item.origIdx))
    .map((item) => ({
      origIdx: item.origIdx,
      row: res.rows[item.origIdx] ?? item.row,
    }));
});

function openBatchColumnEdit(opts?: {
  col?: string;
  value?: string;
  setNull?: boolean;
  scope?: 'page' | 'selected' | 'range';
}) {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('批量修改数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改结果集', 'warn');
    return;
  }
  if (!hasEditablePageRows.value) {
    emit('notify', '当前页没有可修改的数据行', 'warn');
    return;
  }
  const tableName = effectiveTargetTable.value.trim();
  if (tableName && res.primaryKeys.length === 0) {
    emit('resolve-table-keys', res, tableName);
  }
  const defaultScope =
    opts?.scope ?? (hasMultiCellRange.value ? 'range' : 'page');
  batchColModal.initialCol = opts?.col ?? (defaultScope === 'range' ? '' : selectedColName.value ?? '');
  batchColModal.initialValue = opts?.value ?? '';
  batchColModal.initialSetNull = Boolean(opts?.setNull);
  batchColModal.initialScope = defaultScope;
  batchColModal.visible = true;
}

function openBatchEditFromFloatingCell() {
  const ed = editingCell.value;
  if (!ed || ed.isInserted) return;
  const col = ed.col;
  const val = ed.draftText;
  const isNull = ed.setNullFlag;
  editingCell.value = null;
  openBatchColumnEdit({
    col,
    value: val,
    setNull: isNull,
    scope: hasMultiCellRange.value ? 'range' : 'page',
  });
}

function applyFloatingEditToSelectedRange() {
  const ed = editingCell.value;
  if (!ed || ed.isInserted || !hasMultiCellRange.value) return;
  const valText = ed.draftText;
  const isNull = ed.setNullFlag;
  editingCell.value = null;
  applyUniformValueToRange(valText, isNull, '__ALL__');
}

function handleApplyBatchColumnEdit(result: BatchColumnEditResult) {
  const res = currentResult.value;
  if (!res) return;
  const cols =
    result.targetColumns && result.targetColumns.length > 0
      ? result.targetColumns
      : [result.targetColumn];
  let changedCells = 0;
  runUndoableDraftMutation(`批量修改 ${cols.length > 1 ? `${cols.length} 列` : `[${cols[0]}]`}`, (draft) => {
    if (result.preferredKeyColumns.length > 0) {
      draft.preferredKeyColumns = [...result.preferredKeyColumns];
    }
    for (const rowIdx of result.targetRowIndices) {
      const perRowMap =
        result.newValuesByRow?.[rowIdx] ?? { [result.targetColumn]: result.newValueByRow[rowIdx] };
      for (const [col, nextVal] of Object.entries(perRowMap)) {
        const origVal = res.rows[rowIdx]?.[col];
        if (nextVal === origVal) {
          if (draft.modified[rowIdx]) {
            delete draft.modified[rowIdx][col];
            if (Object.keys(draft.modified[rowIdx]).length === 0) {
              delete draft.modified[rowIdx];
            }
          }
        } else {
          if (!draft.modified[rowIdx]) draft.modified[rowIdx] = {};
          draft.modified[rowIdx][col] = nextVal;
          changedCells += 1;
        }
      }
    }
  });
  batchColModal.visible = false;
  syncValueViewerDraft();

  if (result.openPreviewModal) {
    triggerPreviewMutations({
      mergeMode: result.mergeMode,
      preferredKeyColumns: result.preferredKeyColumns,
    });
  } else {
    const colDesc = cols.length > 1 ? `${cols.length} 列（${changedCells} 格）` : `[${cols[0]}]`;
    emit(
      'notify',
      `已将 ${result.targetRowIndices.length} 行的 ${colDesc} 批量暂存，点击「预览 / 编辑 SQL」即可核对每条主键 UPDATE`,
    );
  }
}

watch(
  () => [currentResult.value?.id, activeDraft.value?.overrideTable] as const,
  ([, overrideTbl]) => {
    const res = currentResult.value;
    const clean = (overrideTbl || '').trim();
    if (res && !res.sourceTable && clean && res.dbName) {
      emit('resolve-table-keys', res, clean);
    }
  },
);

function triggerDirectBatchMutations() {
  const res = currentResult.value;
  if (!res) return;
  const plan = buildCurrentMutationPlan();
  if (!plan) return;
  if (res.profileEnv === 'PROD') {
    triggerPreviewMutations();
    return;
  }
  const sqlText = plan.statements.join('\n');
  emit(
    'execute-grid-sql-direct',
    {
      resultTabId: res.id,
      profileId: res.profileId,
      profileName: res.profileName,
      profileEnv: res.profileEnv,
      dbName: res.dbName,
      tableName: effectiveTargetTable.value.trim(),
      plan,
    },
    sqlText,
  );
}

function copyMutationsSql() {
  const plan = buildCurrentMutationPlan();
  if (!plan) return;
  void copyText(plan.statements.join('\n'));
}

function revertCurrentDraft() {
  if (!currentResult.value) return;
  runUndoableDraftMutation('清空全部未提交修改', (draft) => {
    draft.modified = {};
    draft.deleted = [];
    draft.inserted = [];
  });
  editingCell.value = null;
  syncValueViewerDraft();
  emit('notify', '已撤销当前结果集的全部未提交修改（按 Ctrl+Z 可恢复）');
}

// ==================== Selection, Range Stats, Paste, Watch & Decoders ====================
const orderedDisplayCols = computed(() => [
  ...currentPinnedCols.value,
  ...scrollableColumns.value,
  ...currentPinnedRightCols.value,
]);

const colOrderIndexMap = computed(() => {
  const m = new Map<string, number>();
  orderedDisplayCols.value.forEach((c, idx) => m.set(c, idx));
  return m;
});

const selectionBounds = computed<GridSelectionBounds | null>(() =>
  normalizeSelectionBounds(
    rangeAnchor.value,
    rangeEnd.value,
    displayedRows.value.length,
    orderedDisplayCols.value.length,
  ),
);

const hasMultiCellRange = computed(() => {
  const b = selectionBounds.value;
  return Boolean(b && (b.r2 > b.r1 || b.c2 > b.c1));
});

const selectedRangeColumns = computed(() =>
  getSelectedRangeColumns(selectionBounds.value, orderedDisplayCols.value),
);

const selectedRangeRowIndices = computed(() =>
  getSelectedRangeRowIndices(selectionBounds.value, displayedRows.value),
);

const selectedRangeColsSet = computed(() => new Set(selectedRangeColumns.value));
const selectedHeaderColsSet = computed(() => new Set(selectedHeaderCols.value));

watch(selectedRangeColumns, (cols) => {
  if (cols.length === 0) {
    rangeBatchTargetCol.value = '__ALL__';
    return;
  }
  if (cols.length === 1) {
    rangeBatchTargetCol.value = cols[0];
  } else if (rangeBatchTargetCol.value !== '__ALL__' && !cols.includes(rangeBatchTargetCol.value)) {
    rangeBatchTargetCol.value = '__ALL__';
  }
});

function isCellInRange(dispRow: number, col: string): boolean {
  const b = selectionBounds.value;
  if (!b) return false;
  if (b.r1 === b.r2 && b.c1 === b.c2) return false;
  const cIdx = colOrderIndexMap.value.get(col);
  if (cIdx === undefined) return false;
  return dispRow >= b.r1 && dispRow <= b.r2 && cIdx >= b.c1 && cIdx <= b.c2;
}

function getCellRangeEdgeClasses(dispRow: number, col: string) {
  const b = selectionBounds.value;
  const cIdx = colOrderIndexMap.value.get(col);
  const inMulti = Boolean(b && (b.r2 > b.r1 || b.c2 > b.c1) && cIdx !== undefined && isCoordInsideBounds(b, dispRow, cIdx));
  const inFill = Boolean(
    fillPreview.value &&
      cIdx !== undefined &&
      isCoordInsideBounds(fillPreview.value.targetBounds, dispRow, cIdx),
  );
  return {
    'range-selected-cell': inMulti,
    'range-edge-top': inMulti && dispRow === b!.r1,
    'range-edge-bottom': inMulti && dispRow === b!.r2,
    'range-edge-left': inMulti && cIdx === b!.c1,
    'range-edge-right': inMulti && cIdx === b!.c2,
    'fill-preview-cell': inFill,
  };
}

function isFillHandleAnchorCell(dispRow: number, col: string): boolean {
  const res = currentResult.value;
  if (!res || res.readOnly || isTargetView.value || selectedIsInserted.value) return false;
  const b = selectionBounds.value;
  if (!b) return false;
  const cIdx = colOrderIndexMap.value.get(col);
  return cIdx !== undefined && dispRow === b.r2 && cIdx === b.c2;
}

function clearRangeSelection() {
  rangeAnchor.value = null;
  rangeEnd.value = null;
  selectedHeaderCols.value = [];
  rangeBatchValue.value = '';
}

function stageCellChanges(changes: GridCellChangeItem[], noticePrefix: string): number {
  const res = currentResult.value;
  if (!res) return 0;
  if (isTargetView.value) {
    notifyViewReadOnly('修改数据');
    return 0;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改结果集', 'warn');
    return 0;
  }
  if (changes.length === 0) return 0;
  const deletedSet = deletedRowSet.value;
  let applied = 0;
  runUndoableDraftMutation(noticePrefix, (draft) => {
    for (const ch of changes) {
      if (deletedSet.has(ch.origIdx)) continue;
      const origVal = res.rows[ch.origIdx]?.[ch.col];
      if (ch.newValue === origVal) {
        if (draft.modified[ch.origIdx]) {
          delete draft.modified[ch.origIdx][ch.col];
          if (Object.keys(draft.modified[ch.origIdx]).length === 0) {
            delete draft.modified[ch.origIdx];
          }
        }
      } else {
        if (!draft.modified[ch.origIdx]) draft.modified[ch.origIdx] = {};
        draft.modified[ch.origIdx][ch.col] = ch.newValue;
      }
      applied += 1;
    }
  });
  syncValueViewerDraft();
  if (applied > 0) {
    emit('notify', `${noticePrefix} ${applied} 个单元格，可点击上方变更栏预览或直接执行 SQL`);
  }
  return applied;
}

function applyUniformValueToRange(rawText: string, setNull: boolean, colTargetOverride?: string) {
  const res = currentResult.value;
  const b = selectionBounds.value;
  if (!res || !b) return;
  if (isTargetView.value) {
    notifyViewReadOnly(setNull ? '设为 NULL' : '批量修改区域数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改结果集', 'warn');
    return;
  }
  const targetSetting = colTargetOverride ?? rangeBatchTargetCol.value;
  const cols =
    targetSetting === '__ALL__'
      ? selectedRangeColumns.value
      : selectedRangeColumns.value.includes(targetSetting)
        ? [targetSetting]
        : selectedRangeColumns.value;
  if (cols.length === 0) return;

  const rows = displayedRows.value;
  const changes: GridCellChangeItem[] = [];
  for (let r = b.r1; r <= b.r2 && r < rows.length; r += 1) {
    const origIdx = rows[r].origIdx;
    for (const col of cols) {
      const origVal = res.rows[origIdx]?.[col];
      const nextVal = setNull ? null : coerceInputValue(rawText, origVal);
      changes.push({ origIdx, col, newValue: nextVal });
    }
  }
  stageCellChanges(changes, setNull ? '已将选区设为 NULL，共' : '已批量修改选区');
}

function applyFillDown() {
  const b = selectionBounds.value;
  if (!b || b.r2 <= b.r1) {
    emit('notify', '请先框选至少 2 行区域，再使用向下填充 (Ctrl+D)');
    return;
  }
  const changes = computeFillDownChanges(b, orderedDisplayCols.value, displayedRows.value);
  stageCellChanges(changes, '已按首行向下填充');
}

function applyFillRight() {
  const b = selectionBounds.value;
  if (!b || b.c2 <= b.c1) {
    emit('notify', '请先框选至少 2 列区域，再使用向右填充 (Ctrl+R)');
    return;
  }
  const changes = computeFillRightChanges(b, orderedDisplayCols.value, displayedRows.value);
  stageCellChanges(changes, '已按首列向右填充');
}

function setSelectedRangeNull() {
  const b = selectionBounds.value;
  if (!b) return;
  applyUniformValueToRange('', true, '__ALL__');
}

// ==================== Column Header Selection & Right-Click Copy ====================
const headerCtxMenu = reactive<{
  visible: boolean;
  x: number;
  y: number;
  col: string;
}>({
  visible: false,
  x: 0,
  y: 0,
  col: '',
});

const headerCtxTargetCols = computed<string[]>(() => {
  const col = headerCtxMenu.col;
  if (!col) return [];
  if (selectedHeaderCols.value.length > 1 && selectedHeaderColsSet.value.has(col)) {
    return orderedDisplayCols.value.filter((c) => selectedHeaderColsSet.value.has(c));
  }
  if (selectedRangeColumns.value.length > 1 && selectedRangeColsSet.value.has(col)) {
    return selectedRangeColumns.value;
  }
  return [col];
});

function selectWholeColumnRange(col: string) {
  const cIdx = colOrderIndexMap.value.get(col);
  const rows = displayedRows.value;
  if (cIdx === undefined) return;
  selectedHeaderCols.value = [col];
  selectedColName.value = col;
  if (rows.length > 0) {
    selectedIsInserted.value = false;
    selectedRowOrigIdx.value = rows[0].origIdx;
    rangeAnchor.value = { dispRow: 0, colIdx: cIdx };
    rangeEnd.value = { dispRow: rows.length - 1, colIdx: cIdx };
    syncValueViewerDraft();
    emit('notify', `已选中整列 [${col}]（本页 ${rows.length} 行），可直接修改、填充或复制`);
  }
}

function onHeaderMouseDown(ev: MouseEvent, col: string) {
  if (ev.button !== 0) return;
  const target = ev.target as HTMLElement | null;
  if (target?.closest('button, .col-resize-handle, .col-drag-handle')) return;
  if (ev.altKey) {
    startColReorderDrag(ev, col);
    return;
  }
  const cIdx = colOrderIndexMap.value.get(col);
  if (cIdx === undefined) return;
  cellCtxMenu.visible = false;
  headerCtxMenu.visible = false;
  if (ev.ctrlKey || ev.metaKey) return;
  isDraggingHeaders.value = true;
  headerDragAnchorColIdx.value = cIdx;
  headerDragMoved.value = false;
}

function onHeaderMouseEnter(col: string) {
  if (!isDraggingHeaders.value || headerDragAnchorColIdx.value === null) return;
  const cIdx = colOrderIndexMap.value.get(col);
  if (cIdx === undefined) return;
  if (cIdx !== headerDragAnchorColIdx.value) {
    headerDragMoved.value = true;
  }
  if (!headerDragMoved.value) return;
  const c1 = Math.min(headerDragAnchorColIdx.value, cIdx);
  const c2 = Math.max(headerDragAnchorColIdx.value, cIdx);
  const cols = orderedDisplayCols.value.slice(c1, c2 + 1);
  selectedHeaderCols.value = cols;
  selectedColName.value = col;
  if (displayedRows.value.length > 0) {
    selectedIsInserted.value = false;
    selectedRowOrigIdx.value = displayedRows.value[0].origIdx;
    rangeAnchor.value = { dispRow: 0, colIdx: c1 };
    rangeEnd.value = { dispRow: displayedRows.value.length - 1, colIdx: c2 };
  }
}

function onHeaderClick(col: string, ev: MouseEvent) {
  if (suppressNextHeaderClick.value) {
    suppressNextHeaderClick.value = false;
    return;
  }
  if (ev.ctrlKey || ev.metaKey) {
    ev.preventDefault();
    const cur = [...selectedHeaderCols.value];
    const idx = cur.indexOf(col);
    if (idx >= 0) cur.splice(idx, 1);
    else cur.push(col);
    selectedHeaderCols.value = cur;
    selectedColName.value = col;
    return;
  }
  toggleSort(col, ev);
}

function openHeaderContextMenu(ev: MouseEvent, col: string) {
  cellCtxMenu.visible = false;
  showColPicker.value = false;
  showExportMenu.value = false;
  selectedColName.value = col;
  if (
    !selectedHeaderColsSet.value.has(col) &&
    !(selectedRangeColumns.value.length > 1 && selectedRangeColsSet.value.has(col))
  ) {
    selectedHeaderCols.value = [col];
  }
  const menuW = 265;
  const menuH = 420;
  const maxX = Math.max(8, window.innerWidth - menuW);
  const maxY = Math.max(8, window.innerHeight - menuH);
  headerCtxMenu.x = Math.min(ev.clientX, maxX);
  headerCtxMenu.y = Math.min(ev.clientY, maxY);
  headerCtxMenu.col = col;
  headerCtxMenu.visible = true;
}

function copyColumnNames(cols: string[], mode: ColumnNameCopyMode) {
  copyColumnNamesFormatted(cols, mode);
}

const rangeSelectionStats = computed(() => {
  if (props.minimized || props.activeServiceTab !== 'result') return null;
  const b = selectionBounds.value;
  if (!b) return null;
  const rowsCount = b.r2 - b.r1 + 1;
  const colsCount = b.c2 - b.c1 + 1;
  if (rowsCount * colsCount <= 1) return null;
  return computeRangeSelectionMetrics(displayedRows.value, orderedDisplayCols.value, b);
});

function selectCell(isInserted: boolean, origIdx: number, col: string, ev?: MouseEvent, dispRow?: number) {
  selectedIsInserted.value = isInserted;
  selectedRowOrigIdx.value = origIdx;
  selectedColName.value = col;
  syncValueViewerDraft();
  if (!isInserted && dispRow !== undefined) {
    const colIdx = colOrderIndexMap.value.get(col);
    if (colIdx !== undefined) {
      if (ev?.shiftKey && rangeAnchor.value) {
        rangeEnd.value = { dispRow, colIdx };
      } else {
        rangeAnchor.value = { dispRow, colIdx };
        rangeEnd.value = { dispRow, colIdx };
      }
    }
  }
}

function addColumnFilterRule() {
  const res = currentResult.value;
  const col = newFilterCol.value || res?.columns[0] || '';
  if (!col) return;
  columnFilters.value.push({
    id: `cf-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    col,
    op: newFilterOp.value,
    value: newFilterVal.value,
  });
  newFilterVal.value = '';
}

function removeColumnFilterRule(id: string) {
  columnFilters.value = columnFilters.value.filter((r) => r.id !== id);
}

function clearColumnFilterRules() {
  columnFilters.value = [];
}

function handleGridPaste(ev: ClipboardEvent) {
  if (editingCell.value) return;
  const tgt = ev.target;
  if (
    tgt instanceof HTMLInputElement ||
    tgt instanceof HTMLTextAreaElement ||
    tgt instanceof HTMLSelectElement
  ) {
    return;
  }
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    ev.preventDefault();
    notifyViewReadOnly('粘贴修改数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法粘贴填充单元格', 'warn');
    return;
  }
  const clipText = ev.clipboardData?.getData('text/plain') ?? '';
  const rawMatrix = parseSpreadsheetPasteMatrix(clipText);
  if (rawMatrix.length === 0) return;
  const expanded = expandPasteMatrixToSelection(rawMatrix, selectionBounds.value);
  const matrix = expanded.rows;
  const MAX_PASTE_ROWS = 2_000;
  const MAX_PASTE_CELLS = 20_000;
  const totalRawCells = matrix.reduce((acc, row) => acc + row.length, 0);
  if (matrix.length > MAX_PASTE_ROWS || totalRawCells > MAX_PASTE_CELLS) {
    emit(
      'notify',
      `安全限制：单次网格粘贴最多允许 ${MAX_PASTE_ROWS} 行 / ${MAX_PASTE_CELLS} 个单元格（当前剪贴板含 ${matrix.length} 行 / ${totalRawCells} 格）`,
    );
    return;
  }
  ev.preventDefault();

  const b = selectionBounds.value;
  const startDispRow = b?.r1 ?? 0;
  const startColIdx = b?.c1 ?? Math.max(0, colOrderIndexMap.value.get(selectedColName.value) ?? 0);
  const cols = orderedDisplayCols.value;
  const dRows = displayedRows.value;

  let updatedCells = 0;
  let appendedRows = 0;
  runUndoableDraftMutation('粘贴填充矩阵', (draft) => {
    for (let r = 0; r < matrix.length; r++) {
      const line = matrix[r];
      const targetDispIdx = startDispRow + r;
      if (targetDispIdx < dRows.length) {
        const targetRow = dRows[targetDispIdx];
        for (let c = 0; c < line.length && startColIdx + c < cols.length; c++) {
          const colName = cols[startColIdx + c];
          const origVal = res.rows[targetRow.origIdx]?.[colName];
          const raw = line[c];
          const nextVal = raw === '<NULL>' || raw.toUpperCase() === 'NULL' ? null : coerceInputValue(raw, origVal);
          if (nextVal === origVal) {
            if (draft.modified[targetRow.origIdx]) {
              delete draft.modified[targetRow.origIdx][colName];
              if (Object.keys(draft.modified[targetRow.origIdx]).length === 0) {
                delete draft.modified[targetRow.origIdx];
              }
            }
          } else {
            if (!draft.modified[targetRow.origIdx]) draft.modified[targetRow.origIdx] = {};
            draft.modified[targetRow.origIdx][colName] = nextVal;
          }
          updatedCells += 1;
        }
      } else {
        const newObj: Record<string, unknown> = {};
        for (const colName of res.columns) newObj[colName] = null;
        for (let c = 0; c < line.length && startColIdx + c < cols.length; c++) {
          const colName = cols[startColIdx + c];
          const raw = line[c];
          newObj[colName] = raw === '<NULL>' || raw.toUpperCase() === 'NULL' ? null : raw;
          updatedCells += 1;
        }
        draft.inserted.push(newObj);
        appendedRows += 1;
      }
    }
  });
  syncValueViewerDraft();
  emit(
    'notify',
    `已从剪贴板批量填充 ${updatedCells} 个单元格${appendedRows > 0 ? `（含新增 ${appendedRows} 行）` : ''}，可点击「预览并执行 SQL」提交`,
  );
}

const currentWatchDiff = computed(() => {
  const res = currentResult.value;
  if (!res) return null;
  return watchDiffByTab[res.id] ?? null;
});

function restartWatchTimer() {
  if (watchTimerHandle !== null) {
    window.clearInterval(watchTimerHandle);
    watchTimerHandle = null;
  }
  const sec = watchIntervalSec.value;
  if (sec <= 0) {
    for (const key of Object.keys(watchPrevRowsByTab)) {
      delete watchPrevRowsByTab[key];
    }
    return;
  }
  watchTimerHandle = window.setInterval(() => {
    const res = currentResult.value;
    if (!res || props.executing || props.activeServiceTab !== 'result') return;
    watchPrevRowsByTab[res.id] = res.rows;
    emit('rerun-result', res, true);
  }, sec * 1000);
}

watch([watchIntervalSec, () => currentResult.value?.id], () => {
  restartWatchTimer();
});

watch(
  () => currentResult.value?.rows,
  (nextRows) => {
    const res = currentResult.value;
    if (!res || !nextRows) return;
    const prevRows = watchPrevRowsByTab[res.id];
    if (prevRows && watchIntervalSec.value > 0) {
      watchDiffByTab[res.id] = computeWatchResultDiff(prevRows, nextRows, res.columns);
      watchPrevRowsByTab[res.id] = nextRows;
    }
  },
);

watch(
  () => [currentResult.value?.id, currentResult.value?.columns],
  () => {
    rangeAnchor.value = null;
    rangeEnd.value = null;
    selectedHeaderCols.value = [];
    headerCtxMenu.visible = false;
    const cols = currentResult.value?.columns ?? [];
    if (!newFilterCol.value || !cols.includes(newFilterCol.value)) {
      newFilterCol.value = cols[0] ?? '';
    }
    if (!newCfCol.value || !cols.includes(newCfCol.value)) {
      newCfCol.value = cols[0] ?? '';
    }
    sortSpecs.value = [];
  },
);

const inspectedRawValue = computed(() => {
  const res = currentResult.value;
  if (!res || !selectedColName.value) return undefined;
  const draft = activeDraft.value;
  if (selectedIsInserted.value) {
    return draft?.inserted[selectedRowOrigIdx.value]?.[selectedColName.value];
  }
  if (draft?.modified[selectedRowOrigIdx.value] && Object.prototype.hasOwnProperty.call(draft.modified[selectedRowOrigIdx.value], selectedColName.value)) {
    return draft.modified[selectedRowOrigIdx.value][selectedColName.value];
  }
  return res.rows[selectedRowOrigIdx.value]?.[selectedColName.value];
});

function syncValueViewerDraft() {
  const val = inspectedRawValue.value;
  if (val === null || val === undefined) {
    valueViewerDraft.value = '';
    return;
  }
  if (typeof val === 'object') {
    valueViewerDraft.value = JSON.stringify(val, null, 2);
    return;
  }
  const str = String(val);
  if ((str.startsWith('{') && str.endsWith('}')) || (str.startsWith('[') && str.endsWith(']'))) {
    try {
      valueViewerDraft.value = JSON.stringify(JSON.parse(str), null, 2);
      return;
    } catch {
      // fall through
    }
  }
  valueViewerDraft.value = str;
}

const inspectedTimestampHint = computed(() => decodeUnixTimestampHint(inspectedRawValue.value));
const decodedBase64Result = computed(() => decodeBase64Safe(valueViewerDraft.value));
const decodedUrlResult = computed(() => decodeUrlSafe(valueViewerDraft.value));
const decodedJwtResult = computed(() => decodeJwtToken(valueViewerDraft.value));
const decodedHexResult = computed(() => decodeHexToUtf8(valueViewerDraft.value));
const decodedHexDumpText = computed(() => formatHexDump(valueViewerDraft.value));
const decodedImageUri = computed(() => detectImageDataUri(valueViewerDraft.value));

function formatValueViewerJson(pretty: boolean) {
  const text = valueViewerDraft.value.trim();
  if (!text) return;
  try {
    const parsed = JSON.parse(text);
    valueViewerDraft.value = pretty ? JSON.stringify(parsed, null, 2) : JSON.stringify(parsed);
  } catch {
    emit('notify', '当前值不是合法的 JSON 格式，无法格式化/压缩');
  }
}

function applyValueViewerEdit(setNull = false) {
  const res = currentResult.value;
  if (!res || !selectedColName.value) return;
  if (isTargetView.value) {
    notifyViewReadOnly(setNull ? '设为 NULL' : '修改数据');
    return;
  }
  if (res.readOnly) return;
  const draft = ensureDraft(res.id);
  if (selectedIsInserted.value) {
    runUndoableDraftMutation(`编辑新增行 [${selectedColName.value}]`, (d) => {
      const row = d.inserted[selectedRowOrigIdx.value];
      if (row) row[selectedColName.value] = setNull ? null : valueViewerDraft.value;
    });
    emit('notify', `已更新新增行单元格 [${selectedColName.value}]，确认后提交`);
    return;
  }

  const origRow = res.rows[selectedRowOrigIdx.value];
  const origVal = origRow?.[selectedColName.value];
  const nextVal = setNull ? null : coerceInputValue(valueViewerDraft.value, origVal);
  const tableName = effectiveTargetTable.value.trim();

  if (instantEditExecute.value && tableName && origRow) {
    const plan = generateSingleCellUpdatePlan({
      tableName,
      dbName: res.dbName,
      engineKey: res.engineKey,
      columns: res.columns,
      primaryKeys: res.primaryKeys,
      uniqueKeys: res.uniqueKeys,
      preferredKeyColumns: activeDraft.value?.preferredKeyColumns,
      originalRow: origRow,
      targetColumn: selectedColName.value,
      newValue: nextVal,
    });
    if (!plan) {
      emit('notify', '当前值未发生变化，无需执行 SQL');
      return;
    }
    const colName = selectedColName.value;
    const rowIdx = selectedRowOrigIdx.value;
    emit(
      'execute-grid-sql-direct',
      {
        resultTabId: res.id,
        profileId: res.profileId,
        profileName: res.profileName,
        profileEnv: res.profileEnv,
        dbName: res.dbName,
        tableName,
        plan: {
          statements: [plan.sql],
          usedPrimaryKey: plan.usedPrimaryKey,
          keyColumns: plan.keyColumns,
          warning: plan.warning,
        },
      },
      plan.sql,
      {
        inPlaceCell: { origIdx: rowIdx, col: colName, newVal: nextVal },
        onDone: (ok, err) => {
          if (ok) {
            if (draft.modified[rowIdx]) {
              delete draft.modified[rowIdx][colName];
              if (Object.keys(draft.modified[rowIdx]).length === 0) {
                delete draft.modified[rowIdx];
              }
            }
            syncValueViewerDraft();
            triggerSavedFlash(rowIdx, colName);
          } else if (err) {
            emit('notify', `SQL 执行失败: ${err}`);
          }
        },
      },
    );
    return;
  }

  runUndoableDraftMutation(
    setNull ? `置 NULL [${selectedColName.value}]` : `编辑单元格 [${selectedColName.value}]`,
    (d) => {
      if (!d.modified[selectedRowOrigIdx.value]) d.modified[selectedRowOrigIdx.value] = {};
      d.modified[selectedRowOrigIdx.value][selectedColName.value] = nextVal;
    },
  );
  emit('notify', `已更新单元格 [${selectedColName.value}]，可点击变更栏直接执行`);
}

watch(
  () => [props.activeResultTabId, currentResult.value?.serverWhere, currentResult.value?.serverOrderBy],
  ([newId], oldVal) => {
    const res = currentResult.value;
    serverWhereInput.value = res?.serverWhere ?? '';
    serverOrderByInput.value = res?.serverOrderBy ?? '';
    if (!oldVal || newId !== oldVal[0]) {
      editingCell.value = null;
      selectedIsInserted.value = false;
      selectedRowOrigIdx.value = 0;
      selectedRowIndices.value = [];
      lastClickedDisplayIdx.value = null;
      selectedColName.value = res?.columns[0] ?? '';
      recordFieldFilter.value = '';
      visualExplainMode.value = Boolean(
        res && isExplainResult(res.columns, res.sql) && res.rows.length > 0,
      );
      if (visualExplainMode.value) {
        transposeMode.value = false;
        chartMode.value = false;
        pivotMode.value = false;
      }
      syncValueViewerDraft();
    }
  },
  { immediate: true },
);

function setSingleSort(col: string | null, dir: 'asc' | 'desc' = 'asc') {
  if (!col) {
    sortSpecs.value = [];
    return;
  }
  sortSpecs.value = [{ col, dir }];
}

function appendOrToggleMultiSort(col: string) {
  const next = [...sortSpecs.value];
  const idx = next.findIndex((s) => s.col === col);
  if (idx < 0) {
    next.push({ col, dir: 'asc' });
  } else if (next[idx].dir === 'asc') {
    next[idx] = { col, dir: 'desc' };
  } else {
    next.splice(idx, 1);
  }
  sortSpecs.value = next;
  if (next.length > 0) {
    const desc = next.map((s, i) => `${i + 1}:${s.col}${s.dir === 'asc' ? '↑' : '↓'}`).join(' · ');
    emit('notify', `多列优先排序：${desc}`);
  } else {
    emit('notify', '已清除排序');
  }
}

function clearAllSorts() {
  sortSpecs.value = [];
}

function toggleSort(col: string, ev?: MouseEvent) {
  if (ev?.shiftKey) {
    appendOrToggleMultiSort(col);
    return;
  }
  if (sortSpecs.value.length === 1 && sortSpecs.value[0].col === col) {
    if (sortSpecs.value[0].dir === 'asc') {
      sortSpecs.value = [{ col, dir: 'desc' }];
    } else {
      sortSpecs.value = [];
    }
  } else {
    sortSpecs.value = [{ col, dir: 'asc' }];
  }
}

function applyServerOrderByColumn(col: string, dir: 'ASC' | 'DESC') {
  const res = currentResult.value;
  if (!res?.sourceTable) return;
  const qCol = quoteIdentifier(col, res.engineKey);
  serverOrderByInput.value = `${qCol} ${dir}`;
  sortSpecs.value = [];
  submitServerQuery(0);
  emit('notify', `已按服务端 ORDER BY ${serverOrderByInput.value} 重新查询`);
}

const formatCell = formatGridCell;

function isNumeric(val: unknown): boolean {
  return typeof val === 'number';
}

const CODE_EXPORT_OPTIONS: ReadonlyArray<{ kind: CodeExportKind; label: string }> = [
  { kind: 'typescript', label: 'TypeScript Interface + Fixture' },
  { kind: 'java', label: 'Java Record + List.of' },
  { kind: 'go', label: 'Go Struct + Slice' },
  { kind: 'python_pandas', label: 'Python Pandas DataFrame' },
  { kind: 'pytest', label: 'Pytest Fixture' },
  { kind: 'mybatis', label: 'MyBatis ResultMap XML' },
];

const {
  copyText,
  copyTextWithNotice,
  getCopyTargetSlice,
  doExportCsv,
  doExportXlsx,
  doExportJson,
  doCopyTsv,
  doCopyMarkdown,
  doCopyInsertSql,
  doCopyUpdateSql,
  columnStats,
  doCopyColumnLines: copyColumnLinesImpl,
  doCopyColumnInSql,
  doCopySelectedRowJson,
  copyContextCellPrettyJson: copyContextCellPrettyJsonImpl,
  copyContextCellWhere: copyContextCellWhereImpl,
  copyContextRowInsertSql: copyContextRowInsertSqlImpl,
  copySelectedRowsAsTsv,
  copySelectedRowsAsInsert,
  copyColumnNamesFormatted,
  copyGridSelection,
  headerTitle,
  headerComment,
  customExtractors,
  showCustomExtractorModal,
  activeExtractorId,
  extractorDraftName,
  extractorDraftDesc,
  extractorDraftTemplate,
  extractorDraftExt,
  extractorDraftIsBuiltIn,
  EXTRACTOR_TOKEN_CHIPS,
  selectCustomExtractor,
  openCustomExtractorModal,
  startNewCustomExtractor,
  duplicateCurrentExtractor,
  saveCurrentCustomExtractor,
  removeCurrentCustomExtractor,
  insertExtractorToken,
  extractorLivePreview,
  runAndCopyCustomExtractor,
  copyDraftCustomExtractorResult,
  exportDraftCustomExtractorFile,
} = useResultGridExports({
  currentResult,
  displayedRows,
  visibleColumns,
  orderedDisplayCols,
  selectionBounds,
  selectedRowIndices,
  selectedRowOrigIdx,
  selectedIsInserted,
  selectedColName,
  effectiveTargetTable,
  getInsertedRow: (idx) => activeDraft.value?.inserted[idx],
  minimized: computed(() => Boolean(props.minimized)),
  activeServiceTab: computed(() => props.activeServiceTab),
  showExportMenu,
  t,
  notify: (message, level) => emit('notify', message, level),
  renderTemplate: renderCustomExtractor,
});

function doCopyAsCode(kind: CodeExportKind) {
  const res = currentResult.value;
  if (!res) return;
  const target = getCopyTargetSlice();
  const tableName = effectiveTargetTable.value || res.sourceTable || res.title || 'query_result';
  const code = exportRowsAsCode(kind, tableName, target.cols, target.rows);
  const optLabel = CODE_EXPORT_OPTIONS.find((o) => o.kind === kind)?.label ?? kind;
  const scopeLabel = target.isSelection ? `选区 ${target.rows.length} 行` : `当前 ${target.rows.length} 行`;
  void copyTextWithNotice(code, `已复制${scopeLabel}为 ${optLabel}`);
}

function doCopyColumnLines() {
  copyColumnLinesImpl(cellCtxMenu.col || undefined);
}

function copyContextCellPrettyJson() {
  copyContextCellPrettyJsonImpl(getContextCellRaw());
}

const cellCtxMenu = reactive<{
  visible: boolean;
  x: number;
  y: number;
  origIdx: number;
  col: string;
}>({
  visible: false,
  x: 0,
  y: 0,
  origIdx: 0,
  col: '',
});

function openCellContextMenu(ev: MouseEvent, origIdx: number, col: string, dispRow?: number) {
  headerCtxMenu.visible = false;
  showColPicker.value = false;
  showExportMenu.value = false;
  showCondFormatPopover.value = false;
  showCellCodeSubmenu.value = false;
  const colIdx = colOrderIndexMap.value.get(col);
  const keepRange =
    hasMultiCellRange.value &&
    dispRow !== undefined &&
    colIdx !== undefined &&
    isCoordInsideBounds(selectionBounds.value, dispRow, colIdx);
  if (keepRange) {
    selectedIsInserted.value = false;
    selectedRowOrigIdx.value = origIdx;
    selectedColName.value = col;
    syncValueViewerDraft();
  } else {
    selectCell(false, origIdx, col, undefined, dispRow);
  }
  const maxX = Math.max(8, window.innerWidth - 265);
  const maxY = Math.max(8, window.innerHeight - 460);
  cellCtxMenu.x = Math.min(ev.clientX, maxX);
  cellCtxMenu.y = Math.min(ev.clientY, maxY);
  cellCtxMenu.origIdx = origIdx;
  cellCtxMenu.col = col;
  cellCtxMenu.visible = true;
}

function getContextCellRaw(): unknown {
  return currentResult.value?.rows[cellCtxMenu.origIdx]?.[cellCtxMenu.col];
}

function copyContextCellWhere() {
  copyContextCellWhereImpl(cellCtxMenu.col, getContextCellRaw());
}

function copyContextRowInsertSql() {
  copyContextRowInsertSqlImpl(cellCtxMenu.origIdx);
}

function scrollCellIntoView(dispRow: number) {
  const el = gridScrollRef.value;
  if (!el) return;
  const headerOffset = 34;
  const rowTop = dispRow * VIRTUAL_ROW_HEIGHT;
  const rowBottom = rowTop + VIRTUAL_ROW_HEIGHT;
  if (rowTop < el.scrollTop) {
    el.scrollTop = rowTop;
  } else if (rowBottom + headerOffset > el.scrollTop + el.clientHeight) {
    el.scrollTop = Math.max(0, rowBottom + headerOffset - el.clientHeight);
  }
}

function moveGridCursor(nextRow: number, nextCol: number, extendSelection: boolean) {
  const rows = displayedRows.value;
  const cols = orderedDisplayCols.value;
  if (rows.length === 0 || cols.length === 0) return;

  const r = Math.max(0, Math.min(nextRow, rows.length - 1));
  const c = Math.max(0, Math.min(nextCol, cols.length - 1));
  const rowItem = rows[r];
  const colName = cols[c];
  if (!rowItem || !colName) return;

  selectedIsInserted.value = false;
  selectedRowOrigIdx.value = rowItem.origIdx;
  selectedColName.value = colName;
  syncValueViewerDraft();

  if (extendSelection && rangeAnchor.value) {
    rangeEnd.value = { dispRow: r, colIdx: c };
  } else {
    rangeAnchor.value = { dispRow: r, colIdx: c };
    rangeEnd.value = { dispRow: r, colIdx: c };
  }
  scrollCellIntoView(r);
}

function handleGridKeydown(ev: KeyboardEvent) {
  if (editingCell.value) return;
  const tgt = ev.target;
  if (
    tgt instanceof HTMLInputElement ||
    tgt instanceof HTMLTextAreaElement ||
    tgt instanceof HTMLSelectElement
  ) {
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'z' || ev.key === 'Z')) {
    ev.preventDefault();
    if (ev.shiftKey) performGridRedo();
    else performGridUndo();
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'y' || ev.key === 'Y')) {
    ev.preventDefault();
    performGridRedo();
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'c' || ev.key === 'C')) {
    // Respect a native text selection (e.g. inside a cell value) if the user made one.
    const nativeSel = window.getSelection()?.toString() ?? '';
    if (nativeSel.trim()) return;
    if (copyGridSelection(ev.shiftKey)) {
      ev.preventDefault();
    }
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'a' || ev.key === 'A')) {
    const rows = displayedRows.value;
    const cols = orderedDisplayCols.value;
    if (rows.length > 0 && cols.length > 0) {
      ev.preventDefault();
      rangeAnchor.value = { dispRow: 0, colIdx: 0 };
      rangeEnd.value = { dispRow: rows.length - 1, colIdx: cols.length - 1 };
      selectedIsInserted.value = false;
      selectedRowOrigIdx.value = rows[0].origIdx;
      selectedColName.value = cols[0];
      syncValueViewerDraft();
    }
    return;
  }

  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && ev.key === 'ArrowDown') {
    if (currentResult.value) {
      ev.preventDefault();
      openMasterDetailPanel();
    }
    return;
  }

  // Arrow keys, Shift+Arrows (range extend), Tab/Shift+Tab, Home/End cell navigation
  if (
    !ev.ctrlKey &&
    !ev.metaKey &&
    !ev.altKey &&
    (ev.key === 'ArrowUp' ||
      ev.key === 'ArrowDown' ||
      ev.key === 'ArrowLeft' ||
      ev.key === 'ArrowRight' ||
      ev.key === 'Tab' ||
      ev.key === 'Home' ||
      ev.key === 'End')
  ) {
    const rows = displayedRows.value;
    const cols = orderedDisplayCols.value;
    if (rows.length === 0 || cols.length === 0) return;
    ev.preventDefault();

    let curRow = rangeEnd.value?.dispRow ?? -1;
    let curCol = rangeEnd.value?.colIdx ?? -1;
    if (curRow < 0 || curCol < 0) {
      const foundRow = rows.findIndex((r) => r.origIdx === selectedRowOrigIdx.value);
      curRow = foundRow >= 0 ? foundRow : 0;
      curCol = colOrderIndexMap.value.get(selectedColName.value) ?? 0;
    }

    if (ev.key === 'ArrowUp') {
      moveGridCursor(curRow - 1, curCol, ev.shiftKey);
    } else if (ev.key === 'ArrowDown') {
      moveGridCursor(curRow + 1, curCol, ev.shiftKey);
    } else if (ev.key === 'ArrowLeft') {
      moveGridCursor(curRow, curCol - 1, ev.shiftKey);
    } else if (ev.key === 'ArrowRight') {
      moveGridCursor(curRow, curCol + 1, ev.shiftKey);
    } else if (ev.key === 'Home') {
      moveGridCursor(curRow, 0, ev.shiftKey);
    } else if (ev.key === 'End') {
      moveGridCursor(curRow, cols.length - 1, ev.shiftKey);
    } else if (ev.key === 'Tab') {
      if (ev.shiftKey) {
        if (curCol > 0) moveGridCursor(curRow, curCol - 1, false);
        else if (curRow > 0) moveGridCursor(curRow - 1, cols.length - 1, false);
      } else {
        if (curCol < cols.length - 1) moveGridCursor(curRow, curCol + 1, false);
        else if (curRow < rows.length - 1) moveGridCursor(curRow + 1, 0, false);
      }
    }
    return;
  }

  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && ev.key === 'F12') {
    if (currentResult.value && currentResult.value.columns.length > 0) {
      ev.preventDefault();
      openColJumpModal();
    }
    return;
  }

  if (!ev.ctrlKey && !ev.metaKey && !ev.altKey && ev.key === 'F4') {
    if (currentResult.value) {
      ev.preventDefault();
      openRelatedNavMenu('keyboard');
    }
    return;
  }

  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'd' || ev.key === 'D')) {
    if (hasMultiCellRange.value && selectionBounds.value && selectionBounds.value.r2 > selectionBounds.value.r1) {
      ev.preventDefault();
      applyFillDown();
    } else if (currentResult.value && !currentResult.value.readOnly && !isTargetView.value) {
      ev.preventDefault();
      cloneCurrentRowForInsert();
    }
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'r' || ev.key === 'R')) {
    if (hasMultiCellRange.value && selectionBounds.value && selectionBounds.value.c2 > selectionBounds.value.c1) {
      ev.preventDefault();
      applyFillRight();
    }
    return;
  }
  if ((ev.key === 'Delete' || ev.key === 'Backspace') && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
    if (!currentResult.value || !selectionBounds.value) return;
    if (isTargetView.value) {
      ev.preventDefault();
      notifyViewReadOnly('设为 NULL');
      return;
    }
    if (currentResult.value.readOnly) return;
    ev.preventDefault();
    setSelectedRangeNull();
    return;
  }
  if (ev.key === 'Escape') {
    if (headerCtxMenu.visible || cellCtxMenu.visible) {
      headerCtxMenu.visible = false;
      cellCtxMenu.visible = false;
      ev.preventDefault();
      return;
    }
    if (hasMultiCellRange.value || selectedHeaderCols.value.length > 0) {
      clearRangeSelection();
      ev.preventDefault();
      return;
    }
  }

  if (ev.key === 'F2' || (ev.key === 'Enter' && !ev.ctrlKey && !ev.metaKey && !ev.altKey)) {
    if (!currentResult.value || !selectedColName.value) return;
    if (isTargetView.value) {
      ev.preventDefault();
      notifyViewReadOnly('修改单元格数据');
      return;
    }
    if (currentResult.value.readOnly) return;
    ev.preventDefault();
    void startEditCell(selectedIsInserted.value, selectedRowOrigIdx.value, selectedColName.value);
  }
}

function setContextCellNull() {
  const res = currentResult.value;
  if (!res || !cellCtxMenu.col) return;
  if (isTargetView.value) {
    notifyViewReadOnly('设为 NULL');
    return;
  }
  if (res.readOnly) return;
  const origIdx = cellCtxMenu.origIdx;
  const col = cellCtxMenu.col;
  const origRow = res.rows[origIdx];
  const tableName = effectiveTargetTable.value.trim();

  if (instantEditExecute.value && tableName && origRow) {
    const plan = generateSingleCellUpdatePlan({
      tableName,
      dbName: res.dbName,
      engineKey: res.engineKey,
      columns: res.columns,
      primaryKeys: res.primaryKeys,
      uniqueKeys: res.uniqueKeys,
      preferredKeyColumns: activeDraft.value?.preferredKeyColumns,
      originalRow: origRow,
      targetColumn: col,
      newValue: null,
    });
    if (!plan) {
      emit('notify', `单元格 [${col}] 已经是 NULL`);
      return;
    }
    emit(
      'execute-grid-sql-direct',
      {
        resultTabId: res.id,
        profileId: res.profileId,
        profileName: res.profileName,
        profileEnv: res.profileEnv,
        dbName: res.dbName,
        tableName,
        plan: {
          statements: [plan.sql],
          usedPrimaryKey: plan.usedPrimaryKey,
          keyColumns: plan.keyColumns,
          warning: plan.warning,
        },
      },
      plan.sql,
      {
        inPlaceCell: { origIdx, col, newVal: null },
        onDone: (ok, err) => {
          if (ok) {
            triggerSavedFlash(origIdx, col);
            syncValueViewerDraft();
          } else if (err) {
            emit('notify', `置 NULL 执行失败: ${err}`);
          }
        },
      },
    );
    return;
  }

  runUndoableDraftMutation(`置 NULL [${col}]`, (draft) => {
    if (!draft.modified[origIdx]) draft.modified[origIdx] = {};
    draft.modified[origIdx][col] = null;
  });
  emit('notify', `已将 [${col}] 标记为 NULL，可点击变更栏直接执行`);
}

// ==================== Auxiliary Service Tabs Bridge (Output / DDL / History / AST) ====================
const auxTabsRef = ref<InstanceType<typeof GridServiceAuxTabs> | null>(null);
const errorLogCount = ref(0);

function setErrorLogCount(count: number) {
  errorLogCount.value = count;
}

watch(
  [() => props.consoleLogs.length, () => props.activeServiceTab, () => props.minimized],
  async () => {
    if (!props.minimized && props.activeServiceTab === 'output') {
      await nextTick();
      auxTabsRef.value?.scrollConsoleToBottom();
    }
  },
);

const astWarnings = computed(
  () => props.astAnalysis?.statements.flatMap((s) => s.warnings) ?? [],
);

// ==================== 2D Virtualized Grid Layout State ====================
const gridScrollRef = ref<HTMLDivElement | null>(null);
const scrollTop = ref(0);
const scrollLeft = ref(0);
const viewportHeight = ref(360);
const viewportWidth = ref(1100);

const VIRTUAL_ROW_HEIGHT = 30;
const COL_VIRTUAL_THRESHOLD = 40;

let scrollRafId: number | null = null;
let resizeObserver: ResizeObserver | null = null;

function syncViewportDimensions() {
  const el = gridScrollRef.value;
  if (!el) return;
  viewportHeight.value = Math.max(160, el.clientHeight);
  viewportWidth.value = Math.max(320, el.clientWidth);
}

function onGridScroll() {
  if (scrollRafId !== null) return;
  scrollRafId = window.requestAnimationFrame(() => {
    scrollRafId = null;
    const el = gridScrollRef.value;
    if (!el) return;
    scrollTop.value = el.scrollTop;
    scrollLeft.value = el.scrollLeft;
  });
}

function handleWindowKeydown(ev: KeyboardEvent) {
  if (relatedNavMenu.visible) {
    const items = relatedNavFlatItems.value;
    if (ev.key === 'Escape') {
      ev.preventDefault();
      relatedNavMenu.visible = false;
      return;
    }
    if (ev.key === 'ArrowDown' && items.length > 0) {
      ev.preventDefault();
      relatedNavMenu.activeIdx = (relatedNavMenu.activeIdx + 1) % items.length;
      return;
    }
    if (ev.key === 'ArrowUp' && items.length > 0) {
      ev.preventDefault();
      relatedNavMenu.activeIdx = (relatedNavMenu.activeIdx - 1 + items.length) % items.length;
      return;
    }
    if (ev.key === 'Enter' && items.length > 0) {
      ev.preventDefault();
      const chosen = items[relatedNavMenu.activeIdx];
      if (chosen) executeRelatedNavTarget(chosen, false);
      return;
    }
  }
  if (ev.key === 'Escape') {
    if (showColJumpModal.value) {
      closeColJumpModal();
      return;
    }
    if (relatedNavMenu.visible) {
      relatedNavMenu.visible = false;
      return;
    }
    if (showCustomExtractorModal.value) {
      showCustomExtractorModal.value = false;
      return;
    }
    if (showPasteInsertModal.value) {
      showPasteInsertModal.value = false;
      return;
    }
    if (headerCtxMenu.visible) headerCtxMenu.visible = false;
    if (cellCtxMenu.visible) cellCtxMenu.visible = false;
    if (whereSuggestOpen.value) whereSuggestOpen.value = false;
    if (orderSuggestOpen.value) orderSuggestOpen.value = false;
    if (showFilterHistoryMenu.value) showFilterHistoryMenu.value = false;
    return;
  }
  if (ev.defaultPrevented) return;
  if (props.minimized || props.activeServiceTab !== 'result') return;
  if (
    editingCell.value ||
    batchColModal.visible ||
    showResultCompare.value ||
    showColJumpModal.value ||
    showCustomExtractorModal.value ||
    showPasteInsertModal.value
  ) {
    return;
  }
  const tgt = ev.target as HTMLElement | null;
  if (!tgt || !panelRootRef.value?.contains(tgt)) return;
  if (
    tgt instanceof HTMLInputElement ||
    tgt instanceof HTMLTextAreaElement ||
    tgt instanceof HTMLSelectElement ||
    tgt.isContentEditable
  ) {
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && ev.key === 'F12') {
    if (currentResult.value && currentResult.value.columns.length > 0) {
      ev.preventDefault();
      openColJumpModal();
    }
    return;
  }
  if (!ev.ctrlKey && !ev.metaKey && !ev.altKey && ev.key === 'F4') {
    if (currentResult.value) {
      ev.preventDefault();
      openRelatedNavMenu('keyboard');
    }
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'z' || ev.key === 'Z')) {
    ev.preventDefault();
    if (ev.shiftKey) performGridRedo();
    else performGridUndo();
  } else if ((ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === 'y' || ev.key === 'Y')) {
    ev.preventDefault();
    performGridRedo();
  }
}

onMounted(() => {
  syncViewportDimensions();
  window.addEventListener('mouseup', finishGlobalGridDrags);
  window.addEventListener('keydown', handleWindowKeydown);
  window.addEventListener(VIRTUAL_FK_DICT_UPDATED_EVENT, reloadVirtualFkAndDicts);
  window.addEventListener('storage', reloadVirtualFkAndDicts);
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      syncViewportDimensions();
    });
    if (gridScrollRef.value) {
      resizeObserver.observe(gridScrollRef.value);
    }
  }
});

watch(gridScrollRef, (el, prev) => {
  if (prev && resizeObserver) resizeObserver.unobserve(prev);
  if (el) {
    if (resizeObserver) resizeObserver.observe(el);
    syncViewportDimensions();
  }
});

onBeforeUnmount(() => {
  if (filterDebounceTimer !== null) {
    window.clearTimeout(filterDebounceTimer);
    filterDebounceTimer = null;
  }
  if (scrollRafId !== null) {
    window.cancelAnimationFrame(scrollRafId);
    scrollRafId = null;
  }
  if (watchTimerHandle !== null) {
    window.clearInterval(watchTimerHandle);
    watchTimerHandle = null;
  }
  if (savedFlashTimer !== null) {
    window.clearTimeout(savedFlashTimer);
    savedFlashTimer = null;
  }
  window.removeEventListener('mouseup', finishGlobalGridDrags);
  window.removeEventListener('keydown', handleWindowKeydown);
  window.removeEventListener(VIRTUAL_FK_DICT_UPDATED_EVENT, reloadVirtualFkAndDicts);
  window.removeEventListener('storage', reloadVirtualFkAndDicts);
  reorderMouseMoveCleanup?.();
  activeColResizeCleanup?.();
  resizeObserver?.disconnect();
  resizeObserver = null;
});

watch(
  () => props.activeResultTabId,
  () => {
    if (filterDebounceTimer !== null) {
      window.clearTimeout(filterDebounceTimer);
      filterDebounceTimer = null;
    }
    debouncedFilterText.value = filterText.value;
  },
);

watch(
  () => [props.activeResultTabId, debouncedFilterText.value],
  () => {
    scrollTop.value = 0;
    scrollLeft.value = 0;
    if (gridScrollRef.value) {
      gridScrollRef.value.scrollTop = 0;
      gridScrollRef.value.scrollLeft = 0;
    }
  },
);

const currentColWidthOverrides = computed(() => {
  const res = currentResult.value;
  if (!res) return undefined;
  const prefix = `${res.id}:`;
  const out: Record<string, number> = {};
  let hasAny = false;
  for (const [k, v] of Object.entries(colWidths)) {
    if (k.startsWith(prefix)) {
      out[k.slice(prefix.length)] = v;
      hasAny = true;
    }
  }
  return hasAny ? out : undefined;
});

const pinnedWidthsPx = computed(() =>
  computeGridColumnWidths(
    currentPinnedCols.value,
    currentResult.value?.rows ?? [],
    currentColWidthOverrides.value,
  ),
);

const pinnedColItems = computed(() => {
  let left = 44;
  return currentPinnedCols.value.map((col, idx) => {
    const width = pinnedWidthsPx.value[idx] ?? 130;
    const item = { col, width, left };
    left += width;
    return item;
  });
});

const pinnedTotalWidth = computed(() =>
  pinnedColItems.value.reduce((sum, it) => sum + it.width, 0),
);

const pinnedRightWidthsPx = computed(() =>
  computeGridColumnWidths(
    currentPinnedRightCols.value,
    currentResult.value?.rows ?? [],
    currentColWidthOverrides.value,
  ),
);

const pinnedRightColItems = computed(() => {
  const cols = currentPinnedRightCols.value;
  const widths = pinnedRightWidthsPx.value;
  const items: Array<{ col: string; width: number; right: number }> = new Array(cols.length);
  let rightOffset = 0;
  for (let i = cols.length - 1; i >= 0; i -= 1) {
    const width = widths[i] ?? 130;
    items[i] = { col: cols[i], width, right: rightOffset };
    rightOffset += width;
  }
  return items;
});

const pinnedRightTotalWidth = computed(() =>
  pinnedRightColItems.value.reduce((sum, it) => sum + it.width, 0),
);

const scrollableColWidthsPx = computed(() =>
  computeGridColumnWidths(
    scrollableColumns.value,
    currentResult.value?.rows ?? [],
    currentColWidthOverrides.value,
  ),
);

// ==================== @tanstack/vue-table + @tanstack/vue-virtual Integration ====================
const tanstackSorting = ref<SortingState>([]);
const tanstackColumnVisibility = ref<VisibilityState>({});
let isLoadingPersistedLayout = false;

function gridLayoutStorageKey(res: ResultTabItem | null): string | null {
  if (!res) return null;
  const target = res.sourceTable || res.title || 'query';
  return `pacer.gridLayout:${res.profileId}:${target}`;
}

function loadPersistedGridLayout(res: ResultTabItem | null) {
  const key = gridLayoutStorageKey(res);
  isLoadingPersistedLayout = true;
  try {
    tanstackColumnOrder.value = [];
    if (!key || !res) return;
    const raw = localStorage.getItem(key);
    if (!raw) return;
    const saved = JSON.parse(raw) as {
      widths?: Record<string, number>;
      hidden?: string[];
      order?: string[];
    };
    if (saved.widths) {
      for (const [col, w] of Object.entries(saved.widths)) {
        if (typeof w === 'number' && w >= 48 && w <= 960) {
          colWidths[`${res.id}:${col}`] = w;
        }
      }
    }
    if (Array.isArray(saved.hidden) && saved.hidden.length > 0) {
      hiddenColsByTab[res.id] = saved.hidden.filter((c) => res.columns.includes(c));
    }
    if (Array.isArray(saved.order) && saved.order.length > 0) {
      tanstackColumnOrder.value = saved.order.filter((c) => res.columns.includes(c));
    }
  } catch {
    // ignore malformed persisted layout
  } finally {
    isLoadingPersistedLayout = false;
  }
}

function persistGridLayout(res: ResultTabItem | null) {
  if (isLoadingPersistedLayout) return;
  const key = gridLayoutStorageKey(res);
  if (!key || !res) return;
  try {
    const widths: Record<string, number> = {};
    const prefix = `${res.id}:`;
    for (const [k, v] of Object.entries(colWidths)) {
      if (k.startsWith(prefix)) widths[k.slice(prefix.length)] = v;
    }
    localStorage.setItem(
      key,
      JSON.stringify({
        widths,
        hidden: hiddenColsByTab[res.id] ?? [],
        order: tanstackColumnOrder.value,
      }),
    );
  } catch {
    // ignore storage quota error
  }
}

watch(
  () => [currentResult.value?.id, currentResult.value?.sourceTable],
  () => {
    loadPersistedGridLayout(currentResult.value);
  },
  { immediate: true },
);

watch(
  () => [currentColWidthOverrides.value, hiddenColsByTab[currentResult.value?.id ?? ''], tanstackColumnOrder.value],
  () => {
    persistGridLayout(currentResult.value);
  },
  { deep: true },
);

const tanstackColumnDefs = computed<ColumnDef<Record<string, unknown>>[]>(() =>
  (currentResult.value?.columns ?? []).map((col) => ({
    id: col,
    accessorFn: (row) => row[col],
    header: col,
  })),
);

const tanstackTable = useVueTable({
  get data() {
    return currentResult.value?.rows ?? [];
  },
  get columns() {
    return tanstackColumnDefs.value;
  },
  state: {
    get sorting() {
      return tanstackSorting.value;
    },
    get columnVisibility() {
      return tanstackColumnVisibility.value;
    },
    get columnOrder() {
      return tanstackColumnOrder.value;
    },
  },
  onSortingChange: (updater) => {
    tanstackSorting.value =
      typeof updater === 'function' ? updater(tanstackSorting.value) : updater;
  },
  onColumnVisibilityChange: (updater) => {
    tanstackColumnVisibility.value =
      typeof updater === 'function' ? updater(tanstackColumnVisibility.value) : updater;
  },
  onColumnOrderChange: (updater) => {
    tanstackColumnOrder.value =
      typeof updater === 'function' ? updater(tanstackColumnOrder.value) : updater;
  },
  getCoreRowModel: getCoreRowModel(),
  getSortedRowModel: getSortedRowModel(),
});

const tanstackRowVirtualizer = useVirtualizer(
  computed(() => ({
    count: displayedRows.value.length,
    getScrollElement: () => gridScrollRef.value,
    estimateSize: () => VIRTUAL_ROW_HEIGHT,
    overscan: 8,
  })),
);

const rowWindow = computed(() => {
  const vItems = tanstackRowVirtualizer.value.getVirtualItems();
  if (vItems.length > 0 && displayedRows.value.length > 0) {
    const start = vItems[0].index;
    const end = Math.min(displayedRows.value.length, vItems[vItems.length - 1].index + 1);
    const totalSize = tanstackRowVirtualizer.value.getTotalSize();
    const beforeSize = vItems[0].start;
    const afterSize = Math.max(0, totalSize - vItems[vItems.length - 1].end);
    return { start, end, beforeSize, afterSize, totalSize };
  }
  return computeFixedVirtualRange(
    scrollTop.value,
    viewportHeight.value,
    VIRTUAL_ROW_HEIGHT,
    displayedRows.value.length,
    8,
  );
});

const renderedRows = computed(() =>
  displayedRows.value.slice(rowWindow.value.start, rowWindow.value.end),
);

const isWideColumnVirtualActive = computed(
  () => scrollableColumns.value.length >= COL_VIRTUAL_THRESHOLD,
);

const colWindow = computed(() => {
  const widths = scrollableColWidthsPx.value;
  if (scrollableColumns.value.length < COL_VIRTUAL_THRESHOLD) {
    const totalSize = widths.reduce((sum, w) => sum + w, 0);
    return { start: 0, end: widths.length, beforeSize: 0, afterSize: 0, totalSize };
  }
  const availWidth = Math.max(
    320,
    viewportWidth.value - 44 - pinnedTotalWidth.value - pinnedRightTotalWidth.value,
  );
  const win = computeHorizontalColumnWindow(widths, scrollLeft.value, availWidth, 260);
  return {
    start: win.start,
    end: win.end,
    beforeSize: win.leftSpacerPx,
    afterSize: win.rightSpacerPx,
    totalSize: win.totalWidthPx,
  };
});

// ==================== Optimistic-Lock Edit Store Bridge ====================
const canUseOptimisticCommit = computed(() => {
  const res = currentResult.value;
  if (!res || res.readOnly || isTargetView.value) return false;
  if (!res.sourceTable) return false;
  return res.primaryKeys.length > 0 && res.primaryKeys.every((pk) => res.columns.includes(pk));
});

watch(
  () => [currentResult.value?.id, activeDraft.value?.modified],
  () => {
    const res = currentResult.value;
    const draft = activeDraft.value;
    if (!res || !draft || !canUseOptimisticCommit.value) return;
    gridEditStore.revertAll(res.id);
    for (const [rowIdxStr, colMap] of Object.entries(draft.modified)) {
      const rowIdx = Number(rowIdxStr);
      const origRow = res.rows[rowIdx];
      if (!origRow) continue;
      const pkVals = res.primaryKeys.map((pk) => origRow[pk]);
      for (const [col, nextVal] of Object.entries(colMap)) {
        gridEditStore.stageCellEdit(
          res.id,
          rowIdx,
          res.primaryKeys,
          pkVals,
          col,
          origRow[col],
          nextVal,
        );
      }
    }
  },
  { deep: true },
);

const optimisticEditStats = computed(() => {
  const id = currentResult.value?.id;
  return id
    ? gridEditStore.getDirtyStats(id)
    : { dirtyRows: 0, dirtyCells: 0, conflictCount: 0, committing: false, lastMessage: '' };
});

const optimisticConflicts = computed(() => {
  const id = currentResult.value?.id;
  if (!id || !gridEditStore.buckets[id]) return [];
  return [...gridEditStore.buckets[id].conflicts.values()];
});

const optimisticSqlPreviewLines = computed(() => {
  const res = currentResult.value;
  if (!res || !res.sourceTable) return [];
  return gridEditStore.buildOptimisticSqlPreview(res.id, res.sourceTable, res.dbName, res.engineKey);
});

const selectedColumnType = computed(() => {
  const res = currentResult.value;
  if (!res || !selectedColName.value) return null;
  return res.columnMeta?.find((c) => c.name === selectedColName.value)?.dataType ?? null;
});

const selectedColumnComment = computed(() => {
  const res = currentResult.value;
  if (!res || !selectedColName.value) return null;
  return res.columnMeta?.find((c) => c.name === selectedColName.value)?.comment ?? null;
});

const selectedColumnEnumLabel = computed(() => {
  if (!selectedColName.value) return null;
  return getEnumLabelAlways(selectedColName.value, inspectedRawValue.value);
});

const selectedRowObject = computed<Record<string, unknown> | null>(() => {
  const res = currentResult.value;
  if (!res) return null;
  return res.rows[selectedRowOrigIdx.value] ?? null;
});

async function handleOptimisticCommit() {
  const res = currentResult.value;
  if (!res || !res.sourceTable || !canUseOptimisticCommit.value) return;
  try {
    const outcome = await gridEditStore.commitEdits(
      res.id,
      res.profileId,
      res.dbName || null,
      res.sourceTable,
    );
    if (outcome.committed) {
      clearDraft(res.id);
      emit('notify', outcome.message, 'info');
      emit('rerun-result', res, true);
    } else {
      emit('notify', outcome.message, 'error');
    }
  } catch (err) {
    emit('notify', `事务提交失败: ${String(err)}`, 'error');
  }
}

function handleOptimisticRevertAll() {
  const res = currentResult.value;
  if (!res) return;
  gridEditStore.revertAll(res.id);
  clearDraft(res.id);
  emit('notify', '已撤销全部暂存修改');
}

function handleOptimisticCopySql() {
  const sql = optimisticSqlPreviewLines.value.join('\n');
  if (!sql) return;
  void copyText(sql);
}

// Keep tanstackTable referenced for column model telemetry
const tanstackTotalColumnCount = computed(() => tanstackTable.getAllLeafColumns().length);

const renderedColumns = computed(() => {
  const start = colWindow.value.start;
  const cols = scrollableColumns.value.slice(start, colWindow.value.end);
  const widths = scrollableColWidthsPx.value;
  return cols.map((col, idx) => ({
    col,
    width: widths[start + idx] ?? 130,
  }));
});

const renderedColSpan = computed(
  () =>
    1 +
    pinnedColItems.value.length +
    (colWindow.value.beforeSize > 0 ? 1 : 0) +
    renderedColumns.value.length +
    (colWindow.value.afterSize > 0 ? 1 : 0) +
    pinnedRightColItems.value.length,
);

// ==================== Special Views (EXPLAIN / Chart / Pivot) & Heatmap Data Bars ====================
const activeSpecialViewMode = computed<'explain' | 'chart' | 'pivot' | null>(() => {
  if (visualExplainMode.value && isCurrentExplain.value && (currentResult.value?.rows.length ?? 0) > 0) {
    return 'explain';
  }
  if (chartMode.value) return 'chart';
  if (pivotMode.value) return 'pivot';
  return null;
});

const displayedRowObjectsForSpecialView = computed<Record<string, unknown>[]>(() => {
  if (!activeSpecialViewMode.value || activeSpecialViewMode.value === 'explain') return [];
  return displayedRows.value.map((r) => r.row);
});

function closeSpecialView() {
  visualExplainMode.value = false;
  chartMode.value = false;
  pivotMode.value = false;
}

function toggleChartMode() {
  visualExplainMode.value = false;
  chartMode.value = !chartMode.value;
  if (chartMode.value) {
    transposeMode.value = false;
    pivotMode.value = false;
  }
}

function toggleTransposeMode() {
  transposeMode.value = !transposeMode.value;
  if (transposeMode.value) {
    chartMode.value = false;
    pivotMode.value = false;
    visualExplainMode.value = false;
  }
}

function toggleVisualExplainMode() {
  visualExplainMode.value = !visualExplainMode.value;
  if (visualExplainMode.value) {
    chartMode.value = false;
    pivotMode.value = false;
    transposeMode.value = false;
  }
}

function toggleCondFormatPopover() {
  showColPicker.value = false;
  showExportMenu.value = false;
  showCondFormatPopover.value = !showCondFormatPopover.value;
}

function setOverrideTable(val: string) {
  if (activeDraft.value) {
    activeDraft.value.overrideTable = val;
  }
}

const numericColBoundsMap = computed(() => {
  if (!showDataBars.value || !currentResult.value) return {};
  return computeNumericColumnBounds(
    visibleColumns.value,
    displayedRows.value.map((r) => r.row),
  );
});

function getCellDataBar(col: string, val: unknown): DataBarMetric | null {
  if (!showDataBars.value) return null;
  return computeDataBarMetric(val, numericColBoundsMap.value[col]);
}

function togglePivotMode() {
  pivotMode.value = !pivotMode.value;
  if (pivotMode.value) {
    chartMode.value = false;
    transposeMode.value = false;
    visualExplainMode.value = false;
  }
}

function openResultCompareModal() {
  if (props.resultTabs.length < 2) {
    emit('notify', '请先点击结果页标签左侧的「固」固定当前结果页，再执行另一条查询后进行对比', 'warn');
    return;
  }
  showResultCompare.value = true;
}

// ==================== DataGrip Pro #1: WHERE & ORDER BY Smart Autocomplete + History ====================
const whereInputRef = ref<HTMLInputElement | null>(null);
const orderByInputRef = ref<HTMLInputElement | null>(null);
const whereSuggestOpen = ref(false);
const whereSuggestions = ref<ClauseSuggestionItem[]>([]);
const whereSuggestIdx = ref(0);
const orderSuggestOpen = ref(false);
const orderSuggestions = ref<ClauseSuggestionItem[]>([]);
const orderSuggestIdx = ref(0);
const showFilterHistoryMenu = ref(false);
const tableFilterHistory = ref<WhereHistoryEntry[]>([]);

const currentFilterHistoryKey = computed(() => {
  const res = currentResult.value;
  if (!res || !res.sourceTable) return '';
  return `${res.profileId}:${res.dbName || 'default'}:${res.sourceTable}`;
});

watch(
  currentFilterHistoryKey,
  (key) => {
    tableFilterHistory.value = key ? loadTableFilterHistory(key) : [];
    whereSuggestOpen.value = false;
    orderSuggestOpen.value = false;
    showFilterHistoryMenu.value = false;
  },
  { immediate: true },
);

function refreshWhereSuggestions(forceOpen = true) {
  const res = currentResult.value;
  if (!res) return;
  const cursor = whereInputRef.value?.selectionStart ?? serverWhereInput.value.length;
  const list = getWhereSuggestions(serverWhereInput.value, cursor, res.columns, {
    columnMeta: res.columnMeta,
    enumDictMap: columnEnumDictMap.value,
    maxItems: 18,
  });
  whereSuggestions.value = list;
  whereSuggestIdx.value = 0;
  whereSuggestOpen.value = forceOpen && list.length > 0;
}

function refreshOrderBySuggestions(forceOpen = true) {
  const res = currentResult.value;
  if (!res) return;
  const cursor = orderByInputRef.value?.selectionStart ?? serverOrderByInput.value.length;
  const list = getOrderBySuggestions(serverOrderByInput.value, cursor, res.columns, {
    columnMeta: res.columnMeta,
    maxItems: 16,
  });
  orderSuggestions.value = list;
  orderSuggestIdx.value = 0;
  orderSuggestOpen.value = forceOpen && list.length > 0;
}

async function acceptWhereSuggestion(item: ClauseSuggestionItem) {
  const applied = applyClauseSuggestion(serverWhereInput.value, item);
  serverWhereInput.value = applied.text;
  whereSuggestOpen.value = false;
  await nextTick();
  const el = whereInputRef.value;
  if (el) {
    el.focus();
    el.setSelectionRange(applied.cursorPos, applied.cursorPos);
  }
}

async function acceptOrderBySuggestion(item: ClauseSuggestionItem) {
  const applied = applyClauseSuggestion(serverOrderByInput.value, item);
  serverOrderByInput.value = applied.text;
  orderSuggestOpen.value = false;
  await nextTick();
  const el = orderByInputRef.value;
  if (el) {
    el.focus();
    el.setSelectionRange(applied.cursorPos, applied.cursorPos);
  }
}

function onWhereKeydown(ev: KeyboardEvent) {
  if (ev.isComposing) return;
  if ((ev.ctrlKey || ev.metaKey) && ev.key === 'Enter') {
    ev.preventDefault();
    submitServerQuery(0);
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && ev.code === 'Space') {
    ev.preventDefault();
    refreshWhereSuggestions(true);
    return;
  }
  if (whereSuggestOpen.value && whereSuggestions.value.length > 0) {
    if (ev.key === 'ArrowDown') {
      ev.preventDefault();
      whereSuggestIdx.value = (whereSuggestIdx.value + 1) % whereSuggestions.value.length;
      return;
    }
    if (ev.key === 'ArrowUp') {
      ev.preventDefault();
      whereSuggestIdx.value =
        (whereSuggestIdx.value - 1 + whereSuggestions.value.length) % whereSuggestions.value.length;
      return;
    }
    if (ev.key === 'Tab' || ev.key === 'Enter') {
      ev.preventDefault();
      const chosen = whereSuggestions.value[whereSuggestIdx.value];
      if (chosen) void acceptWhereSuggestion(chosen);
      return;
    }
    if (ev.key === 'Escape') {
      ev.preventDefault();
      whereSuggestOpen.value = false;
      return;
    }
  }
  if (ev.key === 'Enter') {
    ev.preventDefault();
    submitServerQuery(0);
  }
}

function onOrderByKeydown(ev: KeyboardEvent) {
  if (ev.isComposing) return;
  if ((ev.ctrlKey || ev.metaKey) && ev.key === 'Enter') {
    ev.preventDefault();
    submitServerQuery(0);
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && ev.code === 'Space') {
    ev.preventDefault();
    refreshOrderBySuggestions(true);
    return;
  }
  if (orderSuggestOpen.value && orderSuggestions.value.length > 0) {
    if (ev.key === 'ArrowDown') {
      ev.preventDefault();
      orderSuggestIdx.value = (orderSuggestIdx.value + 1) % orderSuggestions.value.length;
      return;
    }
    if (ev.key === 'ArrowUp') {
      ev.preventDefault();
      orderSuggestIdx.value =
        (orderSuggestIdx.value - 1 + orderSuggestions.value.length) % orderSuggestions.value.length;
      return;
    }
    if (ev.key === 'Tab' || ev.key === 'Enter') {
      ev.preventDefault();
      const chosen = orderSuggestions.value[orderSuggestIdx.value];
      if (chosen) void acceptOrderBySuggestion(chosen);
      return;
    }
    if (ev.key === 'Escape') {
      ev.preventDefault();
      orderSuggestOpen.value = false;
      return;
    }
  }
  if (ev.key === 'Enter') {
    ev.preventDefault();
    submitServerQuery(0);
  }
}

function closeWhereSuggestSoon() {
  window.setTimeout(() => {
    whereSuggestOpen.value = false;
  }, 150);
}

function closeOrderSuggestSoon() {
  window.setTimeout(() => {
    orderSuggestOpen.value = false;
  }, 150);
}

function toggleFilterHistoryMenu() {
  showFilterHistoryMenu.value = !showFilterHistoryMenu.value;
  whereSuggestOpen.value = false;
  orderSuggestOpen.value = false;
}

function applyFilterHistoryEntry(entry: WhereHistoryEntry, runNow = true) {
  serverWhereInput.value = entry.where;
  serverOrderByInput.value = entry.orderBy;
  showFilterHistoryMenu.value = false;
  if (runNow) {
    submitServerQuery(0);
  }
}

function clearCurrentTableFilterHistory() {
  if (!currentFilterHistoryKey.value) return;
  clearTableFilterHistory(currentFilterHistoryKey.value);
  tableFilterHistory.value = [];
  showFilterHistoryMenu.value = false;
  emit('notify', '已清空当前表的过滤历史记录');
}

// ==================== DataGrip Pro #2: Wide-Table Ctrl+F12 Column Fuzzy Jump ====================
const showColJumpModal = ref(false);
const colJumpQuery = ref('');
const colJumpActiveIdx = ref(0);
const colJumpInputRef = ref<HTMLInputElement | null>(null);

const colJumpDescriptors = computed<ColumnJumpDescriptor[]>(() => {
  const res = currentResult.value;
  if (!res) return [];
  const metaMap = new Map<string, ColumnMeta>();
  for (const m of res.columnMeta ?? []) {
    metaMap.set(m.name.toLowerCase(), m);
  }
  const pkSet = new Set(res.primaryKeys.map((p) => p.toLowerCase()));
  const hidden = hiddenColsSet.value;
  return orderedAllColumns.value.map((name, index) => {
    const meta = metaMap.get(name.toLowerCase());
    const fk = getFkForCol(name);
    return {
      index,
      name,
      dataType: meta?.dataType ?? null,
      comment: meta?.comment ?? null,
      isPk: pkSet.has(name.toLowerCase()) || Boolean(meta?.isPrimaryKey),
      isFk: Boolean(fk),
      fkTarget: fk ? `${fk.referencedTable}.${fk.referencedColumn}` : null,
      visible: !hidden.has(name),
    };
  });
});

const colJumpMatches = computed(() =>
  filterAndRankColumns(colJumpDescriptors.value, colJumpQuery.value),
);

watch(colJumpMatches, (list) => {
  if (colJumpActiveIdx.value >= list.length) {
    colJumpActiveIdx.value = Math.max(0, list.length - 1);
  }
});

async function openColJumpModal() {
  if (!currentResult.value || currentResult.value.columns.length === 0) return;
  dismissAllGridPopups();
  colJumpQuery.value = '';
  colJumpActiveIdx.value = 0;
  showColJumpModal.value = true;
  await nextTick();
  colJumpInputRef.value?.focus();
}

function closeColJumpModal() {
  showColJumpModal.value = false;
}

function toggleColJumpSelectedVisibility() {
  const item = colJumpMatches.value[colJumpActiveIdx.value];
  if (!item) return;
  toggleResultColumnVisible(item.name);
}

async function jumpToColumnInGrid(colName: string) {
  const res = currentResult.value;
  if (!res || !colName) return;
  showColJumpModal.value = false;
  if (hiddenColsSet.value.has(colName)) {
    toggleResultColumnVisible(colName);
    await nextTick();
  }
  const scIdx = scrollableColumns.value.indexOf(colName);
  if (scIdx >= 0 && gridScrollRef.value) {
    const widths = scrollableColWidthsPx.value;
    let targetLeft = 0;
    for (let i = 0; i < scIdx; i += 1) {
      targetLeft += widths[i] ?? 130;
    }
    const nextScroll = Math.max(0, targetLeft - 80);
    gridScrollRef.value.scrollLeft = nextScroll;
    scrollLeft.value = nextScroll;
  }

  const colIdx = colOrderIndexMap.value.get(colName);
  const rows = displayedRows.value;
  const curDispRow = Math.max(
    0,
    rows.findIndex((r) => r.origIdx === selectedRowOrigIdx.value),
  );
  selectedIsInserted.value = false;
  if (rows[curDispRow]) {
    selectedRowOrigIdx.value = rows[curDispRow].origIdx;
  }
  selectedColName.value = colName;
  if (colIdx !== undefined && rows.length > 0) {
    rangeAnchor.value = { dispRow: curDispRow, colIdx };
    rangeEnd.value = { dispRow: curDispRow, colIdx };
  }
  syncValueViewerDraft();
  await nextTick();
  gridScrollRef.value?.focus();
  emit('notify', `已定位并聚焦列 [${colName}]`);
}

function onColJumpKeydown(ev: KeyboardEvent) {
  if (ev.isComposing) return;
  const list = colJumpMatches.value;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    closeColJumpModal();
    return;
  }
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    if (list.length > 0) {
      colJumpActiveIdx.value = (colJumpActiveIdx.value + 1) % list.length;
    }
    return;
  }
  if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    if (list.length > 0) {
      colJumpActiveIdx.value = (colJumpActiveIdx.value - 1 + list.length) % list.length;
    }
    return;
  }
  if (ev.key === ' ' && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
    ev.preventDefault();
    toggleColJumpSelectedVisibility();
    return;
  }
  if (ev.key === 'Enter') {
    ev.preventDefault();
    const chosen = list[colJumpActiveIdx.value];
    if (chosen) void jumpToColumnInGrid(chosen.name);
  }
}

// ==================== DataGrip Pro #3: Bidirectional F4 Related Rows Navigation ====================
const relatedNavMenu = reactive<{
  visible: boolean;
  x: number;
  y: number;
  col: string;
  origIdx: number;
  activeIdx: number;
}>({
  visible: false,
  x: 0,
  y: 0,
  col: '',
  origIdx: 0,
  activeIdx: 0,
});

const relatedNavRowObj = computed<Record<string, unknown> | null>(() => {
  const res = currentResult.value;
  if (!res) return null;
  if (selectedIsInserted.value) {
    return activeDraft.value?.inserted[relatedNavMenu.origIdx] ?? null;
  }
  const orig = res.rows[relatedNavMenu.origIdx] ?? displayedRows.value[0]?.row ?? null;
  if (!orig) return null;
  const mods = activeDraft.value?.modified[relatedNavMenu.origIdx];
  return mods ? { ...orig, ...mods } : orig;
});

const relatedNavData = computed<BidirectionalRelationsResult>(() => {
  const res = currentResult.value;
  if (!res) return { parents: [], children: [] };
  return buildBidirectionalRelations({
    currentTable: effectiveTargetTable.value || res.sourceTable || '',
    activeColumn: relatedNavMenu.col,
    row: relatedNavRowObj.value,
    physicalFks: res.foreignKeys ?? [],
    virtualFkRules: virtualFkRules.value,
    childRelations: childRelations.value,
  });
});

const relatedNavFlatItems = computed<RelatedNavigationTarget[]>(() => [
  ...relatedNavData.value.parents,
  ...relatedNavData.value.children,
]);

function openRelatedNavMenu(
  trigger?: MouseEvent | 'keyboard',
  colOverride?: string,
  origIdxOverride?: number,
) {
  const res = currentResult.value;
  if (!res) return;
  const col = colOverride || selectedColName.value || visibleColumns.value[0] || '';
  const origIdx = origIdxOverride ?? selectedRowOrigIdx.value;
  let x = Math.round(window.innerWidth / 2 - 175);
  let y = Math.round(window.innerHeight / 2 - 160);
  if (trigger && trigger !== 'keyboard') {
    x = trigger.clientX;
    y = trigger.clientY;
  } else if (gridScrollRef.value) {
    const sel = gridScrollRef.value.querySelector('td.selected-cell');
    const rect = (sel instanceof HTMLElement ? sel : gridScrollRef.value).getBoundingClientRect();
    x = rect.left + 12;
    y = rect.bottom + 6;
  }
  const maxX = Math.max(12, window.innerWidth - 380);
  const maxY = Math.max(12, window.innerHeight - 360);
  relatedNavMenu.x = Math.max(12, Math.min(x, maxX));
  relatedNavMenu.y = Math.max(12, Math.min(y, maxY));
  relatedNavMenu.col = col;
  relatedNavMenu.origIdx = origIdx;
  relatedNavMenu.activeIdx = 0;
  cellCtxMenu.visible = false;
  headerCtxMenu.visible = false;
  relatedNavMenu.visible = true;
}

function openRelatedNavFromContext() {
  const x = cellCtxMenu.x;
  const y = cellCtxMenu.y;
  const col = cellCtxMenu.col;
  const origIdx = cellCtxMenu.origIdx;
  cellCtxMenu.visible = false;
  relatedNavMenu.x = Math.max(12, Math.min(x, Math.max(12, window.innerWidth - 380)));
  relatedNavMenu.y = Math.max(12, Math.min(y, Math.max(12, window.innerHeight - 360)));
  relatedNavMenu.col = col;
  relatedNavMenu.origIdx = origIdx;
  relatedNavMenu.activeIdx = 0;
  relatedNavMenu.visible = true;
}

function closeRelatedNavMenu() {
  relatedNavMenu.visible = false;
}

function executeRelatedNavTarget(target: RelatedNavigationTarget, forceOpenNewTab = false) {
  const res = currentResult.value;
  if (!res) return;
  relatedNavMenu.visible = false;
  if (target.value === null || target.value === undefined) {
    emit('notify', `关联列 [${target.sourceColumn}] 当前值为 NULL，无法跳转`, 'warn');
    return;
  }
  emit('navigate-related-rows', {
    tab: res,
    direction: target.direction,
    sourceTable: target.sourceTable,
    sourceColumn: target.sourceColumn,
    targetTable: target.targetTable,
    targetColumn: target.targetColumn,
    value: target.value,
    origin: target.origin,
  });

  const vProps = currentInstance?.vnode.props as Record<string, unknown> | null | undefined;
  const hasParentHandler = Boolean(
    vProps && (vProps.onNavigateRelatedRows || vProps['onNavigate-related-rows']),
  );

  if (target.direction === 'parent') {
    if (!hasParentHandler || forceOpenNewTab) {
      emit(
        'jump-foreign-key',
        res,
        {
          name: `nav_parent_${target.targetTable}`,
          columnName: target.sourceColumn,
          referencedTable: target.targetTable,
          referencedColumn: target.targetColumn,
        },
        target.value,
      );
    }
    return;
  }

  // Child table navigation: open extracted Master-Detail split panel + optional new tab
  selectedIsInserted.value = false;
  selectedRowOrigIdx.value = relatedNavMenu.origIdx;
  openMasterDetailPanel('children');
  if (forceOpenNewTab) {
    emit(
      'jump-foreign-key',
      res,
      {
        name: `nav_child_${target.targetTable}`,
        columnName: target.sourceColumn,
        referencedTable: target.targetTable,
        referencedColumn: target.targetColumn,
      },
      target.value,
    );
  }
}

// ==================== DataGrip Pro #4: CellPreviewDrawer Editable Form & Binary Upload Bridge ====================
const activeDrawerRowValues = computed<Record<string, unknown> | null>(() => {
  const res = currentResult.value;
  if (!res) return null;
  if (selectedIsInserted.value) {
    return activeDraft.value?.inserted[selectedRowOrigIdx.value] ?? null;
  }
  const orig = res.rows[selectedRowOrigIdx.value];
  if (!orig) return null;
  const mods = activeDraft.value?.modified[selectedRowOrigIdx.value];
  return mods ? { ...orig, ...mods } : orig;
});

const currentDrawerRowPos = computed(() => {
  if (selectedIsInserted.value) return displayedRows.value.length + selectedRowOrigIdx.value;
  const pos = displayedRows.value.findIndex((r) => r.origIdx === selectedRowOrigIdx.value);
  return pos >= 0 ? pos : 0;
});

const drawerColumnsMeta = computed<DrawerColumnMetaItem[]>(() => {
  const res = currentResult.value;
  if (!res) return [];
  const metaMap = new Map<string, ColumnMeta>();
  for (const m of res.columnMeta ?? []) {
    metaMap.set(m.name.toLowerCase(), m);
  }
  const pkSet = new Set(res.primaryKeys.map((p) => p.toLowerCase()));
  return res.columns.map((col) => {
    const meta = metaMap.get(col.toLowerCase());
    const dict = columnEnumDictMap.value[col] ?? [];
    return {
      name: col,
      typeName: meta?.dataType,
      comment: meta?.comment ?? undefined,
      isPk: pkSet.has(col.toLowerCase()) || Boolean(meta?.isPrimaryKey),
      nullable: meta?.nullable !== false,
      enumOptions:
        dict.length > 0 ? dict.map((d) => ({ value: d.code, label: d.label })) : undefined,
    };
  });
});

const selectedRowDirtyColumns = computed<Set<string>>(() => {
  if (selectedIsInserted.value) {
    return new Set(currentResult.value?.columns ?? []);
  }
  const mods = activeDraft.value?.modified[selectedRowOrigIdx.value];
  return new Set(mods ? Object.keys(mods) : []);
});

function handleDrawerEditRecordCell(payload: { column: string; value: unknown; isNull: boolean }) {
  const res = currentResult.value;
  if (!res || !payload.column) return;
  if (isTargetView.value) {
    notifyViewReadOnly('修改表单数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改结果集', 'warn');
    return;
  }
  const col = payload.column;
  const rowIdx = selectedRowOrigIdx.value;
  if (selectedIsInserted.value) {
    runUndoableDraftMutation(`表单编辑新增行 [${col}]`, (draft) => {
      const targetRow = draft.inserted[rowIdx];
      if (targetRow) {
        targetRow[col] = payload.isNull ? null : payload.value;
      }
    });
    syncValueViewerDraft();
    return;
  }
  const origVal = res.rows[rowIdx]?.[col];
  const nextVal = payload.isNull
    ? null
    : typeof payload.value === 'string'
      ? coerceInputValue(payload.value, origVal)
      : payload.value;
  runUndoableDraftMutation(`表单编辑 [${col}]`, (draft) => {
    if (nextVal === origVal) {
      if (draft.modified[rowIdx]) {
        delete draft.modified[rowIdx][col];
        if (Object.keys(draft.modified[rowIdx]).length === 0) {
          delete draft.modified[rowIdx];
        }
      }
    } else {
      if (!draft.modified[rowIdx]) draft.modified[rowIdx] = {};
      draft.modified[rowIdx][col] = nextVal;
    }
  });
  syncValueViewerDraft();
}

function handleDrawerUploadCellBinary(payload: {
  column: string;
  value: string;
  filename: string;
  byteLength: number;
  encoding: 'hex' | 'base64';
}) {
  const res = currentResult.value;
  if (!res || !payload.column) return;
  if (isTargetView.value) {
    notifyViewReadOnly('写入二进制文件');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法写入二进制内容', 'warn');
    return;
  }
  handleDrawerEditRecordCell({
    column: payload.column,
    value: payload.value,
    isNull: false,
  });
  emit(
    'notify',
    `已将文件 ${payload.filename}（${payload.byteLength.toLocaleString()} B · ${
      payload.encoding === 'hex' ? 'Hex' : 'Base64'
    }）写入 [${payload.column}] 暂存区`,
  );
}

// ==================== DataGrip Pro #5: Paste as INSERT Rows, Ctrl+D Clone & Quick Generators ====================
const showPasteInsertModal = ref(false);
const pasteInsertDraftText = ref('');
const showQuickFillSubmenu = ref(false);

const pasteInsertPreview = computed(() => {
  const res = currentResult.value;
  if (!res || !pasteInsertDraftText.value.trim()) {
    return { format: 'empty' as const, usedHeaderMapping: false, matchedColumns: [] as string[], rows: [] };
  }
  return parseClipboardToInsertRows(
    pasteInsertDraftText.value,
    visibleColumns.value,
    res.primaryKeys,
  );
});

function commitParsedInsertRowsFromText(rawText: string): boolean {
  const res = currentResult.value;
  if (!res) return false;
  if (isTargetView.value) {
    notifyViewReadOnly('新增数据行');
    return false;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法新增行', 'warn');
    return false;
  }
  const parsed = parseClipboardToInsertRows(rawText, visibleColumns.value, res.primaryKeys);
  if (parsed.rows.length === 0) {
    emit('notify', '剪贴板内容未解析出可新增的数据行（支持 Excel TSV / CSV / Markdown / JSON 数组）', 'warn');
    return false;
  }
  const MAX_INSERT = 2000;
  const rowsToAdd = parsed.rows.slice(0, MAX_INSERT);
  let firstInsertedIdx = 0;
  runUndoableDraftMutation(`粘贴新增 ${rowsToAdd.length} 行 (${parsed.format.toUpperCase()})`, (draft) => {
    firstInsertedIdx = draft.inserted.length;
    for (const parsedRow of rowsToAdd) {
      const fullRow: Record<string, unknown> = {};
      for (const col of res.columns) {
        fullRow[col] = Object.prototype.hasOwnProperty.call(parsedRow, col) ? parsedRow[col] : '';
      }
      draft.inserted.push(fullRow);
    }
  });
  selectedIsInserted.value = true;
  selectedRowOrigIdx.value = firstInsertedIdx;
  selectedColName.value = parsed.matchedColumns[0] ?? visibleColumns.value[0] ?? '';
  syncValueViewerDraft();
  emit(
    'notify',
    `已从 ${parsed.format.toUpperCase()} 解析新增 ${rowsToAdd.length} 行（${
      parsed.usedHeaderMapping ? '已按表头自动映射列' : '按可见列顺序映射'
    }），点击上方变更栏即可预览/执行 INSERT`,
  );
  return true;
}

async function pasteClipboardAsInsertRows() {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('新增数据行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法新增行', 'warn');
    return;
  }
  try {
    if (navigator.clipboard && typeof navigator.clipboard.readText === 'function') {
      const clipText = await navigator.clipboard.readText();
      if (clipText && clipText.trim()) {
        if (commitParsedInsertRowsFromText(clipText)) return;
      }
    }
  } catch {
    // Fallback to interactive paste dialog
  }
  pasteInsertDraftText.value = '';
  showPasteInsertModal.value = true;
}

function confirmPasteInsertModal() {
  if (commitParsedInsertRowsFromText(pasteInsertDraftText.value)) {
    showPasteInsertModal.value = false;
    pasteInsertDraftText.value = '';
  }
}

function cloneCurrentRowForInsert(rowIdxOverride?: number) {
  const res = currentResult.value;
  if (!res) return;
  if (isTargetView.value) {
    notifyViewReadOnly('克隆新增行');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法新增行', 'warn');
    return;
  }
  const targetIdx = rowIdxOverride ?? selectedRowOrigIdx.value;
  const draft = ensureDraft(res.id);
  const baseRow =
    rowIdxOverride === undefined && selectedIsInserted.value
      ? draft.inserted[targetIdx]
      : res.rows[targetIdx]
        ? { ...res.rows[targetIdx], ...(draft.modified[targetIdx] ?? {}) }
        : null;
  if (!baseRow) {
    emit('notify', '请先选择要克隆的数据行', 'warn');
    return;
  }
  const { clonedRow, clearedPkColumns } = cloneRowForInsert(
    baseRow,
    res.columns,
    res.primaryKeys,
    res.columnMeta,
  );
  let newIdx = 0;
  runUndoableDraftMutation('克隆当前行为新增行', (d) => {
    d.inserted.push(clonedRow);
    newIdx = d.inserted.length - 1;
  });
  selectedIsInserted.value = true;
  selectedRowOrigIdx.value = newIdx;
  syncValueViewerDraft();
  const pkHint =
    clearedPkColumns.length > 0 ? `（已自动清空自增主键 ${clearedPkColumns.join(', ')}）` : '';
  emit('notify', `已克隆当前行为待新增行${pkHint}`);
}

function applyQuickCellValue(kind: 'null' | 'default' | 'uuid_v4' | 'uuid_v7' | 'now') {
  const res = currentResult.value;
  if (!res) return;
  const col = cellCtxMenu.col || selectedColName.value;
  const origIdx = cellCtxMenu.col ? cellCtxMenu.origIdx : selectedRowOrigIdx.value;
  if (!col) return;
  if (isTargetView.value) {
    notifyViewReadOnly('修改单元格数据');
    return;
  }
  if (res.readOnly) {
    emit('notify', '当前数据源为只读模式，无法修改单元格', 'warn');
    return;
  }

  if (kind === 'null') {
    if (cellCtxMenu.col) {
      setContextCellNull();
    } else {
      stageCellChanges([{ origIdx, col, newValue: null }], `置 NULL [${col}]`);
    }
    return;
  }

  let nextVal: unknown;
  let label = '';
  if (kind === 'default') {
    nextVal = SQL_DEFAULT_SENTINEL;
    label = `设为 DEFAULT [${col}]`;
  } else if (kind === 'uuid_v4') {
    nextVal = generateUuidV4();
    label = `填入 UUID v4 [${col}]`;
  } else if (kind === 'uuid_v7') {
    nextVal = generateUuidV7();
    label = `填入 UUID v7 [${col}]`;
  } else {
    nextVal = formatNowSqlTimestamp();
    label = `填入当前时间 NOW() [${col}]`;
  }

  if (selectedIsInserted.value && !cellCtxMenu.col) {
    runUndoableDraftMutation(label, (draft) => {
      const r = draft.inserted[origIdx];
      if (r) r[col] = nextVal;
    });
    syncValueViewerDraft();
    emit('notify', `已${label}`);
    return;
  }

  stageCellChanges([{ origIdx, col, newValue: nextVal }], `已${label}，共`);
}

function dismissAllGridPopups() {
  cellCtxMenu.visible = false;
  headerCtxMenu.visible = false;
  relatedNavMenu.visible = false;
  showColPicker.value = false;
  showExportMenu.value = false;
  showCondFormatPopover.value = false;
  showCellCodeSubmenu.value = false;
  showQuickFillSubmenu.value = false;
  showFilterHistoryMenu.value = false;
}
</script>

<template>
  <div
    ref="panelRootRef"
    class="services-panel-inner"
    @click="dismissAllGridPopups"
  >
    <GridToolbarStrip
      :active-service-tab="activeServiceTab"
      :minimized="minimized"
      :maximized="maximized"
      :executing="executing"
      :toggle-shortcut-hint="toggleShortcutHint"
      :result-tabs="resultTabs"
      :active-result-tab-id="activeResultTabId"
      :current-result="currentResult"
      :displayed-row-count="displayedRows.length"
      :pending-stats="pendingStats"
      :error-log-count="errorLogCount"
      :console-logs-count="consoleLogs.length"
      :history-entries-count="historyEntries.length"
      :ast-warnings-count="astWarnings.length"
      :is-target-view="isTargetView"
      :effective-target-table="effectiveTargetTable"
      :override-table="activeDraft?.overrideTable ?? ''"
      :has-active-draft="Boolean(activeDraft)"
      :undo-status="currentUndoStatus"
      :filter-text="filterText"
      :has-editable-page-rows="hasEditablePageRows"
      :instant-edit-execute="instantEditExecute"
      :transpose-mode="transposeMode"
      :show-data-bars="showDataBars"
      :show-result-compare="showResultCompare"
      :show-column-filter-bar="showColumnFilterBar"
      :column-filters="columnFilters"
      :new-filter-col="newFilterCol"
      :new-filter-op="newFilterOp"
      :new-filter-val="newFilterVal"
      :watch-interval-sec="watchIntervalSec"
      :watch-diff-added="currentWatchDiff?.addedCount ?? 0"
      :watch-diff-changed="currentWatchDiff?.changedCount ?? 0"
      :is-current-explain="isCurrentExplain"
      :visual-explain-mode="visualExplainMode"
      :chart-mode="chartMode"
      :show-value-viewer="showValueViewer"
      :show-cell-preview-drawer="showCellPreviewDrawer"
      :sort-specs-count="sortSpecs.length"
      :total-pinned-col-count="totalPinnedColCount"
      :is-wide-column-virtual-active="isWideColumnVirtualActive"
      :rendered-columns-count="renderedColumns.length"
      :scrollable-columns-count="scrollableColumns.length"
      :visible-columns-count="visibleColumns.length"
      :total-column-count="tanstackTotalColumnCount"
      :hidden-cols-set="hiddenColsSet"
      :filtered-picker-columns="filteredPickerColumns"
      :has-custom-column-order="hasCustomColumnOrder"
      :show-col-picker="showColPicker"
      :col-picker-search="colPickerSearch"
      :show-export-menu="showExportMenu"
      :code-export-options="CODE_EXPORT_OPTIONS"
      :custom-extractors="customExtractors"
      :selected-row-count="selectedRowIndices.length"
      @select-service-tab="(tab) => emit('select-service-tab', tab)"
      @toggle-minimize="emit('toggle-minimize')"
      @toggle-maximize="emit('toggle-maximize')"
      @update:active-result-tab-id="(id) => emit('update:activeResultTabId', id)"
      @toggle-pin-result-tab="(id) => emit('toggle-pin-result-tab', id)"
      @close-result-tab="(id) => emit('close-result-tab', id)"
      @close-other-result-tabs="(id) => emit('close-other-result-tabs', id)"
      @update:override-table="setOverrideTable"
      @update:filter-text="(v) => { filterText = v; }"
      @update:watch-interval-sec="(v) => { watchIntervalSec = v; }"
      @update:show-column-filter-bar="(v) => { showColumnFilterBar = v; }"
      @update:new-filter-col="(v) => { newFilterCol = v; }"
      @update:new-filter-op="(v) => { newFilterOp = v; }"
      @update:new-filter-val="(v) => { newFilterVal = v; }"
      @update:show-col-picker="(v) => { showColPicker = v; }"
      @update:col-picker-search="(v) => { colPickerSearch = v; }"
      @update:show-export-menu="(v) => { showExportMenu = v; }"
      @add-column-filter-rule="addColumnFilterRule"
      @remove-column-filter-rule="removeColumnFilterRule"
      @clear-column-filter-rules="clearColumnFilterRules"
      @undo="performGridUndo"
      @redo="performGridRedo"
      @copy-mutations-sql="copyMutationsSql"
      @revert-draft="revertCurrentDraft"
      @preview-mutations="triggerPreviewMutations()"
      @direct-batch-mutations="triggerDirectBatchMutations"
      @rerun-result="currentResult && emit('rerun-result', currentResult)"
      @add-new-row="addNewRow"
      @toggle-delete-row="toggleDeleteSelectedRow"
      @paste-insert-rows="pasteClipboardAsInsertRows"
      @open-batch-col-edit="(scope) => openBatchColumnEdit({ scope })"
      @toggle-instant-edit="toggleInstantEditExecute"
      @toggle-transpose="toggleTransposeMode"
      @toggle-data-bars="showDataBars = !showDataBars"
      @open-result-compare="openResultCompareModal"
      @toggle-visual-explain="toggleVisualExplainMode"
      @toggle-chart="toggleChartMode"
      @toggle-value-viewer="showValueViewer = !showValueViewer"
      @toggle-preview-drawer="showCellPreviewDrawer = !showCellPreviewDrawer"
      @open-virtual-fk="openVirtualFkModal"
      @clear-all-sorts="clearAllSorts"
      @clear-pinned-columns="clearPinnedColumns"
      @reset-visible-columns="resetVisibleColumns"
      @auto-fit-all-columns="autoFitAllColumns"
      @reset-column-order="resetColumnOrder"
      @show-only-first-10="showOnlyFirst10Columns"
      @toggle-col-visible="toggleResultColumnVisible"
      @copy-col-in-sql="doCopyColumnInSql"
      @copy-selected-row-json="doCopySelectedRowJson"
      @export-xlsx="void doExportXlsx()"
      @copy-tsv="doCopyTsv"
      @export-csv="doExportCsv"
      @export-json="doExportJson"
      @export-full="(fmt) => currentResult && emit('export-full-query', currentResult, fmt)"
      @copy-markdown="doCopyMarkdown"
      @copy-insert-sql="doCopyInsertSql"
      @copy-update-sql="doCopyUpdateSql"
      @copy-as-code="doCopyAsCode"
      @run-custom-extractor="runAndCopyCustomExtractor"
      @open-custom-extractor-modal="openCustomExtractorModal()"
      @copy-selected-rows-tsv="copySelectedRowsAsTsv"
      @copy-selected-rows-insert="copySelectedRowsAsInsert"
      @clone-selected-rows="duplicateRowsByIndices(selectedRowIndices)"
      @mark-selected-deleted="markSelectedRowsDeleted"
      @clear-selected-rows="selectedRowIndices = []"
      @close-other-popovers="showCondFormatPopover = false"
    >
      <template #result-empty-state>
        <div
          v-if="executing && (!currentResult || currentResult.columns.length === 0)"
          class="empty-state grid-loading-panel"
        >
          <span class="pill pill-test">正在执行查询...</span>
          <span>正在连接数据库执行并接收结果数据，请稍候...</span>
        </div>
        <div v-else class="empty-state">
          <div v-if="!currentResult">{{ t('emptyGridHint') }}</div>
          <div v-else-if="currentResult.summary && !currentResult.summary.success" class="result-error-card">
            <div class="result-error-head">
              <span class="pill pill-prod">SQL 执行失败</span>
              <span class="result-error-meta">
                {{ currentResult.profileName }}{{ currentResult.dbName ? ` / ${currentResult.dbName}` : '' }}
                · {{ currentResult.summary.durationMs }} ms
              </span>
              <div class="result-error-actions">
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="copyText(currentResult.summary?.errorMessage || '执行失败')"
                >
                  复制报错
                </button>
                <button
                  v-if="currentResult.errorFrom !== undefined"
                  type="button"
                  class="btn btn-sm"
                  @click="
                    emit('jump-to-editor-range', {
                      tabId: currentResult.errorSourceTabId,
                      from: currentResult.errorFrom!,
                      to: currentResult.errorTo ?? currentResult.errorFrom!,
                    })
                  "
                >
                  定位错误
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="emit('rerun-result', currentResult)"
                >
                  重新执行
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="emit('update:activeServiceTab', 'output')"
                >
                  查看控制台输出
                </button>
              </div>
            </div>
            <pre class="result-error-message">{{ currentResult.summary.errorMessage || '执行失败' }}</pre>
            <pre v-if="currentResult.sql" class="result-error-sql">{{ currentResult.sql }}</pre>
          </div>
          <div v-else-if="currentResult.summary?.isDmlOrDdl">
            <span class="pill pill-dev">执行成功</span>
            <span style="margin-left: 8px">
              {{ t('affectedRows', { count: currentResult.summary.affectedRows ?? 0 }) }} ·
              {{ currentResult.summary.durationMs }} ms
            </span>
          </div>
          <div v-else>
            查询完成，返回 0 行（{{ currentResult.summary?.durationMs ?? 0 }} ms）
          </div>
        </div>
      </template>

      <template #toolbar-pro-actions>
        <button
          type="button"
          class="icon-btn compact"
          :class="{ active: pivotMode }"
          title="一键切换分组透视 / 聚合汇总视图（COUNT / SUM / AVG / MIN / MAX / DISTINCT）"
          @click="togglePivotMode"
        >
          透视汇总
        </button>
        <button
          v-if="hasCustomColumnOrder"
          type="button"
          class="icon-btn compact active"
          title="恢复查询结果的原始默认列顺序"
          @click="resetColumnOrder"
        >
          恢复默认列序
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :class="{ active: masterDetailOpen }"
          title="打开底部主从关联父子表联动面板 (F4 / Ctrl+Down)，点击主表行自动联动刷新父子关联记录"
          @click="toggleMasterDetailPanel"
        >
          子表联动{{ childRelations.length > 0 ? ` (${childRelations.length})` : '' }}
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="钉住当前结果集为不可变基线快照，便于后续执行后逐格差异对比"
          @click="pinCurrentResultSnapshot"
        >
          钉住结果{{ pinnedSnapshots.length > 0 ? ` (${pinnedSnapshots.length})` : '' }}
        </button>
        <button
          v-if="pinnedSnapshots.length > 0"
          type="button"
          class="icon-btn compact"
          :class="{ active: showPinnedDiffModal }"
          title="将已钉住的结果快照与当前结果集进行并排单元格级 Diff"
          @click="openPinnedResultDiffModal"
        >
          快照对比
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :class="{ active: showEnumDictBadges }"
          :title="
            hasAnyEnumDict
              ? `自动从列注释与自定义字典翻译状态码（当前 ${enumDictColCount} 列有映射）`
              : '开启后自动展示列注释与自定义字典枚举译文'
          "
          @click="toggleEnumDictBadges"
        >
          字典翻译{{ enumDictColCount > 0 ? ` (${enumDictColCount})` : '' }}
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :class="{ active: showWhitespaceMode }"
          title="显影空白字符：直观区分 <NULL>、&quot;&quot; 空串、前导/尾随空格 (·)、制表符 (⇥)、换行 (↵) 与零宽字符"
          @click="showWhitespaceMode = !showWhitespaceMode"
        >
          空白显影
        </button>
        <div class="grid-popover-wrap" @click.stop>
          <button
            type="button"
            class="icon-btn compact"
            :class="{ active: showCondFormatPopover || enabledCondFormatRules.length > 0 }"
            title="为单元格或整行配置条件高亮着色规则"
            @click="toggleCondFormatPopover"
          >
            条件高亮{{ enabledCondFormatRules.length > 0 ? ` (${enabledCondFormatRules.length})` : '' }}
          </button>
          <div v-if="showCondFormatPopover && currentResult" class="dropdown-menu cond-format-popover">
            <div class="cf-pop-head">
              <strong>条件高亮规则</strong>
              <button
                v-if="conditionalFormatRules.length > 0"
                type="button"
                class="icon-btn compact"
                @click="clearConditionalFormatRules"
              >
                清空全部
              </button>
            </div>
            <div class="cf-pop-form">
              <select v-model="newCfCol" class="field cf-input">
                <option v-for="col in currentResult.columns" :key="`cf-${col}`" :value="col">
                  {{ col }}
                </option>
              </select>
              <select v-model="newCfOp" class="field cf-input">
                <option value="=">等于 (=)</option>
                <option value="!=">不等于 (!=)</option>
                <option value=">">大于 (&gt;)</option>
                <option value="<">小于 (&lt;)</option>
                <option value="contains">包含</option>
                <option value="is_null">为 NULL</option>
                <option value="not_null">非 NULL</option>
                <option value="empty_str">为空串 ""</option>
              </select>
              <input
                v-if="newCfOp !== 'is_null' && newCfOp !== 'not_null' && newCfOp !== 'empty_str'"
                v-model="newCfVal"
                class="field cf-input"
                placeholder="匹配值..."
                @keydown.enter.prevent="!$event.isComposing && addConditionalFormatRule()"
              />
              <div class="cf-pop-row">
                <select v-model="newCfScope" class="field cf-input" style="flex: 1">
                  <option value="cell">仅单元格</option>
                  <option value="row">高亮整行</option>
                </select>
                <div class="cf-color-dots">
                  <button
                    v-for="clr in (['red', 'amber', 'green', 'blue', 'purple'] as const)"
                    :key="clr"
                    type="button"
                    class="cf-color-dot"
                    :class="[`dot-${clr}`, { active: newCfColor === clr }]"
                    :title="clr"
                    @click="newCfColor = clr"
                  />
                </div>
                <button type="button" class="btn btn-sm btn-primary" @click="addConditionalFormatRule">
                  + 添加
                </button>
              </div>
            </div>
            <div v-if="conditionalFormatRules.length === 0" class="cf-pop-empty">
              暂无规则，添加后实时高亮匹配单元格或整行
            </div>
            <div v-else class="cf-rule-list">
              <div v-for="rule in conditionalFormatRules" :key="rule.id" class="cf-rule-item">
                <label class="cf-rule-label">
                  <input
                    type="checkbox"
                    :checked="rule.enabled"
                    @change="toggleConditionalFormatRule(rule.id)"
                  />
                  <span class="cf-color-dot small" :class="`dot-${rule.color}`" />
                  <span class="cf-rule-text">
                    {{ rule.scope === 'row' ? '[行]' : '[格]' }} {{ rule.column }} {{ rule.op }}
                    {{ rule.op === 'is_null' || rule.op === 'not_null' || rule.op === 'empty_str' ? '' : rule.value }}
                  </span>
                </label>
                <button
                  type="button"
                  class="col-filter-chip-close"
                  title="删除规则"
                  @click="removeConditionalFormatRule(rule.id)"
                >
                  ✕
                </button>
              </div>
            </div>
          </div>
        </div>
        <button
          type="button"
          class="icon-btn compact"
          title="一键数据质量剖析与全列分布直方图 (Data Profiling)"
          @click="currentResult && emit('open-data-profiling', currentResult)"
        >
          数据剖析
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="将结果集中多行 WKT / GeoJSON 空间要素叠加渲染在同一缩放画布上并测距算面积"
          @click="openMultiGeoLayerModal"
        >
          多行 GIS 图层
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="根据表头与样本单元格内容自适应全部可见列宽"
          @click="autoFitAllColumns"
        >
          自适应全部列宽
        </button>
      </template>

      <template #toolbar-right-prefix>
        <button
          type="button"
          class="btn btn-sm"
          title="宽表列清单模糊定位与显隐切换（支持驼峰/下划线首字母匹配，如输入 pno 命中 policy_no · Ctrl+F12）"
          @click="openColJumpModal"
        >
          列定位 (Ctrl+F12)
        </button>
      </template>

      <template #result-after-toolbar>
          <!-- Server-Side WHERE / ORDER BY Smart Autocomplete & History Toolbar (Single-Table Result Tabs) -->
          <div v-if="currentResult && currentResult.sourceTable && !isCurrentExplain" class="grid-server-filter-bar">
            <span class="server-clause-tag">WHERE</span>
            <div class="clause-ac-wrap clause-ac-where" @click.stop>
              <input
                ref="whereInputRef"
                v-model="serverWhereInput"
                class="field server-clause-input"
                placeholder="输入过滤条件，自动提示列名 / IS NULL / IN () / LIKE '%%' / 枚举值（Tab/Enter 插入，Ctrl+Enter 执行）"
                autocomplete="off"
                spellcheck="false"
                @focus="refreshWhereSuggestions(true)"
                @input="refreshWhereSuggestions(true)"
                @click="refreshWhereSuggestions(true)"
                @blur="closeWhereSuggestSoon"
                @keydown="onWhereKeydown"
              />
              <div
                v-if="whereSuggestOpen && whereSuggestions.length > 0"
                class="clause-ac-dropdown"
                role="listbox"
                aria-label="WHERE 智能补全建议"
              >
                <button
                  v-for="(sug, sIdx) in whereSuggestions"
                  :key="`ws-${sIdx}-${sug.kind}-${sug.label}`"
                  type="button"
                  role="option"
                  class="clause-ac-item"
                  :class="{ active: sIdx === whereSuggestIdx }"
                  @mousedown.prevent="acceptWhereSuggestion(sug)"
                >
                  <span class="clause-ac-kind" :class="`kind-${sug.kind}`">
                    {{
                      sug.kind === 'column'
                        ? '列'
                        : sug.kind === 'enum'
                          ? '枚举'
                          : sug.kind === 'operator'
                            ? '运算'
                            : '词'
                    }}
                  </span>
                  <span class="clause-ac-label">{{ sug.label }}</span>
                  <span v-if="sug.detail" class="clause-ac-detail">{{ sug.detail }}</span>
                </button>
              </div>
            </div>

            <span class="server-clause-tag">ORDER BY</span>
            <div class="clause-ac-wrap clause-ac-order" @click.stop>
              <input
                ref="orderByInputRef"
                v-model="serverOrderByInput"
                class="field server-order-input"
                placeholder="排序表达式，如 id DESC（Tab/Enter 插入）"
                autocomplete="off"
                spellcheck="false"
                @focus="refreshOrderBySuggestions(true)"
                @input="refreshOrderBySuggestions(true)"
                @click="refreshOrderBySuggestions(true)"
                @blur="closeOrderSuggestSoon"
                @keydown="onOrderByKeydown"
              />
              <div
                v-if="orderSuggestOpen && orderSuggestions.length > 0"
                class="clause-ac-dropdown"
                role="listbox"
                aria-label="ORDER BY 智能补全建议"
              >
                <button
                  v-for="(sug, sIdx) in orderSuggestions"
                  :key="`os-${sIdx}-${sug.kind}-${sug.label}`"
                  type="button"
                  role="option"
                  class="clause-ac-item"
                  :class="{ active: sIdx === orderSuggestIdx }"
                  @mousedown.prevent="acceptOrderBySuggestion(sug)"
                >
                  <span class="clause-ac-kind" :class="`kind-${sug.kind}`">
                    {{ sug.kind === 'direction' ? '序' : '列' }}
                  </span>
                  <span class="clause-ac-label">{{ sug.label }}</span>
                  <span v-if="sug.detail" class="clause-ac-detail">{{ sug.detail }}</span>
                </button>
              </div>
            </div>

            <div class="grid-popover-wrap" @click.stop>
              <button
                type="button"
                class="btn btn-sm"
                :class="{ active: showFilterHistoryMenu }"
                title="查看并一键回填当前表最近 20 条 WHERE / ORDER BY 过滤历史"
                @click="toggleFilterHistoryMenu"
              >
                历史 ({{ tableFilterHistory.length }}) ▾
              </button>
              <div v-if="showFilterHistoryMenu" class="dropdown-menu align-right filter-history-dropdown">
                <div class="fh-head">
                  <strong>{{ currentResult.sourceTable }} 过滤历史</strong>
                  <button
                    v-if="tableFilterHistory.length > 0"
                    type="button"
                    class="icon-btn compact"
                    @click="clearCurrentTableFilterHistory"
                  >
                    清空
                  </button>
                </div>
                <div v-if="tableFilterHistory.length === 0" class="fh-empty">
                  暂无历史记录，执行筛选后将自动按表保存最近 20 条
                </div>
                <div v-else class="fh-list">
                  <button
                    v-for="entry in tableFilterHistory"
                    :key="entry.id"
                    type="button"
                    class="fh-item"
                    @click="applyFilterHistoryEntry(entry, true)"
                  >
                    <span v-if="entry.where" class="fh-where">WHERE {{ entry.where }}</span>
                    <span v-if="entry.orderBy" class="fh-order">ORDER BY {{ entry.orderBy }}</span>
                  </button>
                </div>
              </div>
            </div>

            <button class="btn btn-sm btn-primary" :disabled="executing" @click="submitServerQuery(0)">
              筛选执行
            </button>
            <button
              v-if="serverWhereInput || serverOrderByInput || (currentResult.pageIndex ?? 0) > 0"
              class="btn btn-sm"
              :disabled="executing"
              @click="resetServerQuery"
            >
              重置
            </button>
            <button
              class="btn btn-sm"
              title="打开当前表的数据内容对比与同步 SQL"
              @click="currentResult && emit('open-data-diff', currentResult)"
            >
              数据对比
            </button>
          </div>
      </template>

      <template #result-main-content>
        <template v-if="currentResult">
          <!-- Excel-Style Range Selection Edit & Column Copy Bar -->
          <div v-if="hasMultiCellRange && rangeSelectionStats" class="grid-range-bar">
            <span class="pill pill-accent">
              选区 {{ rangeSelectionStats.rowsCount }} 行 × {{ rangeSelectionStats.colsCount }} 列（{{ rangeSelectionStats.totalCells }} 格）
            </span>
            <template v-if="!currentResult.readOnly && !isTargetView">
              <select
                v-if="selectedRangeColumns.length > 1"
                v-model="rangeBatchTargetCol"
                class="field grid-range-col-select"
                title="选择要修改选区内的全部列或单个指定列"
              >
                <option value="__ALL__">选区全部 {{ selectedRangeColumns.length }} 列</option>
                <option v-for="col in selectedRangeColumns" :key="`rb-${col}`" :value="col">
                  仅列: {{ col }}
                </option>
              </select>
              <span v-else class="grid-range-col-tag" :title="selectedRangeColumns[0]">
                列: {{ selectedRangeColumns[0] }}
              </span>
              <input
                ref="rangeBatchInputRef"
                v-model="rangeBatchValue"
                class="field grid-range-input"
                placeholder="输入新值，Enter 批量写入选区..."
                @keydown.enter.prevent="!$event.isComposing && applyUniformValueToRange(rangeBatchValue, false)"
              />
              <button
                type="button"
                class="btn btn-sm btn-primary"
                title="将输入值写入当前选区（暂存后可预览/直接执行 PK 精确 UPDATE）"
                @click="applyUniformValueToRange(rangeBatchValue, false)"
              >
                填入选区
              </button>
              <button
                type="button"
                class="btn btn-sm"
                title="将当前选区目标列全部设为 NULL (快捷键 Delete)"
                @click="applyUniformValueToRange('', true)"
              >
                置 NULL
              </button>
              <button
                v-if="rangeSelectionStats.rowsCount > 1"
                type="button"
                class="btn btn-sm"
                title="按选区首行值向下填充其余行 (Ctrl+D)"
                @click="applyFillDown"
              >
                向下填充
              </button>
              <button
                v-if="rangeSelectionStats.colsCount > 1"
                type="button"
                class="btn btn-sm"
                title="按选区首列值向右填充其余列 (Ctrl+R)"
                @click="applyFillRight"
              >
                向右填充
              </button>
              <button
                type="button"
                class="btn btn-sm"
                title="打开带主键 UPDATE SQL 预览的选区批量修改弹窗"
                @click="
                  openBatchColumnEdit({
                    scope: 'range',
                    col:
                      rangeBatchTargetCol === '__ALL__'
                        ? undefined
                        : rangeBatchTargetCol,
                    value: rangeBatchValue,
                  })
                "
              >
                SQL 预览改值...
              </button>
            </template>
            <button
              type="button"
              class="btn btn-sm"
              title="复制选区数据为 Excel 兼容 TSV (Ctrl+C)"
              @click="copyGridSelection(false)"
            >
              复制选区
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :title="`复制选区列名: ${selectedRangeColumns.join(', ')}`"
              @click="copyColumnNames(selectedRangeColumns, selectedRangeColumns.length === 1 ? 'plain' : 'comma')"
            >
              复制列名{{ selectedRangeColumns.length > 1 ? ` (${selectedRangeColumns.length})` : '' }}
            </button>
            <button type="button" class="btn btn-sm" @click="clearRangeSelection">清除选区</button>
          </div>
          <div v-else-if="selectedHeaderCols.length > 0" class="grid-range-bar">
            <span class="pill pill-accent">
              已选 {{ selectedHeaderCols.length }} 个列名
            </span>
            <span class="grid-range-col-tag" :title="selectedHeaderCols.join(', ')">
              {{ selectedHeaderCols.slice(0, 4).join(', ') }}{{ selectedHeaderCols.length > 4 ? ' ...' : '' }}
            </span>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              @click="copyColumnNames(selectedHeaderCols, selectedHeaderCols.length === 1 ? 'plain' : 'comma')"
            >
              复制列名
            </button>
            <button
              type="button"
              class="btn btn-sm"
              @click="copyColumnNames(selectedHeaderCols, 'quoted')"
            >
              复制 SQL 列名
            </button>
            <button
              v-if="selectedHeaderCols.length === 1"
              type="button"
              class="btn btn-sm"
              @click="selectWholeColumnRange(selectedHeaderCols[0])"
            >
              选中整列数据
            </button>
            <button type="button" class="btn btn-sm" @click="clearRangeSelection">清除</button>
          </div>

          <div class="grid-split">
            <div class="grid-main-pane">
            <div
              ref="gridScrollRef"
              class="grid-scroll"
              :class="{ 'is-range-dragging': isDraggingRange || isDraggingFillHandle || isDraggingHeaders }"
              tabindex="0"
              title="鼠标拖拽或 Shift+点击框选区域，拖拽右下角填充柄快速填充，右键列名可复制完整列名，Ctrl+C/V/D/R 与 Delete 兼容 Excel 操作"
              @scroll.passive="onGridScroll"
              @paste="handleGridPaste"
              @keydown="handleGridKeydown"
            >
              <!-- Visual EXPLAIN / Quick Chart / Pivot Aggregation Panel (Static Extracted Component) -->
              <GridChartAndPivotPanel
                v-if="activeSpecialViewMode"
                :mode="activeSpecialViewMode"
                :tab-id="currentResult.id"
                :title="currentResult.title"
                :engine-key="currentResult.engineKey"
                :sql="currentResult.sql"
                :columns="currentResult.columns"
                :raw-rows="currentResult.rows"
                :displayed-rows="displayedRowObjectsForSpecialView"
                @close-view="closeSpecialView"
                @notify="(m, l) => emit('notify', m, l)"
              />

              <!-- Enhanced Record Form / Transpose View -->
              <div v-else-if="transposeMode && displayedRows[currentTransposeDisplayPos]" class="record-form-wrap">
                <div class="record-form-nav">
                  <div style="display: flex; align-items: center; gap: 6px">
                    <button
                      class="btn btn-sm"
                      :disabled="currentTransposeDisplayPos <= 0"
                      @click="stepTransposeRow(-1)"
                    >
                      ◀ 上一条
                    </button>
                    <span style="font-size: 11.5px; color: var(--text-secondary)">
                      第 {{ currentTransposeDisplayPos + 1 }} / {{ displayedRows.length }} 条 (原行 #{{ displayedRows[currentTransposeDisplayPos].origIdx + 1 }})
                    </span>
                    <button
                      class="btn btn-sm"
                      :disabled="currentTransposeDisplayPos >= displayedRows.length - 1"
                      @click="stepTransposeRow(1)"
                    >
                      下一条 ▶
                    </button>
                  </div>
                  <div style="display: flex; align-items: center; gap: 6px">
                    <input
                      v-model="recordFieldFilter"
                      class="field"
                      style="width: 170px; padding: 2px 6px; font-size: 11.5px"
                      placeholder="筛选字段名..."
                    />
                    <button
                      v-if="!currentResult.readOnly"
                      class="btn btn-sm"
                      @click="duplicateRowsByIndices([displayedRows[currentTransposeDisplayPos].origIdx])"
                    >
                      复制为新增行
                    </button>
                    <button class="btn btn-sm" @click="transposeMode = false">返回表格</button>
                  </div>
                </div>
                <table class="dg-grid">
                  <thead>
                    <tr>
                      <th style="width: 240px">{{ t('columnsLabel') }}</th>
                      <th>当前记录字段值（双击可修改）</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="col in recordFormColumns" :key="col">
                      <td style="font-weight: 600">
                        <span v-if="currentResult.primaryKeys.includes(col)" class="tree-kind-tag pk" style="margin-right: 5px">PK</span>
                        <span>{{ col }}</span>
                        <span
                          v-if="getFkForCol(col)"
                          class="fk-col-badge"
                          :title="`外键 -> ${getFkForCol(col)?.referencedTable}.${getFkForCol(col)?.referencedColumn}`"
                        >
                          FK
                        </span>
                      </td>
                      <td
                        :class="{
                          'selected-cell': selectedColName === col,
                          'cell-dirty': isCellModified(displayedRows[currentTransposeDisplayPos].origIdx, col),
                        }"
                        @click="selectCell(false, displayedRows[currentTransposeDisplayPos].origIdx, col)"
                        @dblclick="startEditCell(false, displayedRows[currentTransposeDisplayPos].origIdx, col)"
                      >
                        <div class="cell-value-wrap">
                          <span
                            v-if="
                              displayedRows[currentTransposeDisplayPos].row[col] === null ||
                              displayedRows[currentTransposeDisplayPos].row[col] === undefined
                            "
                            class="null-pill"
                          >
                            &lt;NULL&gt;
                          </span>
                          <span v-else class="cell-main-content">
                            <span>{{ formatCell(displayedRows[currentTransposeDisplayPos].row[col]) }}</span>
                            <span
                              v-if="getEnumLabelForCell(col, displayedRows[currentTransposeDisplayPos].row[col])"
                              class="enum-dict-pill"
                            >
                              {{ getEnumLabelForCell(col, displayedRows[currentTransposeDisplayPos].row[col]) }}
                            </span>
                          </span>
                          <button
                            v-if="
                              getFkForCol(col) &&
                              displayedRows[currentTransposeDisplayPos].row[col] !== null &&
                              displayedRows[currentTransposeDisplayPos].row[col] !== undefined
                            "
                            class="cell-fk-jump-btn"
                            :title="`跳转至 ${getFkForCol(col)?.referencedTable}`"
                            @click.stop="
                              emit(
                                'jump-foreign-key',
                                currentResult,
                                getFkForCol(col)!,
                                displayedRows[currentTransposeDisplayPos].row[col],
                              )
                            "
                          >
                            跳转
                          </button>
                        </div>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <!-- Standard 2D-Virtualized Editable Pacer Result Grid (with Left & Right Pinned Columns) -->
              <table
                v-else
                class="dg-grid dg-grid-fixed"
                :style="{ width: `${44 + pinnedTotalWidth + colWindow.totalSize + pinnedRightTotalWidth}px` }"
              >
                <colgroup>
                  <col style="width: 44px" />
                  <col v-for="pc in pinnedColItems" :key="`pcol-${pc.col}`" :style="{ width: `${pc.width}px` }" />
                  <col v-if="colWindow.beforeSize > 0" :style="{ width: `${colWindow.beforeSize}px` }" />
                  <col v-for="rc in renderedColumns" :key="`col-${rc.col}`" :style="{ width: `${rc.width}px` }" />
                  <col v-if="colWindow.afterSize > 0" :style="{ width: `${colWindow.afterSize}px` }" />
                  <col v-for="prc in pinnedRightColItems" :key="`prcol-${prc.col}`" :style="{ width: `${prc.width}px` }" />
                </colgroup>
                <thead>
                  <tr>
                    <th
                      class="row-num sticky-rownum"
                      style="cursor: pointer"
                      title="点击全选 / 取消全选当前页行（支持 Shift/Ctrl 多选）"
                      @click="toggleSelectAllDisplayedRows"
                    >
                      #
                    </th>
                    <th
                      v-for="(pc, pIdx) in pinnedColItems"
                      :key="`ph-${pc.col}`"
                      class="pinned-col"
                      :class="{
                        'pinned-col-last': pIdx === pinnedColItems.length - 1,
                        'col-header-selected': selectedHeaderColsSet.has(pc.col),
                        'col-header-in-range': hasMultiCellRange && selectedRangeColsSet.has(pc.col),
                        'col-reordering-src': reorderingCol === pc.col,
                        'col-drop-before': reorderDropTarget?.col === pc.col && reorderDropTarget.position === 'before',
                        'col-drop-after': reorderDropTarget?.col === pc.col && reorderDropTarget.position === 'after',
                      }"
                      :style="{ left: `${pc.left}px` }"
                      :title="headerTitle(pc.col)"
                      @mousedown="onHeaderMouseDown($event, pc.col)"
                      @mouseenter="onHeaderMouseEnter(pc.col)"
                      @mousemove="onHeaderReorderMouseMove($event, pc.col)"
                      @click="onHeaderClick(pc.col, $event)"
                      @contextmenu.prevent.stop="openHeaderContextMenu($event, pc.col)"
                    >
                      <span
                        class="col-drag-handle"
                        title="拖拽调整列顺序（也可按住 Alt 拖拽表头）"
                        @mousedown.stop.prevent="startColReorderDrag($event, pc.col)"
                        @click.stop
                      >
                        ⋮⋮
                      </span>
                      <span v-if="currentResult.primaryKeys.includes(pc.col)" class="tree-kind-tag pk" style="margin-right: 4px">PK</span>
                      <span>{{ pc.col }}</span>
                      <span
                        v-if="currentResult.summary?.maskedColumns?.[pc.col]"
                        class="pill pill-test"
                        style="font-size: 9px; padding: 0 4px; margin-left: 4px"
                        :title="`Pacer 安全脱敏策略: ${currentResult.summary.maskedColumns[pc.col]}`"
                      >
                        脱敏
                      </span>
                      <span v-if="headerComment(pc.col)" class="col-header-comment">{{ headerComment(pc.col) }}</span>
                      <span
                        v-if="getFkForCol(pc.col)"
                        class="fk-col-badge"
                        :title="`外键 -> ${getFkForCol(pc.col)?.referencedTable}.${getFkForCol(pc.col)?.referencedColumn}`"
                      >
                        FK
                      </span>
                      <button
                        class="col-pin-btn active"
                        title="取消固定此列"
                        @click.stop="unpinColumn(pc.col)"
                      >
                        左固
                      </button>
                      <span
                        v-if="sortBadgeMap.has(pc.col)"
                        class="sort-priority-badge"
                        :title="`排序优先级 #${sortBadgeMap.get(pc.col)!.order} (${sortBadgeMap.get(pc.col)!.dir === 'asc' ? '升序' : '降序'})`"
                      >
                        {{ sortBadgeMap.get(pc.col)!.order }}{{ sortBadgeMap.get(pc.col)!.dir === 'asc' ? '↑' : '↓' }}
                      </span>
                      <span
                        class="col-resize-handle col-resizer"
                        title="拖拽调整列宽（双击自适应列宽）"
                        @mousedown.stop.prevent="startColResize($event, pc.col)"
                        @dblclick.stop="autoFitColumnWidth(pc.col)"
                        @click.stop
                      />
                    </th>
                    <th v-if="colWindow.beforeSize > 0" class="virtual-spacer-cell" />
                    <th
                      v-for="rc in renderedColumns"
                      :key="rc.col"
                      :class="{
                        'col-header-selected': selectedHeaderColsSet.has(rc.col),
                        'col-header-in-range': hasMultiCellRange && selectedRangeColsSet.has(rc.col),
                        'col-reordering-src': reorderingCol === rc.col,
                        'col-drop-before': reorderDropTarget?.col === rc.col && reorderDropTarget.position === 'before',
                        'col-drop-after': reorderDropTarget?.col === rc.col && reorderDropTarget.position === 'after',
                      }"
                      :title="headerTitle(rc.col)"
                      @mousedown="onHeaderMouseDown($event, rc.col)"
                      @mouseenter="onHeaderMouseEnter(rc.col)"
                      @mousemove="onHeaderReorderMouseMove($event, rc.col)"
                      @click="onHeaderClick(rc.col, $event)"
                      @contextmenu.prevent.stop="openHeaderContextMenu($event, rc.col)"
                    >
                      <span
                        class="col-drag-handle"
                        title="拖拽调整列顺序（也可按住 Alt 拖拽表头）"
                        @mousedown.stop.prevent="startColReorderDrag($event, rc.col)"
                        @click.stop
                      >
                        ⋮⋮
                      </span>
                      <span v-if="currentResult.primaryKeys.includes(rc.col)" class="tree-kind-tag pk" style="margin-right: 4px">PK</span>
                      <span>{{ rc.col }}</span>
                      <span
                        v-if="currentResult.summary?.maskedColumns?.[rc.col]"
                        class="pill pill-test"
                        style="font-size: 9px; padding: 0 4px; margin-left: 4px"
                        :title="`Pacer 安全脱敏策略: ${currentResult.summary.maskedColumns[rc.col]}`"
                      >
                        脱敏
                      </span>
                      <span v-if="headerComment(rc.col)" class="col-header-comment">{{ headerComment(rc.col) }}</span>
                      <span
                        v-if="getFkForCol(rc.col)"
                        class="fk-col-badge"
                        :title="`外键 -> ${getFkForCol(rc.col)?.referencedTable}.${getFkForCol(rc.col)?.referencedColumn}`"
                      >
                        FK
                      </span>
                      <button
                        class="col-pin-btn"
                        title="固定此列到左侧（右键可选择固定到右侧）"
                        @click.stop="pinColumnLeft(rc.col)"
                      >
                        固定
                      </button>
                      <span
                        v-if="sortBadgeMap.has(rc.col)"
                        class="sort-priority-badge"
                        :title="`排序优先级 #${sortBadgeMap.get(rc.col)!.order} (${sortBadgeMap.get(rc.col)!.dir === 'asc' ? '升序' : '降序'})`"
                      >
                        {{ sortBadgeMap.get(rc.col)!.order }}{{ sortBadgeMap.get(rc.col)!.dir === 'asc' ? '↑' : '↓' }}
                      </span>
                      <span
                        class="col-resize-handle col-resizer"
                        title="拖拽调整列宽（双击自适应列宽）"
                        @mousedown.stop.prevent="startColResize($event, rc.col)"
                        @dblclick.stop="autoFitColumnWidth(rc.col)"
                        @click.stop
                      />
                    </th>
                    <th v-if="colWindow.afterSize > 0" class="virtual-spacer-cell" />
                    <th
                      v-for="(prc, prIdx) in pinnedRightColItems"
                      :key="`prh-${prc.col}`"
                      class="pinned-col-right"
                      :class="{
                        'pinned-col-right-first': prIdx === 0,
                        'col-header-selected': selectedHeaderColsSet.has(prc.col),
                        'col-header-in-range': hasMultiCellRange && selectedRangeColsSet.has(prc.col),
                        'col-reordering-src': reorderingCol === prc.col,
                        'col-drop-before': reorderDropTarget?.col === prc.col && reorderDropTarget.position === 'before',
                        'col-drop-after': reorderDropTarget?.col === prc.col && reorderDropTarget.position === 'after',
                      }"
                      :style="{ right: `${prc.right}px` }"
                      :title="headerTitle(prc.col)"
                      @mousedown="onHeaderMouseDown($event, prc.col)"
                      @mouseenter="onHeaderMouseEnter(prc.col)"
                      @mousemove="onHeaderReorderMouseMove($event, prc.col)"
                      @click="onHeaderClick(prc.col, $event)"
                      @contextmenu.prevent.stop="openHeaderContextMenu($event, prc.col)"
                    >
                      <span
                        class="col-drag-handle"
                        title="拖拽调整列顺序（也可按住 Alt 拖拽表头）"
                        @mousedown.stop.prevent="startColReorderDrag($event, prc.col)"
                        @click.stop
                      >
                        ⋮⋮
                      </span>
                      <span v-if="currentResult.primaryKeys.includes(prc.col)" class="tree-kind-tag pk" style="margin-right: 4px">PK</span>
                      <span>{{ prc.col }}</span>
                      <span
                        v-if="currentResult.summary?.maskedColumns?.[prc.col]"
                        class="pill pill-test"
                        style="font-size: 9px; padding: 0 4px; margin-left: 4px"
                        :title="`Pacer 安全脱敏策略: ${currentResult.summary.maskedColumns[prc.col]}`"
                      >
                        脱敏
                      </span>
                      <span v-if="headerComment(prc.col)" class="col-header-comment">{{ headerComment(prc.col) }}</span>
                      <span
                        v-if="getFkForCol(prc.col)"
                        class="fk-col-badge"
                        :title="`外键 -> ${getFkForCol(prc.col)?.referencedTable}.${getFkForCol(prc.col)?.referencedColumn}`"
                      >
                        FK
                      </span>
                      <button
                        class="col-pin-btn active"
                        title="取消右侧固定此列"
                        @click.stop="unpinColumn(prc.col)"
                      >
                        右固
                      </button>
                      <span
                        v-if="sortBadgeMap.has(prc.col)"
                        class="sort-priority-badge"
                        :title="`排序优先级 #${sortBadgeMap.get(prc.col)!.order} (${sortBadgeMap.get(prc.col)!.dir === 'asc' ? '升序' : '降序'})`"
                      >
                        {{ sortBadgeMap.get(prc.col)!.order }}{{ sortBadgeMap.get(prc.col)!.dir === 'asc' ? '↑' : '↓' }}
                      </span>
                      <span
                        class="col-resize-handle col-resizer"
                        title="拖拽调整列宽（双击自适应列宽）"
                        @mousedown.stop.prevent="startColResize($event, prc.col)"
                        @dblclick.stop="autoFitColumnWidth(prc.col)"
                        @click.stop
                      />
                    </th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-if="displayedRows.length === 0 && (activeDraft?.inserted.length ?? 0) === 0"
                    class="empty-data-row"
                  >
                    <td :colspan="renderedColSpan" class="empty-data-cell">
                      <template v-if="filterText.trim()">
                        <span>当前筛选「{{ filterText }}」下无匹配数据</span>
                        <button
                          class="btn btn-sm"
                          style="margin-left: 8px"
                          @click="filterText = ''"
                        >
                          清除筛选
                        </button>
                      </template>
                      <template v-else>
                        <span>查询结果为空（0 行）— 已保留当前查询字段结构</span>
                        <button
                          v-if="!currentResult.readOnly && !isTargetView"
                          class="btn btn-sm"
                          style="margin-left: 10px"
                          @click="addNewRow"
                        >
                          + 新增一行
                        </button>
                      </template>
                    </td>
                  </tr>

                  <!-- Top Virtual Row Spacer -->
                  <tr v-if="rowWindow.beforeSize > 0" class="virtual-spacer-row">
                    <td :colspan="renderedColSpan" :style="{ height: `${rowWindow.beforeSize}px` }" />
                  </tr>

                  <!-- Virtualized Windowed DB Rows -->
                  <tr
                    v-for="(item, localIdx) in renderedRows"
                    :key="`orig-${item.origIdx}`"
                    class="dg-grid-row"
                    :class="{
                      'row-deleted': isRowDeleted(item.origIdx),
                      'row-selected': selectedRowSet.has(item.origIdx),
                      'watch-row-added': Boolean(currentWatchDiff?.addedIndices.has(item.origIdx)),
                    }"
                  >
                    <td
                      class="row-num sticky-rownum"
                      :class="{ 'row-selected': selectedRowSet.has(item.origIdx) }"
                      title="点击选择整行（Shift 连选，Ctrl/Cmd 多选）"
                      @click="onRowNumClick($event, item.origIdx, rowWindow.start + localIdx)"
                    >
                      {{ rowWindow.start + localIdx + 1 }}
                    </td>
                    <!-- Pinned Left Frozen Columns -->
                    <td
                      v-for="(pc, pIdx) in pinnedColItems"
                      :key="`pc-${pc.col}`"
                      class="pinned-col"
                      :class="[
                        {
                          'pinned-col-last': pIdx === pinnedColItems.length - 1,
                          'num-cell': isNumeric(item.row[pc.col]),
                          'selected-cell': !selectedIsInserted && selectedRowOrigIdx === item.origIdx && selectedColName === pc.col,
                          'watch-cell-changed': Boolean(currentWatchDiff?.changedCells.has(`${item.origIdx}:${pc.col}`)),
                          'cell-dirty': isCellModified(item.origIdx, pc.col),
                          'cell-saved-flash': savedFlashCellKey === `${item.origIdx}:${pc.col}`,
                          'cell-has-databar': showDataBars && Boolean(getCellDataBar(pc.col, item.row[pc.col])),
                        },
                        getCellRangeEdgeClasses(rowWindow.start + localIdx, pc.col),
                        getCellCondFormatClass(item.row, pc.col, item.row[pc.col]),
                      ]"
                      :style="{ left: `${pc.left}px` }"
                      @mousedown="onCellMouseDown($event, item.origIdx, pc.col, rowWindow.start + localIdx)"
                      @mouseenter="onCellMouseEnter($event, item.origIdx, pc.col, rowWindow.start + localIdx)"
                      @dblclick="startEditCell(false, item.origIdx, pc.col, $event)"
                      @contextmenu.prevent.stop="openCellContextMenu($event, item.origIdx, pc.col, rowWindow.start + localIdx)"
                    >
                      <span
                        v-if="showDataBars && getCellDataBar(pc.col, item.row[pc.col])"
                        class="cell-databar-fill"
                        :class="{ 'is-neg': getCellDataBar(pc.col, item.row[pc.col])!.isNegative }"
                        :style="{
                          width: `${getCellDataBar(pc.col, item.row[pc.col])!.widthPct}%`,
                          opacity: getCellDataBar(pc.col, item.row[pc.col])!.intensity,
                        }"
                      />
                      <div class="cell-value-wrap">
                        <span v-if="item.row[pc.col] === null || item.row[pc.col] === undefined" class="null-pill">
                          &lt;NULL&gt;
                        </span>
                        <span v-else-if="item.row[pc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">
                          &lt;DEFAULT&gt;
                        </span>
                        <span
                          v-else-if="showWhitespaceMode && getCellWhitespace(item.row[pc.col])?.isEmptyString"
                          class="empty-str-pill"
                          title="空字符串（非 NULL）"
                        >
                          "" 空串
                        </span>
                        <span v-else class="cell-main-content">
                          <span
                            v-if="showWhitespaceMode && getCellWhitespace(item.row[pc.col])?.hasAnyAnomaly"
                            class="ws-visible-text"
                            :title="formatWhitespaceHint(getCellWhitespace(item.row[pc.col])!)"
                          >
                            {{ getCellWhitespace(item.row[pc.col])!.visualPreview }}
                          </span>
                          <span v-else>{{ formatCell(item.row[pc.col]) }}</span>
                          <span
                            v-if="getEnumLabelForCell(pc.col, item.row[pc.col])"
                            class="enum-dict-pill"
                            :title="`字典译文: ${getEnumLabelForCell(pc.col, item.row[pc.col])}`"
                          >
                            {{ getEnumLabelForCell(pc.col, item.row[pc.col]) }}
                          </span>
                        </span>
                        <button
                          v-if="
                            getFkForCol(pc.col) &&
                            item.row[pc.col] !== null &&
                            item.row[pc.col] !== undefined
                          "
                          class="cell-fk-jump-btn"
                          :title="`跳转到 ${getFkForCol(pc.col)?.referencedTable}.${getFkForCol(pc.col)?.referencedColumn}`"
                          @click.stop="emit('jump-foreign-key', currentResult, getFkForCol(pc.col)!, item.row[pc.col])"
                        >
                          跳转
                        </button>
                      </div>
                      <span
                        v-if="isFillHandleAnchorCell(rowWindow.start + localIdx, pc.col)"
                        class="cell-fill-handle"
                        title="拖拽填充柄向下或向右快速填充数据"
                        @mousedown.stop.prevent="startFillHandleMouseDown($event)"
                        @dblclick.stop
                      />
                    </td>
                    <td v-if="colWindow.beforeSize > 0" class="virtual-spacer-cell" />
                    <td
                      v-for="rc in renderedColumns"
                      :key="rc.col"
                      :class="[
                        {
                          'num-cell': isNumeric(item.row[rc.col]),
                          'selected-cell': !selectedIsInserted && selectedRowOrigIdx === item.origIdx && selectedColName === rc.col,
                          'watch-cell-changed': Boolean(currentWatchDiff?.changedCells.has(`${item.origIdx}:${rc.col}`)),
                          'cell-dirty': isCellModified(item.origIdx, rc.col),
                          'cell-saved-flash': savedFlashCellKey === `${item.origIdx}:${rc.col}`,
                          'cell-has-databar': showDataBars && Boolean(getCellDataBar(rc.col, item.row[rc.col])),
                        },
                        getCellRangeEdgeClasses(rowWindow.start + localIdx, rc.col),
                        getCellCondFormatClass(item.row, rc.col, item.row[rc.col]),
                      ]"
                      @mousedown="onCellMouseDown($event, item.origIdx, rc.col, rowWindow.start + localIdx)"
                      @mouseenter="onCellMouseEnter($event, item.origIdx, rc.col, rowWindow.start + localIdx)"
                      @dblclick="startEditCell(false, item.origIdx, rc.col, $event)"
                      @contextmenu.prevent.stop="openCellContextMenu($event, item.origIdx, rc.col, rowWindow.start + localIdx)"
                    >
                      <span
                        v-if="showDataBars && getCellDataBar(rc.col, item.row[rc.col])"
                        class="cell-databar-fill"
                        :class="{ 'is-neg': getCellDataBar(rc.col, item.row[rc.col])!.isNegative }"
                        :style="{
                          width: `${getCellDataBar(rc.col, item.row[rc.col])!.widthPct}%`,
                          opacity: getCellDataBar(rc.col, item.row[rc.col])!.intensity,
                        }"
                      />
                      <div class="cell-value-wrap">
                        <span v-if="item.row[rc.col] === null || item.row[rc.col] === undefined" class="null-pill">
                          &lt;NULL&gt;
                        </span>
                        <span v-else-if="item.row[rc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">
                          &lt;DEFAULT&gt;
                        </span>
                        <span
                          v-else-if="showWhitespaceMode && getCellWhitespace(item.row[rc.col])?.isEmptyString"
                          class="empty-str-pill"
                          title="空字符串（非 NULL）"
                        >
                          "" 空串
                        </span>
                        <span v-else class="cell-main-content">
                          <span
                            v-if="showWhitespaceMode && getCellWhitespace(item.row[rc.col])?.hasAnyAnomaly"
                            class="ws-visible-text"
                            :title="formatWhitespaceHint(getCellWhitespace(item.row[rc.col])!)"
                          >
                            {{ getCellWhitespace(item.row[rc.col])!.visualPreview }}
                          </span>
                          <span v-else>{{ formatCell(item.row[rc.col]) }}</span>
                          <span
                            v-if="getEnumLabelForCell(rc.col, item.row[rc.col])"
                            class="enum-dict-pill"
                            :title="`字典译文: ${getEnumLabelForCell(rc.col, item.row[rc.col])}`"
                          >
                            {{ getEnumLabelForCell(rc.col, item.row[rc.col]) }}
                          </span>
                        </span>
                        <button
                          v-if="
                            getFkForCol(rc.col) &&
                            item.row[rc.col] !== null &&
                            item.row[rc.col] !== undefined
                          "
                          class="cell-fk-jump-btn"
                          :title="`跳转到 ${getFkForCol(rc.col)?.referencedTable}.${getFkForCol(rc.col)?.referencedColumn}`"
                          @click.stop="emit('jump-foreign-key', currentResult, getFkForCol(rc.col)!, item.row[rc.col])"
                        >
                          跳转
                        </button>
                      </div>
                      <span
                        v-if="isFillHandleAnchorCell(rowWindow.start + localIdx, rc.col)"
                        class="cell-fill-handle"
                        title="拖拽填充柄向下或向右快速填充数据"
                        @mousedown.stop.prevent="startFillHandleMouseDown($event)"
                        @dblclick.stop
                      />
                    </td>
                    <td v-if="colWindow.afterSize > 0" class="virtual-spacer-cell" />
                    <!-- Pinned Right Frozen Columns -->
                    <td
                      v-for="(prc, prIdx) in pinnedRightColItems"
                      :key="`prc-${prc.col}`"
                      class="pinned-col-right"
                      :class="[
                        {
                          'pinned-col-right-first': prIdx === 0,
                          'num-cell': isNumeric(item.row[prc.col]),
                          'selected-cell': !selectedIsInserted && selectedRowOrigIdx === item.origIdx && selectedColName === prc.col,
                          'watch-cell-changed': Boolean(currentWatchDiff?.changedCells.has(`${item.origIdx}:${prc.col}`)),
                          'cell-dirty': isCellModified(item.origIdx, prc.col),
                          'cell-saved-flash': savedFlashCellKey === `${item.origIdx}:${prc.col}`,
                          'cell-has-databar': showDataBars && Boolean(getCellDataBar(prc.col, item.row[prc.col])),
                        },
                        getCellRangeEdgeClasses(rowWindow.start + localIdx, prc.col),
                        getCellCondFormatClass(item.row, prc.col, item.row[prc.col]),
                      ]"
                      :style="{ right: `${prc.right}px` }"
                      @mousedown="onCellMouseDown($event, item.origIdx, prc.col, rowWindow.start + localIdx)"
                      @mouseenter="onCellMouseEnter($event, item.origIdx, prc.col, rowWindow.start + localIdx)"
                      @dblclick="startEditCell(false, item.origIdx, prc.col, $event)"
                      @contextmenu.prevent.stop="openCellContextMenu($event, item.origIdx, prc.col, rowWindow.start + localIdx)"
                    >
                      <span
                        v-if="showDataBars && getCellDataBar(prc.col, item.row[prc.col])"
                        class="cell-databar-fill"
                        :class="{ 'is-neg': getCellDataBar(prc.col, item.row[prc.col])!.isNegative }"
                        :style="{
                          width: `${getCellDataBar(prc.col, item.row[prc.col])!.widthPct}%`,
                          opacity: getCellDataBar(prc.col, item.row[prc.col])!.intensity,
                        }"
                      />
                      <div class="cell-value-wrap">
                        <span v-if="item.row[prc.col] === null || item.row[prc.col] === undefined" class="null-pill">
                          &lt;NULL&gt;
                        </span>
                        <span v-else-if="item.row[prc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">
                          &lt;DEFAULT&gt;
                        </span>
                        <span
                          v-else-if="showWhitespaceMode && getCellWhitespace(item.row[prc.col])?.isEmptyString"
                          class="empty-str-pill"
                          title="空字符串（非 NULL）"
                        >
                          "" 空串
                        </span>
                        <span v-else class="cell-main-content">
                          <span
                            v-if="showWhitespaceMode && getCellWhitespace(item.row[prc.col])?.hasAnyAnomaly"
                            class="ws-visible-text"
                            :title="formatWhitespaceHint(getCellWhitespace(item.row[prc.col])!)"
                          >
                            {{ getCellWhitespace(item.row[prc.col])!.visualPreview }}
                          </span>
                          <span v-else>{{ formatCell(item.row[prc.col]) }}</span>
                          <span
                            v-if="getEnumLabelForCell(prc.col, item.row[prc.col])"
                            class="enum-dict-pill"
                            :title="`字典译文: ${getEnumLabelForCell(prc.col, item.row[prc.col])}`"
                          >
                            {{ getEnumLabelForCell(prc.col, item.row[prc.col]) }}
                          </span>
                        </span>
                        <button
                          v-if="
                            getFkForCol(prc.col) &&
                            item.row[prc.col] !== null &&
                            item.row[prc.col] !== undefined
                          "
                          class="cell-fk-jump-btn"
                          :title="`跳转到 ${getFkForCol(prc.col)?.referencedTable}.${getFkForCol(prc.col)?.referencedColumn}`"
                          @click.stop="emit('jump-foreign-key', currentResult, getFkForCol(prc.col)!, item.row[prc.col])"
                        >
                          跳转
                        </button>
                      </div>
                      <span
                        v-if="isFillHandleAnchorCell(rowWindow.start + localIdx, prc.col)"
                        class="cell-fill-handle"
                        title="拖拽填充柄向下或向右快速填充数据"
                        @mousedown.stop.prevent="startFillHandleMouseDown($event)"
                        @dblclick.stop
                      />
                    </td>
                  </tr>

                  <!-- Bottom Virtual Row Spacer -->
                  <tr v-if="rowWindow.afterSize > 0" class="virtual-spacer-row">
                    <td :colspan="renderedColSpan" :style="{ height: `${rowWindow.afterSize}px` }" />
                  </tr>

                  <!-- Newly Inserted Rows -->
                  <tr
                    v-for="(insRow, insIdx) in activeDraft?.inserted ?? []"
                    :key="`ins-${insIdx}`"
                    class="dg-grid-row row-inserted"
                  >
                    <td class="row-num sticky-rownum" title="待新增行">+{{ insIdx + 1 }}</td>
                    <td
                      v-for="(pc, pIdx) in pinnedColItems"
                      :key="`pins-${pc.col}`"
                      class="pinned-col"
                      :class="{
                        'pinned-col-last': pIdx === pinnedColItems.length - 1,
                        'selected-cell': selectedIsInserted && selectedRowOrigIdx === insIdx && selectedColName === pc.col,
                      }"
                      :style="{ left: `${pc.left}px` }"
                      @click="selectCell(true, insIdx, pc.col)"
                      @dblclick="startEditCell(true, insIdx, pc.col, $event)"
                    >
                      <span v-if="insRow[pc.col] === null" class="null-pill">&lt;NULL&gt;</span>
                      <span v-else-if="insRow[pc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">&lt;DEFAULT&gt;</span>
                      <span v-else-if="insRow[pc.col] === ''" style="color: var(--text-muted); font-style: italic">
                        &lt;双击填写&gt;
                      </span>
                      <span v-else>{{ formatCell(insRow[pc.col]) }}</span>
                    </td>
                    <td v-if="colWindow.beforeSize > 0" class="virtual-spacer-cell" />
                    <td
                      v-for="rc in renderedColumns"
                      :key="rc.col"
                      :class="{
                        'selected-cell': selectedIsInserted && selectedRowOrigIdx === insIdx && selectedColName === rc.col,
                      }"
                      @click="selectCell(true, insIdx, rc.col)"
                      @dblclick="startEditCell(true, insIdx, rc.col, $event)"
                    >
                      <span v-if="insRow[rc.col] === null" class="null-pill">&lt;NULL&gt;</span>
                      <span v-else-if="insRow[rc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">&lt;DEFAULT&gt;</span>
                      <span v-else-if="insRow[rc.col] === ''" style="color: var(--text-muted); font-style: italic">
                        &lt;双击填写&gt;
                      </span>
                      <span v-else>{{ formatCell(insRow[rc.col]) }}</span>
                    </td>
                    <td v-if="colWindow.afterSize > 0" class="virtual-spacer-cell" />
                    <td
                      v-for="(prc, prIdx) in pinnedRightColItems"
                      :key="`prins-${prc.col}`"
                      class="pinned-col-right"
                      :class="{
                        'pinned-col-right-first': prIdx === 0,
                        'selected-cell': selectedIsInserted && selectedRowOrigIdx === insIdx && selectedColName === prc.col,
                      }"
                      :style="{ right: `${prc.right}px` }"
                      @click="selectCell(true, insIdx, prc.col)"
                      @dblclick="startEditCell(true, insIdx, prc.col, $event)"
                    >
                      <span v-if="insRow[prc.col] === null" class="null-pill">&lt;NULL&gt;</span>
                      <span v-else-if="insRow[prc.col] === SQL_DEFAULT_SENTINEL" class="default-val-pill">&lt;DEFAULT&gt;</span>
                      <span v-else-if="insRow[prc.col] === ''" style="color: var(--text-muted); font-style: italic">
                        &lt;双击填写&gt;
                      </span>
                      <span v-else>{{ formatCell(insRow[prc.col]) }}</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Master-Detail Related Rows FK Drill-Down Split Panel (Static Extracted Component) -->
            <RelatedRowsMasterDetailPane
              :visible="masterDetailOpen"
              :profile-id="currentResult.profileId"
              :db-name="currentResult.dbName"
              :table-name="effectiveTargetTable || currentResult.sourceTable || ''"
              :engine-key="currentResult.engineKey"
              :master-row="activeMasterRowObj"
              :master-row-index="selectedRowOrigIdx"
              :virtual-fk-rules="virtualFkRules"
              :initial-direction="masterDetailDirection"
              @close="masterDetailOpen = false"
              @open-virtual-fk-modal="openVirtualFkModal"
              @open-link-as-tab="handleOpenRelatedDrillLinkAsTab"
              @notify="(m, l) => emit('notify', m, l)"
            />
            </div>

            <!-- Interactive Value Viewer & Long-Text Editor -->
            <div v-if="showValueViewer" class="value-viewer">
              <div class="tw-header">
                <span style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                  {{ selectedColName || t('valueViewer') }}
                </span>
                <div style="display: flex; gap: 3px; flex-shrink: 0">
                  <button
                    class="icon-btn compact"
                    title="格式化为多行缩进 JSON"
                    @click="formatValueViewerJson(true)"
                  >
                    格式化
                  </button>
                  <button
                    class="icon-btn compact"
                    title="压缩为单行 JSON"
                    @click="formatValueViewerJson(false)"
                  >
                    压缩
                  </button>
                  <button
                    class="icon-btn compact"
                    @click="copyText(valueViewerDraft || '<NULL>')"
                  >
                    {{ t('btnCopy') }}
                  </button>
                </div>
              </div>
              <div class="viewer-decoder-tabs">
                <button class="viewer-decoder-tab" :class="{ active: viewerDecoderTab === 'raw' }" @click="viewerDecoderTab = 'raw'">原文/JSON</button>
                <button class="viewer-decoder-tab" :class="{ active: viewerDecoderTab === 'base64' }" @click="viewerDecoderTab = 'base64'">Base64</button>
                <button class="viewer-decoder-tab" :class="{ active: viewerDecoderTab === 'url' }" @click="viewerDecoderTab = 'url'">URL</button>
                <button class="viewer-decoder-tab" :class="{ active: viewerDecoderTab === 'jwt' }" @click="viewerDecoderTab = 'jwt'">JWT</button>
                <button class="viewer-decoder-tab" :class="{ active: viewerDecoderTab === 'hex' }" @click="viewerDecoderTab = 'hex'">Hex</button>
                <button
                  class="viewer-decoder-tab"
                  :class="{ active: viewerDecoderTab === 'image' }"
                  @click="viewerDecoderTab = 'image'"
                >
                  图片{{ decodedImageUri ? ' ●' : '' }}
                </button>
              </div>
              <div
                v-if="inspectedTimestampHint"
                style="
                  padding: 4px 8px;
                  font-size: 11px;
                  background: var(--accent-soft);
                  color: var(--accent);
                  border-bottom: 1px solid var(--border-subtle);
                  font-family: var(--font-mono);
                "
              >
                时间解析：{{ inspectedTimestampHint }}
              </div>
              <textarea
                v-if="viewerDecoderTab === 'raw'"
                v-model="valueViewerDraft"
                class="field"
                style="
                  flex: 1;
                  border: none;
                  border-radius: 0;
                  font-family: var(--font-mono);
                  font-size: 12px;
                  resize: none;
                "
                :readonly="currentResult.readOnly || isTargetView"
                placeholder="点击任意单元格查看/编辑完整内容或 JSON..."
              />
              <div v-else-if="viewerDecoderTab === 'base64'" class="viewer-decoder-body">
                <div v-if="!decodedBase64Result.ok" style="color: var(--prod)">Base64 解析失败: {{ decodedBase64Result.error }}</div>
                <pre v-else>{{ decodedBase64Result.text || '(空)' }}</pre>
              </div>
              <div v-else-if="viewerDecoderTab === 'url'" class="viewer-decoder-body">
                <div v-if="!decodedUrlResult.ok" style="color: var(--prod)">URL 解码失败: {{ decodedUrlResult.error }}</div>
                <pre v-else>{{ decodedUrlResult.text || '(空)' }}</pre>
              </div>
              <div v-else-if="viewerDecoderTab === 'jwt'" class="viewer-decoder-body">
                <div v-if="!decodedJwtResult.valid" style="color: var(--text-secondary)">当前内容不是标准 3 段式 JWT Token</div>
                <template v-else>
                  <div v-if="decodedJwtResult.expHint" style="color: var(--accent); margin-bottom: 6px">过期时间: {{ decodedJwtResult.expHint }}</div>
                  <div style="font-weight: 600; margin-bottom: 2px">Header</div>
                  <pre>{{ decodedJwtResult.header }}</pre>
                  <div style="font-weight: 600; margin: 6px 0 2px">Payload</div>
                  <pre>{{ decodedJwtResult.payload }}</pre>
                </template>
              </div>
              <div v-else-if="viewerDecoderTab === 'hex'" class="viewer-decoder-body">
                <div v-if="decodedHexResult.ok" style="margin-bottom: 6px; color: var(--accent)">
                  UTF-8: {{ decodedHexResult.text }}
                </div>
                <pre>{{ decodedHexDumpText || '(空)' }}</pre>
              </div>
              <div v-else-if="viewerDecoderTab === 'image'" class="viewer-decoder-body" style="display: flex; align-items: center; justify-content: center">
                <img v-if="decodedImageUri" :src="decodedImageUri" class="viewer-img-preview" alt="单元格图片预览" />
                <span v-else style="color: var(--text-secondary)">未检测到 Data URI 或 PNG/JPEG/GIF/WebP 十六进制图片头</span>
              </div>
              <div
                v-if="!currentResult.readOnly && !isTargetView && selectedColName && viewerDecoderTab === 'raw'"
                style="
                  display: flex;
                  justify-content: flex-end;
                  gap: 6px;
                  padding: 6px 8px;
                  border-top: 1px solid var(--border);
                "
              >
                <button class="btn btn-sm" @click="applyValueViewerEdit(true)">
                  {{ instantEditExecute && !selectedIsInserted ? '设为 NULL 并执行' : t('setNull') }}
                </button>
                <button class="btn btn-sm btn-primary" @click="applyValueViewerEdit(false)">
                  {{ instantEditExecute && !selectedIsInserted ? '应用并执行 SQL' : '应用修改到暂存' }}
                </button>
              </div>
              <div
                v-else-if="isTargetView && selectedColName && viewerDecoderTab === 'raw'"
                style="
                  padding: 6px 10px;
                  font-size: 11.5px;
                  color: var(--text-secondary);
                  border-top: 1px solid var(--border);
                "
              >
                当前为数据库视图，仅可查看与复制，不能修改数据
              </div>
            </div>
            <CellPreviewDrawer
              :visible="showCellPreviewDrawer"
              :column-name="selectedColName"
              :column-type="selectedColumnType"
              :column-comment="selectedColumnComment"
              :enum-label="selectedColumnEnumLabel"
              :value="inspectedRawValue"
              :row="selectedRowObject"
              :row-values="activeDrawerRowValues"
              :row-index="currentDrawerRowPos"
              :total-rows="displayedRows.length"
              :columns="currentResult.columns"
              :columns-meta="drawerColumnsMeta"
              :table-name="currentResult.sourceTable"
              :engine-key="currentResult.engineKey"
              :editable="!currentResult.readOnly && !isTargetView"
              :dirty-columns="selectedRowDirtyColumns"
              @close="showCellPreviewDrawer = false"
              @notify="(m) => emit('notify', m)"
              @edit-record-cell="handleDrawerEditRecordCell"
              @step-record-row="stepTransposeRow"
              @upload-cell-binary="handleDrawerUploadCellBinary"
            />
          </div>

          <EditCommitBar
            :dirty-row-count="optimisticEditStats.dirtyRows"
            :dirty-cell-count="optimisticEditStats.dirtyCells"
            :sql-preview-lines="optimisticSqlPreviewLines"
            :conflicts="optimisticConflicts"
            :committing="optimisticEditStats.committing"
            :can-edit="canUseOptimisticCommit"
            :table-name="currentResult.sourceTable"
            :env="currentResult.profileEnv"
            @commit="handleOptimisticCommit"
            @revert-all="handleOptimisticRevertAll"
            @copy-sql="handleOptimisticCopySql"
          />

          <!-- Server Pagination + Instant Column & Selection Summary Stats Bar -->
          <div v-if="columnStats || rangeSelectionStats || currentResult.sourceTable" class="grid-stats-bar">
            <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
              <template v-if="rangeSelectionStats">
                <span class="pill pill-neutral">
                  选区 {{ rangeSelectionStats.rowsCount }}×{{ rangeSelectionStats.colsCount }} ({{ rangeSelectionStats.totalCells }} 格)
                </span>
                <span>非空: <strong>{{ rangeSelectionStats.nonNullCount }}</strong></span>
                <span>去重: <strong>{{ rangeSelectionStats.distinctCount }}</strong></span>
                <template v-if="rangeSelectionStats.numCount > 0">
                  <span>数值: <strong>{{ rangeSelectionStats.numCount }}</strong></span>
                  <span>SUM: <strong>{{ rangeSelectionStats.sum }}</strong></span>
                  <span>AVG: <strong>{{ rangeSelectionStats.avg }}</strong></span>
                  <span>MEDIAN: <strong>{{ rangeSelectionStats.median }}</strong></span>
                  <span>MIN: <strong>{{ rangeSelectionStats.min }}</strong></span>
                  <span>MAX: <strong>{{ rangeSelectionStats.max }}</strong></span>
                </template>
              </template>
              <template v-if="columnStats">
                <span>
                  列统计 <strong style="color: var(--text-primary); font-family: var(--font-mono)">{{ columnStats.column }}</strong>
                  <span v-if="columnStats.sampled" style="opacity: 0.72; margin-left: 4px">(抽样 10,000 行)</span>
                </span>
                <span>行: <strong>{{ columnStats.total }}</strong></span>
                <span>非空: <strong>{{ columnStats.nonNull }}</strong></span>
                <span>去重: <strong>{{ columnStats.distinct }}</strong></span>
                <template v-if="columnStats.isNumeric">
                  <span>SUM: <strong>{{ columnStats.sum }}</strong></span>
                  <span>AVG: <strong>{{ columnStats.avg }}</strong></span>
                  <span>MIN: <strong>{{ columnStats.min }}</strong></span>
                  <span>MAX: <strong>{{ columnStats.max }}</strong></span>
                </template>
              </template>
            </div>
            <div v-if="currentResult.sourceTable" class="grid-pagination-bar">
              <span>每页</span>
              <select
                :value="currentResult.pageSize ?? 100"
                class="field"
                style="width: auto; padding: 1px 5px; font-size: 11px"
                :disabled="executing"
                @change="submitServerQuery(0, Number(($event.target as HTMLSelectElement).value) || 100)"
              >
                <option :value="50">50</option>
                <option :value="100">100</option>
                <option :value="200">200</option>
                <option :value="500">500</option>
                <option :value="1000">1000</option>
              </select>
              <button
                class="icon-btn compact"
                :disabled="executing || (currentResult.pageIndex ?? 0) <= 0"
                @click="submitServerQuery((currentResult.pageIndex ?? 0) - 1)"
              >
                ◀ 上一页
              </button>
              <span style="font-family: var(--font-mono)">
                第 {{ (currentResult.pageIndex ?? 0) + 1 }} 页
              </span>
              <button
                class="icon-btn compact"
                :disabled="executing || currentResult.rows.length < (currentResult.pageSize ?? 100)"
                @click="submitServerQuery((currentResult.pageIndex ?? 0) + 1)"
              >
                下一页 ▶
              </button>
              <button
                v-if="currentResult.totalRowCount == null"
                class="icon-btn compact"
                :disabled="executing"
                title="执行 SELECT COUNT(*) 获取精确总行数"
                @click="emit('server-count-rows', currentResult)"
              >
                统计总行数
              </button>
              <span v-else class="pill pill-neutral">
                共 {{ currentResult.totalRowCount.toLocaleString() }} 条
              </span>
            </div>
            <span v-else style="opacity: 0.78">提示：拖拽单元格框选区域批量修改 · 右键列名可复制完整列名 · 点击列名排序</span>
          </div>
        </template>
      </template>

      <template #aux-tabs>
        <GridServiceAuxTabs
          ref="auxTabsRef"
          :active-service-tab="activeServiceTab"
          :minimized="minimized"
          :executing="executing"
          :projects="projects"
          :connections="connections"
          :active-profile-name="activeProfileName"
          :active-db-name="activeDbName"
          :console-logs="consoleLogs"
          :ddl-text="ddlText"
          :ddl-title="ddlTitle"
          :history-entries="historyEntries"
          :ast-analysis="astAnalysis"
          :current-engine-key="currentResult?.engineKey"
          :current-db-name="currentResult?.dbName"
          @clear-console-logs="(pid) => emit('clear-console-logs', pid)"
          @run-console-sql="(sql) => emit('run-console-sql', sql)"
          @send-sql-to-editor="(sql) => emit('send-sql-to-editor', sql)"
          @jump-to-editor-range="(payload) => emit('jump-to-editor-range', payload)"
          @load-history-sql="(entry) => emit('load-history-sql', entry)"
          @toggle-history-pin="(entry) => emit('toggle-history-pin', entry)"
          @delete-history-entry="(entry) => emit('delete-history-entry', entry)"
          @rerun-history-sql="(entry) => emit('rerun-history-sql', entry)"
          @archive-history-sql="(entry, proj) => emit('archive-history-sql', entry, proj)"
          @update:error-log-count="setErrorLogCount"
          @notify="(m, l) => emit('notify', m, l)"
        />
      </template>
    </GridToolbarStrip>

    <!-- Result Grid Column Header Right-Click Context Menu -->
    <div
      v-if="!minimized && headerCtxMenu.visible && currentResult"
      role="menu"
      aria-label="列标题操作菜单"
      class="context-menu"
      :style="{ left: `${headerCtxMenu.x}px`, top: `${headerCtxMenu.y}px`, zIndex: 98 }"
      @click.stop
    >
      <div class="context-menu-header" :title="headerCtxMenu.col">
        {{ headerCtxMenu.col }}
      </div>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          copyColumnNames([headerCtxMenu.col], 'plain');
        "
      >
        <span>复制列名</span>
      </button>
      <template v-if="headerCtxTargetCols.length > 1">
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            headerCtxMenu.visible = false;
            copyColumnNames(headerCtxTargetCols, 'comma');
          "
        >
          <span>复制已选 {{ headerCtxTargetCols.length }} 个列名（逗号分隔）</span>
        </button>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            headerCtxMenu.visible = false;
            copyColumnNames(headerCtxTargetCols, 'lines');
          "
        >
          <span>复制已选 {{ headerCtxTargetCols.length }} 个列名（逐行）</span>
        </button>
      </template>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          copyColumnNames(headerCtxTargetCols, 'quoted');
        "
      >
        <span>
          复制为 SQL 引号列名{{ headerCtxTargetCols.length > 1 ? ` (${headerCtxTargetCols.length})` : '' }}
        </span>
      </button>
      <button
        v-if="effectiveTargetTable"
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          copyColumnNames(headerCtxTargetCols, 'qualified');
        "
      >
        <span>
          复制带表名列名 ({{ effectiveTargetTable }}.{{ headerCtxMenu.col }})
        </span>
      </button>
      <div class="dropdown-sep" />
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          selectWholeColumnRange(headerCtxMenu.col);
        "
      >
        <span>选中整列数据（本页 {{ displayedRows.length }} 行）</span>
      </button>
      <button
        v-if="!currentResult.readOnly && !isTargetView && hasEditablePageRows"
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          openBatchColumnEdit({
            col: headerCtxTargetCols.length > 1 ? undefined : headerCtxMenu.col,
            scope: hasMultiCellRange && selectedRangeColsSet.has(headerCtxMenu.col) ? 'range' : 'page',
          });
        "
      >
        <span>
          {{
            hasMultiCellRange && selectedRangeColsSet.has(headerCtxMenu.col)
              ? `批量修改选区列数据 (${rangeSelectionStats?.rowsCount ?? 0} 行)...`
              : `批量修改列 [${headerCtxMenu.col}] 数据...`
          }}
        </span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          selectedColName = headerCtxMenu.col;
          cellCtxMenu.col = headerCtxMenu.col;
          doCopyColumnLines();
        "
      >
        <span>复制整列值（逐行）</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          selectedColName = headerCtxMenu.col;
          doCopyColumnInSql();
        "
      >
        <span>复制整列为 IN (...)</span>
      </button>
      <div class="dropdown-sep" />
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          setSingleSort(headerCtxMenu.col, 'asc');
          headerCtxMenu.visible = false;
        "
      >
        <span>按此列升序排序 (↑)</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          setSingleSort(headerCtxMenu.col, 'desc');
          headerCtxMenu.visible = false;
        "
      >
        <span>按此列降序排序 (↓)</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          appendOrToggleMultiSort(headerCtxMenu.col);
          headerCtxMenu.visible = false;
        "
      >
        <span>追加 / 切换多列优先排序 (Shift+点击)</span>
      </button>
      <button
        v-if="sortSpecs.length > 0"
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          clearAllSorts();
          headerCtxMenu.visible = false;
        "
      >
        <span>清除全部排序 ({{ sortSpecs.length }})</span>
      </button>
      <template v-if="currentResult.sourceTable">
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            applyServerOrderByColumn(headerCtxMenu.col, 'ASC');
            headerCtxMenu.visible = false;
          "
        >
          <span>服务端 ORDER BY 升序重查</span>
        </button>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            applyServerOrderByColumn(headerCtxMenu.col, 'DESC');
            headerCtxMenu.visible = false;
          "
        >
          <span>服务端 ORDER BY 降序重查</span>
        </button>
      </template>
      <div class="dropdown-sep" />
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          pinColumnLeft(headerCtxMenu.col);
        "
      >
        <span>{{ pinnedColumnsSet.has(headerCtxMenu.col) ? '✓ 已固定到左侧' : '固定到左侧' }}</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          pinColumnRight(headerCtxMenu.col);
        "
      >
        <span>{{ pinnedRightColumnsSet.has(headerCtxMenu.col) ? '✓ 已固定到右侧' : '固定到右侧' }}</span>
      </button>
      <button
        v-if="pinnedColumnsSet.has(headerCtxMenu.col) || pinnedRightColumnsSet.has(headerCtxMenu.col)"
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          unpinColumn(headerCtxMenu.col);
        "
      >
        <span>取消固定</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          hideSpecificColumn(headerCtxMenu.col);
        "
      >
        <span>隐藏此列</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          autoFitColumnWidth(headerCtxMenu.col);
        "
      >
        <span>自适应此列宽度（双击右边框）</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          autoFitAllColumns();
        "
      >
        <span>自适应全部列宽</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          resetColWidth(headerCtxMenu.col);
        "
      >
        <span>恢复自动列宽</span>
      </button>
      <button
        v-if="hasCustomColumnOrder"
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          resetColumnOrder();
        "
      >
        <span>恢复默认列顺序</span>
      </button>
      <div class="dropdown-sep" />
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          headerCtxMenu.visible = false;
          openVirtualFkModal();
        "
      >
        <span>配置虚拟外键 / 枚举字典...</span>
      </button>
    </div>

    <!-- Result Grid Cell Right-Click Context Menu -->
    <div
      v-if="!minimized && cellCtxMenu.visible && currentResult"
      role="menu"
      aria-label="单元格操作菜单"
      class="context-menu"
      :style="{ left: `${cellCtxMenu.x}px`, top: `${cellCtxMenu.y}px`, zIndex: 96 }"
      @click.stop
    >
      <template v-if="hasMultiCellRange && rangeSelectionStats">
        <div class="context-menu-header">
          已选区域：{{ rangeSelectionStats.rowsCount }} 行 × {{ rangeSelectionStats.colsCount }} 列（{{ rangeSelectionStats.totalCells }} 格）
        </div>
        <template v-if="!currentResult.readOnly && !isTargetView">
          <button
            type="button"
            role="menuitem"
            class="dropdown-item"
            @click="
              cellCtxMenu.visible = false;
              openBatchColumnEdit({
                scope: 'range',
                value:
                  getContextCellRaw() === null || getContextCellRaw() === undefined
                    ? ''
                    : String(getContextCellRaw()),
                setNull: getContextCellRaw() === null || getContextCellRaw() === undefined,
              });
            "
          >
            <span>批量修改选区列数据（{{ rangeSelectionStats.rowsCount }}×{{ rangeSelectionStats.colsCount }}）...</span>
          </button>
          <button
            type="button"
            role="menuitem"
            class="dropdown-item"
            @click="
              cellCtxMenu.visible = false;
              setSelectedRangeNull();
            "
          >
            <span>将选区 {{ rangeSelectionStats.totalCells }} 格设为 NULL</span>
          </button>
          <button
            v-if="rangeSelectionStats.rowsCount > 1"
            type="button"
            role="menuitem"
            class="dropdown-item"
            @click="
              cellCtxMenu.visible = false;
              applyFillDown();
            "
          >
            <span>向下填充选区（按首行值 · Ctrl+D）</span>
          </button>
          <button
            v-if="rangeSelectionStats.colsCount > 1"
            type="button"
            role="menuitem"
            class="dropdown-item"
            @click="
              cellCtxMenu.visible = false;
              applyFillRight();
            "
          >
            <span>向右填充选区（按首列值 · Ctrl+R）</span>
          </button>
        </template>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            copyGridSelection(false);
          "
        >
          <span>复制选区数据 (TSV)</span>
        </button>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            copyGridSelection(true);
          "
        >
          <span>复制选区数据（含列名）</span>
        </button>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            copyColumnNames(selectedRangeColumns, selectedRangeColumns.length === 1 ? 'plain' : 'comma');
          "
        >
          <span>复制选区列名 ({{ selectedRangeColumns.length }})</span>
        </button>
        <div class="dropdown-sep" />
      </template>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          copyText(formatCell(getContextCellRaw()));
        "
      >
        <span>复制单元格值</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          copyColumnNames([cellCtxMenu.col], 'plain');
        "
      >
        <span>复制列名 [{{ cellCtxMenu.col }}]</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          copyContextCellPrettyJson();
        "
      >
        <span>格式化复制为 JSON</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          filterText = formatCell(getContextCellRaw());
        "
      >
        <span>按此值快速筛选</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          copyContextCellWhere();
        "
      >
        <span>复制为 SQL WHERE 条件</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          doCopyColumnLines();
        "
      >
        <span>复制整列值（逐行）</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          doCopyColumnInSql();
        "
      >
        <span>复制整列为 IN (...)</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          hideSpecificColumn(cellCtxMenu.col);
        "
      >
        <span>隐藏当前列 [{{ cellCtxMenu.col }}]</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          pinColumnLeft(cellCtxMenu.col);
        "
      >
        <span>固定列 [{{ cellCtxMenu.col }}] 到左侧</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          pinColumnRight(cellCtxMenu.col);
        "
      >
        <span>固定列 [{{ cellCtxMenu.col }}] 到右侧</span>
      </button>
      <button
        v-if="pinnedColumnsSet.has(cellCtxMenu.col) || pinnedRightColumnsSet.has(cellCtxMenu.col)"
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          unpinColumn(cellCtxMenu.col);
        "
      >
        <span>取消固定列 [{{ cellCtxMenu.col }}]</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="openRelatedNavFromContext"
      >
        <span>关联行跳转 (F4 · 父表 / 子表)</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          openMasterDetailPanel('both');
        "
      >
        <span>查看关联子表 (Master-Detail · Ctrl+↓ / F4 双向钻取)</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          pinCurrentResultSnapshot();
        "
      >
        <span>钉住当前结果集为快照</span>
      </button>
      <template v-if="currentResult.sourceTable">
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            applyCellServerFilter('=');
          "
        >
          <span>服务端重查：WHERE [{{ cellCtxMenu.col }}] = 当前值</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            applyCellServerFilter('!=');
          "
        >
          <span>服务端重查：WHERE [{{ cellCtxMenu.col }}] != 当前值</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            applyCellServerFilter('IS NULL');
          "
        >
          <span>服务端重查：WHERE [{{ cellCtxMenu.col }}] IS NULL</span>
        </button>
      </template>
      <button
        v-if="
          getFkForCol(cellCtxMenu.col) &&
          getContextCellRaw() !== null &&
          getContextCellRaw() !== undefined
        "
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          emit(
            'jump-foreign-key',
            currentResult,
            getFkForCol(cellCtxMenu.col)!,
            getContextCellRaw(),
          );
        "
      >
        <span>
          跳转外键表 {{ getFkForCol(cellCtxMenu.col)?.referencedTable }}.{{ getFkForCol(cellCtxMenu.col)?.referencedColumn }}
        </span>
      </button>
      <div class="dropdown-sep" />
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          doCopySelectedRowJson();
        "
      >
        <span>复制当前行为 JSON</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          copyContextRowInsertSql();
        "
      >
        <span>复制当前行为 INSERT SQL</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="dropdown-item"
        @click.stop="showCellCodeSubmenu = !showCellCodeSubmenu"
      >
        <span>复制为代码 / ORM {{ showCellCodeSubmenu ? '▾' : '▸' }}</span>
      </button>
      <div v-if="showCellCodeSubmenu" class="ctx-submenu-group">
        <button
          v-for="opt in CODE_EXPORT_OPTIONS"
          :key="`ctx-code-${opt.kind}`"
          type="button"
          role="menuitem"
          class="dropdown-item ctx-sub-item"
          @click="
            cellCtxMenu.visible = false;
            showCellCodeSubmenu = false;
            doCopyAsCode(opt.kind);
          "
        >
          <span>{{ opt.label }}</span>
        </button>
      </div>
      <button
        class="dropdown-item"
        @click="
          cellCtxMenu.visible = false;
          showValueViewer = true;
        "
      >
        <span>在值检视器打开 / 格式化 JSON</span>
      </button>
      <template v-if="isTargetView">
        <div class="dropdown-sep" />
        <div
          class="dropdown-item"
          style="color: var(--accent); font-size: 11.5px; cursor: default; font-weight: 600"
        >
          <span>当前为数据库视图，不能修改数据</span>
        </div>
      </template>
      <template v-else-if="!currentResult.readOnly">
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            startEditCell(false, cellCtxMenu.origIdx, cellCtxMenu.col);
          "
        >
          <span>编辑此单元格</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            openBatchColumnEdit({
              col: cellCtxMenu.col,
              value:
                getContextCellRaw() === null || getContextCellRaw() === undefined
                  ? ''
                  : String(getContextCellRaw()),
              setNull: getContextCellRaw() === null || getContextCellRaw() === undefined,
              scope: 'page',
            });
          "
        >
          <span>整页将 [{{ cellCtxMenu.col }}] 批量改为统一值...</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            cloneCurrentRowForInsert(cellCtxMenu.origIdx);
          "
        >
          <span>克隆当前行（自动清空自增主键 · Ctrl+D）</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            pasteClipboardAsInsertRows();
          "
        >
          <span>粘贴为新增行 (INSERT)</span>
        </button>
        <button
          type="button"
          role="menuitem"
          class="dropdown-item"
          @click.stop="showQuickFillSubmenu = !showQuickFillSubmenu"
        >
          <span>快捷填值 {{ showQuickFillSubmenu ? '▾' : '▸' }}</span>
        </button>
        <div v-if="showQuickFillSubmenu" class="ctx-submenu-group">
          <button
            type="button"
            role="menuitem"
            class="dropdown-item ctx-sub-item"
            @click="
              cellCtxMenu.visible = false;
              showQuickFillSubmenu = false;
              applyQuickCellValue('null');
            "
          >
            <span>设为 &lt;NULL&gt;</span>
          </button>
          <button
            type="button"
            role="menuitem"
            class="dropdown-item ctx-sub-item"
            @click="
              cellCtxMenu.visible = false;
              showQuickFillSubmenu = false;
              applyQuickCellValue('default');
            "
          >
            <span>设为 DEFAULT</span>
          </button>
          <button
            type="button"
            role="menuitem"
            class="dropdown-item ctx-sub-item"
            @click="
              cellCtxMenu.visible = false;
              showQuickFillSubmenu = false;
              applyQuickCellValue('uuid_v4');
            "
          >
            <span>填入 UUID v4</span>
          </button>
          <button
            type="button"
            role="menuitem"
            class="dropdown-item ctx-sub-item"
            @click="
              cellCtxMenu.visible = false;
              showQuickFillSubmenu = false;
              applyQuickCellValue('uuid_v7');
            "
          >
            <span>填入 UUID v7</span>
          </button>
          <button
            type="button"
            role="menuitem"
            class="dropdown-item ctx-sub-item"
            @click="
              cellCtxMenu.visible = false;
              showQuickFillSubmenu = false;
              applyQuickCellValue('now');
            "
          >
            <span>填入当前时间 NOW()</span>
          </button>
        </div>
        <button
          class="dropdown-item"
          @click="
            cellCtxMenu.visible = false;
            setContextCellNull();
          "
        >
          <span>将此单元格设为 NULL</span>
        </button>
        <button
          class="dropdown-item"
          style="color: var(--prod)"
          @click="
            cellCtxMenu.visible = false;
            selectedIsInserted = false;
            selectedRowOrigIdx = cellCtxMenu.origIdx;
            toggleDeleteSelectedRow();
          "
        >
          <span>标记 / 取消删除整行</span>
        </button>
      </template>
    </div>

    <!-- Floating Cell Editor Popover (Single mounted input + live SQL preview + instant execute) -->
    <div
      v-if="!minimized && editingCell && currentResult"
      class="cell-editor-popover"
      :style="{
        top: `${editingCell.top}px`,
        left: `${editingCell.left}px`,
        width: `${editingCell.width}px`,
      }"
      @click.stop
    >
      <div class="cell-editor-header">
        <div style="display: flex; align-items: center; gap: 6px; min-width: 0; flex-wrap: wrap">
          <span
            class="pill"
            :class="
              currentResult.profileEnv === 'PROD'
                ? 'pill-prod'
                : currentResult.profileEnv === 'TEST'
                  ? 'pill-test'
                  : 'pill-dev'
            "
          >
            {{ currentResult.profileEnv }}
          </span>
          <strong style="font-family: var(--font-mono); font-size: 12.5px; color: var(--text-primary)">
            {{ editingCell.col }}
          </strong>
          <span v-if="editingColumnMeta?.dataType" class="pill pill-neutral" style="font-family: var(--font-mono); font-size: 10px">
            {{ editingColumnMeta.dataType }}
          </span>
          <span style="font-size: 11px; color: var(--text-secondary)">
            {{ editingCell.isInserted ? `新增行 #${editingCell.rowIdx + 1}` : `第 ${editingCell.rowIdx + 1} 行` }}
          </span>
          <span
            v-if="!editingCell.isInserted && editingCellLivePreview?.plan?.keyStrategy === 'primary_key'"
            class="pill pill-dev"
            title="将按表主键精确定位此行，保证单条数据唯一性"
          >
            PK: {{ editingCellLivePreview.plan.keyColumns.join(', ') }}
          </span>
          <span
            v-else-if="!editingCell.isInserted && editingCellLivePreview?.plan?.keyStrategy === 'unique_index'"
            class="pill pill-dev"
            title="该表无主键，已自动按唯一索引精确定位此行"
          >
            唯一索引: {{ editingCellLivePreview.plan.keyColumns.join(', ') }}
          </span>
          <span
            v-else-if="!editingCell.isInserted && currentResult.primaryKeys.length > 0 && !editingCellLivePreview?.plan"
            class="pill pill-dev"
            title="将按表主键精确定位此行"
          >
            PK: {{ currentResult.primaryKeys.join(', ') }}
          </span>
          <span
            v-else-if="!editingCell.isInserted"
            class="pill pill-neutral"
            title="未检测到完整主键，将按全列原始值匹配 WHERE"
          >
            全列匹配
          </span>
        </div>
        <button
          class="icon-btn compact"
          :disabled="editingCell.submitting"
          title="关闭 (Esc)"
          @click="cancelInlineEdit"
        >
          ×
        </button>
      </div>

      <div v-if="!editingCell.isInserted && !currentResult.sourceTable && activeDraft" class="cell-editor-target-row">
        <span style="font-size: 11px; color: var(--text-secondary); flex-shrink: 0">目标表:</span>
        <select
          v-if="currentResult.availableTables.length > 0"
          v-model="activeDraft.overrideTable"
          class="field"
          style="flex: 1; padding: 2px 6px; font-size: 11.5px"
        >
          <option value="">请选择要写入的数据表...</option>
          <option v-for="tb in currentResult.availableTables" :key="tb" :value="tb">
            {{ tb }}
          </option>
        </select>
        <input
          v-else
          v-model="activeDraft.overrideTable"
          class="field"
          style="flex: 1; padding: 2px 6px; font-size: 11.5px"
          placeholder="输入目标表名（如 users）..."
        />
      </div>

      <div class="cell-editor-body">
        <!-- Type-Aware Helper: DATE / DATETIME / TIMESTAMP -->
        <div
          v-if="editingColumnSpec.kind === 'date' || editingColumnSpec.kind === 'datetime'"
          class="cell-type-bar"
        >
          <input
            :type="editingColumnSpec.kind === 'date' ? 'date' : 'datetime-local'"
            :step="editingColumnSpec.kind === 'date' ? undefined : '1'"
            :value="editingDateTimeInputVal"
            class="field cell-dt-picker"
            :disabled="editingCell.submitting"
            @input="onEditingDateTimePickerInput"
          />
          <button
            type="button"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            @click="applyEditingNow"
          >
            当前时间 NOW()
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            @click="applyEditingTodayMidnight"
          >
            今日零点
          </button>
        </div>

        <!-- Type-Aware Helper: ENUM(...) + Comment / Custom Enum Dictionary Options -->
        <div
          v-else-if="editingEnumMergedOptions.length > 0"
          class="cell-type-bar cell-type-col"
        >
          <select
            :value="editingCell.setNullFlag ? '' : editingCell.draftText"
            class="field cell-enum-select"
            :disabled="editingCell.submitting"
            @change="selectEditingEnumValue(($event.target as HTMLSelectElement).value)"
          >
            <option value="">请选择枚举 / 字典值...</option>
            <option v-for="ev in editingEnumMergedOptions" :key="`enum-${ev.code}`" :value="ev.code">
              {{ ev.label ? `${ev.code} — ${ev.label}` : ev.code }}
            </option>
          </select>
          <div class="cell-enum-chips">
            <button
              v-for="ev in editingEnumMergedOptions"
              :key="`ec-${ev.code}`"
              type="button"
              class="cell-chip-btn"
              :class="{ active: !editingCell.setNullFlag && editingCell.draftText === ev.code }"
              :disabled="editingCell.submitting"
              @click="selectEditingEnumValue(ev.code)"
            >
              <span>{{ ev.code }}</span>
              <span v-if="ev.label" class="cell-chip-label">· {{ ev.label }}</span>
            </button>
          </div>
        </div>

        <!-- Type-Aware Helper: SET(...) -->
        <div
          v-else-if="editingColumnSpec.kind === 'set' && editingColumnSpec.enumValues.length > 0"
          class="cell-type-bar cell-type-col"
        >
          <div class="cell-enum-chips">
            <button
              v-for="sv in editingColumnSpec.enumValues"
              :key="`sc-${sv}`"
              type="button"
              class="cell-chip-btn"
              :class="{ active: editingSetSelectedSet.has(sv) }"
              :disabled="editingCell.submitting"
              @click="toggleEditingSetValue(sv)"
            >
              {{ editingSetSelectedSet.has(sv) ? '✓ ' : '' }}{{ sv }}
            </button>
          </div>
        </div>

        <!-- Type-Aware Helper: BOOL / BOOLEAN / TINYINT(1) -->
        <div v-else-if="editingColumnSpec.kind === 'boolean'" class="cell-type-bar">
          <div class="cell-bool-group">
            <button
              type="button"
              class="cell-bool-btn"
              :class="{ active: editingBoolActive === 'true' }"
              :disabled="editingCell.submitting"
              @click="setEditingBoolValue(true)"
            >
              {{ editingColumnSpec.boolStyle === 'numeric' ? '1 (True / 真)' : 'true (真)' }}
            </button>
            <button
              type="button"
              class="cell-bool-btn"
              :class="{ active: editingBoolActive === 'false' }"
              :disabled="editingCell.submitting"
              @click="setEditingBoolValue(false)"
            >
              {{ editingColumnSpec.boolStyle === 'numeric' ? '0 (False / 假)' : 'false (假)' }}
            </button>
          </div>
        </div>

        <!-- Type-Aware Helper: Foreign Key Referenced Table Lookup -->
        <div v-if="editingColumnFk" class="cell-fk-box">
          <div class="cell-fk-head">
            <span class="cell-fk-label">
              外键关联：<code>{{ editingColumnFk.referencedTable }}.{{ editingColumnFk.referencedColumn }}</code>
            </span>
            <div style="display: flex; gap: 4px">
              <button
                type="button"
                class="btn btn-sm"
                :class="{ 'btn-primary': showFkLookupPopover }"
                title="在编辑器旁打开外键父表检索浮窗，按关键词搜索并回填外键值"
                @click="toggleFkLookupPopover"
              >
                外键检索
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="fkLookupState.loading || editingCell.submitting"
                @click="loadFkLookupOptions(fkLookupState.options.length > 0)"
              >
                {{
                  fkLookupState.loading
                    ? '拉取中...'
                    : fkLookupState.options.length > 0
                      ? '刷新可选值'
                      : '拉取关联表可选值'
                }}
              </button>
            </div>
          </div>
          <div v-if="fkLookupState.error" class="cell-fk-err">{{ fkLookupState.error }}</div>
        </div>

        <!-- Type-Aware Helper: BLOB / Binary File Import -->
        <div v-if="editingColumnSpec.kind === 'binary' || showBinaryImportPanel" class="cell-binary-bar">
          <input
            ref="binaryFileInputRef"
            type="file"
            style="display: none"
            @change="onBinaryFileSelected"
          />
          <select v-model="binaryEncodeMode" class="field cell-bin-mode">
            <option value="hex">十六进制 (0x...)</option>
            <option value="base64">Base64 编码</option>
          </select>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            @click="triggerBinaryFilePicker"
          >
            从本地文件写入...
          </button>
          <span v-if="binaryLoadedFileInfo" class="cell-bin-info">{{ binaryLoadedFileInfo }}</span>
        </div>

        <textarea
          v-if="editingCell.multiline"
          ref="cellEditorInputRef"
          v-model="editingCell.draftText"
          class="field cell-editor-textarea"
          rows="4"
          :disabled="editingCell.submitting"
          placeholder="输入新值（Ctrl/Cmd+Enter 确认，Esc 取消）"
          @input="editingCell.setNullFlag = false; editingCell.errorMsg = null"
          @keydown.ctrl.enter.prevent="confirmEditingCell(false)"
          @keydown.meta.enter.prevent="confirmEditingCell(false)"
          @keydown.esc.prevent="cancelInlineEdit"
        />
        <input
          v-else
          ref="cellEditorInputRef"
          v-model="editingCell.draftText"
          class="field cell-editor-input"
          :disabled="editingCell.submitting"
          :placeholder="hasMultiCellRange ? '输入新值（Enter 改此格，Ctrl+Enter 填入整个选区，Esc 取消）' : '输入新值（Enter 确认，Esc 取消）'"
          @input="editingCell.setNullFlag = false; editingCell.errorMsg = null"
          @keydown.ctrl.enter.prevent="hasMultiCellRange ? applyFloatingEditToSelectedRange() : confirmEditingCell(false)"
          @keydown.meta.enter.prevent="hasMultiCellRange ? applyFloatingEditToSelectedRange() : confirmEditingCell(false)"
          @keydown.enter.exact.prevent="!$event.isComposing && confirmEditingCell(false)"
          @keydown.esc.prevent="cancelInlineEdit"
        />
      </div>

      <div v-if="!editingCell.isInserted" class="cell-editor-sql-box">
        <div class="cell-editor-sql-head">
          <span>
            {{
              editingCell.setNullFlag
                ? '将更新为 <NULL>'
                : editingCellLivePreview?.unchanged && !editingCell.customSqlMode
                  ? '值尚未变更（修改后将实时生成 UPDATE SQL）'
                  : '即将生成的执行 SQL'
            }}
          </span>
          <button class="icon-btn compact" @click="toggleEditingCellCustomSql">
            {{ editingCell.customSqlMode ? '恢复自动生成' : '微调 SQL' }}
          </button>
        </div>
        <textarea
          v-if="editingCell.customSqlMode"
          v-model="editingCell.customSqlText"
          class="field"
          rows="3"
          style="font-family: var(--font-mono); font-size: 11px; margin-top: 4px"
        />
        <pre v-else class="cell-editor-sql-code">{{ editingCellLivePreview?.plan?.sql || '-- 修改字段值后显示 UPDATE 语句' }}</pre>
      </div>

      <div v-if="editingCellLivePreview?.plan?.warning && !editingCell.isInserted" class="cell-editor-warn">
        {{ editingCellLivePreview.plan.warning }}
      </div>

      <div v-if="currentResult.profileEnv === 'PROD' && instantEditExecute && !editingCell.isInserted" class="cell-editor-warn">
        当前为 <strong>PROD 生产库</strong>：确认后将直接向数据库执行上述 SQL！
      </div>

      <div v-if="editingCell.errorMsg" class="cell-editor-error">
        {{ editingCell.errorMsg }}
      </div>

      <div class="cell-editor-footer">
        <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
          <button
            class="btn btn-sm"
            :class="{ active: editingCell.setNullFlag }"
            :disabled="editingCell.submitting"
            title="将当前编辑值标记为 SQL NULL"
            @click="
              editingCell.setNullFlag = !editingCell.setNullFlag;
              if (editingCell.setNullFlag) editingCell.draftText = '';
              editingCell.errorMsg = null;
            "
          >
            {{ editingCell.setNullFlag ? '已选 NULL ✓' : '设为 NULL' }}
          </button>
          <button
            v-if="editingColumnSpec.kind !== 'binary'"
            type="button"
            class="btn btn-sm"
            :class="{ active: showBinaryImportPanel }"
            :disabled="editingCell.submitting"
            title="从本地读取任意文件并转为十六进制或 Base64 写入单元格"
            @click="showBinaryImportPanel = !showBinaryImportPanel"
          >
            文件写入
          </button>
          <button
            v-if="!editingCell.isInserted && hasMultiCellRange && rangeSelectionStats"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            :title="`将当前值批量填入框选区域全部 ${rangeSelectionStats.totalCells} 个单元格 (Ctrl+Enter)`"
            @click="applyFloatingEditToSelectedRange"
          >
            填入当前选区 ({{ rangeSelectionStats.totalCells }} 格)
          </button>
          <button
            v-if="!editingCell.isInserted && displayedRows.length > 1"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            :title="`将当前页全部 ${displayedRows.length} 行的 [${editingCell.col}] 统一改为此值，并按主键预览 SQL`"
            @click="openBatchEditFromFloatingCell"
          >
            整页同列改此值 ({{ displayedRows.length }})
          </button>
        </div>
        <div style="display: flex; align-items: center; gap: 6px">
          <button
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            @click="cancelInlineEdit"
          >
            取消
          </button>
          <button
            v-if="instantEditExecute && !editingCell.isInserted"
            class="btn btn-sm"
            :disabled="editingCell.submitting"
            title="先暂存本次改动，稍后批量一起提交"
            @click="confirmEditingCell(true)"
          >
            仅暂存
          </button>
          <button
            class="btn btn-sm btn-primary"
            :disabled="editingCell.submitting"
            @click="confirmEditingCell(false)"
          >
            <template v-if="editingCell.submitting">执行中...</template>
            <template v-else-if="instantEditExecute && !editingCell.isInserted">确认并执行 SQL</template>
            <template v-else>确认写入暂存</template>
          </button>
        </div>
      </div>
    </div>

    <!-- Floating Column Reorder Drag Ghost -->
    <div
      v-if="reorderingCol"
      class="col-reorder-ghost"
      :style="{ left: `${reorderGhostPos.x}px`, top: `${reorderGhostPos.y}px` }"
    >
      ⋮⋮ {{ reorderingCol }}
    </div>

    <!-- Side-by-Side Result Tabs Compare Modal -->
    <ResultCompareModal
      v-if="currentResult"
      :visible="showResultCompare"
      :result-tabs="resultTabs"
      :active-tab-id="currentResult.id"
      @close="showResultCompare = false"
      @notify="(m, l) => emit('notify', m, l)"
    />

    <!-- Pinned Result Snapshot Side-by-Side Cell Diff Modal (Static Extracted Component) -->
    <PinnedResultDiffModal
      v-if="currentResult"
      :visible="showPinnedDiffModal"
      :snapshots="pinnedSnapshots"
      :initial-snapshot-id="selectedPinnedDiffId"
      :current-label="currentResult.sourceTable || currentResult.title"
      :current-columns="currentResult.columns"
      :current-rows="currentResult.rows"
      @close="showPinnedDiffModal = false"
      @delete-snapshot="deletePinnedSnapshot"
      @notify="(m, l) => emit('notify', m, l)"
    />

    <!-- Whole-Page / Range Batch Column Edit Modal -->
    <BatchColumnEditModal
      v-if="currentResult"
      :visible="batchColModal.visible"
      :columns="currentResult.columns"
      :primary-keys="currentResult.primaryKeys"
      :unique-keys="currentResult.uniqueKeys ?? []"
      :table-name="effectiveTargetTable"
      :db-name="currentResult.dbName"
      :engine-key="currentResult.engineKey"
      :profile-env="currentResult.profileEnv"
      :page-rows="batchEditablePageRows"
      :selected-row-indices="selectedRowIndices"
      :range-row-indices="selectedRangeRowIndices"
      :range-columns="selectedRangeColumns"
      :initial-col="batchColModal.initialCol"
      :initial-value="batchColModal.initialValue"
      :initial-set-null="batchColModal.initialSetNull"
      :initial-scope="batchColModal.initialScope"
      @close="batchColModal.visible = false"
      @apply="handleApplyBatchColumnEdit"
    />

    <!-- Virtual Foreign Key & Enum Dictionary Configuration Modal (Standalone Fallback) -->
    <VirtualFkDictModal
      v-if="currentResult"
      :visible="showLocalVirtualFkModal"
      :available-tables="currentResult.availableTables"
      :current-table="effectiveTargetTable || currentResult.sourceTable"
      :current-columns="currentResult.columnMeta"
      @close="showLocalVirtualFkModal = false"
      @updated="reloadVirtualFkAndDicts"
      @notify="(m) => emit('notify', m)"
    />

    <!-- Side Floating Foreign-Key Candidate Search Popover next to Cell Editor -->
    <div
      v-if="!minimized && editingCell && editingColumnFk && showFkLookupPopover && currentResult"
      class="fk-lookup-float-popover"
      :style="fkLookupPopoverStyle"
      role="dialog"
      aria-label="外键检索快捷浮窗"
      @click.stop
    >
      <div class="fk-float-head">
        <div class="fk-float-title">
          <strong>外键检索</strong>
          <code>{{ editingColumnFk.referencedTable }}.{{ editingColumnFk.referencedColumn }}</code>
        </div>
        <div style="display: flex; gap: 4px">
          <button
            type="button"
            class="icon-btn compact"
            :disabled="fkLookupState.loading"
            title="从数据库异步刷新父表候选记录"
            @click="loadFkLookupOptions(true)"
          >
            {{ fkLookupState.loading ? '拉取中...' : '刷新' }}
          </button>
          <button
            type="button"
            class="icon-btn compact"
            title="收起外键检索浮窗"
            @click="showFkLookupPopover = false"
          >
            ×
          </button>
        </div>
      </div>
      <input
        v-model="fkLookupState.filterText"
        class="field cell-fk-filter"
        placeholder="按 ID / 名称 / 标题关键词检索候选记录..."
        @keydown="onFkLookupSearchKeydown"
      />
      <div v-if="fkLookupState.loading" class="cell-fk-empty">正在异步拉取父表候选记录...</div>
      <div v-else-if="fkLookupState.error" class="cell-fk-err" style="padding: 4px 2px">
        {{ fkLookupState.error }}
      </div>
      <div v-else-if="filteredFkLookupOptions.length === 0" class="cell-fk-empty">
        暂无匹配的父表候选记录
      </div>
      <div v-else class="fk-float-list">
        <button
          v-for="(opt, fIdx) in filteredFkLookupOptions"
          :key="`fkf-${opt.valueText}`"
          type="button"
          class="cell-fk-item"
          :class="{
            active:
              fIdx === fkLookupActiveIdx ||
              (!editingCell.setNullFlag && editingCell.draftText === opt.valueText),
          }"
          @click="selectFkLookupOption(opt)"
        >
          <div class="fk-float-item-main">
            <strong class="cell-fk-val">{{ opt.valueText }}</strong>
            <span v-if="opt.titleText" class="fk-float-title-pill">{{ opt.titleText }}</span>
          </div>
          <span v-if="opt.previewText" class="cell-fk-preview">{{ opt.previewText }}</span>
        </button>
      </div>
    </div>

    <!-- Bidirectional F4 Related Rows Navigation Menu (Parent Tables + Referencing Child Tables) -->
    <div
      v-if="!minimized && relatedNavMenu.visible && currentResult"
      class="related-nav-menu"
      role="dialog"
      aria-label="关联行跳转菜单"
      :style="{ left: `${relatedNavMenu.x}px`, top: `${relatedNavMenu.y}px` }"
      @click.stop
    >
      <div class="rn-head">
        <div class="rn-head-title">
          <strong>关联行跳转 (F4)</strong>
          <span class="rn-head-sub">
            {{ effectiveTargetTable || currentResult.sourceTable || '结果集' }} · 行 #{{ relatedNavMenu.origIdx + 1 }}
          </span>
        </div>
        <button type="button" class="icon-btn compact" title="关闭 (Esc)" @click="closeRelatedNavMenu">
          ×
        </button>
      </div>

      <div class="rn-section">
        <div class="rn-section-title">↑ 跳转父表记录 ({{ relatedNavData.parents.length }})</div>
        <div v-if="relatedNavData.parents.length === 0" class="rn-empty">
          当前表未配置指向父表的物理或虚拟外键
        </div>
        <button
          v-for="target in relatedNavData.parents"
          :key="`rnp-${target.sourceColumn}-${target.targetTable}-${target.targetColumn}`"
          type="button"
          class="rn-item"
          :class="{ 'is-primary-col': target.isActiveColumn }"
          @click="executeRelatedNavTarget(target, false)"
        >
          <div class="rn-item-row">
            <span class="rn-item-label">{{ target.label }}</span>
            <span class="md-origin-tag" :class="`orig-${target.origin}`">
              {{ target.origin === 'physical' ? '物理' : target.origin === 'virtual' ? '虚拟' : '约定' }}
            </span>
          </div>
          <div class="rn-item-val">
            值：<code>{{ formatCell(target.value) }}</code>
          </div>
        </button>
      </div>

      <div class="rn-section">
        <div class="rn-section-title">↓ 查看引用子表 ({{ relatedNavData.children.length }})</div>
        <div v-if="relatedNavData.children.length === 0" class="rn-empty">
          未发现引用当前表的下游子表
        </div>
        <div
          v-for="target in relatedNavData.children"
          :key="`rnc-${target.targetTable}-${target.targetColumn}-${target.sourceColumn}`"
          class="rn-child-row"
        >
          <button
            type="button"
            class="rn-item rn-child-main"
            @click="executeRelatedNavTarget(target, false)"
          >
            <div class="rn-item-row">
              <span class="rn-item-label">{{ target.label }}</span>
              <span class="md-origin-tag" :class="`orig-${target.origin}`">
                {{ target.origin === 'physical' ? '物理' : target.origin === 'virtual' ? '虚拟' : '约定' }}
              </span>
            </div>
            <div class="rn-item-val">
              关联键值：<code>{{ formatCell(target.value) }}</code>
            </div>
          </button>
          <button
            type="button"
            class="btn btn-sm rn-newtab-btn"
            title="在新的完整结果页中打开此引用子表"
            @click="executeRelatedNavTarget(target, true)"
          >
            新页打开
          </button>
        </div>
      </div>

      <div class="rn-footer">
        <button
          type="button"
          class="btn btn-sm btn-primary"
          @click="openRelatedDrillPaneFromNav"
        >
          在底部主从分屏钻取双向关联 (F4)
        </button>
        <button
          type="button"
          class="btn btn-sm"
          @click="
            closeRelatedNavMenu();
            openVirtualFkModal();
          "
        >
          管理虚拟外键关联...
        </button>
      </div>
    </div>

    <!-- Multi-Row Spatial GIS Layer Overlay Modal -->
    <div
      v-if="!minimized && showMultiGeoLayerModal"
      class="dg-modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-label="多行 GIS 空间要素叠加图层"
      @click.self="showMultiGeoLayerModal = false"
    >
      <div class="dg-modal" style="width: min(820px, 94vw); max-height: 88vh; display: flex; flex-direction: column">
        <div class="dg-modal-header">
          <div style="display: flex; align-items: center; gap: 8px">
            <strong>多行空间地理要素叠加图层 (GIS Layer)</strong>
            <span class="pill pill-dev">{{ multiGeoLayerColName }} · {{ multiGeoLayerFeatures.length }} 个要素</span>
          </div>
          <button type="button" class="icon-btn compact" @click="showMultiGeoLayerModal = false">×</button>
        </div>
        <div style="padding: 12px; overflow: auto">
          <GeoPreviewSvg
            :multi-features="multiGeoLayerFeatures"
            @notify="(m) => emit('notify', m, 'info')"
          />
        </div>
      </div>
    </div>

    <!-- Wide-Table Ctrl+F12 Column List Fuzzy Jump Modal -->
    <div
      v-if="!minimized && showColJumpModal && currentResult"
      class="dg-modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-label="宽表列清单快速定位"
      @click.self="closeColJumpModal"
    >
      <div class="dg-modal-card col-jump-card" @click.stop>
        <div class="dg-modal-head">
          <div style="display: flex; align-items: center; gap: 8px">
            <strong>列清单模糊定位</strong>
            <span class="pill pill-neutral">Ctrl+F12</span>
            <span style="font-size: 11px; color: var(--text-secondary)">
              共 {{ currentResult.columns.length }} 列 · 可见 {{ visibleColumns.length }} 列
            </span>
          </div>
          <button type="button" class="icon-btn compact" title="关闭 (Esc)" @click="closeColJumpModal">
            ×
          </button>
        </div>
        <div class="col-jump-search-bar">
          <input
            ref="colJumpInputRef"
            v-model="colJumpQuery"
            class="field col-jump-input"
            placeholder="输入列名、驼峰/下划线首字母（如 pno 命中 policy_no）或列注释..."
            @keydown="onColJumpKeydown"
          />
          <div class="col-jump-hints">
            <span>↑↓ 移动</span>
            <span>Space 切换显隐</span>
            <span>Enter 横向滚动定位并聚焦</span>
          </div>
        </div>
        <div class="col-jump-list">
          <div v-if="colJumpMatches.length === 0" class="col-jump-empty">
            无匹配列名「{{ colJumpQuery }}」
          </div>
          <div
            v-for="(item, idx) in colJumpMatches"
            :key="`cj-${item.name}`"
            class="col-jump-item"
            :class="{ active: idx === colJumpActiveIdx, 'is-hidden': !item.visible }"
            @mouseenter="colJumpActiveIdx = idx"
            @click="jumpToColumnInGrid(item.name)"
          >
            <input
              type="checkbox"
              class="col-jump-check"
              :checked="item.visible"
              title="切换此列显示/隐藏 (Space)"
              @click.stop
              @change="toggleResultColumnVisible(item.name)"
            />
            <span class="col-jump-ord">#{{ item.index + 1 }}</span>
            <span class="col-jump-name">
              <template v-for="(seg, sIdx) in splitHighlightSegments(item.name, item.matchIndices)" :key="sIdx">
                <mark v-if="seg.highlight" class="col-jump-mark">{{ seg.text }}</mark>
                <span v-else>{{ seg.text }}</span>
              </template>
            </span>
            <span v-if="item.isPk" class="tree-kind-tag pk">PK</span>
            <span
              v-if="item.isFk"
              class="fk-col-badge"
              :title="item.fkTarget ? `外键 -> ${item.fkTarget}` : '外键'"
            >
              FK
            </span>
            <span v-if="item.dataType" class="col-jump-type">{{ item.dataType }}</span>
            <span v-if="item.comment" class="col-jump-comment" :title="item.comment">{{ item.comment }}</span>
          </div>
        </div>
      </div>
    </div>

    <!-- Paste Clipboard as INSERT Rows Interactive Dialog -->
    <div
      v-if="!minimized && showPasteInsertModal && currentResult"
      class="dg-modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-label="粘贴为新增行"
      @click.self="showPasteInsertModal = false"
    >
      <div class="dg-modal-card paste-insert-card" @click.stop>
        <div class="dg-modal-head">
          <strong>粘贴为新增行 (INSERT)</strong>
          <button type="button" class="icon-btn compact" @click="showPasteInsertModal = false">×</button>
        </div>
        <div class="paste-insert-body">
          <p class="paste-insert-hint">
            支持直接粘贴 <strong>Excel / TSV</strong>、<strong>CSV</strong>、<strong>Markdown 表格</strong> 或
            <strong>JSON 数组</strong>，自动识别首行表头映射列并识别 <code>NULL</code> / <code>&lt;NULL&gt;</code>。
          </p>
          <textarea
            v-model="pasteInsertDraftText"
            class="field paste-insert-textarea"
            rows="8"
            placeholder="在此粘贴多行 Excel、CSV、Markdown 表格或 JSON 数组..."
          />
          <div class="paste-insert-status">
            <span v-if="pasteInsertPreview.rows.length > 0" class="pill pill-dev">
              识别格式：{{ pasteInsertPreview.format.toUpperCase() }} · 将新增 {{ pasteInsertPreview.rows.length }} 行 ·
              {{ pasteInsertPreview.usedHeaderMapping ? '表头自动映射' : '按可见列顺序映射' }}
            </span>
            <span v-else style="font-size: 11.5px; color: var(--text-muted)">等待粘贴数据...</span>
          </div>
        </div>
        <div class="dg-modal-foot">
          <button type="button" class="btn btn-sm" @click="showPasteInsertModal = false">取消</button>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="pasteInsertPreview.rows.length === 0"
            @click="confirmPasteInsertModal"
          >
            确认添加为新增行 ({{ pasteInsertPreview.rows.length }})
          </button>
        </div>
      </div>
    </div>

    <!-- Custom Scripted Template Extractors Manager Modal -->
    <div
      v-if="!minimized && showCustomExtractorModal && currentResult"
      class="dg-modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-label="自定义数据提取器管理"
      @click.self="showCustomExtractorModal = false"
    >
      <div class="dg-modal-card extractor-modal-card" @click.stop>
        <div class="dg-modal-head">
          <div style="display: flex; align-items: center; gap: 8px">
            <strong>自定义数据提取器管理</strong>
            <span class="pill pill-neutral">安全模板引擎 · 本地持久化</span>
          </div>
          <button type="button" class="icon-btn compact" @click="showCustomExtractorModal = false">×</button>
        </div>

        <div class="extractor-layout">
          <div class="extractor-sidebar">
            <div class="extractor-sidebar-head">
              <span>模板列表 ({{ customExtractors.length }})</span>
              <button type="button" class="btn btn-sm btn-primary" @click="startNewCustomExtractor">
                + 新建
              </button>
            </div>
            <div class="extractor-list">
              <button
                v-for="item in customExtractors"
                :key="item.id"
                type="button"
                class="extractor-list-item"
                :class="{ active: activeExtractorId === item.id }"
                @click="selectCustomExtractor(item)"
              >
                <span class="extractor-item-name">{{ item.name }}</span>
                <span class="extractor-item-badge">{{ item.builtIn ? '内置' : '自定义' }}</span>
              </button>
            </div>
          </div>

          <div class="extractor-editor-pane">
            <div class="extractor-form-row">
              <input
                v-model="extractorDraftName"
                class="field"
                style="flex: 2"
                placeholder="提取器名称（如 MySQL 幂等 Upsert）"
              />
              <input
                v-model="extractorDraftExt"
                class="field"
                style="width: 82px"
                placeholder="扩展名"
                title="导出文件默认扩展名，如 sql / md / sh / json"
              />
            </div>
            <input
              v-model="extractorDraftDesc"
              class="field"
              placeholder="用途说明（可选）"
            />
            <div class="extractor-tokens-bar">
              <span class="extractor-tokens-label">插入变量:</span>
              <button
                v-for="chip in EXTRACTOR_TOKEN_CHIPS"
                :key="chip.label"
                type="button"
                class="cell-chip-btn"
                @click="insertExtractorToken(chip.token)"
              >
                {{ chip.label }}
              </button>
            </div>
            <textarea
              v-model="extractorDraftTemplate"
              class="field extractor-textarea"
              rows="5"
              placeholder="支持 {{table}}, {{colName}}, {{sqlVal colName}}, {{jsonRow}}, {{#rows}}...{{/rows}}"
            />
            <div class="extractor-preview-wrap">
              <div class="extractor-preview-head">实时预览（当前结果集前 8 行）</div>
              <pre class="extractor-preview-code">{{ extractorLivePreview || '-- 输入模板后实时预览渲染结果' }}</pre>
            </div>
          </div>
        </div>

        <div class="dg-modal-foot">
          <div style="display: flex; gap: 6px">
            <button type="button" class="btn btn-sm" @click="duplicateCurrentExtractor">另存副本</button>
            <button
              v-if="!extractorDraftIsBuiltIn && activeExtractorId"
              type="button"
              class="btn btn-sm btn-danger"
              @click="removeCurrentCustomExtractor"
            >
              删除模板
            </button>
            <button type="button" class="btn btn-sm btn-primary" @click="saveCurrentCustomExtractor">
              {{ extractorDraftIsBuiltIn ? '保存为我的自定义模板' : '保存模板' }}
            </button>
          </div>
          <div style="display: flex; gap: 6px">
            <button type="button" class="btn btn-sm" @click="exportDraftCustomExtractorFile">导出文件</button>
            <button type="button" class="btn btn-sm btn-primary" @click="copyDraftCustomExtractorResult">
              渲染并复制
            </button>
            <button type="button" class="btn btn-sm" @click="showCustomExtractorModal = false">关闭</button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style src="../styles/result-grid-extra.css"></style>

<style scoped>
.col-drag-handle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-right: 4px;
  padding: 0 2px;
  font-size: 10px;
  letter-spacing: -1px;
  color: var(--text-muted);
  opacity: 0.45;
  cursor: grab;
  user-select: none;
  vertical-align: middle;
}

th:hover .col-drag-handle {
  opacity: 0.95;
  color: var(--accent);
}

.col-drag-handle:active {
  cursor: grabbing;
}

.cell-has-databar {
  position: relative;
}

.cell-has-databar > .cell-value-wrap {
  position: relative;
  z-index: 1;
}

.cell-databar-fill {
  position: absolute;
  left: 1px;
  top: 2px;
  bottom: 2px;
  border-radius: 3px;
  background: var(--accent);
  pointer-events: none;
  z-index: 0;
  transition: width 120ms ease;
}

.cell-databar-fill.is-neg {
  background: var(--prod);
}

.grid-main-pane {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.dg-grid th.pinned-col-right,
.dg-grid td.pinned-col-right {
  position: sticky;
  z-index: 2;
  background: var(--bg-editor);
}

.dg-grid thead th.pinned-col-right {
  z-index: 4;
  background: var(--bg-surface);
}

.dg-grid th.pinned-col-right-first,
.dg-grid td.pinned-col-right-first {
  box-shadow: -2px 0 6px rgba(0, 0, 0, 0.14);
  border-left: 2px solid var(--accent);
}

.sort-priority-badge {
  display: inline-flex;
  align-items: center;
  margin-left: 4px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 700;
  line-height: 1.45;
  vertical-align: middle;
}

.cell-main-content {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.enum-dict-pill {
  display: inline-flex;
  align-items: center;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--bg-control);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  font-size: 10.5px;
  font-weight: 500;
  line-height: 1.4;
  flex-shrink: 0;
  white-space: nowrap;
}

.empty-str-pill {
  display: inline-flex;
  align-items: center;
  padding: 0 5px;
  border-radius: 4px;
  background: rgba(245, 158, 11, 0.16);
  color: #d97706;
  font-family: var(--font-mono);
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1.4;
}

.ws-visible-text {
  font-family: var(--font-mono);
  background: rgba(245, 158, 11, 0.12);
  border-bottom: 1px dashed #d97706;
  border-radius: 2px;
  padding: 0 2px;
}

.dg-grid td.cf-cell-red {
  background: rgba(220, 38, 38, 0.18) !important;
  box-shadow: inset 3px 0 0 0 #dc2626;
}
.dg-grid td.cf-cell-amber {
  background: rgba(217, 119, 6, 0.18) !important;
  box-shadow: inset 3px 0 0 0 #d97706;
}
.dg-grid td.cf-cell-green {
  background: rgba(22, 163, 74, 0.18) !important;
  box-shadow: inset 3px 0 0 0 #16a34a;
}
.dg-grid td.cf-cell-blue {
  background: rgba(37, 99, 235, 0.18) !important;
  box-shadow: inset 3px 0 0 0 #2563eb;
}
.dg-grid td.cf-cell-purple {
  background: rgba(147, 51, 234, 0.18) !important;
  box-shadow: inset 3px 0 0 0 #9333ea;
}

.dg-grid td.cf-row-red {
  background: rgba(220, 38, 38, 0.10) !important;
}
.dg-grid td.cf-row-amber {
  background: rgba(217, 119, 6, 0.10) !important;
}
.dg-grid td.cf-row-green {
  background: rgba(22, 163, 74, 0.10) !important;
}
.dg-grid td.cf-row-blue {
  background: rgba(37, 99, 235, 0.10) !important;
}
.dg-grid td.cf-row-purple {
  background: rgba(147, 51, 234, 0.10) !important;
}
</style>
