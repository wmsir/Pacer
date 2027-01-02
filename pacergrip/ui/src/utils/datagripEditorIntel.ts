/**
 * DataGrip-Level SQL Editor Intelligence & Modal Vim Engine.
 *
 * Pure TypeScript with zero relative imports so Node 24 (`node --test`) and Vite
 * both execute it cleanly without extra dependencies.
 */

import {
  EditorSelection,
  EditorState,
  Prec,
  RangeSetBuilder,
  StateEffect,
  StateField,
  type Extension,
} from '@codemirror/state';
import {
  Decoration,
  type DecorationSet,
  EditorView,
  WidgetType,
} from '@codemirror/view';
import { undo } from '@codemirror/commands';

// ==================== Shared Lightweight SQL Lexer ====================

type LexKind =
  | 'word'
  | 'quoted'
  | 'string'
  | 'number'
  | 'lparen'
  | 'rparen'
  | 'comma'
  | 'dot'
  | 'semi'
  | 'op';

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

function lexSqlTokens(sql: string, engineKey?: string): LexToken[] {
  const backslashEscapes = usesBackslashEscapes(engineKey);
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

    // Line comment `--`
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // MySQL `#` line comment (exclude MyBatis #{...} and PG #> / #-)
    if (ch === '#' && next !== '{' && next !== '>' && next !== '-') {
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // Block comment `/* ... */`
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      continue;
    }

    // Oracle q-quote literal `q'[...]'`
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

    // Single-quoted string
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

    // Backtick / double-quoted identifier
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
      tokens.push({ kind: 'quoted', from: start, to: i, text, upper: text.toUpperCase() });
      continue;
    }

    // Bracket-quoted identifier `[...]`
    if (ch === '[') {
      const start = i;
      i += 1;
      while (i < n) {
        if (sql[i] === ']') {
          if (sql[i + 1] === ']') {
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
      while (i < n && (isDigit(sql[i]) || sql[i] === '.')) {
        if (sql[i] === '.' && !isDigit(sql[i + 1] ?? '')) break;
        i += 1;
      }
      const text = sql.slice(start, i);
      tokens.push({ kind: 'number', from: start, to: i, text, upper: text });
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

  return tokens;
}

function buildLineStarts(text: string): number[] {
  const starts = [0];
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
  return Math.max(0, hi) + 1;
}

function findMatchingRparen(tokens: LexToken[], lparenIdx: number): number {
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

function makeOneLinePreview(sql: string, maxLen = 76): string {
  const compact = sql.replace(/\s+/g, ' ').trim();
  if (compact.length <= maxLen) return compact;
  return `${compact.slice(0, maxLen - 1)}…`;
}

// ==================== 1. Nested Subquery / CTE Executable Range Extractor ====================

export type ExecutableSqlKind = 'inner_subquery' | 'cte_body' | 'top_statement' | 'full_script';

export interface ExecutableSqlCandidate {
  id: string;
  kind: ExecutableSqlKind;
  label: string;
  preview: string;
  from: number;
  to: number;
  executableSql: string;
  cteName?: string;
  dependencyCtes?: string[];
  startLine: number;
  endLine: number;
}

interface ParsedCteEntry {
  index: number;
  name: string;
  nameLower: string;
  defFrom: number;
  defTo: number;
  rawDefSql: string;
  bodyOpenIdx: number;
  bodyCloseIdx: number;
  innerFrom: number;
  innerTo: number;
  innerSql: string;
  bodyTokens: LexToken[];
}

interface ParsedStatementSlice {
  tokens: LexToken[];
  from: number;
  to: number;
  endIncludingSemi: number;
}

function splitLexTokensToStatements(tokens: LexToken[]): ParsedStatementSlice[] {
  const stmts: ParsedStatementSlice[] = [];
  let cur: LexToken[] = [];
  let depth = 0;

  for (const tok of tokens) {
    if (tok.kind === 'lparen') depth += 1;
    else if (tok.kind === 'rparen' && depth > 0) depth -= 1;

    if (tok.kind === 'semi' && depth === 0) {
      if (cur.length > 0) {
        stmts.push({
          tokens: cur,
          from: cur[0].from,
          to: cur[cur.length - 1].to,
          endIncludingSemi: tok.to,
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
      endIncludingSemi: cur[cur.length - 1].to,
    });
  }
  return stmts;
}

function collectReferencedTableNamesLower(tokens: LexToken[]): Set<string> {
  const refs = new Set<string>();
  const stopWords = new Set([
    'SELECT', 'WHERE', 'ON', 'USING', 'GROUP', 'ORDER', 'HAVING', 'LIMIT', 'OFFSET',
    'FETCH', 'UNION', 'INTERSECT', 'EXCEPT', 'SET', 'VALUES', 'JOIN', 'LEFT', 'RIGHT',
    'INNER', 'OUTER', 'FULL', 'CROSS', 'NATURAL', 'AS', 'AND', 'OR', 'LATERAL', 'ONLY',
  ]);

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i];
    if (tok.kind !== 'word') continue;
    if (tok.upper !== 'FROM' && tok.upper !== 'JOIN' && tok.upper !== 'INTO' && tok.upper !== 'UPDATE') {
      continue;
    }
    // Skip EXTRACT(... FROM col) / TRIM(... FROM col) / SUBSTRING(... FROM 1)
    if (tok.upper === 'FROM' && i >= 2) {
      let back = i - 1;
      let d = 0;
      let inFunc = false;
      while (back >= 0) {
        if (tokens[back].kind === 'rparen') d += 1;
        else if (tokens[back].kind === 'lparen') {
          if (d === 0) {
            const fn = tokens[back - 1];
            if (
              fn?.kind === 'word' &&
              (fn.upper === 'EXTRACT' || fn.upper === 'TRIM' || fn.upper === 'SUBSTRING' || fn.upper === 'POSITION')
            ) {
              inFunc = true;
            }
            break;
          }
          d -= 1;
        }
        back -= 1;
      }
      if (inFunc) continue;
    }

    let c = i + 1;
    const allowComma = tok.upper === 'FROM';
    while (c < tokens.length) {
      const cur = tokens[c];
      if (!cur) break;
      if (cur.kind === 'word' && (cur.upper === 'ONLY' || cur.upper === 'LATERAL')) {
        c += 1;
        continue;
      }
      if (cur.kind === 'lparen') {
        const close = findMatchingRparen(tokens, c);
        if (close < 0) break;
        c = close + 1;
      } else if (cur.kind === 'word' || cur.kind === 'quoted') {
        if (cur.kind === 'word' && stopWords.has(cur.upper)) break;
        // Handle optional schema.table
        let nameTok = cur;
        c += 1;
        let hasSchema = false;
        while (
          c + 1 < tokens.length &&
          tokens[c].kind === 'dot' &&
          (tokens[c + 1].kind === 'word' || tokens[c + 1].kind === 'quoted')
        ) {
          hasSchema = true;
          nameTok = tokens[c + 1];
          c += 2;
        }
        if (!hasSchema) {
          refs.add(unquoteIdent(nameTok.text).toLowerCase());
        }
      } else {
        break;
      }

      // Skip optional alias
      if (tokens[c]?.kind === 'word' && tokens[c].upper === 'AS') {
        c += 2;
      } else if (
        tokens[c] &&
        (tokens[c].kind === 'quoted' ||
          (tokens[c].kind === 'word' && !stopWords.has(tokens[c].upper)))
      ) {
        c += 1;
      }

      if (allowComma && tokens[c]?.kind === 'comma') {
        c += 1;
        continue;
      }
      break;
    }
  }
  return refs;
}

function parseLeadingCtes(
  sql: string,
  tokens: LexToken[],
): { isRecursive: boolean; ctes: ParsedCteEntry[] } {
  const ctes: ParsedCteEntry[] = [];
  if (tokens.length === 0 || tokens[0].kind !== 'word' || tokens[0].upper !== 'WITH') {
    return { isRecursive: false, ctes };
  }

  let i = 1;
  let isRecursive = false;
  if (tokens[i]?.kind === 'word' && tokens[i].upper === 'RECURSIVE') {
    isRecursive = true;
    i += 1;
  }

  while (i < tokens.length) {
    const nameTok = tokens[i];
    if (!nameTok || (nameTok.kind !== 'word' && nameTok.kind !== 'quoted')) break;
    const cteName = unquoteIdent(nameTok.text);
    let j = i + 1;
    // Optional column list `(col1, col2)`
    if (tokens[j]?.kind === 'lparen') {
      const closeCols = findMatchingRparen(tokens, j);
      if (closeCols < 0) break;
      j = closeCols + 1;
    }
    if (tokens[j]?.kind !== 'word' || tokens[j].upper !== 'AS') break;
    j += 1;
    if (tokens[j]?.kind === 'word' && tokens[j].upper === 'NOT') j += 1;
    if (tokens[j]?.kind === 'word' && tokens[j].upper === 'MATERIALIZED') j += 1;
    if (tokens[j]?.kind !== 'lparen') break;

    const bodyClose = findMatchingRparen(tokens, j);
    if (bodyClose < 0) break;

    const bodyTokens = tokens.slice(j + 1, bodyClose);
    const innerFrom = bodyTokens.length > 0 ? bodyTokens[0].from : tokens[j].to;
    const innerTo = bodyTokens.length > 0 ? bodyTokens[bodyTokens.length - 1].to : tokens[bodyClose].from;
    const defFrom = nameTok.from;
    const defTo = tokens[bodyClose].to;

    ctes.push({
      index: ctes.length,
      name: cteName,
      nameLower: cteName.toLowerCase(),
      defFrom,
      defTo,
      rawDefSql: sql.slice(defFrom, defTo).trim(),
      bodyOpenIdx: j,
      bodyCloseIdx: bodyClose,
      innerFrom,
      innerTo,
      innerSql: sql.slice(innerFrom, innerTo).trim(),
      bodyTokens,
    });

    i = bodyClose + 1;
    if (tokens[i]?.kind === 'comma') {
      i += 1;
      continue;
    }
    break;
  }

  return { isRecursive, ctes };
}

function resolveTransitiveCteDeps(
  availableCtes: ParsedCteEntry[],
  bodyTokens: LexToken[],
): ParsedCteEntry[] {
  if (availableCtes.length === 0) return [];
  const byLower = new Map<string, ParsedCteEntry>();
  for (const c of availableCtes) byLower.set(c.nameLower, c);

  const neededIdx = new Set<number>();
  const queue: ParsedCteEntry[] = [];

  const enqueueRefs = (toks: LexToken[], maxIndexExclusive: number) => {
    const refs = collectReferencedTableNamesLower(toks);
    for (const ref of refs) {
      const hit = byLower.get(ref);
      if (hit && hit.index < maxIndexExclusive && !neededIdx.has(hit.index)) {
        neededIdx.add(hit.index);
        queue.push(hit);
      }
    }
  };

  enqueueRefs(bodyTokens, availableCtes.length);
  while (queue.length > 0) {
    const cur = queue.shift()!;
    enqueueRefs(cur.bodyTokens, cur.index);
  }

  return availableCtes.filter((c) => neededIdx.has(c.index));
}

function buildSqlWithCtePrefix(
  innerSql: string,
  deps: ParsedCteEntry[],
  isRecursive: boolean,
): string {
  if (deps.length === 0) return innerSql;
  const kw = isRecursive ? 'WITH RECURSIVE' : 'WITH';
  const cteDefs = deps.map((d) => d.rawDefSql).join(',\n');
  return `${kw} ${cteDefs}\n${innerSql}`;
}

/**
 * Extracts all executable SQL scopes containing `offset`, sorted from innermost to outermost:
 * `inner_subquery` -> `cte_body` (with auto-prepended dependency `WITH ...` prefix) ->
 * `top_statement` -> `full_script` (when document has multiple statements).
 */
export function extractExecutableRangesAtOffset(
  sql: string,
  offset: number,
  options: { engineKey?: string } = {},
): ExecutableSqlCandidate[] {
  if (!sql || !sql.trim()) return [];

  const clampedOffset = Math.max(0, Math.min(offset, sql.length));
  const lineStarts = buildLineStarts(sql);
  const tokens = lexSqlTokens(sql, options.engineKey);
  const stmts = splitLexTokensToStatements(tokens);
  if (stmts.length === 0) return [];

  // Locate active top-level statement
  let activeStmt: ParsedStatementSlice | null = null;
  for (const s of stmts) {
    if (clampedOffset >= s.from && clampedOffset <= s.endIncludingSemi) {
      activeStmt = s;
      break;
    }
  }
  if (!activeStmt) {
    // Check same line as statement start/end
    const cursorLine = offsetToLine(lineStarts, clampedOffset);
    for (const s of stmts) {
      const sStart = offsetToLine(lineStarts, s.from);
      const sEnd = offsetToLine(lineStarts, s.endIncludingSemi);
      if (cursorLine >= sStart && cursorLine <= sEnd) {
        activeStmt = s;
        break;
      }
    }
  }
  if (!activeStmt) {
    for (const s of stmts) {
      if (s.from <= clampedOffset) activeStmt = s;
    }
  }
  if (!activeStmt) activeStmt = stmts[0];

  const toks = activeStmt.tokens;
  const { isRecursive, ctes } = parseLeadingCtes(sql, toks);
  const cteOpenIndices = new Set(ctes.map((c) => c.bodyOpenIdx));

  // Find CTE body containing cursor (if any)
  let enclosingCte: ParsedCteEntry | null = null;
  for (const cte of ctes) {
    const openFrom = toks[cte.bodyOpenIdx].from;
    const closeTo = toks[cte.bodyCloseIdx].to;
    if (clampedOffset >= openFrom && clampedOffset <= closeTo) {
      enclosingCte = cte;
      break;
    }
  }

  // Collect all nested parenthesized subqueries `(SELECT ...)` / `(WITH ...)` containing cursor
  interface SubqueryScope {
    openIdx: number;
    closeIdx: number;
    from: number;
    to: number;
    innerSql: string;
    bodyTokens: LexToken[];
  }
  const subqueries: SubqueryScope[] = [];

  for (let i = 0; i < toks.length - 1; i += 1) {
    if (toks[i].kind !== 'lparen') continue;
    if (cteOpenIndices.has(i)) continue;
    const firstInner = toks[i + 1];
    if (!firstInner || firstInner.kind !== 'word') continue;
    if (firstInner.upper !== 'SELECT' && firstInner.upper !== 'WITH') continue;
    const closeIdx = findMatchingRparen(toks, i);
    if (closeIdx < 0) continue;

    const openPos = toks[i].from;
    const closePos = toks[closeIdx].to;
    if (clampedOffset < openPos || clampedOffset > closePos) continue;

    const bodyTokens = toks.slice(i + 1, closeIdx);
    if (bodyTokens.length === 0) continue;
    const innerFrom = bodyTokens[0].from;
    const innerTo = bodyTokens[bodyTokens.length - 1].to;
    const innerSql = sql.slice(innerFrom, innerTo).trim();
    if (!innerSql) continue;

    subqueries.push({
      openIdx: i,
      closeIdx,
      from: innerFrom,
      to: innerTo,
      innerSql,
      bodyTokens,
    });
  }

  // Sort subqueries innermost -> outermost
  subqueries.sort((a, b) => (a.to - a.from) - (b.to - b.from));

  const candidates: ExecutableSqlCandidate[] = [];
  const seenKeys = new Set<string>();

  const pushUnique = (cand: ExecutableSqlCandidate) => {
    const key = `${cand.kind}:${cand.from}:${cand.to}`;
    if (seenKeys.has(key)) return;
    seenKeys.add(key);
    candidates.push(cand);
  };

  // Helper to determine which CTEs are visible for a subquery at offset
  const visibleCtesForPos = (pos: number): ParsedCteEntry[] => {
    if (ctes.length === 0) return [];
    if (enclosingCte && pos >= toks[enclosingCte.bodyOpenIdx].from && pos <= toks[enclosingCte.bodyCloseIdx].to) {
      return ctes.slice(0, enclosingCte.index);
    }
    return ctes;
  };

  // Build innermost-to-outermost list:
  // If cursor is inside a subquery inside a CTE, subquery span < CTE span, so subqueries inside CTE come first,
  // followed by the CTE body, followed by any outer subquery (not possible for CTE), followed by top_statement.
  subqueries.forEach((sq, idx) => {
    const visible = visibleCtesForPos(sq.from);
    const deps = resolveTransitiveCteDeps(visible, sq.bodyTokens);
    const executableSql = buildSqlWithCtePrefix(sq.innerSql, deps, isRecursive);
    const startLine = offsetToLine(lineStarts, sq.from);
    const endLine = offsetToLine(lineStarts, sq.to);
    const depNames = deps.map((d) => d.name);
    const suffix = subqueries.length > 1 ? ` #${idx + 1}` : '';
    const lineTag = startLine === endLine ? `L${startLine}` : `L${startLine}-${endLine}`;
    const label =
      depNames.length > 0
        ? `子查询${suffix} (${lineTag} · 自动前置 ${depNames.join(', ')})`
        : `子查询${suffix} (${lineTag})`;
    pushUnique({
      id: `subquery-${idx}-${sq.from}`,
      kind: 'inner_subquery',
      label,
      preview: makeOneLinePreview(sq.innerSql),
      from: sq.from,
      to: sq.to,
      executableSql,
      dependencyCtes: depNames.length > 0 ? depNames : undefined,
      startLine,
      endLine,
    });
  });

  if (enclosingCte && enclosingCte.innerSql) {
    const priorCtes = ctes.slice(0, enclosingCte.index);
    const deps = resolveTransitiveCteDeps(priorCtes, enclosingCte.bodyTokens);
    const selfRefs = collectReferencedTableNamesLower(enclosingCte.bodyTokens);
    const isSelfRecursive = isRecursive && selfRefs.has(enclosingCte.nameLower);

    let executableSql: string;
    if (isSelfRecursive) {
      const chain = [...deps, enclosingCte];
      executableSql = `WITH RECURSIVE ${chain.map((d) => d.rawDefSql).join(',\n')}\nSELECT * FROM ${enclosingCte.name}`;
    } else {
      executableSql = buildSqlWithCtePrefix(enclosingCte.innerSql, deps, isRecursive);
    }

    const depNames = deps.map((d) => d.name);
    const startLine = offsetToLine(lineStarts, enclosingCte.innerFrom);
    const endLine = offsetToLine(lineStarts, enclosingCte.innerTo);
    const label =
      depNames.length > 0
        ? `CTE: ${enclosingCte.name}（自动前置 ${depNames.join(', ')}）`
        : isSelfRecursive
          ? `递归 CTE: ${enclosingCte.name}`
          : `CTE: ${enclosingCte.name}`;

    pushUnique({
      id: `cte-${enclosingCte.name}-${enclosingCte.innerFrom}`,
      kind: 'cte_body',
      label,
      preview: makeOneLinePreview(enclosingCte.innerSql),
      from: enclosingCte.innerFrom,
      to: enclosingCte.innerTo,
      executableSql,
      cteName: enclosingCte.name,
      dependencyCtes: depNames.length > 0 ? depNames : undefined,
      startLine,
      endLine,
    });
  }

  // Top-level statement
  const topSql = sql.slice(activeStmt.from, activeStmt.to).trim();
  if (topSql) {
    const startLine = offsetToLine(lineStarts, activeStmt.from);
    const endLine = offsetToLine(lineStarts, activeStmt.to);
    const lineTag = startLine === endLine ? `L${startLine}` : `L${startLine}-${endLine}`;
    pushUnique({
      id: `stmt-${activeStmt.from}`,
      kind: 'top_statement',
      label: `当前完整语句 (${lineTag})`,
      preview: makeOneLinePreview(topSql),
      from: activeStmt.from,
      to: activeStmt.to,
      executableSql: topSql,
      startLine,
      endLine,
    });
  }

  // Full script when 2+ statements exist
  if (stmts.length > 1) {
    const firstFrom = stmts[0].from;
    const lastTo = stmts[stmts.length - 1].endIncludingSemi;
    const fullSql = sql.slice(firstFrom, lastTo).trim();
    const startLine = offsetToLine(lineStarts, firstFrom);
    const endLine = offsetToLine(lineStarts, lastTo);
    pushUnique({
      id: `script-${firstFrom}-${lastTo}`,
      kind: 'full_script',
      label: `整个脚本（共 ${stmts.length} 条语句）`,
      preview: makeOneLinePreview(fullSql),
      from: firstFrom,
      to: lastTo,
      executableSql: fullSql,
      startLine,
      endLine,
    });
  }

  return candidates;
}

// ==================== 2. Postfix Templates Completion Engine ====================

export interface PostfixTemplateSpec {
  trigger: string;
  targetKind: 'table' | 'column';
  description: string;
  expand: (expr: string) => { insertText: string; cursorOffset: number };
}

export interface PostfixCompletionCandidate {
  trigger: string;
  label: string;
  detail: string;
  preview: string;
  expr: string;
  replaceFrom: number;
  replaceTo: number;
  insertText: string;
  cursorOffset: number;
  boost: number;
}

export const SQL_POSTFIX_TEMPLATES: ReadonlyArray<PostfixTemplateSpec> = [
  {
    trigger: 'sel',
    targetKind: 'table',
    description: 'SELECT * FROM <table> WHERE …',
    expand: (expr) => {
      const insertText = `SELECT * FROM ${expr} WHERE `;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'cnt',
    targetKind: 'table',
    description: 'SELECT COUNT(*) FROM <table>',
    expand: (expr) => {
      const insertText = `SELECT COUNT(*) FROM ${expr}`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'dist',
    targetKind: 'table',
    description: 'SELECT DISTINCT … FROM <table>',
    expand: (expr) => {
      const prefix = 'SELECT DISTINCT ';
      const insertText = `${prefix} FROM ${expr}`;
      return { insertText, cursorOffset: prefix.length };
    },
  },
  {
    trigger: 'wh',
    targetKind: 'table',
    description: 'SELECT * FROM <table> WHERE …',
    expand: (expr) => {
      const insertText = `SELECT * FROM ${expr} WHERE `;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'ins',
    targetKind: 'table',
    description: 'INSERT INTO <table> () VALUES ()',
    expand: (expr) => {
      const prefix = `INSERT INTO ${expr} (`;
      const insertText = `${prefix}) VALUES ()`;
      return { insertText, cursorOffset: prefix.length };
    },
  },
  {
    trigger: 'upd',
    targetKind: 'table',
    description: 'UPDATE <table> SET … WHERE …',
    expand: (expr) => {
      const prefix = `UPDATE ${expr} SET `;
      const insertText = `${prefix} WHERE `;
      return { insertText, cursorOffset: prefix.length };
    },
  },
  {
    trigger: 'del',
    targetKind: 'table',
    description: 'DELETE FROM <table> WHERE …',
    expand: (expr) => {
      const insertText = `DELETE FROM ${expr} WHERE `;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'nn',
    targetKind: 'column',
    description: '<col> IS NOT NULL',
    expand: (expr) => {
      const insertText = `${expr} IS NOT NULL`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'null',
    targetKind: 'column',
    description: '<col> IS NULL',
    expand: (expr) => {
      const insertText = `${expr} IS NULL`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'ord',
    targetKind: 'column',
    description: 'ORDER BY <col>',
    expand: (expr) => {
      const insertText = `ORDER BY ${expr}`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'desc',
    targetKind: 'column',
    description: 'ORDER BY <col> DESC',
    expand: (expr) => {
      const insertText = `ORDER BY ${expr} DESC`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'grp',
    targetKind: 'column',
    description: 'GROUP BY <col>',
    expand: (expr) => {
      const insertText = `GROUP BY ${expr}`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
];

export const OMNI_POSTFIX_EXTRA_TEMPLATES: ReadonlyArray<PostfixTemplateSpec> = [
  {
    trigger: 'in',
    targetKind: 'column',
    description: '<col> IN (…)',
    expand: (expr) => {
      const prefix = `${expr} IN (`;
      return { insertText: `${prefix})`, cursorOffset: prefix.length };
    },
  },
  {
    trigger: 'join',
    targetKind: 'table',
    description: 'JOIN <table> ON …',
    expand: (expr) => {
      const insertText = `JOIN ${expr} ON ${expr}.id = `;
      return { insertText, cursorOffset: insertText.length };
    },
  },
  {
    trigger: 'lim',
    targetKind: 'table',
    description: 'SELECT * FROM <table> LIMIT 100',
    expand: (expr) => {
      const insertText = /^\d+$/.test(expr)
        ? `LIMIT ${expr}`
        : `SELECT * FROM ${expr} LIMIT 100`;
      return { insertText, cursorOffset: insertText.length };
    },
  },
];

function isOffsetInsideStringOrComment(docText: string, pos: number, engineKey?: string): boolean {
  const bs = usesBackslashEscapes(engineKey);
  let i = 0;
  const limit = Math.min(pos, docText.length);
  while (i < limit) {
    const ch = docText[i];
    const next = i + 1 < docText.length ? docText[i + 1] : '';
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < limit && docText[i] !== '\n') i += 1;
      if (i >= limit) return true;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < limit && !(docText[i] === '*' && docText[i + 1] === '/')) i += 1;
      if (i >= limit) return true;
      i += 2;
      continue;
    }
    if (ch === "'") {
      i += 1;
      while (i < limit) {
        if (bs && docText[i] === '\\' && i + 1 < limit) {
          i += 2;
          continue;
        }
        if (docText[i] === "'") {
          if (docText[i + 1] === "'") {
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        i += 1;
      }
      if (i >= limit && docText[limit - 1] !== "'") return true;
      continue;
    }
    i += 1;
  }
  return false;
}

/**
 * Computes Postfix template completions at `pos` (e.g. `orders.sel`, `user_id.nn`, `u.created_at.desc`).
 */
export function buildPostfixCompletions(
  docText: string,
  pos: number,
  options: {
    engineKey?: string;
    schemaMap?: Record<string, string[]>;
    includeOmniExtras?: boolean;
  } = {},
): PostfixCompletionCandidate[] {
  if (!docText || pos <= 1 || pos > docText.length) return [];
  if (isOffsetInsideStringOrComment(docText, pos, options.engineKey)) return [];

  const lineStart = docText.lastIndexOf('\n', pos - 1) + 1;
  const linePrefix = docText.slice(lineStart, pos);

  // Match `<expr>.<typedSuffix>` where `<expr>` can be `ident`, `` `ident` ``, `"ident"`, or `a.b`
  const m =
    /((?:[`"\[]?[A-Za-z_\u0080-\uFFFF][A-Za-z0-9_$\u0080-\uFFFF]*[`"\]]?\.)?[`"\[]?[A-Za-z_\u0080-\uFFFF][A-Za-z0-9_$\u0080-\uFFFF]*[`"\]]?)\.([A-Za-z]*)$/.exec(
      linePrefix,
    );
  if (!m) return [];

  const fullMatch = m[0];
  const expr = m[1];
  const typedSuffix = (m[2] ?? '').toLowerCase();
  const replaceFrom = pos - fullMatch.length;
  const replaceTo = pos;

  // Ensure `<expr>` wasn't preceded immediately by an identifier character or digit
  if (replaceFrom > 0 && /[A-Za-z0-9_$]/.test(docText[replaceFrom - 1])) {
    return [];
  }

  // Classify context to prioritize table postfixes vs column postfixes
  const beforeExpr = docText.slice(Math.max(0, replaceFrom - 120), replaceFrom).trimEnd();
  const isStatementStart =
    beforeExpr.length === 0 || beforeExpr.endsWith(';') || beforeExpr.endsWith('(');
  const inClauseContext = /\b(?:where|and|or|having|on|select|set)\s*$/i.test(beforeExpr);

  const bareExprLower = unquoteIdent(expr.includes('.') ? expr.split('.').pop()! : expr).toLowerCase();
  const isKnownTable = Boolean(
    options.schemaMap &&
      Object.keys(options.schemaMap).some(
        (k) => k.toLowerCase() === bareExprLower || k.toLowerCase() === unquoteIdent(expr).toLowerCase(),
      ),
  );

  const activeSpecs = options.includeOmniExtras
    ? [...SQL_POSTFIX_TEMPLATES, ...OMNI_POSTFIX_EXTRA_TEMPLATES]
    : SQL_POSTFIX_TEMPLATES;

  const results: PostfixCompletionCandidate[] = [];
  for (const spec of activeSpecs) {
    if (typedSuffix && !spec.trigger.startsWith(typedSuffix)) continue;
    const { insertText, cursorOffset } = spec.expand(expr);
    let boost = 65;
    if (typedSuffix === spec.trigger) boost += 25;
    if (spec.targetKind === 'table' && (isStatementStart || isKnownTable)) boost += 10;
    if (spec.targetKind === 'column' && (inClauseContext || expr.includes('.'))) boost += 12;

    results.push({
      trigger: spec.trigger,
      label: spec.trigger,
      detail: `后缀模板 · ${spec.description}`,
      preview: insertText.trim(),
      expr,
      replaceFrom,
      replaceTo,
      insertText,
      cursorOffset,
      boost,
    });
  }

  results.sort((a, b) => b.boost - a.boost || a.trigger.localeCompare(b.trigger));
  return results;
}

// ==================== 3. Cross-Dialect SQL Function Signatures & Ctrl+P Parameter Info ====================

export interface SqlFunctionParamSpec {
  name: string;
  type?: string;
  optional?: boolean;
  description?: string;
}

export interface SqlFunctionSignature {
  name: string;
  category:
    | 'string'
    | 'date'
    | 'numeric'
    | 'null'
    | 'json'
    | 'window'
    | 'aggregate'
    | 'conditional'
    | 'conversion';
  dialects?: string[];
  params: SqlFunctionParamSpec[];
  variadic?: boolean;
  returnType: string;
  summary: string;
  example?: string;
}

export interface ActiveFunctionParamInfo {
  signature: SqlFunctionSignature;
  activeParamIndex: number;
  displayParamIndex: number;
  funcNameFrom: number;
  openParenPos: number;
  argCount: number;
}

export const SQL_FUNCTION_SIGNATURES: ReadonlyArray<SqlFunctionSignature> = [
  // ---- String Functions ----
  {
    name: 'SUBSTRING',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'SQL Server', 'SQLite'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串表达式' },
      { name: 'pos', type: 'INT', description: '起始位置（从 1 开始，负数表示从末尾计数）' },
      { name: 'len', type: 'INT', optional: true, description: '可选截取长度' },
    ],
    returnType: 'VARCHAR',
    summary: '按起始位置与长度截取子字符串',
    example: "SUBSTRING(order_no, 1, 8)",
  },
  {
    name: 'SUBSTR',
    category: 'string',
    dialects: ['Oracle', 'PostgreSQL', 'MySQL', 'SQLite'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'pos', type: 'INT', description: '起始位置（1-based）' },
      { name: 'len', type: 'INT', optional: true, description: '可选截取长度' },
    ],
    returnType: 'VARCHAR',
    summary: '截取指定位置与长度的子串（Oracle/PG/MySQL 通用）',
    example: "SUBSTR(phone, 1, 3)",
  },
  {
    name: 'CONCAT',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle', 'SQL Server'],
    params: [
      { name: 'str1', type: 'VARCHAR', description: '第 1 个字符串' },
      { name: 'str2', type: 'VARCHAR', description: '第 2 个字符串' },
      { name: '...strN', type: 'VARCHAR', optional: true, description: '更多待拼接字符串' },
    ],
    variadic: true,
    returnType: 'VARCHAR',
    summary: '顺序拼接多个字符串',
    example: "CONCAT(first_name, ' ', last_name)",
  },
  {
    name: 'CONCAT_WS',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'SQL Server'],
    params: [
      { name: 'separator', type: 'VARCHAR', description: '分隔符（会自动忽略 NULL 参数）' },
      { name: 'str1', type: 'VARCHAR', description: '第 1 个值' },
      { name: '...strN', type: 'VARCHAR', optional: true, description: '后续待拼接值' },
    ],
    variadic: true,
    returnType: 'VARCHAR',
    summary: '使用指定分隔符拼接多个字符串并自动跳过 NULL',
    example: "CONCAT_WS('-', country, province, city)",
  },
  {
    name: 'REPLACE',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle', 'SQL Server', 'SQLite'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'from_str', type: 'VARCHAR', description: '被替换的子串' },
      { name: 'to_str', type: 'VARCHAR', description: '替换后的新子串' },
    ],
    returnType: 'VARCHAR',
    summary: '将字符串中全部匹配子串替换为目标文本',
    example: "REPLACE(title, '旧版', '新版')",
  },
  {
    name: 'REGEXP_REPLACE',
    category: 'string',
    dialects: ['MySQL 8+', 'PostgreSQL', 'Oracle'],
    params: [
      { name: 'source', type: 'VARCHAR', description: '源字符串' },
      { name: 'pattern', type: 'VARCHAR', description: '正则表达式模式' },
      { name: 'replacement', type: 'VARCHAR', description: '替换文本（支持捕获组）' },
      { name: 'flags_or_pos', type: 'VARCHAR|INT', optional: true, description: '可选匹配修饰符（如 g/i）或起始偏移' },
    ],
    returnType: 'VARCHAR',
    summary: '按正则表达式查找并替换文本内容',
    example: "REGEXP_REPLACE(phone, '(\\\\d{3})\\\\d{4}(\\\\d{4})', '$1****$2')",
  },
  {
    name: 'REGEXP_SUBSTR',
    category: 'string',
    dialects: ['MySQL 8+', 'Oracle'],
    params: [
      { name: 'source', type: 'VARCHAR', description: '源字符串' },
      { name: 'pattern', type: 'VARCHAR', description: '正则表达式' },
      { name: 'pos', type: 'INT', optional: true, description: '起始位置（默认 1）' },
      { name: 'occurrence', type: 'INT', optional: true, description: '第几次匹配（默认 1）' },
    ],
    returnType: 'VARCHAR',
    summary: '提取匹配正则表达式的子串',
  },
  {
    name: 'REGEXP_LIKE',
    category: 'string',
    dialects: ['MySQL 8+', 'Oracle'],
    params: [
      { name: 'source', type: 'VARCHAR', description: '待匹配字符串' },
      { name: 'pattern', type: 'VARCHAR', description: '正则表达式' },
      { name: 'match_type', type: 'VARCHAR', optional: true, description: '匹配选项（c 区分大小写 / i 忽略大小写）' },
    ],
    returnType: 'BOOLEAN',
    summary: '判断字符串是否符合正则表达式',
  },
  {
    name: 'INSTR',
    category: 'string',
    dialects: ['MySQL', 'Oracle', 'SQLite'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'substr', type: 'VARCHAR', description: '待查找子串' },
      { name: 'pos', type: 'INT', optional: true, description: 'Oracle 可选起始位置' },
      { name: 'occurrence', type: 'INT', optional: true, description: 'Oracle 可选第 N 次出现' },
    ],
    returnType: 'INT',
    summary: '返回子串在源字符串中的起始索引（未找到返回 0）',
  },
  {
    name: 'LOCATE',
    category: 'string',
    dialects: ['MySQL'],
    params: [
      { name: 'substr', type: 'VARCHAR', description: '待查找子串' },
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'pos', type: 'INT', optional: true, description: '起始查找偏移' },
    ],
    returnType: 'INT',
    summary: '查找子串首次出现的位置（MySQL）',
  },
  {
    name: 'LEFT',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'SQL Server'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'len', type: 'INT', description: '左侧截取字符数' },
    ],
    returnType: 'VARCHAR',
    summary: '从左侧返回指定长度字符',
  },
  {
    name: 'RIGHT',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'SQL Server'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'len', type: 'INT', description: '右侧截取字符数' },
    ],
    returnType: 'VARCHAR',
    summary: '从右侧返回指定长度字符',
  },
  {
    name: 'LPAD',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'len', type: 'INT', description: '填充后目标总长度' },
      { name: 'padstr', type: 'VARCHAR', description: '左侧补齐字符' },
    ],
    returnType: 'VARCHAR',
    summary: '在字符串左侧补齐字符至指定长度',
    example: "LPAD(seq_no, 6, '0')",
  },
  {
    name: 'RPAD',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '源字符串' },
      { name: 'len', type: 'INT', description: '填充后目标总长度' },
      { name: 'padstr', type: 'VARCHAR', description: '右侧补齐字符' },
    ],
    returnType: 'VARCHAR',
    summary: '在字符串右侧补齐字符至指定长度',
  },
  {
    name: 'TRIM',
    category: 'string',
    dialects: ['Standard SQL'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '待去除首尾空白或指定字符的文本' },
      { name: 'chars', type: 'VARCHAR', optional: true, description: '可选待裁剪字符集' },
    ],
    returnType: 'VARCHAR',
    summary: '去除字符串首尾空格或指定字符',
  },
  {
    name: 'SPLIT_PART',
    category: 'string',
    dialects: ['PostgreSQL'],
    params: [
      { name: 'str', type: 'TEXT', description: '源字符串' },
      { name: 'delimiter', type: 'TEXT', description: '分隔符' },
      { name: 'field', type: 'INT', description: '返回第几段（从 1 开始）' },
    ],
    returnType: 'TEXT',
    summary: '按分隔符拆分字符串并提取指定分段',
  },
  {
    name: 'CHAR_LENGTH',
    category: 'string',
    dialects: ['MySQL', 'PostgreSQL'],
    params: [{ name: 'str', type: 'VARCHAR', description: '待测字符长度的文本' }],
    returnType: 'INT',
    summary: '返回字符串的字符数（多字节字符计为 1）',
  },

  // ---- Null & Conditional Functions ----
  {
    name: 'COALESCE',
    category: 'null',
    dialects: ['Standard SQL'],
    params: [
      { name: 'val1', type: 'ANY', description: '首选表达式' },
      { name: 'val2', type: 'ANY', description: '当 val1 为 NULL 时的备选值' },
      { name: '...valN', type: 'ANY', optional: true, description: '更多依次兜底的备选值' },
    ],
    variadic: true,
    returnType: 'ANY',
    summary: '返回参数列表中第一个非 NULL 的值',
    example: "COALESCE(nickname, username, '匿名')",
  },
  {
    name: 'IFNULL',
    category: 'null',
    dialects: ['MySQL', 'SQLite'],
    params: [
      { name: 'expr', type: 'ANY', description: '待检测表达式' },
      { name: 'alt_value', type: 'ANY', description: 'expr 为 NULL 时的默认值' },
    ],
    returnType: 'ANY',
    summary: '若第 1 个参数为 NULL 则返回第 2 个默认值',
    example: 'IFNULL(discount, 0)',
  },
  {
    name: 'NULLIF',
    category: 'null',
    dialects: ['Standard SQL'],
    params: [
      { name: 'expr1', type: 'ANY', description: '主表达式' },
      { name: 'expr2', type: 'ANY', description: '对比值（相等时返回 NULL）' },
    ],
    returnType: 'ANY',
    summary: '两值相等时返回 NULL，常用于防止除零错误',
    example: 'total / NULLIF(cnt, 0)',
  },
  {
    name: 'NVL',
    category: 'null',
    dialects: ['Oracle', 'Dameng'],
    params: [
      { name: 'expr', type: 'ANY', description: '待检测表达式' },
      { name: 'default_val', type: 'ANY', description: '为空时的替代值' },
    ],
    returnType: 'ANY',
    summary: 'Oracle/达梦空值替换函数',
  },
  {
    name: 'NVL2',
    category: 'null',
    dialects: ['Oracle', 'Dameng'],
    params: [
      { name: 'expr', type: 'ANY', description: '判定表达式' },
      { name: 'not_null_val', type: 'ANY', description: '非空时返回值' },
      { name: 'null_val', type: 'ANY', description: '为空时返回值' },
    ],
    returnType: 'ANY',
    summary: '根据表达式是否为 NULL 返回两个不同分支值',
  },
  {
    name: 'IF',
    category: 'conditional',
    dialects: ['MySQL'],
    params: [
      { name: 'condition', type: 'BOOLEAN', description: '判断条件' },
      { name: 'true_val', type: 'ANY', description: '条件为真时返回值' },
      { name: 'false_val', type: 'ANY', description: '条件为假时返回值' },
    ],
    returnType: 'ANY',
    summary: '三元条件判断表达式',
    example: "IF(status = 1, '已支付', '待支付')",
  },
  {
    name: 'DECODE',
    category: 'conditional',
    dialects: ['Oracle', 'Dameng'],
    params: [
      { name: 'expr', type: 'ANY', description: '待匹配表达式' },
      { name: 'search1', type: 'ANY', description: '匹配值 1' },
      { name: 'result1', type: 'ANY', description: '结果值 1' },
      { name: '...default', type: 'ANY', optional: true, description: '更多匹配对或默认兜底值' },
    ],
    variadic: true,
    returnType: 'ANY',
    summary: 'Oracle/达梦多分支值映射函数',
  },

  // ---- Date & Time Functions ----
  {
    name: 'DATE_ADD',
    category: 'date',
    dialects: ['MySQL'],
    params: [
      { name: 'date', type: 'DATE|DATETIME', description: '基准日期或时间戳' },
      { name: 'INTERVAL expr unit', type: 'INTERVAL', description: '时间增量（如 INTERVAL 7 DAY）' },
    ],
    returnType: 'DATETIME',
    summary: '在日期时间上增加指定间隔',
    example: 'DATE_ADD(created_at, INTERVAL 7 DAY)',
  },
  {
    name: 'DATE_SUB',
    category: 'date',
    dialects: ['MySQL'],
    params: [
      { name: 'date', type: 'DATE|DATETIME', description: '基准日期时间' },
      { name: 'INTERVAL expr unit', type: 'INTERVAL', description: '减去的时间间隔（如 INTERVAL 1 MONTH）' },
    ],
    returnType: 'DATETIME',
    summary: '在日期时间上减去指定间隔',
  },
  {
    name: 'DATE_FORMAT',
    category: 'date',
    dialects: ['MySQL'],
    params: [
      { name: 'date', type: 'DATE|DATETIME', description: '日期或时间戳表达式' },
      { name: 'format', type: 'VARCHAR', description: "格式化模板（如 '%Y-%m-%d %H:%i:%s'）" },
    ],
    returnType: 'VARCHAR',
    summary: '按指定格式串将日期格式化为字符串（MySQL）',
    example: "DATE_FORMAT(created_at, '%Y-%m-%d')",
  },
  {
    name: 'STR_TO_DATE',
    category: 'date',
    dialects: ['MySQL'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '日期字符串' },
      { name: 'format', type: 'VARCHAR', description: "解析模板（如 '%Y-%m-%d %H:%i:%s'）" },
    ],
    returnType: 'DATETIME',
    summary: '将日期字符串按模板解析为 DATE/DATETIME（MySQL）',
    example: "STR_TO_DATE('2026-01-15', '%Y-%m-%d')",
  },
  {
    name: 'TIMESTAMPDIFF',
    category: 'date',
    dialects: ['MySQL'],
    params: [
      { name: 'unit', type: 'UNIT', description: '差值单位（SECOND / MINUTE / HOUR / DAY / MONTH / YEAR）' },
      { name: 'datetime_start', type: 'DATETIME', description: '开始时间' },
      { name: 'datetime_end', type: 'DATETIME', description: '结束时间（返回 end - start）' },
    ],
    returnType: 'BIGINT',
    summary: '计算两个日期时间之间的整数差值',
    example: 'TIMESTAMPDIFF(DAY, created_at, paid_at)',
  },
  {
    name: 'DATEDIFF',
    category: 'date',
    dialects: ['MySQL', 'SQL Server'],
    params: [
      { name: 'expr1', type: 'DATE|UNIT', description: 'MySQL 为结束日期；SQL Server 为单位' },
      { name: 'expr2', type: 'DATE', description: 'MySQL 为开始日期；SQL Server 为开始日期' },
      { name: 'end_date', type: 'DATE', optional: true, description: 'SQL Server 结束日期' },
    ],
    returnType: 'INT',
    summary: '计算两个日期相差的天数或指定单位数',
  },
  {
    name: 'TO_CHAR',
    category: 'date',
    dialects: ['PostgreSQL', 'Oracle', 'Dameng'],
    params: [
      { name: 'value', type: 'TIMESTAMP|NUMERIC', description: '待格式化的日期或数值' },
      { name: 'format', type: 'VARCHAR', description: "格式串（如 'YYYY-MM-DD HH24:MI:SS'）" },
    ],
    returnType: 'VARCHAR',
    summary: '将日期/时间戳或数值按格式模板转为字符串',
    example: "TO_CHAR(created_at, 'YYYY-MM-DD')",
  },
  {
    name: 'TO_DATE',
    category: 'date',
    dialects: ['PostgreSQL', 'Oracle', 'Dameng'],
    params: [
      { name: 'str', type: 'VARCHAR', description: '日期文本' },
      { name: 'format', type: 'VARCHAR', description: "解析模板（如 'YYYY-MM-DD'）" },
    ],
    returnType: 'DATE',
    summary: '将字符串按格式模板解析为 DATE',
  },
  {
    name: 'DATE_TRUNC',
    category: 'date',
    dialects: ['PostgreSQL'],
    params: [
      { name: 'field', type: 'TEXT', description: "截断粒度（'hour' / 'day' / 'week' / 'month' / 'year'）" },
      { name: 'source', type: 'TIMESTAMP', description: '源时间戳' },
    ],
    returnType: 'TIMESTAMP',
    summary: '将时间戳向下截断到指定时间粒度（PostgreSQL）',
    example: "DATE_TRUNC('day', created_at)",
  },
  {
    name: 'ADD_MONTHS',
    category: 'date',
    dialects: ['Oracle', 'Dameng'],
    params: [
      { name: 'date', type: 'DATE', description: '基准日期' },
      { name: 'months', type: 'INT', description: '增减的月数（可为负数）' },
    ],
    returnType: 'DATE',
    summary: '在日期上增减指定月数',
  },

  // ---- Numeric & Conversion Functions ----
  {
    name: 'ROUND',
    category: 'numeric',
    dialects: ['Standard SQL'],
    params: [
      { name: 'num', type: 'NUMERIC', description: '待四舍五入的数值' },
      { name: 'decimals', type: 'INT', optional: true, description: '保留小数位数（默认 0）' },
    ],
    returnType: 'NUMERIC',
    summary: '对数值按指定小数位进行四舍五入',
    example: 'ROUND(amount / 100.0, 2)',
  },
  {
    name: 'TRUNC',
    category: 'numeric',
    dialects: ['PostgreSQL', 'Oracle'],
    params: [
      { name: 'num_or_date', type: 'NUMERIC|DATE', description: '待截断的数值或日期' },
      { name: 'precision', type: 'INT|VARCHAR', optional: true, description: '保留小数位或日期粒度' },
    ],
    returnType: 'NUMERIC|DATE',
    summary: '直接截断数值小数位或日期时间精度（不四舍五入）',
  },
  {
    name: 'MOD',
    category: 'numeric',
    dialects: ['Standard SQL'],
    params: [
      { name: 'dividend', type: 'NUMERIC', description: '被除数' },
      { name: 'divisor', type: 'NUMERIC', description: '除数' },
    ],
    returnType: 'NUMERIC',
    summary: '计算两数相除的余数',
  },
  {
    name: 'GREATEST',
    category: 'numeric',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle'],
    params: [
      { name: 'val1', type: 'ANY', description: '值 1' },
      { name: 'val2', type: 'ANY', description: '值 2' },
      { name: '...valN', type: 'ANY', optional: true, description: '更多参与比较的值' },
    ],
    variadic: true,
    returnType: 'ANY',
    summary: '返回多个参数中的最大值',
  },
  {
    name: 'LEAST',
    category: 'numeric',
    dialects: ['MySQL', 'PostgreSQL', 'Oracle'],
    params: [
      { name: 'val1', type: 'ANY', description: '值 1' },
      { name: 'val2', type: 'ANY', description: '值 2' },
      { name: '...valN', type: 'ANY', optional: true, description: '更多参与比较的值' },
    ],
    variadic: true,
    returnType: 'ANY',
    summary: '返回多个参数中的最小值',
  },
  {
    name: 'CAST',
    category: 'conversion',
    dialects: ['Standard SQL'],
    params: [{ name: 'expr AS target_type', type: 'EXPRESSION', description: '源表达式与目标数据类型' }],
    returnType: 'target_type',
    summary: '标准 SQL 显式类型转换',
    example: 'CAST(price AS DECIMAL(10, 2))',
  },
  {
    name: 'CONVERT',
    category: 'conversion',
    dialects: ['MySQL', 'SQL Server'],
    params: [
      { name: 'expr_or_type', type: 'ANY', description: 'MySQL 为表达式；SQL Server 为目标类型' },
      { name: 'type_or_expr', type: 'ANY', description: 'MySQL 为目标类型；SQL Server 为表达式' },
      { name: 'style', type: 'INT', optional: true, description: 'SQL Server 日期格式代码' },
    ],
    returnType: 'ANY',
    summary: '执行数据类型或字符集转换',
  },

  // ---- JSON Functions ----
  {
    name: 'JSON_EXTRACT',
    category: 'json',
    dialects: ['MySQL', 'SQLite'],
    params: [
      { name: 'json_doc', type: 'JSON', description: 'JSON 文档列或字符串' },
      { name: 'path', type: 'VARCHAR', description: "JSONPath 路径（如 '$.user.name'）" },
      { name: '...more_paths', type: 'VARCHAR', optional: true, description: '可选追加多个路径' },
    ],
    variadic: true,
    returnType: 'JSON',
    summary: '按 JSONPath 路径从 JSON 文档中提取节点值',
    example: "JSON_EXTRACT(payload, '$.items[0].price')",
  },
  {
    name: 'JSON_VALUE',
    category: 'json',
    dialects: ['MySQL 8+', 'Oracle', 'SQL Server', 'PostgreSQL 17+'],
    params: [
      { name: 'json_doc', type: 'JSON', description: 'JSON 文档' },
      { name: 'path', type: 'VARCHAR', description: "标量路径（如 '$.status'）" },
    ],
    returnType: 'VARCHAR',
    summary: '从 JSON 文档中提取标量值（自动去除字符串双引号）',
  },
  {
    name: 'JSON_SET',
    category: 'json',
    dialects: ['MySQL', 'SQLite'],
    params: [
      { name: 'json_doc', type: 'JSON', description: '原始 JSON 文档' },
      { name: 'path', type: 'VARCHAR', description: '目标 JSONPath' },
      { name: 'val', type: 'ANY', description: '写入或覆盖的新值' },
      { name: '...path_val_pairs', type: 'ANY', optional: true, description: '更多路径-值对' },
    ],
    variadic: true,
    returnType: 'JSON',
    summary: '在 JSON 文档中插入或更新指定路径的值',
  },
  {
    name: 'JSON_CONTAINS',
    category: 'json',
    dialects: ['MySQL'],
    params: [
      { name: 'target', type: 'JSON', description: '目标 JSON 文档' },
      { name: 'candidate', type: 'JSON', description: '待检测包含的子 JSON' },
      { name: 'path', type: 'VARCHAR', optional: true, description: '可选限定检测路径' },
    ],
    returnType: 'BOOLEAN',
    summary: '判断 JSON 文档在指定路径下是否包含候选值',
  },
  {
    name: 'JSON_OBJECT',
    category: 'json',
    dialects: ['MySQL', 'Oracle', 'SQLite'],
    params: [
      { name: 'key1', type: 'VARCHAR', description: '键名' },
      { name: 'val1', type: 'ANY', description: '键值' },
      { name: '...pairs', type: 'ANY', optional: true, description: '更多键值对' },
    ],
    variadic: true,
    returnType: 'JSON',
    summary: '由键值对构造 JSON 对象',
  },

  // ---- Window & Aggregate Functions ----
  {
    name: 'LAG',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [
      { name: 'expr', type: 'ANY', description: '要读取的目标列或表达式' },
      { name: 'offset', type: 'INT', optional: true, description: '向前偏移行数（默认 1）' },
      { name: 'default_val', type: 'ANY', optional: true, description: '越界时的默认值（默认 NULL）' },
    ],
    returnType: 'ANY',
    summary: '窗口函数：获取当前分区前第 N 行的列值',
    example: 'LAG(amount, 1, 0) OVER (PARTITION BY user_id ORDER BY created_at)',
  },
  {
    name: 'LEAD',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [
      { name: 'expr', type: 'ANY', description: '要读取的目标列或表达式' },
      { name: 'offset', type: 'INT', optional: true, description: '向后偏移行数（默认 1）' },
      { name: 'default_val', type: 'ANY', optional: true, description: '越界时的默认值（默认 NULL）' },
    ],
    returnType: 'ANY',
    summary: '窗口函数：获取当前分区后第 N 行的列值',
    example: 'LEAD(status, 1) OVER (PARTITION BY order_id ORDER BY updated_at)',
  },
  {
    name: 'NTILE',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [{ name: 'buckets', type: 'INT', description: '均匀切分的分桶数量（正整数）' }],
    returnType: 'INT',
    summary: '窗口函数：将有序分区切分为 N 个近似等大的分桶并返回桶编号',
    example: 'NTILE(4) OVER (ORDER BY score DESC)',
  },
  {
    name: 'FIRST_VALUE',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [{ name: 'expr', type: 'ANY', description: '窗口帧第一行要返回的表达式' }],
    returnType: 'ANY',
    summary: '窗口函数：返回当前窗口帧内首行的值',
  },
  {
    name: 'LAST_VALUE',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [{ name: 'expr', type: 'ANY', description: '窗口帧末行要返回的表达式' }],
    returnType: 'ANY',
    summary: '窗口函数：返回当前窗口帧内末行的值',
  },
  {
    name: 'NTH_VALUE',
    category: 'window',
    dialects: ['Standard SQL'],
    params: [
      { name: 'expr', type: 'ANY', description: '目标表达式' },
      { name: 'n', type: 'INT', description: '第 N 行（从 1 开始）' },
    ],
    returnType: 'ANY',
    summary: '窗口函数：返回当前窗口帧内第 N 行的值',
  },
  {
    name: 'STRING_AGG',
    category: 'aggregate',
    dialects: ['PostgreSQL', 'SQL Server'],
    params: [
      { name: 'expr', type: 'TEXT', description: '待聚合拼接的字段表达式' },
      { name: 'delimiter', type: 'TEXT', description: '元素分隔符' },
    ],
    returnType: 'TEXT',
    summary: '分组聚合函数：按分隔符将多行文本合并为单行',
    example: "STRING_AGG(tag_name, ',')",
  },
  {
    name: 'GROUP_CONCAT',
    category: 'aggregate',
    dialects: ['MySQL', 'SQLite'],
    params: [
      { name: 'expr', type: 'VARCHAR', description: '待合并字段（可含 DISTINCT / ORDER BY / SEPARATOR）' },
    ],
    returnType: 'VARCHAR',
    summary: '分组聚合函数：将分组内多行值合并为一个字符串',
  },
  {
    name: 'LISTAGG',
    category: 'aggregate',
    dialects: ['Oracle', 'Dameng'],
    params: [
      { name: 'expr', type: 'VARCHAR', description: '待拼接字段' },
      { name: 'delimiter', type: 'VARCHAR', optional: true, description: '分隔符' },
    ],
    returnType: 'VARCHAR',
    summary: 'Oracle/达梦分组字符串聚合函数（需配合 WITHIN GROUP）',
  },
];

const SQL_FUNCTION_SIGNATURE_MAP = new Map<string, SqlFunctionSignature>(
  SQL_FUNCTION_SIGNATURES.map((sig) => [sig.name.toUpperCase(), sig]),
);

export function lookupSqlFunctionSignature(name: string): SqlFunctionSignature | null {
  if (!name) return null;
  return SQL_FUNCTION_SIGNATURE_MAP.get(name.trim().toUpperCase()) ?? null;
}

/**
 * Resolves the innermost known SQL function call surrounding `offset` along with
 * the 0-based active parameter index (for `Ctrl+P` Parameter Info popup).
 */
export function getFunctionParameterInfoAtOffset(
  sql: string,
  offset: number,
  options: { engineKey?: string } = {},
): ActiveFunctionParamInfo | null {
  if (!sql || offset < 0) return null;
  const clamped = Math.max(0, Math.min(offset, sql.length));
  const tokens = lexSqlTokens(sql.slice(0, clamped), options.engineKey);
  if (tokens.length === 0) return null;

  interface CallFrame {
    funcName: string | null;
    funcNameFrom: number;
    openParenPos: number;
    commaCount: number;
    hasTokenAfterOpen: boolean;
  }

  const stack: CallFrame[] = [];

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i];
    if (tok.kind === 'lparen') {
      const prev = i > 0 ? tokens[i - 1] : null;
      const isFunc =
        prev &&
        prev.kind === 'word' &&
        // Make sure `(` actually belongs to the identifier (not `IN (` or `AS (`)
        prev.upper !== 'IN' &&
        prev.upper !== 'AS' &&
        prev.upper !== 'VALUES' &&
        prev.upper !== 'OVER' &&
        prev.upper !== 'EXISTS' &&
        prev.upper !== 'WHERE' &&
        prev.upper !== 'AND' &&
        prev.upper !== 'OR';
      stack.push({
        funcName: isFunc ? prev.upper : null,
        funcNameFrom: isFunc ? prev.from : tok.from,
        openParenPos: tok.from,
        commaCount: 0,
        hasTokenAfterOpen: false,
      });
      continue;
    }

    if (tok.kind === 'rparen') {
      if (stack.length > 0) stack.pop();
      continue;
    }

    if (stack.length > 0) {
      const top = stack[stack.length - 1];
      top.hasTokenAfterOpen = true;
      if (tok.kind === 'comma') {
        top.commaCount += 1;
      }
    }
  }

  // Walk from innermost open call frame outwards for the first known SQL function
  for (let i = stack.length - 1; i >= 0; i -= 1) {
    const frame = stack[i];
    if (!frame.funcName) continue;
    const sig = SQL_FUNCTION_SIGNATURE_MAP.get(frame.funcName);
    if (!sig) continue;

    const activeParamIndex = frame.commaCount;
    const displayParamIndex = sig.variadic
      ? Math.min(activeParamIndex, sig.params.length - 1)
      : Math.min(activeParamIndex, Math.max(0, sig.params.length - 1));

    return {
      signature: sig,
      activeParamIndex,
      displayParamIndex,
      funcNameFrom: frame.funcNameFrom,
      openParenPos: frame.openParenPos,
      argCount: frame.hasTokenAfterOpen ? frame.commaCount + 1 : 0,
    };
  }

  return null;
}

// ==================== 4. Built-in Modal Vim Mode Engine (IdeaVim) ====================

export type VimMode = 'NORMAL' | 'INSERT' | 'VISUAL' | 'VISUAL LINE';

export interface VimInternalState {
  mode: VimMode;
  pending: string;
  countStr: string;
  registerText: string;
  registerLinewise: boolean;
  visualAnchor: number | null;
}

export interface VimStepResult {
  handled: boolean;
  nextVim: VimInternalState;
  changes?: { from: number; to: number; insert: string };
  selection?: { anchor: number; head: number };
  triggerUndo?: boolean;
}

export function createInitialVimState(): VimInternalState {
  return {
    mode: 'NORMAL',
    pending: '',
    countStr: '',
    registerText: '',
    registerLinewise: false,
    visualAnchor: null,
  };
}

interface LineBounds {
  lineIndex: number; // 0-based
  from: number;
  to: number; // excludes trailing \n
  endWithNl: number; // includes trailing \n if present
  text: string;
}

function getAllLines(doc: string): LineBounds[] {
  const lines: LineBounds[] = [];
  let start = 0;
  let idx = 0;
  while (start <= doc.length) {
    const nl = doc.indexOf('\n', start);
    if (nl < 0) {
      lines.push({
        lineIndex: idx,
        from: start,
        to: doc.length,
        endWithNl: doc.length,
        text: doc.slice(start),
      });
      break;
    }
    lines.push({
      lineIndex: idx,
      from: start,
      to: nl,
      endWithNl: nl + 1,
      text: doc.slice(start, nl),
    });
    start = nl + 1;
    idx += 1;
  }
  return lines;
}

function lineAtOffset(lines: LineBounds[], offset: number): LineBounds {
  const clamped = Math.max(0, offset);
  let lo = 0;
  let hi = lines.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lines[mid].from <= clamped) lo = mid + 1;
    else hi = mid - 1;
  }
  return lines[Math.max(0, Math.min(hi, lines.length - 1))];
}

function charClass(ch: string): 0 | 1 | 2 {
  if (!ch || /\s/.test(ch)) return 0;
  if (/[A-Za-z0-9_$]/.test(ch) || ch.charCodeAt(0) >= 0x80) return 1;
  return 2;
}

function moveWordForward(doc: string, pos: number, count: number): number {
  let p = Math.max(0, Math.min(pos, doc.length));
  for (let step = 0; step < count; step += 1) {
    if (p >= doc.length) break;
    const startCls = charClass(doc[p]);
    if (startCls !== 0) {
      while (p < doc.length && charClass(doc[p]) === startCls) p += 1;
    }
    while (p < doc.length && charClass(doc[p]) === 0) p += 1;
  }
  return Math.min(p, Math.max(0, doc.length - 1));
}

function moveWordBackward(doc: string, pos: number, count: number): number {
  let p = Math.max(0, Math.min(pos, doc.length));
  for (let step = 0; step < count; step += 1) {
    if (p <= 0) break;
    p -= 1;
    while (p > 0 && charClass(doc[p]) === 0) p -= 1;
    const cls = charClass(doc[p]);
    while (p > 0 && charClass(doc[p - 1]) === cls) p -= 1;
  }
  return Math.max(0, p);
}

function moveWordEnd(doc: string, pos: number, count: number): number {
  let p = Math.max(0, Math.min(pos, doc.length));
  for (let step = 0; step < count; step += 1) {
    if (p >= doc.length - 1) break;
    p += 1;
    while (p < doc.length && charClass(doc[p]) === 0) p += 1;
    const cls = charClass(doc[p]);
    while (p + 1 < doc.length && charClass(doc[p + 1]) === cls) p += 1;
  }
  return Math.min(p, Math.max(0, doc.length - 1));
}

function deleteWordEnd(doc: string, pos: number, forChange: boolean): number {
  const lines = getAllLines(doc);
  const line = lineAtOffset(lines, pos);
  if (pos >= line.to) return pos;
  const startCls = charClass(doc[pos]);
  let p = pos;
  if (startCls === 0) {
    while (p < line.to && charClass(doc[p]) === 0) p += 1;
  } else {
    while (p < line.to && charClass(doc[p]) === startCls) p += 1;
    if (!forChange) {
      while (p < line.to && (doc[p] === ' ' || doc[p] === '\t')) p += 1;
    }
  }
  return p;
}

function findInnerDelimiterRange(
  doc: string,
  pos: number,
  delim: string,
): { from: number; to: number } | null {
  const lines = getAllLines(doc);
  const line = lineAtOffset(lines, pos);

  if (delim === "'" || delim === '"' || delim === '`') {
    // Find quote pairs on current line enclosing cursor (or next pair on current line)
    const positions: number[] = [];
    for (let i = line.from; i < line.to; i += 1) {
      if (doc[i] === delim && doc[i - 1] !== '\\') {
        positions.push(i);
      }
    }
    for (let k = 0; k + 1 < positions.length; k += 2) {
      const open = positions[k];
      const close = positions[k + 1];
      if (pos >= open && pos <= close) {
        return { from: open + 1, to: close };
      }
    }
    for (let k = 0; k + 1 < positions.length; k += 2) {
      const open = positions[k];
      const close = positions[k + 1];
      if (open >= pos) {
        return { from: open + 1, to: close };
      }
    }
    return null;
  }

  const pairMap: Record<string, [string, string]> = {
    '(': ['(', ')'],
    ')': ['(', ')'],
    '[': ['[', ']'],
    ']': ['[', ']'],
    '{': ['{', '}'],
    '}': ['{', '}'],
  };
  const pair = pairMap[delim];
  if (!pair) return null;
  const [openCh, closeCh] = pair;

  // Search outward from `pos` for matching openCh ... closeCh
  let depth = 0;
  let openIdx = -1;
  for (let i = Math.min(pos, doc.length - 1); i >= 0; i -= 1) {
    const ch = doc[i];
    if (ch === closeCh && i !== pos) {
      depth += 1;
    } else if (ch === openCh) {
      if (depth === 0) {
        openIdx = i;
        break;
      }
      depth -= 1;
    }
  }
  if (openIdx < 0) return null;

  depth = 0;
  for (let i = openIdx + 1; i < doc.length; i += 1) {
    const ch = doc[i];
    if (ch === openCh) depth += 1;
    else if (ch === closeCh) {
      if (depth === 0) {
        return { from: openIdx + 1, to: i };
      }
      depth -= 1;
    }
  }
  return null;
}

function clampNormalCursorOnLine(line: LineBounds, pos: number): number {
  if (line.to <= line.from) return line.from;
  return Math.max(line.from, Math.min(pos, line.to - 1));
}

function computeVisualSelection(
  lines: LineBounds[],
  mode: 'VISUAL' | 'VISUAL LINE',
  anchor: number,
  head: number,
  docLen: number,
): { anchor: number; head: number } {
  if (mode === 'VISUAL LINE') {
    const aLine = lineAtOffset(lines, anchor);
    const hLine = lineAtOffset(lines, head);
    if (hLine.lineIndex >= aLine.lineIndex) {
      return { anchor: aLine.from, head: hLine.endWithNl };
    }
    return { anchor: aLine.endWithNl, head: hLine.from };
  }
  // Characterwise visual: include char under head
  if (head >= anchor) {
    return { anchor, head: Math.min(docLen, head + 1) };
  }
  return { anchor: Math.min(docLen, anchor + 1), head };
}

/**
 * Pure state-machine step function for the built-in IdeaVim modal engine.
 * Processes a single key press against `(docText, selFrom, selTo, selHead, vimState)`
 * and returns document changes, updated selection, and next Vim state.
 */
export function stepVimKey(
  docText: string,
  selFrom: number,
  selTo: number,
  selHead: number,
  key: string,
  vim: VimInternalState,
): VimStepResult {
  const lines = getAllLines(docText);
  const docLen = docText.length;
  const clampedHead = Math.max(0, Math.min(selHead, docLen));
  const curLine = lineAtOffset(lines, clampedHead);
  const clearPending = (over: Partial<VimInternalState> = {}): VimInternalState => ({
    ...vim,
    pending: '',
    countStr: '',
    ...over,
  });

  // ---- Escape in any mode ----
  if (key === 'Escape') {
    if (vim.mode === 'INSERT') {
      const nextPos = clampedHead > curLine.from ? clampedHead - 1 : curLine.from;
      return {
        handled: true,
        nextVim: clearPending({ mode: 'NORMAL', visualAnchor: null }),
        selection: { anchor: nextPos, head: nextPos },
      };
    }
    if (vim.mode === 'VISUAL' || vim.mode === 'VISUAL LINE') {
      const targetPos = clampNormalCursorOnLine(curLine, Math.min(clampedHead, Math.max(0, docLen - 1)));
      return {
        handled: true,
        nextVim: clearPending({ mode: 'NORMAL', visualAnchor: null }),
        selection: { anchor: targetPos, head: targetPos },
      };
    }
    return {
      handled: true,
      nextVim: clearPending(),
    };
  }

  // ---- INSERT mode passes all normal keys through ----
  if (vim.mode === 'INSERT') {
    return { handled: false, nextVim: vim };
  }

  // ---- Ignore bare modifier / function keys ----
  if (
    key === 'Shift' ||
    key === 'Control' ||
    key === 'Alt' ||
    key === 'Meta' ||
    key === 'CapsLock' ||
    key === 'Tab' ||
    key.startsWith('Arrow') ||
    /^F\d+$/.test(key)
  ) {
    return { handled: false, nextVim: vim };
  }

  const count = Math.max(1, parseInt(vim.countStr || '1', 10) || 1);

  // ---- Numeric count prefix (`1`-`9`, or `0` when count already started) ----
  if (!vim.pending && /^[1-9]$/.test(key)) {
    return {
      handled: true,
      nextVim: { ...vim, countStr: (vim.countStr + key).slice(0, 4) },
    };
  }
  if (!vim.pending && key === '0' && vim.countStr.length > 0) {
    return {
      handled: true,
      nextVim: { ...vim, countStr: (vim.countStr + '0').slice(0, 4) },
    };
  }

  // ---- VISUAL / VISUAL LINE specific actions ----
  if (vim.mode === 'VISUAL' || vim.mode === 'VISUAL LINE') {
    const vAnchor = vim.visualAnchor ?? selFrom;
    const rawFrom = Math.min(selFrom, selTo);
    const rawTo = Math.max(selFrom, selTo);
    const isLineMode = vim.mode === 'VISUAL LINE';

    if (key === 'v' && vim.mode === 'VISUAL') {
      const p = clampNormalCursorOnLine(curLine, clampedHead > vAnchor ? clampedHead - 1 : clampedHead);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'NORMAL', visualAnchor: null }),
        selection: { anchor: p, head: p },
      };
    }
    if (key === 'V' && vim.mode === 'VISUAL LINE') {
      const p = clampNormalCursorOnLine(curLine, curLine.from);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'NORMAL', visualAnchor: null }),
        selection: { anchor: p, head: p },
      };
    }
    if (key === 'V' && vim.mode === 'VISUAL') {
      const sel = computeVisualSelection(lines, 'VISUAL LINE', vAnchor, clampedHead, docLen);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'VISUAL LINE', visualAnchor: vAnchor }),
        selection: sel,
      };
    }
    if (key === 'v' && vim.mode === 'VISUAL LINE') {
      const sel = computeVisualSelection(lines, 'VISUAL', vAnchor, clampedHead, docLen);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'VISUAL', visualAnchor: vAnchor }),
        selection: sel,
      };
    }
    if (key === 'd' || key === 'x') {
      const deleted = docText.slice(rawFrom, rawTo);
      return {
        handled: true,
        nextVim: clearPending({
          mode: 'NORMAL',
          visualAnchor: null,
          registerText: deleted,
          registerLinewise: isLineMode,
        }),
        changes: { from: rawFrom, to: rawTo, insert: '' },
        selection: { anchor: rawFrom, head: rawFrom },
      };
    }
    if (key === 'c') {
      const deleted = docText.slice(rawFrom, rawTo);
      return {
        handled: true,
        nextVim: clearPending({
          mode: 'INSERT',
          visualAnchor: null,
          registerText: deleted,
          registerLinewise: isLineMode,
        }),
        changes: { from: rawFrom, to: rawTo, insert: '' },
        selection: { anchor: rawFrom, head: rawFrom },
      };
    }
    if (key === 'y') {
      const yanked = docText.slice(rawFrom, rawTo);
      return {
        handled: true,
        nextVim: clearPending({
          mode: 'NORMAL',
          visualAnchor: null,
          registerText: yanked,
          registerLinewise: isLineMode,
        }),
        selection: { anchor: rawFrom, head: rawFrom },
      };
    }
  }

  // ---- Pending multi-key operators ----
  if (vim.pending) {
    const seq = vim.pending + key;

    // `gg` -> jump to first line (or line N)
    if (vim.pending === 'g') {
      if (key === 'g') {
        const targetIdx = vim.countStr ? Math.max(0, Math.min(count - 1, lines.length - 1)) : 0;
        const targetPos = lines[targetIdx].from;
        if (vim.mode === 'VISUAL' || vim.mode === 'VISUAL LINE') {
          const vAnchor = vim.visualAnchor ?? selFrom;
          return {
            handled: true,
            nextVim: clearPending(),
            selection: computeVisualSelection(lines, vim.mode, vAnchor, targetPos, docLen),
          };
        }
        return {
          handled: true,
          nextVim: clearPending(),
          selection: { anchor: targetPos, head: targetPos },
        };
      }
      return { handled: true, nextVim: clearPending() };
    }

    // `ci`, `di`, `yi` waiting for delimiter `'`, `"`, `(`, `)`, `[`, `{`, `` ` ``
    if (vim.pending === 'ci' || vim.pending === 'di' || vim.pending === 'yi') {
      const inner = findInnerDelimiterRange(docText, clampedHead, key);
      if (!inner) {
        return { handled: true, nextVim: clearPending() };
      }
      const textInside = docText.slice(inner.from, inner.to);
      if (vim.pending === 'yi') {
        return {
          handled: true,
          nextVim: clearPending({ registerText: textInside, registerLinewise: false }),
          selection: { anchor: inner.from, head: inner.from },
        };
      }
      const nextMode: VimMode = vim.pending === 'ci' ? 'INSERT' : 'NORMAL';
      return {
        handled: true,
        nextVim: clearPending({
          mode: nextMode,
          registerText: textInside,
          registerLinewise: false,
        }),
        changes: { from: inner.from, to: inner.to, insert: '' },
        selection: { anchor: inner.from, head: inner.from },
      };
    }

    // Operator + `i` (inner text object prefix)
    if ((vim.pending === 'c' || vim.pending === 'd' || vim.pending === 'y') && key === 'i') {
      return {
        handled: true,
        nextVim: { ...vim, pending: `${vim.pending}i` },
      };
    }

    // `dd` / `dw` / `d$`
    if (vim.pending === 'd') {
      if (key === 'd') {
        const endLineIdx = Math.min(lines.length - 1, curLine.lineIndex + count - 1);
        const endLine = lines[endLineIdx];
        let delFrom = curLine.from;
        let delTo = endLine.endWithNl;
        // If deleting last line when there's a preceding newline, remove preceding `\n` too
        if (delTo === docLen && delFrom > 0 && docText[delFrom - 1] === '\n' && endLine.to === endLine.endWithNl) {
          delFrom -= 1;
        }
        const yanked = docText.slice(curLine.from, endLine.to) + '\n';
        const nextCursor = Math.max(0, Math.min(delFrom, docLen - (delTo - delFrom)));
        return {
          handled: true,
          nextVim: clearPending({ registerText: yanked, registerLinewise: true }),
          changes: { from: delFrom, to: delTo, insert: '' },
          selection: { anchor: nextCursor, head: nextCursor },
        };
      }
      if (key === 'w') {
        let target = clampedHead;
        for (let k = 0; k < count; k += 1) {
          target = deleteWordEnd(docText, target, false);
        }
        if (target > clampedHead) {
          return {
            handled: true,
            nextVim: clearPending({
              registerText: docText.slice(clampedHead, target),
              registerLinewise: false,
            }),
            changes: { from: clampedHead, to: target, insert: '' },
            selection: { anchor: clampedHead, head: clampedHead },
          };
        }
        return { handled: true, nextVim: clearPending() };
      }
      if (key === '$') {
        if (curLine.to > clampedHead) {
          return {
            handled: true,
            nextVim: clearPending({
              registerText: docText.slice(clampedHead, curLine.to),
              registerLinewise: false,
            }),
            changes: { from: clampedHead, to: curLine.to, insert: '' },
            selection: {
              anchor: Math.max(curLine.from, clampedHead - 1),
              head: Math.max(curLine.from, clampedHead - 1),
            },
          };
        }
        return { handled: true, nextVim: clearPending() };
      }
      return { handled: true, nextVim: clearPending() };
    }

    // `cc` / `cw` / `c$`
    if (vim.pending === 'c') {
      if (key === 'c') {
        const indentMatch = /^[ \t]*/.exec(curLine.text);
        const indentLen = indentMatch ? indentMatch[0].length : 0;
        const from = curLine.from + indentLen;
        const to = curLine.to;
        return {
          handled: true,
          nextVim: clearPending({
            mode: 'INSERT',
            registerText: curLine.text + '\n',
            registerLinewise: true,
          }),
          changes: { from, to, insert: '' },
          selection: { anchor: from, head: from },
        };
      }
      if (key === 'w') {
        let target = clampedHead;
        for (let k = 0; k < count; k += 1) {
          target = deleteWordEnd(docText, target, true);
        }
        return {
          handled: true,
          nextVim: clearPending({
            mode: 'INSERT',
            registerText: docText.slice(clampedHead, target),
            registerLinewise: false,
          }),
          changes: { from: clampedHead, to: target, insert: '' },
          selection: { anchor: clampedHead, head: clampedHead },
        };
      }
      if (key === '$') {
        return {
          handled: true,
          nextVim: clearPending({
            mode: 'INSERT',
            registerText: docText.slice(clampedHead, curLine.to),
            registerLinewise: false,
          }),
          changes: { from: clampedHead, to: curLine.to, insert: '' },
          selection: { anchor: clampedHead, head: clampedHead },
        };
      }
      return { handled: true, nextVim: clearPending() };
    }

    // `yy` / `yw` / `y$`
    if (vim.pending === 'y') {
      if (key === 'y') {
        const endLineIdx = Math.min(lines.length - 1, curLine.lineIndex + count - 1);
        const endLine = lines[endLineIdx];
        const yanked = docText.slice(curLine.from, endLine.to) + '\n';
        return {
          handled: true,
          nextVim: clearPending({ registerText: yanked, registerLinewise: true }),
        };
      }
      if (key === 'w') {
        let target = clampedHead;
        for (let k = 0; k < count; k += 1) {
          target = deleteWordEnd(docText, target, false);
        }
        return {
          handled: true,
          nextVim: clearPending({
            registerText: docText.slice(clampedHead, target),
            registerLinewise: false,
          }),
        };
      }
      if (key === '$') {
        return {
          handled: true,
          nextVim: clearPending({
            registerText: docText.slice(clampedHead, curLine.to),
            registerLinewise: false,
          }),
        };
      }
      return { handled: true, nextVim: clearPending() };
    }

    void seq;
    return { handled: true, nextVim: clearPending() };
  }

  // ---- Start multi-key sequences ----
  if (key === 'g' || ((key === 'd' || key === 'c' || key === 'y') && vim.mode === 'NORMAL')) {
    return {
      handled: true,
      nextVim: { ...vim, pending: key },
    };
  }

  // ---- Motions (shared across NORMAL, VISUAL, VISUAL LINE) ----
  const applyMotion = (targetPos: number): VimStepResult => {
    if (vim.mode === 'VISUAL' || vim.mode === 'VISUAL LINE') {
      const vAnchor = vim.visualAnchor ?? selFrom;
      return {
        handled: true,
        nextVim: clearPending(),
        selection: computeVisualSelection(lines, vim.mode, vAnchor, targetPos, docLen),
      };
    }
    const targetLine = lineAtOffset(lines, targetPos);
    const clamped = clampNormalCursorOnLine(targetLine, targetPos);
    return {
      handled: true,
      nextVim: clearPending(),
      selection: { anchor: clamped, head: clamped },
    };
  };

  // For Visual mode, effective cursor character is head-1 when extending forward
  const motionOrigin =
    vim.mode === 'VISUAL' && vim.visualAnchor !== null && clampedHead > vim.visualAnchor
      ? Math.max(0, clampedHead - 1)
      : clampedHead;
  const originLine = lineAtOffset(lines, motionOrigin);

  if (key === 'h') {
    return applyMotion(Math.max(originLine.from, motionOrigin - count));
  }
  if (key === 'l') {
    const maxCol = vim.mode === 'NORMAL' ? Math.max(originLine.from, originLine.to - 1) : originLine.to;
    return applyMotion(Math.min(maxCol, motionOrigin + count));
  }
  if (key === 'j') {
    const nextIdx = Math.min(lines.length - 1, originLine.lineIndex + count);
    const col = motionOrigin - originLine.from;
    const targetLine = lines[nextIdx];
    return applyMotion(Math.min(targetLine.to, targetLine.from + col));
  }
  if (key === 'k') {
    const prevIdx = Math.max(0, originLine.lineIndex - count);
    const col = motionOrigin - originLine.from;
    const targetLine = lines[prevIdx];
    return applyMotion(Math.min(targetLine.to, targetLine.from + col));
  }
  if (key === 'w') {
    return applyMotion(moveWordForward(docText, motionOrigin, count));
  }
  if (key === 'b') {
    return applyMotion(moveWordBackward(docText, motionOrigin, count));
  }
  if (key === 'e') {
    return applyMotion(moveWordEnd(docText, motionOrigin, count));
  }
  if (key === '0') {
    return applyMotion(originLine.from);
  }
  if (key === '^') {
    const nonWs = /\S/.exec(originLine.text);
    return applyMotion(originLine.from + (nonWs ? nonWs.index : 0));
  }
  if (key === '$') {
    const endPos =
      vim.mode === 'NORMAL' ? Math.max(originLine.from, originLine.to - 1) : originLine.to;
    return applyMotion(endPos);
  }
  if (key === 'G') {
    const targetIdx = vim.countStr
      ? Math.max(0, Math.min(count - 1, lines.length - 1))
      : lines.length - 1;
    return applyMotion(lines[targetIdx].from);
  }

  // ---- NORMAL-only commands ----
  if (vim.mode === 'NORMAL') {
    if (key === 'i') {
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        selection: { anchor: clampedHead, head: clampedHead },
      };
    }
    if (key === 'I') {
      const nonWs = /\S/.exec(curLine.text);
      const pos = curLine.from + (nonWs ? nonWs.index : 0);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        selection: { anchor: pos, head: pos },
      };
    }
    if (key === 'a') {
      const pos = Math.min(curLine.to, clampedHead + 1);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        selection: { anchor: pos, head: pos },
      };
    }
    if (key === 'A') {
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        selection: { anchor: curLine.to, head: curLine.to },
      };
    }
    if (key === 'o') {
      const indent = /^[ \t]*/.exec(curLine.text)?.[0] ?? '';
      const insert = `\n${indent}`;
      const nextPos = curLine.to + insert.length;
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        changes: { from: curLine.to, to: curLine.to, insert },
        selection: { anchor: nextPos, head: nextPos },
      };
    }
    if (key === 'O') {
      const indent = /^[ \t]*/.exec(curLine.text)?.[0] ?? '';
      const insert = `${indent}\n`;
      const nextPos = curLine.from + indent.length;
      return {
        handled: true,
        nextVim: clearPending({ mode: 'INSERT' }),
        changes: { from: curLine.from, to: curLine.from, insert },
        selection: { anchor: nextPos, head: nextPos },
      };
    }
    if (key === 'v') {
      const sel = computeVisualSelection(lines, 'VISUAL', clampedHead, clampedHead, docLen);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'VISUAL', visualAnchor: clampedHead }),
        selection: sel,
      };
    }
    if (key === 'V') {
      const sel = computeVisualSelection(lines, 'VISUAL LINE', clampedHead, clampedHead, docLen);
      return {
        handled: true,
        nextVim: clearPending({ mode: 'VISUAL LINE', visualAnchor: clampedHead }),
        selection: sel,
      };
    }
    if (key === 'x') {
      if (clampedHead < curLine.to) {
        const end = Math.min(curLine.to, clampedHead + count);
        const removed = docText.slice(clampedHead, end);
        const nextLenOnLine = curLine.to - curLine.from - (end - clampedHead);
        const nextPos =
          nextLenOnLine > 0 ? Math.min(clampedHead, curLine.from + nextLenOnLine - 1) : curLine.from;
        return {
          handled: true,
          nextVim: clearPending({ registerText: removed, registerLinewise: false }),
          changes: { from: clampedHead, to: end, insert: '' },
          selection: { anchor: nextPos, head: nextPos },
        };
      }
      return { handled: true, nextVim: clearPending() };
    }
    if (key === 'D') {
      if (curLine.to > clampedHead) {
        return {
          handled: true,
          nextVim: clearPending({
            registerText: docText.slice(clampedHead, curLine.to),
            registerLinewise: false,
          }),
          changes: { from: clampedHead, to: curLine.to, insert: '' },
          selection: {
            anchor: Math.max(curLine.from, clampedHead - 1),
            head: Math.max(curLine.from, clampedHead - 1),
          },
        };
      }
      return { handled: true, nextVim: clearPending() };
    }
    if (key === 'p') {
      if (!vim.registerText) return { handled: true, nextVim: clearPending() };
      if (vim.registerLinewise) {
        const cleanBody = vim.registerText.endsWith('\n')
          ? vim.registerText.slice(0, -1)
          : vim.registerText;
        const insert = `\n${cleanBody}`;
        const nextPos = curLine.to + 1;
        return {
          handled: true,
          nextVim: clearPending(),
          changes: { from: curLine.to, to: curLine.to, insert },
          selection: { anchor: nextPos, head: nextPos },
        };
      }
      const insertAt = Math.min(curLine.to, clampedHead + 1);
      const nextPos = insertAt + Math.max(0, vim.registerText.length - 1);
      return {
        handled: true,
        nextVim: clearPending(),
        changes: { from: insertAt, to: insertAt, insert: vim.registerText },
        selection: { anchor: nextPos, head: nextPos },
      };
    }
    if (key === 'P') {
      if (!vim.registerText) return { handled: true, nextVim: clearPending() };
      if (vim.registerLinewise) {
        const cleanBody = vim.registerText.endsWith('\n')
          ? vim.registerText.slice(0, -1)
          : vim.registerText;
        const insert = `${cleanBody}\n`;
        return {
          handled: true,
          nextVim: clearPending(),
          changes: { from: curLine.from, to: curLine.from, insert },
          selection: { anchor: curLine.from, head: curLine.from },
        };
      }
      const nextPos = clampedHead + Math.max(0, vim.registerText.length - 1);
      return {
        handled: true,
        nextVim: clearPending(),
        changes: { from: clampedHead, to: clampedHead, insert: vim.registerText },
        selection: { anchor: nextPos, head: nextPos },
      };
    }
    if (key === 'u') {
      return {
        handled: true,
        nextVim: clearPending(),
        triggerUndo: true,
      };
    }
  }

  // Swallow unknown printable characters in NORMAL / VISUAL so they don't mutate the doc
  if (key.length === 1) {
    return { handled: true, nextVim: clearPending() };
  }
  return { handled: false, nextVim: vim };
}

const setVimStateEffect = StateEffect.define<VimInternalState>();

class VimEolBlockCursorWidget extends WidgetType {
  eq(): boolean {
    return true;
  }

  toDOM(): HTMLElement {
    const span = document.createElement('span');
    span.className = 'cm-vim-block-cursor-eol';
    span.textContent = ' ';
    span.setAttribute('aria-hidden', 'true');
    return span;
  }
}

const vimEolBlockWidget = new VimEolBlockCursorWidget();

function buildVimBlockCursorDecos(state: EditorState, vim: VimInternalState): DecorationSet {
  if (vim.mode === 'INSERT') return Decoration.none;
  const head = state.selection.main.head;
  const line = state.doc.lineAt(head);
  const builder = new RangeSetBuilder<Decoration>();

  if (head < line.to) {
    builder.add(head, head + 1, Decoration.mark({ class: 'cm-vim-block-cursor' }));
  } else {
    builder.add(
      head,
      head,
      Decoration.widget({ widget: vimEolBlockWidget, side: 1 }),
    );
  }
  return builder.finish();
}

/**
 * Creates a zero-dependency modal Vim editing extension.
 * Supports NORMAL / INSERT / VISUAL / VISUAL LINE modes, block cursor in NORMAL mode,
 * and real-time mode callbacks via `onModeChange`.
 */
export function createVimModeExtension(onModeChange?: (mode: VimMode) => void): Extension {
  const vimField = StateField.define<VimInternalState>({
    create() {
      onModeChange?.('NORMAL');
      return createInitialVimState();
    },
    update(prev, tr) {
      for (const ef of tr.effects) {
        if (ef.is(setVimStateEffect)) {
          return ef.value;
        }
      }
      return prev;
    },
  });

  const blockCursorField = StateField.define<DecorationSet>({
    create(state) {
      return buildVimBlockCursorDecos(state, state.field(vimField));
    },
    update(_prev, tr) {
      return buildVimBlockCursorDecos(tr.state, tr.state.field(vimField));
    },
    provide: (f) => EditorView.decorations.from(f),
  });

  const modeAttrs = EditorView.editorAttributes.compute([vimField], (state) => {
    const mode = state.field(vimField).mode;
    return {
      class: mode === 'INSERT' ? 'cm-vim-insert-mode' : 'cm-vim-normal-mode',
      'data-vim-mode': mode,
    };
  });

  const keyHandler = Prec.highest(
    EditorView.domEventHandlers({
      keydown(ev, view) {
        // Allow Ctrl+[ as Escape; let all other Ctrl/Meta/Alt IDE shortcuts pass through
        const isCtrlEsc = ev.ctrlKey && !ev.altKey && !ev.metaKey && ev.key === '[';
        if (!isCtrlEsc && (ev.ctrlKey || ev.metaKey || ev.altKey)) {
          return false;
        }

        const effectiveKey = isCtrlEsc ? 'Escape' : ev.key;
        const vim = view.state.field(vimField);
        const sel = view.state.selection.main;
        const docText = view.state.doc.toString();

        const res = stepVimKey(docText, sel.from, sel.to, sel.head, effectiveKey, vim);
        if (!res.handled) return false;

        ev.preventDefault();
        ev.stopPropagation();

        const modeChanged = res.nextVim.mode !== vim.mode;

        if (res.triggerUndo) {
          undo(view);
          view.dispatch({ effects: setVimStateEffect.of(res.nextVim) });
        } else {
          const docLenAfter =
            res.changes !== undefined
              ? docText.length - (res.changes.to - res.changes.from) + res.changes.insert.length
              : docText.length;
          const nextSelection = res.selection
            ? EditorSelection.single(
                Math.max(0, Math.min(res.selection.anchor, docLenAfter)),
                Math.max(0, Math.min(res.selection.head, docLenAfter)),
              )
            : undefined;

          view.dispatch({
            changes: res.changes,
            selection: nextSelection,
            effects: [
              setVimStateEffect.of(res.nextVim),
              ...(nextSelection
                ? [EditorView.scrollIntoView(nextSelection.main.head)]
                : []),
            ],
          });
        }

        if (modeChanged) {
          onModeChange?.(res.nextVim.mode);
        }
        return true;
      },
    }),
  );

  const vimTheme = EditorView.baseTheme({
    '&.cm-vim-normal-mode .cm-cursor-primary': {
      borderLeftColor: 'transparent !important',
    },
    '.cm-vim-block-cursor': {
      backgroundColor: 'var(--accent, #3871e1)',
      color: '#ffffff !important',
      borderRadius: '1px',
    },
    '.cm-vim-block-cursor-eol': {
      display: 'inline-block',
      width: '0.62em',
      backgroundColor: 'var(--accent, #3871e1)',
      opacity: '0.72',
      borderRadius: '1px',
      verticalAlign: 'text-bottom',
    },
  });

  return [vimField, blockCursorField, modeAttrs, keyHandler, vimTheme];
}
