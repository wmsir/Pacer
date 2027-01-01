/**
 * Pacer Studio v0.10.25 — Competitor Parity Pure Workbench Utilities
 *
 * Self-contained pure TypeScript module (zero relative runtime imports, no TS enums)
 * so it works identically in app builds and directly under `node --test`.
 *
 * Includes:
 * 1. Client-side instant result-grid Data Quality Profiler (null%, distinct%, quantiles, patterns, Top-10 histogram)
 * 2. Bidirectional DBML (dbdiagram.io) parser/exporter & standard Crow's Foot (1:1 / 1:N / 0..N) SVG markers
 * 3. Multi-feature GIS spatial overlay layer calculator (combined bbox, WGS84 graticule, Haversine km, polygon area km²)
 * 4. MongoDB visual aggregation stage template library, stage-prefix preview pipeline & polymorphic schema sampler
 * 5. Redis Cluster CRC16-XMODEM hash slot calculator (0~16383)
 */

// ==================== 1. Client-Side Instant Data Quality Profiler ====================

export interface LocalProfileHistogramBin {
  label: string;
  count: number;
  pct: number;
}

export interface LocalColumnDataProfile {
  columnName: string;
  inferredType: string;
  totalRows: number;
  nullCount: number;
  nullPct: number;
  distinctCount: number;
  distinctPct: number;
  minValue?: string | null;
  maxValue?: string | null;
  avgValue?: number | null;
  p50Value?: number | null;
  p95Value?: number | null;
  minLen?: number | null;
  maxLen?: number | null;
  avgLen?: number | null;
  topPattern?: string | null;
  topValues: LocalProfileHistogramBin[];
}

export interface LocalTableDataProfileResult {
  targetLabel: string;
  sampledRows: number;
  durationMs: number;
  columns: LocalColumnDataProfile[];
}

const NUM_RE = /^-?(?:0|[1-9]\d*)(?:\.\d+)?$/;
const INT_RE = /^-?(?:0|[1-9]\d*)$/;
const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const ISO_DATETIME_RE = /^\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const PHONE_CN_RE = /^1[3-9]\d{9}$/;
const IPV4_RE = /^(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)$/;
const URL_RE = /^https?:\/\/[^\s/$.?#].[^\s]*$/i;

function roundTo(val: number, decimals = 2): number {
  if (!Number.isFinite(val)) return 0;
  const f = 10 ** decimals;
  return Math.round(val * f) / f;
}

function parseFiniteNum(val: unknown): { num: number; isInt: boolean } | null {
  if (typeof val === 'number') {
    if (!Number.isFinite(val)) return null;
    return { num: val, isInt: Number.isInteger(val) };
  }
  if (typeof val === 'string') {
    const s = val.trim();
    if (!s || s.length > 18 || !NUM_RE.test(s)) return null;
    const n = Number(s);
    if (!Number.isFinite(n)) return null;
    return { num: n, isInt: INT_RE.test(s) };
  }
  return null;
}

function computePercentile(sortedAsc: number[], p: number): number | null {
  if (sortedAsc.length === 0) return null;
  if (sortedAsc.length === 1) return roundTo(sortedAsc[0], 4);
  const idx = (sortedAsc.length - 1) * p;
  const lo = Math.floor(idx);
  const hi = Math.ceil(idx);
  if (lo === hi) return roundTo(sortedAsc[lo], 4);
  const weight = idx - lo;
  return roundTo(sortedAsc[lo] * (1 - weight) + sortedAsc[hi] * weight, 4);
}

function classifyStringPattern(s: string): string {
  const trimmed = s.trim();
  if (!trimmed) return 'Empty';
  if (EMAIL_RE.test(trimmed)) return 'Email';
  if (UUID_RE.test(trimmed)) return 'UUID';
  if (PHONE_CN_RE.test(trimmed)) return 'Phone-CN';
  if (ISO_DATETIME_RE.test(trimmed)) return 'Timestamp';
  if (ISO_DATE_RE.test(trimmed)) return 'Date';
  if (URL_RE.test(trimmed)) return 'URL';
  if (IPV4_RE.test(trimmed)) return 'IPv4';
  if (NUM_RE.test(trimmed)) return 'Numeric';
  if (
    (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
    (trimmed.startsWith('[') && trimmed.endsWith(']'))
  ) {
    return 'JSON';
  }
  if (trimmed.length <= 24) {
    let mask = '';
    for (let i = 0; i < trimmed.length; i += 1) {
      const ch = trimmed[i];
      if (ch >= 'A' && ch <= 'Z') mask += 'A';
      else if (ch >= 'a' && ch <= 'z') mask += 'a';
      else if (ch >= '0' && ch <= '9') mask += '9';
      else if (/[\u4e00-\u9fff]/.test(ch)) mask += '中';
      else mask += ch;
    }
    return mask;
  }
  return 'FreeText';
}

function stringifyProfileVal(val: unknown): string {
  if (typeof val === 'string') return val;
  if (typeof val === 'number' || typeof val === 'boolean') return String(val);
  try {
    return JSON.stringify(val);
  } catch {
    return String(val);
  }
}

export function computeLocalGridDataProfile(
  columns: string[],
  rows: Array<Record<string, unknown>>,
  label = '当前结果集',
): LocalTableDataProfileResult {
  const startedAt = Date.now();
  const totalRows = rows.length;
  const colNames =
    columns.length > 0
      ? columns
      : Array.from(
          new Set(rows.slice(0, 200).flatMap((r) => (r ? Object.keys(r) : []))),
        );

  const profileCols: LocalColumnDataProfile[] = colNames.map((columnName) => {
    let nullCount = 0;
    let nonNullCount = 0;
    let numCount = 0;
    let intCount = 0;
    let boolCount = 0;
    let dateCount = 0;
    let datetimeCount = 0;
    let jsonCount = 0;

    const nums: number[] = [];
    let numSum = 0;

    let minStr: string | null = null;
    let maxStr: string | null = null;
    let minLen = Infinity;
    let maxLen = 0;
    let lenSum = 0;

    const freq = new Map<string, number>();
    const patternFreq = new Map<string, number>();

    for (let i = 0; i < totalRows; i += 1) {
      const raw = rows[i]?.[columnName];
      if (raw === null || raw === undefined || raw === '') {
        nullCount += 1;
        continue;
      }
      nonNullCount += 1;
      const strVal = stringifyProfileVal(raw);
      const len = strVal.length;
      if (len < minLen) minLen = len;
      if (len > maxLen) maxLen = len;
      lenSum += len;

      if (minStr === null || strVal < minStr) minStr = strVal;
      if (maxStr === null || strVal > maxStr) maxStr = strVal;

      const labelKey = strVal.length > 64 ? `${strVal.slice(0, 61)}...` : strVal;
      freq.set(labelKey, (freq.get(labelKey) ?? 0) + 1);

      if (typeof raw === 'boolean' || strVal === 'true' || strVal === 'false') {
        boolCount += 1;
      }
      const parsedNum = parseFiniteNum(raw);
      if (parsedNum !== null) {
        numCount += 1;
        if (parsedNum.isInt) intCount += 1;
        nums.push(parsedNum.num);
        numSum += parsedNum.num;
      } else if (typeof raw === 'object') {
        jsonCount += 1;
      } else {
        const trimmed = strVal.trim();
        if (ISO_DATETIME_RE.test(trimmed)) datetimeCount += 1;
        else if (ISO_DATE_RE.test(trimmed)) dateCount += 1;
        else if (
          (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
          (trimmed.startsWith('[') && trimmed.endsWith(']'))
        ) {
          jsonCount += 1;
        }
      }

      const pat = classifyStringPattern(strVal);
      patternFreq.set(pat, (patternFreq.get(pat) ?? 0) + 1);
    }

    let inferredType = 'string';
    if (nonNullCount === 0) {
      inferredType = 'null';
    } else if (numCount / nonNullCount >= 0.9) {
      inferredType = intCount === numCount ? 'integer' : 'number';
    } else if (boolCount / nonNullCount >= 0.9) {
      inferredType = 'boolean';
    } else if (datetimeCount / nonNullCount >= 0.85) {
      inferredType = 'datetime';
    } else if (dateCount / nonNullCount >= 0.85) {
      inferredType = 'date';
    } else if (jsonCount / nonNullCount >= 0.85) {
      inferredType = 'json';
    }

    let minValue: string | null = minStr;
    let maxValue: string | null = maxStr;
    let avgValue: number | null = null;
    let p50Value: number | null = null;
    let p95Value: number | null = null;

    if (nums.length > 0 && (inferredType === 'integer' || inferredType === 'number')) {
      nums.sort((a, b) => a - b);
      minValue = String(nums[0]);
      maxValue = String(nums[nums.length - 1]);
      avgValue = roundTo(numSum / nums.length, 4);
      p50Value = computePercentile(nums, 0.5);
      p95Value = computePercentile(nums, 0.95);
    }

    let topPattern: string | null = null;
    let topPatternCount = 0;
    for (const [pat, cnt] of patternFreq.entries()) {
      if (cnt > topPatternCount) {
        topPattern = pat;
        topPatternCount = cnt;
      }
    }

    const topValues: LocalProfileHistogramBin[] = Array.from(freq.entries())
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .slice(0, 10)
      .map(([valLabel, count]) => ({
        label: valLabel,
        count,
        pct: nonNullCount > 0 ? roundTo((count / nonNullCount) * 100, 2) : 0,
      }));

    const distinctCount = freq.size;
    return {
      columnName,
      inferredType,
      totalRows,
      nullCount,
      nullPct: totalRows > 0 ? roundTo((nullCount / totalRows) * 100, 2) : 0,
      distinctCount,
      distinctPct: nonNullCount > 0 ? roundTo((distinctCount / nonNullCount) * 100, 2) : 0,
      minValue,
      maxValue,
      avgValue,
      p50Value,
      p95Value,
      minLen: nonNullCount > 0 && Number.isFinite(minLen) ? minLen : null,
      maxLen: nonNullCount > 0 ? maxLen : null,
      avgLen: nonNullCount > 0 ? roundTo(lenSum / nonNullCount, 2) : null,
      topPattern,
      topValues,
    };
  });

  return {
    targetLabel: label,
    sampledRows: totalRows,
    durationMs: Math.max(1, Date.now() - startedAt),
    columns: profileCols,
  };
}

// ==================== 2. DBML Bidirectional Parser/Exporter & Crow's Foot Markers ====================

export type CrowsFootCardinality = '1:1' | '1:N' | '0..N';

export interface DbmlColumnSpec {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  autoIncrement?: boolean;
  unique?: boolean;
  defaultValue?: string | null;
  comment?: string | null;
}

export interface DbmlTableSpec {
  tableName: string;
  comment?: string | null;
  columns: DbmlColumnSpec[];
}

export interface DbmlRefSpec {
  id: string;
  name?: string;
  fromTable: string;
  fromColumn: string;
  toTable: string;
  toColumn: string;
  cardinality?: CrowsFootCardinality;
  onDelete?: string;
  onUpdate?: string;
}

export interface ErSubjectArea {
  id: string;
  name: string;
  color: string;
  x: number;
  y: number;
  width: number;
  height: number;
  tables?: string[];
}

export interface ErStickyNote {
  id: string;
  title: string;
  content: string;
  color: string;
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface DbmlParsedModel {
  tables: DbmlTableSpec[];
  refs: DbmlRefSpec[];
  subjectAreas: Array<{ name: string; tables: string[] }>;
  notes: Array<{ title: string; content: string }>;
  warnings: string[];
}

function escapeDbmlSingleQuotes(s: string): string {
  return s.replace(/\\/g, '\\\\').replace(/'/g, "\\'").replace(/\r?\n/g, ' ');
}

function quoteDbmlIdentIfNeeded(ident: string): string {
  const clean = ident.trim();
  if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(clean)) return clean;
  return `"${clean.replace(/"/g, '\\"')}"`;
}

function stripDbmlQuotes(raw: string): string {
  const s = raw.trim();
  if (
    (s.startsWith('"') && s.endsWith('"')) ||
    (s.startsWith("'") && s.endsWith("'")) ||
    (s.startsWith('`') && s.endsWith('`'))
  ) {
    return s.slice(1, -1).replace(/\\(['"`\\])/g, '$1');
  }
  return s;
}

function formatDbmlDefault(raw: string): string {
  const trimmed = raw.trim();
  if (/^(?:-?\d+(?:\.\d+)?|true|false|null)$/i.test(trimmed)) return trimmed;
  if (/^[A-Za-z_][A-Za-z0-9_]*\s*\(.*\)$/.test(trimmed) || /^CURRENT_/i.test(trimmed)) {
    return `\`${trimmed.replace(/`/g, '')}\``;
  }
  const inner = stripDbmlQuotes(trimmed);
  return `'${escapeDbmlSingleQuotes(inner)}'`;
}

export function inferEdgeCardinality(
  fk: { fromTable: string; fromColumn: string; toTable: string; toColumn: string; cardinality?: CrowsFootCardinality },
  tables: Array<{ tableName: string; columns: Array<{ name: string; nullable: boolean; isPrimaryKey: boolean }> }>,
): CrowsFootCardinality {
  if (fk.cardinality === '1:1' || fk.cardinality === '1:N' || fk.cardinality === '0..N') {
    return fk.cardinality;
  }
  const child = tables.find((t) => t.tableName.toLowerCase() === fk.fromTable.toLowerCase());
  if (!child) return '1:N';
  const col = child.columns.find((c) => c.name.toLowerCase() === fk.fromColumn.toLowerCase());
  if (!col) return '1:N';
  const pkCols = child.columns.filter((c) => c.isPrimaryKey);
  if (col.isPrimaryKey && pkCols.length === 1) return '1:1';
  if (col.nullable) return '0..N';
  return '1:N';
}

export function exportErToDbml(
  tables: DbmlTableSpec[],
  refs: DbmlRefSpec[],
  opts?: {
    subjectAreas?: Array<{ name: string; tables?: string[] }>;
    stickyNotes?: Array<{ title: string; content: string }>;
  },
): string {
  const lines: string[] = [
    '// Exported by Pacer Studio ER Workbench (dbdiagram.io DBML)',
    '',
  ];

  for (const tbl of tables) {
    const tIdent = quoteDbmlIdentIfNeeded(tbl.tableName);
    lines.push(`Table ${tIdent} {`);
    for (const col of tbl.columns) {
      const cIdent = quoteDbmlIdentIfNeeded(col.name);
      const rawType = (col.dataType || 'varchar(128)').trim();
      const dbmlType = /\s/.test(rawType) ? `"${rawType.replace(/"/g, '\\"')}"` : rawType;
      const attrs: string[] = [];
      if (col.isPrimaryKey) attrs.push('pk');
      if (col.autoIncrement) attrs.push('increment');
      if (!col.nullable && !col.isPrimaryKey) attrs.push('not null');
      if (col.unique) attrs.push('unique');
      if (col.defaultValue !== null && col.defaultValue !== undefined && String(col.defaultValue).trim() !== '') {
        attrs.push(`default: ${formatDbmlDefault(String(col.defaultValue))}`);
      }
      if (col.comment && col.comment.trim()) {
        attrs.push(`note: '${escapeDbmlSingleQuotes(col.comment.trim())}'`);
      }
      const attrPart = attrs.length > 0 ? ` [${attrs.join(', ')}]` : '';
      lines.push(`  ${cIdent} ${dbmlType}${attrPart}`);
    }
    if (tbl.comment && tbl.comment.trim()) {
      lines.push(`  Note: '${escapeDbmlSingleQuotes(tbl.comment.trim())}'`);
    }
    lines.push('}');
    lines.push('');
  }

  for (const fk of refs) {
    const card = inferEdgeCardinality(fk, tables);
    const op = card === '1:1' ? '-' : '>';
    const fkNamePart = fk.name?.trim() ? ` ${quoteDbmlIdentIfNeeded(fk.name.trim())}` : '';
    const refAttrs: string[] = [];
    if (fk.onDelete && fk.onDelete !== 'NO ACTION') refAttrs.push(`delete: ${fk.onDelete.toLowerCase()}`);
    if (fk.onUpdate && fk.onUpdate !== 'NO ACTION') refAttrs.push(`update: ${fk.onUpdate.toLowerCase()}`);
    const attrPart = refAttrs.length > 0 ? ` [${refAttrs.join(', ')}]` : '';
    const cardComment = card === '0..N' ? ' // 0..N' : '';
    lines.push(
      `Ref${fkNamePart}: ${quoteDbmlIdentIfNeeded(fk.fromTable)}.${quoteDbmlIdentIfNeeded(fk.fromColumn)} ${op} ${quoteDbmlIdentIfNeeded(fk.toTable)}.${quoteDbmlIdentIfNeeded(fk.toColumn)}${attrPart}${cardComment}`,
    );
  }

  if (opts?.subjectAreas && opts.subjectAreas.length > 0) {
    lines.push('');
    for (const area of opts.subjectAreas) {
      const areaName = quoteDbmlIdentIfNeeded(area.name || 'domain');
      lines.push(`TableGroup ${areaName} {`);
      for (const tName of area.tables ?? []) {
        lines.push(`  ${quoteDbmlIdentIfNeeded(tName)}`);
      }
      lines.push('}');
    }
  }

  if (opts?.stickyNotes && opts.stickyNotes.length > 0) {
    lines.push('');
    for (const note of opts.stickyNotes) {
      const nTitle = quoteDbmlIdentIfNeeded(note.title || 'architecture_note');
      const safeBody = (note.content || '').replace(/'''/g, "'''");
      lines.push(`Note ${nTitle} {`);
      lines.push(`  '''${safeBody}'''`);
      lines.push('}');
    }
  }

  return `${lines.join('\n').trim()}\n`;
}

function splitDbmlAttributes(attrInner: string): string[] {
  const out: string[] = [];
  let buf = '';
  let quote: string | null = null;
  for (let i = 0; i < attrInner.length; i += 1) {
    const ch = attrInner[i];
    if (quote) {
      buf += ch;
      if (ch === '\\' && i + 1 < attrInner.length) {
        buf += attrInner[i + 1];
        i += 1;
      } else if (ch === quote) {
        quote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      quote = ch;
      buf += ch;
      continue;
    }
    if (ch === ',') {
      if (buf.trim()) out.push(buf.trim());
      buf = '';
      continue;
    }
    buf += ch;
  }
  if (buf.trim()) out.push(buf.trim());
  return out;
}

function stripDbmlLineComment(line: string): { code: string; comment: string } {
  let quote: string | null = null;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (quote) {
      if (ch === '\\') {
        i += 1;
      } else if (ch === quote) {
        quote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      quote = ch;
      continue;
    }
    if (ch === '/' && line[i + 1] === '/') {
      return { code: line.slice(0, i).trim(), comment: line.slice(i + 2).trim() };
    }
  }
  return { code: line.trim(), comment: '' };
}

function parseQualifiedTableCol(token: string): { table: string; column: string } | null {
  const parts = token
    .trim()
    .split('.')
    .map((p) => stripDbmlQuotes(p));
  if (parts.length < 2) return null;
  return {
    table: parts[parts.length - 2],
    column: parts[parts.length - 1],
  };
}

function mapDbmlAction(raw?: string): string | undefined {
  if (!raw) return undefined;
  const up = raw.trim().toUpperCase();
  if (up === 'CASCADE') return 'CASCADE';
  if (up === 'SET NULL') return 'SET NULL';
  if (up === 'RESTRICT') return 'RESTRICT';
  if (up === 'NO ACTION') return 'NO ACTION';
  return undefined;
}

export function parseDbmlToErModel(dbml: string): DbmlParsedModel {
  const tables: DbmlTableSpec[] = [];
  const refs: DbmlRefSpec[] = [];
  const subjectAreas: Array<{ name: string; tables: string[] }> = [];
  const notes: Array<{ title: string; content: string }> = [];
  const warnings: string[] = [];

  const rawLines = dbml.replace(/\r\n/g, '\n').split('\n');
  let i = 0;

  const parseRefExpression = (
    expr: string,
    explicitName?: string,
    lineComment = '',
  ) => {
    const bracketMatch = expr.match(/\[([\s\S]+)\]\s*$/);
    const attrInner = bracketMatch ? bracketMatch[1] : '';
    const core = bracketMatch ? expr.slice(0, bracketMatch.index).trim() : expr.trim();

    const relMatch = core.match(/^([^\s]+)\s*(<>|[><-])\s*([^\s]+)$/);
    if (!relMatch) {
      warnings.push(`无法解析 Ref 表达式: ${expr}`);
      return;
    }
    const left = parseQualifiedTableCol(relMatch[1]);
    const op = relMatch[2];
    const right = parseQualifiedTableCol(relMatch[3]);
    if (!left || !right) {
      warnings.push(`Ref 引用格式不完整: ${expr}`);
      return;
    }

    let fromTable = left.table;
    let fromColumn = left.column;
    let toTable = right.table;
    let toColumn = right.column;
    let cardinality: CrowsFootCardinality = '1:N';

    if (op === '-') {
      cardinality = '1:1';
    } else if (op === '<') {
      // parent < child -> child references parent
      fromTable = right.table;
      fromColumn = right.column;
      toTable = left.table;
      toColumn = left.column;
      cardinality = lineComment.includes('0..N') ? '0..N' : '1:N';
    } else {
      cardinality = lineComment.includes('0..N') ? '0..N' : '1:N';
    }

    let onDelete: string | undefined;
    let onUpdate: string | undefined;
    if (attrInner) {
      for (const a of splitDbmlAttributes(attrInner)) {
        const delM = a.match(/^delete\s*:\s*(.+)$/i);
        const updM = a.match(/^update\s*:\s*(.+)$/i);
        if (delM) onDelete = mapDbmlAction(stripDbmlQuotes(delM[1]));
        if (updM) onUpdate = mapDbmlAction(stripDbmlQuotes(updM[1]));
      }
    }

    const refName = explicitName?.trim() || `fk_${fromTable}_${fromColumn}`;
    refs.push({
      id: `dbml-ref:${refs.length + 1}:${fromTable}.${fromColumn}->${toTable}.${toColumn}`,
      name: refName,
      fromTable,
      fromColumn,
      toTable,
      toColumn,
      cardinality,
      onDelete: onDelete ?? 'RESTRICT',
      onUpdate: onUpdate ?? 'CASCADE',
    });
  };

  while (i < rawLines.length) {
    const { code, comment } = stripDbmlLineComment(rawLines[i]);
    if (!code) {
      i += 1;
      continue;
    }

    // 1. Table block
    const tblMatch = code.match(
      /^Table\s+(?:(?:"[^"]+"|`[^`]+`|[A-Za-z0-9_]+)\.)?("[^"]+"|`[^`]+`|[A-Za-z0-9_]+)(?:\s+as\s+[A-Za-z0-9_]+)?(?:\s*\[([^\]]*)\])?\s*\{$/i,
    );
    if (tblMatch) {
      const tableName = stripDbmlQuotes(tblMatch[1]);
      let tableComment: string | null = null;
      if (tblMatch[2]) {
        for (const a of splitDbmlAttributes(tblMatch[2])) {
          const nm = a.match(/^note\s*:\s*(.+)$/i);
          if (nm) tableComment = stripDbmlQuotes(nm[1]);
        }
      }
      const columns: DbmlColumnSpec[] = [];
      let inSubBlock = false;
      i += 1;
      while (i < rawLines.length) {
        const inner = stripDbmlLineComment(rawLines[i]).code;
        i += 1;
        if (!inner) continue;
        if (inner === '}') {
          if (inSubBlock) {
            inSubBlock = false;
            continue;
          }
          break;
        }
        if (inSubBlock) continue;
        if (/^(?:indexes|checks)\s*\{$/i.test(inner)) {
          inSubBlock = true;
          continue;
        }
        const tblNoteMatch = inner.match(/^Note\s*:\s*(.+)$/i);
        if (tblNoteMatch) {
          tableComment = stripDbmlQuotes(tblNoteMatch[1]);
          continue;
        }

        // Parse column: colName colType [attrs]
        const attrMatch = inner.match(/\[([\s\S]+)\]\s*$/);
        const attrStr = attrMatch ? attrMatch[1] : '';
        const head = (attrMatch ? inner.slice(0, attrMatch.index) : inner).trim();
        const colMatch = head.match(/^("[^"]+"|`[^`]+`|[^\s]+)\s+(.+)$/);
        if (!colMatch) continue;
        const colName = stripDbmlQuotes(colMatch[1]);
        const colType = stripDbmlQuotes(colMatch[2].trim());

        let isPrimaryKey = false;
        let nullable = true;
        let autoIncrement = false;
        let unique = false;
        let defaultValue: string | null = null;
        let colComment: string | null = null;

        if (attrStr) {
          for (const attr of splitDbmlAttributes(attrStr)) {
            const low = attr.toLowerCase();
            if (low === 'pk' || low === 'primary key') {
              isPrimaryKey = true;
              nullable = false;
            } else if (low === 'not null') {
              nullable = false;
            } else if (low === 'null') {
              nullable = true;
            } else if (low === 'increment') {
              autoIncrement = true;
            } else if (low === 'unique') {
              unique = true;
            } else if (/^default\s*:/i.test(attr)) {
              const valRaw = attr.slice(attr.indexOf(':') + 1).trim();
              defaultValue = stripDbmlQuotes(valRaw);
            } else if (/^note\s*:/i.test(attr)) {
              const noteRaw = attr.slice(attr.indexOf(':') + 1).trim();
              colComment = stripDbmlQuotes(noteRaw);
            } else if (/^ref\s*:/i.test(attr)) {
              const refExpr = attr.slice(attr.indexOf(':') + 1).trim();
              const inlineRefM = refExpr.match(/^(<>|[><-])\s*([^\s]+)$/);
              if (inlineRefM) {
                parseRefExpression(
                  `${tableName}.${colName} ${inlineRefM[1]} ${inlineRefM[2]}`,
                  `fk_${tableName}_${colName}`,
                );
              }
            }
          }
        }

        columns.push({
          name: colName,
          dataType: colType,
          nullable,
          isPrimaryKey,
          autoIncrement,
          unique,
          defaultValue,
          comment: colComment,
        });
      }

      tables.push({ tableName, comment: tableComment, columns });
      continue;
    }

    // 2. Single-line Ref
    const singleRefMatch = code.match(/^Ref(?:\s+("[^"]+"|[A-Za-z0-9_]+))?\s*:\s*(.+)$/i);
    if (singleRefMatch) {
      parseRefExpression(
        singleRefMatch[2],
        singleRefMatch[1] ? stripDbmlQuotes(singleRefMatch[1]) : undefined,
        comment,
      );
      i += 1;
      continue;
    }

    // 3. Multi-line Ref block
    const blockRefMatch = code.match(/^Ref(?:\s+("[^"]+"|[A-Za-z0-9_]+))?\s*\{$/i);
    if (blockRefMatch) {
      const explicitName = blockRefMatch[1] ? stripDbmlQuotes(blockRefMatch[1]) : undefined;
      i += 1;
      while (i < rawLines.length) {
        const refLine = stripDbmlLineComment(rawLines[i]);
        i += 1;
        if (refLine.code === '}') break;
        if (refLine.code) parseRefExpression(refLine.code, explicitName, refLine.comment);
      }
      continue;
    }

    // 4. TableGroup (Subject Area)
    const groupMatch = code.match(/^TableGroup\s+("[^"]+"|`[^`]+`|[A-Za-z0-9_\u4e00-\u9fff-]+)\s*\{$/i);
    if (groupMatch) {
      const groupName = stripDbmlQuotes(groupMatch[1]);
      const grpTables: string[] = [];
      i += 1;
      while (i < rawLines.length) {
        const gLine = stripDbmlLineComment(rawLines[i]).code;
        i += 1;
        if (gLine === '}') break;
        if (gLine) grpTables.push(stripDbmlQuotes(gLine));
      }
      subjectAreas.push({ name: groupName, tables: grpTables });
      continue;
    }

    // 5. Sticky Note block
    const noteMatch = code.match(/^Note\s+("[^"]+"|`[^`]+`|[A-Za-z0-9_\u4e00-\u9fff-]+)\s*\{$/i);
    if (noteMatch) {
      const title = stripDbmlQuotes(noteMatch[1]);
      const bodyParts: string[] = [];
      i += 1;
      while (i < rawLines.length) {
        const raw = rawLines[i].trim();
        i += 1;
        if (raw === '}') break;
        bodyParts.push(raw.replace(/^'''|'''$/g, '').replace(/^'|'$/g, ''));
      }
      notes.push({ title, content: bodyParts.join('\n').trim() });
      continue;
    }

    i += 1;
  }

  return { tables, refs, subjectAreas, notes, warnings };
}

export interface CrowsFootMarkerDef {
  id: string;
  kind: 'one' | 'zero-or-one' | 'many' | 'zero-or-many';
  tone: 'normal' | 'highlight' | 'draft';
  color: string;
  markerWidth: number;
  markerHeight: number;
  refX: number;
  refY: number;
  orient: string;
  paths: string[];
  circles: Array<{ cx: number; cy: number; r: number; fill: string }>;
}

export function getCrowsFootMarkerDefs(colorMap?: {
  normal?: string;
  highlight?: string;
  draft?: string;
}): CrowsFootMarkerDef[] {
  const tones: Array<{ tone: 'normal' | 'highlight' | 'draft'; color: string }> = [
    { tone: 'normal', color: colorMap?.normal || '#6f737a' },
    { tone: 'highlight', color: colorMap?.highlight || '#3574f0' },
    { tone: 'draft', color: colorMap?.draft || '#338555' },
  ];

  const defs: CrowsFootMarkerDef[] = [];
  for (const { tone, color } of tones) {
    // 1. Mandatory ONE: || (two perpendicular ticks)
    defs.push({
      id: `pacer-cf-one-${tone}`,
      kind: 'one',
      tone,
      color,
      markerWidth: 16,
      markerHeight: 16,
      refX: 14,
      refY: 8,
      orient: 'auto-start-reverse',
      paths: ['M 6,3 L 6,13', 'M 10,3 L 10,13', 'M 0,8 L 14,8'],
      circles: [],
    });

    // 2. Optional ONE: o| (circle + perpendicular bar)
    defs.push({
      id: `pacer-cf-zero-one-${tone}`,
      kind: 'zero-or-one',
      tone,
      color,
      markerWidth: 18,
      markerHeight: 16,
      refX: 16,
      refY: 8,
      orient: 'auto-start-reverse',
      paths: ['M 12,3 L 12,13', 'M 0,8 L 4,8', 'M 10,8 L 16,8'],
      circles: [{ cx: 7, cy: 8, r: 3, fill: 'var(--bg-editor, #1e1f22)' }],
    });

    // 3. Mandatory MANY: |< (perpendicular bar + 3-prong crow's foot)
    defs.push({
      id: `pacer-cf-many-${tone}`,
      kind: 'many',
      tone,
      color,
      markerWidth: 18,
      markerHeight: 16,
      refX: 16,
      refY: 8,
      orient: 'auto-start-reverse',
      paths: [
        'M 5,3 L 5,13',
        'M 0,8 L 16,8',
        'M 8,8 L 16,2',
        'M 8,8 L 16,14',
      ],
      circles: [],
    });

    // 4. Optional MANY: o< (circle + 3-prong crow's foot)
    defs.push({
      id: `pacer-cf-zero-many-${tone}`,
      kind: 'zero-or-many',
      tone,
      color,
      markerWidth: 20,
      markerHeight: 16,
      refX: 18,
      refY: 8,
      orient: 'auto-start-reverse',
      paths: [
        'M 0,8 L 3,8',
        'M 9,8 L 18,8',
        'M 10,8 L 18,2',
        'M 10,8 L 18,14',
      ],
      circles: [{ cx: 6, cy: 8, r: 3, fill: 'var(--bg-editor, #1e1f22)' }],
    });
  }

  return defs;
}

export function resolveCrowsFootEdgeMarkers(
  cardinality: CrowsFootCardinality,
  tone: 'normal' | 'highlight' | 'draft',
): { markerStart: string; markerEnd: string; label: string } {
  // Edge goes from child (fromTable) -> parent (toTable)
  if (cardinality === '1:1') {
    return {
      markerStart: `url(#pacer-cf-one-${tone})`,
      markerEnd: `url(#pacer-cf-one-${tone})`,
      label: '1 : 1',
    };
  }
  if (cardinality === '0..N') {
    return {
      markerStart: `url(#pacer-cf-zero-many-${tone})`,
      markerEnd: `url(#pacer-cf-zero-one-${tone})`,
      label: '0..N : 1',
    };
  }
  return {
    markerStart: `url(#pacer-cf-many-${tone})`,
    markerEnd: `url(#pacer-cf-one-${tone})`,
    label: '1 : N',
  };
}

// ==================== 3. Multi-Feature GIS Spatial Overlay Calculator ====================

export type GeoCoord2D = [number, number];

export interface GeoOverlayFeatureInput {
  label: string;
  wktOrGeoJson: string;
  row?: Record<string, unknown>;
  color?: string;
}

export interface GeoProjectedFeature {
  index: number;
  label: string;
  format: 'WKT' | 'GeoJSON';
  geometryType: string;
  srid: number | null;
  color: string;
  row?: Record<string, unknown>;
  polygonPaths: string[];
  linePaths: string[];
  points: Array<{ sx: number; sy: number; raw: GeoCoord2D }>;
  centroid: GeoCoord2D;
  centroidScreen: { sx: number; sy: number };
  vertexCount: number;
  lengthKm: number;
  areaSqKm: number;
}

export interface MultiFeatureGeoLayerResult {
  viewWidth: number;
  viewHeight: number;
  pad: number;
  isWgs84: boolean;
  bbox: { minX: number; minY: number; maxX: number; maxY: number };
  graticule: {
    vLines: Array<{ x: number; coord: number; label: string }>;
    hLines: Array<{ y: number; coord: number; label: string }>;
  };
  features: GeoProjectedFeature[];
  totalFeatures: number;
  totalVertices: number;
  bboxWidthKm: number;
  bboxHeightKm: number;
  totalLineLengthKm: number;
  totalAreaSqKm: number;
  pairDistanceKm: number | null;
}

const GEO_LAYER_PALETTE = [
  '#3574f0',
  '#10b981',
  '#f59e0b',
  '#ef4444',
  '#8b5cf6',
  '#06b6d4',
  '#ec4899',
  '#84cc16',
];

const EARTH_RADIUS_KM = 6371.0088;

export function computeHaversineDistanceKm(a: GeoCoord2D, b: GeoCoord2D): number {
  const toRad = (deg: number) => (deg * Math.PI) / 180;
  const dLat = toRad(b[1] - a[1]);
  const dLon = toRad(b[0] - a[0]);
  const lat1 = toRad(a[1]);
  const lat2 = toRad(b[1]);
  const h =
    Math.sin(dLat / 2) * Math.sin(dLat / 2) +
    Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
  const c = 2 * Math.atan2(Math.sqrt(h), Math.sqrt(Math.max(0, 1 - h)));
  return roundTo(EARTH_RADIUS_KM * c, 4);
}

export function computeLineLengthKm(coords: GeoCoord2D[], isWgs84 = true): number {
  if (coords.length < 2) return 0;
  let total = 0;
  for (let i = 1; i < coords.length; i += 1) {
    if (isWgs84) {
      total += computeHaversineDistanceKm(coords[i - 1], coords[i]);
    } else {
      const dx = coords[i][0] - coords[i - 1][0];
      const dy = coords[i][1] - coords[i - 1][1];
      total += Math.sqrt(dx * dx + dy * dy);
    }
  }
  return roundTo(total, 4);
}

function ringAreaEstimate(ring: GeoCoord2D[], isWgs84: boolean): number {
  if (ring.length < 3) return 0;
  if (!isWgs84) {
    let sum = 0;
    for (let i = 0; i < ring.length; i += 1) {
      const [x0, y0] = ring[i];
      const [x1, y1] = ring[(i + 1) % ring.length];
      sum += x0 * y1 - x1 * y0;
    }
    return Math.abs(sum) / 2;
  }
  // Spherical excess approximation (Chamberlain-Duquette) in km²
  const toRad = (deg: number) => (deg * Math.PI) / 180;
  let acc = 0;
  const n = ring.length;
  for (let i = 0; i < n; i += 1) {
    const p1 = ring[i];
    const p2 = ring[(i + 1) % n];
    acc += toRad(p2[0] - p1[0]) * (2 + Math.sin(toRad(p1[1])) + Math.sin(toRad(p2[1])));
  }
  return Math.abs((acc * EARTH_RADIUS_KM * EARTH_RADIUS_KM) / 2);
}

export function computePolygonAreaSqKm(rings: GeoCoord2D[][], isWgs84 = true): number {
  if (rings.length === 0) return 0;
  let area = ringAreaEstimate(rings[0], isWgs84);
  for (let i = 1; i < rings.length; i += 1) {
    area = Math.max(0, area - ringAreaEstimate(rings[i], isWgs84));
  }
  return roundTo(area, 4);
}

interface RawParsedGeo {
  format: 'WKT' | 'GeoJSON';
  geometryType: string;
  srid: number | null;
  points: GeoCoord2D[];
  lines: GeoCoord2D[][];
  polygons: GeoCoord2D[][][];
}

function splitGeoTopCommas(text: string): string[] {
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

function unwrapGeoParens(text: string): string | null {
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

function parseGeoCoordPair(raw: string): GeoCoord2D | null {
  const cleaned = raw.trim().replace(/^\(/, '').replace(/\)$/, '').trim();
  if (!cleaned) return null;
  const toks = cleaned.split(/\s+/).map(Number);
  if (toks.length < 2 || !Number.isFinite(toks[0]) || !Number.isFinite(toks[1])) return null;
  return [toks[0], toks[1]];
}

function parseGeoCoordSeq(raw: string): GeoCoord2D[] {
  const out: GeoCoord2D[] = [];
  for (const seg of splitGeoTopCommas(raw)) {
    const p = parseGeoCoordPair(seg);
    if (p) out.push(p);
  }
  return out;
}

function collectRawWkt(rawWkt: string, bucket: RawParsedGeo): string | null {
  const m = rawWkt
    .trim()
    .match(
      /^(POINT|LINESTRING|POLYGON|MULTIPOINT|MULTILINESTRING|MULTIPOLYGON|GEOMETRYCOLLECTION)\s*(?:(?:ZM|Z|M)\s*)?(EMPTY|\([\s\S]+\))$/i,
    );
  if (!m) return null;
  const gType = m[1].toUpperCase();
  if (m[2].trim().toUpperCase() === 'EMPTY') return gType;
  const inner = unwrapGeoParens(m[2]);
  if (inner === null) return null;

  if (gType === 'POINT') {
    const pt = parseGeoCoordPair(inner);
    if (!pt) return null;
    bucket.points.push(pt);
    return gType;
  }
  if (gType === 'LINESTRING') {
    const pts = parseGeoCoordSeq(inner);
    if (pts.length < 2) return null;
    bucket.lines.push(pts);
    return gType;
  }
  if (gType === 'POLYGON') {
    const rings: GeoCoord2D[][] = [];
    for (const seg of splitGeoTopCommas(inner)) {
      const rIn = unwrapGeoParens(seg);
      if (rIn === null) return null;
      const ring = parseGeoCoordSeq(rIn);
      if (ring.length >= 3) rings.push(ring);
    }
    if (rings.length === 0) return null;
    bucket.polygons.push(rings);
    return gType;
  }
  if (gType === 'MULTIPOINT') {
    let added = 0;
    for (const seg of splitGeoTopCommas(inner)) {
      const pt = parseGeoCoordPair(seg);
      if (pt) {
        bucket.points.push(pt);
        added += 1;
      }
    }
    return added > 0 ? gType : null;
  }
  if (gType === 'MULTILINESTRING') {
    let added = 0;
    for (const seg of splitGeoTopCommas(inner)) {
      const lIn = unwrapGeoParens(seg);
      if (lIn === null) return null;
      const pts = parseGeoCoordSeq(lIn);
      if (pts.length >= 2) {
        bucket.lines.push(pts);
        added += 1;
      }
    }
    return added > 0 ? gType : null;
  }
  if (gType === 'MULTIPOLYGON') {
    let added = 0;
    for (const polySeg of splitGeoTopCommas(inner)) {
      const pIn = unwrapGeoParens(polySeg);
      if (pIn === null) return null;
      const rings: GeoCoord2D[][] = [];
      for (const rSeg of splitGeoTopCommas(pIn)) {
        const rIn = unwrapGeoParens(rSeg);
        if (rIn === null) return null;
        const ring = parseGeoCoordSeq(rIn);
        if (ring.length >= 3) rings.push(ring);
      }
      if (rings.length > 0) {
        bucket.polygons.push(rings);
        added += 1;
      }
    }
    return added > 0 ? gType : null;
  }
  if (gType === 'GEOMETRYCOLLECTION') {
    let added = 0;
    for (const child of splitGeoTopCommas(inner)) {
      if (collectRawWkt(child, bucket)) added += 1;
    }
    return added > 0 ? gType : null;
  }
  return null;
}

function toJsonCoord(c: unknown): GeoCoord2D | null {
  if (!Array.isArray(c) || c.length < 2) return null;
  const x = Number(c[0]);
  const y = Number(c[1]);
  return Number.isFinite(x) && Number.isFinite(y) ? [x, y] : null;
}

function toJsonCoordList(arr: unknown): GeoCoord2D[] {
  if (!Array.isArray(arr)) return [];
  const out: GeoCoord2D[] = [];
  for (const item of arr) {
    const p = toJsonCoord(item);
    if (p) out.push(p);
  }
  return out;
}

function collectRawGeoJson(obj: unknown, bucket: RawParsedGeo): string | null {
  if (!obj || typeof obj !== 'object') return null;
  const rec = obj as Record<string, unknown>;
  const type = typeof rec.type === 'string' ? rec.type : '';
  if (type === 'Feature') return collectRawGeoJson(rec.geometry, bucket) ? 'Feature' : null;
  if (type === 'FeatureCollection' && Array.isArray(rec.features)) {
    let ok = 0;
    for (const f of rec.features) if (collectRawGeoJson(f, bucket)) ok += 1;
    return ok > 0 ? 'FeatureCollection' : null;
  }
  if (type === 'GeometryCollection' && Array.isArray(rec.geometries)) {
    let ok = 0;
    for (const g of rec.geometries) if (collectRawGeoJson(g, bucket)) ok += 1;
    return ok > 0 ? 'GeometryCollection' : null;
  }
  if (type === 'Point') {
    const pt = toJsonCoord(rec.coordinates);
    if (!pt) return null;
    bucket.points.push(pt);
    return type;
  }
  if (type === 'MultiPoint') {
    const pts = toJsonCoordList(rec.coordinates);
    if (pts.length === 0) return null;
    bucket.points.push(...pts);
    return type;
  }
  if (type === 'LineString') {
    const pts = toJsonCoordList(rec.coordinates);
    if (pts.length < 2) return null;
    bucket.lines.push(pts);
    return type;
  }
  if (type === 'MultiLineString' && Array.isArray(rec.coordinates)) {
    let ok = 0;
    for (const l of rec.coordinates) {
      const pts = toJsonCoordList(l);
      if (pts.length >= 2) {
        bucket.lines.push(pts);
        ok += 1;
      }
    }
    return ok > 0 ? type : null;
  }
  if (type === 'Polygon' && Array.isArray(rec.coordinates)) {
    const rings: GeoCoord2D[][] = [];
    for (const r of rec.coordinates) {
      const pts = toJsonCoordList(r);
      if (pts.length >= 3) rings.push(pts);
    }
    if (rings.length === 0) return null;
    bucket.polygons.push(rings);
    return type;
  }
  if (type === 'MultiPolygon' && Array.isArray(rec.coordinates)) {
    let ok = 0;
    for (const poly of rec.coordinates) {
      if (!Array.isArray(poly)) continue;
      const rings: GeoCoord2D[][] = [];
      for (const r of poly) {
        const pts = toJsonCoordList(r);
        if (pts.length >= 3) rings.push(pts);
      }
      if (rings.length > 0) {
        bucket.polygons.push(rings);
        ok += 1;
      }
    }
    return ok > 0 ? type : null;
  }
  return null;
}

function parseRawSpatialText(text: string): RawParsedGeo | null {
  const trimmed = (text || '').trim();
  if (!trimmed) return null;
  if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
    try {
      const parsed = JSON.parse(trimmed);
      const bucket: RawParsedGeo = {
        format: 'GeoJSON',
        geometryType: '',
        srid: null,
        points: [],
        lines: [],
        polygons: [],
      };
      const gType = collectRawGeoJson(parsed, bucket);
      if (!gType) return null;
      bucket.geometryType = gType;
      return bucket;
    } catch {
      return null;
    }
  }
  let srid: number | null = null;
  let body = trimmed;
  const sridM = trimmed.match(/^SRID\s*=\s*(\d+)\s*;\s*([\s\S]+)$/i);
  if (sridM) {
    srid = Number(sridM[1]);
    body = sridM[2].trim();
  }
  const bucket: RawParsedGeo = {
    format: 'WKT',
    geometryType: '',
    srid,
    points: [],
    lines: [],
    polygons: [],
  };
  const gType = collectRawWkt(body, bucket);
  if (!gType) return null;
  bucket.geometryType = gType;
  return bucket;
}

function formatWgs84Tick(val: number, axis: 'lon' | 'lat', isWgs84: boolean): string {
  if (!Number.isFinite(val)) return '0';
  if (isWgs84) {
    const absVal = Math.abs(val);
    const digits = absVal >= 10 ? 3 : 4;
    const suffix = axis === 'lon' ? (val >= 0 ? '°E' : '°W') : val >= 0 ? '°N' : '°S';
    return `${absVal.toFixed(digits)}${suffix}`;
  }
  if (Math.abs(val) >= 1000) return val.toFixed(1);
  return val.toFixed(3);
}

export function buildMultiFeatureGeoLayer(
  features: GeoOverlayFeatureInput[],
  viewW = 420,
  viewH = 280,
  pad = 36,
): MultiFeatureGeoLayerResult {
  const parsedEntries: Array<{ input: GeoOverlayFeatureInput; raw: RawParsedGeo }> = [];
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  let totalVertices = 0;

  const visitCoord = ([x, y]: GeoCoord2D) => {
    if (x < minX) minX = x;
    if (x > maxX) maxX = x;
    if (y < minY) minY = y;
    if (y > maxY) maxY = y;
    totalVertices += 1;
  };

  for (const feat of features) {
    const raw = parseRawSpatialText(feat.wktOrGeoJson);
    if (!raw) continue;
    parsedEntries.push({ input: feat, raw });
    for (const pt of raw.points) visitCoord(pt);
    for (const line of raw.lines) for (const pt of line) visitCoord(pt);
    for (const poly of raw.polygons) for (const ring of poly) for (const pt of ring) visitCoord(pt);
  }

  if (parsedEntries.length === 0 || !Number.isFinite(minX)) {
    return {
      viewWidth: viewW,
      viewHeight: viewH,
      pad,
      isWgs84: true,
      bbox: { minX: 0, minY: 0, maxX: 0, maxY: 0 },
      graticule: { vLines: [], hLines: [] },
      features: [],
      totalFeatures: 0,
      totalVertices: 0,
      bboxWidthKm: 0,
      bboxHeightKm: 0,
      totalLineLengthKm: 0,
      totalAreaSqKm: 0,
      pairDistanceKm: null,
    };
  }

  const isWgs84 = minX >= -180 && maxX <= 180 && minY >= -90 && maxY <= 90;
  const rawSpanX = maxX - minX;
  const rawSpanY = maxY - minY;
  const spanX = rawSpanX > 1e-9 ? rawSpanX : 0.02;
  const spanY = rawSpanY > 1e-9 ? rawSpanY : 0.02;
  const cx = (minX + maxX) / 2;
  const cy = (minY + maxY) / 2;

  const plotW = Math.max(40, viewW - pad * 2);
  const plotH = Math.max(40, viewH - pad * 2);
  const scale = Math.min(plotW / spanX, plotH / spanY) * 0.88;

  const project = ([x, y]: GeoCoord2D): [number, number] => [
    roundTo(viewW / 2 + (x - cx) * scale, 2),
    roundTo(viewH / 2 - (y - cy) * scale, 2),
  ];

  // Build 4-step graticule grid
  const steps = 4;
  const halfWorldW = (viewW / 2 - pad) / Math.max(1e-9, scale);
  const halfWorldH = (viewH / 2 - pad) / Math.max(1e-9, scale);
  const vLines: Array<{ x: number; coord: number; label: string }> = [];
  const hLines: Array<{ y: number; coord: number; label: string }> = [];
  for (let i = 0; i <= steps; i += 1) {
    const t = i / steps;
    const wx = cx - halfWorldW + halfWorldW * 2 * t;
    const wy = cy - halfWorldH + halfWorldH * 2 * t;
    const [sx] = project([wx, cy]);
    const [, sy] = project([cx, wy]);
    vLines.push({ x: roundTo(sx, 1), coord: roundTo(wx, 6), label: formatWgs84Tick(wx, 'lon', isWgs84) });
    hLines.push({ y: roundTo(sy, 1), coord: roundTo(wy, 6), label: formatWgs84Tick(wy, 'lat', isWgs84) });
  }

  let totalLineLengthKm = 0;
  let totalAreaSqKm = 0;

  const projectedFeatures: GeoProjectedFeature[] = parsedEntries.map(({ input, raw }, idx) => {
    const color = input.color || GEO_LAYER_PALETTE[idx % GEO_LAYER_PALETTE.length];
    let sumX = 0;
    let sumY = 0;
    let vCnt = 0;
    const accPt = (pt: GeoCoord2D) => {
      sumX += pt[0];
      sumY += pt[1];
      vCnt += 1;
    };

    const polygonPaths = raw.polygons.map((poly) =>
      poly
        .map((ring) => {
          const cmds = ring.map((pt, pIdx) => {
            accPt(pt);
            const [sx, sy] = project(pt);
            return `${pIdx === 0 ? 'M' : 'L'} ${sx} ${sy}`;
          });
          return `${cmds.join(' ')} Z`;
        })
        .join(' '),
    );

    const linePaths = raw.lines.map((line) =>
      line
        .map((pt, pIdx) => {
          accPt(pt);
          const [sx, sy] = project(pt);
          return `${pIdx === 0 ? 'M' : 'L'} ${sx} ${sy}`;
        })
        .join(' '),
    );

    const points = raw.points.map((pt) => {
      accPt(pt);
      const [sx, sy] = project(pt);
      return { sx, sy, raw: pt };
    });

    const centroid: GeoCoord2D =
      vCnt > 0 ? [roundTo(sumX / vCnt, 6), roundTo(sumY / vCnt, 6)] : [cx, cy];
    const [csx, csy] = project(centroid);

    let lengthKm = 0;
    for (const line of raw.lines) {
      lengthKm += computeLineLengthKm(line, isWgs84);
    }
    let areaSqKm = 0;
    for (const poly of raw.polygons) {
      areaSqKm += computePolygonAreaSqKm(poly, isWgs84);
    }
    lengthKm = roundTo(lengthKm, 4);
    areaSqKm = roundTo(areaSqKm, 4);
    totalLineLengthKm += lengthKm;
    totalAreaSqKm += areaSqKm;

    return {
      index: idx,
      label: input.label || `要素 #${idx + 1}`,
      format: raw.format,
      geometryType: raw.geometryType,
      srid: raw.srid,
      color,
      row: input.row,
      polygonPaths,
      linePaths,
      points,
      centroid,
      centroidScreen: { sx: csx, sy: csy },
      vertexCount: vCnt,
      lengthKm,
      areaSqKm,
    };
  });

  const bboxWidthKm = isWgs84
    ? computeHaversineDistanceKm([minX, cy], [maxX, cy])
    : roundTo(maxX - minX, 4);
  const bboxHeightKm = isWgs84
    ? computeHaversineDistanceKm([cx, minY], [cx, maxY])
    : roundTo(maxY - minY, 4);

  const pairDistanceKm =
    projectedFeatures.length >= 2
      ? isWgs84
        ? computeHaversineDistanceKm(projectedFeatures[0].centroid, projectedFeatures[1].centroid)
        : roundTo(
            Math.hypot(
              projectedFeatures[1].centroid[0] - projectedFeatures[0].centroid[0],
              projectedFeatures[1].centroid[1] - projectedFeatures[0].centroid[1],
            ),
            4,
          )
      : null;

  return {
    viewWidth: viewW,
    viewHeight: viewH,
    pad,
    isWgs84,
    bbox: { minX, minY, maxX, maxY },
    graticule: { vLines, hLines },
    features: projectedFeatures,
    totalFeatures: projectedFeatures.length,
    totalVertices,
    bboxWidthKm,
    bboxHeightKm,
    totalLineLengthKm: roundTo(totalLineLengthKm, 4),
    totalAreaSqKm: roundTo(totalAreaSqKm, 4),
    pairDistanceKm,
  };
}

// ==================== 4. MongoDB Visual Pipeline Templates & Schema Sampler ====================

export type MongoVisualAggOp =
  | '$match'
  | '$lookup'
  | '$unwind'
  | '$group'
  | '$project'
  | '$sort'
  | '$limit';

export interface MongoAggStageTemplate {
  operator: MongoVisualAggOp;
  label: string;
  summary: string;
  defaultBody: string;
  presets: Array<{ name: string; body: string }>;
}

export const MONGO_AGG_STAGE_LIBRARY: MongoAggStageTemplate[] = [
  {
    operator: '$match',
    label: '条件筛选',
    summary: '过滤符合条件的文档（建议前置以命中索引）',
    defaultBody: '{\n  "status": "ACTIVE"\n}',
    presets: [
      { name: '等值过滤', body: '{\n  "status": "ACTIVE"\n}' },
      { name: '范围筛选', body: '{\n  "amount": { "$gte": 100, "$lte": 5000 }\n}' },
      { name: '模糊匹配', body: '{\n  "name": { "$regex": "^order_", "$options": "i" }\n}' },
    ],
  },
  {
    operator: '$lookup',
    label: '关联连接',
    summary: '跨集合左外连接（类似 SQL LEFT JOIN）',
    defaultBody:
      '{\n  "from": "users",\n  "localField": "userId",\n  "foreignField": "_id",\n  "as": "userInfo"\n}',
    presets: [
      {
        name: '基础关联',
        body: '{\n  "from": "users",\n  "localField": "userId",\n  "foreignField": "_id",\n  "as": "userInfo"\n}',
      },
      {
        name: '子管道关联',
        body: '{\n  "from": "orders",\n  "let": { "uid": "$_id" },\n  "pipeline": [\n    { "$match": { "$expr": { "$eq": ["$userId", "$$uid"] } } },\n    { "$limit": 5 }\n  ],\n  "as": "recentOrders"\n}',
      },
    ],
  },
  {
    operator: '$unwind',
    label: '数组展开',
    summary: '将数组字段拆分为多条独立文档',
    defaultBody: '{\n  "path": "$tags",\n  "preserveNullAndEmptyArrays": true\n}',
    presets: [
      { name: '保留空数组', body: '{\n  "path": "$tags",\n  "preserveNullAndEmptyArrays": true\n}' },
      { name: '简洁展开', body: '"$items"' },
    ],
  },
  {
    operator: '$group',
    label: '分组聚合',
    summary: '按维度键聚合统计计数、求和、均值或集合',
    defaultBody: '{\n  "_id": "$category",\n  "count": { "$sum": 1 },\n  "totalAmount": { "$sum": "$amount" }\n}',
    presets: [
      { name: '分类计数求和', body: '{\n  "_id": "$category",\n  "count": { "$sum": 1 },\n  "totalAmount": { "$sum": "$amount" }\n}' },
      { name: '全局汇总', body: '{\n  "_id": null,\n  "totalDocs": { "$sum": 1 },\n  "avgVal": { "$avg": "$amount" }\n}' },
    ],
  },
  {
    operator: '$project',
    label: '字段投影',
    summary: '裁剪输出字段或计算派生表达式列',
    defaultBody: '{\n  "_id": 1,\n  "status": 1,\n  "amount": 1\n}',
    presets: [
      { name: '精选字段', body: '{\n  "_id": 1,\n  "status": 1,\n  "amount": 1\n}' },
      { name: '排除敏感列', body: '{\n  "password": 0,\n  "secret": 0\n}' },
    ],
  },
  {
    operator: '$sort',
    label: '排序',
    summary: '按指定字段升序 (1) 或降序 (-1) 排列',
    defaultBody: '{\n  "count": -1\n}',
    presets: [
      { name: '计数降序', body: '{\n  "count": -1\n}' },
      { name: '时间倒序', body: '{\n  "createdAt": -1\n}' },
    ],
  },
  {
    operator: '$limit',
    label: '限制条数',
    summary: '截断输出文档条数以保护内存与传输',
    defaultBody: '50',
    presets: [
      { name: 'Top 10', body: '10' },
      { name: 'Top 50', body: '50' },
      { name: 'Top 200', body: '200' },
    ],
  },
];

export function buildMongoStagePreviewPipeline(
  stages: Array<{ operator: string; enabled: boolean; bodyJson: string }>,
  upToIndex: number,
  previewLimit = 10,
): { ok: boolean; pipelineJson: string; stageCount: number; error?: string } {
  const limit = Math.max(1, Math.min(100, Math.floor(previewLimit || 10)));
  const compiled: Array<Record<string, unknown>> = [];
  const end = Math.min(stages.length - 1, Math.max(0, upToIndex));

  for (let i = 0; i <= end; i += 1) {
    const st = stages[i];
    if (!st.enabled) continue;
    try {
      const parsed = JSON.parse(st.bodyJson);
      compiled.push({ [st.operator]: parsed });
    } catch (err) {
      return {
        ok: false,
        pipelineJson: '[]',
        stageCount: compiled.length,
        error: `第 ${i + 1} 阶段 (${st.operator}) JSON 无效：${err instanceof Error ? err.message : String(err)}`,
      };
    }
  }

  const lastOp = compiled.length > 0 ? Object.keys(compiled[compiled.length - 1])[0] : '';
  if (lastOp !== '$limit') {
    compiled.push({ $limit: limit });
  } else {
    const existingLimit = Number(compiled[compiled.length - 1].$limit);
    if (!Number.isFinite(existingLimit) || existingLimit > limit) {
      compiled[compiled.length - 1] = { $limit: limit };
    }
  }

  return {
    ok: true,
    pipelineJson: JSON.stringify(compiled, null, 2),
    stageCount: compiled.length,
  };
}

export interface MongoSchemaTypeSlice {
  bsonType: string;
  count: number;
  pct: number;
}

export interface MongoSchemaFieldProfile {
  path: string;
  depth: number;
  presentCount: number;
  missingCount: number;
  presencePct: number;
  isPolymorphic: boolean;
  types: MongoSchemaTypeSlice[];
  sampleValues: string[];
}

export interface MongoCollectionSchemaAnalysis {
  sampledDocs: number;
  totalFields: number;
  polymorphicFieldCount: number;
  fields: MongoSchemaFieldProfile[];
}

const OBJECT_ID_HEX_RE = /^[0-9a-f]{24}$/i;

function detectMongoBsonType(val: unknown): string {
  if (val === null || val === undefined) return 'Null';
  if (Array.isArray(val)) return 'Array';
  if (typeof val === 'boolean') return 'Boolean';
  if (typeof val === 'number') return Number.isInteger(val) ? 'Int32' : 'Double';
  if (typeof val === 'string') {
    if (OBJECT_ID_HEX_RE.test(val)) return 'ObjectId';
    if (ISO_DATETIME_RE.test(val)) return 'ISODate';
    return 'String';
  }
  if (typeof val === 'object') {
    const rec = val as Record<string, unknown>;
    if ('$oid' in rec) return 'ObjectId';
    if ('$date' in rec) return 'ISODate';
    if ('$numberDecimal' in rec) return 'Decimal128';
    if ('$numberLong' in rec) return 'Int64';
    return 'Object';
  }
  return typeof val;
}

export function analyzeMongoCollectionSchema(
  documents: Array<Record<string, unknown>>,
  maxDepth = 4,
): MongoCollectionSchemaAnalysis {
  const sampledDocs = documents.length;
  if (sampledDocs === 0) {
    return { sampledDocs: 0, totalFields: 0, polymorphicFieldCount: 0, fields: [] };
  }

  interface FieldAcc {
    depth: number;
    docIndexes: Set<number>;
    typeCounts: Map<string, number>;
    totalObservations: number;
    samples: string[];
    sampleSet: Set<string>;
  }

  const accMap = new Map<string, FieldAcc>();

  const recordVal = (path: string, depth: number, docIdx: number, val: unknown) => {
    let acc = accMap.get(path);
    if (!acc) {
      acc = {
        depth,
        docIndexes: new Set<number>(),
        typeCounts: new Map<string, number>(),
        totalObservations: 0,
        samples: [],
        sampleSet: new Set<string>(),
      };
      accMap.set(path, acc);
    }
    acc.docIndexes.add(docIdx);
    const bType = detectMongoBsonType(val);
    acc.typeCounts.set(bType, (acc.typeCounts.get(bType) ?? 0) + 1);
    acc.totalObservations += 1;

    if (acc.samples.length < 4 && bType !== 'Object' && bType !== 'Array') {
      const sampleStr =
        val === null || val === undefined
          ? 'null'
          : typeof val === 'object'
            ? JSON.stringify(val)
            : String(val);
      const clipped = sampleStr.length > 48 ? `${sampleStr.slice(0, 45)}...` : sampleStr;
      if (!acc.sampleSet.has(clipped)) {
        acc.sampleSet.add(clipped);
        acc.samples.push(clipped);
      }
    }

    if (depth >= maxDepth) return;

    if (bType === 'Object' && val && typeof val === 'object') {
      for (const [k, child] of Object.entries(val as Record<string, unknown>)) {
        recordVal(`${path}.${k}`, depth + 1, docIdx, child);
      }
    } else if (Array.isArray(val) && val.length > 0) {
      const itemPath = `${path}[]`;
      for (const item of val.slice(0, 12)) {
        recordVal(itemPath, depth + 1, docIdx, item);
      }
    }
  };

  for (let dIdx = 0; dIdx < sampledDocs; dIdx += 1) {
    const doc = documents[dIdx];
    if (!doc || typeof doc !== 'object') continue;
    for (const [k, v] of Object.entries(doc)) {
      recordVal(k, 0, dIdx, v);
    }
  }

  const fields: MongoSchemaFieldProfile[] = Array.from(accMap.entries())
    .map(([path, acc]) => {
      const presentCount = acc.docIndexes.size;
      const missingCount = Math.max(0, sampledDocs - presentCount);
      const presencePct = roundTo((presentCount / sampledDocs) * 100, 1);
      const types: MongoSchemaTypeSlice[] = Array.from(acc.typeCounts.entries())
        .sort((a, b) => b[1] - a[1])
        .map(([bsonType, count]) => ({
          bsonType,
          count,
          pct: acc.totalObservations > 0 ? roundTo((count / acc.totalObservations) * 100, 1) : 0,
        }));
      const nonNullTypes = types.filter((t) => t.bsonType !== 'Null');
      const isPolymorphic = nonNullTypes.length > 1;
      return {
        path,
        depth: acc.depth,
        presentCount,
        missingCount,
        presencePct,
        isPolymorphic,
        types,
        sampleValues: acc.samples,
      };
    })
    .sort((a, b) => {
      if (a.path === '_id') return -1;
      if (b.path === '_id') return 1;
      return a.path.localeCompare(b.path);
    });

  return {
    sampledDocs,
    totalFields: fields.length,
    polymorphicFieldCount: fields.filter((f) => f.isPolymorphic).length,
    fields,
  };
}

// ==================== 5. Redis Cluster Hash Slot (CRC16-XMODEM % 16384) ====================

export function computeRedisHashSlot(key: string): number {
  let target = key;
  const open = key.indexOf('{');
  if (open >= 0) {
    const close = key.indexOf('}', open + 1);
    if (close > open + 1) {
      target = key.slice(open + 1, close);
    }
  }
  const bytes = new TextEncoder().encode(target);
  let crc = 0;
  for (let i = 0; i < bytes.length; i += 1) {
    crc ^= bytes[i] << 8;
    for (let bit = 0; bit < 8; bit += 1) {
      if ((crc & 0x8000) !== 0) {
        crc = ((crc << 1) ^ 0x1021) & 0xffff;
      } else {
        crc = (crc << 1) & 0xffff;
      }
    }
  }
  return crc & 16383;
}

export function parseSlotRangeString(slotsText: string): Array<{ start: number; end: number }> {
  const ranges: Array<{ start: number; end: number }> = [];
  for (const raw of (slotsText || '').split(/[\s,]+/)) {
    const tok = raw.trim();
    if (!tok || tok.startsWith('[')) continue;
    const dash = tok.indexOf('-');
    if (dash > 0) {
      const start = Number(tok.slice(0, dash));
      const end = Number(tok.slice(dash + 1));
      if (Number.isInteger(start) && Number.isInteger(end) && start >= 0 && end >= start) {
        ranges.push({ start, end: Math.min(16383, end) });
      }
    } else {
      const single = Number(tok);
      if (Number.isInteger(single) && single >= 0 && single <= 16383) {
        ranges.push({ start: single, end: single });
      }
    }
  }
  return ranges;
}
