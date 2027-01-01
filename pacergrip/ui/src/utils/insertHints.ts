const SQL_FENCE_LANGS_LOCAL = new Set([
  'sql',
  'mysql',
  'mariadb',
  'postgresql',
  'postgres',
  'pgsql',
  'plpgsql',
  'sqlite',
  'sqlite3',
  'oracle',
  'plsql',
  'tsql',
  'mssql',
  'sqlserver',
  'dm',
  'dameng',
  'kingbase',
  'opengauss',
  'tidb',
  'oceanbase',
  'clickhouse',
  'ddl',
  'dml',
]);

function extractMarkdownSqlBlocksForInsert(
  markdown: string,
): Array<{ language: string; contentStartLine: number; contentEndLine: number }> {
  const lines = markdown.split(/\r?\n/);
  const blocks: Array<{ language: string; contentStartLine: number; contentEndLine: number }> = [];
  for (let i = 0; i < lines.length; ) {
    const trimmed = lines[i].trimStart();
    const fenceMatch = trimmed.match(/^(`{3,}|~{3,})(.*)$/);
    if (fenceMatch) {
      const fence = fenceMatch[1];
      const fenceChar = fence[0];
      const lang = fenceMatch[2].trim().split(/[\s,{]/)[0]?.toLowerCase() ?? '';
      const contentStartLine = i + 2;
      const body: string[] = [];
      let j = i + 1;
      while (j < lines.length) {
        const closeLine = lines[j].trim();
        if (
          closeLine.startsWith(fenceChar.repeat(fence.length)) &&
          closeLine.replace(new RegExp(`^\\${fenceChar}+`), '').trim() === ''
        ) {
          break;
        }
        body.push(lines[j]);
        j += 1;
      }
      const contentEndLine = body.length === 0 ? contentStartLine : contentStartLine + body.length - 1;
      if (SQL_FENCE_LANGS_LOCAL.has(lang) && body.join('\n').trim()) {
        blocks.push({ language: lang, contentStartLine, contentEndLine });
      }
      i = j + 1;
      continue;
    }
    i += 1;
  }
  return blocks;
}

export interface InsertColumnSpan {
  /** Clean unquoted column name (e.g. `NAME1`, `user_id`). */
  name: string;
  /** Exact raw text in SQL (e.g. `` `NAME1` `` or `NAME1`). */
  raw: string;
  /** Character offset in the full document. */
  from: number;
  to: number;
  /** Zero-based index in the column list. */
  index: number;
}

export interface InsertValueSpan {
  /** Zero-based index within the VALUES tuple or SELECT list. */
  index: number;
  /** Zero-based row index (0 for first tuple, 1 for second tuple, etc.). */
  rowIndex: number;
  /** Trimmed expression range (excluding surrounding whitespace/comments); inlay hint renders at `from`. */
  from: number;
  to: number;
  /** Full slot range between `(` / `,` and `,` / `)` so clicking padding/empty slots resolves accurately. */
  slotFrom: number;
  slotTo: number;
  /** True if the value slot is currently empty (e.g. while user is typing `VALUES (1, )`). */
  empty: boolean;
  /** Resolved column name from explicit column list or schema fallback, or `null` if out of range. */
  columnName: string | null;
  /** True when `columnName` came from `schemaMap` because SQL omitted the explicit column list. */
  fromSchema: boolean;
  /** Explicit column span in the document, if present. */
  columnSpan: InsertColumnSpan | null;
  /** True when `index >= columnCount` (more values than declared columns). */
  isOverflow: boolean;
}

export interface InsertRowSpan {
  rowIndex: number;
  from: number;
  to: number;
  values: InsertValueSpan[];
}

export interface InsertStatementInfo {
  /** Statement span from INSERT/REPLACE (or Oracle INTO) to end of last parsed tuple/select. */
  from: number;
  to: number;
  /** Target table name (unquoted). */
  tableName: string;
  /** Optional schema/database qualifier (unquoted). */
  schemaName: string | null;
  /** Total known columns (explicit column list length or schema fallback length). */
  columnCount: number;
  /** Explicit column spans from `(col1, col2, ...)` (empty when omitted). */
  columns: InsertColumnSpan[];
  /** Schema-derived column names when explicit column list is omitted. */
  schemaColumns: string[];
  /** Parsed value tuples (`VALUES (...), (...)`) or single SELECT expression list. */
  rows: InsertRowSpan[];
  sourceKind: 'values' | 'select';
}

export interface ActiveInsertPair {
  statement: InsertStatementInfo;
  /** Whether the cursor/selection is currently on a value expression or a column name. */
  activeSide: 'value' | 'column';
  /** Zero-based column index. */
  columnIndex: number;
  /** Resolved column name (or `null` if value overflows column list). */
  columnName: string | null;
  /** Explicit column span to highlight (if present in SQL). */
  columnSpan: InsertColumnSpan | null;
  /** The specific value span if cursor is on a value. */
  activeValue: InsertValueSpan | null;
  /** All value spans across all rows corresponding to `columnIndex`. */
  matchingValues: InsertValueSpan[];
  /** Total columns in this INSERT. */
  columnCount: number;
  /** True when the active value exceeds the declared column count. */
  isOverflow: boolean;
  /** True when column name came from schema metadata rather than explicit SQL column list. */
  fromSchema: boolean;
}

type TokenKind =
  | 'word'
  | 'quoted'
  | 'string'
  | 'number'
  | 'lparen'
  | 'rparen'
  | 'lbracket'
  | 'rbracket'
  | 'comma'
  | 'dot'
  | 'semi'
  | 'other';

interface SqlToken {
  kind: TokenKind;
  from: number;
  to: number;
  text: string;
  upper: string;
}

export interface ParseInsertOptions {
  /** Database engine key (used for dialect-specific backslash escape rules). */
  engineKey?: string;
  /** Optional schema map `tableName -> ordered column names` for columnless `INSERT INTO t VALUES (...)`. */
  schemaMap?: Record<string, string[]>;
  /** Set `'markdown'` to parse only fenced SQL code blocks in Markdown documents. */
  fileKind?: string;
  /** Base character offset added to all spans when parsing a slice of a larger document. */
  baseOffset?: number;
}

/** Max single-pass full-document parse budget (~400 KB keeps typing sub-5ms). */
export const MAX_FULL_PARSE_CHARS = 400_000;

/** Default max visible characters for an inline INSERT column capsule before truncation. */
export const MAX_INLAY_HINT_LABEL_LEN = 22;

/** Upper bound on simultaneously materialized INSERT inlay capsules per viewport render pass. */
export const MAX_INLAY_WIDGETS_PER_RENDER = 240;

/**
 * Formats an inline INSERT parameter capsule label (e.g. `user_id:`, `status:`),
 * safely truncating overly long column names so wide tables never jitter or lag.
 */
export function formatInsertInlayLabel(
  columnName: string | null,
  columnIndex: number,
  maxLen: number = MAX_INLAY_HINT_LABEL_LEN,
): string {
  const safeMax = Math.max(4, Math.trunc(maxLen));
  if (!columnName) {
    return `⚠ #${columnIndex + 1}:`;
  }
  const clean = columnName.trim();
  if (!clean) {
    return `#${columnIndex + 1}:`;
  }
  if (clean.length > safeMax) {
    return `${clean.slice(0, safeMax - 1)}…:`;
  }
  return `${clean}:`;
}

function usesBackslashStringEscapes(engineKey?: string): boolean {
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

function unquoteIdentifier(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2) {
    if (s.startsWith('`') && s.endsWith('`')) {
      return s.slice(1, -1).replace(/``/g, '`');
    }
    if (s.startsWith('"') && s.endsWith('"')) {
      return s.slice(1, -1).replace(/""/g, '"');
    }
    if (s.startsWith('[') && s.endsWith(']')) {
      return s.slice(1, -1).replace(/\]\]/g, ']');
    }
  }
  return s;
}

function isIdentStart(ch: string): boolean {
  const code = ch.charCodeAt(0);
  return (
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122) ||
    code === 95 ||
    code === 36 ||
    code >= 0x80
  );
}

function isIdentPart(ch: string): boolean {
  const code = ch.charCodeAt(0);
  return (
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122) ||
    (code >= 48 && code <= 57) ||
    code === 95 ||
    code === 36 ||
    code >= 0x80
  );
}

function isDigit(ch: string): boolean {
  const code = ch.charCodeAt(0);
  return code >= 48 && code <= 57;
}

function isWhitespace(ch: string): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f' || ch === '\v';
}

function tokenizeSql(sql: string, baseOffset: number, backslashEscapes: boolean): SqlToken[] {
  const tokens: SqlToken[] = [];
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];

    // Whitespace
    if (isWhitespace(ch)) {
      i += 1;
      continue;
    }

    const next = i + 1 < n ? sql[i + 1] : '';

    // Line comment: `-- ...`
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // MySQL `# ...` comment (avoid MyBatis `#{param}` and PostgreSQL `#>` / `#>>` / `#-`)
    if (ch === '#' && next !== '{' && next !== '>' && next !== '-') {
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // Block comment: `/* ... */`
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) {
        i += 1;
      }
      i = Math.min(n, i + 2);
      continue;
    }

    // Oracle q-quote string literal: `q'[...]'`, `Q'{...}'`, `q'!...!'`, etc.
    if (
      (ch === 'q' || ch === 'Q') &&
      next === "'" &&
      i + 2 < n &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      const start = i;
      const openDelim = sql[i + 2];
      const closeDelim =
        openDelim === '['
          ? ']'
          : openDelim === '{'
            ? '}'
            : openDelim === '('
              ? ')'
              : openDelim === '<'
                ? '>'
                : openDelim;
      i += 3;
      while (i < n) {
        if (sql[i] === closeDelim && sql[i + 1] === "'") {
          i += 2;
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'string',
        from: baseOffset + start,
        to: baseOffset + i,
        text,
        upper: text,
      });
      continue;
    }

    // Prefixed single-quoted string literals: `N'...'`, `E'...'`, `X'...'`, `B'...'`, `U&'...'`
    if (
      (ch === 'N' || ch === 'n' || ch === 'E' || ch === 'e' || ch === 'X' || ch === 'x' || ch === 'B' || ch === 'b') &&
      next === "'" &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      const start = i;
      const allowBs = backslashEscapes || ch === 'E' || ch === 'e';
      i += 2; // skip prefix + opening `'`
      while (i < n) {
        if (allowBs && sql[i] === '\\' && i + 1 < n) {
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
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'string',
        from: baseOffset + start,
        to: baseOffset + i,
        text,
        upper: text,
      });
      continue;
    }

    // Single-quoted string literal: `'...'`
    if (ch === "'") {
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
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'string',
        from: baseOffset + start,
        to: baseOffset + i,
        text,
        upper: text,
      });
      continue;
    }

    // PostgreSQL dollar-quoted string: `$$...$$` or `$tag$...$tag$`
    if (ch === '$') {
      const m = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i, Math.min(n, i + 64)));
      if (m) {
        const tag = m[0];
        const start = i;
        i += tag.length;
        const endIdx = sql.indexOf(tag, i);
        i = endIdx >= 0 ? endIdx + tag.length : n;
        const text = sql.slice(start, i);
        tokens.push({
          kind: 'string',
          from: baseOffset + start,
          to: baseOffset + i,
          text,
          upper: text,
        });
        continue;
      }
    }

    // Quoted identifiers: `` `...` `` or `"..."`
    if (ch === '`' || ch === '"') {
      const q = ch;
      const start = i;
      i += 1;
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
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'quoted',
        from: baseOffset + start,
        to: baseOffset + i,
        text,
        upper: text.toUpperCase(),
      });
      continue;
    }

    // Punctuation
    if (ch === '(') {
      tokens.push({ kind: 'lparen', from: baseOffset + i, to: baseOffset + i + 1, text: '(', upper: '(' });
      i += 1;
      continue;
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen', from: baseOffset + i, to: baseOffset + i + 1, text: ')', upper: ')' });
      i += 1;
      continue;
    }
    if (ch === '[') {
      tokens.push({ kind: 'lbracket', from: baseOffset + i, to: baseOffset + i + 1, text: '[', upper: '[' });
      i += 1;
      continue;
    }
    if (ch === ']') {
      tokens.push({ kind: 'rbracket', from: baseOffset + i, to: baseOffset + i + 1, text: ']', upper: ']' });
      i += 1;
      continue;
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma', from: baseOffset + i, to: baseOffset + i + 1, text: ',', upper: ',' });
      i += 1;
      continue;
    }
    if (ch === '.') {
      tokens.push({ kind: 'dot', from: baseOffset + i, to: baseOffset + i + 1, text: '.', upper: '.' });
      i += 1;
      continue;
    }
    if (ch === ';') {
      tokens.push({ kind: 'semi', from: baseOffset + i, to: baseOffset + i + 1, text: ';', upper: ';' });
      i += 1;
      continue;
    }

    // Numeric literal
    if (isDigit(ch)) {
      const start = i;
      i += 1;
      while (i < n && (isDigit(sql[i]) || sql[i] === '.' || sql[i] === '_' || sql[i] === 'x' || sql[i] === 'X' || (sql[i] >= 'a' && sql[i] <= 'f') || (sql[i] >= 'A' && sql[i] <= 'F'))) {
        if (sql[i] === '.' && !isDigit(sql[i + 1] ?? '')) break;
        i += 1;
      }
      if ((sql[i] === 'e' || sql[i] === 'E') && (isDigit(sql[i + 1] ?? '') || sql[i + 1] === '+' || sql[i + 1] === '-')) {
        i += 1;
        if (sql[i] === '+' || sql[i] === '-') i += 1;
        while (i < n && isDigit(sql[i])) i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'number', from: baseOffset + start, to: baseOffset + i, text, upper: text.toUpperCase() });
      continue;
    }

    // Unquoted identifier / keyword
    if (isIdentStart(ch)) {
      const start = i;
      i += 1;
      while (i < n && isIdentPart(sql[i])) i += 1;
      const text = sql.slice(start, i);
      tokens.push({
        kind: 'word',
        from: baseOffset + start,
        to: baseOffset + i,
        text,
        upper: text.toUpperCase(),
      });
      continue;
    }

    // Other single-character operator / punctuation
    tokens.push({
      kind: 'other',
      from: baseOffset + i,
      to: baseOffset + i + 1,
      text: ch,
      upper: ch,
    });
    i += 1;
  }

  return tokens;
}

interface ParsedIdentifier {
  name: string;
  raw: string;
  from: number;
  to: number;
  nextIdx: number;
}

/** Reads a single SQL identifier: unquoted word, quoted `"..."` / `` `...` ``, or SQL Server `[...]`. */
function readIdentifier(tokens: SqlToken[], idx: number, fullText: string, baseOffset: number): ParsedIdentifier | null {
  const tok = tokens[idx];
  if (!tok) return null;

  if (tok.kind === 'word' || tok.kind === 'quoted') {
    return {
      name: unquoteIdentifier(tok.text),
      raw: tok.text,
      from: tok.from,
      to: tok.to,
      nextIdx: idx + 1,
    };
  }

  if (tok.kind === 'lbracket') {
    let j = idx + 1;
    while (j < tokens.length && tokens[j].kind !== 'rbracket' && tokens[j].kind !== 'semi') {
      j += 1;
    }
    if (j < tokens.length && tokens[j].kind === 'rbracket' && j > idx + 1) {
      const from = tok.from;
      const to = tokens[j].to;
      const raw = fullText.slice(from - baseOffset, to - baseOffset);
      return {
        name: unquoteIdentifier(raw),
        raw,
        from,
        to,
        nextIdx: j + 1,
      };
    }
  }

  return null;
}

interface ParsedQualifiedTable {
  schemaName: string | null;
  tableName: string;
  nextIdx: number;
}

function readQualifiedTableName(
  tokens: SqlToken[],
  idx: number,
  fullText: string,
  baseOffset: number,
): ParsedQualifiedTable | null {
  const parts: ParsedIdentifier[] = [];
  let cursor = idx;
  const first = readIdentifier(tokens, cursor, fullText, baseOffset);
  if (!first) return null;
  parts.push(first);
  cursor = first.nextIdx;

  while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
    const seg = readIdentifier(tokens, cursor + 1, fullText, baseOffset);
    if (!seg) break;
    parts.push(seg);
    cursor = seg.nextIdx;
  }

  const tableName = parts[parts.length - 1].name;
  const schemaName = parts.length >= 2 ? parts[parts.length - 2].name : null;
  return { schemaName, tableName, nextIdx: cursor };
}

function skipBalancedParens(tokens: SqlToken[], lparenIdx: number): number {
  if (tokens[lparenIdx]?.kind !== 'lparen') return lparenIdx;
  let depth = 0;
  let i = lparenIdx;
  while (i < tokens.length) {
    if (tokens[i].kind === 'lparen') depth += 1;
    else if (tokens[i].kind === 'rparen') {
      depth -= 1;
      if (depth === 0) return i + 1;
    }
    i += 1;
  }
  return i;
}

function lookupSchemaColumns(
  schemaMap: Record<string, string[]> | undefined,
  schemaName: string | null,
  tableName: string,
): string[] {
  if (!schemaMap) return [];
  const candidates = schemaName ? [`${schemaName}.${tableName}`, tableName] : [tableName];
  for (const cand of candidates) {
    const exact = schemaMap[cand];
    if (exact && exact.length > 0) return exact;
  }
  const lowerTable = tableName.toLowerCase();
  const lowerQualified = schemaName ? `${schemaName}.${tableName}`.toLowerCase() : null;
  for (const [key, cols] of Object.entries(schemaMap)) {
    if (!cols || cols.length === 0) continue;
    const lowKey = key.toLowerCase();
    if (lowKey === lowerTable || (lowerQualified && lowKey === lowerQualified)) {
      return cols;
    }
  }
  return [];
}

/** Parses `(col1, col2, ...)` column list. Returns `null` if it's a subquery `(SELECT ...)` or invalid. */
function parseColumnList(
  tokens: SqlToken[],
  lparenIdx: number,
  fullText: string,
  baseOffset: number,
): { columns: InsertColumnSpan[]; nextIdx: number } | null {
  if (tokens[lparenIdx]?.kind !== 'lparen') return null;

  const firstInside = tokens[lparenIdx + 1];
  if (!firstInside) return null;
  if (firstInside.kind === 'word' && (firstInside.upper === 'SELECT' || firstInside.upper === 'WITH')) {
    return null;
  }

  const columns: InsertColumnSpan[] = [];
  let cursor = lparenIdx + 1;

  while (cursor < tokens.length) {
    const tok = tokens[cursor];
    if (tok.kind === 'rparen') {
      return columns.length > 0 ? { columns, nextIdx: cursor + 1 } : null;
    }
    if (tok.kind === 'semi') {
      return null;
    }

    // Support optional `table.col` qualification inside column list
    let ident = readIdentifier(tokens, cursor, fullText, baseOffset);
    if (!ident) return null;
    cursor = ident.nextIdx;

    while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
      const nextIdent = readIdentifier(tokens, cursor + 1, fullText, baseOffset);
      if (!nextIdent) return null;
      ident = nextIdent;
      cursor = nextIdent.nextIdx;
    }

    columns.push({
      name: ident.name,
      raw: ident.raw,
      from: ident.from,
      to: ident.to,
      index: columns.length,
    });

    const sep = tokens[cursor];
    if (!sep) return null;
    if (sep.kind === 'comma') {
      cursor += 1;
      // Allow trailing comma gracefully while typing
      if (tokens[cursor]?.kind === 'rparen') {
        return { columns, nextIdx: cursor + 1 };
      }
      continue;
    }
    if (sep.kind === 'rparen') {
      return { columns, nextIdx: cursor + 1 };
    }
    return null;
  }

  return null;
}

function makeValueSpan(
  index: number,
  rowIndex: number,
  firstTok: SqlToken | null,
  lastTok: SqlToken | null,
  slotFrom: number,
  slotTo: number,
  columns: InsertColumnSpan[],
  schemaColumns: string[],
): InsertValueSpan {
  const hasExplicit = columns.length > 0;
  const totalCols = hasExplicit ? columns.length : schemaColumns.length;
  const colSpan = hasExplicit ? (columns[index] ?? null) : null;
  const columnName = hasExplicit ? (colSpan?.name ?? null) : (schemaColumns[index] ?? null);
  const empty = !firstTok || !lastTok;
  const from = firstTok ? firstTok.from : slotTo;
  const to = lastTok ? lastTok.to : slotTo;

  return {
    index,
    rowIndex,
    from,
    to,
    slotFrom,
    slotTo,
    empty,
    columnName,
    fromSchema: !hasExplicit && columnName !== null,
    columnSpan: colSpan,
    isOverflow: totalCols > 0 && index >= totalCols,
  };
}

/**
 * Parses one value tuple `(...)` from `VALUES (...)`.
 * Gracefully handles unclosed tuples (up to `;` or EOF) so live editing still displays hints!
 */
function parseValuesTuple(
  tokens: SqlToken[],
  lparenIdx: number,
  rowIndex: number,
  columns: InsertColumnSpan[],
  schemaColumns: string[],
): { row: InsertRowSpan; nextIdx: number; closed: boolean } | null {
  const openTok = tokens[lparenIdx];
  if (!openTok || openTok.kind !== 'lparen') return null;

  const values: InsertValueSpan[] = [];
  let parenDepth = 0;
  let bracketDepth = 0;
  let slotStart = openTok.to;
  let firstTok: SqlToken | null = null;
  let lastTok: SqlToken | null = null;
  let i = lparenIdx + 1;

  while (i < tokens.length) {
    const tok = tokens[i];

    if (parenDepth === 0 && bracketDepth === 0) {
      if (tok.kind === 'comma') {
        values.push(
          makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns, schemaColumns),
        );
        slotStart = tok.to;
        firstTok = null;
        lastTok = null;
        i += 1;
        continue;
      }

      if (tok.kind === 'rparen') {
        // Push final slot unless tuple is completely empty `()`
        if (firstTok || values.length > 0) {
          values.push(
            makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns, schemaColumns),
          );
        }
        return {
          row: { rowIndex, from: openTok.from, to: tok.to, values },
          nextIdx: i + 1,
          closed: true,
        };
      }

      if (tok.kind === 'semi') {
        if (firstTok || values.length > 0) {
          values.push(
            makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns, schemaColumns),
          );
        }
        return values.length > 0
          ? {
              row: { rowIndex, from: openTok.from, to: tok.from, values },
              nextIdx: i,
              closed: false,
            }
          : null;
      }
    }

    if (tok.kind === 'lparen') parenDepth += 1;
    else if (tok.kind === 'rparen' && parenDepth > 0) parenDepth -= 1;
    else if (tok.kind === 'lbracket') bracketDepth += 1;
    else if (tok.kind === 'rbracket' && bracketDepth > 0) bracketDepth -= 1;

    if (!firstTok) firstTok = tok;
    lastTok = tok;
    i += 1;
  }

  // Unclosed tuple at EOF (e.g. user is actively typing `VALUES (1, 'abc'`)
  if (firstTok || values.length > 0) {
    const endPos = lastTok ? lastTok.to : slotStart;
    values.push(
      makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, endPos, columns, schemaColumns),
    );
    return {
      row: { rowIndex, from: openTok.from, to: endPos, values },
      nextIdx: i,
      closed: false,
    };
  }

  return null;
}

const SELECT_CLAUSE_END_KEYWORDS = new Set([
  'FROM',
  'WHERE',
  'GROUP',
  'HAVING',
  'WINDOW',
  'ORDER',
  'LIMIT',
  'OFFSET',
  'FETCH',
  'UNION',
  'INTERSECT',
  'EXCEPT',
  'INTO',
  'FOR',
  'ON',
  'RETURNING',
]);

/** Parses `INSERT INTO t (c1, c2) SELECT e1, e2 FROM ...` projection expressions. */
function parseInsertSelectList(
  tokens: SqlToken[],
  selectIdx: number,
  columns: InsertColumnSpan[],
  schemaColumns: string[],
): { row: InsertRowSpan; nextIdx: number } | null {
  let i = selectIdx + 1;
  // Skip DISTINCT / ALL
  if (tokens[i]?.kind === 'word' && (tokens[i].upper === 'DISTINCT' || tokens[i].upper === 'ALL')) {
    i += 1;
  }
  // Skip SQL Server TOP n / TOP (n) [PERCENT] [WITH TIES]
  if (tokens[i]?.kind === 'word' && tokens[i].upper === 'TOP') {
    i += 1;
    if (tokens[i]?.kind === 'lparen') {
      i = skipBalancedParens(tokens, i);
    } else if (tokens[i]?.kind === 'number') {
      i += 1;
    }
    if (tokens[i]?.kind === 'word' && tokens[i].upper === 'PERCENT') i += 1;
    if (tokens[i]?.kind === 'word' && tokens[i].upper === 'WITH' && tokens[i + 1]?.upper === 'TIES') {
      i += 2;
    }
  }

  if (i >= tokens.length) return null;

  const listStart = tokens[i].from;
  let slotStart = listStart;
  let firstTok: SqlToken | null = null;
  let lastTok: SqlToken | null = null;
  let parenDepth = 0;
  let bracketDepth = 0;
  let hasWildcard = false;
  const rawItems: Array<{ first: SqlToken | null; last: SqlToken | null; slotFrom: number; slotTo: number }> = [];

  while (i < tokens.length) {
    const tok = tokens[i];

    if (parenDepth === 0 && bracketDepth === 0) {
      if (tok.kind === 'semi' || (tok.kind === 'word' && SELECT_CLAUSE_END_KEYWORDS.has(tok.upper))) {
        break;
      }
      if (tok.kind === 'comma') {
        rawItems.push({ first: firstTok, last: lastTok, slotFrom: slotStart, slotTo: tok.from });
        slotStart = tok.to;
        firstTok = null;
        lastTok = null;
        i += 1;
        continue;
      }
      if (tok.kind === 'other' && tok.text === '*') {
        // Standalone `*` or `t.*` expands to an unknown number of columns -> bail out cleanly
        if (!firstTok || lastTok?.kind === 'dot') {
          hasWildcard = true;
        }
      }
    }

    if (tok.kind === 'lparen') parenDepth += 1;
    else if (tok.kind === 'rparen' && parenDepth > 0) parenDepth -= 1;
    else if (tok.kind === 'lbracket') bracketDepth += 1;
    else if (tok.kind === 'rbracket' && bracketDepth > 0) bracketDepth -= 1;

    if (!firstTok) firstTok = tok;
    lastTok = tok;
    i += 1;
  }

  if (hasWildcard) return null;

  if (firstTok || rawItems.length > 0) {
    const slotEnd = lastTok ? lastTok.to : slotStart;
    rawItems.push({ first: firstTok, last: lastTok, slotFrom: slotStart, slotTo: slotEnd });
  }

  if (rawItems.length === 0) return null;

  const values: InsertValueSpan[] = rawItems.map((item, idx) =>
    makeValueSpan(idx, 0, item.first, item.last, item.slotFrom, item.slotTo, columns, schemaColumns),
  );
  const endPos = values[values.length - 1].slotTo;
  return {
    row: { rowIndex: 0, from: listStart, to: endPos, values },
    nextIdx: i,
  };
}

const SKIP_PREV_KEYWORDS = new Set(['BEFORE', 'AFTER', 'OF', 'GRANT', 'REVOKE', 'ON']);
const HEADER_MODIFIERS = new Set(['LOW_PRIORITY', 'DELAYED', 'HIGH_PRIORITY', 'IGNORE']);
const SQLITE_CONFLICT_ACTIONS = new Set(['ABORT', 'FAIL', 'IGNORE', 'REPLACE', 'ROLLBACK']);
const NON_ALIAS_KEYWORDS = new Set([
  'VALUES',
  'VALUE',
  'SELECT',
  'SET',
  'DEFAULT',
  'WITH',
  'OUTPUT',
  'OVERRIDING',
  'PARTITION',
  'RETURNING',
  'ON',
]);

function parseSingleInsertBody(
  tokens: SqlToken[],
  startIdx: number,
  stmtFrom: number,
  fullText: string,
  baseOffset: number,
  schemaMap: Record<string, string[]> | undefined,
): { stmt: InsertStatementInfo; nextIdx: number } | null {
  let cursor = startIdx;

  // Optional OVERWRITE / TABLE keywords
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'OVERWRITE') {
    cursor += 1;
  }
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'TABLE') {
    cursor += 1;
  }

  // Target table name
  const tbl = readQualifiedTableName(tokens, cursor, fullText, baseOffset);
  if (!tbl) return null;
  cursor = tbl.nextIdx;

  // Optional MySQL PARTITION (...)
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'PARTITION' && tokens[cursor + 1]?.kind === 'lparen') {
    cursor = skipBalancedParens(tokens, cursor + 1);
  }

  // Optional PG table alias: `AS alias` or bare `alias` before `(` / `VALUES`
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'AS') {
    const aliasIdent = readIdentifier(tokens, cursor + 1, fullText, baseOffset);
    if (aliasIdent) cursor = aliasIdent.nextIdx;
  } else if (
    tokens[cursor]?.kind === 'word' &&
    !NON_ALIAS_KEYWORDS.has(tokens[cursor].upper) &&
    (tokens[cursor + 1]?.kind === 'lparen' ||
      (tokens[cursor + 1]?.kind === 'word' &&
        (tokens[cursor + 1].upper === 'VALUES' || tokens[cursor + 1].upper === 'VALUE')))
  ) {
    cursor += 1;
  }

  // Optional explicit column list `(...)`
  let columns: InsertColumnSpan[] = [];
  if (tokens[cursor]?.kind === 'lparen') {
    const parsedCols = parseColumnList(tokens, cursor, fullText, baseOffset);
    if (parsedCols) {
      columns = parsedCols.columns;
      cursor = parsedCols.nextIdx;
    }
  }

  // Optional intermediate clauses before VALUES / SELECT
  // 1) PostgreSQL `OVERRIDING {SYSTEM|USER} VALUE`
  if (
    tokens[cursor]?.kind === 'word' &&
    tokens[cursor].upper === 'OVERRIDING' &&
    tokens[cursor + 1]?.kind === 'word' &&
    (tokens[cursor + 1].upper === 'SYSTEM' || tokens[cursor + 1].upper === 'USER') &&
    tokens[cursor + 2]?.kind === 'word' &&
    tokens[cursor + 2].upper === 'VALUE'
  ) {
    cursor += 3;
  }

  // 2) SQL Server `OUTPUT ...`
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'OUTPUT') {
    cursor += 1;
    let pDepth = 0;
    while (cursor < tokens.length) {
      const t = tokens[cursor];
      if (pDepth === 0) {
        if (t.kind === 'semi') break;
        if (
          t.kind === 'word' &&
          (t.upper === 'VALUES' || t.upper === 'VALUE' || t.upper === 'SELECT' || t.upper === 'DEFAULT')
        ) {
          break;
        }
      }
      if (t.kind === 'lparen') pDepth += 1;
      else if (t.kind === 'rparen' && pDepth > 0) pDepth -= 1;
      cursor += 1;
    }
  }

  const schemaColumns =
    columns.length === 0 ? lookupSchemaColumns(schemaMap, tbl.schemaName, tbl.tableName) : [];
  const columnCount = columns.length > 0 ? columns.length : schemaColumns.length;
  if (columnCount === 0) return null;

  const kw = tokens[cursor];
  if (!kw || kw.kind !== 'word') return null;

  // Case 1: VALUES / VALUE (...), (...)
  if (kw.upper === 'VALUES' || kw.upper === 'VALUE') {
    cursor += 1;
    const rows: InsertRowSpan[] = [];

    while (cursor < tokens.length) {
      // Optional MySQL 8 `ROW(...)`
      if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'ROW' && tokens[cursor + 1]?.kind === 'lparen') {
        cursor += 1;
      }
      if (tokens[cursor]?.kind !== 'lparen') break;

      const parsedRow = parseValuesTuple(tokens, cursor, rows.length, columns, schemaColumns);
      if (!parsedRow) break;
      rows.push(parsedRow.row);
      cursor = parsedRow.nextIdx;

      if (!parsedRow.closed) break;

      // Check for `, (` or `, ROW(` indicating another row tuple
      if (
        tokens[cursor]?.kind === 'comma' &&
        (tokens[cursor + 1]?.kind === 'lparen' ||
          (tokens[cursor + 1]?.kind === 'word' &&
            tokens[cursor + 1].upper === 'ROW' &&
            tokens[cursor + 2]?.kind === 'lparen'))
      ) {
        cursor += 1;
        continue;
      }
      break;
    }

    if (rows.length === 0) return null;
    const stmtTo = rows[rows.length - 1].to;
    return {
      stmt: {
        from: stmtFrom,
        to: stmtTo,
        tableName: tbl.tableName,
        schemaName: tbl.schemaName,
        columnCount,
        columns,
        schemaColumns,
        rows,
        sourceKind: 'values',
      },
      nextIdx: cursor,
    };
  }

  // Case 2: INSERT INTO t (c1, c2) SELECT e1, e2 FROM ...
  if (kw.upper === 'SELECT') {
    const parsedSelect = parseInsertSelectList(tokens, cursor, columns, schemaColumns);
    if (!parsedSelect) return null;
    return {
      stmt: {
        from: stmtFrom,
        to: parsedSelect.row.to,
        tableName: tbl.tableName,
        schemaName: tbl.schemaName,
        columnCount,
        columns,
        schemaColumns,
        rows: [parsedSelect.row],
        sourceKind: 'select',
      },
      nextIdx: parsedSelect.nextIdx,
    };
  }

  return null;
}

function parseInsertStatementsFromSqlSlice(
  sql: string,
  baseOffset: number,
  backslashEscapes: boolean,
  schemaMap?: Record<string, string[]>,
): InsertStatementInfo[] {
  const tokens = tokenizeSql(sql, baseOffset, backslashEscapes);
  const results: InsertStatementInfo[] = [];
  let i = 0;

  while (i < tokens.length) {
    const tok = tokens[i];
    if (tok.kind !== 'word' || (tok.upper !== 'INSERT' && tok.upper !== 'REPLACE')) {
      i += 1;
      continue;
    }

    // Avoid `REPLACE(str, from, to)` string function calls & trigger/grant contexts
    if (tok.upper === 'REPLACE' && tokens[i + 1]?.kind === 'lparen') {
      i += 1;
      continue;
    }
    const prev = i > 0 ? tokens[i - 1] : null;
    if (prev && (prev.kind === 'dot' || (prev.kind === 'word' && SKIP_PREV_KEYWORDS.has(prev.upper)))) {
      i += 1;
      continue;
    }

    // Oracle `INSERT ALL` / `INSERT FIRST` multi-table insert
    if (
      tok.upper === 'INSERT' &&
      tokens[i + 1]?.kind === 'word' &&
      (tokens[i + 1].upper === 'ALL' || tokens[i + 1].upper === 'FIRST')
    ) {
      let j = i + 2;
      while (j < tokens.length) {
        const t = tokens[j];
        if (t.kind === 'semi') {
          j += 1;
          break;
        }
        if (t.kind === 'word' && t.upper === 'SELECT') {
          // Trailing `SELECT 1 FROM DUAL` closes Oracle INSERT ALL
          break;
        }
        if (t.kind === 'word' && t.upper === 'INTO') {
          const parsed = parseSingleInsertBody(tokens, j + 1, t.from, sql, baseOffset, schemaMap);
          if (parsed) {
            results.push(parsed.stmt);
            j = parsed.nextIdx;
            continue;
          }
        }
        j += 1;
      }
      i = j;
      continue;
    }

    let cursor = i + 1;

    // MySQL / SQLite modifiers
    while (cursor < tokens.length) {
      const cur = tokens[cursor];
      if (cur.kind === 'word' && HEADER_MODIFIERS.has(cur.upper)) {
        cursor += 1;
        continue;
      }
      if (
        cur.kind === 'word' &&
        cur.upper === 'OR' &&
        tokens[cursor + 1]?.kind === 'word' &&
        SQLITE_CONFLICT_ACTIONS.has(tokens[cursor + 1].upper)
      ) {
        cursor += 2;
        continue;
      }
      break;
    }

    // Optional `INTO`
    if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'INTO') {
      cursor += 1;
    }

    const parsed = parseSingleInsertBody(tokens, cursor, tok.from, sql, baseOffset, schemaMap);
    if (parsed) {
      results.push(parsed.stmt);
      i = Math.max(i + 1, parsed.nextIdx);
    } else {
      i += 1;
    }
  }

  return results;
}

/**
 * Parses all `INSERT` / `REPLACE` statements in a SQL or Markdown document and computes exact
 * column <-> value mappings with character offsets.
 */
export function parseInsertStatements(docText: string, options: ParseInsertOptions = {}): InsertStatementInfo[] {
  if (!docText) return [];
  const backslashEscapes = usesBackslashStringEscapes(options.engineKey);
  const baseOffset = options.baseOffset ?? 0;

  if (options.fileKind === 'markdown') {
    const blocks = extractMarkdownSqlBlocksForInsert(docText);
    if (blocks.length === 0) return [];

    // Precompute line start offsets (1-based line numbers)
    const lineStarts: number[] = [0];
    for (let idx = 0; idx < docText.length; idx += 1) {
      if (docText[idx] === '\n') {
        lineStarts.push(idx + 1);
      }
    }

    const results: InsertStatementInfo[] = [];
    for (const blk of blocks) {
      const startLineIdx = Math.max(0, blk.contentStartLine - 1);
      const endLineIdx = Math.min(lineStarts.length - 1, blk.contentEndLine - 1);
      const sliceFrom = lineStarts[startLineIdx] ?? 0;
      const sliceTo =
        endLineIdx + 1 < lineStarts.length ? lineStarts[endLineIdx + 1] : docText.length;
      if (sliceTo <= sliceFrom) continue;
      const slice = docText.slice(sliceFrom, sliceTo);
      const blkBackslash = usesBackslashStringEscapes(blk.language || options.engineKey);
      results.push(
        ...parseInsertStatementsFromSqlSlice(
          slice,
          baseOffset + sliceFrom,
          blkBackslash,
          options.schemaMap,
        ),
      );
    }
    return results;
  }

  return parseInsertStatementsFromSqlSlice(docText, baseOffset, backslashEscapes, options.schemaMap);
}

/**
 * Resolves the active INSERT column <-> value pair for a cursor position or selection range `[selFrom, selTo]`.
 * Works seamlessly on single click, cursor movement, and double-click (including inside quoted strings or functions).
 */
export function findActiveInsertPair(
  statements: InsertStatementInfo[],
  selFrom: number,
  selTo: number,
): ActiveInsertPair | null {
  const from = Math.min(selFrom, selTo);
  const to = Math.max(selFrom, selTo);

  for (const stmt of statements) {
    if (to < stmt.from || from > stmt.to) continue;

    // 1. Check explicit column list spans
    for (const col of stmt.columns) {
      if (from >= col.from && to <= col.to) {
        const matchingValues: InsertValueSpan[] = [];
        for (const row of stmt.rows) {
          const val = row.values[col.index];
          if (val) matchingValues.push(val);
        }
        return {
          statement: stmt,
          activeSide: 'column',
          columnIndex: col.index,
          columnName: col.name,
          columnSpan: col,
          activeValue: matchingValues[0] ?? null,
          matchingValues,
          columnCount: stmt.columnCount,
          isOverflow: false,
          fromSchema: false,
        };
      }
    }

    // 2. Check value spans in all rows
    for (const row of stmt.rows) {
      if (to < row.from || from > row.to) continue;
      for (const val of row.values) {
        const insideSlot = from >= val.slotFrom && to <= val.slotTo;
        const insideExpr = !val.empty && from >= val.from && to <= val.to;
        if (insideExpr || insideSlot) {
          const matchingValues: InsertValueSpan[] = [];
          for (const r of stmt.rows) {
            const v = r.values[val.index];
            if (v) matchingValues.push(v);
          }
          return {
            statement: stmt,
            activeSide: 'value',
            columnIndex: val.index,
            columnName: val.columnName,
            columnSpan: val.columnSpan,
            activeValue: val,
            matchingValues,
            columnCount: stmt.columnCount,
            isOverflow: val.isOverflow,
            fromSchema: val.fromSchema,
          };
        }
      }
    }
  }

  return null;
}

/**
 * Smart double-click helper: returns the best target offset to jump to when the user clicks
 * "定位列" (from a value) or "定位值" (from a column).
 */
export function getPairedJumpRange(pair: ActiveInsertPair): { from: number; to: number } | null {
  if (pair.activeSide === 'value') {
    if (!pair.columnSpan) return null;
    return { from: pair.columnSpan.from, to: pair.columnSpan.to };
  }
  const firstVal = pair.matchingValues[0];
  if (!firstVal) return null;
  return { from: firstVal.from, to: firstVal.to };
}
