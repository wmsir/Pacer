import { reactive } from 'vue';
import {
  gridCommitEdits,
  type CellEditDelta,
  type CommitConflict,
  type CommitOutcome,
} from '../api/ipc';
import { formatSqlLiteral, quoteIdentifier } from '../utils/sqlTools';

export interface DirtyCellChange {
  oldValue: unknown;
  newValue: unknown;
}

export interface DirtyRowEntry {
  rowIndex: number;
  pkColumns: string[];
  pkValues: unknown[];
  changes: Map<string, DirtyCellChange>;
}

interface TabEditBucket {
  dirtyRows: Map<number, DirtyRowEntry>;
  conflicts: Map<number, CommitConflict>;
  committing: boolean;
  lastMessage: string;
}

const buckets = reactive<Record<string, TabEditBucket>>({});

function ensureBucket(tabId: string): TabEditBucket {
  if (!buckets[tabId]) {
    buckets[tabId] = {
      dirtyRows: new Map<number, DirtyRowEntry>(),
      conflicts: new Map<number, CommitConflict>(),
      committing: false,
      lastMessage: '',
    };
  }
  return buckets[tabId];
}

function valuesEqual(a: unknown, b: unknown): boolean {
  if (a === b) return true;
  if (a === null || a === undefined) return b === null || b === undefined;
  if (b === null || b === undefined) return false;
  return String(a) === String(b);
}

export function useGridEditStore() {
  function stageCellEdit(
    tabId: string,
    rowIndex: number,
    pkColumns: string[],
    pkValues: unknown[],
    column: string,
    oldValue: unknown,
    newValue: unknown,
  ) {
    const bucket = ensureBucket(tabId);
    bucket.conflicts.delete(rowIndex);

    const existingRow = bucket.dirtyRows.get(rowIndex);
    if (existingRow) {
      const prior = existingRow.changes.get(column);
      const baseline = prior ? prior.oldValue : oldValue;
      if (valuesEqual(baseline, newValue)) {
        existingRow.changes.delete(column);
        if (existingRow.changes.size === 0) {
          bucket.dirtyRows.delete(rowIndex);
        }
      } else {
        existingRow.changes.set(column, { oldValue: baseline, newValue });
      }
      return;
    }

    if (valuesEqual(oldValue, newValue)) return;

    const changes = new Map<string, DirtyCellChange>();
    changes.set(column, { oldValue, newValue });
    bucket.dirtyRows.set(rowIndex, {
      rowIndex,
      pkColumns: [...pkColumns],
      pkValues: [...pkValues],
      changes,
    });
  }

  function undoCell(tabId: string, rowIndex: number, column: string) {
    const bucket = buckets[tabId];
    if (!bucket) return;
    const entry = bucket.dirtyRows.get(rowIndex);
    if (!entry) return;
    entry.changes.delete(column);
    if (entry.changes.size === 0) {
      bucket.dirtyRows.delete(rowIndex);
    }
    bucket.conflicts.delete(rowIndex);
  }

  function revertAll(tabId: string) {
    const bucket = buckets[tabId];
    if (!bucket) return;
    bucket.dirtyRows.clear();
    bucket.conflicts.clear();
    bucket.lastMessage = '';
  }

  function getCellChange(tabId: string, rowIndex: number, column: string): DirtyCellChange | null {
    return buckets[tabId]?.dirtyRows.get(rowIndex)?.changes.get(column) ?? null;
  }

  function getRowConflict(tabId: string, rowIndex: number): CommitConflict | null {
    return buckets[tabId]?.conflicts.get(rowIndex) ?? null;
  }

  function getDeltas(tabId: string): CellEditDelta[] {
    const bucket = buckets[tabId];
    if (!bucket) return [];
    const out: CellEditDelta[] = [];
    for (const row of bucket.dirtyRows.values()) {
      for (const [column, change] of row.changes.entries()) {
        out.push({
          rowIndex: row.rowIndex,
          pkColumns: row.pkColumns,
          pkValues: row.pkValues,
          column,
          oldValue: change.oldValue,
          newValue: change.newValue,
        });
      }
    }
    return out;
  }

  function getDirtyStats(tabId: string) {
    const bucket = buckets[tabId];
    if (!bucket) {
      return { dirtyRows: 0, dirtyCells: 0, conflictCount: 0, committing: false, lastMessage: '' };
    }
    let dirtyCells = 0;
    for (const row of bucket.dirtyRows.values()) {
      dirtyCells += row.changes.size;
    }
    return {
      dirtyRows: bucket.dirtyRows.size,
      dirtyCells,
      conflictCount: bucket.conflicts.size,
      committing: bucket.committing,
      lastMessage: bucket.lastMessage,
    };
  }

  function buildOptimisticSqlPreview(
    tabId: string,
    tableName: string,
    dbName: string,
    engineKey: string,
  ): string[] {
    const deltas = getDeltas(tabId);
    const qualifiedTable =
      dbName && engineKey !== 'sqlite'
        ? `${quoteIdentifier(dbName, engineKey)}.${quoteIdentifier(tableName, engineKey)}`
        : quoteIdentifier(tableName, engineKey);

    return deltas.map((d) => {
      const qCol = quoteIdentifier(d.column, engineKey);
      const setVal = formatSqlLiteral(d.newValue);
      const whereClauses = d.pkColumns.map(
        (pk, idx) => `${quoteIdentifier(pk, engineKey)} = ${formatSqlLiteral(d.pkValues[idx])}`,
      );
      if (d.oldValue === null || d.oldValue === undefined) {
        whereClauses.push(`${qCol} IS NULL`);
      } else {
        whereClauses.push(`${qCol} = ${formatSqlLiteral(d.oldValue)}`);
      }
      return `UPDATE ${qualifiedTable} SET ${qCol} = ${setVal} WHERE ${whereClauses.join(' AND ')};`;
    });
  }

  async function commitEdits(
    tabId: string,
    connectionId: string,
    database: string | null,
    table: string,
  ): Promise<CommitOutcome> {
    const bucket = ensureBucket(tabId);
    const deltas = getDeltas(tabId);
    if (deltas.length === 0) {
      return {
        committed: true,
        updatedRows: 0,
        conflicts: [],
        executedSqlCount: 0,
        message: '没有待提交的修改',
      };
    }
    bucket.committing = true;
    bucket.conflicts.clear();
    try {
      const outcome = await gridCommitEdits(connectionId, database, table, deltas);
      bucket.lastMessage = outcome.message;
      if (outcome.committed) {
        bucket.dirtyRows.clear();
      } else {
        for (const conflict of outcome.conflicts) {
          bucket.conflicts.set(conflict.rowIndex, conflict);
        }
      }
      return outcome;
    } finally {
      bucket.committing = false;
    }
  }

  function pruneTabs(validIds: string[]) {
    const valid = new Set(validIds);
    for (const key of Object.keys(buckets)) {
      if (!valid.has(key)) delete buckets[key];
    }
  }

  return {
    buckets,
    stageCellEdit,
    undoCell,
    revertAll,
    getCellChange,
    getRowConflict,
    getDeltas,
    getDirtyStats,
    buildOptimisticSqlPreview,
    commitEdits,
    pruneTabs,
  };
}
