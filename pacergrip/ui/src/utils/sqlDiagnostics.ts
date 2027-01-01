/**
 * Lightweight Real-Time SQL Syntax/Semantic Diagnostics & Refactoring Intention Engine.
 *
 * Pure TypeScript with zero relative imports so Node 24 (`node --test`) and Vite
 * both execute it natively without loaders or extra dependencies.
 */

export type SqlDiagnosticSeverity = 'error' | 'warning' | 'info';

export type SqlDiagnosticCode =
  | 'unclosed-quote'
  | 'unclosed-comment'
  | 'unclosed-paren'
  | 'unexpected-closing-paren'
  | 'missing-where-update'
  | 'missing-where-delete'
  | 'unknown-table'
  | 'unknown-column'
  | 'select-star'
  | 'group-by-incomplete'
  | 'null-comparison'
  | 'join-missing-on'
  | 'ambiguous-column'
  | 'implicit-type-conversion';

export interface SqlDiagnosticItem {
  id: string;
  code: SqlDiagnosticCode;
  severity: SqlDiagnosticSeverity;
  from: number;
  to: number;
  line: number;
  col: number;
  message: string;
  detail?: string;
  quickFixTitle?: string;
  suggestedReplacement?: string;
  quickFixEdits?: SqlTextEdit[];
}

export interface SqlDiagnosticColumnTypeMeta {
  name: string;
  dataType?: string;
}

export interface SqlDiagnosticOptions {
  engineKey?: string;
  schemaColumns?: Record<string, string[]>;
  columnTypes?: Record<string, Record<string, string>>;
  columnMetaMap?: Record<string, SqlDiagnosticColumnTypeMeta[]>;
  maxLength?: number;
}

export interface SqlTextEdit {
  from: number;
  to: number;
  insert: string;
}

export interface RenameSymbolOccurrence {
  from: number;
  to: number;
  role: 'definition' | 'reference';
}

export interface RenameSymbolContext {
  kind: 'alias' | 'cte';
  currentName: string;
  occurrences: RenameSymbolOccurrence[];
  statementFrom: number;
  statementTo: number;
}

export type SqlDialectKind = 'mysql' | 'postgresql' | 'oracle';

export interface SqlIntentionEventPayload {
  objectName: string;
  objectKind: 'table' | 'column' | 'view' | 'symbol';
  tableName?: string;
  columnName?: string;
}

export interface SqlIntentionAction {
  id: string;
  kind:
    | 'expand-star'
    | 'fix-group-by'
    | 'extract-cte'
    | 'rename-symbol'
    | 'convert-dialect'
    | 'add-where'
    | 'fix-typo-column'
    | 'fix-null-comparison'
    | 'qualify-ambiguous-column'
    | 'fix-implicit-type'
    | 'qualify-columns'
    | 'unqualify-columns'
    | 'comma-join-to-inner-join'
    | 'merge-inserts'
    | 'wrap-select-count'
    | 'format-embedded-json'
    | 'find-usages'
    | 'safe-rename-db';
  title: string;
  description: string;
  badge?: string;
  edits?: SqlTextEdit[];
  renameContext?: RenameSymbolContext;
  eventPayload?: SqlIntentionEventPayload;
  previewSql?: string;
}

export interface QualifyColumnsResult {
  sql: string;
  edits: SqlTextEdit[];
  count: number;
}

export interface CommaJoinConvertResult {
  sql: string;
  edits: SqlTextEdit[];
  joinedTables: number;
}

export interface MergeInsertsResult {
  sql: string;
  edits: SqlTextEdit[];
  mergedCount: number;
  tableName: string;
}

export interface WrapSelectCountResult {
  sql: string;
  edits: SqlTextEdit[];
}

export interface FormatEmbeddedJsonResult {
  sql: string;
  edits: SqlTextEdit[];
  formattedJson: string;
  mode: 'pretty' | 'compact';
}

export interface ExpandStarResult {
  from: number;
  to: number;
  insert: string;
  sql: string;
  expandedCount: number;
}

export interface CompleteGroupByResult {
  from: number;
  to: number;
  insert: string;
  sql: string;
  addedColumns: string[];
}

export interface ExtractCteResult {
  cteName: string;
  sql: string;
  edits: SqlTextEdit[];
}

export interface DialectConvertResult {
  sql: string;
  sourceDialect: SqlDialectKind;
  targetDialect: SqlDialectKind;
  changes: string[];
}

// ==================== Internal SQL Lexer ====================

type TokKind =
  | 'word'
  | 'quoted'
  | 'string'
  | 'number'
  | 'lparen'
  | 'rparen'
  | 'comma'
  | 'dot'
  | 'star'
  | 'semi'
  | 'op'
  | 'param'
  | 'other';

interface SqlToken {
  kind: TokKind;
  from: number;
  to: number;
  text: string;
  upper: string;
  unclosed?: boolean;
}

interface LexScanResult {
  tokens: SqlToken[];
  unclosedQuotes: Array<{ from: number; to: number; quote: string }>;
  unclosedComments: Array<{ from: number; to: number }>;
}

const DEFAULT_MAX_DIAGNOSTIC_LEN = 250_000;

function usesBackslashEscapes(engineKey?: string): boolean {
  if (!engineKey) return true;
  const e = engineKey.toLowerCase();
  if (
    e.includes('postgres') ||
    e.includes('kingbase') ||
    e.includes('gauss') ||
    e.includes('oracle') ||
    e.includes('dameng') ||
    e.includes('dm') ||
    e.includes('sqlite') ||
    e.includes('sqlserver') ||
    e.includes('mssql')
  ) {
    return false;
  }
  return true;
}

export function normalizeSqlDialect(engineKey?: string): SqlDialectKind {
  const e = (engineKey || 'mysql').toLowerCase();
  if (e.includes('postgres') || e.includes('pg') || e.includes('kingbase') || e.includes('gauss')) {
    return 'postgresql';
  }
  if (e.includes('oracle') || e.includes('dameng') || e === 'dm') {
    return 'oracle';
  }
  return 'mysql';
}

export function quoteSqlIdentifier(name: string, engineKey?: string): string {
  const e = (engineKey || 'mysql').toLowerCase();
  if (e.includes('sqlserver') || e.includes('mssql')) {
    return `[${name.replace(/\]/g, ']]')}]`;
  }
  if (
    e.includes('postgres') ||
    e.includes('pg') ||
    e.includes('kingbase') ||
    e.includes('gauss') ||
    e.includes('oracle') ||
    e.includes('dameng') ||
    e === 'dm' ||
    e.includes('sqlite')
  ) {
    return `"${name.replace(/"/g, '""')}"`;
  }
  return `\`${name.replace(/`/g, '``')}\``;
}

function unquoteIdent(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2) {
    if (s.startsWith('`') && s.endsWith('`')) return s.slice(1, -1).replace(/``/g, '`');
    if (s.startsWith('"') && s.endsWith('"')) return s.slice(1, -1).replace(/""/g, '"');
    if (s.startsWith('[') && s.endsWith(']')) return s.slice(1, -1).replace(/\]\]/g, ']');
  }
  return s;
}

function isIdentStart(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c === 36 || c >= 0x80;
}

function isIdentPart(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (
    (c >= 65 && c <= 90) ||
    (c >= 97 && c <= 122) ||
    (c >= 48 && c <= 57) ||
    c === 95 ||
    c === 36 ||
    c >= 0x80
  );
}

function isDigit(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return c >= 48 && c <= 57;
}

function isSpace(ch: string): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f' || ch === '\v';
}

function buildLineStarts(text: string): number[] {
  const starts = [0];
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '\n') starts.push(i + 1);
  }
  return starts;
}

function offsetToLineCol(lineStarts: number[], offset: number): { line: number; col: number } {
  let lo = 0;
  let hi = lineStarts.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lineStarts[mid] <= offset) lo = mid + 1;
    else hi = mid - 1;
  }
  const idx = Math.max(0, hi);
  return { line: idx + 1, col: Math.max(1, offset - lineStarts[idx] + 1) };
}

function scanSql(sql: string, engineKey?: string): LexScanResult {
  const backslashEscapes = usesBackslashEscapes(engineKey);
  const tokens: SqlToken[] = [];
  const unclosedQuotes: Array<{ from: number; to: number; quote: string }> = [];
  const unclosedComments: Array<{ from: number; to: number }> = [];
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    if (isSpace(ch)) {
      i += 1;
      continue;
    }
    const next = i + 1 < n ? sql[i + 1] : '';

    // Line comment `--`
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // MyBatis `#{param}`
    if (ch === '#' && next === '{') {
      const closeIdx = sql.indexOf('}', i + 2);
      if (closeIdx > i + 2) {
        const text = sql.slice(i, closeIdx + 1);
        tokens.push({ kind: 'param', from: i, to: closeIdx + 1, text, upper: text.toUpperCase() });
        i = closeIdx + 1;
        continue;
      }
    }

    // MySQL `#` line comment
    if (ch === '#' && next !== '>' && next !== '-' && next !== '{') {
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // Block comment `/* ... */`
    if (ch === '/' && next === '*') {
      const start = i;
      i += 2;
      let closed = false;
      while (i < n) {
        if (sql[i] === '*' && sql[i + 1] === '/') {
          i += 2;
          closed = true;
          break;
        }
        i += 1;
      }
      if (!closed) {
        unclosedComments.push({ from: start, to: n });
      }
      continue;
    }

    // Single-quoted string
    if (ch === "'") {
      const start = i;
      i += 1;
      let closed = false;
      while (i < n) {
        if (backslashEscapes && sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === "'") {
          if (sql[i + 1] === "'") {
            i += 2;
            continue;
          }
          i += 1;
          closed = true;
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'string', from: start, to: i, text, upper: text, unclosed: !closed });
      if (!closed) {
        const nl = sql.indexOf('\n', start);
        unclosedQuotes.push({ from: start, to: nl > start ? nl : n, quote: "'" });
      }
      continue;
    }

    // Double-quoted or backtick quoted identifier/string
    if (ch === '"' || ch === '`') {
      const q = ch;
      const start = i;
      i += 1;
      let closed = false;
      while (i < n) {
        if (q === '"' && backslashEscapes && sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === q) {
          if (sql[i + 1] === q) {
            i += 2;
            continue;
          }
          i += 1;
          closed = true;
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'quoted',
        from: start,
        to: i,
        text,
        upper: text.toUpperCase(),
        unclosed: !closed,
      });
      if (!closed) {
        const nl = sql.indexOf('\n', start);
        unclosedQuotes.push({ from: start, to: nl > start ? nl : n, quote: q });
      }
      continue;
    }

    // Dollar template `${...}` or PG dollar quote
    if (ch === '$') {
      if (next === '{') {
        const closeIdx = sql.indexOf('}', i + 2);
        if (closeIdx > i + 2) {
          const text = sql.slice(i, closeIdx + 1);
          tokens.push({ kind: 'param', from: i, to: closeIdx + 1, text, upper: text.toUpperCase() });
          i = closeIdx + 1;
          continue;
        }
      }
      const m = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i, Math.min(n, i + 64)));
      if (m) {
        const tag = m[0];
        const start = i;
        i += tag.length;
        const endIdx = sql.indexOf(tag, i);
        if (endIdx >= 0) {
          i = endIdx + tag.length;
          const text = sql.slice(start, i);
          tokens.push({ kind: 'string', from: start, to: i, text, upper: text });
        } else {
          i = n;
          const text = sql.slice(start, n);
          tokens.push({ kind: 'string', from: start, to: n, text, upper: text, unclosed: true });
          unclosedQuotes.push({ from: start, to: n, quote: tag });
        }
        continue;
      }
    }

    // Named colon param `:name`
    if (ch === ':') {
      if (next === ':') {
        tokens.push({ kind: 'op', from: i, to: i + 2, text: '::', upper: '::' });
        i += 2;
        continue;
      }
      if (next !== '=' && isIdentStart(next)) {
        const start = i;
        i += 2;
        while (i < n && isIdentPart(sql[i])) i += 1;
        const text = sql.slice(start, i);
        tokens.push({ kind: 'param', from: start, to: i, text, upper: text.toUpperCase() });
        continue;
      }
      tokens.push({ kind: 'op', from: i, to: i + 1, text: ':', upper: ':' });
      i += 1;
      continue;
    }

    if (ch === '?') {
      tokens.push({ kind: 'param', from: i, to: i + 1, text: '?', upper: '?' });
      i += 1;
      continue;
    }

    if (ch === '(') {
      tokens.push({ kind: 'lparen', from: i, to: i + 1, text: '(', upper: '(' });
      i += 1;
      continue;
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen', from: i, to: i + 1, text: ')', upper: ')' });
      i += 1;
      continue;
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma', from: i, to: i + 1, text: ',', upper: ',' });
      i += 1;
      continue;
    }
    if (ch === '.') {
      tokens.push({ kind: 'dot', from: i, to: i + 1, text: '.', upper: '.' });
      i += 1;
      continue;
    }
    if (ch === '*') {
      tokens.push({ kind: 'star', from: i, to: i + 1, text: '*', upper: '*' });
      i += 1;
      continue;
    }
    if (ch === ';') {
      tokens.push({ kind: 'semi', from: i, to: i + 1, text: ';', upper: ';' });
      i += 1;
      continue;
    }
    if (ch === '[') {
      const start = i;
      i += 1;
      let closed = false;
      while (i < n) {
        if (sql[i] === ']') {
          if (sql[i + 1] === ']') {
            i += 2;
            continue;
          }
          i += 1;
          closed = true;
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'quoted', from: start, to: i, text, upper: text.toUpperCase(), unclosed: !closed });
      continue;
    }

    if (isDigit(ch)) {
      const start = i;
      i += 1;
      while (i < n && (isDigit(sql[i]) || sql[i] === '.')) {
        if (sql[i] === '.' && !isDigit(sql[i + 1] ?? '')) break;
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'number', from: start, to: i, text, upper: text.toUpperCase() });
      continue;
    }

    if (isIdentStart(ch)) {
      const start = i;
      i += 1;
      while (i < n && isIdentPart(sql[i])) i += 1;
      const text = sql.slice(start, i);
      tokens.push({ kind: 'word', from: start, to: i, text, upper: text.toUpperCase() });
      continue;
    }

    tokens.push({ kind: 'op', from: i, to: i + 1, text: ch, upper: ch });
    i += 1;
  }

  return { tokens, unclosedQuotes, unclosedComments };
}

interface TokenStatement {
  tokens: SqlToken[];
  from: number;
  to: number;
}

function splitTokensIntoStatements(tokens: SqlToken[]): TokenStatement[] {
  const stmts: TokenStatement[] = [];
  let cur: SqlToken[] = [];
  let depth = 0;

  for (const tok of tokens) {
    if (tok.kind === 'lparen') depth += 1;
    else if (tok.kind === 'rparen' && depth > 0) depth -= 1;

    if (tok.kind === 'semi' && depth === 0) {
      if (cur.length > 0) {
        stmts.push({
          tokens: cur,
          from: cur[0].from,
          to: tok.to,
        });
        cur = [];
      }
      continue;
    }
    cur.push(tok);
  }
  if (cur.length > 0) {
    stmts.push({
      tokens: cur,
      from: cur[0].from,
      to: cur[cur.length - 1].to,
    });
  }
  return stmts;
}

function findActiveTokenStatement(
  stmts: TokenStatement[],
  cursorOffset: number,
): TokenStatement | null {
  if (stmts.length === 0) return null;
  for (const s of stmts) {
    if (cursorOffset >= s.from && cursorOffset <= s.to) return s;
  }
  let best: TokenStatement | null = null;
  for (const s of stmts) {
    if (s.from <= cursorOffset) best = s;
  }
  return best ?? stmts[0];
}

// ==================== Keywords & Schema Helpers ====================

const NON_ALIAS_KEYWORDS = new Set([
  'WHERE',
  'JOIN',
  'LEFT',
  'RIGHT',
  'INNER',
  'OUTER',
  'FULL',
  'CROSS',
  'NATURAL',
  'STRAIGHT_JOIN',
  'ON',
  'USING',
  'GROUP',
  'ORDER',
  'HAVING',
  'LIMIT',
  'OFFSET',
  'FETCH',
  'UNION',
  'INTERSECT',
  'EXCEPT',
  'SET',
  'VALUES',
  'INTO',
  'SELECT',
  'FROM',
  'FOR',
  'LOCK',
  'WINDOW',
  'RETURNING',
  'AND',
  'OR',
  'WHEN',
  'THEN',
  'ELSE',
  'END',
  'PREWHERE',
  'SETTINGS',
  'FORCE',
  'USE',
  'IGNORE',
  'PARTITION',
]);

const SYSTEM_PSEUDO_TABLES = new Set([
  'DUAL',
  'SQLITE_MASTER',
  'SQLITE_SCHEMA',
  'GENERATE_SERIES',
  'UNNEST',
  'JSON_TABLE',
  'JSON_EACH',
  'JSONB_EACH',
  'VALUES',
  'LATERAL',
]);

const SYSTEM_SCHEMAS = new Set([
  'INFORMATION_SCHEMA',
  'PG_CATALOG',
  'PERFORMANCE_SCHEMA',
  'MYSQL',
  'SYS',
  'DBA_TABLES',
  'ALL_TABLES',
  'USER_TABLES',
]);

const SQL_KEYWORDS_AND_LITERALS = new Set([
  'SELECT', 'DISTINCT', 'ALL', 'TOP', 'AS', 'FROM', 'WHERE', 'AND', 'OR', 'NOT', 'IN', 'IS',
  'NULL', 'TRUE', 'FALSE', 'LIKE', 'ILIKE', 'RLIKE', 'REGEXP', 'BETWEEN', 'EXISTS', 'CASE',
  'WHEN', 'THEN', 'ELSE', 'END', 'CAST', 'CONVERT', 'INTERVAL', 'DAY', 'DAYS', 'HOUR', 'HOURS',
  'MINUTE', 'MINUTES', 'SECOND', 'SECONDS', 'MONTH', 'MONTHS', 'YEAR', 'YEARS', 'WEEK', 'WEEKS',
  'JOIN', 'INNER', 'LEFT', 'RIGHT', 'FULL', 'OUTER', 'CROSS', 'NATURAL', 'ON', 'USING',
  'GROUP', 'BY', 'HAVING', 'ORDER', 'ASC', 'DESC', 'NULLS', 'FIRST', 'LAST', 'LIMIT', 'OFFSET',
  'FETCH', 'NEXT', 'ROW', 'ROWS', 'ONLY', 'UNION', 'INTERSECT', 'EXCEPT', 'WITH', 'RECURSIVE',
  'INSERT', 'INTO', 'VALUES', 'UPDATE', 'SET', 'DELETE', 'MERGE', 'REPLACE', 'TRUNCATE',
  'CREATE', 'ALTER', 'DROP', 'TABLE', 'VIEW', 'INDEX', 'DATABASE', 'SCHEMA', 'TRIGGER',
  'OVER', 'PARTITION', 'RANGE', 'UNBOUNDED', 'PRECEDING', 'FOLLOWING', 'CURRENT', 'FILTER',
  'CURRENT_DATE', 'CURRENT_TIME', 'CURRENT_TIMESTAMP', 'LOCALTIME', 'LOCALTIMESTAMP',
  'SYSDATE', 'SYSTIMESTAMP', 'ROWNUM', 'ROWID', 'LEVEL', 'USER', 'SESSION_USER', 'DUAL',
  'DEFAULT', 'PRIMARY', 'KEY', 'FOREIGN', 'REFERENCES', 'UNIQUE', 'CHECK', 'CONSTRAINT',
  'COLLATE', 'BINARY', 'UNSIGNED', 'SIGNED', 'CHAR', 'VARCHAR', 'VARCHAR2', 'NVARCHAR',
  'INT', 'INTEGER', 'BIGINT', 'SMALLINT', 'TINYINT', 'DECIMAL', 'NUMERIC', 'FLOAT', 'DOUBLE',
  'DATE', 'DATETIME', 'TIMESTAMP', 'TIME', 'BOOLEAN', 'BOOL', 'TEXT', 'CLOB', 'BLOB', 'JSON', 'JSONB',
  'FOR', 'SHARE', 'NOWAIT', 'SKIP', 'LOCKED', 'RETURNING', 'CONFLICT', 'DO', 'NOTHING',
  'DUPLICATE', 'IGNORE', 'LOW_PRIORITY', 'QUICK', 'DELAYED', 'HIGH_PRIORITY', 'STRAIGHT_JOIN',
  'SQL_CALC_FOUND_ROWS', 'ESCAPE', 'ANY', 'SOME', 'BOTH', 'LEADING', 'TRAILING', 'TRIM',
  'EXTRACT', 'EPOCH', 'AT', 'ZONE', 'UNKNOWN', 'SEPARATOR', 'WITHIN',
]);

const AGGREGATE_FUNCTIONS = new Set([
  'COUNT',
  'SUM',
  'AVG',
  'MIN',
  'MAX',
  'GROUP_CONCAT',
  'STRING_AGG',
  'ARRAY_AGG',
  'JSON_AGG',
  'JSONB_AGG',
  'JSON_ARRAYAGG',
  'JSON_OBJECTAGG',
  'LISTAGG',
  'STDDEV',
  'STDDEV_POP',
  'STDDEV_SAMP',
  'VARIANCE',
  'VAR_POP',
  'VAR_SAMP',
  'BIT_AND',
  'BIT_OR',
  'BIT_XOR',
  'BOOL_AND',
  'BOOL_OR',
  'ANY_VALUE',
  'MEDIAN',
]);

interface TableBinding {
  schemaName: string | null;
  tableName: string;
  tableFrom: number;
  tableTo: number;
  alias: string | null;
  aliasFrom: number | null;
  aliasTo: number | null;
  isSubquery: boolean;
  isCte: boolean;
  depth: number;
}

interface CteDefinition {
  name: string;
  from: number;
  to: number;
  bodyOpenIdx: number;
  bodyCloseIdx: number;
}

interface StatementContext {
  ctes: CteDefinition[];
  cteNamesLower: Set<string>;
  bindings: TableBinding[];
  selectAliasesLower: Set<string>;
}

function buildSchemaLookup(schemaColumns?: Record<string, string[]>) {
  const tableKeyByLower = new Map<string, string>();
  const colsByTableLower = new Map<string, Set<string>>();
  const orderedColsByTableLower = new Map<string, string[]>();

  if (!schemaColumns) {
    return { hasSchema: false, tableKeyByLower, colsByTableLower, orderedColsByTableLower };
  }

  const keys = Object.keys(schemaColumns);
  for (const tbl of keys) {
    const low = tbl.toLowerCase();
    if (!tableKeyByLower.has(low)) tableKeyByLower.set(low, tbl);
    const cols = schemaColumns[tbl] ?? [];
    colsByTableLower.set(low, new Set(cols.map((c) => c.toLowerCase())));
    orderedColsByTableLower.set(low, cols);

    // Also allow lookup by unqualified table name if schemaMap has `db.table`
    const dot = tbl.lastIndexOf('.');
    if (dot > 0) {
      const bareLow = tbl.slice(dot + 1).toLowerCase();
      if (!tableKeyByLower.has(bareLow)) {
        tableKeyByLower.set(bareLow, tbl);
        colsByTableLower.set(bareLow, new Set(cols.map((c) => c.toLowerCase())));
        orderedColsByTableLower.set(bareLow, cols);
      }
    }
  }

  return {
    hasSchema: keys.length > 0,
    tableKeyByLower,
    colsByTableLower,
    orderedColsByTableLower,
  };
}

function findMatchingRparen(tokens: SqlToken[], lparenIdx: number): number {
  let depth = 0;
  for (let i = lparenIdx; i < tokens.length; i += 1) {
    if (tokens[i].kind === 'lparen') depth += 1;
    else if (tokens[i].kind === 'rparen') {
      depth -= 1;
      if (depth === 0) return i;
    }
  }
  return -1;
}

function extractStatementContext(tokens: SqlToken[]): StatementContext {
  const ctes: CteDefinition[] = [];
  const cteNamesLower = new Set<string>();
  const bindings: TableBinding[] = [];
  const selectAliasesLower = new Set<string>();

  // 1. Parse leading WITH [RECURSIVE] cte1 [(cols)] AS (...), cte2 AS (...)
  if (tokens.length > 0 && tokens[0].kind === 'word' && tokens[0].upper === 'WITH') {
    let i = 1;
    if (tokens[i]?.kind === 'word' && tokens[i].upper === 'RECURSIVE') i += 1;
    while (i < tokens.length) {
      const nameTok = tokens[i];
      if (!nameTok || (nameTok.kind !== 'word' && nameTok.kind !== 'quoted')) break;
      const cteName = unquoteIdent(nameTok.text);
      let j = i + 1;
      // Optional CTE column list `(col1, col2)`
      if (tokens[j]?.kind === 'lparen') {
        const closeCols = findMatchingRparen(tokens, j);
        if (closeCols < 0) break;
        j = closeCols + 1;
      }
      if (tokens[j]?.kind !== 'word' || tokens[j].upper !== 'AS') break;
      j += 1;
      // Optional PG `MATERIALIZED` / `NOT MATERIALIZED`
      if (tokens[j]?.kind === 'word' && tokens[j].upper === 'NOT') j += 1;
      if (tokens[j]?.kind === 'word' && tokens[j].upper === 'MATERIALIZED') j += 1;
      if (tokens[j]?.kind !== 'lparen') break;
      const bodyClose = findMatchingRparen(tokens, j);
      if (bodyClose < 0) break;
      ctes.push({
        name: cteName,
        from: nameTok.from,
        to: nameTok.to,
        bodyOpenIdx: j,
        bodyCloseIdx: bodyClose,
      });
      cteNamesLower.add(cteName.toLowerCase());
      i = bodyClose + 1;
      if (tokens[i]?.kind === 'comma') {
        i += 1;
        continue;
      }
      break;
    }
  }

  // 2. Walk tokens tracking depth to collect FROM / JOIN / UPDATE / INTO table bindings
  let depth = 0;
  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i];
    if (tok.kind === 'lparen') {
      depth += 1;
      continue;
    }
    if (tok.kind === 'rparen') {
      if (depth > 0) depth -= 1;
      continue;
    }

    // Collect `AS alias` in SELECT list for unknown-column false-positive suppression
    if (tok.kind === 'word' && tok.upper === 'AS' && i + 1 < tokens.length) {
      const nextTok = tokens[i + 1];
      if (nextTok.kind === 'word' || nextTok.kind === 'quoted') {
        selectAliasesLower.add(unquoteIdent(nextTok.text).toLowerCase());
      }
    }

    if (tok.kind !== 'word') continue;
    const upper = tok.upper;

    const isTableIntro =
      upper === 'FROM' ||
      upper === 'JOIN' ||
      upper === 'UPDATE' ||
      upper === 'INTO';

    if (!isTableIntro) continue;

    // Skip `EXTRACT(DAY FROM col)` or `TRIM(... FROM col)` or `SUBSTRING(a FROM 1)`
    if (upper === 'FROM' && i >= 2) {
      let back = i - 1;
      let backDepth = 0;
      let insideFunc = false;
      while (back >= 0) {
        if (tokens[back].kind === 'rparen') backDepth += 1;
        else if (tokens[back].kind === 'lparen') {
          if (backDepth === 0) {
            const fnTok = tokens[back - 1];
            if (
              fnTok?.kind === 'word' &&
              (fnTok.upper === 'EXTRACT' ||
                fnTok.upper === 'TRIM' ||
                fnTok.upper === 'SUBSTRING' ||
                fnTok.upper === 'OVERLAY' ||
                fnTok.upper === 'POSITION')
            ) {
              insideFunc = true;
            }
            break;
          }
          backDepth -= 1;
        }
        back -= 1;
      }
      if (insideFunc) continue;
    }

    // Skip `ON UPDATE`, `BEFORE UPDATE`, `FOR UPDATE`, `DO UPDATE`, `KEY UPDATE`
    if (upper === 'UPDATE' && i > 0) {
      const prev = tokens[i - 1];
      if (
        prev.kind === 'word' &&
        (prev.upper === 'ON' ||
          prev.upper === 'BEFORE' ||
          prev.upper === 'AFTER' ||
          prev.upper === 'FOR' ||
          prev.upper === 'DO' ||
          prev.upper === 'KEY' ||
          prev.upper === 'OF')
      ) {
        continue;
      }
    }

    // Parse one or more comma-separated table items (for `FROM a, b`)
    let cursor = i + 1;
    // Skip modifiers after UPDATE / INTO
    while (
      cursor < tokens.length &&
      tokens[cursor].kind === 'word' &&
      (tokens[cursor].upper === 'ONLY' ||
        tokens[cursor].upper === 'LATERAL' ||
        tokens[cursor].upper === 'LOW_PRIORITY' ||
        tokens[cursor].upper === 'IGNORE')
    ) {
      cursor += 1;
    }

    const allowCommaList = upper === 'FROM';
    let itemCount = 0;
    while (cursor < tokens.length) {
      if (itemCount > 0 && !allowCommaList) break;

      const curTok = tokens[cursor];
      if (!curTok) break;

      // Derived table subquery `FROM (SELECT ...) [AS] alias`
      if (curTok.kind === 'lparen') {
        const closeIdx = findMatchingRparen(tokens, cursor);
        if (closeIdx < 0) break;
        let alias: string | null = null;
        let aliasFrom: number | null = null;
        let aliasTo: number | null = null;
        let afterSub = closeIdx + 1;
        if (tokens[afterSub]?.kind === 'word' && tokens[afterSub].upper === 'AS') {
          const alTok = tokens[afterSub + 1];
          if (alTok && (alTok.kind === 'word' || alTok.kind === 'quoted')) {
            alias = unquoteIdent(alTok.text);
            aliasFrom = alTok.from;
            aliasTo = alTok.to;
            afterSub += 2;
          }
        } else if (
          tokens[afterSub] &&
          (tokens[afterSub].kind === 'quoted' ||
            (tokens[afterSub].kind === 'word' && !NON_ALIAS_KEYWORDS.has(tokens[afterSub].upper)))
        ) {
          alias = unquoteIdent(tokens[afterSub].text);
          aliasFrom = tokens[afterSub].from;
          aliasTo = tokens[afterSub].to;
          afterSub += 1;
        }
        bindings.push({
          schemaName: null,
          tableName: '',
          tableFrom: curTok.from,
          tableTo: tokens[closeIdx].to,
          alias,
          aliasFrom,
          aliasTo,
          isSubquery: true,
          isCte: false,
          depth,
        });
        cursor = afterSub;
        itemCount += 1;
        if (allowCommaList && tokens[cursor]?.kind === 'comma') {
          cursor += 1;
          continue;
        }
        break;
      }

      if (curTok.kind !== 'word' && curTok.kind !== 'quoted') break;
      if (curTok.kind === 'word' && NON_ALIAS_KEYWORDS.has(curTok.upper)) break;

      // Table function like `FROM generate_series(1, 10) AS s`
      if (tokens[cursor + 1]?.kind === 'lparen' && upper !== 'INTO') {
        const closeFn = findMatchingRparen(tokens, cursor + 1);
        if (closeFn < 0) break;
        cursor = closeFn + 1;
        if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'AS') cursor += 2;
        else if (tokens[cursor]?.kind === 'word' && !NON_ALIAS_KEYWORDS.has(tokens[cursor].upper)) {
          cursor += 1;
        }
        itemCount += 1;
        if (allowCommaList && tokens[cursor]?.kind === 'comma') {
          cursor += 1;
          continue;
        }
        break;
      }

      let schemaName: string | null = null;
      let tableTok = curTok;
      cursor += 1;

      while (
        cursor + 1 < tokens.length &&
        tokens[cursor].kind === 'dot' &&
        (tokens[cursor + 1].kind === 'word' || tokens[cursor + 1].kind === 'quoted')
      ) {
        schemaName = unquoteIdent(tableTok.text);
        tableTok = tokens[cursor + 1];
        cursor += 2;
      }

      const tableName = unquoteIdent(tableTok.text);
      let alias: string | null = null;
      let aliasFrom: number | null = null;
      let aliasTo: number | null = null;

      if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'AS') {
        const alTok = tokens[cursor + 1];
        if (alTok && (alTok.kind === 'word' || alTok.kind === 'quoted')) {
          alias = unquoteIdent(alTok.text);
          aliasFrom = alTok.from;
          aliasTo = alTok.to;
          cursor += 2;
        }
      } else if (
        tokens[cursor] &&
        (tokens[cursor].kind === 'quoted' ||
          (tokens[cursor].kind === 'word' && !NON_ALIAS_KEYWORDS.has(tokens[cursor].upper))) &&
        // Avoid treating column list `INSERT INTO tbl (col1, col2)` as alias
        upper !== 'INTO'
      ) {
        alias = unquoteIdent(tokens[cursor].text);
        aliasFrom = tokens[cursor].from;
        aliasTo = tokens[cursor].to;
        cursor += 1;
      }

      bindings.push({
        schemaName,
        tableName,
        tableFrom: tableTok.from,
        tableTo: tableTok.to,
        alias,
        aliasFrom,
        aliasTo,
        isSubquery: false,
        isCte: cteNamesLower.has(tableName.toLowerCase()),
        depth,
      });

      itemCount += 1;
      if (allowCommaList && tokens[cursor]?.kind === 'comma') {
        cursor += 1;
        continue;
      }
      break;
    }
  }

  return { ctes, cteNamesLower, bindings, selectAliasesLower };
}

// ==================== 1. Real-time Diagnostics Engine ====================

export function levenshteinDistance(a: string, b: string): number {
  const s = a.toLowerCase();
  const t = b.toLowerCase();
  if (s === t) return 0;
  if (s.length === 0) return t.length;
  if (t.length === 0) return s.length;

  let prev = new Array<number>(t.length + 1);
  let curr = new Array<number>(t.length + 1);
  for (let j = 0; j <= t.length; j += 1) prev[j] = j;

  for (let i = 1; i <= s.length; i += 1) {
    curr[0] = i;
    const sc = s.charCodeAt(i - 1);
    for (let j = 1; j <= t.length; j += 1) {
      const cost = sc === t.charCodeAt(j - 1) ? 0 : 1;
      curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
    }
    const tmp = prev;
    prev = curr;
    curr = tmp;
  }
  return prev[t.length];
}

export function findClosestColumnMatch(
  typo: string,
  candidates: Iterable<string>,
): string | null {
  const clean = typo.trim();
  if (!clean) return null;
  const lowTypo = clean.toLowerCase();

  let best: string | null = null;
  let bestDist = Infinity;

  for (const cand of candidates) {
    if (!cand) continue;
    const lowCand = cand.toLowerCase();
    if (lowCand === lowTypo) continue;
    const maxLen = Math.max(lowTypo.length, lowCand.length);
    const maxAllowed = maxLen <= 3 ? 1 : Math.max(2, Math.floor(maxLen * 0.42));
    if (Math.abs(lowTypo.length - lowCand.length) > maxAllowed) continue;

    const dist = levenshteinDistance(lowTypo, lowCand);
    if (dist <= maxAllowed && dist < bestDist) {
      bestDist = dist;
      best = cand;
    } else if (dist <= maxAllowed && dist === bestDist && best) {
      const candPrefix = lowCand.startsWith(lowTypo.slice(0, 2)) ? 1 : 0;
      const bestPrefix = best.toLowerCase().startsWith(lowTypo.slice(0, 2)) ? 1 : 0;
      if (candPrefix > bestPrefix) {
        best = cand;
      }
    }
  }
  return best;
}

const CHARACTER_SQL_TYPE_RE =
  /^(?:var)?char2?|n(?:var)?char|text|tinytext|mediumtext|longtext|clob|nclob|string|citext|bpchar|uuid/i;

function isCharacterSqlType(dataType: string | undefined | null): boolean {
  if (!dataType) return false;
  return CHARACTER_SQL_TYPE_RE.test(dataType.trim());
}

function buildColumnTypeLookup(options: SqlDiagnosticOptions): Map<string, Map<string, string>> {
  const map = new Map<string, Map<string, string>>();
  const register = (tblKey: string, colName: string, dataType: string) => {
    if (!tblKey || !colName || !dataType) return;
    const lowTbl = tblKey.toLowerCase();
    const lowCol = colName.toLowerCase();
    const addTo = (key: string) => {
      let inner = map.get(key);
      if (!inner) {
        inner = new Map<string, string>();
        map.set(key, inner);
      }
      if (!inner.has(lowCol)) inner.set(lowCol, dataType);
    };
    addTo(lowTbl);
    const dot = lowTbl.lastIndexOf('.');
    if (dot > 0) addTo(lowTbl.slice(dot + 1));
  };

  if (options.columnTypes) {
    for (const [tbl, cols] of Object.entries(options.columnTypes)) {
      if (!cols) continue;
      for (const [col, dt] of Object.entries(cols)) {
        register(tbl, col, dt);
      }
    }
  }
  if (options.columnMetaMap) {
    for (const [tbl, metas] of Object.entries(options.columnMetaMap)) {
      if (!Array.isArray(metas)) continue;
      for (const m of metas) {
        if (m?.name && m?.dataType) register(tbl, m.name, m.dataType);
      }
    }
  }
  return map;
}

function formatReplacementPreservingQuote(originalRaw: string, replacement: string): string {
  if (originalRaw.startsWith('`') && originalRaw.endsWith('`')) return `\`${replacement}\``;
  if (originalRaw.startsWith('"') && originalRaw.endsWith('"')) return `"${replacement}"`;
  if (originalRaw.startsWith('[') && originalRaw.endsWith(']')) return `[${replacement}]`;
  return replacement;
}

function isSimpleComparisonOp(
  toks: SqlToken[],
  idx: number,
): { opStart: number; opEnd: number; opText: string } | null {
  const cur = toks[idx];
  if (!cur || cur.kind !== 'op') return null;
  const next = toks[idx + 1];
  const next2 = toks[idx + 2];

  // MySQL null-safe `<=>`
  if (
    cur.text === '<' &&
    next?.kind === 'op' &&
    next.text === '=' &&
    next2?.kind === 'op' &&
    next2.text === '>' &&
    cur.to === next.from &&
    next.to === next2.from
  ) {
    return null;
  }

  // Two-char comparison ops: !=, <>, <=, >=
  if (
    next?.kind === 'op' &&
    cur.to === next.from &&
    ((cur.text === '!' && next.text === '=') ||
      (cur.text === '<' && next.text === '>') ||
      (cur.text === '<' && next.text === '=') ||
      (cur.text === '>' && next.text === '='))
  ) {
    return { opStart: idx, opEnd: idx + 1, opText: cur.text + next.text };
  }

  // Single-char comparison ops: =, <, > (skip := assignment)
  const prev = idx > 0 ? toks[idx - 1] : null;
  if (cur.text === '=' && prev?.kind === 'op' && prev.text === ':' && prev.to === cur.from) {
    return null;
  }
  if (cur.text === '=' || cur.text === '<' || cur.text === '>') {
    return { opStart: idx, opEnd: idx, opText: cur.text };
  }
  return null;
}

/**
 * Runs fast syntax & schema-aware semantic diagnostics on SQL text:
 * - Unclosed quotes / block comments / unmatched parentheses
 * - Dangerous UPDATE / DELETE without WHERE clause
 * - `= NULL` / `!= NULL` / `<> NULL` always-false comparisons
 * - `JOIN` missing `ON` / `USING` Cartesian product warning
 * - Unknown tables & unknown columns (with Levenshtein "did you mean?" quick fix)
 * - Ambiguous unqualified columns across multi-table JOINs
 * - Implicit type conversion comparing string columns to numeric literals
 * - `SELECT *` expansion hint & incomplete `GROUP BY` check
 */
export function analyzeSqlDiagnostics(
  sql: string,
  options: SqlDiagnosticOptions = {},
): SqlDiagnosticItem[] {
  if (!sql || sql.length > (options.maxLength ?? DEFAULT_MAX_DIAGNOSTIC_LEN)) {
    return [];
  }

  const lineStarts = buildLineStarts(sql);
  const scan = scanSql(sql, options.engineKey);
  const diagnostics: SqlDiagnosticItem[] = [];
  let seq = 0;

  const pushDiag = (
    code: SqlDiagnosticCode,
    severity: SqlDiagnosticSeverity,
    from: number,
    to: number,
    message: string,
    detail?: string,
    quickFixTitle?: string,
    extra?: { suggestedReplacement?: string; quickFixEdits?: SqlTextEdit[] },
  ) => {
    const safeFrom = Math.max(0, Math.min(from, sql.length));
    const safeTo = Math.max(safeFrom + 1 <= sql.length ? safeFrom + 1 : safeFrom, Math.min(to, sql.length));
    const lc = offsetToLineCol(lineStarts, safeFrom);
    seq += 1;
    diagnostics.push({
      id: `${code}-${safeFrom}-${seq}`,
      code,
      severity,
      from: safeFrom,
      to: safeTo,
      line: lc.line,
      col: lc.col,
      message,
      detail,
      quickFixTitle,
      suggestedReplacement: extra?.suggestedReplacement,
      quickFixEdits: extra?.quickFixEdits,
    });
  };

  // 1. Unclosed quotes & comments
  for (const uq of scan.unclosedQuotes) {
    pushDiag(
      'unclosed-quote',
      'error',
      uq.from,
      uq.to,
      `未闭合的引号 ${uq.quote}`,
      `字符串或标识符起始于 ${uq.quote}，但缺少匹配的闭合引号`,
    );
  }
  for (const uc of scan.unclosedComments) {
    pushDiag(
      'unclosed-comment',
      'error',
      uc.from,
      Math.min(uc.from + 2, uc.to),
      '未闭合的块注释 /* ... */',
      '请补充对应的 */ 结束块注释',
    );
  }

  // 2. Parenthesis balance check
  const parenStack: SqlToken[] = [];
  for (const tok of scan.tokens) {
    if (tok.kind === 'lparen') {
      parenStack.push(tok);
    } else if (tok.kind === 'rparen') {
      if (parenStack.length === 0) {
        pushDiag(
          'unexpected-closing-paren',
          'error',
          tok.from,
          tok.to,
          '多余的右括号 ")"',
          '没有与之匹配的左括号 "("',
        );
      } else {
        parenStack.pop();
      }
    }
  }
  for (const open of parenStack) {
    pushDiag(
      'unclosed-paren',
      'error',
      open.from,
      open.to,
      '未闭合的左括号 "("',
      '缺少匹配的右括号 ")"',
    );
  }

  // 3. Per-statement semantic checks
  const schemaLookup = buildSchemaLookup(options.schemaColumns);
  const colTypeLookup = buildColumnTypeLookup(options);
  const stmts = splitTokensIntoStatements(scan.tokens);

  for (const stmt of stmts) {
    const toks = stmt.tokens;
    if (toks.length === 0) continue;

    // 3a. Missing WHERE on top-level UPDATE / DELETE
    const first = toks[0];
    const isDdlStmt =
      first.kind === 'word' &&
      (first.upper === 'CREATE' ||
        first.upper === 'DROP' ||
        first.upper === 'ALTER' ||
        first.upper === 'SHOW' ||
        first.upper === 'DESC' ||
        first.upper === 'DESCRIBE' ||
        first.upper === 'USE' ||
        first.upper === 'EXPLAIN');

    if (first.kind === 'word' && (first.upper === 'UPDATE' || first.upper === 'DELETE')) {
      let hasWhere = false;
      let depth = 0;
      for (const t of toks) {
        if (t.kind === 'lparen') depth += 1;
        else if (t.kind === 'rparen' && depth > 0) depth -= 1;
        else if (depth === 0 && t.kind === 'word' && t.upper === 'WHERE') {
          hasWhere = true;
          break;
        }
      }
      if (!hasWhere) {
        const endMark = toks[Math.min(2, toks.length - 1)]?.to ?? first.to;
        if (first.upper === 'UPDATE') {
          pushDiag(
            'missing-where-update',
            'warning',
            first.from,
            endMark,
            'UPDATE 语句缺少 WHERE 条件，将更新整张表数据',
            '建议补充精确的 WHERE 主键或过滤条件以防误改全表',
            '补充 WHERE 条件占位符',
          );
        } else {
          pushDiag(
            'missing-where-delete',
            'warning',
            first.from,
            endMark,
            'DELETE 语句缺少 WHERE 条件，将清空整张表数据',
            '建议补充 WHERE 过滤条件；若确需清空全表请谨慎确认',
            '补充 WHERE 条件占位符',
          );
        }
      }
    }

    // 3a-ii. Always-false `= NULL` / `!= NULL` / `<> NULL` comparison detection (skip UPDATE SET assignments)
    if (!isDdlStmt) {
      let depth = 0;
      let inUpdateSet = false;
      const isUpdateStmt = first.kind === 'word' && first.upper === 'UPDATE';

      for (let i = 0; i < toks.length; i += 1) {
        const t = toks[i];
        if (t.kind === 'lparen') {
          depth += 1;
          continue;
        }
        if (t.kind === 'rparen') {
          if (depth > 0) depth -= 1;
          continue;
        }
        if (isUpdateStmt && depth === 0 && t.kind === 'word') {
          if (t.upper === 'SET') {
            inUpdateSet = true;
            continue;
          }
          if (
            t.upper === 'WHERE' ||
            t.upper === 'FROM' ||
            t.upper === 'RETURNING' ||
            t.upper === 'ORDER' ||
            t.upper === 'LIMIT'
          ) {
            inUpdateSet = false;
            continue;
          }
        }
        if (inUpdateSet && depth === 0) continue;

        if (t.kind === 'op') {
          const n1 = toks[i + 1];
          const n2 = toks[i + 2];
          // `!= NULL` or `<> NULL`
          if (
            n1?.kind === 'op' &&
            t.to === n1.from &&
            ((t.text === '!' && n1.text === '=') || (t.text === '<' && n1.text === '>')) &&
            n2?.kind === 'word' &&
            n2.upper === 'NULL'
          ) {
            const opLabel = t.text + n1.text;
            pushDiag(
              'null-comparison',
              'warning',
              t.from,
              n2.to,
              `${opLabel} NULL 条件在 SQL 中永假（UNKNOWN），应改为 IS NOT NULL`,
              'SQL 中与 NULL 进行 != 或 <> 比较结果始终为 UNKNOWN',
              '改为 IS NOT NULL',
              {
                suggestedReplacement: 'IS NOT NULL',
                quickFixEdits: [{ from: t.from, to: n2.to, insert: 'IS NOT NULL' }],
              },
            );
            i += 2;
            continue;
          }
          // Standalone `= NULL` (exclude !=, <=, >=, :=, <=>)
          if (t.text === '=' && n1?.kind === 'word' && n1.upper === 'NULL') {
            const prev = i > 0 ? toks[i - 1] : null;
            const prevAttached = prev?.kind === 'op' && prev.to === t.from;
            const isCompound =
              prevAttached && (prev.text === '!' || prev.text === '<' || prev.text === '>' || prev.text === ':');
            if (!isCompound) {
              pushDiag(
                'null-comparison',
                'warning',
                t.from,
                n1.to,
                '= NULL 条件在 SQL 中永假（UNKNOWN），应改为 IS NULL',
                'SQL 中判断空值必须使用 IS NULL 而非 = NULL',
                '改为 IS NULL',
                {
                  suggestedReplacement: 'IS NULL',
                  quickFixEdits: [{ from: t.from, to: n1.to, insert: 'IS NULL' }],
                },
              );
              i += 1;
              continue;
            }
          }
        }
      }
    }

    // 3a-iii. `JOIN` missing `ON` / `USING` Cartesian product warning (exclude CROSS JOIN / NATURAL JOIN)
    if (!isDdlStmt) {
      let depth = 0;
      const JOIN_BOUNDARY_WORDS = new Set([
        'JOIN',
        'STRAIGHT_JOIN',
        'LEFT',
        'RIGHT',
        'INNER',
        'FULL',
        'CROSS',
        'NATURAL',
        'WHERE',
        'GROUP',
        'HAVING',
        'ORDER',
        'LIMIT',
        'OFFSET',
        'FETCH',
        'UNION',
        'INTERSECT',
        'EXCEPT',
        'SET',
        'WINDOW',
        'FOR',
        'RETURNING',
      ]);

      for (let i = 0; i < toks.length; i += 1) {
        const t = toks[i];
        if (t.kind === 'lparen') {
          depth += 1;
          continue;
        }
        if (t.kind === 'rparen') {
          if (depth > 0) depth -= 1;
          continue;
        }
        if (t.kind !== 'word' || (t.upper !== 'JOIN' && t.upper !== 'STRAIGHT_JOIN')) continue;

        // Check preceding modifiers (up to 3 words back, e.g. NATURAL LEFT OUTER JOIN)
        let isCartesianExplicit = false;
        for (let b = i - 1; b >= Math.max(0, i - 3); b -= 1) {
          const prev = toks[b];
          if (prev.kind !== 'word') break;
          if (prev.upper === 'CROSS' || prev.upper === 'NATURAL') {
            isCartesianExplicit = true;
            break;
          }
          if (
            prev.upper !== 'LEFT' &&
            prev.upper !== 'RIGHT' &&
            prev.upper !== 'INNER' &&
            prev.upper !== 'OUTER' &&
            prev.upper !== 'FULL'
          ) {
            break;
          }
        }
        if (isCartesianExplicit) continue;

        const joinDepth = depth;
        let scanDepth = depth;
        let hasOnOrUsing = false;
        let markEnd = t.to;
        for (let j = i + 1; j < toks.length; j += 1) {
          const tj = toks[j];
          if (tj.kind === 'lparen') {
            scanDepth += 1;
            continue;
          }
          if (tj.kind === 'rparen') {
            if (scanDepth === joinDepth) break;
            scanDepth -= 1;
            continue;
          }
          if (scanDepth !== joinDepth) continue;
          if (tj.kind === 'word' && (tj.upper === 'ON' || tj.upper === 'USING')) {
            hasOnOrUsing = true;
            break;
          }
          if (tj.kind === 'word' && JOIN_BOUNDARY_WORDS.has(tj.upper)) {
            break;
          }
          if (tj.kind === 'comma') {
            break;
          }
          markEnd = tj.to;
        }

        if (!hasOnOrUsing) {
          pushDiag(
            'join-missing-on',
            'warning',
            t.from,
            markEnd,
            'JOIN 缺少 ON / USING 关联条件，可能产生笛卡尔积全表膨胀',
            '请补充 ON 或 USING 关联条件；若确实需要笛卡尔积请显式使用 CROSS JOIN',
          );
        }
      }
    }

    const ctx = extractStatementContext(toks);

    // 3b. Schema-based table & column validation
    if (schemaLookup.hasSchema) {
      const isDdl = isDdlStmt;

      const aliasToTableLower = new Map<string, string>();
      const knownTablesLower: string[] = [];
      const topLevelKnownBindings: Array<{ binding: TableBinding; canonLow: string; qualifier: string }> = [];
      let hasUnresolvedSource = false;

      if (!isDdl) {
        for (const b of ctx.bindings) {
          if (b.isSubquery || b.isCte) {
            hasUnresolvedSource = true;
            continue;
          }
          const upperTbl = b.tableName.toUpperCase();
          const upperSchema = b.schemaName?.toUpperCase() ?? '';
          if (SYSTEM_PSEUDO_TABLES.has(upperTbl) || SYSTEM_SCHEMAS.has(upperSchema)) {
            hasUnresolvedSource = true;
            continue;
          }
          const qualLow = b.schemaName
            ? `${b.schemaName}.${b.tableName}`.toLowerCase()
            : b.tableName.toLowerCase();
          const bareLow = b.tableName.toLowerCase();
          const resolvedKey =
            schemaLookup.tableKeyByLower.get(qualLow) ??
            schemaLookup.tableKeyByLower.get(bareLow) ??
            null;

          if (!resolvedKey) {
            hasUnresolvedSource = true;
            pushDiag(
              'unknown-table',
              'warning',
              b.tableFrom,
              b.tableTo,
              `未在当前库表结构中找到表 "${b.tableName}"`,
              '请检查表名拼写、所属数据库，或刷新左侧数据库结构缓存',
            );
          } else {
            const canonLow = resolvedKey.toLowerCase();
            knownTablesLower.push(canonLow);
            aliasToTableLower.set(bareLow, canonLow);
            if (b.alias) {
              aliasToTableLower.set(b.alias.toLowerCase(), canonLow);
            }
            if (b.depth === 0) {
              topLevelKnownBindings.push({
                binding: b,
                canonLow,
                qualifier: b.alias || b.tableName,
              });
            }
          }
        }

        // Check qualified `alias.col` / `table.col` references (with Levenshtein suggestion)
        const qualifiedColOffsets = new Set<number>();
        for (let i = 0; i < toks.length - 2; i += 1) {
          const left = toks[i];
          const dot = toks[i + 1];
          const right = toks[i + 2];
          if (
            (left.kind === 'word' || left.kind === 'quoted') &&
            dot.kind === 'dot' &&
            (right.kind === 'word' || right.kind === 'quoted')
          ) {
            const prev = i > 0 ? toks[i - 1] : null;
            if (
              prev?.kind === 'word' &&
              (prev.upper === 'FROM' ||
                prev.upper === 'JOIN' ||
                prev.upper === 'UPDATE' ||
                prev.upper === 'INTO' ||
                prev.upper === 'TABLE')
            ) {
              continue;
            }
            if (toks[i + 3]?.kind === 'lparen') continue;

            const qualLow = unquoteIdent(left.text).toLowerCase();
            const targetTableLow = aliasToTableLower.get(qualLow);
            if (!targetTableLow) continue;

            qualifiedColOffsets.add(right.from);
            const colSet = schemaLookup.colsByTableLower.get(targetTableLow);
            if (colSet && colSet.size > 0) {
              const colName = unquoteIdent(right.text);
              if (!colSet.has(colName.toLowerCase())) {
                const canonTable = schemaLookup.tableKeyByLower.get(targetTableLow) ?? targetTableLow;
                const orderedCols = schemaLookup.orderedColsByTableLower.get(targetTableLow) ?? [];
                const suggestion = findClosestColumnMatch(colName, orderedCols);
                const replacementText = suggestion
                  ? formatReplacementPreservingQuote(right.text, suggestion)
                  : undefined;
                pushDiag(
                  'unknown-column',
                  'warning',
                  right.from,
                  right.to,
                  suggestion
                    ? `表 "${canonTable}" 中不存在列 "${colName}"（是否想输入 "${suggestion}"?）`
                    : `表 "${canonTable}" 中不存在列 "${colName}"`,
                  suggestion
                    ? `按 Alt+Enter 可一键修正为 "${suggestion}"`
                    : `可检查字段名拼写或按 Ctrl+Q 查看表 "${canonTable}" 的完整列定义`,
                  suggestion ? `替换为 ${suggestion}` : undefined,
                  suggestion && replacementText
                    ? {
                        suggestedReplacement: suggestion,
                        quickFixEdits: [{ from: right.from, to: right.to, insert: replacementText }],
                      }
                    : undefined,
                );
              }
            }
          }
        }

        // Collect binding offsets so we never flag table names or aliases themselves
        const tableOrAliasOffsets = new Set<number>();
        for (const b of ctx.bindings) {
          tableOrAliasOffsets.add(b.tableFrom);
          if (b.aliasFrom !== null) tableOrAliasOffsets.add(b.aliasFrom);
        }

        // Check unqualified column references (unknown column + ambiguous multi-table column)
        const allKnownHaveCols =
          knownTablesLower.length > 0 &&
          !hasUnresolvedSource &&
          knownTablesLower.every((tl) => (schemaLookup.colsByTableLower.get(tl)?.size ?? 0) > 0);
        const multiTableBindingsWithCols = topLevelKnownBindings.filter(
          (entry) => (schemaLookup.colsByTableLower.get(entry.canonLow)?.size ?? 0) > 0,
        );
        const canCheckAmbiguous = multiTableBindingsWithCols.length >= 2;

        if (allKnownHaveCols || canCheckAmbiguous) {
          const allColsUnion = new Set<string>();
          const allOrderedCols: string[] = [];
          for (const tl of knownTablesLower) {
            const set = schemaLookup.colsByTableLower.get(tl);
            if (set) {
              for (const c of set) allColsUnion.add(c);
            }
            const ordered = schemaLookup.orderedColsByTableLower.get(tl);
            if (ordered) {
              for (const c of ordered) allOrderedCols.push(c);
            }
          }

          let clause: 'NONE' | 'SELECT' | 'FROM' | 'ON' | 'WHERE' | 'GROUP' | 'HAVING' | 'ORDER' | 'SET' =
            'NONE';
          let depth = 0;
          let usingParenDepth = -1;

          for (let i = 0; i < toks.length; i += 1) {
            const tok = toks[i];
            if (tok.kind === 'lparen') {
              const prev = i > 0 ? toks[i - 1] : null;
              depth += 1;
              if (prev?.kind === 'word' && prev.upper === 'USING') {
                usingParenDepth = depth;
              }
              continue;
            }
            if (tok.kind === 'rparen') {
              if (depth === usingParenDepth) usingParenDepth = -1;
              if (depth > 0) depth -= 1;
              continue;
            }
            if (depth === 0 && tok.kind === 'word') {
              if (tok.upper === 'SELECT') {
                clause = 'SELECT';
                continue;
              }
              if (tok.upper === 'FROM') {
                clause = 'FROM';
                continue;
              }
              if (tok.upper === 'ON') {
                clause = 'ON';
                continue;
              }
              if (tok.upper === 'WHERE') {
                clause = 'WHERE';
                continue;
              }
              if (tok.upper === 'SET') {
                clause = 'SET';
                continue;
              }
              if (tok.upper === 'GROUP') {
                clause = 'GROUP';
                continue;
              }
              if (tok.upper === 'HAVING') {
                clause = 'HAVING';
                continue;
              }
              if (tok.upper === 'ORDER') {
                clause = 'ORDER';
                continue;
              }
              if (tok.upper === 'LIMIT' || tok.upper === 'OFFSET' || tok.upper === 'FETCH') {
                clause = 'NONE';
                continue;
              }
              if (
                tok.upper === 'JOIN' ||
                tok.upper === 'LEFT' ||
                tok.upper === 'RIGHT' ||
                tok.upper === 'INNER' ||
                tok.upper === 'FULL' ||
                tok.upper === 'CROSS'
              ) {
                clause = 'FROM';
                continue;
              }
            }

            if (usingParenDepth >= 0 && depth >= usingParenDepth) continue;
            if (clause === 'NONE' || clause === 'FROM') continue;
            if (tok.kind !== 'word' && tok.kind !== 'quoted') continue;
            if (qualifiedColOffsets.has(tok.from) || tableOrAliasOffsets.has(tok.from)) continue;

            const prev = i > 0 ? toks[i - 1] : null;
            const next = i + 1 < toks.length ? toks[i + 1] : null;

            if (next?.kind === 'dot' || prev?.kind === 'dot' || next?.kind === 'lparen') continue;
            if (prev?.kind === 'word' && prev.upper === 'AS') continue;
            if (prev?.kind === 'op' && prev.text === '::') continue;
            if (
              clause === 'SELECT' &&
              prev &&
              (prev.kind === 'word' ||
                prev.kind === 'quoted' ||
                prev.kind === 'rparen' ||
                prev.kind === 'number' ||
                prev.kind === 'string') &&
              !(prev.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(prev.upper)) &&
              (!next || next.kind === 'comma' || (next.kind === 'word' && next.upper === 'FROM'))
            ) {
              continue;
            }

            if (tok.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(tok.upper)) continue;
            const rawName = unquoteIdent(tok.text);
            const lowName = rawName.toLowerCase();

            if (
              (clause === 'GROUP' || clause === 'ORDER' || clause === 'HAVING') &&
              ctx.selectAliasesLower.has(lowName)
            ) {
              continue;
            }

            // Ambiguous column check (scoped to top-level depth 0 multi-table bindings)
            if (canCheckAmbiguous && depth === 0) {
              const owners = multiTableBindingsWithCols.filter((entry) =>
                schemaLookup.colsByTableLower.get(entry.canonLow)?.has(lowName),
              );
              if (owners.length >= 2) {
                const ownerLabels = owners.map((o) => o.qualifier);
                const firstQual = ownerLabels[0];
                pushDiag(
                  'ambiguous-column',
                  'warning',
                  tok.from,
                  tok.to,
                  `多表 JOIN 存在歧义列 "${rawName}"（同时属于 ${ownerLabels.join(', ')}）`,
                  `请显式指定表别名前缀（如 ${firstQual}.${rawName}），按 Alt+Enter 可一键限定`,
                  `限定为 ${firstQual}.${rawName}`,
                  {
                    suggestedReplacement: `${firstQual}.${tok.text}`,
                    quickFixEdits: [{ from: tok.from, to: tok.from, insert: `${firstQual}.` }],
                  },
                );
                continue;
              }
            }

            // Unknown unqualified column check (with Levenshtein suggestion)
            if (allKnownHaveCols && !allColsUnion.has(lowName)) {
              const suggestion = findClosestColumnMatch(rawName, allOrderedCols);
              const replacementText = suggestion
                ? formatReplacementPreservingQuote(tok.text, suggestion)
                : undefined;
              pushDiag(
                'unknown-column',
                'warning',
                tok.from,
                tok.to,
                suggestion
                  ? `未知列 "${rawName}"（是否想输入 "${suggestion}"?）`
                  : `未知列 "${rawName}"`,
                suggestion
                  ? `按 Alt+Enter 可一键修正为 "${suggestion}"`
                  : `在当前引用的表（${knownTablesLower.map((k) => schemaLookup.tableKeyByLower.get(k) ?? k).join(', ')}）中未找到该列`,
                suggestion ? `替换为 ${suggestion}` : undefined,
                suggestion && replacementText
                  ? {
                      suggestedReplacement: suggestion,
                      quickFixEdits: [{ from: tok.from, to: tok.to, insert: replacementText }],
                    }
                  : undefined,
              );
            }
          }
        }

        // 3b-ii. Implicit type conversion warning: character column compared against numeric literal
        if (colTypeLookup.size > 0 && knownTablesLower.length > 0) {
          const resolveColType = (qualifier: string | null, colName: string): string | null => {
            const lowCol = colName.toLowerCase();
            if (qualifier) {
              const targetTbl = aliasToTableLower.get(qualifier.toLowerCase());
              if (!targetTbl) return null;
              return colTypeLookup.get(targetTbl)?.get(lowCol) ?? null;
            }
            const foundTypes: string[] = [];
            for (const tl of knownTablesLower) {
              const dt = colTypeLookup.get(tl)?.get(lowCol);
              if (dt) foundTypes.push(dt);
            }
            return foundTypes.length === 1 ? foundTypes[0] : null;
          };

          const isUpdate = first.kind === 'word' && first.upper === 'UPDATE';
          let inSet = false;
          let cmpDepth = 0;

          for (let i = 0; i < toks.length; i += 1) {
            const t = toks[i];
            if (t.kind === 'lparen') {
              cmpDepth += 1;
              continue;
            }
            if (t.kind === 'rparen') {
              if (cmpDepth > 0) cmpDepth -= 1;
              continue;
            }
            if (isUpdate && cmpDepth === 0 && t.kind === 'word') {
              if (t.upper === 'SET') {
                inSet = true;
                continue;
              }
              if (t.upper === 'WHERE' || t.upper === 'FROM' || t.upper === 'RETURNING') {
                inSet = false;
                continue;
              }
            }
            if (inSet && cmpDepth === 0) continue;

            // Parse optional `[qual.]col` starting at i
            let colQual: string | null = null;
            let colTok: SqlToken | null = null;
            let colStartFrom = t.from;
            let afterColIdx = i + 1;

            if (
              (t.kind === 'word' || t.kind === 'quoted') &&
              !(t.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(t.upper))
            ) {
              if (
                toks[i + 1]?.kind === 'dot' &&
                (toks[i + 2]?.kind === 'word' || toks[i + 2]?.kind === 'quoted')
              ) {
                colQual = unquoteIdent(t.text);
                colTok = toks[i + 2];
                afterColIdx = i + 3;
              } else {
                const prev = i > 0 ? toks[i - 1] : null;
                if (prev?.kind !== 'dot') {
                  colTok = t;
                  afterColIdx = i + 1;
                }
              }
            }

            // Pattern A: `col <op> number`
            if (colTok) {
              const opInfo = isSimpleComparisonOp(toks, afterColIdx);
              if (opInfo) {
                const rhs = toks[opInfo.opEnd + 1];
                if (rhs?.kind === 'number') {
                  const colName = unquoteIdent(colTok.text);
                  const dt = resolveColType(colQual, colName);
                  if (isCharacterSqlType(dt)) {
                    pushDiag(
                      'implicit-type-conversion',
                      'warning',
                      colStartFrom,
                      rhs.to,
                      `字符列 "${colName}" (${dt}) 与数字字面量 ${rhs.text} 比较，可能触发隐式类型转换并导致索引失效`,
                      `建议将数字字面量包裹为单引号字符串 '${rhs.text}'`,
                      `改为字符串 '${rhs.text}'`,
                      {
                        suggestedReplacement: `'${rhs.text}'`,
                        quickFixEdits: [{ from: rhs.from, to: rhs.to, insert: `'${rhs.text}'` }],
                      },
                    );
                    i = opInfo.opEnd + 1;
                    continue;
                  }
                }
              }

              // Pattern C: `col [NOT] IN (123, 456)`
              let inIdx = afterColIdx;
              if (toks[inIdx]?.kind === 'word' && toks[inIdx].upper === 'NOT') inIdx += 1;
              if (
                toks[inIdx]?.kind === 'word' &&
                toks[inIdx].upper === 'IN' &&
                toks[inIdx + 1]?.kind === 'lparen'
              ) {
                const closeIn = findMatchingRparen(toks, inIdx + 1);
                if (closeIn > inIdx + 2) {
                  const innerToks = toks.slice(inIdx + 2, closeIn);
                  const numItems = innerToks.filter((x) => x.kind === 'number');
                  const onlyNumsAndCommas =
                    numItems.length > 0 &&
                    innerToks.every((x) => x.kind === 'number' || x.kind === 'comma');
                  if (onlyNumsAndCommas) {
                    const colName = unquoteIdent(colTok.text);
                    const dt = resolveColType(colQual, colName);
                    if (isCharacterSqlType(dt)) {
                      const edits: SqlTextEdit[] = numItems.map((nt) => ({
                        from: nt.from,
                        to: nt.to,
                        insert: `'${nt.text}'`,
                      }));
                      pushDiag(
                        'implicit-type-conversion',
                        'warning',
                        colStartFrom,
                        toks[closeIn].to,
                        `字符列 "${colName}" (${dt}) 的 IN 条件使用纯数字字面量，可能触发隐式类型转换`,
                        '建议将 IN 列表中的纯数字改写为字符串字面量',
                        '将 IN 列表改为字符串字面量',
                        { quickFixEdits: edits },
                      );
                      i = closeIn;
                      continue;
                    }
                  }
                }
              }
            }

            // Pattern B: `number <op> [qual.]col`
            if (t.kind === 'number') {
              const opInfo = isSimpleComparisonOp(toks, i + 1);
              if (opInfo) {
                const rStart = opInfo.opEnd + 1;
                const r1 = toks[rStart];
                if (
                  r1 &&
                  (r1.kind === 'word' || r1.kind === 'quoted') &&
                  !(r1.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(r1.upper))
                ) {
                  let rQual: string | null = null;
                  let rCol = r1;
                  if (
                    toks[rStart + 1]?.kind === 'dot' &&
                    (toks[rStart + 2]?.kind === 'word' || toks[rStart + 2]?.kind === 'quoted')
                  ) {
                    rQual = unquoteIdent(r1.text);
                    rCol = toks[rStart + 2];
                  }
                  const colName = unquoteIdent(rCol.text);
                  const dt = resolveColType(rQual, colName);
                  if (isCharacterSqlType(dt)) {
                    pushDiag(
                      'implicit-type-conversion',
                      'warning',
                      t.from,
                      rCol.to,
                      `数字字面量 ${t.text} 与字符列 "${colName}" (${dt}) 比较，可能触发隐式类型转换并导致索引失效`,
                      `建议将数字字面量改为字符串 '${t.text}'`,
                      `改为字符串 '${t.text}'`,
                      {
                        suggestedReplacement: `'${t.text}'`,
                        quickFixEdits: [{ from: t.from, to: t.to, insert: `'${t.text}'` }],
                      },
                    );
                  }
                }
              }
            }
          }
        }
      }

      // 3c. SELECT * expansion hint (info)
      const starExpansion = expandSelectStarInStatement(sql, stmt, schemaLookup, options.engineKey);
      if (starExpansion) {
        pushDiag(
          'select-star',
          'info',
          starExpansion.from,
          starExpansion.to,
          `可展开为 ${starExpansion.expandedCount} 个明确字段`,
          '按 Alt+Enter 可快速将 SELECT * 展开为完整列清单，避免隐式字段变更风险',
          `展开为 ${starExpansion.expandedCount} 个字段`,
        );
      }
    }

    // 3d. Incomplete GROUP BY check
    const groupByFix = computeGroupByCompletionForStatement(sql, stmt);
    if (groupByFix && groupByFix.addedColumns.length > 0) {
      const targetTok = toks[0];
      pushDiag(
        'group-by-incomplete',
        'warning',
        targetTok.from,
        targetTok.to,
        `GROUP BY 缺少非聚合列：${groupByFix.addedColumns.join(', ')}`,
        '按 Alt+Enter 可自动补全 GROUP BY 缺失列',
        `补全 GROUP BY (${groupByFix.addedColumns.join(', ')})`,
      );
    }
  }

  diagnostics.sort((a, b) => a.from - b.from || a.to - b.to);
  return diagnostics;
}

// ==================== 2a. Expand SELECT * ====================

function findStarTargetsInStatement(
  stmt: TokenStatement,
): Array<{ from: number; to: number; qualifier: string | null }> {
  const toks = stmt.tokens;
  const results: Array<{ from: number; to: number; qualifier: string | null }> = [];
  let depth = 0;
  let inSelectList = false;

  for (let i = 0; i < toks.length; i += 1) {
    const tok = toks[i];
    if (tok.kind === 'lparen') {
      depth += 1;
      continue;
    }
    if (tok.kind === 'rparen') {
      if (depth > 0) depth -= 1;
      continue;
    }
    if (depth !== 0) continue;

    if (tok.kind === 'word' && tok.upper === 'SELECT') {
      inSelectList = true;
      continue;
    }
    if (inSelectList && tok.kind === 'word' && tok.upper === 'FROM') {
      inSelectList = false;
      continue;
    }
    if (!inSelectList) continue;

    if (tok.kind === 'star') {
      const prev = i > 0 ? toks[i - 1] : null;
      const prev2 = i > 1 ? toks[i - 2] : null;
      if (
        prev?.kind === 'dot' &&
        prev2 &&
        (prev2.kind === 'word' || prev2.kind === 'quoted')
      ) {
        results.push({
          from: prev2.from,
          to: tok.to,
          qualifier: unquoteIdent(prev2.text),
        });
      } else {
        // Ensure `*` is not multiplication (`a * b`)
        const isAfterExpr =
          prev &&
          (prev.kind === 'number' ||
            prev.kind === 'rparen' ||
            prev.kind === 'quoted' ||
            (prev.kind === 'word' &&
              prev.upper !== 'SELECT' &&
              prev.upper !== 'DISTINCT' &&
              prev.upper !== 'ALL'));
        if (!isAfterExpr) {
          results.push({ from: tok.from, to: tok.to, qualifier: null });
        }
      }
    }
  }
  return results;
}

function expandSelectStarInStatement(
  sql: string,
  stmt: TokenStatement,
  schemaLookup: ReturnType<typeof buildSchemaLookup>,
  engineKey?: string,
  cursorOffset?: number,
): ExpandStarResult | null {
  if (!schemaLookup.hasSchema) return null;
  const stars = findStarTargetsInStatement(stmt);
  if (stars.length === 0) return null;

  // Prefer the `*` closest to cursorOffset if provided
  let chosen = stars[0];
  if (cursorOffset !== undefined) {
    const exact = stars.find((s) => cursorOffset >= s.from && cursorOffset <= s.to);
    if (exact) {
      chosen = exact;
    } else {
      let bestDist = Infinity;
      for (const s of stars) {
        const dist = Math.min(Math.abs(cursorOffset - s.from), Math.abs(cursorOffset - s.to));
        if (dist < bestDist) {
          bestDist = dist;
          chosen = s;
        }
      }
    }
  }

  const ctx = extractStatementContext(stmt.tokens);
  const topBindings = ctx.bindings.filter((b) => b.depth === 0 && !b.isSubquery && !b.isCte);
  if (topBindings.length === 0) return null;

  const resolveCols = (b: TableBinding): string[] => {
    const qualLow = b.schemaName ? `${b.schemaName}.${b.tableName}`.toLowerCase() : b.tableName.toLowerCase();
    return (
      schemaLookup.orderedColsByTableLower.get(qualLow) ??
      schemaLookup.orderedColsByTableLower.get(b.tableName.toLowerCase()) ??
      []
    );
  };

  const parts: string[] = [];
  if (chosen.qualifier) {
    const qualLow = chosen.qualifier.toLowerCase();
    const matched = topBindings.find(
      (b) =>
        (b.alias && b.alias.toLowerCase() === qualLow) ||
        b.tableName.toLowerCase() === qualLow,
    );
    if (!matched) return null;
    const cols = resolveCols(matched);
    if (cols.length === 0) return null;
    for (const c of cols) {
      parts.push(`${chosen.qualifier}.${quoteSqlIdentifier(c, engineKey)}`);
    }
  } else {
    const needPrefix = topBindings.length > 1 || Boolean(topBindings[0]?.alias);
    for (const b of topBindings) {
      const cols = resolveCols(b);
      if (cols.length === 0) continue;
      const prefix = b.alias || b.tableName;
      for (const c of cols) {
        const qCol = quoteSqlIdentifier(c, engineKey);
        parts.push(needPrefix ? `${prefix}.${qCol}` : qCol);
      }
    }
  }

  if (parts.length === 0) return null;
  const insert = parts.join(', ');
  const nextSql = sql.slice(0, chosen.from) + insert + sql.slice(chosen.to);
  return {
    from: chosen.from,
    to: chosen.to,
    insert,
    sql: nextSql,
    expandedCount: parts.length,
  };
}

export function expandSelectStar(
  sql: string,
  cursorOffset: number,
  schemaColumns: Record<string, string[]>,
  engineKey?: string,
): ExpandStarResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;
  return expandSelectStarInStatement(
    sql,
    active,
    buildSchemaLookup(schemaColumns),
    engineKey,
    cursorOffset,
  );
}

// ==================== 2b. Auto-Complete GROUP BY ====================

function normalizeExprKey(expr: string): string {
  return expr
    .replace(/[`"\[\]]/g, '')
    .replace(/\s+/g, '')
    .toLowerCase();
}

function stripProjectionAlias(exprTokens: SqlToken[], sql: string): { expr: string; hasAgg: boolean; isPureLiteralOrStar: boolean } {
  if (exprTokens.length === 0) {
    return { expr: '', hasAgg: false, isPureLiteralOrStar: true };
  }

  // Strip trailing `AS alias` or bare alias at depth 0
  let endIdx = exprTokens.length;
  let depth = 0;
  let asIdx = -1;
  for (let i = 0; i < exprTokens.length; i += 1) {
    const t = exprTokens[i];
    if (t.kind === 'lparen') depth += 1;
    else if (t.kind === 'rparen' && depth > 0) depth -= 1;
    else if (depth === 0 && t.kind === 'word' && t.upper === 'AS') {
      asIdx = i;
    }
  }
  if (asIdx > 0) {
    endIdx = asIdx;
  } else if (exprTokens.length >= 2) {
    const last = exprTokens[exprTokens.length - 1];
    const prev = exprTokens[exprTokens.length - 2];
    if (
      (last.kind === 'word' || last.kind === 'quoted') &&
      !(last.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(last.upper)) &&
      (prev.kind === 'word' || prev.kind === 'quoted' || prev.kind === 'rparen' || prev.kind === 'number' || prev.kind === 'string') &&
      !(prev.kind === 'word' && (prev.upper === 'END' ? false : SQL_KEYWORDS_AND_LITERALS.has(prev.upper)))
    ) {
      endIdx = exprTokens.length - 1;
    }
  }

  const core = exprTokens.slice(0, endIdx);
  if (core.length === 0) {
    return { expr: '', hasAgg: false, isPureLiteralOrStar: true };
  }

  // Detect aggregate functions not immediately followed by OVER (...)
  let hasAgg = false;
  for (let i = 0; i < core.length - 1; i += 1) {
    const t = core[i];
    if (t.kind === 'word' && AGGREGATE_FUNCTIONS.has(t.upper) && core[i + 1].kind === 'lparen') {
      const closeIdx = findMatchingRparen(core, i + 1);
      const afterClose = closeIdx >= 0 ? core[closeIdx + 1] : null;
      if (afterClose?.kind === 'word' && afterClose.upper === 'OVER') {
        continue; // Window function, not a GROUP BY aggregate
      }
      hasAgg = true;
      break;
    }
  }

  // Check if pure literal or `*`
  const isStar = core.some((t) => t.kind === 'star' && core.length <= 3);
  const isSingleLit =
    core.length === 1 &&
    (core[0].kind === 'number' ||
      core[0].kind === 'string' ||
      (core[0].kind === 'word' &&
        (core[0].upper === 'NULL' || core[0].upper === 'TRUE' || core[0].upper === 'FALSE')));

  const rawExpr = sql.slice(core[0].from, core[core.length - 1].to).trim();
  return {
    expr: rawExpr,
    hasAgg,
    isPureLiteralOrStar: isStar || isSingleLit,
  };
}

function splitTopLevelCommas(tokens: SqlToken[]): SqlToken[][] {
  const groups: SqlToken[][] = [];
  let cur: SqlToken[] = [];
  let depth = 0;
  for (const t of tokens) {
    if (t.kind === 'lparen') depth += 1;
    else if (t.kind === 'rparen' && depth > 0) depth -= 1;
    if (t.kind === 'comma' && depth === 0) {
      if (cur.length > 0) groups.push(cur);
      cur = [];
      continue;
    }
    cur.push(t);
  }
  if (cur.length > 0) groups.push(cur);
  return groups;
}

function computeGroupByCompletionForStatement(
  sql: string,
  stmt: TokenStatement,
): CompleteGroupByResult | null {
  const toks = stmt.tokens;
  // Find top-level SELECT (may appear after WITH ... AS (...))
  let depth = 0;
  let selectIdx = -1;
  let fromIdx = -1;
  let groupIdx = -1;
  let groupByEndIdx = -1;
  let insertClauseBeforeIdx = -1;

  for (let i = 0; i < toks.length; i += 1) {
    const t = toks[i];
    if (t.kind === 'lparen') {
      depth += 1;
      continue;
    }
    if (t.kind === 'rparen') {
      if (depth > 0) depth -= 1;
      continue;
    }
    if (depth !== 0 || t.kind !== 'word') continue;

    if (selectIdx < 0 && t.upper === 'SELECT') {
      selectIdx = i;
      continue;
    }
    if (selectIdx >= 0 && fromIdx < 0 && t.upper === 'FROM') {
      fromIdx = i;
      continue;
    }
    if (selectIdx >= 0 && fromIdx >= 0) {
      if (t.upper === 'GROUP' && toks[i + 1]?.kind === 'word' && toks[i + 1].upper === 'BY') {
        groupIdx = i;
        continue;
      }
      if (
        t.upper === 'HAVING' ||
        t.upper === 'ORDER' ||
        t.upper === 'LIMIT' ||
        t.upper === 'OFFSET' ||
        t.upper === 'FETCH' ||
        t.upper === 'UNION' ||
        t.upper === 'INTERSECT' ||
        t.upper === 'EXCEPT' ||
        t.upper === 'FOR'
      ) {
        if (groupIdx >= 0 && groupByEndIdx < 0) {
          groupByEndIdx = i;
        }
        if (insertClauseBeforeIdx < 0) {
          insertClauseBeforeIdx = i;
        }
      }
    }
  }

  if (selectIdx < 0 || fromIdx < 0 || fromIdx <= selectIdx + 1) return null;

  let projStart = selectIdx + 1;
  if (toks[projStart]?.kind === 'word' && (toks[projStart].upper === 'DISTINCT' || toks[projStart].upper === 'ALL')) {
    projStart += 1;
  }
  const projGroups = splitTopLevelCommas(toks.slice(projStart, fromIdx));
  if (projGroups.length === 0) return null;

  let hasAnyAggregate = false;
  const nonAggExprs: string[] = [];

  for (const grp of projGroups) {
    const info = stripProjectionAlias(grp, sql);
    if (info.hasAgg) {
      hasAnyAggregate = true;
    } else if (!info.isPureLiteralOrStar && info.expr) {
      nonAggExprs.push(info.expr);
    }
  }

  if (!hasAnyAggregate || nonAggExprs.length === 0) return null;

  // Existing GROUP BY items
  const existingKeys = new Set<string>();
  let existingLastTok: SqlToken | null = null;
  if (groupIdx >= 0) {
    const gbEnd = groupByEndIdx >= 0 ? groupByEndIdx : toks.length;
    const gbTokens = toks.slice(groupIdx + 2, gbEnd);
    const gbGroups = splitTopLevelCommas(gbTokens);
    for (const g of gbGroups) {
      if (g.length === 0) continue;
      const exprText = sql.slice(g[0].from, g[g.length - 1].to).trim();
      existingKeys.add(normalizeExprKey(exprText));
    }
    if (gbTokens.length > 0) {
      existingLastTok = gbTokens[gbTokens.length - 1];
    }
  }

  const missing: string[] = [];
  const seenMissing = new Set<string>();
  for (const expr of nonAggExprs) {
    const norm = normalizeExprKey(expr);
    if (!existingKeys.has(norm) && !seenMissing.has(norm)) {
      seenMissing.add(norm);
      missing.push(expr);
    }
  }

  if (missing.length === 0) return null;

  if (groupIdx >= 0 && existingLastTok) {
    const pos = existingLastTok.to;
    const insert = `, ${missing.join(', ')}`;
    return {
      from: pos,
      to: pos,
      insert,
      sql: sql.slice(0, pos) + insert + sql.slice(pos),
      addedColumns: missing,
    };
  }

  // No GROUP BY clause yet -> insert before HAVING / ORDER BY / LIMIT / `;`
  let insertPos = toks[toks.length - 1].to;
  let insertText = `\nGROUP BY ${missing.join(', ')}`;
  if (insertClauseBeforeIdx >= 0) {
    insertPos = toks[insertClauseBeforeIdx].from;
    insertText = `GROUP BY ${missing.join(', ')}\n`;
  }

  return {
    from: insertPos,
    to: insertPos,
    insert: insertText,
    sql: sql.slice(0, insertPos) + insertText + sql.slice(insertPos),
    addedColumns: missing,
  };
}

export function completeGroupBy(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): CompleteGroupByResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;
  return computeGroupByCompletionForStatement(sql, active);
}

// ==================== 2c. Extract Subquery to WITH ... AS (...) CTE ====================

interface SubqueryCandidate {
  openIdx: number;
  closeIdx: number;
  from: number;
  to: number;
  innerSql: string;
  existingAlias: string | null;
  isInClause: boolean;
}

function findSubqueriesInStatement(sql: string, stmt: TokenStatement): SubqueryCandidate[] {
  const toks = stmt.tokens;
  const ctx = extractStatementContext(toks);
  const cteBodyStarts = new Set(ctx.ctes.map((c) => c.bodyOpenIdx));
  const candidates: SubqueryCandidate[] = [];

  for (let i = 0; i < toks.length - 2; i += 1) {
    if (toks[i].kind !== 'lparen') continue;
    if (cteBodyStarts.has(i)) continue;
    const innerFirst = toks[i + 1];
    if (innerFirst.kind !== 'word' || innerFirst.upper !== 'SELECT') continue;
    const closeIdx = findMatchingRparen(toks, i);
    if (closeIdx < 0) continue;

    const prev = i > 0 ? toks[i - 1] : null;
    const isInClause = prev?.kind === 'word' && prev.upper === 'IN';
    let existingAlias: string | null = null;
    if (!isInClause) {
      const after = toks[closeIdx + 1];
      if (after?.kind === 'word' && after.upper === 'AS') {
        const al = toks[closeIdx + 2];
        if (al && (al.kind === 'word' || al.kind === 'quoted')) {
          existingAlias = unquoteIdent(al.text);
        }
      } else if (
        after &&
        (after.kind === 'quoted' || (after.kind === 'word' && !NON_ALIAS_KEYWORDS.has(after.upper)))
      ) {
        existingAlias = unquoteIdent(after.text);
      }
    }

    const innerSql = sql.slice(toks[i].to, toks[closeIdx].from).trim();
    candidates.push({
      openIdx: i,
      closeIdx,
      from: toks[i].from,
      to: toks[closeIdx].to,
      innerSql,
      existingAlias,
      isInClause,
    });
  }

  return candidates;
}

export function extractSubqueryToCte(
  sql: string,
  cursorOffset: number,
  preferredCteName?: string,
  engineKey?: string,
): ExtractCteResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const candidates = findSubqueriesInStatement(sql, active);
  if (candidates.length === 0) return null;

  // Prefer innermost subquery containing cursor (or cursor on its alias), else first candidate
  const containing = candidates
    .filter((c) => cursorOffset >= c.from && cursorOffset <= c.to + 24)
    .sort((a, b) => (a.to - a.from) - (b.to - b.from));
  const target = containing[0] ?? candidates[0];

  const ctx = extractStatementContext(active.tokens);
  const usedNames = new Set(ctx.cteNamesLower);

  let baseName =
    preferredCteName?.trim() ||
    (target.existingAlias ? `${target.existingAlias}_cte` : 'subquery_cte');
  if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(baseName)) {
    baseName = 'subquery_cte';
  }
  let cteName = baseName;
  let suffix = 2;
  while (usedNames.has(cteName.toLowerCase())) {
    cteName = `${baseName}_${suffix}`;
    suffix += 1;
  }

  const indentedInner = target.innerSql
    .split('\n')
    .map((line) => `  ${line}`)
    .join('\n');

  const replacement = target.isInClause ? `(SELECT * FROM ${cteName})` : cteName;
  const edits: SqlTextEdit[] = [];

  if (ctx.ctes.length > 0) {
    const lastCte = ctx.ctes[ctx.ctes.length - 1];
    const insertAt = active.tokens[lastCte.bodyCloseIdx].to;
    edits.push({
      from: insertAt,
      to: insertAt,
      insert: `,\n${cteName} AS (\n${indentedInner}\n)`,
    });
  } else {
    edits.push({
      from: active.from,
      to: active.from,
      insert: `WITH ${cteName} AS (\n${indentedInner}\n)\n`,
    });
  }

  edits.push({
    from: target.from,
    to: target.to,
    insert: replacement,
  });

  // Apply edits right-to-left
  const sorted = [...edits].sort((a, b) => b.from - a.from);
  let nextSql = sql;
  for (const e of sorted) {
    nextSql = nextSql.slice(0, e.from) + e.insert + nextSql.slice(e.to);
  }

  return { cteName, sql: nextSql, edits };
}

// ==================== 2d. Refactor Rename Alias / CTE (Shift+F6) ====================

export function prepareRenameSymbol(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): RenameSymbolContext | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const toks = active.tokens;
  const targetTok = toks.find(
    (t) =>
      (t.kind === 'word' || t.kind === 'quoted') &&
      cursorOffset >= t.from &&
      cursorOffset <= t.to,
  );
  if (!targetTok) return null;

  const rawName = unquoteIdent(targetTok.text);
  if (!rawName) return null;
  const lowName = rawName.toLowerCase();

  const ctx = extractStatementContext(toks);

  // Case 1: CTE name rename
  const matchedCte = ctx.ctes.find((c) => c.name.toLowerCase() === lowName);
  if (matchedCte) {
    const occMap = new Map<number, RenameSymbolOccurrence>();
    occMap.set(matchedCte.from, {
      from: matchedCte.from,
      to: matchedCte.to,
      role: 'definition',
    });

    for (const b of ctx.bindings) {
      if (!b.isSubquery && b.tableName.toLowerCase() === lowName && !b.schemaName) {
        occMap.set(b.tableFrom, { from: b.tableFrom, to: b.tableTo, role: 'reference' });
      }
    }

    // Qualified column references `cteName.col` when cteName is not shadowed by a different alias
    for (let i = 0; i < toks.length - 1; i += 1) {
      const t = toks[i];
      if (
        (t.kind === 'word' || t.kind === 'quoted') &&
        toks[i + 1].kind === 'dot' &&
        unquoteIdent(t.text).toLowerCase() === lowName
      ) {
        if (!occMap.has(t.from)) {
          occMap.set(t.from, { from: t.from, to: t.to, role: 'reference' });
        }
      }
    }

    const occurrences = Array.from(occMap.values()).sort((a, b) => a.from - b.from);
    if (occurrences.some((o) => cursorOffset >= o.from && cursorOffset <= o.to)) {
      return {
        kind: 'cte',
        currentName: matchedCte.name,
        occurrences,
        statementFrom: active.from,
        statementTo: active.to,
      };
    }
  }

  // Case 2: Table / subquery alias rename
  const aliasBindings = ctx.bindings.filter(
    (b) => b.alias && b.alias.toLowerCase() === lowName && b.aliasFrom !== null && b.aliasTo !== null,
  );
  if (aliasBindings.length > 0) {
    const occMap = new Map<number, RenameSymbolOccurrence>();
    for (const b of aliasBindings) {
      if (b.aliasFrom !== null && b.aliasTo !== null) {
        occMap.set(b.aliasFrom, { from: b.aliasFrom, to: b.aliasTo, role: 'definition' });
      }
    }
    // Every `alias.col` or `alias.*` qualifier in the statement
    for (let i = 0; i < toks.length - 1; i += 1) {
      const t = toks[i];
      if (
        (t.kind === 'word' || t.kind === 'quoted') &&
        toks[i + 1].kind === 'dot' &&
        unquoteIdent(t.text).toLowerCase() === lowName
      ) {
        const prev = i > 0 ? toks[i - 1] : null;
        if (prev?.kind === 'dot') continue;
        if (!occMap.has(t.from)) {
          occMap.set(t.from, { from: t.from, to: t.to, role: 'reference' });
        }
      }
    }

    const occurrences = Array.from(occMap.values()).sort((a, b) => a.from - b.from);
    if (occurrences.some((o) => cursorOffset >= o.from && cursorOffset <= o.to)) {
      return {
        kind: 'alias',
        currentName: aliasBindings[0].alias!,
        occurrences,
        statementFrom: active.from,
        statementTo: active.to,
      };
    }
  }

  return null;
}

export function applyRenameSymbol(
  sql: string,
  cursorOffset: number,
  newName: string,
  engineKey?: string,
): { sql: string; edits: SqlTextEdit[]; count: number } | null {
  const cleanName = newName.trim();
  if (!cleanName || /\s/.test(cleanName)) return null;
  const ctx = prepareRenameSymbol(sql, cursorOffset, engineKey);
  if (!ctx || ctx.occurrences.length === 0) return null;

  const edits: SqlTextEdit[] = ctx.occurrences.map((o) => ({
    from: o.from,
    to: o.to,
    insert: cleanName,
  }));

  const sorted = [...edits].sort((a, b) => b.from - a.from);
  let nextSql = sql;
  for (const e of sorted) {
    nextSql = nextSql.slice(0, e.from) + e.insert + nextSql.slice(e.to);
  }
  return { sql: nextSql, edits, count: edits.length };
}

// ==================== 2e. Cross-Dialect SQL Converter (MySQL ↔ PG ↔ Oracle) ====================

interface RawSegment {
  kind: 'code' | 'string' | 'comment' | 'quoted';
  text: string;
}

function segmentSqlPreservingStrings(sql: string, backslashEscapes: boolean): RawSegment[] {
  const segs: RawSegment[] = [];
  const n = sql.length;
  let i = 0;
  let codeStart = 0;

  const flushCode = (end: number) => {
    if (end > codeStart) {
      segs.push({ kind: 'code', text: sql.slice(codeStart, end) });
    }
  };

  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';

    if (ch === '-' && next === '-') {
      flushCode(i);
      const start = i;
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      segs.push({ kind: 'comment', text: sql.slice(start, i) });
      codeStart = i;
      continue;
    }

    if (ch === '/' && next === '*') {
      flushCode(i);
      const start = i;
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      segs.push({ kind: 'comment', text: sql.slice(start, i) });
      codeStart = i;
      continue;
    }

    if (ch === "'") {
      flushCode(i);
      const start = i;
      i += 1;
      while (i < n) {
        if (backslashEscapes && sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === "'") {
          if (sql[i + 1] === "'") {
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        i += 1;
      }
      segs.push({ kind: 'string', text: sql.slice(start, i) });
      codeStart = i;
      continue;
    }

    if (ch === '`' || ch === '"') {
      const q = ch;
      flushCode(i);
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === q) {
          if (sql[i + 1] === q) {
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        i += 1;
      }
      segs.push({ kind: 'quoted', text: sql.slice(start, i) });
      codeStart = i;
      continue;
    }

    i += 1;
  }

  flushCode(n);
  return segs;
}

function convertMysqlDateFmtToPgOracle(fmt: string): string {
  return fmt
    .replace(/%Y/g, 'YYYY')
    .replace(/%y/g, 'YY')
    .replace(/%m/g, 'MM')
    .replace(/%d/g, 'DD')
    .replace(/%H/g, 'HH24')
    .replace(/%h/g, 'HH12')
    .replace(/%i/g, 'MI')
    .replace(/%s/g, 'SS');
}

function convertPgOracleDateFmtToMysql(fmt: string): string {
  return fmt
    .replace(/YYYY/gi, '%Y')
    .replace(/YY/gi, '%y')
    .replace(/MM/gi, '%m')
    .replace(/DD/gi, '%d')
    .replace(/HH24/gi, '%H')
    .replace(/HH12/gi, '%h')
    .replace(/MI/gi, '%i')
    .replace(/SS/gi, '%s');
}

function convertDateFormatCalls(
  sql: string,
  fromDialect: SqlDialectKind,
  toDialect: SqlDialectKind,
  changes: string[],
): string {
  if (fromDialect === 'mysql' && (toDialect === 'postgresql' || toDialect === 'oracle')) {
    return sql.replace(
      /\bDATE_FORMAT\s*\(\s*([^,()]+?)\s*,\s*'([^']*)'\s*\)/gi,
      (_m, expr: string, fmt: string) => {
        changes.push('DATE_FORMAT → TO_CHAR');
        return `TO_CHAR(${expr.trim()}, '${convertMysqlDateFmtToPgOracle(fmt)}')`;
      },
    );
  }
  if ((fromDialect === 'postgresql' || fromDialect === 'oracle') && toDialect === 'mysql') {
    return sql.replace(
      /\bTO_CHAR\s*\(\s*([^,()]+?)\s*,\s*'([^']*)'\s*\)/gi,
      (_m, expr: string, fmt: string) => {
        changes.push('TO_CHAR → DATE_FORMAT');
        return `DATE_FORMAT(${expr.trim()}, '${convertPgOracleDateFmtToMysql(fmt)}')`;
      },
    );
  }
  return sql;
}

function convertGroupConcatCalls(
  sql: string,
  fromDialect: SqlDialectKind,
  toDialect: SqlDialectKind,
  changes: string[],
): string {
  if (fromDialect === 'mysql') {
    return sql.replace(
      /\bGROUP_CONCAT\s*\(\s*([^()]+?)(?:\s+SEPARATOR\s+('[^']*'))?\s*\)/gi,
      (_m, expr: string, sep?: string) => {
        const delim = sep || "','";
        if (toDialect === 'postgresql') {
          changes.push('GROUP_CONCAT → STRING_AGG');
          return `STRING_AGG((${expr.trim()})::text, ${delim})`;
        }
        changes.push('GROUP_CONCAT → LISTAGG');
        return `LISTAGG(${expr.trim()}, ${delim}) WITHIN GROUP (ORDER BY ${expr.trim()})`;
      },
    );
  }
  if (fromDialect === 'postgresql' && toDialect === 'mysql') {
    return sql.replace(
      /\bSTRING_AGG\s*\(\s*([^,()]+?)\s*,\s*('[^']*')\s*\)/gi,
      (_m, expr: string, sep: string) => {
        changes.push('STRING_AGG → GROUP_CONCAT');
        return `GROUP_CONCAT(${expr.trim()} SEPARATOR ${sep})`;
      },
    );
  }
  if (fromDialect === 'postgresql' && toDialect === 'oracle') {
    return sql.replace(
      /\bSTRING_AGG\s*\(\s*([^,()]+?)\s*,\s*('[^']*')\s*\)/gi,
      (_m, expr: string, sep: string) => {
        changes.push('STRING_AGG → LISTAGG');
        return `LISTAGG(${expr.trim()}, ${sep}) WITHIN GROUP (ORDER BY ${expr.trim()})`;
      },
    );
  }
  if (fromDialect === 'oracle') {
    return sql.replace(
      /\bLISTAGG\s*\(\s*([^,()]+?)\s*,\s*('[^']*')\s*\)\s*WITHIN\s+GROUP\s*\([^)]*\)/gi,
      (_m, expr: string, sep: string) => {
        if (toDialect === 'mysql') {
          changes.push('LISTAGG → GROUP_CONCAT');
          return `GROUP_CONCAT(${expr.trim()} SEPARATOR ${sep})`;
        }
        changes.push('LISTAGG → STRING_AGG');
        return `STRING_AGG(${expr.trim()}, ${sep})`;
      },
    );
  }
  return sql;
}

/**
 * Converts common SQL dialect constructs between MySQL, PostgreSQL, and Oracle:
 * - Identifier quotes (`` ` `` ↔ `"`)
 * - Pagination (`LIMIT offset, count` ↔ `LIMIT count OFFSET offset` ↔ `OFFSET ... ROWS FETCH NEXT ... ROWS ONLY`)
 * - Functions (`IFNULL` ↔ `COALESCE` ↔ `NVL`, `NOW()` ↔ `CURRENT_TIMESTAMP` ↔ `SYSDATE`, `DATE_FORMAT` ↔ `TO_CHAR`, `GROUP_CONCAT` ↔ `STRING_AGG` ↔ `LISTAGG`, `IF(c,a,b)` → `CASE WHEN`)
 * - Auto-increment & DDL types (`AUTO_INCREMENT` ↔ `BIGSERIAL`/`SERIAL` ↔ `GENERATED BY DEFAULT AS IDENTITY`, `DATETIME`, `TINYINT(1)`, `VARCHAR2`, `CLOB`)
 */
export function convertSqlDialect(
  sql: string,
  sourceDialectInput: string,
  targetDialectInput: string,
): DialectConvertResult {
  const sourceDialect = normalizeSqlDialect(sourceDialectInput);
  const targetDialect = normalizeSqlDialect(targetDialectInput);
  if (!sql || sourceDialect === targetDialect) {
    return { sql, sourceDialect, targetDialect, changes: [] };
  }

  const changesSet = new Set<string>();
  const addChange = (label: string) => changesSet.add(label);

  // Step 1: Segment SQL so string literals and comments are never corrupted
  const segs = segmentSqlPreservingStrings(sql, sourceDialect === 'mysql');

  // Step 2: Convert quoted identifiers (` <-> ")
  for (const seg of segs) {
    if (seg.kind !== 'quoted') continue;
    if (sourceDialect === 'mysql' && targetDialect !== 'mysql' && seg.text.startsWith('`')) {
      const inner = seg.text.slice(1, -1).replace(/``/g, '`').replace(/"/g, '""');
      seg.text = `"${inner}"`;
      addChange('反引号标识符 → 双引号标识符');
    } else if (sourceDialect !== 'mysql' && targetDialect === 'mysql' && seg.text.startsWith('"')) {
      const inner = seg.text.slice(1, -1).replace(/""/g, '"').replace(/`/g, '``');
      seg.text = `\`${inner}\``;
      addChange('双引号标识符 → 反引号标识符');
    }
  }

  // Step 3: Transform code segments only
  const transformCode = (code: string): string => {
    let out = code;

    // 3a. Null-coalescing functions
    if (targetDialect === 'postgresql') {
      if (/\b(?:IFNULL|NVL)\s*\(/i.test(out)) {
        out = out.replace(/\b(?:IFNULL|NVL)\s*\(/gi, 'COALESCE(');
        addChange('IFNULL/NVL → COALESCE');
      }
    } else if (targetDialect === 'oracle') {
      if (/\bIFNULL\s*\(/i.test(out)) {
        out = out.replace(/\bIFNULL\s*\(/gi, 'NVL(');
        addChange('IFNULL → NVL');
      }
    } else if (targetDialect === 'mysql') {
      if (/\bNVL\s*\(/i.test(out)) {
        out = out.replace(/\bNVL\s*\(/gi, 'IFNULL(');
        addChange('NVL → IFNULL');
      }
    }

    // 3b. Current timestamp functions
    if (sourceDialect === 'mysql' && targetDialect === 'oracle') {
      if (/\bNOW\s*\(\s*\)/i.test(out)) {
        out = out.replace(/\bNOW\s*\(\s*\)/gi, 'SYSDATE');
        addChange('NOW() → SYSDATE');
      }
    } else if (sourceDialect === 'mysql' && targetDialect === 'postgresql') {
      if (/\bNOW\s*\(\s*\)/i.test(out)) {
        out = out.replace(/\bNOW\s*\(\s*\)/gi, 'CURRENT_TIMESTAMP');
        addChange('NOW() → CURRENT_TIMESTAMP');
      }
    } else if (sourceDialect === 'oracle' && targetDialect === 'mysql') {
      if (/\bSYS(?:DATE|TIMESTAMP)\b/i.test(out)) {
        out = out.replace(/\bSYS(?:DATE|TIMESTAMP)\b/gi, 'NOW()');
        addChange('SYSDATE → NOW()');
      }
    } else if (sourceDialect === 'oracle' && targetDialect === 'postgresql') {
      if (/\bSYS(?:DATE|TIMESTAMP)\b/i.test(out)) {
        out = out.replace(/\bSYS(?:DATE|TIMESTAMP)\b/gi, 'CURRENT_TIMESTAMP');
        addChange('SYSDATE → CURRENT_TIMESTAMP');
      }
    } else if (sourceDialect === 'postgresql' && targetDialect === 'oracle') {
      if (/\b(?:NOW\s*\(\s*\)|CURRENT_TIMESTAMP)\b/i.test(out)) {
        out = out.replace(/\b(?:NOW\s*\(\s*\)|CURRENT_TIMESTAMP)\b/gi, 'SYSTIMESTAMP');
        addChange('CURRENT_TIMESTAMP → SYSTIMESTAMP');
      }
    }

    // 3c. MySQL IF(cond, a, b) -> CASE WHEN cond THEN a ELSE b END
    if (sourceDialect === 'mysql' && targetDialect !== 'mysql') {
      out = out.replace(
        /\bIF\s*\(\s*([^,()]+?)\s*,\s*([^,()]+?)\s*,\s*([^()]+?)\s*\)/gi,
        (_m, cond: string, tVal: string, fVal: string) => {
          addChange('IF() → CASE WHEN');
          return `CASE WHEN ${cond.trim()} THEN ${tVal.trim()} ELSE ${fVal.trim()} END`;
        },
      );
    }

    // 3d. Pagination conversions
    if (sourceDialect === 'mysql' && targetDialect === 'postgresql') {
      out = out.replace(
        /\bLIMIT\s+(\d+)\s*,\s*(\d+)\b/gi,
        (_m, offset: string, count: string) => {
          addChange('LIMIT offset, count → LIMIT count OFFSET offset');
          return `LIMIT ${count} OFFSET ${offset}`;
        },
      );
    } else if ((sourceDialect === 'mysql' || sourceDialect === 'postgresql') && targetDialect === 'oracle') {
      // `LIMIT offset, count`
      out = out.replace(
        /\bLIMIT\s+(\d+)\s*,\s*(\d+)\b/gi,
        (_m, offset: string, count: string) => {
          addChange('LIMIT offset, count → OFFSET ... FETCH NEXT');
          return `OFFSET ${offset} ROWS FETCH NEXT ${count} ROWS ONLY`;
        },
      );
      // `LIMIT count OFFSET offset`
      out = out.replace(
        /\bLIMIT\s+(\d+)\s+OFFSET\s+(\d+)\b/gi,
        (_m, count: string, offset: string) => {
          addChange('LIMIT ... OFFSET ... → OFFSET ... FETCH NEXT');
          return `OFFSET ${offset} ROWS FETCH NEXT ${count} ROWS ONLY`;
        },
      );
      // `LIMIT count`
      out = out.replace(
        /\bLIMIT\s+(\d+)\b/gi,
        (_m, count: string) => {
          addChange('LIMIT → FETCH FIRST ... ROWS ONLY');
          return `FETCH FIRST ${count} ROWS ONLY`;
        },
      );
    } else if (sourceDialect === 'oracle' && (targetDialect === 'mysql' || targetDialect === 'postgresql')) {
      out = out.replace(
        /\bOFFSET\s+(\d+)\s+ROWS?\s+FETCH\s+(?:FIRST|NEXT)\s+(\d+)\s+ROWS?\s+ONLY\b/gi,
        (_m, offset: string, count: string) => {
          addChange('OFFSET ... FETCH NEXT → LIMIT ... OFFSET ...');
          return `LIMIT ${count} OFFSET ${offset}`;
        },
      );
      out = out.replace(
        /\bFETCH\s+(?:FIRST|NEXT)\s+(\d+)\s+ROWS?\s+ONLY\b/gi,
        (_m, count: string) => {
          addChange('FETCH FIRST → LIMIT');
          return `LIMIT ${count}`;
        },
      );
      if (/\bFROM\s+DUAL\b/i.test(out)) {
        out = out.replace(/\s+\bFROM\s+DUAL\b/gi, '');
        addChange('移除 FROM DUAL');
      }
    }

    // 3e. Auto-increment & DDL types
    if (sourceDialect === 'mysql' && targetDialect === 'postgresql') {
      out = out.replace(
        /\bBIGINT(?:\s*\(\d+\))?(?:\s+UNSIGNED)?(?:\s+NOT\s+NULL)?\s+AUTO_INCREMENT\b/gi,
        () => {
          addChange('BIGINT AUTO_INCREMENT → BIGSERIAL');
          return 'BIGSERIAL';
        },
      );
      out = out.replace(
        /\bINT(?:EGER)?(?:\s*\(\d+\))?(?:\s+UNSIGNED)?(?:\s+NOT\s+NULL)?\s+AUTO_INCREMENT\b/gi,
        () => {
          addChange('INT AUTO_INCREMENT → SERIAL');
          return 'SERIAL';
        },
      );
      if (/\bAUTO_INCREMENT\b/i.test(out)) {
        out = out.replace(/\bAUTO_INCREMENT\b/gi, 'GENERATED BY DEFAULT AS IDENTITY');
        addChange('AUTO_INCREMENT → GENERATED BY DEFAULT AS IDENTITY');
      }
      if (/\bTINYINT\s*\(\s*1\s*\)/i.test(out)) {
        out = out.replace(/\bTINYINT\s*\(\s*1\s*\)/gi, 'BOOLEAN');
        addChange('TINYINT(1) → BOOLEAN');
      }
      if (/\bDATETIME\b/i.test(out)) {
        out = out.replace(/\bDATETIME\b/gi, 'TIMESTAMP');
        addChange('DATETIME → TIMESTAMP');
      }
      if (/\b(?:MEDIUMTEXT|LONGTEXT)\b/i.test(out)) {
        out = out.replace(/\b(?:MEDIUMTEXT|LONGTEXT)\b/gi, 'TEXT');
        addChange('LONGTEXT → TEXT');
      }
    } else if (sourceDialect === 'mysql' && targetDialect === 'oracle') {
      out = out.replace(
        /\bBIGINT(?:\s*\(\d+\))?(?:\s+UNSIGNED)?(\s+NOT\s+NULL)?\s+AUTO_INCREMENT\b/gi,
        (_m, nn?: string) => {
          addChange('BIGINT AUTO_INCREMENT → NUMBER(19) GENERATED BY DEFAULT AS IDENTITY');
          return `NUMBER(19) GENERATED BY DEFAULT AS IDENTITY${nn || ''}`;
        },
      );
      out = out.replace(
        /\bINT(?:EGER)?(?:\s*\(\d+\))?(?:\s+UNSIGNED)?(\s+NOT\s+NULL)?\s+AUTO_INCREMENT\b/gi,
        (_m, nn?: string) => {
          addChange('INT AUTO_INCREMENT → NUMBER(10) GENERATED BY DEFAULT AS IDENTITY');
          return `NUMBER(10) GENERATED BY DEFAULT AS IDENTITY${nn || ''}`;
        },
      );
      if (/\bAUTO_INCREMENT\b/i.test(out)) {
        out = out.replace(/\bAUTO_INCREMENT\b/gi, 'GENERATED BY DEFAULT AS IDENTITY');
        addChange('AUTO_INCREMENT → GENERATED BY DEFAULT AS IDENTITY');
      }
      if (/\bVARCHAR\s*\(/i.test(out)) {
        out = out.replace(/\bVARCHAR\s*\(/gi, 'VARCHAR2(');
        addChange('VARCHAR → VARCHAR2');
      }
      if (/\bDATETIME\b/i.test(out)) {
        out = out.replace(/\bDATETIME\b/gi, 'TIMESTAMP');
        addChange('DATETIME → TIMESTAMP');
      }
      if (/\b(?:TEXT|MEDIUMTEXT|LONGTEXT)\b/i.test(out)) {
        out = out.replace(/\b(?:TEXT|MEDIUMTEXT|LONGTEXT)\b/gi, 'CLOB');
        addChange('TEXT → CLOB');
      }
      if (/\bTINYINT\s*\(\s*1\s*\)/i.test(out)) {
        out = out.replace(/\bTINYINT\s*\(\s*1\s*\)/gi, 'NUMBER(1)');
        addChange('TINYINT(1) → NUMBER(1)');
      }
    } else if (sourceDialect === 'postgresql' && targetDialect === 'mysql') {
      if (/\bBIGSERIAL\b/i.test(out)) {
        out = out.replace(/\bBIGSERIAL\b/gi, 'BIGINT NOT NULL AUTO_INCREMENT');
        addChange('BIGSERIAL → BIGINT AUTO_INCREMENT');
      }
      if (/\bSERIAL\b/i.test(out)) {
        out = out.replace(/\bSERIAL\b/gi, 'INT NOT NULL AUTO_INCREMENT');
        addChange('SERIAL → INT AUTO_INCREMENT');
      }
      if (/\bGENERATED\s+(?:BY\s+DEFAULT|ALWAYS)\s+AS\s+IDENTITY\b/i.test(out)) {
        out = out.replace(/\bGENERATED\s+(?:BY\s+DEFAULT|ALWAYS)\s+AS\s+IDENTITY\b/gi, 'AUTO_INCREMENT');
        addChange('AS IDENTITY → AUTO_INCREMENT');
      }
      if (/\bILIKE\b/i.test(out)) {
        out = out.replace(/\bILIKE\b/gi, 'LIKE');
        addChange('ILIKE → LIKE');
      }
    } else if (sourceDialect === 'postgresql' && targetDialect === 'oracle') {
      if (/\bBIGSERIAL\b/i.test(out)) {
        out = out.replace(/\bBIGSERIAL\b/gi, 'NUMBER(19) GENERATED BY DEFAULT AS IDENTITY');
        addChange('BIGSERIAL → NUMBER(19) AS IDENTITY');
      }
      if (/\bSERIAL\b/i.test(out)) {
        out = out.replace(/\bSERIAL\b/gi, 'NUMBER(10) GENERATED BY DEFAULT AS IDENTITY');
        addChange('SERIAL → NUMBER(10) AS IDENTITY');
      }
      if (/\bVARCHAR\s*\(/i.test(out)) {
        out = out.replace(/\bVARCHAR\s*\(/gi, 'VARCHAR2(');
        addChange('VARCHAR → VARCHAR2');
      }
      if (/\bTEXT\b/i.test(out)) {
        out = out.replace(/\bTEXT\b/gi, 'CLOB');
        addChange('TEXT → CLOB');
      }
    } else if (sourceDialect === 'oracle' && targetDialect === 'mysql') {
      if (/\bGENERATED\s+(?:BY\s+DEFAULT|ALWAYS)\s+AS\s+IDENTITY\b/i.test(out)) {
        out = out.replace(/\bGENERATED\s+(?:BY\s+DEFAULT|ALWAYS)\s+AS\s+IDENTITY\b/gi, 'AUTO_INCREMENT');
        addChange('AS IDENTITY → AUTO_INCREMENT');
      }
      if (/\bVARCHAR2\s*\(/i.test(out)) {
        out = out.replace(/\bVARCHAR2\s*\(/gi, 'VARCHAR(');
        addChange('VARCHAR2 → VARCHAR');
      }
      if (/\bCLOB\b/i.test(out)) {
        out = out.replace(/\bCLOB\b/gi, 'LONGTEXT');
        addChange('CLOB → LONGTEXT');
      }
    } else if (sourceDialect === 'oracle' && targetDialect === 'postgresql') {
      if (/\bVARCHAR2\s*\(/i.test(out)) {
        out = out.replace(/\bVARCHAR2\s*\(/gi, 'VARCHAR(');
        addChange('VARCHAR2 → VARCHAR');
      }
      if (/\bCLOB\b/i.test(out)) {
        out = out.replace(/\bCLOB\b/gi, 'TEXT');
        addChange('CLOB → TEXT');
      }
    }

    return out;
  };

  let combined = segs.map((s) => (s.kind === 'code' ? transformCode(s.text) : s.text)).join('');

  // Step 4: Whole-call regexes that legitimately inspect a quoted format/separator argument
  const fmtChanges: string[] = [];
  combined = convertDateFormatCalls(combined, sourceDialect, targetDialect, fmtChanges);
  combined = convertGroupConcatCalls(combined, sourceDialect, targetDialect, fmtChanges);
  for (const c of fmtChanges) addChange(c);

  return {
    sql: combined,
    sourceDialect,
    targetDialect,
    changes: Array.from(changesSet),
  };
}

// ==================== 2f. Extended DataGrip Refactorings ====================

function applyTextEdits(sql: string, edits: SqlTextEdit[]): string {
  const sorted = [...edits].sort((a, b) => b.from - a.from || b.to - a.to);
  let out = sql;
  for (const e of sorted) {
    out = out.slice(0, e.from) + e.insert + out.slice(e.to);
  }
  return out;
}

/**
 * Qualifies all unqualified column references in the active statement using their
 * table aliases (or table names if unaliased).
 */
export function qualifyAllColumns(
  sql: string,
  cursorOffset: number,
  schemaColumns?: Record<string, string[]>,
  engineKey?: string,
): QualifyColumnsResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const toks = active.tokens;
  const ctx = extractStatementContext(toks);
  const topBindings = ctx.bindings.filter((b) => b.depth === 0 && !b.isSubquery);
  if (topBindings.length === 0) return null;

  const schemaLookup = buildSchemaLookup(schemaColumns);
  const tableOrAliasOffsets = new Set<number>();
  for (const b of ctx.bindings) {
    tableOrAliasOffsets.add(b.tableFrom);
    if (b.aliasFrom !== null) tableOrAliasOffsets.add(b.aliasFrom);
  }

  const edits: SqlTextEdit[] = [];
  let clause: 'NONE' | 'SELECT' | 'FROM' | 'ON' | 'WHERE' | 'GROUP' | 'HAVING' | 'ORDER' | 'SET' = 'NONE';
  let depth = 0;
  let usingDepth = -1;

  for (let i = 0; i < toks.length; i += 1) {
    const tok = toks[i];
    if (tok.kind === 'lparen') {
      const prev = i > 0 ? toks[i - 1] : null;
      depth += 1;
      if (prev?.kind === 'word' && prev.upper === 'USING') usingDepth = depth;
      continue;
    }
    if (tok.kind === 'rparen') {
      if (depth === usingDepth) usingDepth = -1;
      if (depth > 0) depth -= 1;
      continue;
    }
    if (depth === 0 && tok.kind === 'word') {
      if (tok.upper === 'SELECT') {
        clause = 'SELECT';
        continue;
      }
      if (tok.upper === 'FROM') {
        clause = 'FROM';
        continue;
      }
      if (tok.upper === 'ON') {
        clause = 'ON';
        continue;
      }
      if (tok.upper === 'WHERE') {
        clause = 'WHERE';
        continue;
      }
      if (tok.upper === 'SET') {
        clause = 'SET';
        continue;
      }
      if (tok.upper === 'GROUP') {
        clause = 'GROUP';
        continue;
      }
      if (tok.upper === 'HAVING') {
        clause = 'HAVING';
        continue;
      }
      if (tok.upper === 'ORDER') {
        clause = 'ORDER';
        continue;
      }
      if (tok.upper === 'LIMIT' || tok.upper === 'OFFSET' || tok.upper === 'FETCH') {
        clause = 'NONE';
        continue;
      }
      if (
        tok.upper === 'JOIN' ||
        tok.upper === 'LEFT' ||
        tok.upper === 'RIGHT' ||
        tok.upper === 'INNER' ||
        tok.upper === 'FULL' ||
        tok.upper === 'CROSS'
      ) {
        clause = 'FROM';
        continue;
      }
    }

    if (depth !== 0) continue;
    if (usingDepth >= 0) continue;
    if (clause === 'NONE' || clause === 'FROM') continue;
    if (tok.kind !== 'word' && tok.kind !== 'quoted') continue;
    if (tableOrAliasOffsets.has(tok.from)) continue;

    const prev = i > 0 ? toks[i - 1] : null;
    const next = i + 1 < toks.length ? toks[i + 1] : null;
    if (prev?.kind === 'dot' || next?.kind === 'dot' || next?.kind === 'lparen') continue;
    if (prev?.kind === 'word' && prev.upper === 'AS') continue;
    if (prev?.kind === 'op' && prev.text === '::') continue;
    if (tok.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(tok.upper)) continue;

    // Skip bare alias in SELECT list
    if (
      clause === 'SELECT' &&
      prev &&
      (prev.kind === 'word' || prev.kind === 'quoted' || prev.kind === 'rparen' || prev.kind === 'number' || prev.kind === 'string') &&
      !(prev.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(prev.upper)) &&
      (!next || next.kind === 'comma' || (next.kind === 'word' && next.upper === 'FROM'))
    ) {
      continue;
    }

    const colName = unquoteIdent(tok.text);
    const lowCol = colName.toLowerCase();
    if (
      (clause === 'GROUP' || clause === 'ORDER' || clause === 'HAVING') &&
      ctx.selectAliasesLower.has(lowCol)
    ) {
      continue;
    }

    let chosenQualifier: string | null = null;
    if (schemaLookup.hasSchema) {
      const owners: string[] = [];
      for (const b of topBindings) {
        const qualLow = b.schemaName ? `${b.schemaName}.${b.tableName}`.toLowerCase() : b.tableName.toLowerCase();
        const colSet =
          schemaLookup.colsByTableLower.get(qualLow) ??
          schemaLookup.colsByTableLower.get(b.tableName.toLowerCase());
        if (colSet && colSet.has(lowCol)) {
          owners.push(b.alias || b.tableName);
        }
      }
      if (owners.length === 1) {
        chosenQualifier = owners[0];
      }
    } else if (topBindings.length === 1) {
      chosenQualifier = topBindings[0].alias || topBindings[0].tableName;
    }

    if (chosenQualifier) {
      edits.push({ from: tok.from, to: tok.from, insert: `${chosenQualifier}.` });
    }
  }

  if (edits.length === 0) return null;
  return {
    sql: applyTextEdits(sql, edits),
    edits,
    count: edits.length,
  };
}

/**
 * Removes redundant `alias.` / `table.` qualifiers when the column belongs uniquely
 * to a single table in the active statement (or the statement only references one table).
 */
export function unqualifyRedundantColumns(
  sql: string,
  cursorOffset: number,
  schemaColumns?: Record<string, string[]>,
  engineKey?: string,
): QualifyColumnsResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const toks = active.tokens;
  const ctx = extractStatementContext(toks);
  const topBindings = ctx.bindings.filter((b) => b.depth === 0 && !b.isSubquery);
  if (topBindings.length === 0) return null;

  const schemaLookup = buildSchemaLookup(schemaColumns);
  const knownQualifiers = new Set<string>();
  for (const b of topBindings) {
    knownQualifiers.add(b.tableName.toLowerCase());
    if (b.alias) knownQualifiers.add(b.alias.toLowerCase());
  }

  const edits: SqlTextEdit[] = [];
  let depth = 0;

  for (let i = 0; i < toks.length - 2; i += 1) {
    const left = toks[i];
    if (left.kind === 'lparen') {
      depth += 1;
      continue;
    }
    if (left.kind === 'rparen') {
      if (depth > 0) depth -= 1;
      continue;
    }
    if (depth !== 0) continue;

    const dot = toks[i + 1];
    const right = toks[i + 2];
    if (
      (left.kind !== 'word' && left.kind !== 'quoted') ||
      dot.kind !== 'dot' ||
      (right.kind !== 'word' && right.kind !== 'quoted')
    ) {
      continue;
    }
    // Skip `schema.table` after FROM/JOIN/UPDATE/INTO and skip `schema.fn()`
    const prev = i > 0 ? toks[i - 1] : null;
    if (
      prev?.kind === 'word' &&
      (prev.upper === 'FROM' ||
        prev.upper === 'JOIN' ||
        prev.upper === 'UPDATE' ||
        prev.upper === 'INTO' ||
        prev.upper === 'TABLE')
    ) {
      continue;
    }
    if (toks[i + 3]?.kind === 'lparen') continue;

    const leftLow = unquoteIdent(left.text).toLowerCase();
    if (!knownQualifiers.has(leftLow)) continue;

    let isRedundant = topBindings.length === 1;
    if (!isRedundant && schemaLookup.hasSchema) {
      const colLow = unquoteIdent(right.text).toLowerCase();
      let matchCount = 0;
      let allHaveSchema = true;
      for (const b of topBindings) {
        const qualLow = b.schemaName ? `${b.schemaName}.${b.tableName}`.toLowerCase() : b.tableName.toLowerCase();
        const colSet =
          schemaLookup.colsByTableLower.get(qualLow) ??
          schemaLookup.colsByTableLower.get(b.tableName.toLowerCase());
        if (!colSet || colSet.size === 0) {
          allHaveSchema = false;
          break;
        }
        if (colSet.has(colLow)) matchCount += 1;
      }
      if (allHaveSchema && matchCount === 1) {
        isRedundant = true;
      }
    }

    if (isRedundant) {
      edits.push({ from: left.from, to: right.from, insert: '' });
    }
  }

  if (edits.length === 0) return null;
  return {
    sql: applyTextEdits(sql, edits),
    edits,
    count: edits.length,
  };
}

/**
 * Converts implicit comma joins (`FROM a, b WHERE a.id = b.a_id AND ...`) into
 * explicit `INNER JOIN ... ON ...` syntax, lifting matching equi-join predicates
 * out of the WHERE clause when available.
 */
export function convertCommaJoinToInnerJoin(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): CommaJoinConvertResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const toks = active.tokens;
  let depth = 0;
  let fromIdx = -1;
  let fromEndIdx = toks.length;
  let whereIdx = -1;
  let whereEndIdx = toks.length;

  const AFTER_FROM_WORDS = new Set([
    'WHERE',
    'GROUP',
    'HAVING',
    'ORDER',
    'LIMIT',
    'OFFSET',
    'FETCH',
    'UNION',
    'INTERSECT',
    'EXCEPT',
    'WINDOW',
    'FOR',
    'RETURNING',
  ]);
  const AFTER_WHERE_WORDS = new Set([
    'GROUP',
    'HAVING',
    'ORDER',
    'LIMIT',
    'OFFSET',
    'FETCH',
    'UNION',
    'INTERSECT',
    'EXCEPT',
    'WINDOW',
    'FOR',
    'RETURNING',
  ]);

  for (let i = 0; i < toks.length; i += 1) {
    const t = toks[i];
    if (t.kind === 'lparen') {
      depth += 1;
      continue;
    }
    if (t.kind === 'rparen') {
      if (depth > 0) depth -= 1;
      continue;
    }
    if (depth !== 0 || t.kind !== 'word') continue;

    if (fromIdx < 0 && t.upper === 'FROM') {
      fromIdx = i;
      continue;
    }
    if (fromIdx >= 0 && fromEndIdx === toks.length && AFTER_FROM_WORDS.has(t.upper)) {
      fromEndIdx = i;
      if (t.upper === 'WHERE') {
        whereIdx = i;
      }
      continue;
    }
    if (whereIdx >= 0 && whereEndIdx === toks.length && AFTER_WHERE_WORDS.has(t.upper)) {
      whereEndIdx = i;
    }
  }

  if (fromIdx < 0 || fromEndIdx <= fromIdx + 1) return null;

  const fromTokens = toks.slice(fromIdx + 1, fromEndIdx);
  const commaParts = splitTopLevelCommas(fromTokens);
  if (commaParts.length < 2) return null;

  // Identify qualifier (alias or table name) for each comma-joined table entry
  const tableItems = commaParts.map((part) => {
    const rawText = sql.slice(part[0].from, part[part.length - 1].to).trim();
    const last = part[part.length - 1];
    const qual = unquoteIdent(last.text).toLowerCase();
    return { rawText, qual };
  });

  // Extract top-level AND conjuncts from WHERE clause (only if no top-level OR exists)
  interface WhereConjunct {
    text: string;
    quals: Set<string>;
    used: boolean;
  }
  const conjuncts: WhereConjunct[] = [];
  let canSplitWhere = false;

  if (whereIdx >= 0 && whereEndIdx > whereIdx + 1) {
    const whereToks = toks.slice(whereIdx + 1, whereEndIdx);
    let hasTopOr = false;
    let wd = 0;
    const groups: SqlToken[][] = [];
    let cur: SqlToken[] = [];
    for (const wt of whereToks) {
      if (wt.kind === 'lparen') wd += 1;
      else if (wt.kind === 'rparen' && wd > 0) wd -= 1;
      if (wd === 0 && wt.kind === 'word' && wt.upper === 'OR') {
        hasTopOr = true;
        break;
      }
      if (wd === 0 && wt.kind === 'word' && wt.upper === 'AND') {
        if (cur.length > 0) groups.push(cur);
        cur = [];
        continue;
      }
      cur.push(wt);
    }
    if (cur.length > 0) groups.push(cur);

    if (!hasTopOr && groups.length > 0) {
      canSplitWhere = true;
      for (const grp of groups) {
        const quals = new Set<string>();
        for (let k = 0; k < grp.length - 2; k += 1) {
          if (
            (grp[k].kind === 'word' || grp[k].kind === 'quoted') &&
            grp[k + 1].kind === 'dot' &&
            (grp[k + 2].kind === 'word' || grp[k + 2].kind === 'quoted')
          ) {
            quals.add(unquoteIdent(grp[k].text).toLowerCase());
          }
        }
        conjuncts.push({
          text: sql.slice(grp[0].from, grp[grp.length - 1].to).trim(),
          quals,
          used: false,
        });
      }
    }
  }

  // Build explicit FROM ... INNER JOIN ... ON ...
  const seenQuals = new Set<string>([tableItems[0].qual]);
  const lines: string[] = [`FROM ${tableItems[0].rawText}`];

  for (let idx = 1; idx < tableItems.length; idx += 1) {
    const item = tableItems[idx];
    const matchedPreds: string[] = [];
    if (canSplitWhere) {
      for (const c of conjuncts) {
        if (c.used) continue;
        if (c.quals.size >= 2 && c.quals.has(item.qual)) {
          let allOtherSeen = true;
          for (const q of c.quals) {
            if (q !== item.qual && !seenQuals.has(q)) {
              allOtherSeen = false;
              break;
            }
          }
          if (allOtherSeen) {
            c.used = true;
            matchedPreds.push(c.text);
          }
        }
      }
    }
    seenQuals.add(item.qual);
    const onClause = matchedPreds.length > 0 ? matchedPreds.join(' AND ') : '1 = 1';
    lines.push(`INNER JOIN ${item.rawText} ON ${onClause}`);
  }

  const replaceFrom = toks[fromIdx].from;
  let replaceTo = toks[fromEndIdx - 1].to;
  let replacement = lines.join('\n');

  if (whereIdx >= 0 && canSplitWhere && conjuncts.some((c) => c.used)) {
    replaceTo = toks[whereEndIdx - 1].to;
    const remaining = conjuncts.filter((c) => !c.used).map((c) => c.text);
    if (remaining.length > 0) {
      replacement += `\nWHERE ${remaining.join(' AND ')}`;
    }
  }

  const edits: SqlTextEdit[] = [{ from: replaceFrom, to: replaceTo, insert: replacement }];
  return {
    sql: applyTextEdits(sql, edits),
    edits,
    joinedTables: tableItems.length,
  };
}

interface ParsedSimpleInsert {
  stmt: TokenStatement;
  tableKey: string;
  tableDisplay: string;
  colsKey: string;
  colsDisplay: string | null;
  tuples: string[];
  hasTrailingSemi: boolean;
}

function parseSimpleValuesInsert(sql: string, stmt: TokenStatement): ParsedSimpleInsert | null {
  const toks = stmt.tokens;
  if (toks.length < 5) return null;
  if (toks[0].kind !== 'word' || toks[0].upper !== 'INSERT') return null;
  let c = 1;
  if (toks[c]?.kind === 'word' && toks[c].upper === 'INTO') c += 1;
  const tblStart = toks[c];
  if (!tblStart || (tblStart.kind !== 'word' && tblStart.kind !== 'quoted')) return null;
  let tblEnd = tblStart;
  c += 1;
  while (
    c + 1 < toks.length &&
    toks[c].kind === 'dot' &&
    (toks[c + 1].kind === 'word' || toks[c + 1].kind === 'quoted')
  ) {
    tblEnd = toks[c + 1];
    c += 2;
  }
  const tableDisplay = sql.slice(tblStart.from, tblEnd.to).trim();
  const tableKey = tableDisplay
    .split('.')
    .map((p) => unquoteIdent(p).toLowerCase())
    .join('.');

  let colsKey = '';
  let colsDisplay: string | null = null;
  if (toks[c]?.kind === 'lparen') {
    const closeCols = findMatchingRparen(toks, c);
    if (closeCols < 0) return null;
    colsDisplay = sql.slice(toks[c].from, toks[closeCols].to).trim();
    const colNames = toks
      .slice(c + 1, closeCols)
      .filter((t) => t.kind === 'word' || t.kind === 'quoted')
      .map((t) => unquoteIdent(t.text).toLowerCase());
    colsKey = colNames.join(',');
    c = closeCols + 1;
  }

  if (toks[c]?.kind !== 'word' || (toks[c].upper !== 'VALUES' && toks[c].upper !== 'VALUE')) {
    return null;
  }
  c += 1;

  const tuples: string[] = [];
  while (c < toks.length) {
    if (toks[c]?.kind !== 'lparen') return null;
    const closeTuple = findMatchingRparen(toks, c);
    if (closeTuple < 0) return null;
    tuples.push(sql.slice(toks[c].from, toks[closeTuple].to).trim());
    c = closeTuple + 1;
    if (toks[c]?.kind === 'comma') {
      c += 1;
      continue;
    }
    break;
  }
  // Bail out if there are trailing ON DUPLICATE KEY / RETURNING clauses
  if (c < toks.length || tuples.length === 0) return null;

  const hasTrailingSemi = sql.slice(toks[toks.length - 1].to, stmt.to).includes(';');
  return {
    stmt,
    tableKey,
    tableDisplay,
    colsKey,
    colsDisplay,
    tuples,
    hasTrailingSemi,
  };
}

/**
 * Merges consecutive compatible `INSERT INTO <table> [(cols)] VALUES (...)` statements
 * around `cursorOffset` into a single multi-row `VALUES (...), (...)` statement.
 */
export function mergeConsecutiveInserts(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): MergeInsertsResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  if (stmts.length < 2) return null;

  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;
  const activeIdx = stmts.indexOf(active);
  if (activeIdx < 0) return null;

  const parsedAnchor = parseSimpleValuesInsert(sql, active);
  if (!parsedAnchor) return null;

  const group: ParsedSimpleInsert[] = [parsedAnchor];
  // Expand backward
  for (let i = activeIdx - 1; i >= 0; i -= 1) {
    const p = parseSimpleValuesInsert(sql, stmts[i]);
    if (!p || p.tableKey !== parsedAnchor.tableKey || p.colsKey !== parsedAnchor.colsKey) break;
    group.unshift(p);
  }
  // Expand forward
  for (let i = activeIdx + 1; i < stmts.length; i += 1) {
    const p = parseSimpleValuesInsert(sql, stmts[i]);
    if (!p || p.tableKey !== parsedAnchor.tableKey || p.colsKey !== parsedAnchor.colsKey) break;
    group.push(p);
  }

  if (group.length < 2) return null;

  const allTuples = group.flatMap((g) => g.tuples);
  const header = parsedAnchor.colsDisplay
    ? `INSERT INTO ${parsedAnchor.tableDisplay} ${parsedAnchor.colsDisplay} VALUES`
    : `INSERT INTO ${parsedAnchor.tableDisplay} VALUES`;
  const trailingSemi = group[group.length - 1].hasTrailingSemi ? ';' : '';
  const mergedSql = `${header}\n  ${allTuples.join(',\n  ')}${trailingSemi}`;

  const from = group[0].stmt.from;
  const to = group[group.length - 1].stmt.to;
  const edits: SqlTextEdit[] = [{ from, to, insert: mergedSql }];
  return {
    sql: applyTextEdits(sql, edits),
    edits,
    mergedCount: group.length,
    tableName: parsedAnchor.tableDisplay,
  };
}

/**
 * Wraps the active SELECT / WITH query in `SELECT COUNT(*) FROM (...) t`.
 */
export function wrapWithSelectCount(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): WrapSelectCountResult | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active || active.tokens.length === 0) return null;

  const head = active.tokens[0];
  if (head.kind !== 'word' || (head.upper !== 'SELECT' && head.upper !== 'WITH')) {
    return null;
  }

  const rawSlice = sql.slice(active.from, active.to);
  const hasSemi = rawSlice.trimEnd().endsWith(';');
  const innerClean = rawSlice.trim().replace(/;+\s*$/, '').trim();
  if (!innerClean) return null;

  const indented = innerClean
    .split('\n')
    .map((ln) => `  ${ln}`)
    .join('\n');
  const wrapped = `SELECT COUNT(*)\nFROM (\n${indented}\n) t${hasSemi ? ';' : ''}`;
  const edits: SqlTextEdit[] = [{ from: active.from, to: active.to, insert: wrapped }];
  return {
    sql: applyTextEdits(sql, edits),
    edits,
  };
}

/**
 * Detects a JSON string literal at `cursorOffset` (e.g. `'{"a":1,"b":[2,3]}'`)
 * and pretty-formats (or compacts if already pretty-formatted) the embedded JSON.
 */
export function formatEmbeddedJsonAtOffset(
  sql: string,
  cursorOffset: number,
  engineKey?: string,
): FormatEmbeddedJsonResult | null {
  const scan = scanSql(sql, engineKey);
  const strTok = scan.tokens.find(
    (t) =>
      t.kind === 'string' &&
      !t.unclosed &&
      cursorOffset >= t.from &&
      cursorOffset <= t.to,
  );
  if (!strTok) return null;

  const raw = strTok.text;
  let quoteOpen = "'";
  let quoteClose = "'";
  let innerRaw = '';

  if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) {
    innerRaw = raw.slice(1, -1).replace(/''/g, "'");
    if (usesBackslashEscapes(engineKey)) {
      innerRaw = innerRaw.replace(/\\'/g, "'");
    }
  } else if (raw.startsWith('$')) {
    const m = /^(\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$)([\s\S]*)\1$/.exec(raw);
    if (!m) return null;
    quoteOpen = m[1];
    quoteClose = m[1];
    innerRaw = m[2];
  } else {
    return null;
  }

  const trimmed = innerRaw.trim();
  if (!(trimmed.startsWith('{') || trimmed.startsWith('['))) return null;

  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return null;
  }

  const pretty = JSON.stringify(parsed, null, 2);
  const compact = JSON.stringify(parsed);
  const mode: 'pretty' | 'compact' = trimmed === pretty ? 'compact' : 'pretty';
  const targetJson = mode === 'pretty' ? pretty : compact;

  const escaped =
    quoteOpen === "'" ? targetJson.replace(/'/g, "''") : targetJson;
  const replacement = `${quoteOpen}${escaped}${quoteClose}`;
  const edits: SqlTextEdit[] = [{ from: strTok.from, to: strTok.to, insert: replacement }];
  return {
    sql: applyTextEdits(sql, edits),
    edits,
    formattedJson: targetJson,
    mode,
  };
}

/**
 * Resolves the database table or column symbol under `cursorOffset` for cross-DB
 * Find Usages (`Alt+F7`) and Safe Rename (`Shift+F6`).
 */
export function resolveDbSymbolAtOffset(
  sql: string,
  cursorOffset: number,
  schemaColumns?: Record<string, string[]>,
  engineKey?: string,
): SqlIntentionEventPayload | null {
  const scan = scanSql(sql, engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);
  if (!active) return null;

  const toks = active.tokens;
  const idx = toks.findIndex(
    (t) =>
      (t.kind === 'word' || t.kind === 'quoted') &&
      cursorOffset >= t.from &&
      cursorOffset <= t.to,
  );
  if (idx < 0) return null;

  const tok = toks[idx];
  if (tok.kind === 'word' && SQL_KEYWORDS_AND_LITERALS.has(tok.upper)) return null;
  const name = unquoteIdent(tok.text);
  if (!name) return null;
  const lowName = name.toLowerCase();

  const ctx = extractStatementContext(toks);
  const schemaLookup = buildSchemaLookup(schemaColumns);

  // 1. Qualified `alias.col` or `table.col`
  const prev = idx > 0 ? toks[idx - 1] : null;
  const prev2 = idx > 1 ? toks[idx - 2] : null;
  if (prev?.kind === 'dot' && prev2 && (prev2.kind === 'word' || prev2.kind === 'quoted')) {
    const qualName = unquoteIdent(prev2.text).toLowerCase();
    const binding = ctx.bindings.find(
      (b) =>
        (b.alias && b.alias.toLowerCase() === qualName) ||
        b.tableName.toLowerCase() === qualName,
    );
    if (binding && !binding.isSubquery && !binding.isCte) {
      const canonTbl =
        schemaLookup.tableKeyByLower.get(binding.tableName.toLowerCase()) ?? binding.tableName;
      return {
        objectName: `${canonTbl}.${name}`,
        objectKind: 'column',
        tableName: canonTbl,
        columnName: name,
      };
    }
  }

  // 2. Direct table binding at cursor
  const tableBinding = ctx.bindings.find(
    (b) => !b.isSubquery && !b.isCte && cursorOffset >= b.tableFrom && cursorOffset <= b.tableTo,
  );
  if (tableBinding) {
    const canonTbl =
      schemaLookup.tableKeyByLower.get(tableBinding.tableName.toLowerCase()) ??
      tableBinding.tableName;
    return {
      objectName: canonTbl,
      objectKind: 'table',
      tableName: canonTbl,
    };
  }

  // 3. Cursor on table alias -> map to its backing database table
  const aliasBinding = ctx.bindings.find(
    (b) => !b.isSubquery && !b.isCte && b.alias && b.alias.toLowerCase() === lowName,
  );
  if (aliasBinding) {
    const canonTbl =
      schemaLookup.tableKeyByLower.get(aliasBinding.tableName.toLowerCase()) ??
      aliasBinding.tableName;
    return {
      objectName: canonTbl,
      objectKind: 'table',
      tableName: canonTbl,
    };
  }

  // 4. Schema lookup for table name or column in referenced tables
  const schemaTable = schemaLookup.tableKeyByLower.get(lowName);
  if (schemaTable) {
    return {
      objectName: schemaTable,
      objectKind: 'table',
      tableName: schemaTable,
    };
  }

  for (const b of ctx.bindings) {
    if (b.isSubquery || b.isCte) continue;
    const canonTbl =
      schemaLookup.tableKeyByLower.get(b.tableName.toLowerCase()) ?? b.tableName;
    const colSet = schemaLookup.colsByTableLower.get(canonTbl.toLowerCase());
    if (colSet?.has(lowName)) {
      const ordered = schemaLookup.orderedColsByTableLower.get(canonTbl.toLowerCase()) ?? [];
      const canonCol = ordered.find((c) => c.toLowerCase() === lowCol(lowName)) ?? name;
      return {
        objectName: `${canonTbl}.${canonCol}`,
        objectKind: 'column',
        tableName: canonTbl,
        columnName: canonCol,
      };
    }
  }

  return {
    objectName: name,
    objectKind: 'symbol',
  };
}

function lowCol(s: string): string {
  return s.toLowerCase();
}

// ==================== 3. Unified Intention Actions Menu (Alt+Enter) ====================

export function getSqlIntentionActions(
  sql: string,
  cursorOffset: number,
  options: SqlDiagnosticOptions = {},
): SqlIntentionAction[] {
  if (!sql.trim()) return [];
  const actions: SqlIntentionAction[] = [];
  const currentDialect = normalizeSqlDialect(options.engineKey);

  const scan = scanSql(sql, options.engineKey);
  const stmts = splitTokensIntoStatements(scan.tokens);
  const active = findActiveTokenStatement(stmts, cursorOffset);

  // 0. Diagnostic-driven instant quick fixes (Levenshtein typo, = NULL, ambiguous column, implicit type)
  const diagnostics = analyzeSqlDiagnostics(sql, options);
  const nearDiags = diagnostics.filter((d) => {
    if (cursorOffset >= d.from && cursorOffset <= d.to) return true;
    if (active && d.from >= active.from && d.to <= active.to) return true;
    return false;
  });
  // Prioritize diagnostics directly under the cursor
  nearDiags.sort((a, b) => {
    const aHit = cursorOffset >= a.from && cursorOffset <= a.to ? 0 : 1;
    const bHit = cursorOffset >= b.from && cursorOffset <= b.to ? 0 : 1;
    return aHit - bHit || a.from - b.from;
  });

  const schemaLookup = buildSchemaLookup(options.schemaColumns);
  const seenDiagFixKeys = new Set<string>();

  for (const d of nearDiags) {
    if (d.code === 'unknown-column' && d.suggestedReplacement && d.quickFixEdits?.length) {
      const key = `typo:${d.from}:${d.suggestedReplacement}`;
      if (!seenDiagFixKeys.has(key)) {
        seenDiagFixKeys.add(key);
        actions.push({
          id: `fix-typo-${d.from}`,
          kind: 'fix-typo-column',
          title: `替换为 "${d.suggestedReplacement}"（是否想输入 ${d.suggestedReplacement}?）`,
          description: d.message,
          badge: '拼写修复',
          edits: d.quickFixEdits,
          previewSql: applyTextEdits(sql, d.quickFixEdits),
        });
      }
    } else if (d.code === 'null-comparison' && d.quickFixEdits?.length) {
      const key = `null:${d.from}`;
      if (!seenDiagFixKeys.has(key)) {
        seenDiagFixKeys.add(key);
        actions.push({
          id: `fix-null-${d.from}`,
          kind: 'fix-null-comparison',
          title: d.quickFixTitle || '改为 IS NULL / IS NOT NULL',
          description: d.message,
          badge: '快速修复',
          edits: d.quickFixEdits,
          previewSql: applyTextEdits(sql, d.quickFixEdits),
        });
      }
    } else if (d.code === 'ambiguous-column' && active) {
      const colRaw = sql.slice(d.from, d.to);
      const colLow = unquoteIdent(colRaw).toLowerCase();
      const ctx = extractStatementContext(active.tokens);
      const topBindings = ctx.bindings.filter((b) => b.depth === 0 && !b.isSubquery);
      for (const b of topBindings) {
        const qualLow = b.schemaName ? `${b.schemaName}.${b.tableName}`.toLowerCase() : b.tableName.toLowerCase();
        const colSet =
          schemaLookup.colsByTableLower.get(qualLow) ??
          schemaLookup.colsByTableLower.get(b.tableName.toLowerCase());
        if (!colSet?.has(colLow)) continue;
        const qual = b.alias || b.tableName;
        const key = `ambig:${d.from}:${qual}`;
        if (seenDiagFixKeys.has(key)) continue;
        seenDiagFixKeys.add(key);
        const edits: SqlTextEdit[] = [{ from: d.from, to: d.from, insert: `${qual}.` }];
        actions.push({
          id: `qualify-ambig-${d.from}-${qual}`,
          kind: 'qualify-ambiguous-column',
          title: `限定歧义列为 ${qual}.${colRaw}`,
          description: `消除多表同名列 "${colRaw}" 的歧义`,
          badge: '消除歧义',
          edits,
          previewSql: applyTextEdits(sql, edits),
        });
      }
    } else if (d.code === 'implicit-type-conversion' && d.quickFixEdits?.length) {
      const key = `type:${d.from}`;
      if (!seenDiagFixKeys.has(key)) {
        seenDiagFixKeys.add(key);
        actions.push({
          id: `fix-implicit-type-${d.from}`,
          kind: 'fix-implicit-type',
          title: d.quickFixTitle || '将数字字面量改为字符串',
          description: d.message,
          badge: '性能优化',
          edits: d.quickFixEdits,
          previewSql: applyTextEdits(sql, d.quickFixEdits),
        });
      }
    }
  }

  // 1. Expand SELECT *
  if (options.schemaColumns && Object.keys(options.schemaColumns).length > 0) {
    const expanded = expandSelectStar(sql, cursorOffset, options.schemaColumns, options.engineKey);
    if (expanded) {
      actions.push({
        id: 'expand-select-star',
        kind: 'expand-star',
        title: `展开 SELECT * 为 ${expanded.expandedCount} 个明确字段`,
        description: '根据目标表结构与别名自动生成带引号的全字段清单',
        badge: '快速修复',
        edits: [{ from: expanded.from, to: expanded.to, insert: expanded.insert }],
        previewSql: expanded.sql,
      });
    }
  }

  // 2. Complete GROUP BY
  const groupFix = completeGroupBy(sql, cursorOffset, options.engineKey);
  if (groupFix && groupFix.addedColumns.length > 0) {
    actions.push({
      id: 'complete-group-by',
      kind: 'fix-group-by',
      title: `自动补全 GROUP BY 缺失列 (${groupFix.addedColumns.join(', ')})`,
      description: '将 SELECT 列表中的非聚合列补充至 GROUP BY 子句',
      badge: '快速修复',
      edits: [{ from: groupFix.from, to: groupFix.to, insert: groupFix.insert }],
      previewSql: groupFix.sql,
    });
  }

  // 3. Add WHERE placeholder for bare UPDATE / DELETE
  if (active && active.tokens.length > 0) {
    const head = active.tokens[0];
    if (head.kind === 'word' && (head.upper === 'UPDATE' || head.upper === 'DELETE')) {
      const hasWhere = active.tokens.some((t) => t.kind === 'word' && t.upper === 'WHERE');
      if (!hasWhere) {
        const lastTok = active.tokens[active.tokens.length - 1];
        const insertAt = lastTok.to;
        const snippet = '\nWHERE id = :id';
        actions.push({
          id: 'add-where-guard',
          kind: 'add-where',
          title: `为 ${head.upper} 补充安全 WHERE 条件`,
          description: '插入带参数占位符的 WHERE 条件防止误改/误删全表',
          badge: '安全护栏',
          edits: [{ from: insertAt, to: insertAt, insert: snippet }],
          previewSql: sql.slice(0, insertAt) + snippet + sql.slice(insertAt),
        });
      }
    }
  }

  // 4. Format embedded JSON string literal at cursor
  const jsonFmt = formatEmbeddedJsonAtOffset(sql, cursorOffset, options.engineKey);
  if (jsonFmt) {
    actions.push({
      id: 'format-embedded-json',
      kind: 'format-embedded-json',
      title: jsonFmt.mode === 'pretty' ? '格式化字符串内嵌 JSON' : '压缩字符串内嵌 JSON 为单行',
      description: '安全解析 SQL 字符串中的 JSON 内容并自动保留单引号转义',
      badge: 'JSON',
      edits: jsonFmt.edits,
      previewSql: jsonFmt.sql,
    });
  }

  // 5. Merge consecutive INSERT statements into multi-row VALUES
  const mergedIns = mergeConsecutiveInserts(sql, cursorOffset, options.engineKey);
  if (mergedIns) {
    actions.push({
      id: 'merge-consecutive-inserts',
      kind: 'merge-inserts',
      title: `合并连续 ${mergedIns.mergedCount} 条 ${mergedIns.tableName} INSERT 为多行 VALUES`,
      description: '减少单条写入往返次数，大幅提升批量插入执行效率',
      badge: '批量优化',
      edits: mergedIns.edits,
      previewSql: mergedIns.sql,
    });
  }

  // 6. Convert implicit comma join to explicit INNER JOIN
  const commaJoin = convertCommaJoinToInnerJoin(sql, cursorOffset, options.engineKey);
  if (commaJoin) {
    actions.push({
      id: 'comma-join-to-inner-join',
      kind: 'comma-join-to-inner-join',
      title: `将隐式逗号连接转换为显式 INNER JOIN（${commaJoin.joinedTables} 张表）`,
      description: '自动将匹配的等值过滤条件提升至 ON 子句并规范化连接结构',
      badge: '重构',
      edits: commaJoin.edits,
      previewSql: commaJoin.sql,
    });
  }

  // 7. Qualify / Unqualify table alias prefixes
  const qualified = qualifyAllColumns(sql, cursorOffset, options.schemaColumns, options.engineKey);
  if (qualified) {
    actions.push({
      id: 'qualify-all-columns',
      kind: 'qualify-columns',
      title: `补齐全部表别名前缀（${qualified.count} 处字段）`,
      description: '为未限定字段统一补齐所属表别名，提升多表 SQL 可维护性',
      badge: '规范化',
      edits: qualified.edits,
      previewSql: qualified.sql,
    });
  }

  const unqualified = unqualifyRedundantColumns(
    sql,
    cursorOffset,
    options.schemaColumns,
    options.engineKey,
  );
  if (unqualified) {
    actions.push({
      id: 'unqualify-redundant-columns',
      kind: 'unqualify-columns',
      title: `移除冗余表别名前缀（${unqualified.count} 处字段）`,
      description: '仅移除无歧义字段的多余前缀，使 SQL 更简洁清爽',
      badge: '精简',
      edits: unqualified.edits,
      previewSql: unqualified.sql,
    });
  }

  // 8. Wrap SELECT in SELECT COUNT(*) FROM (...) t
  const wrappedCount = wrapWithSelectCount(sql, cursorOffset, options.engineKey);
  if (wrappedCount) {
    actions.push({
      id: 'wrap-select-count',
      kind: 'wrap-select-count',
      title: '外层包裹 SELECT COUNT(*) FROM (...) t',
      description: '快速统计当前查询结果集总行数',
      badge: '统计包裹',
      edits: wrappedCount.edits,
      previewSql: wrappedCount.sql,
    });
  }

  // 9. Extract subquery to CTE
  const cteExtract = extractSubqueryToCte(sql, cursorOffset, undefined, options.engineKey);
  if (cteExtract) {
    actions.push({
      id: 'extract-subquery-cte',
      kind: 'extract-cte',
      title: `将子查询提取为 CTE (WITH ${cteExtract.cteName} AS ...)`,
      description: '提升复杂嵌套查询可读性并便于分步调试',
      badge: '重构',
      edits: cteExtract.edits,
      previewSql: cteExtract.sql,
    });
  }

  // 10. Rename local alias / CTE (Shift+F6)
  const renameCtx = prepareRenameSymbol(sql, cursorOffset, options.engineKey);
  if (renameCtx) {
    actions.push({
      id: 'refactor-rename-symbol',
      kind: 'rename-symbol',
      title: `重命名${renameCtx.kind === 'cte' ? ' CTE' : '表别名'} "${renameCtx.currentName}"（${renameCtx.occurrences.length} 处联动）`,
      description: '同步修改当前语句中所有引用位置 (Shift+F6)',
      badge: 'Shift+F6',
      renameContext: renameCtx,
    });
  }

  // 11. Find Database Usages (Alt+F7) & Database-Level Safe Rename (Shift+F6)
  const dbSym = resolveDbSymbolAtOffset(sql, cursorOffset, options.schemaColumns, options.engineKey);
  if (dbSym) {
    actions.push({
      id: 'find-db-usages',
      kind: 'find-usages',
      title: `查找 "${dbSym.objectName}" 的数据库引用`,
      description: '跨视图、存储过程、触发器、外键与本地脚本检索全部引用 (Alt+F7)',
      badge: 'Alt+F7',
      eventPayload: dbSym,
    });
    if (dbSym.objectKind === 'table' || dbSym.objectKind === 'column') {
      actions.push({
        id: 'safe-rename-db-object',
        kind: 'safe-rename-db',
        title: `数据库级安全重命名 "${dbSym.objectName}"`,
        description: '预览并安全执行 ALTER TABLE 与关联视图/对象级联改写 (Shift+F6)',
        badge: 'Shift+F6',
        eventPayload: dbSym,
      });
    }
  }

  // 12. Cross-dialect quick conversions (only show targets that actually transform something)
  if (active) {
    const stmtSql = sql.slice(active.from, active.to);
    const targets: Array<{ dialect: SqlDialectKind; label: string }> = [
      { dialect: 'mysql', label: 'MySQL' },
      { dialect: 'postgresql', label: 'PostgreSQL' },
      { dialect: 'oracle', label: 'Oracle' },
    ];
    for (const target of targets) {
      if (target.dialect === currentDialect) continue;
      const converted = convertSqlDialect(stmtSql, currentDialect, target.dialect);
      if (converted.sql !== stmtSql) {
        actions.push({
          id: `convert-dialect-${target.dialect}`,
          kind: 'convert-dialect',
          title: `转换当前语句为 ${target.label} 方言`,
          description:
            converted.changes.length > 0
              ? `包含转换：${converted.changes.slice(0, 3).join(' · ')}`
              : `将语法与标识符转换为 ${target.label} 风格`,
          badge: '方言互转',
          edits: [{ from: active.from, to: active.to, insert: converted.sql }],
          previewSql: sql.slice(0, active.from) + converted.sql + sql.slice(active.to),
        });
      }
    }
  }

  return actions;
}
