function quoteColumnIdent(ident: string, engineKey: string): string {
  const eng = (engineKey || '').toLowerCase();
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    return `[${ident.replace(/\]/g, ']]')}]`;
  }
  if (
    eng.includes('postgres') ||
    eng.includes('kingbase') ||
    eng.includes('gauss') ||
    eng.includes('oracle') ||
    eng.includes('dameng')
  ) {
    return `"${ident.replace(/"/g, '""')}"`;
  }
  return `\`${ident.replace(/`/g, '``')}\``;
}

export interface GridCellCoord {
  dispRow: number;
  colIdx: number;
}

export interface GridSelectionBounds {
  r1: number;
  r2: number;
  c1: number;
  c2: number;
}

export interface GridIndexedRowLike {
  origIdx: number;
  row: Record<string, unknown>;
}

export interface GridCellChangeItem {
  origIdx: number;
  col: string;
  newValue: unknown;
}

export type ColumnNameCopyMode = 'plain' | 'comma' | 'lines' | 'quoted' | 'qualified';

export function normalizeSelectionBounds(
  anchor: GridCellCoord | null,
  end: GridCellCoord | null,
  rowCount: number,
  colCount: number,
): GridSelectionBounds | null {
  if (!anchor || !end || rowCount <= 0 || colCount <= 0) return null;
  const r1 = Math.max(0, Math.min(rowCount - 1, Math.min(anchor.dispRow, end.dispRow)));
  const r2 = Math.max(0, Math.min(rowCount - 1, Math.max(anchor.dispRow, end.dispRow)));
  const c1 = Math.max(0, Math.min(colCount - 1, Math.min(anchor.colIdx, end.colIdx)));
  const c2 = Math.max(0, Math.min(colCount - 1, Math.max(anchor.colIdx, end.colIdx)));
  if (r2 < r1 || c2 < c1) return null;
  return { r1, r2, c1, c2 };
}

export function isCoordInsideBounds(
  bounds: GridSelectionBounds | null,
  dispRow: number,
  colIdx: number,
): boolean {
  if (!bounds) return false;
  return dispRow >= bounds.r1 && dispRow <= bounds.r2 && colIdx >= bounds.c1 && colIdx <= bounds.c2;
}

export function getSelectedRangeColumns(
  bounds: GridSelectionBounds | null,
  orderedCols: string[],
): string[] {
  if (!bounds || orderedCols.length === 0) return [];
  const c1 = Math.max(0, bounds.c1);
  const c2 = Math.min(orderedCols.length - 1, bounds.c2);
  if (c2 < c1) return [];
  return orderedCols.slice(c1, c2 + 1);
}

export function getSelectedRangeRowIndices(
  bounds: GridSelectionBounds | null,
  displayedRows: GridIndexedRowLike[],
): number[] {
  if (!bounds || displayedRows.length === 0) return [];
  const r1 = Math.max(0, bounds.r1);
  const r2 = Math.min(displayedRows.length - 1, bounds.r2);
  if (r2 < r1) return [];
  const out: number[] = [];
  for (let r = r1; r <= r2; r += 1) {
    out.push(displayedRows[r].origIdx);
  }
  return out;
}

/**
 * Excel-style clipboard paste expansion:
 * - Single cell clipboard (`1x1`) pasted onto a multi-cell selection broadcasts to every cell in selection.
 * - Single row (`1xW` where W == selection width) tiles across all selected rows.
 * - Single column (`Hx1` where H == selection height) tiles across all selected columns.
 * - Otherwise preserves the pasted matrix starting from selection top-left.
 */
export function expandPasteMatrixToSelection(
  matrix: string[][],
  bounds: GridSelectionBounds | null,
): { rows: string[][]; broadcast: boolean } {
  if (matrix.length === 0 || !bounds) {
    return { rows: matrix, broadcast: false };
  }
  const selRows = bounds.r2 - bounds.r1 + 1;
  const selCols = bounds.c2 - bounds.c1 + 1;
  if (selRows <= 1 && selCols <= 1) {
    return { rows: matrix, broadcast: false };
  }

  const mRows = matrix.length;
  const mCols = matrix[0]?.length ?? 0;

  if (mRows === 1 && mCols === 1) {
    const val = matrix[0][0];
    const rows = Array.from({ length: selRows }, () => Array.from({ length: selCols }, () => val));
    return { rows, broadcast: true };
  }

  if (mRows === 1 && mCols === selCols && selRows > 1) {
    const template = matrix[0];
    const rows = Array.from({ length: selRows }, () => [...template]);
    return { rows, broadcast: true };
  }

  if (mCols === 1 && mRows === selRows && selCols > 1 && matrix.every((line) => line.length === 1)) {
    const rows = matrix.map((line) => Array.from({ length: selCols }, () => line[0]));
    return { rows, broadcast: true };
  }

  return { rows: matrix, broadcast: false };
}

/**
 * Compute Excel drag-fill handle target bounds from an active selection bounds to the hovered cell.
 * Picks either vertical extension (keeping columns c1..c2) or horizontal extension (keeping rows r1..r2),
 * matching Excel's single-axis fill handle behavior.
 */
export function computeFillHandlePreviewBounds(
  source: GridSelectionBounds | null,
  hoverRow: number,
  hoverCol: number,
): { axis: 'down' | 'up' | 'right' | 'left'; targetBounds: GridSelectionBounds } | null {
  if (!source) return null;
  const dyDown = Math.max(0, hoverRow - source.r2);
  const dyUp = Math.max(0, source.r1 - hoverRow);
  const dxRight = Math.max(0, hoverCol - source.c2);
  const dxLeft = Math.max(0, source.c1 - hoverCol);

  const maxV = Math.max(dyDown, dyUp);
  const maxH = Math.max(dxRight, dxLeft);
  if (maxV === 0 && maxH === 0) return null;

  if (maxV >= maxH) {
    if (dyDown >= dyUp) {
      return {
        axis: 'down',
        targetBounds: { r1: source.r2 + 1, r2: hoverRow, c1: source.c1, c2: source.c2 },
      };
    }
    return {
      axis: 'up',
      targetBounds: { r1: hoverRow, r2: source.r1 - 1, c1: source.c1, c2: source.c2 },
    };
  }

  if (dxRight >= dxLeft) {
    return {
      axis: 'right',
      targetBounds: { r1: source.r1, r2: source.r2, c1: source.c2 + 1, c2: hoverCol },
    };
  }
  return {
    axis: 'left',
    targetBounds: { r1: source.r1, r2: source.r2, c1: hoverCol, c2: source.c1 - 1 },
  };
}

/**
 * Compute cell mutations when dragging the Excel fill handle from `source` into `targetBounds`.
 * Tiles values cyclically from the source selection (preserving string codes such as "04" and NULL).
 */
export function computeFillHandleChanges(
  source: GridSelectionBounds,
  axis: 'down' | 'up' | 'right' | 'left',
  targetBounds: GridSelectionBounds,
  orderedCols: string[],
  displayedRows: GridIndexedRowLike[],
): GridCellChangeItem[] {
  const changes: GridCellChangeItem[] = [];
  const srcH = source.r2 - source.r1 + 1;
  const srcW = source.c2 - source.c1 + 1;

  for (let r = targetBounds.r1; r <= targetBounds.r2; r += 1) {
    const destRow = displayedRows[r];
    if (!destRow) continue;
    for (let c = targetBounds.c1; c <= targetBounds.c2; c += 1) {
      const destCol = orderedCols[c];
      if (!destCol) continue;

      let srcR = r;
      let srcC = c;
      if (axis === 'down') {
        const offset = (r - (source.r2 + 1)) % srcH;
        srcR = source.r1 + offset;
      } else if (axis === 'up') {
        const dist = (source.r1 - 1 - r) % srcH;
        srcR = source.r2 - dist;
      } else if (axis === 'right') {
        const offset = (c - (source.c2 + 1)) % srcW;
        srcC = source.c1 + offset;
      } else {
        const dist = (source.c1 - 1 - c) % srcW;
        srcC = source.c2 - dist;
      }

      const srcRowItem = displayedRows[srcR];
      const srcColName = orderedCols[srcC];
      if (!srcRowItem || !srcColName) continue;
      const val = srcRowItem.row[srcColName] ?? null;
      changes.push({ origIdx: destRow.origIdx, col: destCol, newValue: val });
    }
  }
  return changes;
}

/** Excel Ctrl+D: fill down rows r1+1..r2 using row r1's current displayed values across columns c1..c2. */
export function computeFillDownChanges(
  bounds: GridSelectionBounds | null,
  orderedCols: string[],
  displayedRows: GridIndexedRowLike[],
): GridCellChangeItem[] {
  if (!bounds || bounds.r2 <= bounds.r1) return [];
  const headRow = displayedRows[bounds.r1];
  if (!headRow) return [];
  const changes: GridCellChangeItem[] = [];
  for (let c = bounds.c1; c <= bounds.c2; c += 1) {
    const col = orderedCols[c];
    if (!col) continue;
    const fillVal = headRow.row[col] ?? null;
    for (let r = bounds.r1 + 1; r <= bounds.r2; r += 1) {
      const targetRow = displayedRows[r];
      if (!targetRow) continue;
      changes.push({ origIdx: targetRow.origIdx, col, newValue: fillVal });
    }
  }
  return changes;
}

/** Excel Ctrl+R: fill right columns c1+1..c2 using column c1's current displayed values across rows r1..r2. */
export function computeFillRightChanges(
  bounds: GridSelectionBounds | null,
  orderedCols: string[],
  displayedRows: GridIndexedRowLike[],
): GridCellChangeItem[] {
  if (!bounds || bounds.c2 <= bounds.c1) return [];
  const headCol = orderedCols[bounds.c1];
  if (!headCol) return [];
  const changes: GridCellChangeItem[] = [];
  for (let r = bounds.r1; r <= bounds.r2; r += 1) {
    const targetRow = displayedRows[r];
    if (!targetRow) continue;
    const fillVal = targetRow.row[headCol] ?? null;
    for (let c = bounds.c1 + 1; c <= bounds.c2; c += 1) {
      const col = orderedCols[c];
      if (!col) continue;
      changes.push({ origIdx: targetRow.origIdx, col, newValue: fillVal });
    }
  }
  return changes;
}

/**
 * Format one or more column names for right-click clipboard copy.
 */
export function formatColumnNamesForCopy(
  cols: string[],
  mode: ColumnNameCopyMode,
  engineKey: string,
  tableName?: string | null,
): string {
  const uniqueCols = Array.from(new Set(cols.filter((c) => Boolean(c))));
  if (uniqueCols.length === 0) return '';
  if (mode === 'plain') {
    return uniqueCols[0];
  }
  if (mode === 'comma') {
    return uniqueCols.join(', ');
  }
  if (mode === 'lines') {
    return uniqueCols.join('\n');
  }
  if (mode === 'quoted') {
    return uniqueCols.map((c) => quoteColumnIdent(c, engineKey)).join(', ');
  }
  const cleanTable = (tableName ?? '').trim();
  if (!cleanTable) {
    return uniqueCols.map((c) => quoteColumnIdent(c, engineKey)).join(', ');
  }
  const qTable = quoteColumnIdent(cleanTable, engineKey);
  return uniqueCols.map((c) => `${qTable}.${quoteColumnIdent(c, engineKey)}`).join(', ');
}
