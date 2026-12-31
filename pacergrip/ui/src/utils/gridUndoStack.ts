export const DEFAULT_GRID_UNDO_MAX_STEPS = 100;

export interface GridDraftSnapshot {
  modified: Record<number, Record<string, unknown>>;
  deleted: number[];
  inserted: Array<Record<string, unknown>>;
}

export interface GridUndoStep {
  label: string;
  before: GridDraftSnapshot;
  after: GridDraftSnapshot;
  timestamp: number;
}

export interface GridUndoStatus {
  canUndo: boolean;
  canRedo: boolean;
  undoCount: number;
  redoCount: number;
  lastUndoLabel: string;
  lastRedoLabel: string;
}

function cloneValue(val: unknown): unknown {
  if (val === null || val === undefined) return val;
  if (typeof val !== 'object') return val;
  if (val instanceof Date) return new Date(val.getTime());
  if (Array.isArray(val)) return val.map((item) => cloneValue(item));
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
    out[k] = cloneValue(v);
  }
  return out;
}

function valuesEqual(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true;
  if (a === null || b === null || a === undefined || b === undefined) return false;
  if (typeof a !== typeof b) return false;
  if (a instanceof Date && b instanceof Date) return a.getTime() === b.getTime();
  if (Array.isArray(a) && Array.isArray(b)) {
    if (a.length !== b.length) return false;
    for (let i = 0; i < a.length; i += 1) {
      if (!valuesEqual(a[i], b[i])) return false;
    }
    return true;
  }
  if (typeof a === 'object' && typeof b === 'object') {
    const ka = Object.keys(a as Record<string, unknown>);
    const kb = Object.keys(b as Record<string, unknown>);
    if (ka.length !== kb.length) return false;
    for (const key of ka) {
      if (!Object.prototype.hasOwnProperty.call(b, key)) return false;
      if (!valuesEqual((a as Record<string, unknown>)[key], (b as Record<string, unknown>)[key])) {
        return false;
      }
    }
    return true;
  }
  return false;
}

export function cloneDraftSnapshot(snapshot: GridDraftSnapshot): GridDraftSnapshot {
  const modified: Record<number, Record<string, unknown>> = {};
  for (const [rowKey, colMap] of Object.entries(snapshot.modified ?? {})) {
    if (!colMap || typeof colMap !== 'object') continue;
    const entries = Object.entries(colMap);
    if (entries.length === 0) continue;
    const rowIdx = Number(rowKey);
    const clonedCols: Record<string, unknown> = {};
    for (const [col, val] of entries) {
      clonedCols[col] = cloneValue(val);
    }
    modified[rowIdx] = clonedCols;
  }

  const deleted = Array.isArray(snapshot.deleted) ? [...snapshot.deleted] : [];
  const inserted = Array.isArray(snapshot.inserted)
    ? snapshot.inserted.map((row) => {
        const clonedRow: Record<string, unknown> = {};
        if (row && typeof row === 'object') {
          for (const [k, v] of Object.entries(row)) {
            clonedRow[k] = cloneValue(v);
          }
        }
        return clonedRow;
      })
    : [];

  return { modified, deleted, inserted };
}

export function draftSnapshotsEqual(a: GridDraftSnapshot, b: GridDraftSnapshot): boolean {
  if (a.deleted.length !== b.deleted.length) return false;
  for (let i = 0; i < a.deleted.length; i += 1) {
    if (a.deleted[i] !== b.deleted[i]) return false;
  }

  if (a.inserted.length !== b.inserted.length) return false;
  for (let i = 0; i < a.inserted.length; i += 1) {
    if (!valuesEqual(a.inserted[i], b.inserted[i])) return false;
  }

  const modKeysA = Object.keys(a.modified).filter((k) => Object.keys(a.modified[Number(k)] ?? {}).length > 0);
  const modKeysB = Object.keys(b.modified).filter((k) => Object.keys(b.modified[Number(k)] ?? {}).length > 0);
  if (modKeysA.length !== modKeysB.length) return false;

  for (const key of modKeysA) {
    const idx = Number(key);
    const colsA = a.modified[idx];
    const colsB = b.modified[idx];
    if (!colsB || !valuesEqual(colsA, colsB)) return false;
  }
  return true;
}

interface TabUndoBucket {
  undo: GridUndoStep[];
  redo: GridUndoStep[];
}

export class GridUndoStack {
  private readonly maxSteps: number;
  private readonly buckets = new Map<string, TabUndoBucket>();

  constructor(maxSteps = DEFAULT_GRID_UNDO_MAX_STEPS) {
    this.maxSteps = Math.max(1, Math.floor(maxSteps || DEFAULT_GRID_UNDO_MAX_STEPS));
  }

  private ensureBucket(tabId: string): TabUndoBucket {
    let bucket = this.buckets.get(tabId);
    if (!bucket) {
      bucket = { undo: [], redo: [] };
      this.buckets.set(tabId, bucket);
    }
    return bucket;
  }

  record(tabId: string, label: string, before: GridDraftSnapshot, after: GridDraftSnapshot): boolean {
    if (!tabId) return false;
    const beforeClone = cloneDraftSnapshot(before);
    const afterClone = cloneDraftSnapshot(after);
    if (draftSnapshotsEqual(beforeClone, afterClone)) {
      return false;
    }
    const bucket = this.ensureBucket(tabId);
    bucket.undo.push({
      label: label || '编辑数据',
      before: beforeClone,
      after: afterClone,
      timestamp: Date.now(),
    });
    if (bucket.undo.length > this.maxSteps) {
      bucket.undo.splice(0, bucket.undo.length - this.maxSteps);
    }
    bucket.redo = [];
    return true;
  }

  undo(tabId: string): { snapshot: GridDraftSnapshot; label: string } | null {
    const bucket = this.buckets.get(tabId);
    if (!bucket || bucket.undo.length === 0) return null;
    const step = bucket.undo.pop()!;
    bucket.redo.push(step);
    return {
      snapshot: cloneDraftSnapshot(step.before),
      label: step.label,
    };
  }

  redo(tabId: string): { snapshot: GridDraftSnapshot; label: string } | null {
    const bucket = this.buckets.get(tabId);
    if (!bucket || bucket.redo.length === 0) return null;
    const step = bucket.redo.pop()!;
    bucket.undo.push(step);
    if (bucket.undo.length > this.maxSteps) {
      bucket.undo.splice(0, bucket.undo.length - this.maxSteps);
    }
    return {
      snapshot: cloneDraftSnapshot(step.after),
      label: step.label,
    };
  }

  canUndo(tabId: string): boolean {
    return (this.buckets.get(tabId)?.undo.length ?? 0) > 0;
  }

  canRedo(tabId: string): boolean {
    return (this.buckets.get(tabId)?.redo.length ?? 0) > 0;
  }

  getStatus(tabId: string): GridUndoStatus {
    const bucket = this.buckets.get(tabId);
    const undoLen = bucket?.undo.length ?? 0;
    const redoLen = bucket?.redo.length ?? 0;
    return {
      canUndo: undoLen > 0,
      canRedo: redoLen > 0,
      undoCount: undoLen,
      redoCount: redoLen,
      lastUndoLabel: undoLen > 0 ? bucket!.undo[undoLen - 1].label : '',
      lastRedoLabel: redoLen > 0 ? bucket!.redo[redoLen - 1].label : '',
    };
  }

  clear(tabId: string): void {
    this.buckets.delete(tabId);
  }

  prune(validTabIds: Iterable<string>): void {
    const valid = new Set(validTabIds);
    for (const tabId of Array.from(this.buckets.keys())) {
      if (!valid.has(tabId)) {
        this.buckets.delete(tabId);
      }
    }
  }
}

export function createGridUndoStack(maxSteps = DEFAULT_GRID_UNDO_MAX_STEPS): GridUndoStack {
  return new GridUndoStack(maxSteps);
}
