import { computed, reactive, ref, watch, type ComputedRef, type Ref } from 'vue';
import type { BatchColumnEditResult, BatchColumnRowItem } from '../components/BatchColumnEditModal.vue';
import type { GridMutationPreviewPayload, ResultTabItem } from '../components/ResultGrid.vue';
import {
  decodeBase64Safe,
  decodeHexToUtf8,
  decodeJwtToken,
  decodeUrlSafe,
  detectImageDataUri,
  formatHexDump,
} from '../utils/commercialTools';
import {
  decodeUnixTimestampHint,
  generateSingleCellUpdatePlan,
  type GridMutationPlan,
  type GridUpdateMergeMode,
} from '../utils/sqlTools';
import type { GridCellChangeItem } from '../utils/gridRangeTools';
import {
  STUDIO_DATA_EXTRACTORS,
  computeCellDataBarPercent,
  computeHeatmapCellStyle,
  computeNumericColumnDistribution,
  extractStudioData,
  type CellDataBarPercent,
  type HeatmapCellStyle,
  type HeatmapPalette,
  type NumericColumnDistribution,
  type StudioExtractorFormat,
} from '../utils/zenithStudioTools';

export interface GridDraftLike {
  modified: Record<number, Record<string, unknown>>;
  inserted: Array<Record<string, unknown>>;
  deleted: number[];
  overrideTable?: string;
  preferredKeyColumns?: string[];
}

export interface EditingCellLike {
  isInserted: boolean;
  rowIdx: number;
  col: string;
  draftText: string;
  setNullFlag: boolean;
}

export interface UseResultGridZenithHelpersDeps {
  currentResult: ComputedRef<ResultTabItem | null>;
  activeDraft: ComputedRef<GridDraftLike | null | undefined>;
  effectiveTargetTable: ComputedRef<string>;
  isTargetView: ComputedRef<boolean>;
  visibleColumns: ComputedRef<string[]>;
  displayedRows: ComputedRef<Array<{ origIdx: number; row: Record<string, unknown> }>>;
  deletedRowSet: ComputedRef<Set<number>>;
  hasMultiCellRange: ComputedRef<boolean>;
  selectedIsInserted: Ref<boolean>;
  selectedRowOrigIdx: Ref<number>;
  selectedColName: Ref<string>;
  editingCell: Ref<EditingCellLike | null>;
  valueViewerDraft: Ref<string>;
  instantEditExecute: Ref<boolean>;
  ensureDraft: (tabId: string) => GridDraftLike;
  runUndoableDraftMutation: (label: string, mutator: (draft: GridDraftLike) => void) => void;
  buildCurrentMutationPlan: () => GridMutationPlan | null;
  triggerPreviewMutations: (opts?: {
    mergeMode?: GridUpdateMergeMode;
    preferredKeyColumns?: string[];
  }) => void;
  applyUniformValueToRange: (rawText: string, setNull: boolean, colTargetOverride?: string) => void;
  stageCellChanges: (changes: GridCellChangeItem[], noticePrefix: string) => number;
  coerceInputValue: (text: string, sample: unknown) => unknown;
  triggerSavedFlash: (origIdx: number, col: string) => void;
  copyText: (text: string) => Promise<void> | void;
  notifyViewReadOnly: (actionDesc?: string) => void;
  notify: (msg: string, level?: 'info' | 'warn' | 'error') => void;
  emitResolveTableKeys: (tab: ResultTabItem, tableName: string) => void;
  emitExecuteGridSqlDirect: (
    payload: GridMutationPreviewPayload,
    sql: string,
    opts?: {
      inPlaceCell?: { origIdx: number; col: string; newVal: unknown };
      onDone?: (ok: boolean, err?: string) => void;
    },
  ) => void;
}

export function useResultGridZenithHelpers(deps: UseResultGridZenithHelpersDeps) {
  // ==================== v0.10.29 Heatmap, Sparklines, Live Tail & 12 Extractors ====================
  const showHeatmap = ref(false);
  const heatmapPalette = ref<HeatmapPalette>('blue');
  const showSparklines = ref(false);
  const showLiveTableTail = ref(false);

  const numericColDistMap = computed<Record<string, NumericColumnDistribution>>(() => {
    if (!showHeatmap.value && !showSparklines.value) return {};
    if (!deps.currentResult.value) return {};
    return computeNumericColumnDistribution(
      deps.visibleColumns.value,
      deps.displayedRows.value.map((r) => r.row),
    );
  });

  function getCellHeatmapStyle(col: string, val: unknown): HeatmapCellStyle | null {
    if (!showHeatmap.value) return null;
    return computeHeatmapCellStyle(val, numericColDistMap.value[col], heatmapPalette.value);
  }

  function getCellDataBarPct(col: string, val: unknown): CellDataBarPercent | null {
    return computeCellDataBarPercent(val, numericColDistMap.value[col]);
  }

  async function runZenithStudioExtractor(format: StudioExtractorFormat) {
    const res = deps.currentResult.value;
    if (!res) return;
    const rows = deps.displayedRows.value.map((r) => r.row);
    const meta = STUDIO_DATA_EXTRACTORS.find((e) => e.format === format);
    const output = extractStudioData(format, deps.visibleColumns.value, rows, {
      tableName: deps.effectiveTargetTable.value || res.sourceTable || 'query_result',
    });
    await deps.copyText(output);
    deps.notify(`已通过「${meta?.label ?? format}」提取并复制 ${rows.length} 行数据`);
  }

  function handleTransposedCellEdit(payload: {
    origIdx: number;
    column: string;
    newValue: unknown;
    isNull: boolean;
  }) {
    deps.stageCellChanges(
      [
        {
          origIdx: payload.origIdx,
          col: payload.column,
          newValue: payload.isNull ? null : payload.newValue,
        },
      ],
      `转置矩阵修改 [${payload.column}]`,
    );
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
    const res = deps.currentResult.value;
    if (!res || deps.displayedRows.value.length === 0) return false;
    const delCount = deps.activeDraft.value?.deleted.length ?? 0;
    if (delCount === 0) return true;
    const deletedSet = deps.deletedRowSet.value;
    return deps.displayedRows.value.some((item) => !deletedSet.has(item.origIdx));
  });

  const batchEditablePageRows = computed<BatchColumnRowItem[]>(() => {
    if (!batchColModal.visible) return [];
    const res = deps.currentResult.value;
    if (!res) return [];
    const deletedSet = deps.deletedRowSet.value;
    return deps.displayedRows.value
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
    const res = deps.currentResult.value;
    if (!res) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly('批量修改数据');
      return;
    }
    if (res.readOnly) {
      deps.notify('当前数据源为只读模式，无法修改结果集', 'warn');
      return;
    }
    if (!hasEditablePageRows.value) {
      deps.notify('当前页没有可修改的数据行', 'warn');
      return;
    }
    const tableName = deps.effectiveTargetTable.value.trim();
    if (tableName && res.primaryKeys.length === 0) {
      deps.emitResolveTableKeys(res, tableName);
    }
    const defaultScope = opts?.scope ?? (deps.hasMultiCellRange.value ? 'range' : 'page');
    batchColModal.initialCol = opts?.col ?? (defaultScope === 'range' ? '' : deps.selectedColName.value ?? '');
    batchColModal.initialValue = opts?.value ?? '';
    batchColModal.initialSetNull = Boolean(opts?.setNull);
    batchColModal.initialScope = defaultScope;
    batchColModal.visible = true;
  }

  function openBatchEditFromFloatingCell() {
    const ed = deps.editingCell.value;
    if (!ed || ed.isInserted) return;
    const col = ed.col;
    const val = ed.draftText;
    const isNull = ed.setNullFlag;
    deps.editingCell.value = null;
    openBatchColumnEdit({
      col,
      value: val,
      setNull: isNull,
      scope: deps.hasMultiCellRange.value ? 'range' : 'page',
    });
  }

  function applyFloatingEditToSelectedRange() {
    const ed = deps.editingCell.value;
    if (!ed || ed.isInserted || !deps.hasMultiCellRange.value) return;
    const valText = ed.draftText;
    const isNull = ed.setNullFlag;
    deps.editingCell.value = null;
    deps.applyUniformValueToRange(valText, isNull, '__ALL__');
  }

  function handleApplyBatchColumnEdit(result: BatchColumnEditResult) {
    const res = deps.currentResult.value;
    if (!res) return;
    const cols =
      result.targetColumns && result.targetColumns.length > 0
        ? result.targetColumns
        : [result.targetColumn];
    let changedCells = 0;
    deps.runUndoableDraftMutation(
      `批量修改 ${cols.length > 1 ? `${cols.length} 列` : `[${cols[0]}]`}`,
      (draft) => {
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
      },
    );
    batchColModal.visible = false;
    syncValueViewerDraft();

    if (result.openPreviewModal) {
      deps.triggerPreviewMutations({
        mergeMode: result.mergeMode,
        preferredKeyColumns: result.preferredKeyColumns,
      });
    } else {
      const colDesc = cols.length > 1 ? `${cols.length} 列（${changedCells} 格）` : `[${cols[0]}]`;
      deps.notify(
        `已将 ${result.targetRowIndices.length} 行的 ${colDesc} 批量暂存，点击「预览 / 编辑 SQL」即可核对每条主键 UPDATE`,
      );
    }
  }

  watch(
    () => [deps.currentResult.value?.id, deps.activeDraft.value?.overrideTable] as const,
    ([, overrideTbl]) => {
      const res = deps.currentResult.value;
      const clean = (overrideTbl || '').trim();
      if (res && !res.sourceTable && clean && res.dbName) {
        deps.emitResolveTableKeys(res, clean);
      }
    },
  );

  function triggerDirectBatchMutations() {
    const res = deps.currentResult.value;
    if (!res) return;
    const plan = deps.buildCurrentMutationPlan();
    if (!plan) return;
    if (res.profileEnv === 'PROD') {
      deps.triggerPreviewMutations();
      return;
    }
    const sqlText = plan.statements.join('\n');
    deps.emitExecuteGridSqlDirect(
      {
        resultTabId: res.id,
        profileId: res.profileId,
        profileName: res.profileName,
        profileEnv: res.profileEnv,
        dbName: res.dbName,
        tableName: deps.effectiveTargetTable.value.trim(),
        plan,
      },
      sqlText,
    );
  }

  function copyMutationsSql() {
    const plan = deps.buildCurrentMutationPlan();
    if (!plan) return;
    void deps.copyText(plan.statements.join('\n'));
  }

  function revertCurrentDraft() {
    if (!deps.currentResult.value) return;
    deps.runUndoableDraftMutation('清空全部未提交修改', (draft) => {
      draft.modified = {};
      draft.deleted = [];
      draft.inserted = [];
    });
    deps.editingCell.value = null;
    syncValueViewerDraft();
    deps.notify('已撤销当前结果集的全部未提交修改（按 Ctrl+Z 可恢复）');
  }

  // ==================== Value Viewer Decoders & Cell Apply ====================
  const inspectedRawValue = computed(() => {
    const res = deps.currentResult.value;
    if (!res || !deps.selectedColName.value) return undefined;
    const draft = deps.activeDraft.value;
    if (deps.selectedIsInserted.value) {
      return draft?.inserted[deps.selectedRowOrigIdx.value]?.[deps.selectedColName.value];
    }
    if (
      draft?.modified[deps.selectedRowOrigIdx.value] &&
      Object.prototype.hasOwnProperty.call(
        draft.modified[deps.selectedRowOrigIdx.value],
        deps.selectedColName.value,
      )
    ) {
      return draft.modified[deps.selectedRowOrigIdx.value][deps.selectedColName.value];
    }
    return res.rows[deps.selectedRowOrigIdx.value]?.[deps.selectedColName.value];
  });

  function syncValueViewerDraft() {
    const val = inspectedRawValue.value;
    if (val === null || val === undefined) {
      deps.valueViewerDraft.value = '';
      return;
    }
    if (typeof val === 'object') {
      deps.valueViewerDraft.value = JSON.stringify(val, null, 2);
      return;
    }
    const str = String(val);
    if ((str.startsWith('{') && str.endsWith('}')) || (str.startsWith('[') && str.endsWith(']'))) {
      try {
        deps.valueViewerDraft.value = JSON.stringify(JSON.parse(str), null, 2);
        return;
      } catch {
        // fall through
      }
    }
    deps.valueViewerDraft.value = str;
  }

  const inspectedTimestampHint = computed(() => decodeUnixTimestampHint(inspectedRawValue.value));
  const decodedBase64Result = computed(() => decodeBase64Safe(deps.valueViewerDraft.value));
  const decodedUrlResult = computed(() => decodeUrlSafe(deps.valueViewerDraft.value));
  const decodedJwtResult = computed(() => decodeJwtToken(deps.valueViewerDraft.value));
  const decodedHexResult = computed(() => decodeHexToUtf8(deps.valueViewerDraft.value));
  const decodedHexDumpText = computed(() => formatHexDump(deps.valueViewerDraft.value));
  const decodedImageUri = computed(() => detectImageDataUri(deps.valueViewerDraft.value));

  function formatValueViewerJson(pretty: boolean) {
    const text = deps.valueViewerDraft.value.trim();
    if (!text) return;
    try {
      const parsed = JSON.parse(text);
      deps.valueViewerDraft.value = pretty ? JSON.stringify(parsed, null, 2) : JSON.stringify(parsed);
    } catch {
      deps.notify('当前值不是合法的 JSON 格式，无法格式化/压缩');
    }
  }

  function applyValueViewerEdit(setNull = false) {
    const res = deps.currentResult.value;
    if (!res || !deps.selectedColName.value) return;
    if (deps.isTargetView.value) {
      deps.notifyViewReadOnly(setNull ? '设为 NULL' : '修改数据');
      return;
    }
    if (res.readOnly) return;
    const draft = deps.ensureDraft(res.id);
    if (deps.selectedIsInserted.value) {
      deps.runUndoableDraftMutation(`编辑新增行 [${deps.selectedColName.value}]`, (d) => {
        const row = d.inserted[deps.selectedRowOrigIdx.value];
        if (row) row[deps.selectedColName.value] = setNull ? null : deps.valueViewerDraft.value;
      });
      deps.notify(`已更新新增行单元格 [${deps.selectedColName.value}]，确认后提交`);
      return;
    }

    const origRow = res.rows[deps.selectedRowOrigIdx.value];
    const origVal = origRow?.[deps.selectedColName.value];
    const nextVal = setNull ? null : deps.coerceInputValue(deps.valueViewerDraft.value, origVal);
    const tableName = deps.effectiveTargetTable.value.trim();

    if (deps.instantEditExecute.value && tableName && origRow) {
      const plan = generateSingleCellUpdatePlan({
        tableName,
        dbName: res.dbName,
        engineKey: res.engineKey,
        columns: res.columns,
        primaryKeys: res.primaryKeys,
        uniqueKeys: res.uniqueKeys,
        preferredKeyColumns: deps.activeDraft.value?.preferredKeyColumns,
        originalRow: origRow,
        targetColumn: deps.selectedColName.value,
        newValue: nextVal,
      });
      if (!plan) {
        deps.notify('当前值未发生变化，无需执行 SQL');
        return;
      }
      const colName = deps.selectedColName.value;
      const rowIdx = deps.selectedRowOrigIdx.value;
      deps.emitExecuteGridSqlDirect(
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
              deps.triggerSavedFlash(rowIdx, colName);
            } else if (err) {
              deps.notify(`SQL 执行失败: ${err}`);
            }
          },
        },
      );
      return;
    }

    deps.runUndoableDraftMutation(
      setNull ? `置 NULL [${deps.selectedColName.value}]` : `编辑单元格 [${deps.selectedColName.value}]`,
      (d) => {
        if (!d.modified[deps.selectedRowOrigIdx.value]) d.modified[deps.selectedRowOrigIdx.value] = {};
        d.modified[deps.selectedRowOrigIdx.value][deps.selectedColName.value] = nextVal;
      },
    );
    deps.notify(`已更新单元格 [${deps.selectedColName.value}]，可点击变更栏直接执行`);
  }

  return {
    showHeatmap,
    heatmapPalette,
    showSparklines,
    showLiveTableTail,
    numericColDistMap,
    getCellHeatmapStyle,
    getCellDataBarPct,
    runZenithStudioExtractor,
    handleTransposedCellEdit,
    batchColModal,
    hasEditablePageRows,
    batchEditablePageRows,
    openBatchColumnEdit,
    openBatchEditFromFloatingCell,
    applyFloatingEditToSelectedRange,
    handleApplyBatchColumnEdit,
    triggerDirectBatchMutations,
    copyMutationsSql,
    revertCurrentDraft,
    inspectedRawValue,
    syncValueViewerDraft,
    inspectedTimestampHint,
    decodedBase64Result,
    decodedUrlResult,
    decodedJwtResult,
    decodedHexResult,
    decodedHexDumpText,
    decodedImageUri,
    formatValueViewerJson,
    applyValueViewerEdit,
  };
}
