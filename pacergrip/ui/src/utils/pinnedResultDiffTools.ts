// Pure TypeScript Pinned Result Snapshot Diff engine & Inactive Tab Memory Freeze helpers.
// Zero relative runtime imports so Node native test runner imports directly.

export interface PinnedResultSnapshot {
  id: string;
  label: string;
  capturedAt: string;
  sourceTabId: string;
  sourceTable: string | null;
  columns: readonly string[];
  rows: readonly Record<string, unknown>[];
  primaryKeys: readonly string[];
  rowCount: number;
}

export interface PinnedRowCellChange {
  column: string;
  before: unknown;
  after: unknown;
}

export interface PinnedModifiedRow {
  rowKey: string;
  beforeRow: Record<string, unknown>;
  afterRow: Record<string, unknown>;
  changes: PinnedRowCellChange[];
}

export interface PinnedResultDiffReport {
  snapshotLabel: string;
  keyStrategy: 'primary_key' | 'custom_key' | 'row_index';
  keyColumns: string[];
  allColumns: string[];
  addedColumns: string[];
  removedColumns: string[];
  addedRows: Array<{ rowKey: string; row: Record<string, unknown> }>;
  removedRows: Array<{ rowKey: string; row: Record<string, unknown> }>;
  modifiedRows: PinnedModifiedRow[];
  unchangedCount: number;
  changedCellCount: number;
  summary: string;
}

export interface FrozenTabResultLike {
  id: string;
  pinned?: boolean;
  rows: Record<string, unknown>[];
  frozenAt?: number | null;
  shedRowCount?: number;
}

export interface FreezeResultTabOutcome {
  frozenTabIds: string[];
  shedTabIds: string[];
  totalRowsFrozen: number;
  totalRowsShed: number;
}

function stableCellString(val: unknown): string {
  if (val === null) return '\u0000NULL';
  if (val === undefined) return '\u0000UNDEF';
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val);
    } catch {
      return String(val);
    }
  }
  return `${typeof val}:${String(val)}`;
}

/**
 * Shallow-freezes rows and their array so Vue reactivity skips deep proxying on cold tabs.
 */
export function freezeTabRowsImmutable<T extends Record<string, unknown>>(
  rows: T[],
): readonly T[] {
  const cloned = rows.map((row) => Object.freeze({ ...row }));
  return Object.freeze(cloned);
}

/**
 * Creates an immutable pinned result snapshot from the active grid tab.
 */
export function createPinnedResultSnapshot(params: {
  label: string;
  sourceTabId: string;
  sourceTable: string | null;
  columns: string[];
  rows: Record<string, unknown>[];
  primaryKeys?: string[];
}): PinnedResultSnapshot {
  const frozenRows = freezeTabRowsImmutable(params.rows);
  const frozenCols = Object.freeze([...params.columns]);
  const frozenPks = Object.freeze([...(params.primaryKeys ?? [])]);
  return Object.freeze({
    id: `pin-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    label: params.label.trim() || '钉住快照',
    capturedAt: new Date().toLocaleTimeString(),
    sourceTabId: params.sourceTabId,
    sourceTable: params.sourceTable,
    columns: frozenCols,
    rows: frozenRows,
    primaryKeys: frozenPks,
    rowCount: frozenRows.length,
  });
}

function buildRowKey(
  row: Record<string, unknown>,
  keyCols: string[],
  rowIdx: number,
): string {
  if (keyCols.length === 0) return `#${rowIdx + 1}`;
  return keyCols.map((c) => `${c}=${stableCellString(row[c])}`).join(' | ');
}

/**
 * Compares a Pinned Result Snapshot against a current grid result set at cell granularity.
 */
export function computePinnedResultDiff(
  snapshot: PinnedResultSnapshot,
  currentColumns: string[],
  currentRows: Record<string, unknown>[],
  customKeyColumns?: string[],
): PinnedResultDiffReport {
  const snapColSet = new Set(snapshot.columns);
  const curColSet = new Set(currentColumns);
  const addedColumns = currentColumns.filter((c) => !snapColSet.has(c));
  const removedColumns = snapshot.columns.filter((c) => !curColSet.has(c));
  const allColumns = [...snapshot.columns, ...addedColumns];

  let keyStrategy: PinnedResultDiffReport['keyStrategy'] = 'row_index';
  let keyColumns: string[] = [];

  const validCustom = (customKeyColumns ?? []).filter(
    (c) => snapColSet.has(c) && curColSet.has(c),
  );
  const validPk = snapshot.primaryKeys.filter(
    (c) => snapColSet.has(c) && curColSet.has(c),
  );

  if (validCustom.length > 0) {
    keyStrategy = 'custom_key';
    keyColumns = validCustom;
  } else if (validPk.length > 0) {
    keyStrategy = 'primary_key';
    keyColumns = [...validPk];
  }

  const snapMap = new Map<string, Record<string, unknown>>();
  const snapKeyCounts = new Map<string, number>();
  snapshot.rows.forEach((row, idx) => {
    const base = buildRowKey(row, keyColumns, idx);
    const seen = snapKeyCounts.get(base) ?? 0;
    snapKeyCounts.set(base, seen + 1);
    const uniqKey = seen === 0 ? base : `${base}#dup${seen}`;
    snapMap.set(uniqKey, row);
  });

  const curMap = new Map<string, Record<string, unknown>>();
  const curKeyCounts = new Map<string, number>();
  currentRows.forEach((row, idx) => {
    const base = buildRowKey(row, keyColumns, idx);
    const seen = curKeyCounts.get(base) ?? 0;
    curKeyCounts.set(base, seen + 1);
    const uniqKey = seen === 0 ? base : `${base}#dup${seen}`;
    curMap.set(uniqKey, row);
  });

  const addedRows: Array<{ rowKey: string; row: Record<string, unknown> }> = [];
  const removedRows: Array<{ rowKey: string; row: Record<string, unknown> }> = [];
  const modifiedRows: PinnedModifiedRow[] = [];
  let unchangedCount = 0;
  let changedCellCount = 0;

  for (const [key, beforeRow] of snapMap.entries()) {
    const afterRow = curMap.get(key);
    if (!afterRow) {
      removedRows.push({ rowKey: key, row: beforeRow });
      continue;
    }
    const changes: PinnedRowCellChange[] = [];
    for (const col of allColumns) {
      if (stableCellString(beforeRow[col]) !== stableCellString(afterRow[col])) {
        changes.push({ column: col, before: beforeRow[col], after: afterRow[col] });
      }
    }
    if (changes.length > 0) {
      changedCellCount += changes.length;
      modifiedRows.push({ rowKey: key, beforeRow, afterRow, changes });
    } else {
      unchangedCount += 1;
    }
  }

  for (const [key, afterRow] of curMap.entries()) {
    if (!snapMap.has(key)) {
      addedRows.push({ rowKey: key, row: afterRow });
    }
  }

  const summary =
    `新增 ${addedRows.length} 行 · 删除 ${removedRows.length} 行 · ` +
    `修改 ${modifiedRows.length} 行（${changedCellCount} 个单元格）· 未变 ${unchangedCount} 行`;

  return {
    snapshotLabel: snapshot.label,
    keyStrategy,
    keyColumns,
    allColumns,
    addedColumns,
    removedColumns,
    addedRows,
    removedRows,
    modifiedRows,
    unchangedCount,
    changedCellCount,
    summary,
  };
}

/**
 * Formats a PinnedResultDiffReport as a Markdown summary table for clipboard export.
 */
export function formatPinnedDiffAsMarkdown(report: PinnedResultDiffReport): string {
  const lines: string[] = [
    `# 结果快照差异报告 — ${report.snapshotLabel}`,
    '',
    `- 匹配策略: ${report.keyStrategy === 'row_index' ? '行号对齐' : `键值 (${report.keyColumns.join(', ')})`}`,
    `- 差异摘要: ${report.summary}`,
    '',
  ];
  if (report.modifiedRows.length > 0) {
    lines.push('## 修改单元格明细', '', '| 行标识 | 列名 | 快照值 (Before) | 当前值 (After) |', '| --- | --- | --- | --- |');
    for (const mr of report.modifiedRows.slice(0, 100)) {
      for (const ch of mr.changes) {
        const b = ch.before === null || ch.before === undefined ? '*NULL*' : String(ch.before).replace(/\|/g, '\\|');
        const a = ch.after === null || ch.after === undefined ? '*NULL*' : String(ch.after).replace(/\|/g, '\\|');
        lines.push(`| ${mr.rowKey.replace(/\|/g, '\\|')} | ${ch.column} | ${b} | ${a} |`);
      }
    }
    lines.push('');
  }
  if (report.addedRows.length > 0) {
    lines.push(`## 新增行 (${report.addedRows.length})`);
    for (const ar of report.addedRows.slice(0, 30)) {
      lines.push(`- \`${ar.rowKey}\`: ${JSON.stringify(ar.row)}`);
    }
    lines.push('');
  }
  if (report.removedRows.length > 0) {
    lines.push(`## 删除行 (${report.removedRows.length})`);
    for (const rr of report.removedRows.slice(0, 30)) {
      lines.push(`- \`${rr.rowKey}\`: ${JSON.stringify(rr.row)}`);
    }
    lines.push('');
  }
  return lines.join('\n');
}

/**
 * Freezes inactive query result tabs with `Object.freeze` and optionally sheds offscreen tail rows
 * above `maxColdRows` on unpinned inactive tabs to reduce heap footprint.
 */
export function freezeInactiveResultTabPool<T extends FrozenTabResultLike>(
  tabs: T[],
  activeTabId: string,
  maxColdRows = 2000,
): FreezeResultTabOutcome {
  const frozenTabIds: string[] = [];
  const shedTabIds: string[] = [];
  let totalRowsFrozen = 0;
  let totalRowsShed = 0;

  for (const tab of tabs) {
    if (tab.id === activeTabId) continue;
    if (!Array.isArray(tab.rows) || tab.rows.length === 0) continue;

    // Shed excessive offscreen tail rows for unpinned cold tabs
    if (!tab.pinned && maxColdRows > 0 && tab.rows.length > maxColdRows) {
      const shed = tab.rows.length - maxColdRows;
      const compacted = tab.rows.slice(0, maxColdRows).map((r) => Object.freeze({ ...r }));
      tab.rows = Object.freeze(compacted) as unknown as Record<string, unknown>[];
      tab.shedRowCount = (tab.shedRowCount ?? 0) + shed;
      tab.frozenAt = Date.now();
      shedTabIds.push(tab.id);
      frozenTabIds.push(tab.id);
      totalRowsShed += shed;
      totalRowsFrozen += compacted.length;
      continue;
    }

    if (!Object.isFrozen(tab.rows)) {
      const frozen = tab.rows.map((r) => (Object.isFrozen(r) ? r : Object.freeze({ ...r })));
      tab.rows = Object.freeze(frozen) as unknown as Record<string, unknown>[];
      tab.frozenAt = Date.now();
      frozenTabIds.push(tab.id);
      totalRowsFrozen += frozen.length;
    }
  }

  return {
    frozenTabIds,
    shedTabIds,
    totalRowsFrozen,
    totalRowsShed,
  };
}
