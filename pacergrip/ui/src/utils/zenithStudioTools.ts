import type {
  ConnectionProfile,
  SurgicalJsonPathUpdateRequestDto,
  SurgicalJsonPathUpdateResultDto,
} from '../api/ipc';
import type { ErdColumnModel, ErdForeignKeyModel, ErdTableModel } from './erdForwardDdl';

function quoteIdentifier(name: string, engineKey = 'mysql'): string {
  const low = engineKey.toLowerCase();
  if (low.includes('pg') || low.includes('postgres') || low.includes('oracle') || low.includes('sqlite')) {
    return `"${name.replace(/"/g, '""')}"`;
  }
  if (low.includes('mssql') || low.includes('sqlserver')) {
    return `[${name.replace(/\]/g, ']]')}]`;
  }
  return `\`${name.replace(/`/g, '``')}\``;
}

function formatSqlLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'NULL';
  if (typeof val === 'boolean') return val ? 'TRUE' : 'FALSE';
  const s = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return `'${s.replace(/'/g, "''")}'`;
}

export interface ZenithStorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

function defaultStorage(): ZenithStorageLike | null {
  if (typeof localStorage === 'undefined') return null;
  return localStorage;
}

// ============================================================================
// 1. Transpose Grid Matrix & Multi-Record Diff Highlighter + Reverse Cell Edit
// ============================================================================

export interface TransposedRecordColumn {
  recordIndex: number;
  origIdx: number;
  label: string;
}

export interface TransposedMatrixCell {
  origIdx: number;
  recordIndex: number;
  value: unknown;
  displayText: string;
  isNull: boolean;
  differsFromBaseline: boolean;
}

export interface TransposedFieldRow {
  column: string;
  isPrimaryKey: boolean;
  hasDiff: boolean;
  distinctCount: number;
  cells: TransposedMatrixCell[];
}

export interface TransposedMatrixResult {
  records: TransposedRecordColumn[];
  fields: TransposedFieldRow[];
  totalFieldCount: number;
  diffFieldCount: number;
}

export interface TransposeStudioGridOptions {
  onlyDiffFields?: boolean;
  fieldFilter?: string;
  maxRecords?: number;
  primaryKeys?: string[];
  origIndices?: number[];
}

function canonicalCellValueKey(val: unknown): string {
  if (val === null || val === undefined) return '\u0000NULL';
  if (typeof val === 'object') {
    try {
      return `J:${JSON.stringify(val)}`;
    } catch {
      return `S:${String(val)}`;
    }
  }
  return `${typeof val}:${String(val)}`;
}

export function formatMatrixDisplayValue(val: unknown): string {
  if (val === null || val === undefined) return '<NULL>';
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val);
    } catch {
      return String(val);
    }
  }
  return String(val);
}

export function transposeStudioGrid(
  columns: string[],
  rows: Record<string, unknown>[],
  options: TransposeStudioGridOptions = {},
): TransposedMatrixResult {
  const maxRecords = Math.max(1, options.maxRecords ?? 24);
  const slicedRows = rows.slice(0, maxRecords);
  const pkSet = new Set((options.primaryKeys ?? []).map((p) => p.toLowerCase()));
  const filterLower = (options.fieldFilter ?? '').trim().toLowerCase();

  const records: TransposedRecordColumn[] = slicedRows.map((row, i) => {
    const origIdx = options.origIndices?.[i] ?? i;
    let pkLabel = '';
    if (options.primaryKeys && options.primaryKeys.length > 0) {
      const parts = options.primaryKeys
        .map((pk) => row[pk])
        .filter((v) => v !== null && v !== undefined && String(v).trim() !== '')
        .map((v) => String(v));
      if (parts.length > 0) {
        pkLabel = ` (${parts.join(', ')})`;
      }
    }
    return {
      recordIndex: i,
      origIdx,
      label: `#${origIdx + 1}${pkLabel}`,
    };
  });

  const allFields: TransposedFieldRow[] = [];
  let diffFieldCount = 0;

  for (const col of columns) {
    const distinctKeys = new Set<string>();
    const baselineKey = slicedRows.length > 0 ? canonicalCellValueKey(slicedRows[0][col]) : '\u0000NULL';

    const cells: TransposedMatrixCell[] = slicedRows.map((row, i) => {
      const val = Object.prototype.hasOwnProperty.call(row, col) ? row[col] : null;
      const key = canonicalCellValueKey(val);
      distinctKeys.add(key);
      return {
        origIdx: records[i].origIdx,
        recordIndex: i,
        value: val,
        displayText: formatMatrixDisplayValue(val),
        isNull: val === null || val === undefined,
        differsFromBaseline: i > 0 && key !== baselineKey,
      };
    });

    const hasDiff = slicedRows.length > 1 && distinctKeys.size > 1;
    if (hasDiff) diffFieldCount += 1;

    if (filterLower && !col.toLowerCase().includes(filterLower)) {
      continue;
    }
    if (options.onlyDiffFields && !hasDiff) {
      continue;
    }

    allFields.push({
      column: col,
      isPrimaryKey: pkSet.has(col.toLowerCase()),
      hasDiff,
      distinctCount: distinctKeys.size,
      cells,
    });
  }

  return {
    records,
    fields: allFields,
    totalFieldCount: columns.length,
    diffFieldCount,
  };
}

export interface ReverseTransposedEditPayload {
  origIdx: number;
  column: string;
  newValue: unknown;
  isNull: boolean;
}

export function mapTransposedCellToOriginal(
  origIdx: number,
  column: string,
  rawDraftText: string,
  setNull: boolean,
  originalSample: unknown,
): ReverseTransposedEditPayload {
  if (setNull) {
    return { origIdx, column, newValue: null, isNull: true };
  }
  if (typeof originalSample === 'number') {
    const num = Number(rawDraftText.trim());
    if (rawDraftText.trim() !== '' && Number.isFinite(num)) {
      return { origIdx, column, newValue: num, isNull: false };
    }
  }
  if (typeof originalSample === 'boolean') {
    const low = rawDraftText.trim().toLowerCase();
    if (low === 'true' || low === '1') return { origIdx, column, newValue: true, isNull: false };
    if (low === 'false' || low === '0') return { origIdx, column, newValue: false, isNull: false };
  }
  return { origIdx, column, newValue: rawDraftText, isNull: false };
}

// ============================================================================
// 2. 12 Custom Data Extractors
// ============================================================================

export type StudioExtractorFormat =
  | 'confluence_wiki'
  | 'jira_table'
  | 'latex'
  | 'asciidoc'
  | 'html_table'
  | 'xml'
  | 'yaml'
  | 'go_struct'
  | 'python_dataclass'
  | 'ts_interface'
  | 'java_record'
  | 'urlencoded';

export interface StudioExtractorMeta {
  format: StudioExtractorFormat;
  label: string;
  category: 'markup' | 'structured' | 'code';
  fileExt: string;
  mimeType: string;
}

export const STUDIO_DATA_EXTRACTORS: ReadonlyArray<StudioExtractorMeta> = [
  { format: 'confluence_wiki', label: 'Confluence Wiki 表格', category: 'markup', fileExt: 'wiki', mimeType: 'text/plain;charset=utf-8' },
  { format: 'jira_table', label: 'Jira 表格标记', category: 'markup', fileExt: 'jira', mimeType: 'text/plain;charset=utf-8' },
  { format: 'latex', label: 'LaTeX Tabular 表格', category: 'markup', fileExt: 'tex', mimeType: 'application/x-tex;charset=utf-8' },
  { format: 'asciidoc', label: 'AsciiDoc 表格', category: 'markup', fileExt: 'adoc', mimeType: 'text/plain;charset=utf-8' },
  { format: 'html_table', label: 'HTML Table 表格', category: 'markup', fileExt: 'html', mimeType: 'text/html;charset=utf-8' },
  { format: 'xml', label: 'XML 结构化数据集', category: 'structured', fileExt: 'xml', mimeType: 'application/xml;charset=utf-8' },
  { format: 'yaml', label: 'YAML 列表数据', category: 'structured', fileExt: 'yaml', mimeType: 'application/x-yaml;charset=utf-8' },
  { format: 'urlencoded', label: 'URL-Encoded 表单串', category: 'structured', fileExt: 'txt', mimeType: 'text/plain;charset=utf-8' },
  { format: 'go_struct', label: 'Go Struct 模型定义', category: 'code', fileExt: 'go', mimeType: 'text/plain;charset=utf-8' },
  { format: 'python_dataclass', label: 'Python Dataclass 定义', category: 'code', fileExt: 'py', mimeType: 'text/plain;charset=utf-8' },
  { format: 'ts_interface', label: 'TypeScript Interface 定义', category: 'code', fileExt: 'ts', mimeType: 'text/plain;charset=utf-8' },
  { format: 'java_record', label: 'Java Record 模型定义', category: 'code', fileExt: 'java', mimeType: 'text/plain;charset=utf-8' },
];

export interface ExtractStudioDataOptions {
  tableName?: string;
  typeName?: string;
  nullToken?: string;
}

function toPascalCase(raw: string, fallback = 'ResultRow'): string {
  const cleaned = raw.replace(/[^a-zA-Z0-9]+/g, ' ').trim();
  if (!cleaned) return fallback;
  const parts = cleaned.split(/\s+/);
  const out = parts.map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join('');
  return /^[0-9]/.test(out) ? `T${out}` : out || fallback;
}

function toCamelCase(raw: string, fallback = 'field'): string {
  const p = toPascalCase(raw, fallback);
  return p.charAt(0).toLowerCase() + p.slice(1);
}

function toSnakeCase(raw: string, fallback = 'field'): string {
  const s = raw
    .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
    .replace(/[^a-zA-Z0-9_]+/g, '_')
    .replace(/^_+|_+$/g, '')
    .toLowerCase();
  if (!s) return fallback;
  return /^[0-9]/.test(s) ? `f_${s}` : s;
}

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function escapeXml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

function escapeLatex(s: string): string {
  return s
    .replace(/\\/g, '\\textbackslash{}')
    .replace(/([&%$#_{}])/g, '\\$1')
    .replace(/~/g, '\\textasciitilde{}')
    .replace(/\^/g, '\\textasciicircum{}');
}

function sanitizeXmlTag(name: string): string {
  const cleaned = name.replace(/[^a-zA-Z0-9_.-]/g, '_');
  if (!cleaned || /^[0-9.-]/.test(cleaned)) return `col_${cleaned || 'item'}`;
  return cleaned;
}

function stringifyCell(val: unknown, nullToken: string): string {
  if (val === null || val === undefined) return nullToken;
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val);
    } catch {
      return String(val);
    }
  }
  return String(val);
}

interface ColumnTypeInference {
  kind: 'int' | 'float' | 'bool' | 'string' | 'object';
  nullable: boolean;
}

function inferColumnType(col: string, rows: Record<string, unknown>[]): ColumnTypeInference {
  let hasNull = false;
  let sawInt = false;
  let sawFloat = false;
  let sawBool = false;
  let sawString = false;
  let sawObject = false;

  for (const row of rows) {
    const val = row[col];
    if (val === null || val === undefined) {
      hasNull = true;
      continue;
    }
    if (typeof val === 'boolean') {
      sawBool = true;
    } else if (typeof val === 'number') {
      if (Number.isInteger(val)) sawInt = true;
      else sawFloat = true;
    } else if (typeof val === 'object') {
      sawObject = true;
    } else {
      sawString = true;
    }
  }

  if (sawString) return { kind: 'string', nullable: hasNull };
  if (sawObject) return { kind: 'object', nullable: hasNull };
  if (sawFloat && !sawBool) return { kind: 'float', nullable: hasNull };
  if (sawInt && !sawBool) return { kind: 'int', nullable: hasNull };
  if (sawBool && !sawInt && !sawFloat) return { kind: 'bool', nullable: hasNull };
  return { kind: 'string', nullable: hasNull || rows.length === 0 };
}

function formatYamlScalar(val: unknown): string {
  if (val === null || val === undefined) return 'null';
  if (typeof val === 'number' || typeof val === 'boolean') return String(val);
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val);
    } catch {
      return JSON.stringify(String(val));
    }
  }
  const s = String(val);
  if (
    s === '' ||
    /^(?:true|false|null|yes|no|on|off|~)$/i.test(s) ||
    /^-?\d+(?:\.\d+)?$/.test(s) ||
    /[:#[\]{},&*!?|>'\"%@`\\\n\r]/.test(s) ||
    /^\s|\s$/.test(s)
  ) {
    return JSON.stringify(s);
  }
  return s;
}

export function extractStudioData(
  format: StudioExtractorFormat,
  columns: string[],
  rows: Record<string, unknown>[],
  options: ExtractStudioDataOptions = {},
): string {
  const nullToken = options.nullToken ?? '';
  const tableName = (options.tableName ?? 'query_result').trim() || 'query_result';
  const typeName = options.typeName ? toPascalCase(options.typeName) : toPascalCase(tableName, 'QueryResultRow');

  switch (format) {
    case 'confluence_wiki': {
      const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
      const header = `|| ${columns.map(esc).join(' || ')} ||`;
      const body = rows.map(
        (r) => `| ${columns.map((c) => esc(stringifyCell(r[c], nullToken || ' '))).join(' | ')} |`,
      );
      return [header, ...body].join('\n');
    }
    case 'jira_table': {
      const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
      const header = `||${columns.map(esc).join('||')}||`;
      const body = rows.map(
        (r) => `|${columns.map((c) => esc(stringifyCell(r[c], nullToken || ' '))).join('|')}|`,
      );
      return [header, ...body].join('\n');
    }
    case 'latex': {
      const colSpec = `|${columns.map(() => 'l').join('|')}|`;
      const header = `${columns.map((c) => `\\textbf{${escapeLatex(c)}}`).join(' & ')} \\\\ \\hline`;
      const body = rows.map(
        (r) =>
          `${columns.map((c) => escapeLatex(stringifyCell(r[c], nullToken || 'NULL'))).join(' & ')} \\\\ \\hline`,
      );
      return [
        `\\begin{tabular}{${colSpec}}`,
        '\\hline',
        header,
        ...body,
        '\\end{tabular}',
      ].join('\n');
    }
    case 'asciidoc': {
      const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
      const header = columns.map((c) => `| ${esc(c)}`).join(' ');
      const body = rows.map(
        (r) => columns.map((c) => `| ${esc(stringifyCell(r[c], nullToken))}`).join(' '),
      );
      return ['[options="header"]', '|===', header, '', ...body, '|==='].join('\n');
    }
    case 'html_table': {
      const ths = columns.map((c) => `      <th>${escapeHtml(c)}</th>`).join('\n');
      const trs = rows
        .map((r) => {
          const tds = columns
            .map((c) => `      <td>${escapeHtml(stringifyCell(r[c], nullToken))}</td>`)
            .join('\n');
          return `    <tr>\n${tds}\n    </tr>`;
        })
        .join('\n');
      return [
        `<table data-table="${escapeHtml(tableName)}">`,
        '  <thead>',
        '    <tr>',
        ths,
        '    </tr>',
        '  </thead>',
        '  <tbody>',
        trs,
        '  </tbody>',
        '</table>',
      ].join('\n');
    }
    case 'xml': {
      const rowLines = rows.map((r) => {
        const fields = columns.map((c) => {
          const tag = sanitizeXmlTag(c);
          const v = r[c];
          if (v === null || v === undefined) {
            return `    <${tag} nil="true" />`;
          }
          return `    <${tag}>${escapeXml(stringifyCell(v, ''))}</${tag}>`;
        });
        return `  <row>\n${fields.join('\n')}\n  </row>`;
      });
      return [
        '<?xml version="1.0" encoding="UTF-8"?>',
        `<rows table="${escapeXml(tableName)}">`,
        ...rowLines,
        '</rows>',
      ].join('\n');
    }
    case 'yaml': {
      if (rows.length === 0) return '[]';
      return rows
        .map((r) => {
          const lines = columns.map((c, idx) => {
            const prefix = idx === 0 ? '- ' : '  ';
            return `${prefix}${c}: ${formatYamlScalar(r[c])}`;
          });
          return lines.join('\n');
        })
        .join('\n');
    }
    case 'go_struct': {
      const fields = columns.map((c) => {
        const inf = inferColumnType(c, rows);
        const baseType =
          inf.kind === 'int'
            ? 'int64'
            : inf.kind === 'float'
              ? 'float64'
              : inf.kind === 'bool'
                ? 'bool'
                : inf.kind === 'object'
                  ? 'map[string]any'
                  : 'string';
        const goType = inf.nullable && inf.kind !== 'object' ? `*${baseType}` : baseType;
        return `\t${toPascalCase(c, 'Field')} ${goType} \`json:"${c}" db:"${c}"\``;
      });
      return [`type ${typeName} struct {`, ...fields, '}'].join('\n');
    }
    case 'python_dataclass': {
      const needsOptional = columns.some((c) => inferColumnType(c, rows).nullable);
      const needsAny = columns.some((c) => inferColumnType(c, rows).kind === 'object');
      const typingImports: string[] = [];
      if (needsOptional) typingImports.push('Optional');
      if (needsAny) typingImports.push('Any');
      const headerLines = ['from dataclasses import dataclass'];
      if (typingImports.length > 0) {
        headerLines.push(`from typing import ${typingImports.join(', ')}`);
      }
      const nonNullableLines: string[] = [];
      const nullableLines: string[] = [];
      for (const c of columns) {
        const inf = inferColumnType(c, rows);
        const pyType =
          inf.kind === 'int'
            ? 'int'
            : inf.kind === 'float'
              ? 'float'
              : inf.kind === 'bool'
                ? 'bool'
                : inf.kind === 'object'
                  ? 'dict[str, Any]'
                  : 'str';
        const fname = toSnakeCase(c, 'field');
        if (inf.nullable) {
          nullableLines.push(`    ${fname}: Optional[${pyType}] = None`);
        } else {
          nonNullableLines.push(`    ${fname}: ${pyType}`);
        }
      }
      return [
        ...headerLines,
        '',
        '@dataclass',
        `class ${typeName}:`,
        ...(nonNullableLines.length + nullableLines.length > 0
          ? [...nonNullableLines, ...nullableLines]
          : ['    pass']),
      ].join('\n');
    }
    case 'ts_interface': {
      const fields = columns.map((c) => {
        const inf = inferColumnType(c, rows);
        const tsType =
          inf.kind === 'int' || inf.kind === 'float'
            ? 'number'
            : inf.kind === 'bool'
              ? 'boolean'
              : inf.kind === 'object'
                ? 'Record<string, unknown>'
                : 'string';
        const safeKey = /^[a-zA-Z_$][a-zA-Z0-9_$]*$/.test(c) ? c : JSON.stringify(c);
        return `  ${safeKey}: ${inf.nullable ? `${tsType} | null` : tsType};`;
      });
      return [`export interface ${typeName} {`, ...fields, '}'].join('\n');
    }
    case 'java_record': {
      const fields = columns.map((c) => {
        const inf = inferColumnType(c, rows);
        const jType =
          inf.kind === 'int'
            ? 'Long'
            : inf.kind === 'float'
              ? 'Double'
              : inf.kind === 'bool'
                ? 'Boolean'
                : inf.kind === 'object'
                  ? 'java.util.Map<String, Object>'
                  : 'String';
        return `    ${jType} ${toCamelCase(c, 'field')}`;
      });
      return [`public record ${typeName}(`, fields.join(',\n'), ') {}'].join('\n');
    }
    case 'urlencoded': {
      return rows
        .map((r) =>
          columns
            .map((c) => {
              const raw = r[c];
              const str = raw === null || raw === undefined ? '' : stringifyCell(raw, '');
              return `${encodeURIComponent(c)}=${encodeURIComponent(str)}`;
            })
            .join('&'),
        )
        .join('\n');
    }
  }
}

// ============================================================================
// 3. JSON Tree Flattener/Mutator & Surgical JSON_SET / jsonb_set Builder
// ============================================================================

export type JsonNodeValueType = 'object' | 'array' | 'string' | 'number' | 'boolean' | 'null';

export interface JsonTreeNode {
  id: string;
  key: string;
  jsonPath: string;
  pgPath: string;
  pathSegments: Array<string | number>;
  depth: number;
  valueType: JsonNodeValueType;
  value: unknown;
  preview: string;
  childCount: number;
  isExpandable: boolean;
  parentPath: string | null;
}

export function classifyJsonValueType(val: unknown): JsonNodeValueType {
  if (val === null || val === undefined) return 'null';
  if (Array.isArray(val)) return 'array';
  if (typeof val === 'object') return 'object';
  if (typeof val === 'number') return 'number';
  if (typeof val === 'boolean') return 'boolean';
  return 'string';
}

export function formatJsonPathSegment(parentPath: string, seg: string | number): string {
  if (typeof seg === 'number') {
    return `${parentPath}[${seg}]`;
  }
  if (/^[a-zA-Z_$][a-zA-Z0-9_$]*$/.test(seg)) {
    return `${parentPath}.${seg}`;
  }
  return `${parentPath}[${JSON.stringify(seg)}]`;
}

export function formatPgJsonPath(segments: Array<string | number>): string {
  if (segments.length === 0) return '{}';
  const parts = segments.map((s) => {
    const raw = String(s);
    if (/^[a-zA-Z0-9_-]+$/.test(raw)) return raw;
    return `"${raw.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`;
  });
  return `{${parts.join(',')}}`;
}

export function parseJsonPathSegments(jsonPath: string): Array<string | number> {
  const trimmed = jsonPath.trim();
  if (!trimmed || trimmed === '$') return [];
  const rest = trimmed.startsWith('$') ? trimmed.slice(1) : trimmed;
  const segments: Array<string | number> = [];
  let i = 0;
  while (i < rest.length) {
    const ch = rest[i];
    if (ch === '.') {
      i += 1;
      let ident = '';
      while (i < rest.length && rest[i] !== '.' && rest[i] !== '[') {
        ident += rest[i];
        i += 1;
      }
      if (ident) segments.push(ident);
    } else if (ch === '[') {
      i += 1;
      if (rest[i] === '"' || rest[i] === "'") {
        const quote = rest[i];
        i += 1;
        let str = '';
        while (i < rest.length && rest[i] !== quote) {
          if (rest[i] === '\\' && i + 1 < rest.length) {
            str += rest[i + 1];
            i += 2;
          } else {
            str += rest[i];
            i += 1;
          }
        }
        if (rest[i] === quote) i += 1;
        if (rest[i] === ']') i += 1;
        segments.push(str);
      } else {
        let numBuf = '';
        while (i < rest.length && rest[i] !== ']') {
          numBuf += rest[i];
          i += 1;
        }
        if (rest[i] === ']') i += 1;
        const asInt = Number.parseInt(numBuf.trim(), 10);
        segments.push(Number.isFinite(asInt) ? asInt : numBuf.trim());
      }
    } else {
      let ident = '';
      while (i < rest.length && rest[i] !== '.' && rest[i] !== '[') {
        ident += rest[i];
        i += 1;
      }
      if (ident) segments.push(ident);
    }
  }
  return segments;
}

export function flattenJsonToTreeNodes(
  root: unknown,
  options: { maxDepth?: number; expandedPaths?: Set<string> | null; search?: string } = {},
): JsonTreeNode[] {
  const maxDepth = options.maxDepth ?? 16;
  const expanded = options.expandedPaths ?? null;
  const searchLower = (options.search ?? '').trim().toLowerCase();
  const out: JsonTreeNode[] = [];

  function walk(
    val: unknown,
    key: string,
    jsonPath: string,
    segments: Array<string | number>,
    depth: number,
    parentPath: string | null,
  ) {
    const valueType = classifyJsonValueType(val);
    let childCount = 0;
    let preview = '';
    if (valueType === 'array') {
      const arr = val as unknown[];
      childCount = arr.length;
      preview = `[ ${arr.length} items ]`;
    } else if (valueType === 'object') {
      const obj = val as Record<string, unknown>;
      const keys = Object.keys(obj);
      childCount = keys.length;
      preview = `{ ${keys.length} keys }`;
    } else if (valueType === 'string') {
      preview = JSON.stringify(val);
    } else {
      preview = String(val);
    }

    const isExpandable = (valueType === 'object' || valueType === 'array') && childCount > 0;
    out.push({
      id: jsonPath,
      key,
      jsonPath,
      pgPath: formatPgJsonPath(segments),
      pathSegments: segments,
      depth,
      valueType,
      value: val,
      preview,
      childCount,
      isExpandable,
      parentPath,
    });

    if (!isExpandable || depth >= maxDepth) return;
    if (expanded && !expanded.has(jsonPath) && !searchLower) return;

    if (valueType === 'array') {
      const arr = val as unknown[];
      for (let idx = 0; idx < arr.length; idx += 1) {
        const nextSegs = [...segments, idx];
        walk(arr[idx], `[${idx}]`, formatJsonPathSegment(jsonPath, idx), nextSegs, depth + 1, jsonPath);
      }
    } else if (valueType === 'object') {
      const obj = val as Record<string, unknown>;
      for (const k of Object.keys(obj)) {
        const nextSegs = [...segments, k];
        walk(obj[k], k, formatJsonPathSegment(jsonPath, k), nextSegs, depth + 1, jsonPath);
      }
    }
  }

  walk(root, '$', '$', [], 0, null);

  if (!searchLower) return out;
  return out.filter(
    (n) =>
      n.key.toLowerCase().includes(searchLower) ||
      n.jsonPath.toLowerCase().includes(searchLower) ||
      n.preview.toLowerCase().includes(searchLower),
  );
}

function deepCloneJsonSafe<T>(val: T): T {
  if (val === null || val === undefined || typeof val !== 'object') return val;
  return JSON.parse(JSON.stringify(val)) as T;
}

export function mutateJsonAtPath(
  root: unknown,
  jsonPath: string,
  operation: 'set' | 'remove',
  newValue?: unknown,
): unknown {
  const segs = parseJsonPathSegments(jsonPath);
  if (segs.length === 0) {
    return operation === 'remove' ? null : newValue;
  }
  const cloned = deepCloneJsonSafe(root);
  let cursor: unknown = cloned;
  for (let i = 0; i < segs.length - 1; i += 1) {
    const seg = segs[i];
    if (cursor === null || typeof cursor !== 'object') return cloned;
    cursor = (cursor as Record<string | number, unknown>)[seg];
  }
  const last = segs[segs.length - 1];
  if (cursor === null || typeof cursor !== 'object') return cloned;
  if (Array.isArray(cursor) && typeof last === 'number') {
    if (operation === 'remove') {
      if (last >= 0 && last < cursor.length) cursor.splice(last, 1);
    } else {
      cursor[last] = newValue;
    }
  } else {
    const obj = cursor as Record<string, unknown>;
    const key = String(last);
    if (operation === 'remove') {
      delete obj[key];
    } else {
      obj[key] = newValue;
    }
  }
  return cloned;
}

export function buildSurgicalJsonUpdateFallback(
  req: SurgicalJsonPathUpdateRequestDto,
): SurgicalJsonPathUpdateResultDto {
  const dialectLow = (req.dialect || 'mysql').toLowerCase();
  const segments = parseJsonPathSegments(req.jsonPath);
  const normalizedPath =
    segments.length === 0
      ? '$'
      : segments.reduce<string>((acc, seg) => formatJsonPathSegment(acc, seg), '$');
  const pgPath = formatPgJsonPath(segments);
  const engineKey = dialectLow.includes('pg') || dialectLow.includes('postgres')
    ? 'postgres'
    : dialectLow.includes('sqlite')
      ? 'sqlite'
      : dialectLow.includes('mssql') || dialectLow.includes('sqlserver')
        ? 'mssql'
        : dialectLow.includes('oracle')
          ? 'oracle'
          : 'mysql';

  const qTable = req.database
    ? `${quoteIdentifier(req.database, engineKey)}.${quoteIdentifier(req.tableName, engineKey)}`
    : quoteIdentifier(req.tableName, engineKey);
  const qCol = quoteIdentifier(req.jsonColumn, engineKey);
  const valJson = req.newValueJson ?? 'null';
  const escLiteral = (s: string) => `'${s.replace(/'/g, "''")}'`;

  let setExpr = '';
  if (engineKey === 'postgres') {
    if (req.operation === 'remove') {
      setExpr = `${qCol} = (${qCol}::jsonb #- ${escLiteral(pgPath)})`;
    } else {
      setExpr = `${qCol} = jsonb_set(COALESCE(${qCol}::jsonb, '{}'::jsonb), ${escLiteral(pgPath)}, ${escLiteral(valJson)}::jsonb, true)`;
    }
  } else if (engineKey === 'sqlite') {
    if (req.operation === 'remove') {
      setExpr = `${qCol} = json_remove(${qCol}, ${escLiteral(normalizedPath)})`;
    } else {
      setExpr = `${qCol} = json_set(COALESCE(${qCol}, '{}'), ${escLiteral(normalizedPath)}, json(${escLiteral(valJson)}))`;
    }
  } else if (engineKey === 'mssql') {
    if (req.operation === 'remove') {
      setExpr = `${qCol} = JSON_MODIFY(${qCol}, ${escLiteral(normalizedPath)}, NULL)`;
    } else {
      const needsQueryWrap = valJson.trim().startsWith('{') || valJson.trim().startsWith('[');
      const rhs = needsQueryWrap ? `JSON_QUERY(${escLiteral(valJson)})` : escLiteral(valJson);
      setExpr = `${qCol} = JSON_MODIFY(${qCol}, ${escLiteral(normalizedPath)}, ${rhs})`;
    }
  } else if (engineKey === 'oracle') {
    if (req.operation === 'remove') {
      setExpr = `${qCol} = JSON_TRANSFORM(${qCol}, REMOVE ${escLiteral(normalizedPath)})`;
    } else {
      setExpr = `${qCol} = JSON_TRANSFORM(${qCol}, SET ${escLiteral(normalizedPath)} = ${escLiteral(valJson)} FORMAT JSON)`;
    }
  } else {
    // MySQL / TiDB / MariaDB
    if (req.operation === 'remove') {
      setExpr = `${qCol} = JSON_REMOVE(${qCol}, ${escLiteral(normalizedPath)})`;
    } else {
      setExpr = `${qCol} = JSON_SET(COALESCE(${qCol}, JSON_OBJECT()), ${escLiteral(normalizedPath)}, CAST(${escLiteral(valJson)} AS JSON))`;
    }
  }

  const whereParts: string[] = [];
  const warnings: string[] = [];
  if (req.pkColumns.length === 0) {
    warnings.push('未指定主键列，请手动补充 WHERE 条件避免误改全表');
  } else {
    req.pkColumns.forEach((pk, idx) => {
      const pkVal = req.pkValues[idx];
      const qPk = quoteIdentifier(pk, engineKey);
      if (pkVal === null || pkVal === undefined) {
        whereParts.push(`${qPk} IS NULL`);
      } else {
        whereParts.push(`${qPk} = ${formatSqlLiteral(pkVal)}`);
      }
    });
  }

  let optimisticWhereApplied = false;
  if (req.expectedOldValueJson !== undefined && req.expectedOldValueJson !== null && req.expectedOldValueJson !== '') {
    optimisticWhereApplied = true;
    if (engineKey === 'postgres') {
      whereParts.push(`(${qCol}::jsonb #> ${escLiteral(pgPath)}) = ${escLiteral(req.expectedOldValueJson)}::jsonb`);
    } else if (engineKey === 'sqlite') {
      whereParts.push(`json_extract(${qCol}, ${escLiteral(normalizedPath)}) = json(${escLiteral(req.expectedOldValueJson)})`);
    } else if (engineKey === 'mssql') {
      whereParts.push(`JSON_VALUE(${qCol}, ${escLiteral(normalizedPath)}) = ${escLiteral(req.expectedOldValueJson)}`);
    } else {
      whereParts.push(`JSON_EXTRACT(${qCol}, ${escLiteral(normalizedPath)}) = CAST(${escLiteral(req.expectedOldValueJson)} AS JSON)`);
    }
  }

  const whereClause = whereParts.length > 0 ? `\nWHERE ${whereParts.join('\n  AND ')}` : '';
  const sql = `UPDATE ${qTable}\nSET ${setExpr}${whereClause};`;

  return {
    dialect: engineKey,
    normalizedPath,
    sql,
    optimisticWhereApplied,
    warnings,
    summary: `${engineKey.toUpperCase()} 局部 JSON ${req.operation === 'remove' ? '移除' : '更新'} (${normalizedPath})`,
  };
}

// ============================================================================
// 4. Conditional Heatmap Color Scale, Data Bar % & Inline SVG Sparklines
// ============================================================================

export type HeatmapPalette = 'blue' | 'emerald' | 'diverging';

export interface NumericColumnDistribution {
  min: number;
  max: number;
  avg: number;
  values: number[];
  sparklinePoints: string;
  sparklineAreaPath: string;
  trend: 'up' | 'down' | 'flat';
}

export interface HeatmapCellStyle {
  background: string;
  ratio: number;
}

export interface CellDataBarPercent {
  percent: number;
  isNegative: boolean;
  zeroOffsetPercent: number;
}

export interface InlineSparklineResult {
  polylinePoints: string;
  areaPath: string;
  min: number;
  max: number;
  lastPoint: { x: number; y: number } | null;
  trend: 'up' | 'down' | 'flat';
}

function toFiniteNumber(val: unknown): number | null {
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  if (typeof val === 'string') {
    const t = val.trim();
    if (!t || t.length > 32) return null;
    const n = Number(t);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

export function buildInlineSvgSparkline(
  values: number[],
  width = 76,
  height = 20,
): InlineSparklineResult {
  const finite = values.filter((v) => Number.isFinite(v));
  if (finite.length === 0) {
    return {
      polylinePoints: '',
      areaPath: '',
      min: 0,
      max: 0,
      lastPoint: null,
      trend: 'flat',
    };
  }
  const min = Math.min(...finite);
  const max = Math.max(...finite);
  const span = max - min;
  const padX = 2;
  const padY = 2;
  const usableW = Math.max(1, width - padX * 2);
  const usableH = Math.max(1, height - padY * 2);

  const pts = finite.map((v, idx) => {
    const x =
      finite.length === 1
        ? padX + usableW / 2
        : padX + (idx / (finite.length - 1)) * usableW;
    const norm = span === 0 ? 0.5 : (v - min) / span;
    const y = padY + (1 - norm) * usableH;
    return { x: Number(x.toFixed(1)), y: Number(y.toFixed(1)) };
  });

  const polylinePoints = pts.map((p) => `${p.x},${p.y}`).join(' ');
  const first = pts[0];
  const last = pts[pts.length - 1];
  const baseY = Number((height - padY).toFixed(1));
  const areaPath =
    pts.length > 1
      ? `M ${first.x} ${baseY} ${pts.map((p) => `L ${p.x} ${p.y}`).join(' ')} L ${last.x} ${baseY} Z`
      : '';

  const delta = finite[finite.length - 1] - finite[0];
  const trend: 'up' | 'down' | 'flat' =
    Math.abs(delta) <= Math.max(1e-9, Math.abs(span) * 0.02)
      ? 'flat'
      : delta > 0
        ? 'up'
        : 'down';

  return {
    polylinePoints,
    areaPath,
    min,
    max,
    lastPoint: last,
    trend,
  };
}

export function computeNumericColumnDistribution(
  columns: string[],
  rows: Record<string, unknown>[],
  maxSamples = 48,
): Record<string, NumericColumnDistribution> {
  const result: Record<string, NumericColumnDistribution> = {};
  if (rows.length === 0) return result;
  const step = Math.max(1, Math.floor(rows.length / maxSamples));

  for (const col of columns) {
    let min = Number.POSITIVE_INFINITY;
    let max = Number.NEGATIVE_INFINITY;
    let sum = 0;
    let count = 0;
    const sampled: number[] = [];

    for (let i = 0; i < rows.length; i += 1) {
      const num = toFiniteNumber(rows[i][col]);
      if (num === null) continue;
      if (num < min) min = num;
      if (num > max) max = num;
      sum += num;
      count += 1;
      if (i % step === 0 && sampled.length < maxSamples) {
        sampled.push(num);
      }
    }

    if (count >= 2 && Number.isFinite(min) && Number.isFinite(max)) {
      const spark = buildInlineSvgSparkline(sampled);
      result[col] = {
        min,
        max,
        avg: sum / count,
        values: sampled,
        sparklinePoints: spark.polylinePoints,
        sparklineAreaPath: spark.areaPath,
        trend: spark.trend,
      };
    }
  }
  return result;
}

export function computeHeatmapCellStyle(
  value: unknown,
  stats: { min: number; max: number } | undefined,
  palette: HeatmapPalette = 'blue',
): HeatmapCellStyle | null {
  if (!stats) return null;
  const num = toFiniteNumber(value);
  if (num === null) return null;
  const span = stats.max - stats.min;
  const ratio = span <= 0 ? 0.5 : Math.min(1, Math.max(0, (num - stats.min) / span));

  if (palette === 'diverging') {
    if (ratio < 0.5) {
      const alpha = Number((0.08 + (0.5 - ratio) * 0.56).toFixed(3));
      return { background: `rgba(53, 116, 240, ${alpha})`, ratio };
    }
    const alpha = Number((0.08 + (ratio - 0.5) * 0.56).toFixed(3));
    return { background: `rgba(229, 72, 77, ${alpha})`, ratio };
  }

  const alpha = Number((0.06 + ratio * 0.34).toFixed(3));
  if (palette === 'emerald') {
    return { background: `rgba(46, 160, 67, ${alpha})`, ratio };
  }
  return { background: `rgba(53, 116, 240, ${alpha})`, ratio };
}

export function computeCellDataBarPercent(
  value: unknown,
  stats: { min: number; max: number } | undefined,
): CellDataBarPercent | null {
  if (!stats) return null;
  const num = toFiniteNumber(value);
  if (num === null) return null;

  const hasNeg = stats.min < 0;
  const hasPos = stats.max > 0;
  if (hasNeg && hasPos) {
    const absMax = Math.max(Math.abs(stats.min), Math.abs(stats.max), 1e-9);
    const pct = Math.min(50, Math.max(2, Math.round((Math.abs(num) / absMax) * 50)));
    return {
      percent: pct,
      isNegative: num < 0,
      zeroOffsetPercent: 50,
    };
  }
  const span = Math.max(stats.max - stats.min, 1e-9);
  const pct =
    stats.max === stats.min
      ? 100
      : Math.min(100, Math.max(2, Math.round(((num - stats.min) / span) * 100)));
  return {
    percent: pct,
    isNegative: num < 0,
    zeroOffsetPercent: 0,
  };
}

// ============================================================================
// 5. Multi-Level Connection Folder Tree Builder & Environment Color Ribbons
// ============================================================================

const FOLDER_ASSIGNMENTS_KEY = 'pacer.zenith.connectionFolders.v1';
const COLOR_RIBBONS_KEY = 'pacer.zenith.connectionRibbons.v1';

export const ENV_RIBBON_COLORS: Record<string, string> = {
  PROD: '#e5484d',
  PRODUCTION: '#e5484d',
  UAT: '#e0a82e',
  PRE: '#e0a82e',
  SIT: '#d97706',
  TEST: '#3574f0',
  DEV: '#2ea043',
};

export function resolveEnvRibbonColor(
  env: string | null | undefined,
  customColor?: string | null,
): string {
  if (customColor && customColor.trim()) return customColor.trim();
  const key = (env ?? 'DEV').toUpperCase();
  return ENV_RIBBON_COLORS[key] ?? '#3574f0';
}

export function normalizeFolderPath(raw: string | null | undefined): string {
  if (!raw) return '';
  return raw
    .replace(/\\/g, '/')
    .split('/')
    .map((s) => s.trim())
    .filter(Boolean)
    .join('/');
}

export function loadConnectionFolderMap(storage?: ZenithStorageLike | null): Record<string, string> {
  const st = storage ?? defaultStorage();
  if (!st) return {};
  try {
    const raw = st.getItem(FOLDER_ASSIGNMENTS_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    const clean: Record<string, string> = {};
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'string') {
        const norm = normalizeFolderPath(v);
        if (norm) clean[k] = norm;
      }
    }
    return clean;
  } catch {
    return {};
  }
}

export function saveConnectionFolderAssignment(
  profileId: string,
  folderPath: string,
  storage?: ZenithStorageLike | null,
): Record<string, string> {
  const map = loadConnectionFolderMap(storage);
  const norm = normalizeFolderPath(folderPath);
  if (norm) map[profileId] = norm;
  else delete map[profileId];
  const st = storage ?? defaultStorage();
  if (st) {
    try {
      st.setItem(FOLDER_ASSIGNMENTS_KEY, JSON.stringify(map));
    } catch {
      // ignore quota error
    }
  }
  return map;
}

export function loadConnectionColorRibbonMap(storage?: ZenithStorageLike | null): Record<string, string> {
  const st = storage ?? defaultStorage();
  if (!st) return {};
  try {
    const raw = st.getItem(COLOR_RIBBONS_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    const clean: Record<string, string> = {};
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'string' && v.trim()) clean[k] = v.trim();
    }
    return clean;
  } catch {
    return {};
  }
}

export function saveConnectionColorRibbon(
  profileId: string,
  colorHex: string,
  storage?: ZenithStorageLike | null,
): Record<string, string> {
  const map = loadConnectionColorRibbonMap(storage);
  if (colorHex.trim()) map[profileId] = colorHex.trim();
  else delete map[profileId];
  const st = storage ?? defaultStorage();
  if (st) {
    try {
      st.setItem(COLOR_RIBBONS_KEY, JSON.stringify(map));
    } catch {
      // ignore quota error
    }
  }
  return map;
}

export function extractProfileFolderPath(
  profile: ConnectionProfile,
  folderOverrides?: Record<string, string>,
): string {
  const override = folderOverrides?.[profile.id];
  if (override !== undefined) return normalizeFolderPath(override);
  const folderTag = (profile.tags ?? []).find((t) => t.toLowerCase().startsWith('folder:'));
  if (folderTag) return normalizeFolderPath(folderTag.slice(7));
  if (profile.resourceGroups && profile.resourceGroups.length > 0) {
    return normalizeFolderPath(profile.resourceGroups[0]);
  }
  return '';
}

export interface ConnectionFolderNode {
  path: string;
  name: string;
  depth: number;
  children: ConnectionFolderNode[];
  profiles: ConnectionProfile[];
  totalCount: number;
  envRibbonColor: string;
}

export interface ConnectionFolderTreeResult {
  folders: ConnectionFolderNode[];
  rootProfiles: ConnectionProfile[];
  allFolderPaths: string[];
  ribbonByProfileId: Record<string, string>;
}

export function groupProfilesByFolderPath(
  profiles: ConnectionProfile[],
  folderOverrides?: Record<string, string>,
  colorOverrides?: Record<string, string>,
): ConnectionFolderTreeResult {
  const rootMap = new Map<string, ConnectionFolderNode>();
  const allPaths = new Set<string>();
  const rootProfiles: ConnectionProfile[] = [];
  const ribbonByProfileId: Record<string, string> = {};

  function getOrCreateFolder(segments: string[]): ConnectionFolderNode {
    let parentChildrenMap = rootMap;
    let current: ConnectionFolderNode | null = null;
    let builtPath = '';

    for (let i = 0; i < segments.length; i += 1) {
      const seg = segments[i];
      builtPath = builtPath ? `${builtPath}/${seg}` : seg;
      allPaths.add(builtPath);
      let node = parentChildrenMap.get(seg);
      if (!node) {
        node = {
          path: builtPath,
          name: seg,
          depth: i,
          children: [],
          profiles: [],
          totalCount: 0,
          envRibbonColor: '#3574f0',
        };
        parentChildrenMap.set(seg, node);
        if (current) current.children.push(node);
      }
      current = node;
      const nextMap = new Map<string, ConnectionFolderNode>();
      for (const child of node.children) nextMap.set(child.name, child);
      parentChildrenMap = nextMap;
    }
    return current!;
  }

  for (const prof of profiles) {
    ribbonByProfileId[prof.id] = resolveEnvRibbonColor(
      prof.env,
      colorOverrides?.[prof.id] ?? prof.color,
    );
    const folderPath = extractProfileFolderPath(prof, folderOverrides);
    if (!folderPath) {
      rootProfiles.push(prof);
      continue;
    }
    const segs = folderPath.split('/');
    const target = getOrCreateFolder(segs);
    target.profiles.push(prof);
  }

  const envPriority = (env: string) =>
    env === 'PROD' ? 4 : env === 'UAT' || env === 'PRE' ? 3 : env === 'TEST' || env === 'SIT' ? 2 : 1;

  function finalize(node: ConnectionFolderNode): { count: number; maxEnv: string; color: string } {
    node.children.sort((a, b) => a.name.localeCompare(b.name, 'zh-CN'));
    let count = node.profiles.length;
    let bestPriority = 0;
    let bestEnv = 'DEV';
    let bestColor = '#3574f0';

    for (const p of node.profiles) {
      const pr = envPriority(p.env);
      if (pr > bestPriority) {
        bestPriority = pr;
        bestEnv = p.env;
        bestColor = ribbonByProfileId[p.id];
      }
    }
    for (const child of node.children) {
      const sub = finalize(child);
      count += sub.count;
      const pr = envPriority(sub.maxEnv);
      if (pr > bestPriority) {
        bestPriority = pr;
        bestEnv = sub.maxEnv;
        bestColor = sub.color;
      }
    }
    node.totalCount = count;
    node.envRibbonColor = bestColor;
    return { count, maxEnv: bestEnv, color: bestColor };
  }

  const folders = Array.from(rootMap.values()).sort((a, b) => a.name.localeCompare(b.name, 'zh-CN'));
  for (const f of folders) finalize(f);

  return {
    folders,
    rootProfiles,
    allFolderPaths: Array.from(allPaths).sort((a, b) => a.localeCompare(b, 'zh-CN')),
    ribbonByProfileId,
  };
}

// ============================================================================
// 6. Uncommitted Transaction Idle Auto-Rollback & PROD Safe-Mode Checker
// ============================================================================

const TX_IDLE_ROLLBACK_KEY = 'pacer.zenith.txAutoRollbackSec.v1';

export function loadTxAutoRollbackSeconds(storage?: ZenithStorageLike | null): number {
  const st = storage ?? defaultStorage();
  if (!st) return 300;
  const raw = st.getItem(TX_IDLE_ROLLBACK_KEY);
  if (raw === null) return 300;
  const n = Number(raw);
  return Number.isFinite(n) && n >= 0 ? Math.floor(n) : 300;
}

export function saveTxAutoRollbackSeconds(sec: number, storage?: ZenithStorageLike | null): number {
  const clamped = Number.isFinite(sec) && sec >= 0 ? Math.floor(sec) : 300;
  const st = storage ?? defaultStorage();
  if (st) {
    try {
      st.setItem(TX_IDLE_ROLLBACK_KEY, String(clamped));
    } catch {
      // ignore
    }
  }
  return clamped;
}

export function formatDurationMmSs(totalSec: number): string {
  const safe = Math.max(0, Math.floor(totalSec));
  const hrs = Math.floor(safe / 3600);
  const mins = Math.floor((safe % 3600) / 60);
  const secs = safe % 60;
  const mm = String(mins).padStart(2, '0');
  const ss = String(secs).padStart(2, '0');
  return hrs > 0 ? `${hrs}:${mm}:${ss}` : `${mm}:${ss}`;
}

export interface TxGuardCountdownResult {
  activeSeconds: number;
  idleSeconds: number;
  remainingAutoRollbackSec: number | null;
  severity: 'normal' | 'warn' | 'critical';
  shouldAutoRollback: boolean;
  formattedActive: string;
  formattedRemaining: string | null;
}

export function computeTxGuardCountdown(input: {
  inTransaction: boolean;
  startedAtMs: number;
  lastActivityMs: number;
  nowMs: number;
  autoRollbackIdleSec: number;
}): TxGuardCountdownResult {
  if (!input.inTransaction) {
    return {
      activeSeconds: 0,
      idleSeconds: 0,
      remainingAutoRollbackSec: null,
      severity: 'normal',
      shouldAutoRollback: false,
      formattedActive: '00:00',
      formattedRemaining: null,
    };
  }
  const activeSeconds = Math.max(0, Math.floor((input.nowMs - input.startedAtMs) / 1000));
  const idleSeconds = Math.max(0, Math.floor((input.nowMs - input.lastActivityMs) / 1000));
  const enabled = input.autoRollbackIdleSec > 0;
  const remaining = enabled ? Math.max(0, input.autoRollbackIdleSec - idleSeconds) : null;
  const shouldAutoRollback = enabled && idleSeconds >= input.autoRollbackIdleSec;

  let severity: 'normal' | 'warn' | 'critical' = 'normal';
  if ((remaining !== null && remaining <= 30) || activeSeconds >= 180) {
    severity = 'critical';
  } else if ((remaining !== null && remaining <= 90) || activeSeconds >= 60) {
    severity = 'warn';
  }

  return {
    activeSeconds,
    idleSeconds,
    remainingAutoRollbackSec: remaining,
    severity,
    shouldAutoRollback,
    formattedActive: formatDurationMmSs(activeSeconds),
    formattedRemaining: remaining !== null ? formatDurationMmSs(remaining) : null,
  };
}

export interface ProdSafeModeCheckResult {
  required: boolean;
  expectedToken: string;
  matched: boolean;
  reason: string;
}

export function evaluateProdSafeModeCommit(input: {
  env?: string | null;
  database?: string | null;
  typedConfirmation: string;
  expectedToken?: string;
}): ProdSafeModeCheckResult {
  const envUp = (input.env ?? '').trim().toUpperCase();
  const isProd = envUp === 'PROD' || envUp === 'PRODUCTION';
  const expectedToken =
    (input.expectedToken ?? '').trim() ||
    (input.database && input.database.trim() ? input.database.trim() : 'COMMIT PROD');

  if (!isProd) {
    return {
      required: false,
      expectedToken,
      matched: true,
      reason: '非生产环境允许直接提交事务',
    };
  }

  const matched = input.typedConfirmation.trim() === expectedToken;
  return {
    required: true,
    expectedToken,
    matched,
    reason: matched
      ? `生产库 Safe-Mode 校验通过（${expectedToken}）`
      : `当前为 PROD 生产环境，请输入确认口令「${expectedToken}」后再提交事务`,
  };
}

// ============================================================================
// 7. Model-First ER .pacer-model.json Snapshots & Two-Way ALTER Diff
// ============================================================================

export interface PacerErModelSnapshot {
  schemaVersion: '1.0';
  id: string;
  versionTag: string;
  createdAt: string;
  dbName: string;
  dialect: string;
  notes: string;
  tables: ErdTableModel[];
  foreignKeys: ErdForeignKeyModel[];
  positions?: Record<string, { x: number; y: number }>;
}

const ER_SNAPSHOTS_PREFIX = 'pacer.zenith.erSnapshots.v1:';

export function serializeErModelSnapshot(input: {
  versionTag: string;
  dbName: string;
  dialect: string;
  notes?: string;
  tables: ErdTableModel[];
  foreignKeys: ErdForeignKeyModel[];
  positions?: Record<string, { x: number; y: number }>;
}): PacerErModelSnapshot {
  return {
    schemaVersion: '1.0',
    id: `erm-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    versionTag: input.versionTag.trim() || `v${new Date().toISOString().slice(0, 16).replace(/[:T]/g, '-')}`,
    createdAt: new Date().toISOString(),
    dbName: input.dbName,
    dialect: input.dialect,
    notes: (input.notes ?? '').trim(),
    tables: deepCloneJsonSafe(input.tables),
    foreignKeys: deepCloneJsonSafe(input.foreignKeys),
    positions: input.positions ? deepCloneJsonSafe(input.positions) : undefined,
  };
}

export function parseErModelSnapshot(jsonText: string): PacerErModelSnapshot | null {
  try {
    const parsed = JSON.parse(jsonText) as Partial<PacerErModelSnapshot>;
    if (!parsed || !Array.isArray(parsed.tables)) return null;
    return {
      schemaVersion: '1.0',
      id: parsed.id || `erm-${Date.now().toString(36)}`,
      versionTag: parsed.versionTag || 'imported-snapshot',
      createdAt: parsed.createdAt || new Date().toISOString(),
      dbName: parsed.dbName || 'default',
      dialect: parsed.dialect || 'mysql',
      notes: parsed.notes || '',
      tables: parsed.tables,
      foreignKeys: Array.isArray(parsed.foreignKeys) ? parsed.foreignKeys : [],
      positions: parsed.positions,
    };
  } catch {
    return null;
  }
}

export function loadErModelSnapshots(
  scopeKey: string,
  storage?: ZenithStorageLike | null,
): PacerErModelSnapshot[] {
  const st = storage ?? defaultStorage();
  if (!st) return [];
  try {
    const raw = st.getItem(`${ER_SNAPSHOTS_PREFIX}${scopeKey}`);
    if (!raw) return [];
    const arr = JSON.parse(raw);
    return Array.isArray(arr) ? (arr as PacerErModelSnapshot[]) : [];
  } catch {
    return [];
  }
}

export function saveErModelSnapshot(
  scopeKey: string,
  snapshot: PacerErModelSnapshot,
  storage?: ZenithStorageLike | null,
): PacerErModelSnapshot[] {
  const existing = loadErModelSnapshots(scopeKey, storage).filter((s) => s.id !== snapshot.id);
  const next = [snapshot, ...existing].slice(0, 30);
  const st = storage ?? defaultStorage();
  if (st) {
    try {
      st.setItem(`${ER_SNAPSHOTS_PREFIX}${scopeKey}`, JSON.stringify(next));
    } catch {
      // ignore
    }
  }
  return next;
}

export function deleteErModelSnapshot(
  scopeKey: string,
  snapshotId: string,
  storage?: ZenithStorageLike | null,
): PacerErModelSnapshot[] {
  const next = loadErModelSnapshots(scopeKey, storage).filter((s) => s.id !== snapshotId);
  const st = storage ?? defaultStorage();
  if (st) {
    try {
      st.setItem(`${ER_SNAPSHOTS_PREFIX}${scopeKey}`, JSON.stringify(next));
    } catch {
      // ignore
    }
  }
  return next;
}

export interface ErSchemaDiffItem {
  kind: 'create_table' | 'drop_table' | 'add_column' | 'drop_column' | 'modify_column';
  tableName: string;
  columnName?: string;
  detail: string;
  destructive: boolean;
  sql: string;
}

export interface ErSchemaDiffResult {
  direction: 'model_to_live' | 'live_to_model';
  items: ErSchemaDiffItem[];
  statements: string[];
  fullSql: string;
  destructiveCount: number;
  summary: string;
}

function formatColDef(col: ErdColumnModel, dialect: string): string {
  const qCol = quoteIdentifier(col.name, dialect);
  const parts = [qCol, col.dataType || 'VARCHAR(255)'];
  parts.push(col.nullable ? 'NULL' : 'NOT NULL');
  if (col.defaultValue !== undefined && col.defaultValue !== null && col.defaultValue !== '') {
    parts.push(`DEFAULT ${col.defaultValue}`);
  }
  return parts.join(' ');
}

function buildCreateTableSqlSimple(tbl: ErdTableModel, dialect: string): string {
  const qTbl = quoteIdentifier(tbl.tableName, dialect);
  const pks = tbl.columns.filter((c) => c.isPrimaryKey).map((c) => quoteIdentifier(c.name, dialect));
  const lines = tbl.columns.map((c) => `  ${formatColDef(c, dialect)}`);
  if (pks.length > 0) {
    lines.push(`  PRIMARY KEY (${pks.join(', ')})`);
  }
  return `CREATE TABLE ${qTbl} (\n${lines.join(',\n')}\n);`;
}

function buildModifyColumnSql(tableName: string, col: ErdColumnModel, dialect: string): string {
  const qTbl = quoteIdentifier(tableName, dialect);
  const qCol = quoteIdentifier(col.name, dialect);
  const low = dialect.toLowerCase();
  if (low.includes('pg') || low.includes('postgres')) {
    return `ALTER TABLE ${qTbl} ALTER COLUMN ${qCol} TYPE ${col.dataType}, ALTER COLUMN ${qCol} ${col.nullable ? 'DROP NOT NULL' : 'SET NOT NULL'};`;
  }
  if (low.includes('mssql') || low.includes('sqlserver')) {
    return `ALTER TABLE ${qTbl} ALTER COLUMN ${formatColDef(col, dialect)};`;
  }
  return `ALTER TABLE ${qTbl} MODIFY COLUMN ${formatColDef(col, dialect)};`;
}

export function diffErModelWithSchema(
  modelTables: ErdTableModel[],
  liveTables: ErdTableModel[],
  options: { direction: 'model_to_live' | 'live_to_model'; dialect: string },
): ErSchemaDiffResult {
  const desired = options.direction === 'model_to_live' ? modelTables : liveTables;
  const current = options.direction === 'model_to_live' ? liveTables : modelTables;
  const dialect = options.dialect || 'mysql';

  const desiredByName = new Map<string, ErdTableModel>();
  for (const t of desired) desiredByName.set(t.tableName.toLowerCase(), t);
  const currentByName = new Map<string, ErdTableModel>();
  for (const t of current) currentByName.set(t.tableName.toLowerCase(), t);

  const items: ErSchemaDiffItem[] = [];

  for (const [key, dTbl] of desiredByName.entries()) {
    const cTbl = currentByName.get(key);
    if (!cTbl) {
      items.push({
        kind: 'create_table',
        tableName: dTbl.tableName,
        detail: `新增数据表 ${dTbl.tableName}（${dTbl.columns.length} 列）`,
        destructive: false,
        sql: buildCreateTableSqlSimple(dTbl, dialect),
      });
      continue;
    }

    const dCols = new Map(dTbl.columns.map((c) => [c.name.toLowerCase(), c]));
    const cCols = new Map(cTbl.columns.map((c) => [c.name.toLowerCase(), c]));
    const qTbl = quoteIdentifier(dTbl.tableName, dialect);

    for (const [ck, dCol] of dCols.entries()) {
      const cCol = cCols.get(ck);
      if (!cCol) {
        items.push({
          kind: 'add_column',
          tableName: dTbl.tableName,
          columnName: dCol.name,
          detail: `新增列 ${dTbl.tableName}.${dCol.name} (${dCol.dataType})`,
          destructive: false,
          sql: `ALTER TABLE ${qTbl} ADD COLUMN ${formatColDef(dCol, dialect)};`,
        });
      } else if (
        cCol.dataType.trim().toLowerCase() !== dCol.dataType.trim().toLowerCase() ||
        Boolean(cCol.nullable) !== Boolean(dCol.nullable)
      ) {
        items.push({
          kind: 'modify_column',
          tableName: dTbl.tableName,
          columnName: dCol.name,
          detail: `变更列 ${dTbl.tableName}.${dCol.name}: ${cCol.dataType}${cCol.nullable ? '' : ' NOT NULL'} -> ${dCol.dataType}${dCol.nullable ? '' : ' NOT NULL'}`,
          destructive: false,
          sql: buildModifyColumnSql(dTbl.tableName, dCol, dialect),
        });
      }
    }

    for (const [ck, cCol] of cCols.entries()) {
      if (!dCols.has(ck)) {
        const qCol = quoteIdentifier(cCol.name, dialect);
        items.push({
          kind: 'drop_column',
          tableName: dTbl.tableName,
          columnName: cCol.name,
          detail: `移除多余列 ${dTbl.tableName}.${cCol.name}`,
          destructive: true,
          sql: `ALTER TABLE ${qTbl} DROP COLUMN ${qCol};`,
        });
      }
    }
  }

  for (const [key, cTbl] of currentByName.entries()) {
    if (!desiredByName.has(key)) {
      const qTbl = quoteIdentifier(cTbl.tableName, dialect);
      items.push({
        kind: 'drop_table',
        tableName: cTbl.tableName,
        detail: `目标中不存在表 ${cTbl.tableName}`,
        destructive: true,
        sql: `DROP TABLE ${qTbl};`,
      });
    }
  }

  const statements = items.map((i) => i.sql);
  const destructiveCount = items.filter((i) => i.destructive).length;
  const dirLabel = options.direction === 'model_to_live' ? '模型 → 实时库' : '实时库 → 模型';
  const summary =
    items.length === 0
      ? `${dirLabel}：结构完全一致，无差异`
      : `${dirLabel}：发现 ${items.length} 项结构差异（高危破坏性 ${destructiveCount} 项）`;

  return {
    direction: options.direction,
    items,
    statements,
    fullSql: statements.join('\n\n'),
    destructiveCount,
    summary,
  };
}
