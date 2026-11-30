export interface InsertColumnSpan {
  name: string;
  raw: string;
  from: number;
  to: number;
  index: number;
}

export interface InsertValueSpan {
  index: number;
  rowIndex: number;
  from: number;
  to: number;
  slotFrom: number;
  slotTo: number;
  empty: boolean;
  columnName: string | null;
  columnSpan: InsertColumnSpan | null;
  isOverflow: boolean;
}

export interface InsertRowSpan {
  rowIndex: number;
  from: number;
  to: number;
  values: InsertValueSpan[];
}

export interface InsertStatementInfo {
  from: number;
  to: number;
  tableName: string;
  schemaName: string | null;
  columnCount: number;
  columns: InsertColumnSpan[];
  rows: InsertRowSpan[];
  sourceKind: 'values' | 'select';
}

export interface ActiveInsertPair {
  statement: InsertStatementInfo;
  activeSide: 'value' | 'column';
  columnIndex: number;
  columnName: string | null;
  columnSpan: InsertColumnSpan | null;
  activeValue: InsertValueSpan | null;
  matchingValues: InsertValueSpan[];
  columnCount: number;
  isOverflow: boolean;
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

function unquoteIdentifier(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2) {
    if (s.startsWith('`') && s.endsWith('`')) return s.slice(1, -1).replace(/``/g, '`');
    if (s.startsWith('"') && s.endsWith('"')) return s.slice(1, -1).replace(/""/g, '"');
    if (s.startsWith('[') && s.endsWith(']')) return s.slice(1, -1).replace(/\]\]/g, ']');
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

function tokenizeSql(sql: string): SqlToken[] {
  const tokens: SqlToken[] = [];
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    if (isWhitespace(ch)) {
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
      tokens.push({ kind: 'string', from: start, to: i, text, upper: text });
      continue;
    }

    // Prefixed single-quoted string
    if (
      (ch === 'N' || ch === 'n' || ch === 'E' || ch === 'e' || ch === 'X' || ch === 'x' || ch === 'B' || ch === 'b') &&
      next === "'" &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      const start = i;
      i += 2;
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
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
      tokens.push({ kind: 'string', from: start, to: i, text, upper: text });
      continue;
    }

    if (ch === "'") {
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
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
      tokens.push({ kind: 'string', from: start, to: i, text, upper: text });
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
        tokens.push({ kind: 'string', from: start, to: i, text, upper: text });
        continue;
      }
    }

    if (ch === '`' || ch === '"') {
      const q = ch;
      const start = i;
      i += 1;
      while (i < n) {
        if (q === '"' && sql[i] === '\\' && i + 1 < n) {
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
      tokens.push({ kind: 'quoted', from: start, to: i, text, upper: text.toUpperCase() });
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
    if (ch === '[') {
      tokens.push({ kind: 'lbracket', from: i, to: i + 1, text: '[', upper: '[' });
      i += 1;
      continue;
    }
    if (ch === ']') {
      tokens.push({ kind: 'rbracket', from: i, to: i + 1, text: ']', upper: ']' });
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
    if (ch === ';') {
      tokens.push({ kind: 'semi', from: i, to: i + 1, text: ';', upper: ';' });
      i += 1;
      continue;
    }

    if (isDigit(ch)) {
      const start = i;
      i += 1;
      while (
        i < n &&
        (isDigit(sql[i]) ||
          sql[i] === '.' ||
          sql[i] === '_' ||
          sql[i] === 'x' ||
          sql[i] === 'X' ||
          (sql[i] >= 'a' && sql[i] <= 'f') ||
          (sql[i] >= 'A' && sql[i] <= 'F'))
      ) {
        if (sql[i] === '.' && !isDigit(sql[i + 1] ?? '')) break;
        i += 1;
      }
      if ((sql[i] === 'e' || sql[i] === 'E') && (isDigit(sql[i + 1] ?? '') || sql[i + 1] === '+' || sql[i + 1] === '-')) {
        i += 1;
        if (sql[i] === '+' || sql[i] === '-') i += 1;
        while (i < n && isDigit(sql[i])) i += 1;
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

    tokens.push({ kind: 'other', from: i, to: i + 1, text: ch, upper: ch });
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

function readIdentifier(tokens: SqlToken[], idx: number, fullText: string): ParsedIdentifier | null {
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
      const raw = fullText.slice(tok.from, tokens[j].to);
      return {
        name: unquoteIdentifier(raw),
        raw,
        from: tok.from,
        to: tokens[j].to,
        nextIdx: j + 1,
      };
    }
  }
  return null;
}

function readQualifiedTableName(tokens: SqlToken[], idx: number, fullText: string) {
  const parts: ParsedIdentifier[] = [];
  let cursor = idx;
  const first = readIdentifier(tokens, cursor, fullText);
  if (!first) return null;
  parts.push(first);
  cursor = first.nextIdx;

  while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
    const seg = readIdentifier(tokens, cursor + 1, fullText);
    if (!seg) break;
    parts.push(seg);
    cursor = seg.nextIdx;
  }

  return {
    schemaName: parts.length >= 2 ? parts[parts.length - 2].name : null,
    tableName: parts[parts.length - 1].name,
    nextIdx: cursor,
  };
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

function parseColumnList(tokens: SqlToken[], lparenIdx: number, fullText: string) {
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
    if (tok.kind === 'semi') return null;

    let ident = readIdentifier(tokens, cursor, fullText);
    if (!ident) return null;
    cursor = ident.nextIdx;

    while (cursor < tokens.length && tokens[cursor].kind === 'dot') {
      const nextIdent = readIdentifier(tokens, cursor + 1, fullText);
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
): InsertValueSpan {
  const colSpan = columns[index] ?? null;
  const empty = !firstTok || !lastTok;
  return {
    index,
    rowIndex,
    from: firstTok ? firstTok.from : slotTo,
    to: lastTok ? lastTok.to : slotTo,
    slotFrom,
    slotTo,
    empty,
    columnName: colSpan ? colSpan.name : null,
    columnSpan: colSpan,
    isOverflow: columns.length > 0 && index >= columns.length,
  };
}

function parseValuesTuple(
  tokens: SqlToken[],
  lparenIdx: number,
  rowIndex: number,
  columns: InsertColumnSpan[],
) {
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
        values.push(makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns));
        slotStart = tok.to;
        firstTok = null;
        lastTok = null;
        i += 1;
        continue;
      }
      if (tok.kind === 'rparen') {
        if (firstTok || values.length > 0) {
          values.push(makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns));
        }
        return {
          row: { rowIndex, from: openTok.from, to: tok.to, values },
          nextIdx: i + 1,
          closed: true,
        };
      }
      if (tok.kind === 'semi') {
        if (firstTok || values.length > 0) {
          values.push(makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, tok.from, columns));
        }
        return values.length > 0
          ? { row: { rowIndex, from: openTok.from, to: tok.from, values }, nextIdx: i, closed: false }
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

  if (firstTok || values.length > 0) {
    const endPos = lastTok ? lastTok.to : slotStart;
    values.push(makeValueSpan(values.length, rowIndex, firstTok, lastTok, slotStart, endPos, columns));
    return { row: { rowIndex, from: openTok.from, to: endPos, values }, nextIdx: i, closed: false };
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

function parseInsertSelectList(tokens: SqlToken[], selectIdx: number, columns: InsertColumnSpan[]) {
  let i = selectIdx + 1;
  if (tokens[i]?.kind === 'word' && (tokens[i].upper === 'DISTINCT' || tokens[i].upper === 'ALL')) i += 1;
  if (tokens[i]?.kind === 'word' && tokens[i].upper === 'TOP') {
    i += 1;
    if (tokens[i]?.kind === 'lparen') i = skipBalancedParens(tokens, i);
    else if (tokens[i]?.kind === 'number') i += 1;
    if (tokens[i]?.kind === 'word' && tokens[i].upper === 'PERCENT') i += 1;
    if (tokens[i]?.kind === 'word' && tokens[i].upper === 'WITH' && tokens[i + 1]?.upper === 'TIES') i += 2;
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
      if (tok.kind === 'semi' || (tok.kind === 'word' && SELECT_CLAUSE_END_KEYWORDS.has(tok.upper))) break;
      if (tok.kind === 'comma') {
        rawItems.push({ first: firstTok, last: lastTok, slotFrom: slotStart, slotTo: tok.from });
        slotStart = tok.to;
        firstTok = null;
        lastTok = null;
        i += 1;
        continue;
      }
      if (tok.kind === 'other' && tok.text === '*' && (!firstTok || lastTok?.kind === 'dot')) {
        hasWildcard = true;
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
    rawItems.push({ first: firstTok, last: lastTok, slotFrom: slotStart, slotTo: lastTok ? lastTok.to : slotStart });
  }
  if (rawItems.length === 0) return null;

  const values = rawItems.map((it, idx) =>
    makeValueSpan(idx, 0, it.first, it.last, it.slotFrom, it.slotTo, columns),
  );
  return {
    row: { rowIndex: 0, from: listStart, to: values[values.length - 1].slotTo, values },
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
): { stmt: InsertStatementInfo; nextIdx: number } | null {
  let cursor = startIdx;
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'OVERWRITE') cursor += 1;
  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'TABLE') cursor += 1;

  const tbl = readQualifiedTableName(tokens, cursor, fullText);
  if (!tbl) return null;
  cursor = tbl.nextIdx;

  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'PARTITION' && tokens[cursor + 1]?.kind === 'lparen') {
    cursor = skipBalancedParens(tokens, cursor + 1);
  }

  if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'AS') {
    const aliasIdent = readIdentifier(tokens, cursor + 1, fullText);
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

  if (tokens[cursor]?.kind !== 'lparen') return null;
  const parsedCols = parseColumnList(tokens, cursor, fullText);
  if (!parsedCols || parsedCols.columns.length === 0) return null;
  const columns = parsedCols.columns;
  cursor = parsedCols.nextIdx;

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

  const kw = tokens[cursor];
  if (!kw || kw.kind !== 'word') return null;

  if (kw.upper === 'VALUES' || kw.upper === 'VALUE') {
    cursor += 1;
    const rows: InsertRowSpan[] = [];
    while (cursor < tokens.length) {
      if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'ROW' && tokens[cursor + 1]?.kind === 'lparen') {
        cursor += 1;
      }
      if (tokens[cursor]?.kind !== 'lparen') break;
      const parsedRow = parseValuesTuple(tokens, cursor, rows.length, columns);
      if (!parsedRow) break;
      rows.push(parsedRow.row);
      cursor = parsedRow.nextIdx;
      if (!parsedRow.closed) break;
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
    return {
      stmt: {
        from: stmtFrom,
        to: rows[rows.length - 1].to,
        tableName: tbl.tableName,
        schemaName: tbl.schemaName,
        columnCount: columns.length,
        columns,
        rows,
        sourceKind: 'values',
      },
      nextIdx: cursor,
    };
  }

  if (kw.upper === 'SELECT') {
    const parsedSelect = parseInsertSelectList(tokens, cursor, columns);
    if (!parsedSelect) return null;
    return {
      stmt: {
        from: stmtFrom,
        to: parsedSelect.row.to,
        tableName: tbl.tableName,
        schemaName: tbl.schemaName,
        columnCount: columns.length,
        columns,
        rows: [parsedSelect.row],
        sourceKind: 'select',
      },
      nextIdx: parsedSelect.nextIdx,
    };
  }

  return null;
}

export function parseInsertStatements(sql: string): InsertStatementInfo[] {
  if (!sql || sql.length > 400_000) return [];
  const tokens = tokenizeSql(sql);
  const results: InsertStatementInfo[] = [];
  let i = 0;

  while (i < tokens.length) {
    const tok = tokens[i];
    if (tok.kind !== 'word' || (tok.upper !== 'INSERT' && tok.upper !== 'REPLACE')) {
      i += 1;
      continue;
    }
    if (tok.upper === 'REPLACE' && tokens[i + 1]?.kind === 'lparen') {
      i += 1;
      continue;
    }
    const prev = i > 0 ? tokens[i - 1] : null;
    if (prev && (prev.kind === 'dot' || (prev.kind === 'word' && SKIP_PREV_KEYWORDS.has(prev.upper)))) {
      i += 1;
      continue;
    }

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
        if (t.kind === 'word' && t.upper === 'SELECT') break;
        if (t.kind === 'word' && t.upper === 'INTO') {
          const parsed = parseSingleInsertBody(tokens, j + 1, t.from, sql);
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

    if (tokens[cursor]?.kind === 'word' && tokens[cursor].upper === 'INTO') cursor += 1;

    const parsed = parseSingleInsertBody(tokens, cursor, tok.from, sql);
    if (parsed) {
      results.push(parsed.stmt);
      i = Math.max(i + 1, parsed.nextIdx);
    } else {
      i += 1;
    }
  }

  return results;
}

export function findActiveInsertPair(
  statements: InsertStatementInfo[],
  selFrom: number,
  selTo: number,
): ActiveInsertPair | null {
  const from = Math.min(selFrom, selTo);
  const to = Math.max(selFrom, selTo);

  for (const stmt of statements) {
    if (to < stmt.from || from > stmt.to) continue;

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
        };
      }
    }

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
          };
        }
      }
    }
  }

  return null;
}
