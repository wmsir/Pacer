import {
  computed,
  nextTick,
  reactive,
  ref,
  watch,
  type ComponentInternalInstance,
  type ComputedRef,
  type Ref,
} from 'vue';
import type { ColumnMeta, ForeignKeyMeta } from '../api/ipc';
import type { DrawerColumnMetaItem } from '../components/CellPreviewDrawer.vue';
import type { ResultTabItem } from '../components/ResultGrid.vue';
import type { GridCellChangeItem, GridSelectionBounds } from '../utils/gridRangeTools';
import type { ChildTableRelation, EnumDictEntry, VirtualFkRule } from '../utils/virtualFkAndDict';
import {
  SQL_DEFAULT_SENTINEL,
  buildBidirectionalRelations,
  cloneRowForInsert,
  filterAndRankColumns,
  formatNowSqlTimestamp,
  generateUuidV4,
  generateUuidV7,
  parseClipboardToInsertRows,
  type BidirectionalRelationsResult,
  type ColumnJumpDescriptor,
  type RelatedNavigationTarget,
} from '../utils/datagripGridTools';

export interface GridDraftStateLike {
  modified: Record<number, Record<string, unknown>>;
  inserted: Array<Record<string, unknown>>;
  deleted: number[];
  overrideTable?: string;
  preferredKeyColumns?: string[];
}

export interface UseResultGridOmniHelpersDeps {
  currentInstance: ComponentInternalInstance | null;
  currentResult: ComputedRef<ResultTabItem | null>;
  activeDraft: ComputedRef<GridDraftStateLike | null | undefined>;
  effectiveTargetTable: ComputedRef<string>;
  isTargetView: ComputedRef<boolean>;
  orderedAllColumns: ComputedRef<string[]>;
  visibleColumns: ComputedRef<string[]>;
  scrollableColumns: ComputedRef<string[]>;
  scrollableColWidthsPx: ComputedRef<number[]>;
  hiddenColsSet: ComputedRef<Set<string>>;
  colOrderIndexMap: ComputedRef<Map<string, number>>;
  displayedRows: ComputedRef<Array<{ origIdx: number; row: Record<string, unknown> }>>;
  selectedIsInserted: Ref<boolean>;
  selectedRowOrigIdx: Ref<number>;
  selectedColName: Ref<string>;
  rangeAnchor: Ref<{ dispRow: number; colIdx: number } | null>;
  rangeEnd: Ref<{ dispRow: number; colIdx: number } | null>;
  gridScrollRef: Ref<HTMLElement | null>;
  scrollLeft: Ref<number>;
  virtualFkRules: Ref<VirtualFkRule[]>;
  childRelations: ComputedRef<ChildTableRelation[]>;
  columnEnumDictMap: ComputedRef<Record<string, EnumDictEntry[]>>;
  cellCtxMenu: { visible: boolean; x: number; y: number; origIdx: number; col: string };
  headerCtxMenu: { visible: boolean; x: number; y: number; col: string };
  getFkForCol: (colName: string) => ForeignKeyMeta | undefined;
  toggleResultColumnVisible: (colName: string) => void;
  syncValueViewerDraft: () => void;
  dismissAllGridPopups: () => void;
  notifyViewReadOnly: (actionDesc?: string) => void;
  ensureDraft: (tabId: string) => GridDraftStateLike;
  runUndoableDraftMutation: (label: string, mutator: (draft: GridDraftStateLike) => void) => void;
  coerceInputValue: (text: string, sample: unknown) => unknown;
  openMasterDetailPanel: (direction?: 'both' | 'parents' | 'children') => void;
  setContextCellNull: () => void;
  stageCellChanges: (changes: GridCellChangeItem[], labelPrefix: string) => void;
  notify: (msg: string, level?: 'info' | 'warn' | 'error') => void;
  emitNavigateRelatedRows: (payload: {
    tab: ResultTabItem;
    direction: 'parent' | 'child';
    sourceTable: string;
    sourceColumn: string;
    targetTable: string;
    targetColumn: string;
    value: unknown;
    origin: 'physical' | 'virtual' | 'convention';
  }) => void;
  emitJumpForeignKey: (tab: ResultTabItem, fk: ForeignKeyMeta, val: unknown) => void;
}

export function useResultGridOmniHelpers(deps: UseResultGridOmniHelpersDeps) {
  // v0.10.28 Flagship Grid Drawers & Footer State
  const showRecordFormDrawer = ref(false);
  const recordFormInitialTab = ref<'form' | 'upsert'>('form');
  const showGridTotalsFooter = ref(false);
  const showSpatialLayerModal = ref(false);

  function toggleRecordFormDrawer(tab: 'form' | 'upsert' = 'form') {
    if (showRecordFormDrawer.value && recordFormInitialTab.value === tab) {
      showRecordFormDrawer.value = false;
      return;
    }
    recordFormInitialTab.value = tab;
    showRecordFormDrawer.value = true;
  }

  function handleAppendDraftRowsFromFormDrawer(rows: Array<Record<string, unknown>>) {
    const res = deps.currentResult.value;
    if (!res || rows.length === 0) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('新增数据行');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法新增行', 'warn');
      return;
    }
    let firstIdx = 0;
    deps.runUndoableDraftMutation(`表单向导追加 ${rows.length} 行`, (draft) => {
      firstIdx = draft.inserted.length;
      for (const r of rows) {
        const fullRow: Record<string, unknown> = {};
        for (const col of res.columns) {
          fullRow[col] = Object.prototype.hasOwnProperty.call(r, col) ? r[col] : null;
        }
        draft.inserted.push(fullRow);
      }
    });
    deps.selectedIsInserted.value = true;
    deps.selectedRowOrigIdx.value = firstIdx;
    deps.syncValueViewerDraft();
    deps.notify(`已追加 ${rows.length} 行至网格待提交区`);
  }

  // ==================== Wide-Table Ctrl+F12 Column Fuzzy Jump ====================
  const showColJumpModal = ref(false);
  const colJumpQuery = ref('');
  const colJumpActiveIdx = ref(0);
  const colJumpInputRef = ref<HTMLInputElement | null>(null);

  const colJumpDescriptors = computed<ColumnJumpDescriptor[]>(() => {
    const res = deps.currentResult.value;
    if (!res) return [];
    const metaMap = new Map<string, ColumnMeta>();
    for (const m of res.columnMeta ?? []) {
      metaMap.set(m.name.toLowerCase(), m);
    }
    const pkSet = new Set(res.primaryKeys.map((p) => p.toLowerCase()));
    const hidden = deps.hiddenColsSet.value;
    return deps.orderedAllColumns.value.map((name, index) => {
      const meta = metaMap.get(name.toLowerCase());
      const fk = deps.getFkForCol(name);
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
    if (!deps.currentResult.value || deps.currentResult.value.columns.length === 0) return;
    deps.dismissAllGridPopups();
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
    deps.toggleResultColumnVisible(item.name);
  }

  async function jumpToColumnInGrid(colName: string) {
    const res = deps.currentResult.value;
    if (!res || !colName) return;
    showColJumpModal.value = false;
    if (deps.hiddenColsSet.value.has(colName)) {
      deps.toggleResultColumnVisible(colName);
      await nextTick();
    }
    const scIdx = deps.scrollableColumns.value.indexOf(colName);
    if (scIdx >= 0 && deps.gridScrollRef.value) {
      const widths = deps.scrollableColWidthsPx.value;
      let targetLeft = 0;
      for (let i = 0; i < scIdx; i += 1) {
        targetLeft += widths[i] ?? 130;
      }
      const nextScroll = Math.max(0, targetLeft - 80);
      deps.gridScrollRef.value.scrollLeft = nextScroll;
      deps.scrollLeft.value = nextScroll;
    }

    const colIdx = deps.colOrderIndexMap.value.get(colName);
    const rows = deps.displayedRows.value;
    const curDispRow = Math.max(
      0,
      rows.findIndex((r) => r.origIdx === deps.selectedRowOrigIdx.value),
    );
    deps.selectedIsInserted.value = false;
    if (rows[curDispRow]) {
      deps.selectedRowOrigIdx.value = rows[curDispRow].origIdx;
    }
    deps.selectedColName.value = colName;
    if (colIdx !== undefined && rows.length > 0) {
      deps.rangeAnchor.value = { dispRow: curDispRow, colIdx };
      deps.rangeEnd.value = { dispRow: curDispRow, colIdx };
    }
    deps.syncValueViewerDraft();
    await nextTick();
    deps.gridScrollRef.value?.focus();
    deps.notify(`已定位并聚焦列 [${colName}]`);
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

  // ==================== Bidirectional F4 Related Rows Navigation ====================
  const relatedNavMenu = reactive({
    visible: false,
    x: 0,
    y: 0,
    col: '',
    origIdx: 0,
    activeIdx: 0,
  });

  const relatedNavRowObj = computed<Record<string, unknown> | null>(() => {
    const res = deps.currentResult.value;
    if (!res) return null;
    if (deps.selectedIsInserted.value) {
      return deps.activeDraft.value?.inserted[relatedNavMenu.origIdx] ?? null;
    }
    const orig = res.rows[relatedNavMenu.origIdx] ?? deps.displayedRows.value[0]?.row ?? null;
    if (!orig) return null;
    const mods = deps.activeDraft.value?.modified[relatedNavMenu.origIdx];
    return mods ? { ...orig, ...mods } : orig;
  });

  const relatedNavData = computed<BidirectionalRelationsResult>(() => {
    const res = deps.currentResult.value;
    if (!res) return { parents: [], children: [] };
    return buildBidirectionalRelations({
      currentTable: deps.effectiveTargetTable.value || res.sourceTable || '',
      activeColumn: relatedNavMenu.col,
      row: relatedNavRowObj.value,
      physicalFks: res.foreignKeys ?? [],
      virtualFkRules: deps.virtualFkRules.value,
      childRelations: deps.childRelations.value,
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
    const res = deps.currentResult.value;
    if (!res) return;
    const col = colOverride || deps.selectedColName.value || deps.visibleColumns.value[0] || '';
    const origIdx = origIdxOverride ?? deps.selectedRowOrigIdx.value;
    let x = Math.round(window.innerWidth / 2 - 175);
    let y = Math.round(window.innerHeight / 2 - 160);
    if (trigger && trigger !== 'keyboard') {
      x = trigger.clientX;
      y = trigger.clientY;
    } else if (deps.gridScrollRef.value) {
      const sel = deps.gridScrollRef.value.querySelector('td.selected-cell');
      const rect = (sel instanceof HTMLElement ? sel : deps.gridScrollRef.value).getBoundingClientRect();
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
    deps.cellCtxMenu.visible = false;
    deps.headerCtxMenu.visible = false;
    relatedNavMenu.visible = true;
  }

  function openRelatedNavFromContext() {
    const { x, y, col, origIdx } = deps.cellCtxMenu;
    deps.cellCtxMenu.visible = false;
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
    const res = deps.currentResult.value;
    if (!res) return;
    relatedNavMenu.visible = false;
    if (target.value === null || target.value === undefined) {
      deps.notify(`关联列 [${target.sourceColumn}] 当前值为 NULL，无法跳转`, 'warn');
      return;
    }
    deps.emitNavigateRelatedRows({
      tab: res,
      direction: target.direction,
      sourceTable: target.sourceTable,
      sourceColumn: target.sourceColumn,
      targetTable: target.targetTable,
      targetColumn: target.targetColumn,
      value: target.value,
      origin: target.origin,
    });

    const vProps = deps.currentInstance?.vnode.props as Record<string, unknown> | null | undefined;
    const hasParentHandler = Boolean(
      vProps && (vProps.onNavigateRelatedRows || vProps['onNavigate-related-rows']),
    );

    if (target.direction === 'parent') {
      if (!hasParentHandler || forceOpenNewTab) {
        deps.emitJumpForeignKey(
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

    deps.selectedIsInserted.value = false;
    deps.selectedRowOrigIdx.value = relatedNavMenu.origIdx;
    deps.openMasterDetailPanel('children');
    if (forceOpenNewTab) {
      deps.emitJumpForeignKey(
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

  // ==================== CellPreviewDrawer & RecordFormViewDrawer Bridge ====================
  const activeDrawerRowValues = computed<Record<string, unknown> | null>(() => {
    const res = deps.currentResult.value;
    if (!res) return null;
    if (deps.selectedIsInserted.value) {
      return deps.activeDraft.value?.inserted[deps.selectedRowOrigIdx.value] ?? null;
    }
    const orig = res.rows[deps.selectedRowOrigIdx.value];
    if (!orig) return null;
    const mods = deps.activeDraft.value?.modified[deps.selectedRowOrigIdx.value];
    return mods ? { ...orig, ...mods } : orig;
  });

  const currentDrawerRowPos = computed(() => {
    if (deps.selectedIsInserted.value) {
      return deps.displayedRows.value.length + deps.selectedRowOrigIdx.value;
    }
    const pos = deps.displayedRows.value.findIndex((r) => r.origIdx === deps.selectedRowOrigIdx.value);
    return pos >= 0 ? pos : 0;
  });

  const drawerColumnsMeta = computed<DrawerColumnMetaItem[]>(() => {
    const res = deps.currentResult.value;
    if (!res) return [];
    const metaMap = new Map<string, ColumnMeta>();
    for (const m of res.columnMeta ?? []) {
      metaMap.set(m.name.toLowerCase(), m);
    }
    const pkSet = new Set(res.primaryKeys.map((p) => p.toLowerCase()));
    return res.columns.map((col) => {
      const meta = metaMap.get(col.toLowerCase());
      const dict = deps.columnEnumDictMap.value[col] ?? [];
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
    if (deps.selectedIsInserted.value) {
      return new Set(deps.currentResult.value?.columns ?? []);
    }
    const mods = deps.activeDraft.value?.modified[deps.selectedRowOrigIdx.value];
    return new Set(mods ? Object.keys(mods) : []);
  });

  function handleDrawerEditRecordCell(payload: { column: string; value: unknown; isNull: boolean }) {
    const res = deps.currentResult.value;
    if (!res || !payload.column) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('修改表单数据');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法修改结果集', 'warn');
      return;
    }
    const col = payload.column;
    const rowIdx = deps.selectedRowOrigIdx.value;
    if (deps.selectedIsInserted.value) {
      deps.runUndoableDraftMutation(`表单编辑新增行 [${col}]`, (draft) => {
        const targetRow = draft.inserted[rowIdx];
        if (targetRow) {
          targetRow[col] = payload.isNull ? null : payload.value;
        }
      });
      deps.syncValueViewerDraft();
      return;
    }
    const origVal = res.rows[rowIdx]?.[col];
    const nextVal = payload.isNull
      ? null
      : typeof payload.value === 'string'
        ? deps.coerceInputValue(payload.value, origVal)
        : payload.value;
    deps.runUndoableDraftMutation(`表单编辑 [${col}]`, (draft) => {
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
    deps.syncValueViewerDraft();
  }

  function handleDrawerUploadCellBinary(payload: {
    column: string;
    value: string;
    filename: string;
    byteLength: number;
    encoding: 'hex' | 'base64';
  }) {
    const res = deps.currentResult.value;
    if (!res || !payload.column) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('写入二进制文件');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法写入二进制内容', 'warn');
      return;
    }
    handleDrawerEditRecordCell({
      column: payload.column,
      value: payload.value,
      isNull: false,
    });
    deps.notify(
      `已将文件 ${payload.filename}（${payload.byteLength.toLocaleString()} B · ${
        payload.encoding === 'hex' ? 'Hex' : 'Base64'
      }）写入 [${payload.column}] 暂存区`,
    );
  }

  // ==================== Paste as INSERT Rows, Ctrl+D Clone & Quick Generators ====================
  const showPasteInsertModal = ref(false);
  const pasteInsertDraftText = ref('');
  const showQuickFillSubmenu = ref(false);

  const pasteInsertPreview = computed(() => {
    const res = deps.currentResult.value;
    if (!res || !pasteInsertDraftText.value.trim()) {
      return {
        format: 'empty' as const,
        usedHeaderMapping: false,
        matchedColumns: [] as string[],
        rows: [] as Array<Record<string, unknown>>,
      };
    }
    return parseClipboardToInsertRows(
      pasteInsertDraftText.value,
      deps.visibleColumns.value,
      res.primaryKeys,
    );
  });

  function commitParsedInsertRowsFromText(rawText: string): boolean {
    const res = deps.currentResult.value;
    if (!res) return false;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('新增数据行');
      return false;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法新增行', 'warn');
      return false;
    }
    const parsed = parseClipboardToInsertRows(rawText, deps.visibleColumns.value, res.primaryKeys);
    if (parsed.rows.length === 0) {
      deps.notify(
        '剪贴板内容未解析出可新增的数据行（支持 Excel TSV / CSV / Markdown / JSON 数组）',
        'warn',
      );
      return false;
    }
    const rowsToAdd = parsed.rows.slice(0, 2000);
    let firstInsertedIdx = 0;
    deps.runUndoableDraftMutation(
      `粘贴新增 ${rowsToAdd.length} 行 (${parsed.format.toUpperCase()})`,
      (draft) => {
        firstInsertedIdx = draft.inserted.length;
        for (const parsedRow of rowsToAdd) {
          const fullRow: Record<string, unknown> = {};
          for (const col of res.columns) {
            fullRow[col] = Object.prototype.hasOwnProperty.call(parsedRow, col) ? parsedRow[col] : '';
          }
          draft.inserted.push(fullRow);
        }
      },
    );
    deps.selectedIsInserted.value = true;
    deps.selectedRowOrigIdx.value = firstInsertedIdx;
    deps.selectedColName.value = parsed.matchedColumns[0] ?? deps.visibleColumns.value[0] ?? '';
    deps.syncValueViewerDraft();
    deps.notify(
      `已从 ${parsed.format.toUpperCase()} 解析新增 ${rowsToAdd.length} 行（${
        parsed.usedHeaderMapping ? '已按表头自动映射列' : '按可见列顺序映射'
      }），点击上方变更栏即可预览/执行 INSERT`,
    );
    return true;
  }

  async function pasteClipboardAsInsertRows() {
    const res = deps.currentResult.value;
    if (!res) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('新增数据行');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法新增行', 'warn');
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
      // Fallback to dialog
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
    const res = deps.currentResult.value;
    if (!res) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('克隆新增行');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法新增行', 'warn');
      return;
    }
    const targetIdx = rowIdxOverride ?? deps.selectedRowOrigIdx.value;
    const draft = deps.ensureDraft(res.id);
    const baseRow =
      rowIdxOverride === undefined && deps.selectedIsInserted.value
        ? draft.inserted[targetIdx]
        : res.rows[targetIdx]
          ? { ...res.rows[targetIdx], ...(draft.modified[targetIdx] ?? {}) }
          : null;
    if (!baseRow) {
      deps.notify('请先选择要克隆的数据行', 'warn');
      return;
    }
    const { clonedRow, clearedPkColumns } = cloneRowForInsert(
      baseRow,
      res.columns,
      res.primaryKeys,
      res.columnMeta,
    );
    let newIdx = 0;
    deps.runUndoableDraftMutation('克隆当前行为新增行', (d) => {
      d.inserted.push(clonedRow);
      newIdx = d.inserted.length - 1;
    });
    deps.selectedIsInserted.value = true;
    deps.selectedRowOrigIdx.value = newIdx;
    deps.syncValueViewerDraft();
    const pkHint =
      clearedPkColumns.length > 0 ? `（已自动清空自增主键 ${clearedPkColumns.join(', ')}）` : '';
    deps.notify(`已克隆当前行为待新增行${pkHint}`);
  }

  function applyQuickCellValue(kind: 'null' | 'default' | 'uuid_v4' | 'uuid_v7' | 'now') {
    const res = deps.currentResult.value;
    if (!res) return;
    const col = deps.cellCtxMenu.col || deps.selectedColName.value;
    const origIdx = deps.cellCtxMenu.col ? deps.cellCtxMenu.origIdx : deps.selectedRowOrigIdx.value;
    if (!col) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('修改单元格数据');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法修改单元格', 'warn');
      return;
    }

    if (kind === 'null') {
      if (deps.cellCtxMenu.col) {
        deps.setContextCellNull();
      } else {
        deps.stageCellChanges([{ origIdx, col, newValue: null }], `置 NULL [${col}]`);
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

    if (deps.selectedIsInserted.value && !deps.cellCtxMenu.col) {
      deps.runUndoableDraftMutation(label, (draft) => {
        const r = draft.inserted[origIdx];
        if (r) r[col] = nextVal;
      });
      deps.syncValueViewerDraft();
      deps.notify(`已${label}`);
      return;
    }

    deps.stageCellChanges([{ origIdx, col, newValue: nextVal }], `已${label}，共`);
  }

  return {
    showRecordFormDrawer,
    recordFormInitialTab,
    showGridTotalsFooter,
    showSpatialLayerModal,
    toggleRecordFormDrawer,
    handleAppendDraftRowsFromFormDrawer,
    showColJumpModal,
    colJumpQuery,
    colJumpActiveIdx,
    colJumpInputRef,
    colJumpMatches,
    openColJumpModal,
    closeColJumpModal,
    jumpToColumnInGrid,
    onColJumpKeydown,
    relatedNavMenu,
    relatedNavData,
    relatedNavFlatItems,
    openRelatedNavMenu,
    openRelatedNavFromContext,
    closeRelatedNavMenu,
    executeRelatedNavTarget,
    activeDrawerRowValues,
    currentDrawerRowPos,
    drawerColumnsMeta,
    selectedRowDirtyColumns,
    handleDrawerEditRecordCell,
    handleDrawerUploadCellBinary,
    showPasteInsertModal,
    pasteInsertDraftText,
    showQuickFillSubmenu,
    pasteInsertPreview,
    pasteClipboardAsInsertRows,
    confirmPasteInsertModal,
    cloneCurrentRowForInsert,
    applyQuickCellValue,
  };
}

export type _UnusedBoundsRef = GridSelectionBounds;
