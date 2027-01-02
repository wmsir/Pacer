import { computed, ref, type ComputedRef, type Ref } from 'vue';
import { exportRowsXlsx, isTauriRuntime, pickSaveXlsxPath } from '../api/ipc';
import {
  downloadTextFile,
  formatSqlLiteral,
  quoteIdentifier,
  toCsvWithBom,
  toInsertSql,
  toMarkdownTable,
  toTsv,
  toUpdateSql,
} from '../utils/sqlTools';
import {
  formatColumnNamesForCopy,
  type ColumnNameCopyMode,
  type GridSelectionBounds,
} from '../utils/gridRangeTools';
import type { CellWhitespaceInfo } from '../utils/virtualFkAndDict';
import {
  SQL_DEFAULT_SENTINEL,
  deleteCustomExtractor,
  loadCustomExtractors,
  renderCustomExtractor as defaultRenderCustomExtractor,
  upsertCustomExtractor,
  type CustomExtractorTemplate,
} from '../utils/datagripGridTools';
import type { ResultTabItem } from '../components/ResultGrid.vue';

export interface ExportIndexedRow {
  origIdx: number;
  row: Record<string, unknown>;
}

export interface UseResultGridExportsOptions {
  currentResult: ComputedRef<ResultTabItem | null>;
  displayedRows: ComputedRef<ExportIndexedRow[]>;
  visibleColumns: ComputedRef<string[]>;
  orderedDisplayCols: ComputedRef<string[]>;
  selectionBounds: ComputedRef<GridSelectionBounds | null>;
  selectedRowIndices: Ref<number[]>;
  selectedRowOrigIdx: Ref<number>;
  selectedIsInserted: Ref<boolean>;
  selectedColName: Ref<string>;
  effectiveTargetTable: ComputedRef<string>;
  getInsertedRow: (idx: number) => Record<string, unknown> | undefined;
  minimized: ComputedRef<boolean>;
  activeServiceTab: ComputedRef<'result' | 'output' | 'ddl' | 'history' | 'problems'>;
  showExportMenu: Ref<boolean>;
  t: (
    key: 'copiedNotice' | 'copySelectedNotice' | 'copyAllNotice',
    params?: Record<string, string | number>,
  ) => string;
  notify: (message: string, level?: 'info' | 'warn' | 'error') => void;
  renderTemplate?: typeof defaultRenderCustomExtractor;
}

export const EXTRACTOR_TOKEN_CHIPS: ReadonlyArray<{ label: string; token: string }> = [
  { label: '表名 {{table}}', token: '{{table}}' },
  { label: '循环行 {{#rows}}', token: '{{#rows}}\n\n{{/rows}}' },
  { label: '行 JSON {{jsonRow}}', token: '{{jsonRow}}' },
  { label: '全列 SQL 值 {{sqlValues}}', token: '{{sqlValues}}' },
  { label: '引号列名 {{quotedColumns}}', token: '{{quotedColumns}}' },
  { label: 'SQL 字段值 {{sqlVal col}}', token: '{{sqlVal id}}' },
  { label: '非末行分隔 {{^last}},{{/last}}', token: '{{^last}},{{/last}}' },
];

const COLUMN_STATS_SAMPLE_LIMIT = 10_000;

export function formatGridCell(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (val === SQL_DEFAULT_SENTINEL) return 'DEFAULT';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

export function formatGridWhitespaceHint(ws: CellWhitespaceInfo): string {
  const bits: string[] = [];
  if (ws.isEmptyString) bits.push('空字符串 ""');
  if (ws.leadingSpaces > 0) bits.push(`前导空格 ${ws.leadingSpaces}`);
  if (ws.trailingSpaces > 0) bits.push(`尾随空格 ${ws.trailingSpaces}`);
  if (ws.hasTab) bits.push('含 TAB');
  if (ws.hasNewline) bits.push(`换行 ${ws.crlfCount + ws.lfCount + ws.crCount}`);
  if (ws.hasZeroWidth) bits.push(`零宽字符 ${ws.zeroWidthCount}`);
  return bits.join(' · ');
}

function formatSqlInLiteral(val: unknown): string {
  if (typeof val === 'number' && Number.isFinite(val)) return String(val);
  const raw = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return `'${raw.replace(/'/g, "''")}'`;
}

function cellToClipboardText(v: unknown): string {
  if (v === null || v === undefined) return '';
  const s = typeof v === 'object' ? JSON.stringify(v) : String(v);
  return s.replace(/[\t\r\n]+/g, ' ');
}

export function useResultGridExports(opts: UseResultGridExportsOptions) {
  const renderTpl = opts.renderTemplate ?? defaultRenderCustomExtractor;

  async function copyText(text: string) {
    try {
      await navigator.clipboard.writeText(text);
      opts.notify(opts.t('copiedNotice'));
    } catch {
      opts.notify('剪贴板复制失败');
    }
  }

  async function copyTextWithNotice(text: string, notice: string) {
    try {
      await navigator.clipboard.writeText(text);
      opts.notify(notice);
    } catch {
      opts.notify('剪贴板复制失败');
    }
  }

  function getCopyTargetSlice(): {
    cols: string[];
    rows: Record<string, unknown>[];
    isSelection: boolean;
  } {
    if (opts.selectedRowIndices.value.length > 0) {
      const set = new Set(opts.selectedRowIndices.value);
      const rows = opts.displayedRows.value.filter((r) => set.has(r.origIdx)).map((r) => r.row);
      if (rows.length > 0) {
        return { cols: opts.visibleColumns.value, rows, isSelection: true };
      }
    }
    const b = opts.selectionBounds.value;
    if (b && (b.r2 > b.r1 || b.c2 > b.c1)) {
      const allCols = opts.orderedDisplayCols.value;
      const allRows = opts.displayedRows.value;
      const c1 = Math.max(0, b.c1);
      const c2 = Math.min(allCols.length - 1, b.c2);
      const r1 = Math.max(0, b.r1);
      const r2 = Math.min(allRows.length - 1, b.r2);
      if (c2 >= c1 && r2 >= r1) {
        const cols = allCols.slice(c1, c2 + 1);
        const rows = allRows.slice(r1, r2 + 1).map((r) => r.row);
        return { cols, rows, isSelection: true };
      }
    }
    return {
      cols: opts.visibleColumns.value,
      rows: opts.displayedRows.value.map((r) => r.row),
      isSelection: false,
    };
  }

  function doExportCsv() {
    const res = opts.currentResult.value;
    if (!res) return;
    const rows = opts.displayedRows.value.map((r) => r.row);
    downloadTextFile(
      `${res.title.replace(/[^\w.-]/g, '_')}.csv`,
      toCsvWithBom(opts.visibleColumns.value, rows),
      'text/csv;charset=utf-8',
    );
    opts.notify('已导出 UTF-8 BOM CSV 文件（Excel 打开不乱码）');
  }

  async function doExportXlsx() {
    const res = opts.currentResult.value;
    if (!res) return;
    if (!isTauriRuntime()) {
      opts.notify('真 Excel (.xlsx) 导出需在桌面端运行时执行；可先使用 CSV / TSV 导出');
      return;
    }
    const cols = opts.visibleColumns.value;
    const rows = opts.displayedRows.value.map((r) => r.row);
    const safeBase = (res.sourceTable || res.title || 'query_result')
      .replace(/[^\w.\-\u4e00-\u9fa5]/g, '_')
      .slice(0, 48);
    try {
      const savePath = await pickSaveXlsxPath(`${safeBase || 'query_result'}.xlsx`);
      if (!savePath) return;
      const count = await exportRowsXlsx(savePath, safeBase || 'QueryResult', cols, rows);
      opts.notify(
        `已导出 Excel (.xlsx)：${count} 行（长整数已按文本防科学计数法）-> ${savePath}`,
      );
    } catch (err) {
      opts.notify(`导出 Excel (.xlsx) 失败: ${String(err)}`);
    }
  }

  function doExportJson() {
    const res = opts.currentResult.value;
    if (!res) return;
    const cols = opts.visibleColumns.value;
    const rows = opts.displayedRows.value.map((r) => {
      const obj: Record<string, unknown> = {};
      for (const c of cols) obj[c] = r.row[c];
      return obj;
    });
    downloadTextFile(
      `${res.title.replace(/[^\w.-]/g, '_')}.json`,
      JSON.stringify(rows, null, 2),
      'application/json;charset=utf-8',
    );
    opts.notify('已导出 JSON 文件');
  }

  function doCopyTsv() {
    const res = opts.currentResult.value;
    if (!res) return;
    const target = getCopyTargetSlice();
    const msg = target.isSelection
      ? opts.t('copySelectedNotice', { count: target.rows.length, format: 'TSV' })
      : opts.t('copyAllNotice', { count: target.rows.length, format: 'TSV' });
    void copyTextWithNotice(toTsv(target.cols, target.rows), msg);
  }

  function doCopyMarkdown() {
    const res = opts.currentResult.value;
    if (!res) return;
    const target = getCopyTargetSlice();
    const msg = target.isSelection
      ? opts.t('copySelectedNotice', { count: target.rows.length, format: 'Markdown' })
      : opts.t('copyAllNotice', { count: target.rows.length, format: 'Markdown' });
    void copyTextWithNotice(toMarkdownTable(target.cols, target.rows), msg);
  }

  function doCopyInsertSql() {
    const res = opts.currentResult.value;
    if (!res) return;
    const tableName = opts.effectiveTargetTable.value || 'target_table';
    const target = getCopyTargetSlice();
    const msg = target.isSelection
      ? opts.t('copySelectedNotice', { count: target.rows.length, format: 'INSERT SQL' })
      : opts.t('copyAllNotice', { count: target.rows.length, format: 'INSERT SQL' });
    void copyTextWithNotice(toInsertSql(tableName, target.cols, target.rows, res.engineKey), msg);
  }

  function doCopyUpdateSql() {
    const res = opts.currentResult.value;
    if (!res) return;
    const tableName = opts.effectiveTargetTable.value || 'target_table';
    const target = getCopyTargetSlice();
    const msg = target.isSelection
      ? opts.t('copySelectedNotice', { count: target.rows.length, format: 'UPDATE SQL' })
      : opts.t('copyAllNotice', { count: target.rows.length, format: 'UPDATE SQL' });
    void copyTextWithNotice(
      toUpdateSql(tableName, target.cols, res.primaryKeys, target.rows, res.engineKey),
      msg,
    );
  }

  const activeStatsColumn = computed(() => {
    const res = opts.currentResult.value;
    if (!res || res.columns.length === 0) return '';
    if (opts.selectedColName.value && res.columns.includes(opts.selectedColName.value)) {
      return opts.selectedColName.value;
    }
    return res.columns[0];
  });

  const columnStats = computed(() => {
    if (opts.minimized.value || opts.activeServiceTab.value !== 'result') return null;
    const col = activeStatsColumn.value;
    if (!col) return null;
    const rows = opts.displayedRows.value;
    const sampled = rows.length > COLUMN_STATS_SAMPLE_LIMIT;
    const scanLimit = sampled ? COLUMN_STATS_SAMPLE_LIMIT : rows.length;
    let nonNull = 0;
    const distinctSet = new Set<string>();
    const nums: number[] = [];
    for (let i = 0; i < scanLimit; i++) {
      const val = rows[i].row[col];
      if (val === null || val === undefined) continue;
      nonNull += 1;
      const strVal = typeof val === 'object' ? JSON.stringify(val) : String(val);
      distinctSet.add(strVal);
      if (typeof val === 'number' && Number.isFinite(val)) {
        nums.push(val);
      } else if (typeof val === 'string' && /^-?\d+(\.\d+)?$/.test(val.trim())) {
        const parsed = Number(val.trim());
        if (Number.isFinite(parsed) && val.trim().length <= 15) {
          nums.push(parsed);
        }
      }
    }
    const allNumeric = nonNull > 0 && nums.length === nonNull;
    let sum = 0;
    let min = 0;
    let max = 0;
    if (allNumeric) {
      min = nums[0];
      max = nums[0];
      for (const n of nums) {
        sum += n;
        if (n < min) min = n;
        if (n > max) max = n;
      }
    }
    return {
      column: col,
      total: rows.length,
      sampled,
      nonNull,
      distinct: distinctSet.size,
      isNumeric: allNumeric,
      sum: Number(sum.toFixed(4)),
      avg: allNumeric ? Number((sum / nums.length).toFixed(4)) : 0,
      min,
      max,
    };
  });

  function doCopyColumnLines(colOverride?: string) {
    const col = colOverride || activeStatsColumn.value;
    if (!col) return;
    const vals = opts.displayedRows.value
      .map((r) => r.row[col])
      .filter((v) => v !== null && v !== undefined)
      .map((v) => (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    if (vals.length === 0) {
      opts.notify(`列「${col}」暂无非空值可复制`);
      return;
    }
    void copyText(vals.join('\n'));
  }

  function doCopyColumnInSql() {
    const col = activeStatsColumn.value;
    if (!col) return;
    const seen = new Set<string>();
    const formatted: string[] = [];
    for (const item of opts.displayedRows.value) {
      const val = item.row[col];
      if (val === null || val === undefined) continue;
      const token = formatSqlInLiteral(val);
      if (!seen.has(token)) {
        seen.add(token);
        formatted.push(token);
      }
    }
    if (formatted.length === 0) {
      opts.notify(`列「${col}」暂无非空值可复制`);
      return;
    }
    const clause = `(${formatted.join(', ')})`;
    void copyTextWithNotice(clause, `已复制列 ${col} 的 IN 条件（共 ${formatted.length} 项）`);
  }

  function doCopySelectedRowJson() {
    const item = opts.displayedRows.value.find((r) => r.origIdx === opts.selectedRowOrigIdx.value);
    const row = item?.row;
    if (!row) {
      opts.notify('请先点击选择结果集中的任意一行');
      return;
    }
    void copyText(JSON.stringify(row, null, 2));
  }

  function copyContextCellPrettyJson(raw: unknown) {
    if (raw === null || raw === undefined) {
      void copyText('NULL');
      return;
    }
    if (typeof raw === 'object') {
      void copyText(JSON.stringify(raw, null, 2));
      return;
    }
    const str = String(raw);
    try {
      void copyText(JSON.stringify(JSON.parse(str), null, 2));
    } catch {
      void copyText(str);
    }
  }

  function copyContextCellWhere(col: string, val: unknown) {
    const res = opts.currentResult.value;
    if (!res || !col) return;
    const qCol = quoteIdentifier(col, res.engineKey);
    const clause =
      val === null || val === undefined
        ? `${qCol} IS NULL`
        : `${qCol} = ${formatSqlLiteral(val)}`;
    void copyText(clause);
  }

  function copyContextRowInsertSql(origIdx: number) {
    const res = opts.currentResult.value;
    if (!res) return;
    const row = res.rows[origIdx];
    if (!row) return;
    const tableName = opts.effectiveTargetTable.value || 'target_table';
    void copyText(toInsertSql(tableName, res.columns, [row], res.engineKey));
  }

  function copySelectedRowsAsTsv() {
    const res = opts.currentResult.value;
    if (!res || opts.selectedRowIndices.value.length === 0) return;
    const set = new Set(opts.selectedRowIndices.value);
    const rows = opts.displayedRows.value.filter((r) => set.has(r.origIdx)).map((r) => r.row);
    if (rows.length === 0) return;
    void copyText(toTsv(opts.visibleColumns.value, rows));
  }

  function copySelectedRowsAsInsert() {
    const res = opts.currentResult.value;
    if (!res || opts.selectedRowIndices.value.length === 0) return;
    const set = new Set(opts.selectedRowIndices.value);
    const rows = opts.displayedRows.value.filter((r) => set.has(r.origIdx)).map((r) => r.row);
    if (rows.length === 0) return;
    const tableName = opts.effectiveTargetTable.value || 'target_table';
    void copyText(toInsertSql(tableName, opts.visibleColumns.value, rows, res.engineKey));
  }

  function copyColumnNamesFormatted(cols: string[], mode: ColumnNameCopyMode) {
    const res = opts.currentResult.value;
    const text = formatColumnNamesForCopy(
      cols,
      mode,
      res?.engineKey ?? 'mysql',
      opts.effectiveTargetTable.value || res?.sourceTable,
    );
    if (!text) return;
    const uniqCount = new Set(cols.filter(Boolean)).size;
    const label =
      uniqCount === 1
        ? `已复制列名：${text}`
        : `已复制 ${uniqCount} 个列名${mode === 'lines' ? '（逐行）' : mode === 'quoted' ? '（SQL 引号格式）' : mode === 'qualified' ? '（含表名）' : '（逗号分隔）'}`;
    void copyTextWithNotice(text, label);
  }

  function copyGridSelection(withHeaders: boolean): boolean {
    const res = opts.currentResult.value;
    if (!res) return false;
    const cols = opts.orderedDisplayCols.value;
    const rows = opts.displayedRows.value;
    const b = opts.selectionBounds.value;

    if (b) {
      const c1 = Math.max(0, b.c1);
      const c2 = Math.min(cols.length - 1, b.c2);
      const r1 = Math.max(0, b.r1);
      const r2 = Math.min(rows.length - 1, b.r2);
      if (c2 < c1 || r2 < r1) return false;
      const pickedCols = cols.slice(c1, c2 + 1);
      const lines: string[] = [];
      if (withHeaders) lines.push(pickedCols.join('\t'));
      for (let r = r1; r <= r2; r++) {
        const rowObj = rows[r].row;
        lines.push(pickedCols.map((c) => cellToClipboardText(rowObj[c])).join('\t'));
      }
      const cellCount = pickedCols.length * (r2 - r1 + 1);
      void copyTextWithNotice(
        lines.join('\n'),
        cellCount === 1
          ? `已复制单元格 [${pickedCols[0]}]`
          : `已复制 ${r2 - r1 + 1} 行 × ${pickedCols.length} 列${withHeaders ? '（含表头）' : ''}`,
      );
      return true;
    }

    const col = opts.selectedColName.value;
    if (!col) return false;
    const rowObj = opts.selectedIsInserted.value
      ? opts.getInsertedRow(opts.selectedRowOrigIdx.value)
      : res.rows[opts.selectedRowOrigIdx.value];
    if (!rowObj) return false;
    const text = withHeaders
      ? `${col}\n${cellToClipboardText(rowObj[col])}`
      : cellToClipboardText(rowObj[col]);
    void copyTextWithNotice(text, `已复制单元格 [${col}]`);
    return true;
  }

  function headerTitle(col: string): string {
    const res = opts.currentResult.value;
    const meta = res?.columnMeta?.find((c) => c.name.toLowerCase() === col.toLowerCase());
    const parts: string[] = [col];
    if (meta) {
      const typeBits = [meta.dataType, meta.isPrimaryKey ? 'PK' : '', meta.nullable ? 'NULL' : 'NOT NULL']
        .filter(Boolean)
        .join(' · ');
      if (typeBits) parts.push(typeBits);
      if (meta.defaultValue !== null && meta.defaultValue !== undefined && meta.defaultValue !== '') {
        parts.push(`默认值: ${meta.defaultValue}`);
      }
      if (meta.comment) parts.push(`注释: ${meta.comment}`);
    }
    parts.push('点击单列排序 · Shift+点击多列优先排序');
    parts.push('拖拽 ⋮⋮ 或 Alt+拖拽重排列序 · 双击右边框自适应列宽 · 右键固定左右/复制列名');
    return parts.join('\n');
  }

  function headerComment(col: string): string {
    const meta = opts.currentResult.value?.columnMeta?.find(
      (c) => c.name.toLowerCase() === col.toLowerCase(),
    );
    return meta?.comment?.trim() ?? '';
  }

  // ==================== Custom Scripted Template Extractors ====================
  const customExtractors = ref<CustomExtractorTemplate[]>(loadCustomExtractors());
  const showCustomExtractorModal = ref(false);
  const activeExtractorId = ref<string>(customExtractors.value[0]?.id ?? 'builtin-mysql-upsert');
  const extractorDraftName = ref('');
  const extractorDraftDesc = ref('');
  const extractorDraftTemplate = ref('');
  const extractorDraftExt = ref('sql');
  const extractorDraftIsBuiltIn = ref(true);

  function selectCustomExtractor(item: CustomExtractorTemplate) {
    activeExtractorId.value = item.id;
    extractorDraftName.value = item.name;
    extractorDraftDesc.value = item.description;
    extractorDraftTemplate.value = item.template;
    extractorDraftExt.value = item.extension || 'txt';
    extractorDraftIsBuiltIn.value = Boolean(item.builtIn);
  }

  function openCustomExtractorModal(id?: string) {
    customExtractors.value = loadCustomExtractors();
    const target =
      (id ? customExtractors.value.find((e) => e.id === id) : null) ??
      customExtractors.value.find((e) => e.id === activeExtractorId.value) ??
      customExtractors.value[0];
    if (target) {
      selectCustomExtractor(target);
    }
    opts.showExportMenu.value = false;
    showCustomExtractorModal.value = true;
  }

  function startNewCustomExtractor() {
    activeExtractorId.value = '';
    extractorDraftName.value = '我的自定义模板';
    extractorDraftDesc.value = '按当前结果集生成自定义格式文本';
    extractorDraftTemplate.value = '{{#rows}}{{rowNum}}. {{jsonRow}}\n{{/rows}}';
    extractorDraftExt.value = 'txt';
    extractorDraftIsBuiltIn.value = false;
  }

  function duplicateCurrentExtractor() {
    activeExtractorId.value = '';
    extractorDraftName.value = `${extractorDraftName.value || '模板'} (副本)`;
    extractorDraftIsBuiltIn.value = false;
  }

  function saveCurrentCustomExtractor() {
    if (!extractorDraftName.value.trim() || !extractorDraftTemplate.value.trim()) {
      opts.notify('请填写模板名称和模板正文', 'warn');
      return;
    }
    const nextList = upsertCustomExtractor({
      id: extractorDraftIsBuiltIn.value ? undefined : activeExtractorId.value || undefined,
      name: extractorDraftName.value.trim(),
      description: extractorDraftDesc.value.trim(),
      template: extractorDraftTemplate.value,
      extension: extractorDraftExt.value.trim() || 'txt',
    });
    customExtractors.value = nextList;
    const saved = nextList[nextList.length - 1];
    if (saved && (extractorDraftIsBuiltIn.value || !activeExtractorId.value)) {
      selectCustomExtractor(saved);
    }
    opts.notify(`已保存自定义提取器「${extractorDraftName.value.trim()}」`);
  }

  function removeCurrentCustomExtractor() {
    if (extractorDraftIsBuiltIn.value || !activeExtractorId.value) return;
    customExtractors.value = deleteCustomExtractor(activeExtractorId.value);
    const first = customExtractors.value[0];
    if (first) selectCustomExtractor(first);
    opts.notify('已删除自定义提取器模板');
  }

  function insertExtractorToken(token: string) {
    extractorDraftTemplate.value += token;
  }

  const extractorLivePreview = computed(() => {
    const res = opts.currentResult.value;
    if (!res || !showCustomExtractorModal.value || !extractorDraftTemplate.value.trim()) return '';
    const slice = getCopyTargetSlice();
    const tableName = opts.effectiveTargetTable.value || res.sourceTable || res.title || 'target_table';
    return renderTpl(
      extractorDraftTemplate.value,
      slice.cols,
      slice.rows.slice(0, 8),
      tableName,
      { engineKey: res.engineKey, primaryKeys: res.primaryKeys },
    );
  });

  function runAndCopyCustomExtractor(item: CustomExtractorTemplate) {
    const res = opts.currentResult.value;
    if (!res) return;
    const slice = getCopyTargetSlice();
    const tableName = opts.effectiveTargetTable.value || res.sourceTable || res.title || 'target_table';
    const rendered = renderTpl(item.template, slice.cols, slice.rows, tableName, {
      engineKey: res.engineKey,
      primaryKeys: res.primaryKeys,
    });
    const scopeLabel = slice.isSelection ? `选区 ${slice.rows.length} 行` : `当前 ${slice.rows.length} 行`;
    void copyTextWithNotice(rendered, `已按「${item.name}」提取并复制${scopeLabel}`);
  }

  function copyDraftCustomExtractorResult() {
    const res = opts.currentResult.value;
    if (!res || !extractorDraftTemplate.value.trim()) return;
    const slice = getCopyTargetSlice();
    const tableName = opts.effectiveTargetTable.value || res.sourceTable || res.title || 'target_table';
    const rendered = renderTpl(
      extractorDraftTemplate.value,
      slice.cols,
      slice.rows,
      tableName,
      { engineKey: res.engineKey, primaryKeys: res.primaryKeys },
    );
    void copyTextWithNotice(rendered, `已复制「${extractorDraftName.value || '自定义模板'}」渲染结果`);
  }

  function exportDraftCustomExtractorFile() {
    const res = opts.currentResult.value;
    if (!res || !extractorDraftTemplate.value.trim()) return;
    const slice = getCopyTargetSlice();
    const tableName = opts.effectiveTargetTable.value || res.sourceTable || res.title || 'target_table';
    const rendered = renderTpl(
      extractorDraftTemplate.value,
      slice.cols,
      slice.rows,
      tableName,
      { engineKey: res.engineKey, primaryKeys: res.primaryKeys },
    );
    const safeBase = tableName.replace(/[^\w.-]/g, '_');
    const ext = (extractorDraftExt.value || 'txt').replace(/^\.+/, '');
    downloadTextFile(`${safeBase}_extracted.${ext}`, rendered, 'text/plain;charset=utf-8');
    opts.notify(`已导出提取结果：${safeBase}_extracted.${ext}`);
  }

  return {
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
    activeStatsColumn,
    columnStats,
    doCopyColumnLines,
    doCopyColumnInSql,
    doCopySelectedRowJson,
    copyContextCellPrettyJson,
    copyContextCellWhere,
    copyContextRowInsertSql,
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
  };
}
