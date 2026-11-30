import { extractMarkdownSqlBlocksLocal } from './sqlTools';

export interface SqlStatementRange {
  index: number;
  /** First non-whitespace / non-comment token offset (falls back to segment start). */
  from: number;
  /** End offset after last token (including trailing `;` if present). */
  to: number;
  /** Full slice text from `from` to `to`, ready to execute. */
  sql: string;
  /** 1-based start line of `from`. */
  startLine: number;
  /** 1-based end line of `to`. */
  endLine: number;
}

export interface SqlErrorDiagnostic {
  from: number;
  to: number;
  message: string;
}

export interface UpdateSetAssignment {
  tableName: string;
  schemaName: string | null;
  aliasName: string | null;
  columnName: string;
  colFrom: number;
  colTo: number;
  valFrom: number;
  valTo: number;
  slotFrom: number;
  slotTo: number;
  index: number;
  totalAssignments: number;
}

export interface UpdateStatementInfo {
  from: number;
  to: number;
  tableName: string;
  schemaName: string | null;
  aliasName: string | null;
  setFrom: number;
  setTo: number;
  assignments: UpdateSetAssignment[];
}

export interface ActiveUpdatePair {
  statement: UpdateStatementInfo;
  assignment: UpdateSetAssignment;
  activeSide: 'column' | 'value';
}

export interface HoverIdentifierContext {
  /** The hovered token text (unquoted). */
  word: string;
  from: number;
  to: number;
  /** Optional qualifier before `.` (table name or alias, unquoted). */
  qualifier: string | null;
  /** True if followed immediately by `.` (i.e. this word IS a qualifier/alias/table). */
  isQualifier: boolean;
}

type LexKind =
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
  | 'eq'
  | 'semi'
  | 'other';

interface LexToken {
  kind: LexKind;
  from: number;
  to: number;
  text: string;
  upper: string;
}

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
  const c = ch.charCodeAt(0);
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c === 36 || c >= 0x80;
}

function isIdentPart(ch: string): boolean {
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
  const c = ch.charCodeAt(0);
  return c >= 48 && c <= 57;
}

function isSpace(ch: string): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f' || ch === '\v';
}

function lexSql(sql: string, baseOffset: number, backslashEscapes: boolean): LexToken[] {
  const tokens: LexToken[] = [];
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    if (isSpace(ch)) {
      i += 1;
      continue;
    }
    const next = i + 1 < n ? sql[i + 1] : '';

    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }
    if (ch === '#' && next !== '{' && next !== '>' && next !== '-') {
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      continue;
    }

    // Oracle q-quote literal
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
      tokens.push({ kind: 'string', from: baseOffset + start, to: baseOffset + i, text, upper: text });
      continue;
    }

    // Prefixed string literal
    if (
      (ch === 'N' || ch === 'n' || ch === 'E' || ch === 'e' || ch === 'X' || ch === 'x' || ch === 'B' || ch === 'b') &&
      next === "'" &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      const start = i;
      const allowBs = backslashEscapes || ch === 'E' || ch === 'e';
      i += 2;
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
      tokens.push({ kind: 'string', from: baseOffset + start, to: baseOffset + i, text, upper: text });
      continue;
    }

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
      tokens.push({ kind: 'string', from: baseOffset + start, to: baseOffset + i, text, upper: text });
      continue;
    }

    // PostgreSQL dollar-quoted string
    if (ch === '$') {
      const m = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i, Math.min(n, i + 64)));
      if (m) {
        const tag = m[0];
        const start = i;
        i += tag.length;
        const endIdx = sql.indexOf(tag, i);
        i = endIdx >= 0 ? endIdx + tag.length : n;
        const text = sql.slice(start, i);
        tokens.push({ kind: 'string', from: baseOffset + start, to: baseOffset + i, text, upper: text });
        continue;
      }
    }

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
      tokens.push({ kind: 'quoted', from: baseOffset + start, to: baseOffset + i, text, upper: text.toUpperCase() });
      continue;
    }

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
    if (ch === '=') {
      tokens.push({ kind: 'eq', from: baseOffset + i, to: baseOffset + i + 1, text: '=', upper: '=' });
      i += 1;
      continue;
    }
    if (ch === ';') {
      tokens.push({ kind: 'semi', from: baseOffset + i, to: baseOffset + i + 1, text: ';', upper: ';' });
      i += 1;
      continue;
    }

    if (isDigit(ch)) {
      const start = i;
      i += 1;
      while (i < n && (isDigit(sql[i]) || sql[i] === '.' || sql[i] === '_')) {
        if (sql[i] === '.' && !isDigit(sql[i + 1] ?? '')) break;
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'number', from: baseOffset + start, to: baseOffset + i, text, upper: text.toUpperCase() });
      continue;
    }

    if (isIdentStart(ch)) {
      const start = i;
      i += 1;
      while (i < n && isIdentPart(sql[i])) i += 1;
      const text = sql.slice(start, i);
      tokens.push({ kind: 'word', from: baseOffset + start, to: baseOffset + i, text, upper: text.toUpperCase() });
      continue;
    }

    tokens.push({ kind: 'other', from: baseOffset + i, to: baseOffset + i + 1, text: ch, upper: ch });
    i += 1;
  }

  return tokens;
}

function buildLineStarts(text: string): number[] {
  const starts: number[] = [0];
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '\n') starts.push(i + 1);
  }
  return starts;
}

function offsetToLine(lineStarts: number[], offset: number): number {
  let lo = 0;
  let hi = lineStarts.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lineStarts[mid] <= offset) lo = mid + 1;
    else hi = mid - 1;
  }
  return Math.max(1, hi + 1);
}

// ==================== 1. SQL Statement Splitter (D8) ====================

/**
 * Splits a SQL (or Markdown fenced SQL) document into individual executable statements with
 * exact character offsets and 1-based line ranges. Respects strings, dollar-quotes, and comments.
 */
export function splitSqlStatementsWithRanges(
  docText: string,
  options: { engineKey?: string; fileKind?: string } = {},
): SqlStatementRange[] {
  if (!docText) return [];
  const lineStarts = buildLineStarts(docText);
  const results: SqlStatementRange[] = [];

  const splitSlice = (slice: string, baseOffset: number, engineKey?: string) => {
    const tokens = lexSql(slice, baseOffset, usesBackslashEscapes(engineKey));
    if (tokens.length === 0) return;

    let stmtFirst: LexToken | null = null;
    let stmtLast: LexToken | null = null;
    let parenDepth = 0;

    const flush = (endTok: LexToken) => {
      if (!stmtFirst || !stmtLast) return;
      const from = stmtFirst.from;
      const to = endTok.to;
      const sql = docText.slice(from, to).trim();
      if (sql) {
        results.push({
          index: results.length,
          from,
          to,
          sql,
          startLine: offsetToLine(lineStarts, from),
          endLine: offsetToLine(lineStarts, Math.max(from, to - 1)),
        });
      }
      stmtFirst = null;
      stmtLast = null;
    };

    for (const tok of tokens) {
      if (tok.kind === 'lparen') parenDepth += 1;
      else if (tok.kind === 'rparen' && parenDepth > 0) parenDepth -= 1;

      if (tok.kind === 'semi' && parenDepth === 0) {
        if (stmtFirst && stmtLast) {
          flush(tok);
        }
        continue;
      }

      if (!stmtFirst) stmtFirst = tok;
      stmtLast = tok;
    }

    if (stmtFirst && stmtLast) {
      flush(stmtLast);
    }
  };

  if (options.fileKind === 'markdown') {
    const blocks = extractMarkdownSqlBlocksLocal(docText);
    for (const blk of blocks) {
      const sLineIdx = Math.max(0, blk.contentStartLine - 1);
      const eLineIdx = Math.min(lineStarts.length - 1, blk.contentEndLine - 1);
      const sliceFrom = lineStarts[sLineIdx] ?? 0;
      const sliceTo = eLineIdx + 1 < lineStarts.length ? lineStarts[eLineIdx + 1] : docText.length;
      if (sliceTo > sliceFrom) {
        splitSlice(docText.slice(sliceFrom, sliceTo), sliceFrom, blk.language || options.engineKey);
      }
    }
    return results;
  }

  splitSlice(docText, 0, options.engineKey);
  return results;
}

/** Finds the statement containing `offset`, or the nearest preceding statement on the same line. */
export function findStatementAtOffset(
  statements: SqlStatementRange[],
  offset: number,
  docText?: string,
): SqlStatementRange | null {
  if (statements.length === 0) return null;

  // 1. Direct containment (inclusive of end offset)
  for (const s of statements) {
    if (offset >= s.from && offset <= s.to) return s;
  }

  // 2. Same line as statement start/end (e.g. cursor in leading indentation or trailing whitespace)
  if (docText) {
    const lineStart = docText.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
    const rawLineEnd = docText.indexOf('\n', offset);
    const lineEnd = rawLineEnd === -1 ? docText.length : rawLineEnd;
    for (const s of statements) {
      if (s.to >= lineStart && s.from <= lineEnd) {
        return s;
      }
    }
  }

  // 3. Nearest preceding statement if cursor sits right after `;` in whitespace
  let best: SqlStatementRange | null = null;
  for (const s of statements) {
    if (s.from <= offset) best = s;
    else break;
  }
  return best ?? statements[0];
}

// ==================== 2. DB Error Position Parser (D9) ====================

/**
 * Parses database error messages (MySQL/TiDB, PostgreSQL/Kingbase/Gauss, Oracle/Dameng,
 * SQLite, SQL Server) and maps them to a `[from, to]` character range inside the document.
 */
export function parseSqlErrorDiagnostic(
  errorMessage: string,
  statementSql: string,
  statementFrom: number,
  docLength: number,
): SqlErrorDiagnostic | null {
  const msg = (errorMessage || '').trim();
  if (!msg || !statementSql) return null;

  const clampRange = (from: number, to: number): SqlErrorDiagnostic => {
    const f = Math.max(0, Math.min(from, docLength));
    const t = Math.max(f, Math.min(to, docLength));
    return { from: f, to: Math.max(t, Math.min(docLength, f + 1)), message: msg };
  };

  const lines = statementSql.split('\n');
  const lineOffset = (oneBasedLine: number): { start: number; end: number } | null => {
    if (oneBasedLine < 1 || oneBasedLine > lines.length) return null;
    let acc = 0;
    for (let i = 0; i < oneBasedLine - 1; i += 1) {
      acc += lines[i].length + 1;
    }
    const lineText = lines[oneBasedLine - 1];
    const leadWs = lineText.length - lineText.trimStart().length;
    const trimEndLen = lineText.trimEnd().length;
    const start = acc + (trimEndLen > leadWs ? leadWs : 0);
    const end = acc + Math.max(start - acc + 1, trimEndLen);
    return { start, end };
  };

  // 1) PostgreSQL / Kingbase / OpenGauss: `Position: 42` or `character 42`
  const pgPos = /\b(?:Position|character)\s*[: ]\s*(\d+)\b/i.exec(msg);
  if (pgPos) {
    const rel = Math.max(0, Number(pgPos[1]) - 1);
    if (Number.isFinite(rel) && rel <= statementSql.length) {
      let end = rel + 1;
      while (end < statementSql.length && isIdentPart(statementSql[end])) end += 1;
      return clampRange(statementFrom + rel, statementFrom + Math.max(end, rel + 1));
    }
  }

  // 2) Oracle / Dameng: `line 3, column 12` or `第 3 行, 第 12 列` / `第3行附近`
  const lineColMatch =
    /(?:line\s*(\d+)\s*,\s*col(?:umn)?\s*(\d+)|第\s*(\d+)\s*行[,，\s]*第\s*(\d+)\s*列)/i.exec(msg);
  if (lineColMatch) {
    const ln = Number(lineColMatch[1] || lineColMatch[3]);
    const col = Number(lineColMatch[2] || lineColMatch[4]);
    const lo = lineOffset(ln);
    if (lo) {
      let acc = 0;
      for (let i = 0; i < ln - 1; i += 1) acc += lines[i].length + 1;
      const rel = acc + Math.max(0, col - 1);
      let end = rel + 1;
      while (end < statementSql.length && isIdentPart(statementSql[end])) end += 1;
      return clampRange(statementFrom + rel, statementFrom + Math.max(end, rel + 1));
    }
  }

  // 3) MySQL / MariaDB / TiDB / SQLite / PG: `near '...' at line N` or `near "..."`
  const nearMatch = /near\s+(?:'([^']*)'|"([^"]*)")/i.exec(msg);
  const atLineMatch = /(?:at\s+line\s+(\d+)|\bLINE\s+(\d+)\s*:|第\s*(\d+)\s*行)/i.exec(msg);
  const nearToken = (nearMatch?.[1] ?? nearMatch?.[2] ?? '').trim();
  const parsedLine = atLineMatch ? Number(atLineMatch[1] || atLineMatch[2] || atLineMatch[3]) : null;

  if (parsedLine && parsedLine >= 1 && parsedLine <= lines.length) {
    const lo = lineOffset(parsedLine);
    if (lo) {
      if (nearToken) {
        const lineText = lines[parsedLine - 1];
        const firstPart = nearToken.split(/\r?\n/)[0]?.trim() ?? '';
        const idxInLine = firstPart ? lineText.indexOf(firstPart) : -1;
        if (idxInLine >= 0) {
          let acc = 0;
          for (let i = 0; i < parsedLine - 1; i += 1) acc += lines[i].length + 1;
          const rel = acc + idxInLine;
          return clampRange(statementFrom + rel, statementFrom + rel + firstPart.length);
        }
      }
      return clampRange(statementFrom + lo.start, statementFrom + lo.end);
    }
  }

  // 4) Token-only errors: SQLite `near "foo"`, MySQL `Unknown column 'foo'`, `Table 'db.foo' doesn't exist`
  const unknownSym =
    /(?:unknown\s+column|no\s+such\s+column|column|table|relation)\s+['"`]([^'"`\s]+)['"`]/i.exec(msg);
  const tokenToFind = nearToken || (unknownSym?.[1]?.split('.').pop() ?? '');
  if (tokenToFind) {
    const escaped = tokenToFind.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const re = new RegExp(`\\b${escaped}\\b`, 'i');
    const found = re.exec(statementSql);
    if (found) {
      return clampRange(
        statementFrom + found.index,
        statementFrom + found.index + found[0].length,
      );
    }
    const rawIdx = statementSql.indexOf(tokenToFind);
    if (rawIdx >= 0) {
      return clampRange(
        statementFrom + rawIdx,
        statementFrom + rawIdx + tokenToFind.length,
      );
    }
  }

  // 5) Fallback: highlight first line of the failed statement so the user sees which statement failed
  const firstLine = lineOffset(1);
  if (firstLine) {
    return clampRange(statementFrom + firstLine.start, statementFrom + firstLine.end);
  }
  return clampRange(statementFrom, Math.min(statementFrom + statementSql.length, docLength));
}

// ==================== 3. UPDATE ... SET Parser & Completion Context (D11) ====================

const UPDATE_CLAUSE_END = new Set(['WHERE', 'ORDER', 'LIMIT', 'RETURNING', 'FROM', 'OUTPUT']);

function readSingleIdent(
  tokens: LexToken[],
  idx: number,
  fullText: string,
  baseOffset: number,
): { name: string; from: number; to: number; nextIdx: number } | null {
  const tok = tokens[idx];
  if (!tok) return null;
  if (tok.kind === 'word' || tok.kind === 'quoted') {
    return { name: unquoteIdent(tok.text), from: tok.from, to: tok.to, nextIdx: idx + 1 };
  }
  if (tok.kind === 'lbracket') {
    let j = idx + 1;
    while (j < tokens.length && tokens[j].kind !== 'rbracket' && tokens[j].kind !== 'semi') j += 1;
    if (j < tokens.length && tokens[j].kind === 'rbracket' && j > idx + 1) {
      const raw = fullText.slice(tok.from - baseOffset, tokens[j].to - baseOffset);
      return { name: unquoteIdent(raw), from: tok.from, to: tokens[j].to, nextIdx: j + 1 };
    }
  }
  return null;
}

/** Parses `UPDATE [db.]table [AS alias] SET col = expr, ... [WHERE ...]` statements. */
export function parseUpdateStatements(
  docText: string,
  options: { engineKey?: string; fileKind?: string; baseOffset?: number } = {},
): UpdateStatementInfo[] {
  if (!docText) return [];
  const baseOffset = options.baseOffset ?? 0;
  const results: UpdateStatementInfo[] = [];

  const parseSlice = (slice: string, sliceBase: number, engineKey?: string) => {
    const tokens = lexSql(slice, sliceBase, usesBackslashEscapes(engineKey));
    let i = 0;

    while (i < tokens.length) {
      const tok = tokens[i];
      if (tok.kind !== 'word' || tok.upper !== 'UPDATE') {
        i += 1;
        continue;
      }
      const prev = i > 0 ? tokens[i - 1] : null;
      if (
        prev &&
        (prev.kind === 'dot' ||
          (prev.kind === 'word' &&
            (prev.upper === 'ON' ||
              prev.upper === 'BEFORE' ||
              prev.upper === 'AFTER' ||
              prev.upper === 'OF' ||
              prev.upper === 'FOR' ||
              prev.upper === 'DO' ||
              prev.upper === 'KEY' ||
              prev.upper === 'GRANT' ||
              prev.upper === 'REVOKE')))
      ) {
        i += 1;
        continue;
      }

      let cursor = i + 1;
      // Optional MySQL/SQLite modifiers
      while (
        cursor < tokens.length &&
        tokens[cursor].kind === 'word' &&
        (tokens[cursor].upper === 'LOW_PRIORITY' ||
          tokens[cursor].upper === 'IGNORE' ||
          tokens[cursor].upper === 'ONLY' ||
          tokens[cursor].upper === 'OR')
      ) {
        if (tokens[cursor].upper === 'OR') cursor += 2;
        else cursor += 1;
      }

      const firstIdent = readSingleIdent(tokens, cursor, slice, sliceBase);
      if (!firstIdent) {
        i += 1;
        continue;
      }
      let schemaName: string | null = null;
      let tableName = firstIdent.name;
      cursor = firstIdent.nextIdx;
      while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
        const seg = readSingleIdent(tokens, cursor + 1, slice, sliceBase);
        if (!seg) break;
        schemaName = tableName;
        tableName = seg.name;
        cursor = seg.nextIdx;
      }

      let aliasName: string | null = null;
      if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'AS') {
        const al = readSingleIdent(tokens, cursor + 1, slice, sliceBase);
        if (al) {
          aliasName = al.name;
          cursor = al.nextIdx;
        }
      } else if (
        tokens[cursor]?.kind === 'word' &&
        tokens[cursor].upper !== 'SET' &&
        tokens[cursor].upper !== 'JOIN' &&
        tokens[cursor].upper !== 'LEFT' &&
        tokens[cursor].upper !== 'RIGHT' &&
        tokens[cursor].upper !== 'INNER'
      ) {
        aliasName = tokens[cursor].text;
        cursor += 1;
      }

      // Skip optional JOIN clauses until SET
      let parenDepth = 0;
      while (cursor < tokens.length) {
        const t = tokens[cursor];
        if (parenDepth === 0 && (t.kind === 'semi' || (t.kind === 'word' && t.upper === 'SET'))) break;
        if (t.kind === 'lparen') parenDepth += 1;
        else if (t.kind === 'rparen' && parenDepth > 0) parenDepth -= 1;
        cursor += 1;
      }

      if (tokens[cursor]?.kind !== 'word' || tokens[cursor].upper !== 'SET') {
        i += 1;
        continue;
      }

      const setFrom = tokens[cursor].to;
      cursor += 1;

      const rawAssignments: Array<{
        columnName: string;
        colFrom: number;
        colTo: number;
        valFrom: number;
        valTo: number;
        slotFrom: number;
        slotTo: number;
      }> = [];

      let setEndPos = setFrom;
      while (cursor < tokens.length) {
        const t = tokens[cursor];
        if (t.kind === 'semi' || (t.kind === 'word' && UPDATE_CLAUSE_END.has(t.upper))) {
          break;
        }

        // Read `col` or `alias.col`
        let colIdent = readSingleIdent(tokens, cursor, slice, sliceBase);
        if (!colIdent) break;
        const assignSlotFrom = colIdent.from;
        cursor = colIdent.nextIdx;
        while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
          const nextId = readSingleIdent(tokens, cursor + 1, slice, sliceBase);
          if (!nextId) break;
          colIdent = nextId;
          cursor = nextId.nextIdx;
        }

        if (tokens[cursor]?.kind !== 'eq') {
          break;
        }
        const eqTok = tokens[cursor];
        cursor += 1;

        // Read RHS expression until top-level `,`, clause keyword, or `;`
        let pDepth = 0;
        let bDepth = 0;
        let firstVal: LexToken | null = null;
        let lastVal: LexToken | null = null;

        while (cursor < tokens.length) {
          const vt = tokens[cursor];
          if (pDepth === 0 && bDepth === 0) {
            if (vt.kind === 'comma' || vt.kind === 'semi') break;
            if (vt.kind === 'word' && UPDATE_CLAUSE_END.has(vt.upper)) break;
          }
          if (vt.kind === 'lparen') pDepth += 1;
          else if (vt.kind === 'rparen' && pDepth > 0) pDepth -= 1;
          else if (vt.kind === 'lbracket') bDepth += 1;
          else if (vt.kind === 'rbracket' && bDepth > 0) bDepth -= 1;

          if (!firstVal) firstVal = vt;
          lastVal = vt;
          cursor += 1;
        }

        const valFrom = firstVal ? firstVal.from : eqTok.to;
        const valTo = lastVal ? lastVal.to : eqTok.to;
        const slotTo =
          tokens[cursor]?.kind === 'comma'
            ? tokens[cursor].from
            : lastVal
              ? lastVal.to
              : eqTok.to;
        setEndPos = slotTo;

        rawAssignments.push({
          columnName: colIdent.name,
          colFrom: colIdent.from,
          colTo: colIdent.to,
          valFrom,
          valTo,
          slotFrom: assignSlotFrom,
          slotTo,
        });

        if (tokens[cursor]?.kind === 'comma') {
          cursor += 1;
          continue;
        }
        break;
      }

      if (rawAssignments.length > 0) {
        const total = rawAssignments.length;
        results.push({
          from: tok.from,
          to: setEndPos,
          tableName,
          schemaName,
          aliasName,
          setFrom,
          setTo: setEndPos,
          assignments: rawAssignments.map((a, idx) => ({
            tableName,
            schemaName,
            aliasName,
            columnName: a.columnName,
            colFrom: a.colFrom,
            colTo: a.colTo,
            valFrom: a.valFrom,
            valTo: a.valTo,
            slotFrom: a.slotFrom,
            slotTo: a.slotTo,
            index: idx,
            totalAssignments: total,
          })),
        });
        i = Math.max(i + 1, cursor);
      } else {
        i += 1;
      }
    }
  };

  if (options.fileKind === 'markdown') {
    const lineStarts = buildLineStarts(docText);
    const blocks = extractMarkdownSqlBlocksLocal(docText);
    for (const blk of blocks) {
      const sIdx = Math.max(0, blk.contentStartLine - 1);
      const eIdx = Math.min(lineStarts.length - 1, blk.contentEndLine - 1);
      const sFrom = lineStarts[sIdx] ?? 0;
      const sTo = eIdx + 1 < lineStarts.length ? lineStarts[eIdx + 1] : docText.length;
      if (sTo > sFrom) {
        parseSlice(docText.slice(sFrom, sTo), baseOffset + sFrom, blk.language || options.engineKey);
      }
    }
    return results;
  }

  parseSlice(docText, baseOffset, options.engineKey);
  return results;
}

export function findActiveUpdatePair(
  statements: UpdateStatementInfo[],
  selFrom: number,
  selTo: number,
): ActiveUpdatePair | null {
  const from = Math.min(selFrom, selTo);
  const to = Math.max(selFrom, selTo);
  for (const stmt of statements) {
    if (to < stmt.from || from > stmt.to) continue;
    for (const a of stmt.assignments) {
      if (from >= a.colFrom && to <= a.colTo) {
        return { statement: stmt, assignment: a, activeSide: 'column' };
      }
      if (from >= a.valFrom && to <= a.slotTo) {
        return { statement: stmt, assignment: a, activeSide: 'value' };
      }
    }
  }
  return null;
}

/**
 * Checks if `cursorPos` inside a SQL window is right inside an `UPDATE <table> SET ...`
 * left-hand column position (right after `SET` or `,`), returning the target table name.
 */
export function detectUpdateSetColumnTarget(sqlBeforeCursor: string): string | null {
  // Look back to the start of the current statement
  const lastSemi = sqlBeforeCursor.lastIndexOf(';');
  const stmtPrefix = lastSemi >= 0 ? sqlBeforeCursor.slice(lastSemi + 1) : sqlBeforeCursor;
  const m =
    /\bupdate\s+(?:(?:low_priority|ignore|only)\s+)*(?:[`"\[]?[A-Za-z0-9_$]+[`"\]]?\s*\.\s*)?([`"\[]?[A-Za-z0-9_$]+[`"\]]?)(?:\s+(?:as\s+)?(?!set\b)[A-Za-z0-9_$]+)?\s+set\b([\s\S]*)$/i.exec(
      stmtPrefix,
    );
  if (!m) return null;

  const afterSet = m[2];
  // If we've already entered WHERE / ORDER BY / LIMIT, we're no longer in SET
  if (/\b(?:where|order\s+by|limit|returning)\b/i.test(afterSet)) return null;

  // Walk afterSet outside quotes/parens to see if we're on the LHS (before `=`) of an assignment
  let inQuote: string | null = null;
  let parenDepth = 0;
  let seenEqInCurrentItem = false;
  for (let i = 0; i < afterSet.length; i += 1) {
    const ch = afterSet[i];
    if (inQuote) {
      if (ch === '\\' && inQuote === "'") {
        i += 1;
        continue;
      }
      if (ch === inQuote) {
        if (afterSet[i + 1] === inQuote) {
          i += 1;
          continue;
        }
        inQuote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      inQuote = ch;
      continue;
    }
    if (ch === '(') parenDepth += 1;
    else if (ch === ')' && parenDepth > 0) parenDepth -= 1;
    else if (parenDepth === 0) {
      if (ch === '=') seenEqInCurrentItem = true;
      else if (ch === ',') seenEqInCurrentItem = false;
    }
  }

  if (seenEqInCurrentItem) return null;
  return unquoteIdent(m[1]);
}

// ==================== 4. Hover & Ctrl+Click Identifier Resolver (D7 & D10) ====================

/**
 * Extracts the SQL identifier under `pos` (ignoring string literals and comments), along with
 * any `qualifier.` preceding it or `.` following it.
 */
export function extractHoverIdentifierAtPos(
  docText: string,
  pos: number,
  engineKey?: string,
): HoverIdentifierContext | null {
  if (!docText || pos < 0 || pos > docText.length) return null;

  // Lex a bounded window around `pos` so even huge files stay instant
  const winStart = Math.max(0, pos - 4096);
  const winEnd = Math.min(docText.length, pos + 1024);
  // Align winStart to a line start for clean `--` comment handling
  const alignedStart = winStart > 0 ? Math.max(0, docText.lastIndexOf('\n', winStart - 1) + 1) : 0;
  const slice = docText.slice(alignedStart, winEnd);
  const tokens = lexSql(slice, alignedStart, usesBackslashEscapes(engineKey));

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i];
    if (pos < tok.from || pos > tok.to) continue;
    if (tok.kind !== 'word' && tok.kind !== 'quoted') return null;

    const word = unquoteIdent(tok.text);
    if (!word) return null;

    let qualifier: string | null = null;
    if (i >= 2 && tokens[i - 1].kind === 'dot' && (tokens[i - 2].kind === 'word' || tokens[i - 2].kind === 'quoted')) {
      qualifier = unquoteIdent(tokens[i - 2].text);
    }
    const isQualifier = i + 1 < tokens.length && tokens[i + 1].kind === 'dot';

    return {
      word,
      from: tok.from,
      to: tok.to,
      qualifier,
      isQualifier,
    };
  }

  return null;
}
