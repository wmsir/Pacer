/**
 * Smart JOIN ON Whole-Clause Recommender & Configurable SQL Style Formatter Profiles.
 *
 * Pure TypeScript module with zero Vue/DOM runtime dependencies so it runs
 * identically in the desktop UI bundle and under Node native `node --test`.
 */

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

export interface ForeignKeyLike {
  name?: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
  onDelete?: string | null;
  onUpdate?: string | null;
}

export interface VirtualFkRule {
  id?: string;
  sourceTablePattern: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  enabled?: boolean;
  note?: string;
}

export interface ReferencedTableAlias {
  tableName: string;
  schemaName?: string;
  alias: string;
  explicitAlias: boolean;
}

export type SmartJoinOrigin = 'physical_fk' | 'virtual_fk' | 'convention';

export interface SmartJoinSuggestion {
  insertText: string;
  label: string;
  detail: string;
  targetTable: string;
  targetAlias: string;
  leftExpr: string;
  rightExpr: string;
  origin: SmartJoinOrigin;
  score: number;
  reason?: string;
}

export interface SuggestSmartJoinOptions {
  sqlBeforeCursor: string;
  typedPrefix?: string;
  schemaMap: Record<string, string[]>;
  foreignKeyMap?: Record<string, ForeignKeyLike[]>;
  virtualFkRules?: VirtualFkRule[];
  engineKey?: string;
  storage?: StorageLike | null;
}

export const VIRTUAL_FK_STORAGE_KEY = 'pacer.virtualFks.v1';
export const SQL_FORMATTER_PROFILE_STORAGE_KEY = 'pacer.sqlFormatterProfile.v1';

// ==================== Shared Lexer Helpers ====================

type RawTokenKind =
  | 'word'
  | 'quoted_ident'
  | 'string'
  | 'placeholder'
  | 'number'
  | 'operator'
  | 'lparen'
  | 'rparen'
  | 'comma'
  | 'dot'
  | 'semicolon'
  | 'line_comment'
  | 'block_comment'
  | 'other';

interface RawSqlToken {
  kind: RawTokenKind;
  text: string;
  upper: string;
  from: number;
  to: number;
}

function isIdentStart(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c >= 0x80;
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

function isWhitespace(ch: string): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r' || ch === '\f';
}

function unquoteSqlIdent(raw: string): string {
  if (raw.length < 2) return raw;
  if (raw.startsWith('`') && raw.endsWith('`')) {
    return raw.slice(1, -1).replace(/``/g, '`');
  }
  if (raw.startsWith('"') && raw.endsWith('"')) {
    return raw.slice(1, -1).replace(/""/g, '"');
  }
  if (raw.startsWith('[') && raw.endsWith(']')) {
    return raw.slice(1, -1).replace(/\]\]/g, ']');
  }
  return raw;
}

function formatSqlIdentifierForJoin(name: string, engineKey?: string): string {
  if (/^[A-Za-z_][A-Za-z0-9_$]*$/.test(name)) {
    return name;
  }
  const eng = (engineKey || 'mysql').toLowerCase();
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    return `[${name.replace(/\]/g, ']]')}]`;
  }
  if (
    eng.includes('postgres') ||
    eng.includes('kingbase') ||
    eng.includes('gauss') ||
    eng.includes('oracle') ||
    eng.includes('dameng') ||
    eng.includes('dm')
  ) {
    return `"${name.replace(/"/g, '""')}"`;
  }
  return `\`${name.replace(/`/g, '``')}\``;
}

function tokenizeSql(sql: string): RawSqlToken[] {
  const tokens: RawSqlToken[] = [];
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    if (isWhitespace(ch)) {
      i += 1;
      continue;
    }
    const next = i + 1 < n ? sql[i + 1] : '';

    // 1. Line comment `-- ...`
    if (ch === '-' && next === '-') {
      const start = i;
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      const text = sql.slice(start, i).replace(/\r$/, '');
      tokens.push({ kind: 'line_comment', text, upper: text, from: start, to: i });
      continue;
    }

    // 2. Block comment `/* ... */`
    if (ch === '/' && next === '*') {
      const start = i;
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      if (i < n) i += 2;
      const text = sql.slice(start, i);
      tokens.push({ kind: 'block_comment', text, upper: text, from: start, to: i });
      continue;
    }

    // 3. MyBatis `#{...}` or `${...}` placeholder
    if ((ch === '#' || ch === '$') && next === '{') {
      const start = i;
      i += 2;
      while (i < n && sql[i] !== '}') i += 1;
      if (i < n) i += 1;
      const text = sql.slice(start, i);
      tokens.push({ kind: 'placeholder', text, upper: text, from: start, to: i });
      continue;
    }

    // 4. MySQL `# ...` line comment (only when not `#{` and not Postgres JSON `#>`/`#>>`)
    if (ch === '#' && next !== '>') {
      const start = i;
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      const text = sql.slice(start, i).replace(/\r$/, '');
      tokens.push({ kind: 'line_comment', text, upper: text, from: start, to: i });
      continue;
    }

    // 5. Dollar-quoted string `$tag$...$tag$`
    if (ch === '$') {
      const tagMatch = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i));
      if (tagMatch) {
        const start = i;
        const tag = tagMatch[0];
        i += tag.length;
        const closeIdx = sql.indexOf(tag, i);
        i = closeIdx >= 0 ? closeIdx + tag.length : n;
        const text = sql.slice(start, i);
        tokens.push({ kind: 'string', text, upper: text, from: start, to: i });
        continue;
      }
    }

    // 6. Prefixed string literal `N'...'`, `E'...'`, `B'...'`, `X'...'`
    if (
      (ch === 'N' || ch === 'n' || ch === 'E' || ch === 'e' || ch === 'B' || ch === 'b' || ch === 'X' || ch === 'x') &&
      next === "'"
    ) {
      const start = i;
      i += 2;
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === "'") {
          i += 1;
          if (i < n && sql[i] === "'") {
            i += 1;
            continue;
          }
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'string', text, upper: text, from: start, to: i });
      continue;
    }

    // 7. Single-quoted string literal `'...'`
    if (ch === "'") {
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === "'") {
          i += 1;
          if (i < n && sql[i] === "'") {
            i += 1;
            continue;
          }
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'string', text, upper: text, from: start, to: i });
      continue;
    }

    // 8. Quoted identifiers: `` `...` ``, `"..."`, `[...]`
    if (ch === '`' || ch === '"') {
      const quote = ch;
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === quote) {
          i += 1;
          if (i < n && sql[i] === quote) {
            i += 1;
            continue;
          }
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'quoted_ident', text, upper: text.toUpperCase(), from: start, to: i });
      continue;
    }

    if (ch === '[') {
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === ']') {
          i += 1;
          if (i < n && sql[i] === ']') {
            i += 1;
            continue;
          }
          break;
        }
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'quoted_ident', text, upper: text.toUpperCase(), from: start, to: i });
      continue;
    }

    // 9. Named `:param` placeholder (avoid `::` PG cast and `:=` assignment)
    if (ch === ':' && next !== ':' && next !== '=' && isIdentStart(next)) {
      const prev = i > 0 ? sql[i - 1] : '';
      if (prev !== ':' && !isIdentPart(prev)) {
        const start = i;
        i += 2;
        while (i < n && isIdentPart(sql[i])) i += 1;
        const text = sql.slice(start, i);
        tokens.push({ kind: 'placeholder', text, upper: text, from: start, to: i });
        continue;
      }
    }

    // 10. Positional `?` placeholder
    if (ch === '?') {
      tokens.push({ kind: 'placeholder', text: '?', upper: '?', from: i, to: i + 1 });
      i += 1;
      continue;
    }

    // 11. Punctuation
    if (ch === '(') {
      tokens.push({ kind: 'lparen', text: '(', upper: '(', from: i, to: i + 1 });
      i += 1;
      continue;
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen', text: ')', upper: ')', from: i, to: i + 1 });
      i += 1;
      continue;
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma', text: ',', upper: ',', from: i, to: i + 1 });
      i += 1;
      continue;
    }
    if (ch === '.') {
      tokens.push({ kind: 'dot', text: '.', upper: '.', from: i, to: i + 1 });
      i += 1;
      continue;
    }
    if (ch === ';') {
      tokens.push({ kind: 'semicolon', text: ';', upper: ';', from: i, to: i + 1 });
      i += 1;
      continue;
    }

    // 12. Numbers (including hex 0x.. and floats)
    if (isDigit(ch)) {
      const start = i;
      if (ch === '0' && (next === 'x' || next === 'X')) {
        i += 2;
        while (i < n && /[0-9a-fA-F]/.test(sql[i])) i += 1;
      } else {
        while (i < n && isDigit(sql[i])) i += 1;
        if (i < n && sql[i] === '.' && i + 1 < n && isDigit(sql[i + 1])) {
          i += 1;
          while (i < n && isDigit(sql[i])) i += 1;
        }
        if (i < n && (sql[i] === 'e' || sql[i] === 'E')) {
          const expStart = i;
          i += 1;
          if (i < n && (sql[i] === '+' || sql[i] === '-')) i += 1;
          if (i < n && isDigit(sql[i])) {
            while (i < n && isDigit(sql[i])) i += 1;
          } else {
            i = expStart;
          }
        }
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'number', text, upper: text, from: start, to: i });
      continue;
    }

    // 13. Multi-character & single-character operators
    const three = sql.slice(i, i + 3);
    if (three === '->>' || three === '#>>' || three === '!~*') {
      tokens.push({ kind: 'operator', text: three, upper: three, from: i, to: i + 3 });
      i += 3;
      continue;
    }
    const two = sql.slice(i, i + 2);
    if (
      two === '::' ||
      two === ':=' ||
      two === '<>' ||
      two === '!=' ||
      two === '<=' ||
      two === '>=' ||
      two === '||' ||
      two === '&&' ||
      two === '->' ||
      two === '#>' ||
      two === '~*' ||
      two === '!~' ||
      two === '<<' ||
      two === '>>'
    ) {
      tokens.push({ kind: 'operator', text: two, upper: two, from: i, to: i + 2 });
      i += 2;
      continue;
    }
    if ('=<>+-*/%~&|^!@'.includes(ch)) {
      tokens.push({ kind: 'operator', text: ch, upper: ch, from: i, to: i + 1 });
      i += 1;
      continue;
    }

    // 14. Words / Identifiers
    if (isIdentStart(ch)) {
      const start = i;
      i += 1;
      while (i < n && isIdentPart(sql[i])) i += 1;
      const text = sql.slice(start, i);
      tokens.push({ kind: 'word', text, upper: text.toUpperCase(), from: start, to: i });
      continue;
    }

    tokens.push({ kind: 'other', text: ch, upper: ch, from: i, to: i + 1 });
    i += 1;
  }

  return tokens;
}

// ==================== Part 1: Smart JOIN ON Whole-Clause Recommender ====================

const ALIAS_STOP_KEYWORDS = new Set([
  'ON',
  'USING',
  'WHERE',
  'JOIN',
  'INNER',
  'LEFT',
  'RIGHT',
  'FULL',
  'CROSS',
  'OUTER',
  'NATURAL',
  'STRAIGHT_JOIN',
  'GROUP',
  'ORDER',
  'HAVING',
  'LIMIT',
  'OFFSET',
  'FETCH',
  'UNION',
  'EXCEPT',
  'INTERSECT',
  'SET',
  'VALUES',
  'SELECT',
  'FROM',
  'INTO',
  'WINDOW',
  'QUALIFY',
  'FOR',
  'LOCK',
  'FORCE',
  'USE',
  'IGNORE',
  'INDEX',
  'PARTITION',
  'LATERAL',
  'RETURNING',
  'AS',
  'AND',
  'OR',
  'NOT',
  'THEN',
  'ELSE',
  'END',
  'WHEN',
  'CASE',
  'WITH',
  'UPDATE',
  'DELETE',
  'INSERT',
]);

const RESERVED_SHORT_ALIASES = new Set([
  'as',
  'at',
  'by',
  'do',
  'go',
  'if',
  'in',
  'is',
  'no',
  'of',
  'on',
  'or',
  'to',
  'all',
  'and',
  'any',
  'asc',
  'avg',
  'end',
  'for',
  'key',
  'max',
  'min',
  'not',
  'row',
  'set',
  'sum',
  'top',
]);

function isIdentToken(tok: RawSqlToken | undefined): tok is RawSqlToken {
  return Boolean(tok && (tok.kind === 'word' || tok.kind === 'quoted_ident'));
}

function parseTablesFromTokenSlice(tokens: RawSqlToken[]): ReferencedTableAlias[] {
  const results: ReferencedTableAlias[] = [];
  const seenKeys = new Set<string>();

  const pushRef = (ref: ReferencedTableAlias) => {
    const key = `${ref.tableName.toLowerCase()}|${ref.alias.toLowerCase()}`;
    if (seenKeys.has(key)) return;
    seenKeys.add(key);
    results.push(ref);
  };

  let i = 0;
  let inFromCommaList = false;

  const tryReadTableRef = (startIdx: number): { ref: ReferencedTableAlias; nextIdx: number } | null => {
    let idx = startIdx;
    const first = tokens[idx];
    if (!isIdentToken(first)) return null;
    if (first.kind === 'word' && ALIAS_STOP_KEYWORDS.has(first.upper)) return null;

    let schemaName: string | undefined;
    let tableName = unquoteSqlIdent(first.text);
    idx += 1;

    // Support schema.table or catalog.schema.table
    while (tokens[idx]?.kind === 'dot' && isIdentToken(tokens[idx + 1])) {
      schemaName = schemaName ? `${schemaName}.${tableName}` : tableName;
      tableName = unquoteSqlIdent(tokens[idx + 1].text);
      idx += 2;
    }

    let alias = tableName;
    let explicitAlias = false;

    const maybeAs = tokens[idx];
    if (maybeAs && maybeAs.kind === 'word' && maybeAs.upper === 'AS') {
      const aliasTok = tokens[idx + 1];
      if (isIdentToken(aliasTok)) {
        alias = unquoteSqlIdent(aliasTok.text);
        explicitAlias = true;
        idx += 2;
      }
    } else if (
      maybeAs &&
      isIdentToken(maybeAs) &&
      !(maybeAs.kind === 'word' && ALIAS_STOP_KEYWORDS.has(maybeAs.upper))
    ) {
      alias = unquoteSqlIdent(maybeAs.text);
      explicitAlias = true;
      idx += 1;
    }

    return {
      ref: {
        tableName,
        ...(schemaName ? { schemaName } : {}),
        alias,
        explicitAlias,
      },
      nextIdx: idx,
    };
  };

  while (i < tokens.length) {
    const tok = tokens[i];

    // Skip balanced parentheses at this scope level (already split by caller for open scopes)
    if (tok.kind === 'lparen') {
      let depth = 1;
      i += 1;
      while (i < tokens.length && depth > 0) {
        if (tokens[i].kind === 'lparen') depth += 1;
        else if (tokens[i].kind === 'rparen') depth -= 1;
        i += 1;
      }
      continue;
    }

    if (tok.kind === 'word') {
      if (tok.upper === 'FROM') {
        inFromCommaList = true;
        const parsed = tryReadTableRef(i + 1);
        if (parsed) {
          pushRef(parsed.ref);
          i = parsed.nextIdx;
          continue;
        }
        i += 1;
        continue;
      }

      if (tok.upper === 'JOIN' || tok.upper === 'STRAIGHT_JOIN') {
        inFromCommaList = false;
        const parsed = tryReadTableRef(i + 1);
        if (parsed) {
          pushRef(parsed.ref);
          i = parsed.nextIdx;
          continue;
        }
        i += 1;
        continue;
      }

      if (
        tok.upper === 'WHERE' ||
        tok.upper === 'GROUP' ||
        tok.upper === 'ORDER' ||
        tok.upper === 'HAVING' ||
        tok.upper === 'LIMIT' ||
        tok.upper === 'UNION' ||
        tok.upper === 'EXCEPT' ||
        tok.upper === 'INTERSECT' ||
        tok.upper === 'SET' ||
        tok.upper === 'VALUES'
      ) {
        inFromCommaList = false;
      }
    }

    if (tok.kind === 'comma' && inFromCommaList) {
      const parsed = tryReadTableRef(i + 1);
      if (parsed) {
        pushRef(parsed.ref);
        i = parsed.nextIdx;
        continue;
      }
    }

    i += 1;
  }

  return results;
}

/**
 * Parses `FROM tbl [AS] alias` and preceding `JOIN tbl [AS] alias` in the current
 * SQL statement before the cursor, handling quoted identifiers and ignoring
 * string literals and comments.
 */
export function extractReferencedTablesAndAliases(sqlFragment: string): ReferencedTableAlias[] {
  if (!sqlFragment) return [];
  const rawTokens = tokenizeSql(sqlFragment).filter(
    (t) => t.kind !== 'line_comment' && t.kind !== 'block_comment',
  );
  if (rawTokens.length === 0) return [];

  // Keep only the current statement after the last top-level semicolon
  let stmtStart = 0;
  let depth = 0;
  for (let i = 0; i < rawTokens.length; i += 1) {
    const t = rawTokens[i];
    if (t.kind === 'lparen') depth += 1;
    else if (t.kind === 'rparen') depth = Math.max(0, depth - 1);
    else if (t.kind === 'semicolon' && depth === 0) {
      stmtStart = i + 1;
    }
  }
  const stmtTokens = rawTokens.slice(stmtStart);
  if (stmtTokens.length === 0) return [];

  // Track open parenthesis scopes so if cursor is inside an unclosed subquery
  // `(SELECT ... FROM sub s JOIN |)`, we extract from that active scope first.
  const openScopes: RawSqlToken[][] = [[]];
  for (let i = 0; i < stmtTokens.length; i += 1) {
    const t = stmtTokens[i];
    if (t.kind === 'lparen') {
      openScopes.push([]);
    } else if (t.kind === 'rparen') {
      if (openScopes.length > 1) {
        const closed = openScopes.pop()!;
        const parent = openScopes[openScopes.length - 1];
        parent.push(
          { kind: 'lparen', text: '(', upper: '(', from: t.from, to: t.from },
          ...closed,
          t,
        );
      }
    } else {
      openScopes[openScopes.length - 1].push(t);
    }
  }

  for (let s = openScopes.length - 1; s >= 0; s -= 1) {
    const found = parseTablesFromTokenSlice(openScopes[s]);
    if (found.length > 0) return found;
  }
  return [];
}

function getSafeStorage(storage?: StorageLike | null): StorageLike | null {
  if (storage !== undefined) return storage;
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis && globalThis.localStorage) {
      return globalThis.localStorage as unknown as StorageLike;
    }
  } catch {
    // Ignore restricted environments
  }
  return null;
}

/**
 * Loads Virtual FK rules from `localStorage` key `'pacer.virtualFks.v1'`.
 * Supports raw array JSON or `{ rules: [...] }` wrapper safely.
 */
export function loadVirtualFkRules(storage?: StorageLike | null): VirtualFkRule[] {
  const store = getSafeStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(VIRTUAL_FK_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    const list = Array.isArray(parsed)
      ? parsed
      : parsed && typeof parsed === 'object' && Array.isArray((parsed as { rules?: unknown }).rules)
        ? (parsed as { rules: unknown[] }).rules
        : [];
    const out: VirtualFkRule[] = [];
    for (const item of list) {
      if (!item || typeof item !== 'object') continue;
      const obj = item as Record<string, unknown>;
      const sourceTablePattern = String(
        obj.sourceTablePattern ?? obj.sourceTable ?? obj.fromTable ?? '',
      ).trim();
      const sourceColumn = String(obj.sourceColumn ?? obj.fromColumn ?? '').trim();
      const targetTable = String(obj.targetTable ?? obj.toTable ?? '').trim();
      const targetColumn = String(obj.targetColumn ?? obj.toColumn ?? '').trim();
      if (!sourceTablePattern || !sourceColumn || !targetTable || !targetColumn) continue;
      out.push({
        id: obj.id ? String(obj.id) : undefined,
        sourceTablePattern,
        sourceColumn,
        targetTable,
        targetColumn,
        enabled: obj.enabled !== false,
        note: obj.note ? String(obj.note) : undefined,
      });
    }
    return out;
  } catch {
    return [];
  }
}

function bareTableName(name: string): string {
  const trimmed = name.trim();
  const dot = trimmed.lastIndexOf('.');
  return dot >= 0 ? trimmed.slice(dot + 1) : trimmed;
}

function matchesTablePattern(pattern: string, tableName: string): boolean {
  const pat = bareTableName(pattern).toLowerCase();
  const tbl = bareTableName(tableName).toLowerCase();
  if (!pat || !tbl) return false;
  if (pat === '*') return true;
  if (!pat.includes('*')) return pat === tbl;
  const escaped = pat.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
  return new RegExp(`^${escaped}$`, 'i').test(tbl);
}

function singularizeWord(word: string): string {
  const low = word.toLowerCase();
  if (low.length <= 2) return low;
  if (low.endsWith('ies') && low.length > 4) {
    return `${low.slice(0, -3)}y`;
  }
  if (
    (low.endsWith('ses') ||
      low.endsWith('xes') ||
      low.endsWith('zes') ||
      low.endsWith('ches') ||
      low.endsWith('shes')) &&
    low.length > 4
  ) {
    return low.slice(0, -2);
  }
  if (low.endsWith('s') && !low.endsWith('ss') && !low.endsWith('us') && !low.endsWith('is')) {
    return low.slice(0, -1);
  }
  return low;
}

function stripCommonTablePrefix(bareLower: string): string {
  const prefixes = ['tbl_', 'tb_', 't_', 'sys_', 'biz_', 'app_', 'dim_', 'fact_', 'ods_', 'dwd_'];
  for (const p of prefixes) {
    if (bareLower.startsWith(p) && bareLower.length > p.length + 1) {
      return bareLower.slice(p.length);
    }
  }
  return bareLower;
}

function extractTableStems(tableName: string): Set<string> {
  const stems = new Set<string>();
  const bare = bareTableName(tableName).toLowerCase();
  if (!bare) return stems;
  const addVariants = (name: string) => {
    stems.add(name);
    const sing = singularizeWord(name);
    stems.add(sing);
    // Words ending in -ses / -ces / -ges (e.g. warehouses -> warehouse, databases -> database)
    // can drop either just -s or -es depending on whether the singular ends in -e.
    if (name.endsWith('s') && name.length > 3 && !name.endsWith('ss')) {
      stems.add(name.slice(0, -1));
    }
    if (
      (name.endsWith('ses') ||
        name.endsWith('xes') ||
        name.endsWith('zes') ||
        name.endsWith('ches') ||
        name.endsWith('shes')) &&
      name.length > 4
    ) {
      stems.add(name.slice(0, -2));
    }
    if (name.includes('_')) {
      const parts = name.split('_').filter(Boolean);
      if (parts.length > 1) {
        const last = parts[parts.length - 1];
        const prefix = parts.slice(0, -1);
        stems.add([...prefix, singularizeWord(last)].join('_'));
        if (last.endsWith('s') && last.length > 3 && !last.endsWith('ss')) {
          stems.add([...prefix, last.slice(0, -1)].join('_'));
        }
      }
    }
  };
  addVariants(bare);
  const stripped = stripCommonTablePrefix(bare);
  if (stripped !== bare) {
    addVariants(stripped);
  }
  return stems;
}

function extractFkStemFromColumn(colName: string): string | null {
  const mSnake = /^(.+?)_id$/i.exec(colName);
  if (mSnake && mSnake[1]) {
    return mSnake[1].toLowerCase();
  }
  const mCamel = /^([a-z][a-zA-Z0-9]+)Id$/.exec(colName);
  if (mCamel && mCamel[1]) {
    return mCamel[1]
      .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
      .toLowerCase();
  }
  return null;
}

/**
 * Generates a short, readable SQL table alias (e.g. `users` -> `u`,
 * `order_items` -> `oi`) while avoiding collisions with already-used aliases
 * (`u` -> `u2`, `u3`, ...) and reserved SQL short keywords.
 */
export function generateTableAlias(tableName: string, usedAliases: ReadonlySet<string>): string {
  const bare = bareTableName(tableName);
  const splitCamel = bare.replace(/([a-z0-9])([A-Z])/g, '$1_$2');
  const segments = splitCamel
    .split(/[_\-\s]+/)
    .map((s) => s.replace(/[^A-Za-z0-9]/g, ''))
    .filter(Boolean);

  let base = '';
  if (segments.length >= 2) {
    base = segments
      .slice(0, 3)
      .map((s) => s[0].toLowerCase())
      .join('');
  } else if (segments.length === 1) {
    base = segments[0][0].toLowerCase();
  } else {
    base = 't';
  }

  if (RESERVED_SHORT_ALIASES.has(base)) {
    const firstWord = (segments[0] ?? bare).toLowerCase().replace(/[^a-z0-9]/g, '');
    const alt = firstWord.slice(0, 3);
    base = alt && !RESERVED_SHORT_ALIASES.has(alt) ? alt : `${base}1`;
  }

  if (!usedAliases.has(base.toLowerCase())) {
    return base;
  }
  let suffix = 2;
  while (usedAliases.has(`${base}${suffix}`.toLowerCase())) {
    suffix += 1;
  }
  return `${base}${suffix}`;
}

interface IndexedSchemaTable {
  canonicalName: string;
  bareLower: string;
  columns: string[];
  colByLower: Map<string, string>;
  stems: Set<string>;
}

function indexSchemaMap(schemaMap: Record<string, string[]>): {
  tables: IndexedSchemaTable[];
  byLower: Map<string, IndexedSchemaTable>;
  byBareLower: Map<string, IndexedSchemaTable>;
} {
  const tables: IndexedSchemaTable[] = [];
  const byLower = new Map<string, IndexedSchemaTable>();
  const byBareLower = new Map<string, IndexedSchemaTable>();

  for (const [rawName, cols] of Object.entries(schemaMap ?? {})) {
    const colList = Array.isArray(cols) ? cols : [];
    const colByLower = new Map<string, string>();
    for (const c of colList) {
      const low = c.toLowerCase();
      if (!colByLower.has(low)) colByLower.set(low, c);
    }
    const bareLow = bareTableName(rawName).toLowerCase();
    const entry: IndexedSchemaTable = {
      canonicalName: rawName,
      bareLower: bareLow,
      columns: colList,
      colByLower,
      stems: extractTableStems(rawName),
    };
    tables.push(entry);
    byLower.set(rawName.toLowerCase(), entry);
    if (!byBareLower.has(bareLow)) {
      byBareLower.set(bareLow, entry);
    }
  }

  return { tables, byLower, byBareLower };
}

function resolveSchemaTable(
  index: ReturnType<typeof indexSchemaMap>,
  name: string,
): IndexedSchemaTable | null {
  const low = name.toLowerCase();
  return index.byLower.get(low) ?? index.byBareLower.get(bareTableName(name).toLowerCase()) ?? null;
}

function resolveColumnName(
  tbl: IndexedSchemaTable | null,
  colName: string,
): string {
  if (!tbl) return colName;
  return tbl.colByLower.get(colName.toLowerCase()) ?? colName;
}

function findPrimaryLikeColumn(tbl: IndexedSchemaTable, preferredStem?: string): string | null {
  const idCol = tbl.colByLower.get('id');
  if (idCol) return idCol;
  if (preferredStem) {
    const stemId = tbl.colByLower.get(`${preferredStem}_id`);
    if (stemId) return stemId;
  }
  const bareSing = singularizeWord(stripCommonTablePrefix(tbl.bareLower));
  const ownId = tbl.colByLower.get(`${bareSing}_id`) ?? tbl.colByLower.get(`${tbl.bareLower}_id`);
  return ownId ?? null;
}

const ORIGIN_DETAIL_LABEL: Record<SmartJoinOrigin, string> = {
  physical_fk: '物理外键关联',
  virtual_fk: '虚拟外键关联',
  convention: '智能字段推导',
};

const ORIGIN_BASE_SCORE: Record<SmartJoinOrigin, number> = {
  physical_fk: 300,
  virtual_fk: 200,
  convention: 100,
};

/**
 * Generates ranked whole-clause SQL JOIN suggestions (e.g. `users u ON u.id = o.user_id`
 * or `order_items oi ON oi.order_id = o.id`) using:
 * 1. Physical Foreign Keys (`foreignKeyMap`, both parent->child & child->parent)
 * 2. Virtual Foreign Keys (`virtualFkRules` or `localStorage['pacer.virtualFks.v1']`)
 * 3. Column naming convention (`<singular>_id` / `<table>_id` inference)
 */
export function suggestSmartJoinClauses(opts: SuggestSmartJoinOptions): SmartJoinSuggestion[] {
  const {
    sqlBeforeCursor,
    typedPrefix = '',
    schemaMap,
    foreignKeyMap = {},
    engineKey,
    storage,
  } = opts;

  const referenced = extractReferencedTablesAndAliases(sqlBeforeCursor);
  if (referenced.length === 0) return [];

  const schemaIdx = indexSchemaMap(schemaMap);
  const usedAliases = new Set<string>();
  const referencedBareLowers = new Set<string>();
  for (const r of referenced) {
    usedAliases.add(r.alias.toLowerCase());
    usedAliases.add(bareTableName(r.tableName).toLowerCase());
    referencedBareLowers.add(bareTableName(r.tableName).toLowerCase());
  }

  const virtualRules = (
    opts.virtualFkRules !== undefined ? opts.virtualFkRules : loadVirtualFkRules(storage)
  ).filter((r) => r && r.enabled !== false);

  const cleanPrefix = typedPrefix.replace(/^[`"'\[\s]+/, '').trim().toLowerCase();

  // Deduplication map keyed by targetTable + targetCol + refAlias + refCol
  const bestByKey = new Map<string, SmartJoinSuggestion>();

  const registerCandidate = (params: {
    targetTableRaw: string;
    targetColRaw: string;
    ref: ReferencedTableAlias;
    refColRaw: string;
    refRecencyIdx: number;
    origin: SmartJoinOrigin;
    directionBonus: number;
    reason: string;
    allowSelfJoin?: boolean;
  }) => {
    const resolvedTarget = resolveSchemaTable(schemaIdx, params.targetTableRaw);
    const targetTable = resolvedTarget ? resolvedTarget.canonicalName : params.targetTableRaw;
    const targetBareLow = bareTableName(targetTable).toLowerCase();
    const refBareLow = bareTableName(params.ref.tableName).toLowerCase();

    if (targetBareLow === refBareLow) {
      if (!params.allowSelfJoin) return;
    } else if (referencedBareLowers.has(targetBareLow)) {
      return;
    }

    const targetCol = resolveColumnName(resolvedTarget, params.targetColRaw);
    const resolvedRef = resolveSchemaTable(schemaIdx, params.ref.tableName);
    const refCol = resolveColumnName(resolvedRef, params.refColRaw);

    if (cleanPrefix) {
      const targetLow = targetTable.toLowerCase();
      if (!targetLow.includes(cleanPrefix) && !targetBareLow.includes(cleanPrefix)) {
        return;
      }
    }

    const targetAlias = generateTableAlias(targetTable, usedAliases);
    const fmtTable = formatSqlIdentifierForJoin(targetTable, engineKey);
    const fmtTargetAlias = formatSqlIdentifierForJoin(targetAlias, engineKey);
    const fmtTargetCol = formatSqlIdentifierForJoin(targetCol, engineKey);
    const fmtRefAlias = formatSqlIdentifierForJoin(params.ref.alias, engineKey);
    const fmtRefCol = formatSqlIdentifierForJoin(refCol, engineKey);

    const leftExpr = `${fmtTargetAlias}.${fmtTargetCol}`;
    const rightExpr = `${fmtRefAlias}.${fmtRefCol}`;
    const insertText = `${fmtTable} ${fmtTargetAlias} ON ${leftExpr} = ${rightExpr}`;

    let score = ORIGIN_BASE_SCORE[params.origin] + params.directionBonus + params.refRecencyIdx * 2;
    if (cleanPrefix) {
      if (targetBareLow.startsWith(cleanPrefix) || targetTable.toLowerCase().startsWith(cleanPrefix)) {
        score += 25;
      }
    }
    if (targetBareLow === refBareLow) {
      score -= 15; // Self-joins rank below cross-table joins of the same origin
    }

    const dedupeKey = `${targetBareLow}|${targetCol.toLowerCase()}|${params.ref.alias.toLowerCase()}|${refCol.toLowerCase()}`;
    const existing = bestByKey.get(dedupeKey);
    if (!existing || score > existing.score) {
      bestByKey.set(dedupeKey, {
        insertText,
        label: insertText,
        detail: ORIGIN_DETAIL_LABEL[params.origin],
        targetTable,
        targetAlias,
        leftExpr,
        rightExpr,
        origin: params.origin,
        score,
        reason: params.reason,
      });
    }
  };

  // Pre-normalize physical FK entries so both `table` and `db.table` keys match cleanly
  const physicalFkEntries: Array<{ sourceTable: string; sourceBareLow: string; fk: ForeignKeyLike }> = [];
  for (const [rawKey, fks] of Object.entries(foreignKeyMap)) {
    if (!Array.isArray(fks)) continue;
    const bareLow = bareTableName(rawKey).toLowerCase();
    for (const fk of fks) {
      if (!fk || !fk.columnName || !fk.referencedTable || !fk.referencedColumn) continue;
      physicalFkEntries.push({ sourceTable: rawKey, sourceBareLow: bareLow, fk });
    }
  }

  for (let rIdx = 0; rIdx < referenced.length; rIdx += 1) {
    const ref = referenced[rIdx];
    const refBareLow = bareTableName(ref.tableName).toLowerCase();
    const refSchema = resolveSchemaTable(schemaIdx, ref.tableName);

    // 1. Physical Foreign Keys (both directions)
    for (const entry of physicalFkEntries) {
      const fk = entry.fk;
      const targetBareLow = bareTableName(fk.referencedTable).toLowerCase();

      // Direction A (Child -> Parent): ref is child having FK -> referencedTable
      if (entry.sourceBareLow === refBareLow) {
        registerCandidate({
          targetTableRaw: fk.referencedTable,
          targetColRaw: fk.referencedColumn,
          ref,
          refColRaw: fk.columnName,
          refRecencyIdx: rIdx,
          origin: 'physical_fk',
          directionBonus: 10,
          reason: `物理外键 ${ref.tableName}.${fk.columnName} → ${fk.referencedTable}.${fk.referencedColumn}`,
          allowSelfJoin: targetBareLow === refBareLow,
        });
      }

      // Direction B (Parent -> Child): entry.sourceTable has FK -> ref.tableName
      if (targetBareLow === refBareLow && entry.sourceBareLow !== refBareLow) {
        registerCandidate({
          targetTableRaw: entry.sourceTable,
          targetColRaw: fk.columnName,
          ref,
          refColRaw: fk.referencedColumn,
          refRecencyIdx: rIdx,
          origin: 'physical_fk',
          directionBonus: 8,
          reason: `物理外键 ${entry.sourceTable}.${fk.columnName} → ${ref.tableName}.${fk.referencedColumn}`,
          allowSelfJoin: false,
        });
      }
    }

    // 2. Virtual Foreign Key Rules (both directions)
    for (const rule of virtualRules) {
      const ruleTargetBareLow = bareTableName(rule.targetTable).toLowerCase();

      // Direction A (Child -> Parent): ref matches sourceTablePattern and owns sourceColumn
      if (matchesTablePattern(rule.sourceTablePattern, ref.tableName)) {
        const hasSourceCol = !refSchema || refSchema.colByLower.has(rule.sourceColumn.toLowerCase());
        if (hasSourceCol) {
          const isExplicitSelf =
            ruleTargetBareLow === refBareLow &&
            bareTableName(rule.sourceTablePattern).toLowerCase() === refBareLow;
          registerCandidate({
            targetTableRaw: rule.targetTable,
            targetColRaw: rule.targetColumn,
            ref,
            refColRaw: rule.sourceColumn,
            refRecencyIdx: rIdx,
            origin: 'virtual_fk',
            directionBonus: 10,
            reason: `虚拟外键 ${rule.sourceTablePattern}.${rule.sourceColumn} → ${rule.targetTable}.${rule.targetColumn}`,
            allowSelfJoin: isExplicitSelf,
          });
        }
      }

      // Direction B (Parent -> Child): ref is rule.targetTable; find schema tables matching rule.sourceTablePattern with sourceColumn
      if (ruleTargetBareLow === refBareLow) {
        const hasTargetCol = !refSchema || refSchema.colByLower.has(rule.targetColumn.toLowerCase());
        if (hasTargetCol) {
          for (const candidate of schemaIdx.tables) {
            if (candidate.bareLower === refBareLow) continue;
            if (!matchesTablePattern(rule.sourceTablePattern, candidate.canonicalName)) continue;
            if (!candidate.colByLower.has(rule.sourceColumn.toLowerCase())) continue;
            registerCandidate({
              targetTableRaw: candidate.canonicalName,
              targetColRaw: rule.sourceColumn,
              ref,
              refColRaw: rule.targetColumn,
              refRecencyIdx: rIdx,
              origin: 'virtual_fk',
              directionBonus: 8,
              reason: `虚拟外键 ${candidate.canonicalName}.${rule.sourceColumn} → ${ref.tableName}.${rule.targetColumn}`,
              allowSelfJoin: false,
            });
          }
        }
      }
    }

    // 3. Naming Convention Inference (`<singular>_id` / `<table>_id`, both directions)
    if (refSchema) {
      // Direction A (Child -> Parent): inspect ref's *_id columns
      for (const col of refSchema.columns) {
        const stem = extractFkStemFromColumn(col);
        if (!stem) continue;

        if (stem === 'parent' || stem === 'manager' || stem === 'pid') {
          const selfPk = findPrimaryLikeColumn(refSchema);
          if (selfPk && selfPk.toLowerCase() !== col.toLowerCase()) {
            registerCandidate({
              targetTableRaw: refSchema.canonicalName,
              targetColRaw: selfPk,
              ref,
              refColRaw: col,
              refRecencyIdx: rIdx,
              origin: 'convention',
              directionBonus: 4,
              reason: `自关联字段推导 ${ref.tableName}.${col} → ${ref.tableName}.${selfPk}`,
              allowSelfJoin: true,
            });
          }
          continue;
        }

        const singStem = singularizeWord(stem);
        for (const candidate of schemaIdx.tables) {
          if (candidate.bareLower === refBareLow) continue;
          if (!candidate.stems.has(stem) && !candidate.stems.has(singStem)) continue;
          const pkCol = findPrimaryLikeColumn(candidate, singStem);
          if (!pkCol) continue;
          registerCandidate({
            targetTableRaw: candidate.canonicalName,
            targetColRaw: pkCol,
            ref,
            refColRaw: col,
            refRecencyIdx: rIdx,
            origin: 'convention',
            directionBonus: 6,
            reason: `字段命名推导 ${ref.tableName}.${col} → ${candidate.canonicalName}.${pkCol}`,
            allowSelfJoin: false,
          });
        }
      }

      // Direction B (Parent -> Child): inspect other tables having `<refStem>_id` referencing ref.id
      const refPk = findPrimaryLikeColumn(refSchema);
      if (refPk) {
        for (const candidate of schemaIdx.tables) {
          if (candidate.bareLower === refBareLow) continue;
          for (const candCol of candidate.columns) {
            const stem = extractFkStemFromColumn(candCol);
            if (!stem) continue;
            if (refSchema.stems.has(stem) || refSchema.stems.has(singularizeWord(stem))) {
              registerCandidate({
                targetTableRaw: candidate.canonicalName,
                targetColRaw: candCol,
                ref,
                refColRaw: refPk,
                refRecencyIdx: rIdx,
                origin: 'convention',
                directionBonus: 4,
                reason: `字段命名推导 ${candidate.canonicalName}.${candCol} → ${ref.tableName}.${refPk}`,
                allowSelfJoin: false,
              });
            }
          }
        }
      }
    }
  }

  return Array.from(bestByKey.values()).sort(
    (a, b) =>
      b.score - a.score ||
      a.targetTable.localeCompare(b.targetTable) ||
      a.insertText.localeCompare(b.insertText),
  );
}

// ==================== Part 2: Configurable SQL Style Formatter Profiles ====================

export interface SqlFormatterProfile {
  presetName: string;
  keywordCase: 'upper' | 'lower' | 'preserve';
  commaStyle: 'trailing' | 'leading';
  indentSize: 2 | 4;
  alignClauses: boolean;
  spaceAroundOperators: boolean;
  newlineBeforeAndOr: boolean;
}

export const BUILTIN_SQL_FORMATTER_PRESETS: ReadonlyArray<SqlFormatterProfile> = [
  {
    presetName: 'DataGrip 标准 (大写+后置逗号)',
    keywordCase: 'upper',
    commaStyle: 'trailing',
    indentSize: 2,
    alignClauses: true,
    spaceAroundOperators: true,
    newlineBeforeAndOr: true,
  },
  {
    presetName: '紧凑小写风格',
    keywordCase: 'lower',
    commaStyle: 'trailing',
    indentSize: 2,
    alignClauses: false,
    spaceAroundOperators: true,
    newlineBeforeAndOr: false,
  },
  {
    presetName: '数据仓库前导逗号风格 (Leading Comma)',
    keywordCase: 'upper',
    commaStyle: 'leading',
    indentSize: 4,
    alignClauses: true,
    spaceAroundOperators: true,
    newlineBeforeAndOr: true,
  },
];

export const DEFAULT_SQL_FORMATTER_PROFILE: SqlFormatterProfile = {
  ...BUILTIN_SQL_FORMATTER_PRESETS[0],
};

export function normalizeSqlFormatterProfile(raw: unknown): SqlFormatterProfile {
  const base = { ...DEFAULT_SQL_FORMATTER_PROFILE };
  if (!raw || typeof raw !== 'object') return base;
  const obj = raw as Record<string, unknown>;
  if (typeof obj.presetName === 'string' && obj.presetName.trim()) {
    base.presetName = obj.presetName.trim().slice(0, 80);
  }
  if (obj.keywordCase === 'upper' || obj.keywordCase === 'lower' || obj.keywordCase === 'preserve') {
    base.keywordCase = obj.keywordCase;
  }
  if (obj.commaStyle === 'trailing' || obj.commaStyle === 'leading') {
    base.commaStyle = obj.commaStyle;
  }
  if (obj.indentSize === 2 || obj.indentSize === 4) {
    base.indentSize = obj.indentSize;
  }
  if (typeof obj.alignClauses === 'boolean') {
    base.alignClauses = obj.alignClauses;
  }
  if (typeof obj.spaceAroundOperators === 'boolean') {
    base.spaceAroundOperators = obj.spaceAroundOperators;
  }
  if (typeof obj.newlineBeforeAndOr === 'boolean') {
    base.newlineBeforeAndOr = obj.newlineBeforeAndOr;
  }
  return base;
}

export function loadSqlFormatterProfile(storage?: StorageLike | null): SqlFormatterProfile {
  const store = getSafeStorage(storage);
  if (!store) return { ...DEFAULT_SQL_FORMATTER_PROFILE };
  try {
    const raw = store.getItem(SQL_FORMATTER_PROFILE_STORAGE_KEY);
    if (!raw) return { ...DEFAULT_SQL_FORMATTER_PROFILE };
    return normalizeSqlFormatterProfile(JSON.parse(raw));
  } catch {
    return { ...DEFAULT_SQL_FORMATTER_PROFILE };
  }
}

export function saveSqlFormatterProfile(
  profile: SqlFormatterProfile,
  storage?: StorageLike | null,
): SqlFormatterProfile {
  const normalized = normalizeSqlFormatterProfile(profile);
  const store = getSafeStorage(storage);
  if (store) {
    try {
      store.setItem(SQL_FORMATTER_PROFILE_STORAGE_KEY, JSON.stringify(normalized));
    } catch {
      // Ignore storage quota errors
    }
  }
  return normalized;
}

const SQL_KEYWORDS = new Set([
  'SELECT',
  'DISTINCT',
  'ALL',
  'FROM',
  'WHERE',
  'AND',
  'OR',
  'NOT',
  'IN',
  'IS',
  'NULL',
  'LIKE',
  'ILIKE',
  'RLIKE',
  'SIMILAR',
  'BETWEEN',
  'EXISTS',
  'CASE',
  'WHEN',
  'THEN',
  'ELSE',
  'END',
  'AS',
  'ON',
  'USING',
  'JOIN',
  'INNER',
  'LEFT',
  'RIGHT',
  'FULL',
  'CROSS',
  'OUTER',
  'NATURAL',
  'STRAIGHT_JOIN',
  'GROUP',
  'BY',
  'HAVING',
  'ORDER',
  'ASC',
  'DESC',
  'NULLS',
  'FIRST',
  'LAST',
  'LIMIT',
  'OFFSET',
  'FETCH',
  'NEXT',
  'ROW',
  'ROWS',
  'ONLY',
  'TOP',
  'WITH',
  'RECURSIVE',
  'UNION',
  'INTERSECT',
  'EXCEPT',
  'INSERT',
  'INTO',
  'VALUES',
  'DEFAULT',
  'UPDATE',
  'SET',
  'DELETE',
  'MERGE',
  'CREATE',
  'ALTER',
  'DROP',
  'TABLE',
  'VIEW',
  'INDEX',
  'IF',
  'REPLACE',
  'DUPLICATE',
  'KEY',
  'CONFLICT',
  'DO',
  'NOTHING',
  'RETURNING',
  'OVER',
  'PARTITION',
  'WINDOW',
  'QUALIFY',
  'TRUE',
  'FALSE',
  'CAST',
  'COALESCE',
  'NULLIF',
  'COUNT',
  'SUM',
  'AVG',
  'MIN',
  'MAX',
  'FOR',
  'PRIMARY',
  'FOREIGN',
  'REFERENCES',
  'CONSTRAINT',
  'UNIQUE',
  'CHECK',
  'AUTO_INCREMENT',
  'COMMENT',
  'ENGINE',
  'CHARSET',
  'COLLATE',
  'TRUNCATE',
  'EXPLAIN',
  'ANALYZE',
]);

const SPACE_BEFORE_PAREN_KEYWORDS = new Set([
  'IN',
  'NOT',
  'AS',
  'ON',
  'AND',
  'OR',
  'WHERE',
  'HAVING',
  'VALUES',
  'EXISTS',
  'OVER',
  'USING',
  'FROM',
  'JOIN',
  'INTO',
  'SELECT',
  'SET',
  'CASE',
  'WHEN',
  'THEN',
  'ELSE',
  'BETWEEN',
  'LIKE',
  'ILIKE',
  'RETURN',
  'RETURNING',
  'WITH',
]);

const BINARY_OPERATORS = new Set([
  '=',
  '!=',
  '<>',
  '<',
  '>',
  '<=',
  '>=',
  '+',
  '-',
  '*',
  '/',
  '%',
  ':=',
  '||',
  '&&',
  '<<',
  '>>',
  '~',
  '~*',
  '!~',
  '!~*',
]);

const COMPACT_OPERATORS = new Set(['::', '->', '->>', '#>', '#>>']);

type ClauseKind =
  | 'none'
  | 'with'
  | 'select'
  | 'from'
  | 'join'
  | 'on'
  | 'where'
  | 'group_by'
  | 'having'
  | 'order_by'
  | 'limit'
  | 'union'
  | 'insert'
  | 'values'
  | 'update'
  | 'set'
  | 'delete';

interface FormatToken {
  kind: RawTokenKind;
  text: string;
  upper: string;
  isKeyword: boolean;
  /** Compound keyword phrase normalized to uppercase, e.g. `LEFT JOIN`, `GROUP BY`, `UNION ALL` */
  compoundUpper?: string;
}

function applyKeywordCase(text: string, mode: SqlFormatterProfile['keywordCase']): string {
  if (mode === 'upper') return text.toUpperCase();
  if (mode === 'lower') return text.toLowerCase();
  return text;
}

function prepareFormatTokens(raw: RawSqlToken[], mode: SqlFormatterProfile['keywordCase']): FormatToken[] {
  // First mark which `word` tokens are SQL keywords (never mark words right after `.`)
  const marked: FormatToken[] = [];
  let prevSig: RawSqlToken | null = null;
  for (const tok of raw) {
    const isComment = tok.kind === 'line_comment' || tok.kind === 'block_comment';
    const afterDot = prevSig?.kind === 'dot';
    const isKw = tok.kind === 'word' && !afterDot && SQL_KEYWORDS.has(tok.upper);
    marked.push({
      kind: tok.kind,
      text: isKw ? applyKeywordCase(tok.text, mode) : tok.text,
      upper: tok.upper,
      isKeyword: isKw,
    });
    if (!isComment) {
      prevSig = tok;
    }
  }

  // Merge multi-word SQL clause keywords into single compound keyword tokens
  const merged: FormatToken[] = [];
  let i = 0;
  while (i < marked.length) {
    const t0 = marked[i];
    const t1 = marked[i + 1];
    const t2 = marked[i + 2];
    const t3 = marked[i + 3];

    if (t0.isKeyword) {
      // 4-word: ON DUPLICATE KEY UPDATE
      if (
        t0.upper === 'ON' &&
        t1?.isKeyword &&
        t1.upper === 'DUPLICATE' &&
        t2?.isKeyword &&
        t2.upper === 'KEY' &&
        t3?.isKeyword &&
        t3.upper === 'UPDATE'
      ) {
        merged.push({
          kind: 'word',
          text: `${t0.text} ${t1.text} ${t2.text} ${t3.text}`,
          upper: 'ON DUPLICATE KEY UPDATE',
          compoundUpper: 'ON DUPLICATE KEY UPDATE',
          isKeyword: true,
        });
        i += 4;
        continue;
      }

      // 3-word: LEFT/RIGHT/FULL OUTER JOIN
      if (
        (t0.upper === 'LEFT' || t0.upper === 'RIGHT' || t0.upper === 'FULL') &&
        t1?.isKeyword &&
        t1.upper === 'OUTER' &&
        t2?.isKeyword &&
        t2.upper === 'JOIN'
      ) {
        const phrase = `${t0.upper} OUTER JOIN`;
        merged.push({
          kind: 'word',
          text: `${t0.text} ${t1.text} ${t2.text}`,
          upper: phrase,
          compoundUpper: phrase,
          isKeyword: true,
        });
        i += 3;
        continue;
      }

      // 2-word clause compounds
      if (t1?.isKeyword) {
        const pair = `${t0.upper} ${t1.upper}`;
        if (
          pair === 'INNER JOIN' ||
          pair === 'LEFT JOIN' ||
          pair === 'RIGHT JOIN' ||
          pair === 'FULL JOIN' ||
          pair === 'CROSS JOIN' ||
          pair === 'NATURAL JOIN' ||
          pair === 'GROUP BY' ||
          pair === 'ORDER BY' ||
          pair === 'UNION ALL' ||
          pair === 'INSERT INTO' ||
          pair === 'DELETE FROM' ||
          pair === 'WITH RECURSIVE' ||
          pair === 'ON CONFLICT' ||
          pair === 'FETCH FIRST' ||
          pair === 'FETCH NEXT' ||
          pair === 'SELECT DISTINCT'
        ) {
          merged.push({
            kind: 'word',
            text: `${t0.text} ${t1.text}`,
            upper: pair,
            compoundUpper: pair,
            isKeyword: true,
          });
          i += 2;
          continue;
        }
      }
    }

    merged.push(t0);
    i += 1;
  }

  return merged;
}

const MAJOR_BREAK_CLAUSES = new Set([
  'WITH',
  'WITH RECURSIVE',
  'SELECT',
  'SELECT DISTINCT',
  'FROM',
  'JOIN',
  'INNER JOIN',
  'LEFT JOIN',
  'LEFT OUTER JOIN',
  'RIGHT JOIN',
  'RIGHT OUTER JOIN',
  'FULL JOIN',
  'FULL OUTER JOIN',
  'CROSS JOIN',
  'NATURAL JOIN',
  'STRAIGHT_JOIN',
  'WHERE',
  'GROUP BY',
  'HAVING',
  'ORDER BY',
  'LIMIT',
  'OFFSET',
  'FETCH FIRST',
  'FETCH NEXT',
  'UNION',
  'UNION ALL',
  'INTERSECT',
  'EXCEPT',
  'INSERT INTO',
  'VALUES',
  'UPDATE',
  'SET',
  'DELETE FROM',
  'ON DUPLICATE KEY UPDATE',
  'ON CONFLICT',
  'RETURNING',
  'QUALIFY',
  'WINDOW',
]);

function clauseKindForKeyword(upper: string): ClauseKind | null {
  if (upper === 'WITH' || upper === 'WITH RECURSIVE') return 'with';
  if (upper === 'SELECT' || upper === 'SELECT DISTINCT') return 'select';
  if (upper === 'FROM') return 'from';
  if (upper === 'JOIN' || upper.endsWith(' JOIN') || upper === 'STRAIGHT_JOIN') return 'join';
  if (upper === 'ON') return 'on';
  if (upper === 'WHERE') return 'where';
  if (upper === 'GROUP BY') return 'group_by';
  if (upper === 'HAVING') return 'having';
  if (upper === 'ORDER BY') return 'order_by';
  if (upper === 'LIMIT' || upper === 'OFFSET' || upper === 'FETCH FIRST' || upper === 'FETCH NEXT') return 'limit';
  if (upper === 'UNION' || upper === 'UNION ALL' || upper === 'INTERSECT' || upper === 'EXCEPT') return 'union';
  if (upper === 'INSERT INTO') return 'insert';
  if (upper === 'VALUES') return 'values';
  if (upper === 'UPDATE') return 'update';
  if (upper === 'SET' || upper === 'ON DUPLICATE KEY UPDATE') return 'set';
  if (upper === 'DELETE FROM') return 'delete';
  return null;
}

interface ParenScopeFrame {
  mode: 'subquery' | 'inline';
  prevClause: ClauseKind;
  prevInBetween: boolean;
}

function isUnaryMinusOrStarContext(prev: FormatToken | null, tok: FormatToken): boolean {
  if (tok.text === '*') {
    if (!prev) return true;
    if (
      prev.kind === 'dot' ||
      prev.kind === 'lparen' ||
      prev.kind === 'comma' ||
      (prev.isKeyword && (prev.upper === 'SELECT' || prev.upper === 'SELECT DISTINCT'))
    ) {
      return true;
    }
    return false;
  }
  if (tok.text === '-' || tok.text === '+') {
    if (!prev) return true;
    if (
      prev.kind === 'lparen' ||
      prev.kind === 'comma' ||
      prev.kind === 'operator' ||
      prev.isKeyword
    ) {
      return true;
    }
    return false;
  }
  return false;
}

function nextNonCommentToken(tokens: FormatToken[], fromIdx: number): FormatToken | null {
  for (let k = fromIdx; k < tokens.length; k += 1) {
    if (tokens[k].kind !== 'line_comment' && tokens[k].kind !== 'block_comment') {
      return tokens[k];
    }
  }
  return null;
}

function isClauseMultilineList(clause: ClauseKind, profile: SqlFormatterProfile): boolean {
  if (clause === 'select' || clause === 'group_by' || clause === 'order_by' || clause === 'set') {
    return profile.alignClauses || profile.commaStyle === 'leading';
  }
  if (clause === 'with') {
    return true;
  }
  return false;
}

function formatSingleStatement(tokens: FormatToken[], profile: SqlFormatterProfile): string {
  if (tokens.length === 0) return '';

  const indentUnit = ' '.repeat(profile.indentSize);
  let out = '';
  let indentLevel = 0;
  let currentClause: ClauseKind = 'none';
  let inBetween = false;
  let atLineStart = true;
  let prevSig: FormatToken | null = null;
  let prevRaw: FormatToken | null = null;
  let lastOperatorWasUnary = false;
  const parenStack: ParenScopeFrame[] = [];

  const inInlineParens = (): boolean =>
    parenStack.some((f) => f.mode === 'inline');

  const currentIndent = (extra = 0): string => indentUnit.repeat(Math.max(0, indentLevel + extra));

  const appendNewline = (extraIndent = 0) => {
    out = out.replace(/[ \t]+$/, '');
    if (out.length > 0 && !out.endsWith('\n')) {
      out += '\n';
    }
    out += currentIndent(extraIndent);
    atLineStart = true;
  };

  const ensureSpace = () => {
    if (!atLineStart && out.length > 0 && !out.endsWith(' ') && !out.endsWith('\n') && !out.endsWith('(') && !out.endsWith('.')) {
      out += ' ';
    }
  };

  const writeRaw = (text: string) => {
    out += text;
    atLineStart = text.endsWith('\n');
  };

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i];
    const nextSig = nextNonCommentToken(tokens, i + 1);

    // 1. Line comments `-- ...` / `# ...`
    if (tok.kind === 'line_comment') {
      if (!atLineStart) {
        ensureSpace();
      }
      writeRaw(tok.text);
      appendNewline(
        !inInlineParens() &&
          isClauseMultilineList(currentClause, profile) &&
          currentClause !== 'with'
          ? 1
          : 0,
      );
      prevRaw = tok;
      continue;
    }

    // 2. Block comments `/* ... */`
    if (tok.kind === 'block_comment') {
      if (!atLineStart) ensureSpace();
      writeRaw(tok.text);
      prevRaw = tok;
      continue;
    }

    // 3. Parentheses
    if (tok.kind === 'lparen') {
      const isSubquery =
        nextSig !== null &&
        nextSig.isKeyword &&
        (nextSig.upper === 'SELECT' ||
          nextSig.upper === 'SELECT DISTINCT' ||
          nextSig.upper === 'WITH' ||
          nextSig.upper === 'WITH RECURSIVE');

      const needsSpaceBefore =
        prevSig !== null &&
        (prevSig.kind === 'operator' ||
          prevSig.kind === 'comma' ||
          (prevSig.isKeyword && SPACE_BEFORE_PAREN_KEYWORDS.has(prevSig.upper)) ||
          (currentClause === 'insert' && prevSig.kind === 'word' && !prevSig.isKeyword));

      if (!atLineStart && needsSpaceBefore) {
        ensureSpace();
      }
      writeRaw('(');

      if (isSubquery) {
        parenStack.push({ mode: 'subquery', prevClause: currentClause, prevInBetween: inBetween });
        indentLevel += 1;
        currentClause = 'none';
        inBetween = false;
        appendNewline(0);
      } else {
        parenStack.push({ mode: 'inline', prevClause: currentClause, prevInBetween: inBetween });
      }
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    if (tok.kind === 'rparen') {
      const popped = parenStack.pop();
      if (popped && popped.mode === 'subquery') {
        indentLevel = Math.max(0, indentLevel - 1);
        appendNewline(0);
        writeRaw(')');
        currentClause = popped.prevClause;
        inBetween = popped.prevInBetween;
      } else {
        out = out.replace(/[ \t]+$/, '');
        writeRaw(')');
        if (popped) {
          currentClause = popped.prevClause;
          inBetween = popped.prevInBetween;
        }
      }
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 4. Dot `.`
    if (tok.kind === 'dot') {
      out = out.replace(/[ \t]+$/, '');
      writeRaw('.');
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 5. Comma `,`
    if (tok.kind === 'comma') {
      const insideInline = inInlineParens();
      const multilineList = !insideInline && isClauseMultilineList(currentClause, profile);
      const isValuesRowSep =
        !insideInline && currentClause === 'values' && prevSig?.kind === 'rparen' && nextSig?.kind === 'lparen';

      if (multilineList || isValuesRowSep) {
        const extra = currentClause === 'with' ? 0 : 1;
        if (profile.commaStyle === 'leading') {
          appendNewline(extra);
          writeRaw(', ');
        } else {
          out = out.replace(/[ \t]+$/, '');
          writeRaw(',');
          appendNewline(extra);
        }
      } else {
        out = out.replace(/[ \t]+$/, '');
        writeRaw(', ');
      }
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 6. Major SQL Clauses (outside inline parens)
    if (!inInlineParens() && tok.isKeyword && MAJOR_BREAK_CLAUSES.has(tok.upper)) {
      const nextClause: ClauseKind = clauseKindForKeyword(tok.upper) ?? currentClause;

      // Special case: `INSERT INTO t ... SELECT ...` or `WITH ... SELECT ...`
      if (out.trim().length > 0) {
        appendNewline(0);
      } else if (!atLineStart) {
        appendNewline(0);
      }

      writeRaw(tok.text);
      currentClause = nextClause;
      inBetween = false;

      if (
        (nextClause === 'select' || nextClause === 'group_by' || nextClause === 'order_by' || nextClause === 'set') &&
        profile.alignClauses
      ) {
        appendNewline(1);
      } else if (nextClause === 'values' && nextSig?.kind === 'lparen' && profile.alignClauses) {
        // Check if multi-row VALUES (...), (...)
        let depth = 0;
        let hasMultiRow = false;
        for (let k = i + 1; k < tokens.length; k += 1) {
          const kt = tokens[k];
          if (kt.kind === 'lparen') depth += 1;
          else if (kt.kind === 'rparen') depth = Math.max(0, depth - 1);
          else if (kt.kind === 'comma' && depth === 0) {
            hasMultiRow = true;
            break;
          } else if (kt.isKeyword && MAJOR_BREAK_CLAUSES.has(kt.upper) && depth === 0) {
            break;
          }
        }
        if (hasMultiRow) {
          appendNewline(1);
        }
      }

      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 7. `ON` clause inside JOIN
    if (!inInlineParens() && tok.isKeyword && tok.upper === 'ON' && currentClause === 'join') {
      if (profile.alignClauses) {
        appendNewline(1);
      } else {
        ensureSpace();
      }
      writeRaw(tok.text);
      currentClause = 'on';
      inBetween = false;
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 8. `BETWEEN` tracking & `AND` / `OR` line breaks
    if (tok.isKeyword && tok.upper === 'BETWEEN') {
      ensureSpace();
      writeRaw(tok.text);
      inBetween = true;
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    if (tok.isKeyword && (tok.upper === 'AND' || tok.upper === 'OR')) {
      if (tok.upper === 'AND' && inBetween) {
        inBetween = false;
        ensureSpace();
        writeRaw(tok.text);
        prevSig = tok;
        prevRaw = tok;
        continue;
      }
      if (
        !inInlineParens() &&
        profile.newlineBeforeAndOr &&
        (currentClause === 'where' || currentClause === 'having' || currentClause === 'on')
      ) {
        appendNewline(1);
        writeRaw(tok.text);
        prevSig = tok;
        prevRaw = tok;
        continue;
      }
      ensureSpace();
      writeRaw(tok.text);
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 9. Operators
    if (tok.kind === 'operator') {
      const unaryOp = isUnaryMinusOrStarContext(prevSig, tok);
      lastOperatorWasUnary = unaryOp;
      if (COMPACT_OPERATORS.has(tok.text)) {
        out = out.replace(/[ \t]+$/, '');
        writeRaw(tok.text);
      } else if (unaryOp) {
        if (tok.text === '*' && prevSig?.kind === 'dot') {
          writeRaw('*');
        } else {
          if (prevSig && prevSig.kind !== 'lparen' && prevSig.kind !== 'dot') {
            ensureSpace();
          }
          writeRaw(tok.text);
        }
      } else if (BINARY_OPERATORS.has(tok.text)) {
        if (profile.spaceAroundOperators) {
          ensureSpace();
          writeRaw(tok.text);
        } else {
          out = out.replace(/[ \t]+$/, '');
          writeRaw(tok.text);
        }
      } else {
        ensureSpace();
        writeRaw(tok.text);
      }
      prevSig = tok;
      prevRaw = tok;
      continue;
    }

    // 10. Regular words, identifiers, strings, numbers, placeholders
    const prevWasCompactOp =
      prevSig?.kind === 'operator' &&
      (COMPACT_OPERATORS.has(prevSig.text) ||
        (lastOperatorWasUnary && (prevSig.text === '-' || prevSig.text === '+')) ||
        (!lastOperatorWasUnary &&
          !profile.spaceAroundOperators &&
          BINARY_OPERATORS.has(prevSig.text)));

    if (!atLineStart && prevSig && prevSig.kind !== 'dot' && prevSig.kind !== 'lparen' && !prevWasCompactOp) {
      // Keep comma-space clean when comma already wrote trailing space
      if (!out.endsWith(' ')) {
        ensureSpace();
      }
    }

    lastOperatorWasUnary = false;
    writeRaw(tok.text);
    prevSig = tok;
    prevRaw = tok;
  }

  return out
    .split('\n')
    .map((line) => line.replace(/[ \t]+$/, ''))
    .join('\n')
    .trim();
}

/**
 * Formats one or more SQL statements according to the provided `SqlFormatterProfile`
 * while strictly preserving string literals, comments, quoted identifiers, and
 * `:param` / `#{param}` / `${param}` / `?` parameter placeholders.
 */
export function formatSqlWithProfile(
  sql: string,
  profileOverride?: Partial<SqlFormatterProfile>,
): string {
  if (!sql || !sql.trim()) return '';
  const profile = normalizeSqlFormatterProfile({
    ...DEFAULT_SQL_FORMATTER_PROFILE,
    ...(profileOverride ?? {}),
  });

  const rawTokens = tokenizeSql(sql);
  if (rawTokens.length === 0) return '';

  const formatTokens = prepareFormatTokens(rawTokens, profile.keywordCase);

  // Split into statements by top-level semicolons
  const statements: Array<{ tokens: FormatToken[]; hasSemicolon: boolean }> = [];
  let current: FormatToken[] = [];
  let depth = 0;

  for (const tok of formatTokens) {
    if (tok.kind === 'lparen') {
      depth += 1;
      current.push(tok);
    } else if (tok.kind === 'rparen') {
      depth = Math.max(0, depth - 1);
      current.push(tok);
    } else if (tok.kind === 'semicolon' && depth === 0) {
      statements.push({ tokens: current, hasSemicolon: true });
      current = [];
    } else {
      current.push(tok);
    }
  }
  if (current.length > 0) {
    statements.push({ tokens: current, hasSemicolon: false });
  }

  const formattedParts: string[] = [];
  for (const stmt of statements) {
    const body = formatSingleStatement(stmt.tokens, profile);
    if (!body) continue;
    formattedParts.push(stmt.hasSemicolon ? `${body};` : body);
  }

  return formattedParts.join('\n\n');
}
