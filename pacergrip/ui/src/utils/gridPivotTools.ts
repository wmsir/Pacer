// Pure result-grid analytical, formatting, diff, column-order, type-editor, and offline GIS helpers.
// Kept dependency-free so both bundled app builds and direct Node test execution work identically.

// ==================== 1. Numeric Helpers & Heatmap Data Bars ====================

const CLEAN_NUMERIC_RE = /^-?(?:0|[1-9]\d*)(?:\.\d+)?$/;

export function parseNumericCellValue(val: unknown): number | null {
  if (typeof val === 'number') {
    return Number.isFinite(val) ? val : null;
  }
  if (typeof val === 'string') {
    const trimmed = val.trim();
    if (!trimmed || trimmed.length > 16) return null;
    if (!CLEAN_NUMERIC_RE.test(trimmed)) return null;
    const parsed = Number(trimmed);
    return Number.isFinite(parsed) ? parsed : null;
  }
  return null;
}

export function roundMetric(n: number, digits = 4): number {
  if (!Number.isFinite(n)) return 0;
  const factor = 10 ** digits;
  return Math.round(n * factor) / factor;
}

export interface NumericColumnBounds {
  min: number;
  max: number;
  maxAbs: number;
  numericCount: number;
  nonNullCount: number;
  isNumeric: boolean;
}

export function computeNumericColumnBounds(
  columns: string[],
  rows: Array<Record<string, unknown>>,
  sampleLimit = 5000,
): Record<string, NumericColumnBounds> {
  const out: Record<string, NumericColumnBounds> = {};
  const scanCount = Math.min(rows.length, Math.max(1, sampleLimit));
  for (const col of columns) {
    let min = Infinity;
    let max = -Infinity;
    let maxAbs = 0;
    let numericCount = 0;
    let nonNullCount = 0;
    for (let i = 0; i < scanCount; i += 1) {
      const val = rows[i]?.[col];
      if (val === null || val === undefined || val === '') continue;
      nonNullCount += 1;
      const num = parseNumericCellValue(val);
      if (num !== null) {
        numericCount += 1;
        if (num < min) min = num;
        if (num > max) max = num;
        const abs = Math.abs(num);
        if (abs > maxAbs) maxAbs = abs;
      }
    }
    const isNumeric = nonNullCount > 0 && numericCount / nonNullCount >= 0.85 && max > min;
    out[col] = {
      min: Number.isFinite(min) ? min : 0,
      max: Number.isFinite(max) ? max : 0,
      maxAbs,
      numericCount,
      nonNullCount,
      isNumeric,
    };
  }
  return out;
}

export interface DataBarMetric {
  widthPct: number;
  isNegative: boolean;
  intensity: number;
}

export function computeDataBarMetric(
  val: unknown,
  bounds: NumericColumnBounds | undefined,
): DataBarMetric | null {
  if (!bounds || !bounds.isNumeric) return null;
  const num = parseNumericCellValue(val);
  if (num === null) return null;

  let ratio = 0;
  if (bounds.min >= 0) {
    const span = bounds.max - bounds.min;
    ratio = span > 0 ? (num - bounds.min) / span : 0;
    if (bounds.min > 0 && num > 0) {
      ratio = Math.max(0.08, bounds.max > 0 ? num / bounds.max : ratio);
    }
  } else if (bounds.max <= 0) {
    ratio = bounds.maxAbs > 0 ? Math.abs(num) / bounds.maxAbs : 0;
  } else {
    ratio = bounds.maxAbs > 0 ? Math.abs(num) / bounds.maxAbs : 0;
  }

  const clamped = Math.max(0, Math.min(1, ratio));
  return {
    widthPct: Math.round(clamped * 1000) / 10,
    isNegative: num < 0,
    intensity: Math.round((0.12 + clamped * 0.16) * 100) / 100,
  };
}

// ==================== 2. Pivot / Group-By Aggregation View ====================

export type PivotAggOp = 'COUNT' | 'SUM' | 'AVG' | 'MIN' | 'MAX' | 'DISTINCT';

export interface PivotRowSummary {
  key: string;
  isNullKey: boolean;
  rowCount: number;
  nonNullCount: number;
  distinctCount: number;
  metricValue: number;
  metricDisplay: string;
  sharePct: number;
  barPct: number;
}

export interface PivotSummaryResult {
  groupCol: string;
  valueCol: string;
  aggOp: PivotAggOp;
  totalRows: number;
  groupCount: number;
  grandTotalMetric: number;
  grandTotalDisplay: string;
  maxAbsMetric: number;
  rows: PivotRowSummary[];
}

function formatCellKey(val: unknown): { key: string; isNull: boolean } {
  if (val === null || val === undefined) {
    return { key: '<NULL>', isNull: true };
  }
  if (typeof val === 'object') {
    try {
      return { key: JSON.stringify(val), isNull: false };
    } catch {
      return { key: String(val), isNull: false };
    }
  }
  return { key: String(val), isNull: false };
}

export function computePivotSummary(
  rows: Array<Record<string, unknown>>,
  groupCol: string,
  valueCol: string,
  aggOp: PivotAggOp,
  sortBy: { field: 'key' | 'rowCount' | 'metric'; dir: 'asc' | 'desc' } = {
    field: 'metric',
    dir: 'desc',
  },
): PivotSummaryResult {
  if (!groupCol || rows.length === 0) {
    return {
      groupCol,
      valueCol,
      aggOp,
      totalRows: rows.length,
      groupCount: 0,
      grandTotalMetric: 0,
      grandTotalDisplay: '0',
      maxAbsMetric: 0,
      rows: [],
    };
  }

  interface Acc {
    key: string;
    isNullKey: boolean;
    rowCount: number;
    nonNullCount: number;
    distinctValues: Set<string>;
    numCount: number;
    sum: number;
    min: number;
    max: number;
  }

  const buckets = new Map<string, Acc>();
  const globalDistinct = new Set<string>();
  let globalNumCount = 0;
  let globalSum = 0;
  let globalMin = Infinity;
  let globalMax = -Infinity;

  for (let i = 0; i < rows.length; i += 1) {
    const row = rows[i];
    const gk = formatCellKey(row?.[groupCol]);
    const mapKey = gk.isNull ? '__PACER_NULL_GROUP__' : `V:${gk.key}`;
    let acc = buckets.get(mapKey);
    if (!acc) {
      acc = {
        key: gk.key,
        isNullKey: gk.isNull,
        rowCount: 0,
        nonNullCount: 0,
        distinctValues: new Set<string>(),
        numCount: 0,
        sum: 0,
        min: Infinity,
        max: -Infinity,
      };
      buckets.set(mapKey, acc);
    }

    acc.rowCount += 1;
    const rawVal = valueCol ? row?.[valueCol] : row?.[groupCol];
    if (rawVal !== null && rawVal !== undefined) {
      acc.nonNullCount += 1;
      const valStr = typeof rawVal === 'object' ? JSON.stringify(rawVal) : String(rawVal);
      acc.distinctValues.add(valStr);
      globalDistinct.add(valStr);

      const num = parseNumericCellValue(rawVal);
      if (num !== null) {
        acc.numCount += 1;
        acc.sum += num;
        if (num < acc.min) acc.min = num;
        if (num > acc.max) acc.max = num;

        globalNumCount += 1;
        globalSum += num;
        if (num < globalMin) globalMin = num;
        if (num > globalMax) globalMax = num;
      }
    }
  }

  const list: PivotRowSummary[] = [];
  let sumOfPositiveMetrics = 0;
  let maxAbsMetric = 0;

  for (const acc of buckets.values()) {
    let metricValue = 0;
    let metricDisplay = '0';
    if (aggOp === 'COUNT') {
      metricValue = acc.rowCount;
      metricDisplay = String(acc.rowCount);
    } else if (aggOp === 'DISTINCT') {
      metricValue = acc.distinctValues.size;
      metricDisplay = String(acc.distinctValues.size);
    } else if (aggOp === 'SUM') {
      metricValue = acc.numCount > 0 ? roundMetric(acc.sum) : 0;
      metricDisplay = acc.numCount > 0 ? String(metricValue) : '-';
    } else if (aggOp === 'AVG') {
      metricValue = acc.numCount > 0 ? roundMetric(acc.sum / acc.numCount) : 0;
      metricDisplay = acc.numCount > 0 ? String(metricValue) : '-';
    } else if (aggOp === 'MIN') {
      metricValue = acc.numCount > 0 ? roundMetric(acc.min) : 0;
      metricDisplay = acc.numCount > 0 ? String(metricValue) : '-';
    } else if (aggOp === 'MAX') {
      metricValue = acc.numCount > 0 ? roundMetric(acc.max) : 0;
      metricDisplay = acc.numCount > 0 ? String(metricValue) : '-';
    }

    if (metricValue > 0) sumOfPositiveMetrics += metricValue;
    const absVal = Math.abs(metricValue);
    if (absVal > maxAbsMetric) maxAbsMetric = absVal;

    list.push({
      key: acc.key,
      isNullKey: acc.isNullKey,
      rowCount: acc.rowCount,
      nonNullCount: acc.nonNullCount,
      distinctCount: acc.distinctValues.size,
      metricValue,
      metricDisplay,
      sharePct: 0,
      barPct: 0,
    });
  }

  const shareBase =
    aggOp === 'COUNT'
      ? rows.length
      : aggOp === 'SUM' && sumOfPositiveMetrics > 0
        ? sumOfPositiveMetrics
        : rows.length;

  for (const item of list) {
    const shareNumerator = aggOp === 'SUM' ? Math.max(0, item.metricValue) : item.rowCount;
    item.sharePct = shareBase > 0 ? roundMetric((shareNumerator / shareBase) * 100, 1) : 0;
    item.barPct = maxAbsMetric > 0 ? roundMetric((Math.abs(item.metricValue) / maxAbsMetric) * 100, 1) : 0;
  }

  const dir = sortBy.dir === 'asc' ? 1 : -1;
  list.sort((a, b) => {
    if (sortBy.field === 'key') {
      if (a.isNullKey !== b.isNullKey) return a.isNullKey ? 1 : -1;
      return a.key.localeCompare(b.key) * dir;
    }
    if (sortBy.field === 'rowCount') {
      return (a.rowCount - b.rowCount) * dir || a.key.localeCompare(b.key);
    }
    return (a.metricValue - b.metricValue) * dir || (a.rowCount - b.rowCount) * dir;
  });

  let grandTotalMetric = 0;
  let grandTotalDisplay = '0';
  if (aggOp === 'COUNT') {
    grandTotalMetric = rows.length;
    grandTotalDisplay = String(rows.length);
  } else if (aggOp === 'DISTINCT') {
    grandTotalMetric = globalDistinct.size;
    grandTotalDisplay = String(globalDistinct.size);
  } else if (aggOp === 'SUM') {
    grandTotalMetric = globalNumCount > 0 ? roundMetric(globalSum) : 0;
    grandTotalDisplay = globalNumCount > 0 ? String(grandTotalMetric) : '-';
  } else if (aggOp === 'AVG') {
    grandTotalMetric = globalNumCount > 0 ? roundMetric(globalSum / globalNumCount) : 0;
    grandTotalDisplay = globalNumCount > 0 ? String(grandTotalMetric) : '-';
  } else if (aggOp === 'MIN') {
    grandTotalMetric = globalNumCount > 0 ? roundMetric(globalMin) : 0;
    grandTotalDisplay = globalNumCount > 0 ? String(grandTotalMetric) : '-';
  } else if (aggOp === 'MAX') {
    grandTotalMetric = globalNumCount > 0 ? roundMetric(globalMax) : 0;
    grandTotalDisplay = globalNumCount > 0 ? String(grandTotalMetric) : '-';
  }

  return {
    groupCol,
    valueCol,
    aggOp,
    totalRows: rows.length,
    groupCount: list.length,
    grandTotalMetric,
    grandTotalDisplay,
    maxAbsMetric,
    rows: list,
  };
}

export function pivotSummaryToTsv(summary: PivotSummaryResult): string {
  const metricHeader =
    summary.aggOp === 'COUNT'
      ? 'COUNT(*)'
      : `${summary.aggOp}(${summary.valueCol || summary.groupCol})`;
  const sanitize = (s: string) => s.replace(/[\t\r\n]+/g, ' ');
  const lines = [
    [sanitize(summary.groupCol), '行数', sanitize(metricHeader), '占比(%)'].join('\t'),
  ];
  for (const r of summary.rows) {
    lines.push([sanitize(r.key), String(r.rowCount), r.metricDisplay, `${r.sharePct}%`].join('\t'));
  }
  lines.push(['总计', String(summary.totalRows), summary.grandTotalDisplay, '100%'].join('\t'));
  return lines.join('\n');
}

// ==================== 3. Column Drag-to-Reorder Helpers ====================

export function applyColumnOrder(allCols: string[], savedOrder: string[]): string[] {
  if (!savedOrder || savedOrder.length === 0) return [...allCols];
  const validSet = new Set(allCols);
  const seen = new Set<string>();
  const ordered: string[] = [];
  for (const col of savedOrder) {
    if (validSet.has(col) && !seen.has(col)) {
      ordered.push(col);
      seen.add(col);
    }
  }
  for (const col of allCols) {
    if (!seen.has(col)) {
      ordered.push(col);
      seen.add(col);
    }
  }
  return ordered;
}

export function moveColumnInOrder(
  currentCols: string[],
  fromCol: string,
  toCol: string,
  position: 'before' | 'after',
): string[] {
  if (fromCol === toCol) return [...currentCols];
  const fromIdx = currentCols.indexOf(fromCol);
  const toIdx = currentCols.indexOf(toCol);
  if (fromIdx < 0 || toIdx < 0) return [...currentCols];

  const next = [...currentCols];
  next.splice(fromIdx, 1);
  const targetIdxAfterRemoval = next.indexOf(toCol);
  const insertAt = position === 'before' ? targetIdxAfterRemoval : targetIdxAfterRemoval + 1;
  next.splice(insertAt, 0, fromCol);
  return next;
}

export function isColumnOrderCustomized(allCols: string[], currentOrder: string[]): boolean {
  if (currentOrder.length === 0) return false;
  const resolved = applyColumnOrder(allCols, currentOrder);
  if (resolved.length !== allCols.length) return false;
  for (let i = 0; i < allCols.length; i += 1) {
    if (resolved[i] !== allCols[i]) return true;
  }
  return false;
}

// ==================== 4. Type-Aware Cell Editor Parsers & Binary Helpers ====================

export type ColumnEditorKind = 'date' | 'datetime' | 'enum' | 'set' | 'boolean' | 'binary' | 'text';

export interface ParsedColumnEditorSpec {
  kind: ColumnEditorKind;
  rawType: string;
  enumValues: string[];
  boolStyle: 'boolean' | 'numeric';
}

export function parseEnumSetValues(dataType: string): string[] {
  const match = dataType.match(/^(?:enum|set)\s*\(([\s\S]+)\)\s*$/i);
  if (!match) return [];
  const inner = match[1];
  const values: string[] = [];
  let i = 0;
  while (i < inner.length) {
    while (i < inner.length && /[\s,]/.test(inner[i])) i += 1;
    if (i >= inner.length) break;
    const ch = inner[i];
    if (ch === "'" || ch === '"') {
      const quote = ch;
      i += 1;
      let buf = '';
      while (i < inner.length) {
        if (inner[i] === '\\' && i + 1 < inner.length) {
          buf += inner[i + 1];
          i += 2;
          continue;
        }
        if (inner[i] === quote) {
          if (inner[i + 1] === quote) {
            buf += quote;
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        buf += inner[i];
        i += 1;
      }
      values.push(buf);
    } else {
      let start = i;
      while (i < inner.length && inner[i] !== ',') i += 1;
      const token = inner.slice(start, i).trim();
      if (token) values.push(token);
    }
  }
  return values;
}

export function detectColumnEditorSpec(
  dataType?: string | null,
  sampleValue?: unknown,
): ParsedColumnEditorSpec {
  const raw = (dataType ?? '').trim();
  const low = raw.toLowerCase();

  if (/^enum\s*\(/i.test(raw)) {
    return {
      kind: 'enum',
      rawType: raw,
      enumValues: parseEnumSetValues(raw),
      boolStyle: 'boolean',
    };
  }
  if (/^set\s*\(/i.test(raw)) {
    return {
      kind: 'set',
      rawType: raw,
      enumValues: parseEnumSetValues(raw),
      boolStyle: 'boolean',
    };
  }
  if (
    /^bool(?:ean)?$/i.test(low) ||
    /^tinyint\s*\(\s*1\s*\)(?:\s+unsigned)?$/i.test(low) ||
    /^bit\s*\(\s*1\s*\)$/i.test(low)
  ) {
    const isNumericBool =
      low.startsWith('tinyint') || low.startsWith('bit') || typeof sampleValue === 'number';
    return {
      kind: 'boolean',
      rawType: raw,
      enumValues: [],
      boolStyle: isNumericBool ? 'numeric' : 'boolean',
    };
  }
  if (/^date$/i.test(low)) {
    return { kind: 'date', rawType: raw, enumValues: [], boolStyle: 'boolean' };
  }
  if (/^(?:datetime|timestamp|timestamptz|smalldatetime|datetime2|datetimeoffset)(?:\s*\(\s*\d+\s*\))?(?:\s+with(?:out)?\s+time\s+zone)?$/i.test(low)) {
    return { kind: 'datetime', rawType: raw, enumValues: [], boolStyle: 'boolean' };
  }
  if (/\b(?:tinyblob|mediumblob|longblob|blob|varbinary|binary|bytea|raw|image)\b/i.test(low)) {
    return { kind: 'binary', rawType: raw, enumValues: [], boolStyle: 'boolean' };
  }
  if (typeof sampleValue === 'boolean') {
    return { kind: 'boolean', rawType: raw || 'BOOLEAN', enumValues: [], boolStyle: 'boolean' };
  }
  return { kind: 'text', rawType: raw, enumValues: [], boolStyle: 'boolean' };
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

export function formatLocalDateTime(date: Date, dateOnly: boolean): string {
  const yyyy = date.getFullYear();
  const mm = pad2(date.getMonth() + 1);
  const dd = pad2(date.getDate());
  if (dateOnly) return `${yyyy}-${mm}-${dd}`;
  const hh = pad2(date.getHours());
  const mi = pad2(date.getMinutes());
  const ss = pad2(date.getSeconds());
  return `${yyyy}-${mm}-${dd} ${hh}:${mi}:${ss}`;
}

export function toDateTimeInputValue(rawText: string, dateOnly: boolean): string {
  const s = rawText.trim();
  const m = s.match(/^(\d{4}-\d{2}-\d{2})(?:[T\s](\d{2}:\d{2})(?::(\d{2}))?)?/);
  if (!m) return '';
  if (dateOnly) return m[1];
  const hm = m[2] || '00:00';
  const sec = m[3] || '00';
  return `${m[1]}T${hm}:${sec}`;
}

export function fromDateTimeInputValue(inputVal: string, dateOnly: boolean): string {
  const s = inputVal.trim();
  if (!s) return '';
  if (dateOnly) return s.slice(0, 10);
  const replaced = s.replace('T', ' ');
  return /^\d{4}-\d{2}-\d{2}\s\d{2}:\d{2}$/.test(replaced) ? `${replaced}:00` : replaced;
}

export function bytesToHexString(bytes: Uint8Array, withPrefix = true): string {
  let hex = withPrefix ? '0x' : '';
  for (let i = 0; i < bytes.length; i += 1) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex;
}

const BASE64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

export function bytesToBase64String(bytes: Uint8Array): string {
  if (typeof btoa === 'function') {
    let binary = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      const slice = bytes.subarray(i, Math.min(i + chunk, bytes.length));
      binary += String.fromCharCode(...slice);
    }
    return btoa(binary);
  }
  let out = '';
  for (let i = 0; i < bytes.length; i += 3) {
    const b0 = bytes[i];
    const b1 = i + 1 < bytes.length ? bytes[i + 1] : 0;
    const b2 = i + 2 < bytes.length ? bytes[i + 2] : 0;
    const triplet = (b0 << 16) | (b1 << 8) | b2;
    out += BASE64_CHARS[(triplet >> 18) & 63];
    out += BASE64_CHARS[(triplet >> 12) & 63];
    out += i + 1 < bytes.length ? BASE64_CHARS[(triplet >> 6) & 63] : '=';
    out += i + 2 < bytes.length ? BASE64_CHARS[triplet & 63] : '=';
  }
  return out;
}

function hexStringToBytes(hexRaw: string): Uint8Array | null {
  const clean = hexRaw.trim().replace(/^0x/i, '').replace(/^\\x/i, '').replace(/\s+/g, '');
  if (clean.length < 2 || clean.length % 2 !== 0 || !/^[0-9a-fA-F]+$/.test(clean)) {
    return null;
  }
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function base64ToBytesSafe(b64: string): Uint8Array | null {
  const clean = b64.trim().replace(/\s+/g, '');
  if (clean.length < 4 || clean.length % 4 !== 0 || !/^[A-Za-z0-9+/]+=*$/.test(clean)) {
    return null;
  }
  try {
    if (typeof atob === 'function') {
      const bin = atob(clean);
      const out = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
      return out;
    }
    const pad = clean.endsWith('==') ? 2 : clean.endsWith('=') ? 1 : 0;
    const out = new Uint8Array((clean.length / 4) * 3 - pad);
    let ptr = 0;
    for (let i = 0; i < clean.length; i += 4) {
      const c0 = BASE64_CHARS.indexOf(clean[i]);
      const c1 = BASE64_CHARS.indexOf(clean[i + 1]);
      const c2 = clean[i + 2] === '=' ? 0 : BASE64_CHARS.indexOf(clean[i + 2]);
      const c3 = clean[i + 3] === '=' ? 0 : BASE64_CHARS.indexOf(clean[i + 3]);
      if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) return null;
      const triplet = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
      out[ptr++] = (triplet >> 16) & 255;
      if (clean[i + 2] !== '=') out[ptr++] = (triplet >> 8) & 255;
      if (clean[i + 3] !== '=') out[ptr++] = triplet & 255;
    }
    return out;
  } catch {
    return null;
  }
}

function detectBinaryFileExt(bytes: Uint8Array): { ext: string; mime: string } {
  if (bytes.length >= 4) {
    if (bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
      return { ext: 'png', mime: 'image/png' };
    }
    if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
      return { ext: 'jpg', mime: 'image/jpeg' };
    }
    if (bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46) {
      return { ext: 'gif', mime: 'image/gif' };
    }
    if (bytes[0] === 0x25 && bytes[1] === 0x50 && bytes[2] === 0x44 && bytes[3] === 0x46) {
      return { ext: 'pdf', mime: 'application/pdf' };
    }
    if (bytes[0] === 0x50 && bytes[1] === 0x4b && bytes[2] === 0x03 && bytes[3] === 0x04) {
      return { ext: 'zip', mime: 'application/zip' };
    }
  }
  return { ext: 'bin', mime: 'application/octet-stream' };
}

export function decodeCellToBinaryDownload(
  rawValue: unknown,
  preferBinary: boolean,
  columnName: string,
): { bytes: Uint8Array; filename: string; mime: string } {
  const safeBase = (columnName || 'cell_value').replace(/[^\w.-]/g, '_').slice(0, 40) || 'cell_value';
  const text =
    rawValue === null || rawValue === undefined
      ? ''
      : typeof rawValue === 'string'
        ? rawValue
        : JSON.stringify(rawValue, null, 2);

  // Data URI image / binary
  const dataUriMatch = text.trim().match(/^data:([^;]+);base64,([A-Za-z0-9+/=\s]+)$/i);
  if (dataUriMatch) {
    const decoded = base64ToBytesSafe(dataUriMatch[2]);
    if (decoded) {
      const mime = dataUriMatch[1].toLowerCase();
      const ext = mime.includes('png')
        ? 'png'
        : mime.includes('jpeg') || mime.includes('jpg')
          ? 'jpg'
          : mime.includes('gif')
            ? 'gif'
            : mime.includes('webp')
              ? 'webp'
              : mime.includes('pdf')
                ? 'pdf'
                : 'bin';
      return { bytes: decoded, filename: `${safeBase}.${ext}`, mime };
    }
  }

  // Hex literal (0x... or \x...)
  if (/^(?:0x|\\x)[0-9a-fA-F]{2,}$/i.test(text.trim())) {
    const decoded = hexStringToBytes(text);
    if (decoded) {
      const detected = detectBinaryFileExt(decoded);
      return { bytes: decoded, filename: `${safeBase}.${detected.ext}`, mime: detected.mime };
    }
  }

  if (preferBinary) {
    const hexBytes = hexStringToBytes(text);
    if (hexBytes) {
      const detected = detectBinaryFileExt(hexBytes);
      return { bytes: hexBytes, filename: `${safeBase}.${detected.ext}`, mime: detected.mime };
    }
    const b64Bytes = base64ToBytesSafe(text);
    if (b64Bytes) {
      const detected = detectBinaryFileExt(b64Bytes);
      return { bytes: b64Bytes, filename: `${safeBase}.${detected.ext}`, mime: detected.mime };
    }
  }

  const trimmed = text.trim();
  const isJson =
    (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
    (trimmed.startsWith('[') && trimmed.endsWith(']'));
  const bytes = new TextEncoder().encode(text);
  return {
    bytes,
    filename: `${safeBase}.${isJson ? 'json' : 'txt'}`,
    mime: isJson ? 'application/json;charset=utf-8' : 'text/plain;charset=utf-8',
  };
}

// ==================== 5. Result Set Comparison Engine ====================

export type ResultCompareMode = 'key' | 'index';
export type ResultCompareRowStatus = 'same' | 'modified' | 'left_only' | 'right_only';

export interface ResultCompareRowDiff {
  rowKey: string;
  leftIndex: number | null;
  rightIndex: number | null;
  status: ResultCompareRowStatus;
  leftRow: Record<string, unknown> | null;
  rightRow: Record<string, unknown> | null;
  diffColumns: string[];
}

export interface ResultCompareSummary {
  mode: ResultCompareMode;
  keyColumns: string[];
  columns: string[];
  leftOnlyColumns: string[];
  rightOnlyColumns: string[];
  sameCount: number;
  modifiedCount: number;
  leftOnlyCount: number;
  rightOnlyCount: number;
  diffCellCount: number;
  rows: ResultCompareRowDiff[];
}

function compareCellValues(a: unknown, b: unknown, loose: boolean): boolean {
  const aNull = a === null || a === undefined;
  const bNull = b === null || b === undefined;
  if (aNull && bNull) return true;
  if (aNull !== bNull) return false;
  if (Object.is(a, b)) return true;
  const aStr = typeof a === 'object' ? JSON.stringify(a) : String(a);
  const bStr = typeof b === 'object' ? JSON.stringify(b) : String(b);
  if (loose) return aStr === bStr;
  return typeof a === typeof b && aStr === bStr;
}

function buildRowCompositeKey(row: Record<string, unknown>, keyCols: string[]): string {
  return keyCols
    .map((col) => {
      const v = row[col];
      if (v === null || v === undefined) return '<NULL>';
      return typeof v === 'object' ? JSON.stringify(v) : String(v);
    })
    .join(' | ');
}

export function compareResultSets(
  left: { columns: string[]; rows: Array<Record<string, unknown>> },
  right: { columns: string[]; rows: Array<Record<string, unknown>> },
  opts: {
    mode: ResultCompareMode;
    keyColumns?: string[];
    looseCompare?: boolean;
  },
): ResultCompareSummary {
  const leftColSet = new Set(left.columns);
  const rightColSet = new Set(right.columns);
  const columns = [...left.columns];
  for (const col of right.columns) {
    if (!leftColSet.has(col)) columns.push(col);
  }
  const leftOnlyColumns = left.columns.filter((c) => !rightColSet.has(c));
  const rightOnlyColumns = right.columns.filter((c) => !leftColSet.has(c));

  const loose = Boolean(opts.looseCompare);
  const validKeys = (opts.keyColumns ?? []).filter((c) => leftColSet.has(c) && rightColSet.has(c));
  const effectiveMode: ResultCompareMode =
    opts.mode === 'key' && validKeys.length > 0 ? 'key' : 'index';

  const diffs: ResultCompareRowDiff[] = [];
  let sameCount = 0;
  let modifiedCount = 0;
  let leftOnlyCount = 0;
  let rightOnlyCount = 0;
  let diffCellCount = 0;

  if (effectiveMode === 'index') {
    const maxLen = Math.max(left.rows.length, right.rows.length);
    for (let i = 0; i < maxLen; i += 1) {
      const lRow = i < left.rows.length ? left.rows[i] : null;
      const rRow = i < right.rows.length ? right.rows[i] : null;
      if (lRow && !rRow) {
        leftOnlyCount += 1;
        diffs.push({
          rowKey: `#${i + 1}`,
          leftIndex: i,
          rightIndex: null,
          status: 'left_only',
          leftRow: lRow,
          rightRow: null,
          diffColumns: [...left.columns],
        });
      } else if (!lRow && rRow) {
        rightOnlyCount += 1;
        diffs.push({
          rowKey: `#${i + 1}`,
          leftIndex: null,
          rightIndex: i,
          status: 'right_only',
          leftRow: null,
          rightRow: rRow,
          diffColumns: [...right.columns],
        });
      } else if (lRow && rRow) {
        const diffCols: string[] = [];
        for (const col of columns) {
          if (!compareCellValues(lRow[col], rRow[col], loose)) {
            diffCols.push(col);
          }
        }
        if (diffCols.length === 0) {
          sameCount += 1;
          diffs.push({
            rowKey: `#${i + 1}`,
            leftIndex: i,
            rightIndex: i,
            status: 'same',
            leftRow: lRow,
            rightRow: rRow,
            diffColumns: [],
          });
        } else {
          modifiedCount += 1;
          diffCellCount += diffCols.length;
          diffs.push({
            rowKey: `#${i + 1}`,
            leftIndex: i,
            rightIndex: i,
            status: 'modified',
            leftRow: lRow,
            rightRow: rRow,
            diffColumns: diffCols,
          });
        }
      }
    }
  } else {
    // Key-based comparison (handles duplicate keys gracefully by occurrence suffix)
    const rightBuckets = new Map<string, Array<{ idx: number; row: Record<string, unknown> }>>();
    for (let i = 0; i < right.rows.length; i += 1) {
      const k = buildRowCompositeKey(right.rows[i], validKeys);
      let list = rightBuckets.get(k);
      if (!list) {
        list = [];
        rightBuckets.set(k, list);
      }
      list.push({ idx: i, row: right.rows[i] });
    }

    const leftSeenCount = new Map<string, number>();
    for (let i = 0; i < left.rows.length; i += 1) {
      const lRow = left.rows[i];
      const baseKey = buildRowCompositeKey(lRow, validKeys);
      const occ = leftSeenCount.get(baseKey) ?? 0;
      leftSeenCount.set(baseKey, occ + 1);
      const displayKey = occ > 0 ? `${baseKey} (#${occ + 1})` : baseKey;

      const rQueue = rightBuckets.get(baseKey);
      const rMatch = rQueue && rQueue.length > 0 ? rQueue.shift()! : null;
      if (!rMatch) {
        leftOnlyCount += 1;
        diffs.push({
          rowKey: displayKey,
          leftIndex: i,
          rightIndex: null,
          status: 'left_only',
          leftRow: lRow,
          rightRow: null,
          diffColumns: [...left.columns],
        });
      } else {
        const diffCols: string[] = [];
        for (const col of columns) {
          if (!compareCellValues(lRow[col], rMatch.row[col], loose)) {
            diffCols.push(col);
          }
        }
        if (diffCols.length === 0) {
          sameCount += 1;
          diffs.push({
            rowKey: displayKey,
            leftIndex: i,
            rightIndex: rMatch.idx,
            status: 'same',
            leftRow: lRow,
            rightRow: rMatch.row,
            diffColumns: [],
          });
        } else {
          modifiedCount += 1;
          diffCellCount += diffCols.length;
          diffs.push({
            rowKey: displayKey,
            leftIndex: i,
            rightIndex: rMatch.idx,
            status: 'modified',
            leftRow: lRow,
            rightRow: rMatch.row,
            diffColumns: diffCols,
          });
        }
      }
    }

    for (const [baseKey, remain] of rightBuckets.entries()) {
      for (const item of remain) {
        rightOnlyCount += 1;
        diffs.push({
          rowKey: baseKey,
          leftIndex: null,
          rightIndex: item.idx,
          status: 'right_only',
          leftRow: null,
          rightRow: item.row,
          diffColumns: [...right.columns],
        });
      }
    }
  }

  return {
    mode: effectiveMode,
    keyColumns: effectiveMode === 'key' ? validKeys : [],
    columns,
    leftOnlyColumns,
    rightOnlyColumns,
    sameCount,
    modifiedCount,
    leftOnlyCount,
    rightOnlyCount,
    diffCellCount,
    rows: diffs,
  };
}

function fmtDiffVal(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

const STATUS_LABEL_ZH: Record<ResultCompareRowStatus, string> = {
  same: '相同',
  modified: '修改',
  left_only: '仅左侧',
  right_only: '仅右侧',
};

export function formatResultCompareMarkdown(
  summary: ResultCompareSummary,
  leftTitle: string,
  rightTitle: string,
  onlyDiffs = true,
): string {
  const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
  const rows = onlyDiffs ? summary.rows.filter((r) => r.status !== 'same') : summary.rows;
  const headerLines = [
    `# 结果集对比报告`,
    '',
    `- 左侧结果集：${leftTitle}`,
    `- 右侧结果集：${rightTitle}`,
    `- 比对方式：${summary.mode === 'key' ? `主键匹配 (${summary.keyColumns.join(', ')})` : '按行号逐行比对'}`,
    `- 统计汇总：相同 ${summary.sameCount} 行 · 修改 ${summary.modifiedCount} 行 (${summary.diffCellCount} 格) · 仅左侧 ${summary.leftOnlyCount} 行 · 仅右侧 ${summary.rightOnlyCount} 行`,
    '',
  ];
  const cols = ['状态', '匹配标识', ...summary.columns];
  const tableLines = [
    `| ${cols.map(esc).join(' | ')} |`,
    `| ${cols.map(() => '---').join(' | ')} |`,
  ];
  for (const r of rows) {
    const diffSet = new Set(r.diffColumns);
    const cells = summary.columns.map((col) => {
      if (r.status === 'left_only') return esc(fmtDiffVal(r.leftRow?.[col]));
      if (r.status === 'right_only') return esc(fmtDiffVal(r.rightRow?.[col]));
      if (diffSet.has(col)) {
        return esc(`${fmtDiffVal(r.leftRow?.[col])} → ${fmtDiffVal(r.rightRow?.[col])}`);
      }
      return esc(fmtDiffVal(r.leftRow?.[col]));
    });
    tableLines.push(`| ${esc(STATUS_LABEL_ZH[r.status])} | ${esc(r.rowKey)} | ${cells.join(' | ')} |`);
  }
  return [...headerLines, ...tableLines].join('\n');
}

export function formatResultCompareTsv(summary: ResultCompareSummary, onlyDiffs = true): string {
  const clean = (s: string) => s.replace(/[\t\r\n]+/g, ' ');
  const rows = onlyDiffs ? summary.rows.filter((r) => r.status !== 'same') : summary.rows;
  const lines = [['状态', '匹配标识', ...summary.columns.map(clean)].join('\t')];
  for (const r of rows) {
    const diffSet = new Set(r.diffColumns);
    const cells = summary.columns.map((col) => {
      if (r.status === 'left_only') return clean(fmtDiffVal(r.leftRow?.[col]));
      if (r.status === 'right_only') return clean(fmtDiffVal(r.rightRow?.[col]));
      if (diffSet.has(col)) {
        return clean(`${fmtDiffVal(r.leftRow?.[col])} -> ${fmtDiffVal(r.rightRow?.[col])}`);
      }
      return clean(fmtDiffVal(r.leftRow?.[col]));
    });
    lines.push([STATUS_LABEL_ZH[r.status], clean(r.rowKey), ...cells].join('\t'));
  }
  return lines.join('\n');
}

// ==================== 6. Enhanced Range Selection Statistics (incl. Median) ====================

export interface RangeSelectionMetrics {
  rowsCount: number;
  colsCount: number;
  totalCells: number;
  nonNullCount: number;
  distinctCount: number;
  numCount: number;
  sum: number;
  avg: number;
  median: number;
  min: number;
  max: number;
  truncated: boolean;
}

export function computeRangeSelectionMetrics(
  rows: Array<{ row: Record<string, unknown> }>,
  cols: string[],
  bounds: { r1: number; r2: number; c1: number; c2: number },
  maxScanCells = 50_000,
): RangeSelectionMetrics {
  const rowsCount = Math.max(0, bounds.r2 - bounds.r1 + 1);
  const colsCount = Math.max(0, bounds.c2 - bounds.c1 + 1);
  const totalCells = rowsCount * colsCount;

  let scanned = 0;
  let truncated = false;
  let nonNullCount = 0;
  const distinctSet = new Set<string>();
  const nums: number[] = [];
  let sum = 0;
  let min = Infinity;
  let max = -Infinity;

  for (let r = bounds.r1; r <= bounds.r2 && r < rows.length; r += 1) {
    const rowObj = rows[r]?.row;
    if (!rowObj) continue;
    for (let c = bounds.c1; c <= bounds.c2 && c < cols.length; c += 1) {
      scanned += 1;
      if (scanned > maxScanCells) {
        truncated = true;
        break;
      }
      const v = rowObj[cols[c]];
      if (v === null || v === undefined) continue;
      nonNullCount += 1;
      const keyStr = typeof v === 'object' ? JSON.stringify(v) : String(v);
      distinctSet.add(keyStr);

      let parsedNum: number | null = null;
      if (typeof v === 'number' && Number.isFinite(v)) {
        parsedNum = v;
      } else if (typeof v === 'string' && /^-?\d+(\.\d+)?$/.test(v.trim()) && v.trim().length <= 15) {
        const n = Number(v.trim());
        if (Number.isFinite(n)) parsedNum = n;
      }
      if (parsedNum !== null) {
        nums.push(parsedNum);
        sum += parsedNum;
        if (parsedNum < min) min = parsedNum;
        if (parsedNum > max) max = parsedNum;
      }
    }
    if (truncated) break;
  }

  let median = 0;
  if (nums.length > 0) {
    nums.sort((a, b) => a - b);
    const mid = Math.floor(nums.length / 2);
    median = nums.length % 2 === 1 ? nums[mid] : (nums[mid - 1] + nums[mid]) / 2;
  }

  return {
    rowsCount,
    colsCount,
    totalCells,
    nonNullCount,
    distinctCount: distinctSet.size,
    numCount: nums.length,
    sum: roundMetric(sum),
    avg: nums.length > 0 ? roundMetric(sum / nums.length) : 0,
    median: nums.length > 0 ? roundMetric(median) : 0,
    min: nums.length > 0 ? min : 0,
    max: nums.length > 0 ? max : 0,
    truncated,
  };
}

// ==================== 7. Offline GIS Geometry Parser (WKT + GeoJSON) ====================

export type GeoPoint2D = [number, number];

export interface ParsedGeoGeometry {
  format: 'WKT' | 'GeoJSON';
  geometryType: string;
  srid: number | null;
  points: GeoPoint2D[];
  lines: GeoPoint2D[][];
  polygons: GeoPoint2D[][][];
  bbox: { minX: number; minY: number; maxX: number; maxY: number };
  centroid: GeoPoint2D;
  vertexCount: number;
  featureCount: number;
}

interface MutableGeoCollector {
  points: GeoPoint2D[];
  lines: GeoPoint2D[][];
  polygons: GeoPoint2D[][][];
  featureCount: number;
}

function splitTopLevelCommas(text: string): string[] {
  const parts: string[] = [];
  let depth = 0;
  let start = 0;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '(') depth += 1;
    else if (ch === ')') depth -= 1;
    else if (ch === ',' && depth === 0) {
      parts.push(text.slice(start, i).trim());
      start = i + 1;
    }
  }
  const tail = text.slice(start).trim();
  if (tail) parts.push(tail);
  return parts;
}

function stripOuterParens(text: string): string | null {
  const s = text.trim();
  if (!s.startsWith('(') || !s.endsWith(')')) return null;
  let depth = 0;
  for (let i = 0; i < s.length; i += 1) {
    if (s[i] === '(') depth += 1;
    else if (s[i] === ')') depth -= 1;
    if (depth === 0 && i < s.length - 1) return null;
  }
  return depth === 0 ? s.slice(1, -1).trim() : null;
}

function parseWktPointCoord(raw: string): GeoPoint2D | null {
  const cleaned = raw.trim().replace(/^\(/, '').replace(/\)$/, '').trim();
  if (!cleaned) return null;
  const nums = cleaned.split(/\s+/).map((tok) => Number(tok));
  if (nums.length < 2 || !Number.isFinite(nums[0]) || !Number.isFinite(nums[1])) return null;
  return [nums[0], nums[1]];
}

function parseWktCoordList(raw: string): GeoPoint2D[] {
  const pts: GeoPoint2D[] = [];
  for (const seg of splitTopLevelCommas(raw)) {
    const p = parseWktPointCoord(seg);
    if (p) pts.push(p);
  }
  return pts;
}

function collectWktGeometry(rawWkt: string, collector: MutableGeoCollector): string | null {
  const trimmed = rawWkt.trim();
  const headMatch = trimmed.match(
    /^(POINT|LINESTRING|POLYGON|MULTIPOINT|MULTILINESTRING|MULTIPOLYGON|GEOMETRYCOLLECTION)\s*(?:(?:ZM|Z|M)\s*)?(EMPTY|\([\s\S]+\))$/i,
  );
  if (!headMatch) return null;
  const geomType = headMatch[1].toUpperCase();
  const bodyToken = headMatch[2].trim();
  if (bodyToken.toUpperCase() === 'EMPTY') return geomType;

  const inner = stripOuterParens(bodyToken);
  if (inner === null) return null;

  if (geomType === 'POINT') {
    const pt = parseWktPointCoord(inner);
    if (!pt) return null;
    collector.points.push(pt);
    collector.featureCount += 1;
    return 'POINT';
  }

  if (geomType === 'LINESTRING') {
    const pts = parseWktCoordList(inner);
    if (pts.length < 2) return null;
    collector.lines.push(pts);
    collector.featureCount += 1;
    return 'LINESTRING';
  }

  if (geomType === 'POLYGON') {
    const rings: GeoPoint2D[][] = [];
    for (const seg of splitTopLevelCommas(inner)) {
      const ringInner = stripOuterParens(seg);
      if (ringInner === null) return null;
      const ring = parseWktCoordList(ringInner);
      if (ring.length >= 3) rings.push(ring);
    }
    if (rings.length === 0) return null;
    collector.polygons.push(rings);
    collector.featureCount += 1;
    return 'POLYGON';
  }

  if (geomType === 'MULTIPOINT') {
    const segs = splitTopLevelCommas(inner);
    let added = 0;
    for (const seg of segs) {
      const pt = parseWktPointCoord(seg);
      if (pt) {
        collector.points.push(pt);
        added += 1;
      }
    }
    if (added === 0) return null;
    collector.featureCount += 1;
    return 'MULTIPOINT';
  }

  if (geomType === 'MULTILINESTRING') {
    let added = 0;
    for (const seg of splitTopLevelCommas(inner)) {
      const lineInner = stripOuterParens(seg);
      if (lineInner === null) return null;
      const pts = parseWktCoordList(lineInner);
      if (pts.length >= 2) {
        collector.lines.push(pts);
        added += 1;
      }
    }
    if (added === 0) return null;
    collector.featureCount += 1;
    return 'MULTILINESTRING';
  }

  if (geomType === 'MULTIPOLYGON') {
    let added = 0;
    for (const polySeg of splitTopLevelCommas(inner)) {
      const polyInner = stripOuterParens(polySeg);
      if (polyInner === null) return null;
      const rings: GeoPoint2D[][] = [];
      for (const ringSeg of splitTopLevelCommas(polyInner)) {
        const ringInner = stripOuterParens(ringSeg);
        if (ringInner === null) return null;
        const ring = parseWktCoordList(ringInner);
        if (ring.length >= 3) rings.push(ring);
      }
      if (rings.length > 0) {
        collector.polygons.push(rings);
        added += 1;
      }
    }
    if (added === 0) return null;
    collector.featureCount += 1;
    return 'MULTIPOLYGON';
  }

  if (geomType === 'GEOMETRYCOLLECTION') {
    let added = 0;
    for (const child of splitTopLevelCommas(inner)) {
      if (collectWktGeometry(child, collector)) added += 1;
    }
    return added > 0 ? 'GEOMETRYCOLLECTION' : null;
  }

  return null;
}

function toGeoPoint2D(coord: unknown): GeoPoint2D | null {
  if (!Array.isArray(coord) || coord.length < 2) return null;
  const x = Number(coord[0]);
  const y = Number(coord[1]);
  if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
  return [x, y];
}

function toGeoPointList(arr: unknown): GeoPoint2D[] {
  if (!Array.isArray(arr)) return [];
  const pts: GeoPoint2D[] = [];
  for (const item of arr) {
    const p = toGeoPoint2D(item);
    if (p) pts.push(p);
  }
  return pts;
}

function collectGeoJsonObject(obj: unknown, collector: MutableGeoCollector): string | null {
  if (!obj || typeof obj !== 'object') return null;
  const rec = obj as Record<string, unknown>;
  const type = typeof rec.type === 'string' ? rec.type : '';

  if (type === 'Feature') {
    return collectGeoJsonObject(rec.geometry, collector) ? 'Feature' : null;
  }
  if (type === 'FeatureCollection' && Array.isArray(rec.features)) {
    let ok = 0;
    for (const f of rec.features) {
      if (collectGeoJsonObject(f, collector)) ok += 1;
    }
    return ok > 0 ? 'FeatureCollection' : null;
  }
  if (type === 'GeometryCollection' && Array.isArray(rec.geometries)) {
    let ok = 0;
    for (const g of rec.geometries) {
      if (collectGeoJsonObject(g, collector)) ok += 1;
    }
    return ok > 0 ? 'GeometryCollection' : null;
  }
  if (type === 'Point') {
    const pt = toGeoPoint2D(rec.coordinates);
    if (!pt) return null;
    collector.points.push(pt);
    collector.featureCount += 1;
    return 'Point';
  }
  if (type === 'MultiPoint') {
    const pts = toGeoPointList(rec.coordinates);
    if (pts.length === 0) return null;
    collector.points.push(...pts);
    collector.featureCount += 1;
    return 'MultiPoint';
  }
  if (type === 'LineString') {
    const pts = toGeoPointList(rec.coordinates);
    if (pts.length < 2) return null;
    collector.lines.push(pts);
    collector.featureCount += 1;
    return 'LineString';
  }
  if (type === 'MultiLineString' && Array.isArray(rec.coordinates)) {
    let ok = 0;
    for (const line of rec.coordinates) {
      const pts = toGeoPointList(line);
      if (pts.length >= 2) {
        collector.lines.push(pts);
        ok += 1;
      }
    }
    if (ok === 0) return null;
    collector.featureCount += 1;
    return 'MultiLineString';
  }
  if (type === 'Polygon' && Array.isArray(rec.coordinates)) {
    const rings: GeoPoint2D[][] = [];
    for (const ring of rec.coordinates) {
      const pts = toGeoPointList(ring);
      if (pts.length >= 3) rings.push(pts);
    }
    if (rings.length === 0) return null;
    collector.polygons.push(rings);
    collector.featureCount += 1;
    return 'Polygon';
  }
  if (type === 'MultiPolygon' && Array.isArray(rec.coordinates)) {
    let ok = 0;
    for (const poly of rec.coordinates) {
      if (!Array.isArray(poly)) continue;
      const rings: GeoPoint2D[][] = [];
      for (const ring of poly) {
        const pts = toGeoPointList(ring);
        if (pts.length >= 3) rings.push(pts);
      }
      if (rings.length > 0) {
        collector.polygons.push(rings);
        ok += 1;
      }
    }
    if (ok === 0) return null;
    collector.featureCount += 1;
    return 'MultiPolygon';
  }

  return null;
}

function finalizeGeoGeometry(
  format: 'WKT' | 'GeoJSON',
  geometryType: string,
  srid: number | null,
  collector: MutableGeoCollector,
): ParsedGeoGeometry | null {
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  let sumX = 0;
  let sumY = 0;
  let vertexCount = 0;

  const visit = (pt: GeoPoint2D) => {
    const [x, y] = pt;
    if (x < minX) minX = x;
    if (x > maxX) maxX = x;
    if (y < minY) minY = y;
    if (y > maxY) maxY = y;
    sumX += x;
    sumY += y;
    vertexCount += 1;
  };

  for (const pt of collector.points) visit(pt);
  for (const line of collector.lines) {
    for (const pt of line) visit(pt);
  }
  for (const poly of collector.polygons) {
    for (const ring of poly) {
      for (const pt of ring) visit(pt);
    }
  }

  if (vertexCount === 0) return null;

  // Use polygon ring area-weighted centroid when available for accurate visual center
  let centroid: GeoPoint2D = [roundMetric(sumX / vertexCount, 6), roundMetric(sumY / vertexCount, 6)];
  if (collector.polygons.length > 0 && collector.points.length === 0 && collector.lines.length === 0) {
    let areaAcc = 0;
    let cxAcc = 0;
    let cyAcc = 0;
    for (const poly of collector.polygons) {
      const outer = poly[0];
      if (!outer || outer.length < 3) continue;
      let a2 = 0;
      let cx = 0;
      let cy = 0;
      for (let i = 0; i < outer.length; i += 1) {
        const [x0, y0] = outer[i];
        const [x1, y1] = outer[(i + 1) % outer.length];
        const cross = x0 * y1 - x1 * y0;
        a2 += cross;
        cx += (x0 + x1) * cross;
        cy += (y0 + y1) * cross;
      }
      if (Math.abs(a2) > 1e-12) {
        const area = Math.abs(a2) / 2;
        areaAcc += area;
        cxAcc += (cx / (3 * a2)) * area;
        cyAcc += (cy / (3 * a2)) * area;
      }
    }
    if (areaAcc > 0) {
      centroid = [roundMetric(cxAcc / areaAcc, 6), roundMetric(cyAcc / areaAcc, 6)];
    }
  }

  return {
    format,
    geometryType,
    srid,
    points: collector.points,
    lines: collector.lines,
    polygons: collector.polygons,
    bbox: { minX, minY, maxX, maxY },
    centroid,
    vertexCount,
    featureCount: collector.featureCount,
  };
}

export function parseGeoGeometry(value: unknown): ParsedGeoGeometry | null {
  if (value === null || value === undefined) return null;

  // 1. GeoJSON object directly
  if (typeof value === 'object') {
    const collector: MutableGeoCollector = { points: [], lines: [], polygons: [], featureCount: 0 };
    const geomType = collectGeoJsonObject(value, collector);
    if (!geomType) return null;
    return finalizeGeoGeometry('GeoJSON', geomType, null, collector);
  }

  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  if (!trimmed || trimmed.length > 2_000_000) return null;

  // 2. GeoJSON string
  if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
    try {
      const parsed = JSON.parse(trimmed);
      const collector: MutableGeoCollector = { points: [], lines: [], polygons: [], featureCount: 0 };
      const geomType = collectGeoJsonObject(parsed, collector);
      if (geomType) {
        return finalizeGeoGeometry('GeoJSON', geomType, null, collector);
      }
    } catch {
      return null;
    }
    return null;
  }

  // 3. WKT / EWKT string
  let srid: number | null = null;
  let wktBody = trimmed;
  const sridMatch = trimmed.match(/^SRID\s*=\s*(\d+)\s*;\s*([\s\S]+)$/i);
  if (sridMatch) {
    srid = Number(sridMatch[1]);
    wktBody = sridMatch[2].trim();
  }

  const collector: MutableGeoCollector = { points: [], lines: [], polygons: [], featureCount: 0 };
  const geomType = collectWktGeometry(wktBody, collector);
  if (!geomType) return null;
  return finalizeGeoGeometry('WKT', geomType, srid, collector);
}
