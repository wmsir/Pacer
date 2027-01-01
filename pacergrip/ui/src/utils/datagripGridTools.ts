// Pure DataGrip-grade Result Grid utilities:
// 1. WHERE / ORDER BY smart autocomplete & per-table filter history
// 2. Wide-table Ctrl+F12 fuzzy column matching (camelCase / snake_case initials + substring)
// 3. Bidirectional F4 related rows navigation (parent tables + referencing child tables)
// 4. Multi-row Excel/CSV/Markdown/JSON clipboard parser for INSERT rows, row cloning & quick generators (UUID v4/v7, NOW, DEFAULT)
// 5. BLOB / BYTEA magic-number sniffing (PNG/JPEG/GIF/WebP/SVG/PDF/Gzip) & native Gzip decompression
// 6. Safe zero-eval Custom Scripted Template Extractor engine with 4 built-in presets & persistence
//
// Intentionally dependency-free so both UI bundler builds and direct Node test execution work identically.

// ==================== Shared Storage & Dialect Helpers ====================

export interface GridStorageReadLike {
  getItem: (key: string) => string | null;
}

export interface GridStorageWriteLike {
  setItem: (key: string, value: string) => void;
}

export type GridStorageLike = GridStorageReadLike & GridStorageWriteLike;

function getDefaultLocalStorage(): Storage | null {
  try {
    if (typeof localStorage !== 'undefined') return localStorage;
  } catch {
    // Ignore restricted storage environments
  }
  return null;
}

function quoteDialectIdent(ident: string, engineKey = 'mysql'): string {
  const clean = ident.trim().replace(/^[`"\[]|[`"\]]$/g, '');
  if (!clean) return '""';
  const eng = engineKey.toLowerCase();
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    return `[${clean.replace(/]/g, ']]')}]`;
  }
  if (
    eng.includes('postgres') ||
    eng.includes('pg') ||
    eng.includes('oracle') ||
    eng.includes('dm') ||
    eng.includes('dameng') ||
    eng.includes('kingbase') ||
    eng.includes('gauss') ||
    eng.includes('sqlite') ||
    eng.includes('duckdb')
  ) {
    return `"${clean.replace(/"/g, '""')}"`;
  }
  return `\`${clean.replace(/`/g, '``')}\``;
}

function formatSqlValueLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (val === SQL_DEFAULT_SENTINEL) return 'DEFAULT';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'NULL';
  if (typeof val === 'boolean') return val ? 'TRUE' : 'FALSE';
  const str = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return `'${str.replace(/'/g, "''")}'`;
}

function stripQualifiedTableName(raw: string | null | undefined): string {
  if (!raw) return '';
  let s = raw.trim();
  if (!s) return '';
  if (s.includes('::')) s = s.split('::').pop() ?? s;
  if (s.includes(':')) s = s.split(':').pop() ?? s;
  if (s.includes('.')) s = s.split('.').pop() ?? s;
  return s.replace(/^[`"\[]|[`"\]]$/g, '').trim();
}

// ==================== 1. Wide-Table Ctrl+F12 Fuzzy Column Matcher ====================

export interface ColumnFuzzyMatchResult {
  matched: boolean;
  score: number;
  matchIndices: number[];
}

export interface ColumnJumpDescriptor {
  index: number;
  name: string;
  dataType?: string | null;
  comment?: string | null;
  isPk?: boolean;
  isFk?: boolean;
  fkTarget?: string | null;
  visible: boolean;
}

export interface RankedColumnJumpItem extends ColumnJumpDescriptor {
  score: number;
  matchIndices: number[];
}

export interface HighlightSegment {
  text: string;
  highlight: boolean;
}

function isWordBoundary(target: string, pos: number): boolean {
  if (pos <= 0) return true;
  const prev = target[pos - 1];
  const cur = target[pos];
  if (prev === '_' || prev === '-' || prev === '.' || prev === ' ' || prev === '/') return true;
  // camelCase transition: lower -> Upper, or acronym -> Word (e.g. HTTPServer)
  if (/[a-z0-9]/.test(prev) && /[A-Z]/.test(cur)) return true;
  if (/[A-Z]/.test(prev) && /[A-Z]/.test(cur) && pos + 1 < target.length && /[a-z]/.test(target[pos + 1])) {
    return true;
  }
  return false;
}

/**
 * DataGrip-style fuzzy column matcher supporting:
 * - exact / prefix / substring matches
 * - camelCase & snake_case initial + segment continuation matches (e.g. `pno` -> `policy_no`, `oi` -> `order_items`)
 * - optional fallback match against column comments
 */
export function fuzzyMatchColumnName(
  query: string,
  target: string,
  extraText?: string | null,
): ColumnFuzzyMatchResult {
  const qRaw = query.trim();
  if (!qRaw) {
    return { matched: true, score: 0, matchIndices: [] };
  }
  const q = qRaw.toLowerCase();
  const t = target;
  const tLow = t.toLowerCase();

  // Exact match
  if (tLow === q) {
    return {
      matched: true,
      score: 1200,
      matchIndices: Array.from({ length: t.length }, (_, i) => i),
    };
  }

  // Direct prefix match
  if (tLow.startsWith(q)) {
    return {
      matched: true,
      score: 950 - Math.min(80, t.length - q.length),
      matchIndices: Array.from({ length: q.length }, (_, i) => i),
    };
  }

  // DP subsequence matcher favoring word boundaries (camelCase / snake_case initials) & consecutive runs
  const m = q.length;
  const n = tLow.length;

  // Quick subsequence feasibility check
  let qi = 0;
  for (let ti = 0; ti < n && qi < m; ti += 1) {
    if (tLow[ti] === q[qi]) qi += 1;
  }

  if (qi === m && m <= 64 && n <= 256) {
    const NEG_INF = -1e9;
    // dp[i][j]: best score matching q[0..i] ending at t[j]
    const dp: number[][] = Array.from({ length: m }, () => new Array<number>(n).fill(NEG_INF));
    const prevIdx: number[][] = Array.from({ length: m }, () => new Array<number>(n).fill(-1));

    const boundaries = new Array<boolean>(n);
    for (let j = 0; j < n; j += 1) {
      boundaries[j] = isWordBoundary(t, j);
    }

    for (let j = 0; j < n; j += 1) {
      if (tLow[j] !== q[0]) continue;
      let score = 10;
      if (j === 0) score += 90;
      else if (boundaries[j]) score += 70;
      else score -= j * 2;
      if (qRaw[0] === t[j] && /[A-Z]/.test(qRaw[0])) score += 8;
      dp[0][j] = score;
    }

    for (let i = 1; i < m; i += 1) {
      for (let j = i; j < n; j += 1) {
        if (tLow[j] !== q[i]) continue;
        let best = NEG_INF;
        let bestK = -1;
        for (let k = i - 1; k < j; k += 1) {
          const prevScore = dp[i - 1][k];
          if (prevScore <= NEG_INF / 2) continue;
          let step = 12;
          const gap = j - k - 1;
          if (gap === 0) {
            // Consecutive match inside a word segment
            step += 48;
            if (boundaries[k]) step += 12;
          } else if (boundaries[j]) {
            // Jump cleanly to next camelCase / snake_case word start
            step += 62 - Math.min(20, gap);
          } else {
            step -= gap * 4;
          }
          if (qRaw[i] === t[j] && /[A-Z]/.test(qRaw[i])) step += 8;
          const candidate = prevScore + step;
          if (candidate > best) {
            best = candidate;
            bestK = k;
          }
        }
        dp[i][j] = best;
        prevIdx[i][j] = bestK;
      }
    }

    let bestEnd = -1;
    let bestScore = NEG_INF;
    for (let j = m - 1; j < n; j += 1) {
      if (dp[m - 1][j] > bestScore) {
        bestScore = dp[m - 1][j];
        bestEnd = j;
      }
    }

    if (bestEnd >= 0) {
      const indices: number[] = new Array(m);
      let cur = bestEnd;
      for (let i = m - 1; i >= 0; i -= 1) {
        indices[i] = cur;
        cur = prevIdx[i][cur];
      }
      // Bonus if contiguous substring match exists
      const subIdx = tLow.indexOf(q);
      let finalScore = bestScore - Math.min(60, n - m);
      let finalIndices = indices;
      if (subIdx >= 0) {
        const subScore = 620 + (boundaries[subIdx] ? 120 : 0) - subIdx * 3 - Math.min(60, n - m);
        if (subScore > finalScore) {
          finalScore = subScore;
          finalIndices = Array.from({ length: m }, (_, k) => subIdx + k);
        }
      }
      return { matched: true, score: Math.round(finalScore), matchIndices: finalIndices };
    }
  }

  // Fallback substring match on extraText (e.g. Chinese column comment)
  if (extraText && extraText.toLowerCase().includes(q)) {
    return { matched: true, score: 180, matchIndices: [] };
  }

  return { matched: false, score: -1, matchIndices: [] };
}

export function filterAndRankColumns(
  columns: ColumnJumpDescriptor[],
  query: string,
): RankedColumnJumpItem[] {
  const q = query.trim();
  const out: RankedColumnJumpItem[] = [];
  for (const col of columns) {
    const res = fuzzyMatchColumnName(q, col.name, col.comment);
    if (!res.matched) continue;
    out.push({
      ...col,
      score: res.score,
      matchIndices: res.matchIndices,
    });
  }
  if (q) {
    out.sort((a, b) => b.score - a.score || a.index - b.index);
  }
  return out;
}

export function splitHighlightSegments(text: string, matchIndices: number[]): HighlightSegment[] {
  if (!text) return [];
  if (!matchIndices || matchIndices.length === 0) {
    return [{ text, highlight: false }];
  }
  const hiSet = new Set(matchIndices);
  const segs: HighlightSegment[] = [];
  let curText = '';
  let curHi = hiSet.has(0);
  for (let i = 0; i < text.length; i += 1) {
    const isHi = hiSet.has(i);
    if (isHi === curHi) {
      curText += text[i];
    } else {
      if (curText) segs.push({ text: curText, highlight: curHi });
      curText = text[i];
      curHi = isHi;
    }
  }
  if (curText) segs.push({ text: curText, highlight: curHi });
  return segs;
}

// ==================== 2. WHERE / ORDER BY Autocomplete & History ====================

export const WHERE_ORDER_HISTORY_STORAGE_KEY = 'pacer.gridWhereOrderHistory.v1';

export interface WhereHistoryEntry {
  id: string;
  where: string;
  orderBy: string;
  usedAt: number;
}

export interface ClauseColumnInfo {
  name: string;
  dataType?: string | null;
  comment?: string | null;
}

export interface ClauseEnumOption {
  code: string;
  label: string;
}

export interface ClauseSuggestionItem {
  kind: 'column' | 'operator' | 'enum' | 'direction' | 'keyword';
  label: string;
  insertText: string;
  detail?: string;
  replaceStart: number;
  replaceEnd: number;
  cursorBackOffset?: number;
}

const WHERE_OPERATORS: ReadonlyArray<{
  label: string;
  insertText: string;
  detail: string;
  cursorBackOffset?: number;
}> = [
  { label: 'IS NULL', insertText: 'IS NULL', detail: '为空值' },
  { label: 'IS NOT NULL', insertText: 'IS NOT NULL', detail: '非空值' },
  { label: 'IN ()', insertText: 'IN ()', detail: '集合包含', cursorBackOffset: 1 },
  { label: 'NOT IN ()', insertText: 'NOT IN ()', detail: '集合排除', cursorBackOffset: 1 },
  { label: "LIKE '%%'", insertText: "LIKE '%%'", detail: '模糊匹配', cursorBackOffset: 2 },
  { label: 'BETWEEN', insertText: 'BETWEEN  AND ', detail: '区间范围', cursorBackOffset: 5 },
  { label: '=', insertText: '= ', detail: '等于' },
  { label: '!=', insertText: '!= ', detail: '不等于' },
  { label: '>', insertText: '> ', detail: '大于' },
  { label: '>=', insertText: '>= ', detail: '大于等于' },
  { label: '<', insertText: '< ', detail: '小于' },
  { label: '<=', insertText: '<= ', detail: '小于等于' },
  { label: 'AND', insertText: 'AND ', detail: '逻辑与' },
  { label: 'OR', insertText: 'OR ', detail: '逻辑或' },
];

function readAllFilterHistoryMap(
  storage?: GridStorageReadLike | null,
): Record<string, WhereHistoryEntry[]> {
  const store = storage === undefined ? getDefaultLocalStorage() : storage;
  if (!store) return {};
  try {
    const raw = store.getItem(WHERE_ORDER_HISTORY_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const clean: Record<string, WhereHistoryEntry[]> = {};
    for (const [k, list] of Object.entries(parsed as Record<string, unknown>)) {
      if (!Array.isArray(list)) continue;
      const items: WhereHistoryEntry[] = [];
      for (const it of list) {
        if (!it || typeof it !== 'object') continue;
        const rec = it as Record<string, unknown>;
        const where = String(rec.where ?? '').trim();
        const orderBy = String(rec.orderBy ?? '').trim();
        if (!where && !orderBy) continue;
        items.push({
          id: typeof rec.id === 'string' && rec.id ? rec.id : `wh-${items.length}`,
          where,
          orderBy,
          usedAt: typeof rec.usedAt === 'number' ? rec.usedAt : Date.now(),
        });
      }
      if (items.length > 0) clean[k] = items;
    }
    return clean;
  } catch {
    return {};
  }
}

function writeAllFilterHistoryMap(
  map: Record<string, WhereHistoryEntry[]>,
  storage?: GridStorageWriteLike | null,
): void {
  const store = storage === undefined ? getDefaultLocalStorage() : storage;
  if (!store) return;
  try {
    store.setItem(WHERE_ORDER_HISTORY_STORAGE_KEY, JSON.stringify(map));
  } catch {
    // Ignore storage quota errors
  }
}

export function loadTableFilterHistory(
  tableKey: string,
  storage?: GridStorageReadLike | null,
): WhereHistoryEntry[] {
  const cleanKey = tableKey.trim().toLowerCase();
  if (!cleanKey) return [];
  const all = readAllFilterHistoryMap(storage);
  return all[cleanKey] ?? [];
}

export function recordTableFilterHistory(
  tableKey: string,
  where: string,
  orderBy: string,
  maxEntries = 20,
  storage?: GridStorageLike | null,
): WhereHistoryEntry[] {
  const cleanKey = tableKey.trim().toLowerCase();
  const w = where.trim();
  const o = orderBy.trim();
  if (!cleanKey || (!w && !o)) return loadTableFilterHistory(cleanKey, storage);

  const all = readAllFilterHistoryMap(storage);
  const existing = all[cleanKey] ?? [];
  const deduped = existing.filter((item) => !(item.where === w && item.orderBy === o));
  const entry: WhereHistoryEntry = {
    id: `wh-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    where: w,
    orderBy: o,
    usedAt: Date.now(),
  };
  const next = [entry, ...deduped].slice(0, Math.max(1, maxEntries));
  all[cleanKey] = next;
  writeAllFilterHistoryMap(all, storage);
  return next;
}

export function clearTableFilterHistory(
  tableKey: string,
  storage?: GridStorageLike | null,
): void {
  const cleanKey = tableKey.trim().toLowerCase();
  if (!cleanKey) return;
  const all = readAllFilterHistoryMap(storage);
  delete all[cleanKey];
  writeAllFilterHistoryMap(all, storage);
}

function findTokenBoundsAtCursor(text: string, cursorPos: number): {
  token: string;
  start: number;
  end: number;
} {
  const pos = Math.max(0, Math.min(cursorPos, text.length));
  let start = pos;
  while (start > 0 && /[A-Za-z0-9_$`".'\u4e00-\u9fa5]/.test(text[start - 1])) {
    start -= 1;
  }
  let end = pos;
  while (end < text.length && /[A-Za-z0-9_$`".'\u4e00-\u9fa5]/.test(text[end])) {
    end += 1;
  }
  return { token: text.slice(start, pos), start, end };
}

function formatEnumClauseLiteral(code: string, dataType?: string | null): string {
  const typeLow = (dataType ?? '').toLowerCase();
  const isNumericType = /\b(?:int|bigint|smallint|tinyint|mediumint|decimal|numeric|float|double|number)\b/.test(
    typeLow,
  );
  if (isNumericType && /^-?\d+(?:\.\d+)?$/.test(code) && !(code.length > 1 && code.startsWith('0'))) {
    return code;
  }
  return `'${code.replace(/'/g, "''")}'`;
}

export function getWhereSuggestions(
  input: string,
  cursorPos: number,
  columns: string[],
  opts?: {
    columnMeta?: ClauseColumnInfo[];
    enumDictMap?: Record<string, ClauseEnumOption[]>;
    maxItems?: number;
  },
): ClauseSuggestionItem[] {
  const maxItems = opts?.maxItems ?? 18;
  const pos = Math.max(0, Math.min(cursorPos, input.length));
  const before = input.slice(0, pos);
  const { token, start, end } = findTokenBoundsAtCursor(input, pos);
  const prefixBeforeToken = input.slice(0, start).trimEnd();
  const tokenClean = token.replace(/^['"`]+|['"`]+$/g, '');
  const tokenLow = tokenClean.toLowerCase();

  const metaByCol = new Map<string, ClauseColumnInfo>();
  for (const m of opts?.columnMeta ?? []) {
    metaByCol.set(m.name.toLowerCase(), m);
  }
  const colByLower = new Map<string, string>();
  for (const c of columns) {
    colByLower.set(c.toLowerCase(), c);
  }
  const enumMap = opts?.enumDictMap ?? {};

  const out: ClauseSuggestionItem[] = [];
  const seenKey = new Set<string>();
  const push = (item: ClauseSuggestionItem) => {
    const k = `${item.kind}:${item.label}`;
    if (seenKey.has(k)) return;
    seenKey.add(k);
    out.push(item);
  };

  // Context 1: Enum / value completion right after `<col> = `, `<col> != `, `<col> IN (`, `<col> IN ('a', `
  const valCtxMatch =
    prefixBeforeToken.match(
      /([`"\[]?[A-Za-z0-9_$]+[`"\]]?)\s*(?:=|!=|<>|IN\s*\([^)]*)$/i,
    ) ??
    before.match(/([`"\[]?[A-Za-z0-9_$]+[`"\]]?)\s*(?:=|!=|<>)\s*'([^']*)$/i);

  if (valCtxMatch) {
    const rawCol = valCtxMatch[1].replace(/^[`"\[]|[`"\]]$/g, '');
    const actualCol = colByLower.get(rawCol.toLowerCase());
    if (actualCol) {
      const enumEntries = enumMap[actualCol] ?? [];
      const colMeta = metaByCol.get(actualCol.toLowerCase());
      for (const entry of enumEntries) {
        if (
          !tokenLow ||
          entry.code.toLowerCase().includes(tokenLow) ||
          entry.label.toLowerCase().includes(tokenLow)
        ) {
          const lit = formatEnumClauseLiteral(entry.code, colMeta?.dataType);
          push({
            kind: 'enum',
            label: `${entry.code} (${entry.label})`,
            insertText: lit,
            detail: `${actualCol} 枚举值`,
            replaceStart: start,
            replaceEnd: end,
          });
        }
      }
      if (!tokenLow || 'null'.startsWith(tokenLow)) {
        push({
          kind: 'keyword',
          label: 'NULL',
          insertText: 'NULL',
          detail: '空值常量',
          replaceStart: start,
          replaceEnd: end,
        });
      }
      if (out.length > 0) return out.slice(0, maxItems);
    }
  }

  // Context 2: Right after a known column identifier -> prioritize operators (+ enum quick equality shortcuts)
  const lastWordMatch = prefixBeforeToken.match(/([`"\[]?[A-Za-z0-9_$]+[`"\]]?)$/);
  const lastWordBare = lastWordMatch ? lastWordMatch[1].replace(/^[`"\[]|[`"\]]$/g, '') : '';
  const prevIsKnownCol = Boolean(lastWordBare && colByLower.has(lastWordBare.toLowerCase()));

  if (prevIsKnownCol) {
    const actualCol = colByLower.get(lastWordBare.toLowerCase())!;
    const colMeta = metaByCol.get(actualCol.toLowerCase());
    for (const op of WHERE_OPERATORS) {
      if (!tokenLow || op.label.toLowerCase().includes(tokenLow)) {
        push({
          kind: 'operator',
          label: op.label,
          insertText: op.insertText,
          detail: op.detail,
          replaceStart: start,
          replaceEnd: end,
          cursorBackOffset: op.cursorBackOffset,
        });
      }
    }
    const enumEntries = enumMap[actualCol] ?? [];
    for (const entry of enumEntries) {
      if (
        !tokenLow ||
        entry.code.toLowerCase().includes(tokenLow) ||
        entry.label.toLowerCase().includes(tokenLow)
      ) {
        const lit = formatEnumClauseLiteral(entry.code, colMeta?.dataType);
        push({
          kind: 'enum',
          label: `= ${lit} (${entry.label})`,
          insertText: `= ${lit}`,
          detail: `枚举: ${entry.label}`,
          replaceStart: start,
          replaceEnd: end,
        });
      }
    }
    return out.slice(0, maxItems);
  }

  // Context 3: Column names (fuzzy ranked) + matching SQL operators / keywords
  const rankedCols = columns
    .map((name, index) => {
      const meta = metaByCol.get(name.toLowerCase());
      const match = fuzzyMatchColumnName(tokenClean, name, meta?.comment);
      return { name, index, meta, match };
    })
    .filter((it) => it.match.matched)
    .sort((a, b) => b.match.score - a.match.score || a.index - b.index);

  for (const item of rankedCols) {
    const detailBits = [item.meta?.dataType, item.meta?.comment].filter(Boolean);
    push({
      kind: 'column',
      label: item.name,
      insertText: `${item.name} `,
      detail: detailBits.join(' · ') || '列',
      replaceStart: start,
      replaceEnd: end,
    });
  }

  for (const op of WHERE_OPERATORS) {
    if (!tokenLow || op.label.toLowerCase().includes(tokenLow)) {
      push({
        kind: 'operator',
        label: op.label,
        insertText: op.insertText,
        detail: op.detail,
        replaceStart: start,
        replaceEnd: end,
        cursorBackOffset: op.cursorBackOffset,
      });
    }
  }

  return out.slice(0, maxItems);
}

export function getOrderBySuggestions(
  input: string,
  cursorPos: number,
  columns: string[],
  opts?: {
    columnMeta?: ClauseColumnInfo[];
    maxItems?: number;
  },
): ClauseSuggestionItem[] {
  const maxItems = opts?.maxItems ?? 16;
  const pos = Math.max(0, Math.min(cursorPos, input.length));
  const { token, start, end } = findTokenBoundsAtCursor(input, pos);
  const prefixBeforeToken = input.slice(0, start).trimEnd();
  const tokenClean = token.replace(/^['"`]+|['"`]+$/g, '');
  const tokenLow = tokenClean.toLowerCase();

  const metaByCol = new Map<string, ClauseColumnInfo>();
  for (const m of opts?.columnMeta ?? []) {
    metaByCol.set(m.name.toLowerCase(), m);
  }
  const colByLower = new Map<string, string>();
  for (const c of columns) colByLower.set(c.toLowerCase(), c);

  const out: ClauseSuggestionItem[] = [];
  const lastWordMatch = prefixBeforeToken.match(/([`"\[]?[A-Za-z0-9_$]+[`"\]]?)$/);
  const lastWordBare = lastWordMatch ? lastWordMatch[1].replace(/^[`"\[]|[`"\]]$/g, '') : '';
  const prevIsKnownCol = Boolean(lastWordBare && colByLower.has(lastWordBare.toLowerCase()));

  if (prevIsKnownCol) {
    const dirs = [
      { label: 'DESC', insertText: 'DESC', detail: '降序排列' },
      { label: 'ASC', insertText: 'ASC', detail: '升序排列' },
      { label: 'DESC NULLS LAST', insertText: 'DESC NULLS LAST', detail: '降序（空值置后）' },
      { label: 'ASC NULLS LAST', insertText: 'ASC NULLS LAST', detail: '升序（空值置后）' },
    ];
    for (const d of dirs) {
      if (!tokenLow || d.label.toLowerCase().includes(tokenLow)) {
        out.push({
          kind: 'direction',
          label: d.label,
          insertText: d.insertText,
          detail: d.detail,
          replaceStart: start,
          replaceEnd: end,
        });
      }
    }
    return out.slice(0, maxItems);
  }

  const rankedCols = columns
    .map((name, index) => {
      const meta = metaByCol.get(name.toLowerCase());
      const match = fuzzyMatchColumnName(tokenClean, name, meta?.comment);
      return { name, index, meta, match };
    })
    .filter((it) => it.match.matched)
    .sort((a, b) => b.match.score - a.match.score || a.index - b.index);

  for (const item of rankedCols) {
    const detailBits = [item.meta?.dataType, item.meta?.comment].filter(Boolean);
    out.push({
      kind: 'column',
      label: `${item.name} DESC`,
      insertText: `${item.name} DESC`,
      detail: detailBits.join(' · ') || '降序',
      replaceStart: start,
      replaceEnd: end,
    });
    out.push({
      kind: 'column',
      label: `${item.name} ASC`,
      insertText: `${item.name} ASC`,
      detail: detailBits.join(' · ') || '升序',
      replaceStart: start,
      replaceEnd: end,
    });
  }

  return out.slice(0, maxItems);
}

export function applyClauseSuggestion(
  input: string,
  suggestion: ClauseSuggestionItem,
): { text: string; cursorPos: number } {
  const before = input.slice(0, suggestion.replaceStart);
  const after = input.slice(suggestion.replaceEnd);
  const needsLeadingSpace =
    before.length > 0 && !/[\s(,'"`]$/.test(before) && !/^[\s),]/.test(suggestion.insertText);
  const prefix = needsLeadingSpace ? `${before} ` : before;
  const text = `${prefix}${suggestion.insertText}${after}`;
  const rawCursor = prefix.length + suggestion.insertText.length - (suggestion.cursorBackOffset ?? 0);
  return {
    text,
    cursorPos: Math.max(0, Math.min(text.length, rawCursor)),
  };
}

// ==================== 3. Bidirectional F4 Related Rows Navigation ====================

export interface RelatedNavigationTarget {
  direction: 'parent' | 'child';
  sourceTable: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  value: unknown;
  origin: 'physical' | 'virtual' | 'convention';
  isActiveColumn?: boolean;
  label: string;
}

export interface BidirectionalRelationsResult {
  parents: RelatedNavigationTarget[];
  children: RelatedNavigationTarget[];
}

export interface SimpleFkLike {
  name?: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
}

export interface SimpleVirtualFkLike {
  id: string;
  sourceTablePattern: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  enabled: boolean;
}

export interface SimpleChildRelLike {
  childTable: string;
  childColumn: string;
  masterColumn: string;
  origin: 'physical' | 'virtual' | 'convention';
}

function getRowValueCI(row: Record<string, unknown> | null | undefined, col: string): unknown {
  if (!row || !col) return undefined;
  if (Object.prototype.hasOwnProperty.call(row, col)) return row[col];
  const low = col.toLowerCase();
  for (const k of Object.keys(row)) {
    if (k.toLowerCase() === low) return row[k];
  }
  return undefined;
}

function simpleMatchesPattern(tableName: string, pattern: string): boolean {
  const cleanT = stripQualifiedTableName(tableName).toLowerCase();
  const cleanP = stripQualifiedTableName(pattern).toLowerCase();
  if (!cleanT || !cleanP) return false;
  if (cleanP === '*') return true;
  if (!cleanP.includes('*')) return cleanT === cleanP;
  const escaped = cleanP.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
  return new RegExp(`^${escaped}$`, 'i').test(cleanT);
}

export function buildBidirectionalRelations(opts: {
  currentTable: string;
  activeColumn: string;
  row: Record<string, unknown> | null;
  physicalFks?: SimpleFkLike[];
  virtualFkRules?: SimpleVirtualFkLike[];
  childRelations?: SimpleChildRelLike[];
}): BidirectionalRelationsResult {
  const sourceTable = stripQualifiedTableName(opts.currentTable);
  const activeColLow = (opts.activeColumn || '').trim().toLowerCase();
  const parents: RelatedNavigationTarget[] = [];
  const parentSeen = new Set<string>();

  const pushParent = (item: RelatedNavigationTarget) => {
    const key = `${item.sourceColumn.toLowerCase()}->${item.targetTable.toLowerCase()}.${item.targetColumn.toLowerCase()}`;
    if (parentSeen.has(key)) return;
    parentSeen.add(key);
    parents.push(item);
  };

  for (const fk of opts.physicalFks ?? []) {
    const val = getRowValueCI(opts.row, fk.columnName);
    const refTable = stripQualifiedTableName(fk.referencedTable);
    const isActive = fk.columnName.toLowerCase() === activeColLow;
    pushParent({
      direction: 'parent',
      sourceTable,
      sourceColumn: fk.columnName,
      targetTable: refTable,
      targetColumn: fk.referencedColumn,
      value: val,
      origin: 'physical',
      isActiveColumn: isActive,
      label: `${fk.columnName} → ${refTable}.${fk.referencedColumn}`,
    });
  }

  for (const rule of opts.virtualFkRules ?? []) {
    if (!rule.enabled) continue;
    if (sourceTable && !simpleMatchesPattern(sourceTable, rule.sourceTablePattern)) continue;
    const val = getRowValueCI(opts.row, rule.sourceColumn);
    if (val === undefined && opts.row && !Object.keys(opts.row).some((k) => k.toLowerCase() === rule.sourceColumn.toLowerCase())) {
      continue;
    }
    const refTable = stripQualifiedTableName(rule.targetTable);
    const isActive = rule.sourceColumn.toLowerCase() === activeColLow;
    pushParent({
      direction: 'parent',
      sourceTable,
      sourceColumn: rule.sourceColumn,
      targetTable: refTable,
      targetColumn: rule.targetColumn,
      value: val,
      origin: 'virtual',
      isActiveColumn: isActive,
      label: `${rule.sourceColumn} → ${refTable}.${rule.targetColumn}`,
    });
  }

  // Sort active column's parent FK first, then physical before virtual
  parents.sort((a, b) => {
    if (Boolean(a.isActiveColumn) !== Boolean(b.isActiveColumn)) {
      return a.isActiveColumn ? -1 : 1;
    }
    if (a.origin !== b.origin) {
      return a.origin === 'physical' ? -1 : 1;
    }
    return a.targetTable.localeCompare(b.targetTable);
  });

  const children: RelatedNavigationTarget[] = [];
  const childSeen = new Set<string>();
  for (const rel of opts.childRelations ?? []) {
    const cTable = stripQualifiedTableName(rel.childTable);
    const key = `${cTable.toLowerCase()}.${rel.childColumn.toLowerCase()}<-${rel.masterColumn.toLowerCase()}`;
    if (childSeen.has(key)) continue;
    childSeen.add(key);
    const val = getRowValueCI(opts.row, rel.masterColumn);
    children.push({
      direction: 'child',
      sourceTable,
      sourceColumn: rel.masterColumn,
      targetTable: cTable,
      targetColumn: rel.childColumn,
      value: val,
      origin: rel.origin,
      isActiveColumn: rel.masterColumn.toLowerCase() === activeColLow,
      label: `${cTable}.${rel.childColumn} ← ${rel.masterColumn}`,
    });
  }

  return { parents, children };
}

export interface FkCandidateRecord {
  value: unknown;
  valueText: string;
  titleText: string;
  previewText: string;
}

/** Extracts candidate FK records (ID + name/title column) from already-loaded rows of a parent table. */
export function extractFkCandidatesFromRows(
  rows: Array<Record<string, unknown>>,
  columns: string[],
  referencedColumn: string,
  limit = 150,
): FkCandidateRecord[] {
  const refCol =
    columns.find((c) => c.toLowerCase() === referencedColumn.toLowerCase()) ?? referencedColumn;
  const descriptive = columns
    .filter((c) => c.toLowerCase() !== refCol.toLowerCase())
    .sort((a, b) => {
      const rank = (name: string) => {
        if (/^(name|title|label|username|user_name|full_name|nick_name|nickname)$/i.test(name)) return 0;
        if (/(name|title|label|code|no|desc|email|phone|status)/i.test(name)) return 1;
        return 2;
      };
      return rank(a) - rank(b);
    })
    .slice(0, 3);

  const seen = new Set<string>();
  const out: FkCandidateRecord[] = [];
  for (const row of rows) {
    if (out.length >= limit) break;
    const val = row[refCol];
    if (val === null || val === undefined) continue;
    const valueText = typeof val === 'object' ? JSON.stringify(val) : String(val);
    if (seen.has(valueText)) continue;
    seen.add(valueText);

    const titleCol = descriptive[0];
    const titleRaw = titleCol ? row[titleCol] : undefined;
    const titleText =
      titleRaw !== null && titleRaw !== undefined && titleRaw !== ''
        ? typeof titleRaw === 'object'
          ? JSON.stringify(titleRaw)
          : String(titleRaw)
        : '';

    const previewBits = descriptive
      .map((c) => {
        const v = row[c];
        if (v === null || v === undefined || v === '') return '';
        const s = typeof v === 'object' ? JSON.stringify(v) : String(v);
        return `${c}=${s.length > 28 ? `${s.slice(0, 27)}…` : s}`;
      })
      .filter(Boolean);

    out.push({
      value: val,
      valueText,
      titleText,
      previewText: previewBits.join(' · '),
    });
  }
  return out;
}

export function filterFkCandidateRecords(
  records: FkCandidateRecord[],
  keyword: string,
): FkCandidateRecord[] {
  const q = keyword.trim().toLowerCase();
  if (!q) return records;
  return records.filter(
    (rec) =>
      rec.valueText.toLowerCase().includes(q) ||
      rec.titleText.toLowerCase().includes(q) ||
      rec.previewText.toLowerCase().includes(q),
  );
}

// ==================== 4. Multi-Row Paste -> INSERT, Clone Row & Quick Value Generators ====================

export const SQL_DEFAULT_SENTINEL = '__PACER_SQL_DEFAULT__';

/** Rewrites quoted sentinel tokens produced by SQL literal builders into unquoted SQL `DEFAULT`. */
export function replaceDefaultSentinelsInSql(sql: string): string {
  if (!sql || !sql.includes(SQL_DEFAULT_SENTINEL)) return sql;
  return sql.replace(/'__PACER_SQL_DEFAULT__'/g, 'DEFAULT');
}

function getRandomBytes(length: number): Uint8Array {
  const out = new Uint8Array(length);
  if (typeof globalThis.crypto !== 'undefined' && typeof globalThis.crypto.getRandomValues === 'function') {
    globalThis.crypto.getRandomValues(out);
    return out;
  }
  for (let i = 0; i < length; i += 1) {
    out[i] = Math.floor(Math.random() * 256);
  }
  return out;
}

function bytesToUuidHex(b: Uint8Array): string {
  const hex: string[] = [];
  for (let i = 0; i < 16; i += 1) {
    hex.push(b[i].toString(16).padStart(2, '0'));
  }
  return `${hex[0]}${hex[1]}${hex[2]}${hex[3]}-${hex[4]}${hex[5]}-${hex[6]}${hex[7]}-${hex[8]}${hex[9]}-${hex[10]}${hex[11]}${hex[12]}${hex[13]}${hex[14]}${hex[15]}`;
}

/** Generates an RFC 4122 Version 4 UUID (`xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx`). */
export function generateUuidV4(): string {
  const bytes = getRandomBytes(16);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  return bytesToUuidHex(bytes);
}

/** Generates an RFC 9562 Version 7 time-ordered UUID (`xxxxxxxx-xxxx-7xxx-yxxx-xxxxxxxxxxxx`). */
export function generateUuidV7(nowMs: number = Date.now()): string {
  const bytes = getRandomBytes(16);
  const ts = Math.max(0, Math.floor(nowMs));
  // 48-bit big-endian Unix epoch milliseconds
  bytes[0] = Math.floor(ts / 2 ** 40) & 0xff;
  bytes[1] = Math.floor(ts / 2 ** 32) & 0xff;
  bytes[2] = Math.floor(ts / 2 ** 24) & 0xff;
  bytes[3] = Math.floor(ts / 2 ** 16) & 0xff;
  bytes[4] = Math.floor(ts / 2 ** 8) & 0xff;
  bytes[5] = ts & 0xff;
  // Version 7 (0111)
  bytes[6] = (bytes[6] & 0x0f) | 0x70;
  // Variant RFC 4122 (10xx)
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  return bytesToUuidHex(bytes);
}

/** Formats a local SQL timestamp string (`YYYY-MM-DD HH:mm:ss`). */
export function formatNowSqlTimestamp(date: Date = new Date()): string {
  const pad = (n: number) => (n < 10 ? `0${n}` : String(n));
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(
    date.getHours(),
  )}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

export interface ParsedInsertRowsResult {
  format: 'json' | 'markdown' | 'tsv' | 'csv' | 'empty';
  usedHeaderMapping: boolean;
  matchedColumns: string[];
  rows: Array<Record<string, unknown>>;
}

function normalizePastedCellValue(raw: unknown): unknown {
  if (raw === null || raw === undefined) return null;
  if (typeof raw !== 'string') return raw;
  const trimmed = raw.trim();
  if (
    trimmed === '<NULL>' ||
    trimmed === '*NULL*' ||
    trimmed === 'NULL' ||
    trimmed === '\\N'
  ) {
    return null;
  }
  return raw;
}

function parseDelimitedTextMatrix(text: string, delimiter: '\t' | ','): string[][] {
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = '';
  let inQuotes = false;

  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          cell += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        cell += ch;
      }
      continue;
    }

    if (ch === '"' && cell.length === 0) {
      inQuotes = true;
      continue;
    }
    if (ch === delimiter) {
      row.push(cell);
      cell = '';
      continue;
    }
    if (ch === '\r' || ch === '\n') {
      if (ch === '\r' && text[i + 1] === '\n') i += 1;
      row.push(cell);
      if (row.some((c) => c.trim() !== '')) {
        rows.push(row);
      }
      row = [];
      cell = '';
      continue;
    }
    cell += ch;
  }

  row.push(cell);
  if (row.some((c) => c.trim() !== '')) {
    rows.push(row);
  }
  return rows;
}

function parseMarkdownTableCells(line: string): string[] {
  let s = line.trim();
  if (s.startsWith('|')) s = s.slice(1);
  if (s.endsWith('|') && !s.endsWith('\\|')) s = s.slice(0, -1);
  const out: string[] = [];
  let cur = '';
  for (let i = 0; i < s.length; i += 1) {
    if (s[i] === '\\' && s[i + 1] === '|') {
      cur += '|';
      i += 1;
      continue;
    }
    if (s[i] === '|') {
      out.push(cur.trim());
      cur = '';
      continue;
    }
    cur += s[i];
  }
  out.push(cur.trim());
  return out;
}

function isMarkdownSepRow(line: string): boolean {
  const s = line.trim();
  return s.includes('|') && /^\|?(?:\s*:?-{2,}:?\s*\|)+\s*(?::?-{2,}:?\s*\|?)?$/.test(s);
}

/**
 * Parses Excel TSV, CSV, Markdown table, or JSON array clipboard payloads into INSERT row objects.
 * Automatically detects header row mapping onto `visibleColumns` and converts `NULL`/`<NULL>` to `null`.
 */
export function parseClipboardToInsertRows(
  text: string,
  visibleColumns: string[],
  pkColumns: string[] = [],
): ParsedInsertRowsResult {
  const trimmed = (text ?? '').trim();
  if (!trimmed || visibleColumns.length === 0) {
    return { format: 'empty', usedHeaderMapping: false, matchedColumns: [], rows: [] };
  }

  const colByLower = new Map<string, string>();
  for (const col of visibleColumns) {
    colByLower.set(col.toLowerCase(), col);
  }
  const pkSet = new Set(pkColumns.map((p) => p.toLowerCase()));

  const buildBlankRow = (): Record<string, unknown> => {
    const obj: Record<string, unknown> = {};
    for (const c of visibleColumns) obj[c] = '';
    return obj;
  };

  // 1. JSON Array or single JSON Object
  if (
    (trimmed.startsWith('[') && trimmed.endsWith(']')) ||
    (trimmed.startsWith('{') && trimmed.endsWith('}'))
  ) {
    try {
      const parsed = JSON.parse(trimmed);
      const list = Array.isArray(parsed)
        ? parsed
        : parsed && typeof parsed === 'object'
          ? [parsed]
          : null;
      if (list && list.length > 0 && list.every((it) => it && typeof it === 'object' && !Array.isArray(it))) {
        const matchedSet = new Set<string>();
        const rows: Array<Record<string, unknown>> = [];
        for (const item of list as Array<Record<string, unknown>>) {
          const rowObj = buildBlankRow();
          for (const [k, v] of Object.entries(item)) {
            const actualCol = colByLower.get(k.trim().toLowerCase());
            if (!actualCol) continue;
            matchedSet.add(actualCol);
            rowObj[actualCol] = normalizePastedCellValue(v);
          }
          rows.push(rowObj);
        }
        return {
          format: 'json',
          usedHeaderMapping: true,
          matchedColumns: [...matchedSet],
          rows,
        };
      }
    } catch {
      // Fall through to tabular parsers
    }
  }

  // 2. Markdown Table
  const lines = trimmed.split(/\r?\n/).filter((l) => l.trim().length > 0);
  if (lines.length >= 3 && lines[0].includes('|') && isMarkdownSepRow(lines[1])) {
    const headerCells = parseMarkdownTableCells(lines[0]);
    const headerCols = headerCells.map((h) => colByLower.get(h.trim().toLowerCase()) ?? null);
    const matchedCols = headerCols.filter((c): c is string => c !== null);
    const useHeader = matchedCols.length > 0;
    const rows: Array<Record<string, unknown>> = [];
    for (let r = 2; r < lines.length; r += 1) {
      if (!lines[r].includes('|')) continue;
      const cells = parseMarkdownTableCells(lines[r]);
      const rowObj = buildBlankRow();
      if (useHeader) {
        for (let c = 0; c < cells.length && c < headerCols.length; c += 1) {
          const targetCol = headerCols[c];
          if (targetCol) rowObj[targetCol] = normalizePastedCellValue(cells[c]);
        }
      } else {
        for (let c = 0; c < cells.length && c < visibleColumns.length; c += 1) {
          rowObj[visibleColumns[c]] = normalizePastedCellValue(cells[c]);
        }
      }
      rows.push(rowObj);
    }
    return {
      format: 'markdown',
      usedHeaderMapping: useHeader,
      matchedColumns: useHeader ? matchedCols : visibleColumns.slice(0, headerCells.length),
      rows,
    };
  }

  // 3. Excel TSV vs CSV detection
  const firstLine = lines[0] ?? '';
  const isTsv = firstLine.includes('\t') || text.includes('\t');
  const format: 'tsv' | 'csv' = isTsv ? 'tsv' : 'csv';
  const matrix = parseDelimitedTextMatrix(text, isTsv ? '\t' : ',');
  if (matrix.length === 0) {
    return { format: 'empty', usedHeaderMapping: false, matchedColumns: [], rows: [] };
  }

  const firstRow = matrix[0];
  const headerMapped = firstRow.map((cell) => colByLower.get(cell.trim().toLowerCase()) ?? null);
  const nonEmptyHeaderCells = firstRow.filter((c) => c.trim() !== '').length;
  const matchedHeaderCols = headerMapped.filter((c): c is string => c !== null);
  const isHeaderRow =
    matrix.length >= 2 &&
    nonEmptyHeaderCells > 0 &&
    matchedHeaderCols.length >= Math.max(1, Math.ceil(nonEmptyHeaderCells * 0.5));

  const dataRows = isHeaderRow ? matrix.slice(1) : matrix;
  if (dataRows.length === 0) {
    return { format, usedHeaderMapping: isHeaderRow, matchedColumns: matchedHeaderCols, rows: [] };
  }

  // Positional mapping: if pasting without headers and width equals non-PK column count, skip leading PKs
  const nonPkCols = visibleColumns.filter((c) => !pkSet.has(c.toLowerCase()));
  const positionalCols =
    !isHeaderRow &&
    pkSet.size > 0 &&
    nonPkCols.length > 0 &&
    dataRows[0].length === nonPkCols.length &&
    dataRows[0].length < visibleColumns.length
      ? nonPkCols
      : visibleColumns;

  const rows: Array<Record<string, unknown>> = [];
  for (const line of dataRows) {
    const rowObj = buildBlankRow();
    if (isHeaderRow) {
      for (let c = 0; c < line.length && c < headerMapped.length; c += 1) {
        const targetCol = headerMapped[c];
        if (!targetCol) continue;
        rowObj[targetCol] = normalizePastedCellValue(line[c]);
      }
    } else {
      for (let c = 0; c < line.length && c < positionalCols.length; c += 1) {
        rowObj[positionalCols[c]] = normalizePastedCellValue(line[c]);
      }
    }
    rows.push(rowObj);
  }

  return {
    format,
    usedHeaderMapping: isHeaderRow,
    matchedColumns: isHeaderRow ? matchedHeaderCols : positionalCols.slice(0, dataRows[0].length),
    rows,
  };
}

export interface CloneColumnMetaLike {
  name: string;
  dataType?: string | null;
  defaultValue?: string | null;
  isPrimaryKey?: boolean;
}

export function isAutoIncrementPkColumn(
  colName: string,
  pkColumns: string[],
  columnMeta?: CloneColumnMetaLike[],
  sampleValue?: unknown,
): boolean {
  const low = colName.toLowerCase();
  const isPk = pkColumns.some((pk) => pk.toLowerCase() === low);
  if (!isPk) return false;

  const meta = columnMeta?.find((c) => c.name.toLowerCase() === low);
  const def = (meta?.defaultValue ?? '').toLowerCase();
  const dt = (meta?.dataType ?? '').toLowerCase();
  if (
    def.includes('auto_increment') ||
    def.includes('nextval(') ||
    def.includes('identity') ||
    dt.includes('serial') ||
    dt.includes('identity')
  ) {
    return true;
  }

  // Single integer primary key (e.g. `id BIGINT` or numeric value) is overwhelmingly auto-increment/sequence
  if (pkColumns.length === 1) {
    if (/\b(?:int|bigint|smallint|mediumint|tinyint|integer|serial)\b/.test(dt)) {
      return true;
    }
    if (typeof sampleValue === 'number' && Number.isInteger(sampleValue)) {
      return true;
    }
    if (typeof sampleValue === 'string' && /^\d+$/.test(sampleValue.trim()) && low === 'id') {
      return true;
    }
  }
  return false;
}

/** Clones a row for INSERT while automatically clearing detected auto-increment primary key columns. */
export function cloneRowForInsert(
  sourceRow: Record<string, unknown>,
  columns: string[],
  pkColumns: string[] = [],
  columnMeta?: CloneColumnMetaLike[],
): { clonedRow: Record<string, unknown>; clearedPkColumns: string[] } {
  const clonedRow: Record<string, unknown> = {};
  const clearedPkColumns: string[] = [];
  for (const col of columns) {
    const val = sourceRow[col];
    if (isAutoIncrementPkColumn(col, pkColumns, columnMeta, val)) {
      clonedRow[col] = '';
      clearedPkColumns.push(col);
    } else {
      clonedRow[col] = val === undefined ? null : val;
    }
  }
  return { clonedRow, clearedPkColumns };
}

// ==================== 5. BLOB / BYTEA Magic-Number Sniffer & Gzip Preview ====================

export type BinaryPayloadKind =
  | 'png'
  | 'jpeg'
  | 'gif'
  | 'webp'
  | 'svg'
  | 'pdf'
  | 'gzip'
  | 'binary';

export interface BinaryPayloadInspection {
  kind: BinaryPayloadKind;
  label: string;
  mime: string;
  ext: string;
  bytes: Uint8Array;
  byteLength: number;
  sourceEncoding: 'hex' | 'pg_bytea' | 'data_uri' | 'base64' | 'bytes' | 'svg_text';
  isImage: boolean;
  isGzip: boolean;
  isPdf: boolean;
  dataUrl: string | null;
  pdfVersion?: string;
  hexPreview: string;
}

const B64_ALPHA = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

export function encodeBytesToCellPayload(
  bytes: Uint8Array,
  encoding: 'hex' | 'base64' = 'hex',
): string {
  if (encoding === 'hex') {
    let hex = '0x';
    for (let i = 0; i < bytes.length; i += 1) {
      hex += bytes[i].toString(16).padStart(2, '0');
    }
    return hex;
  }
  return bytesToBase64(bytes);
}

function bytesToBase64(bytes: Uint8Array): string {
  if (typeof btoa === 'function') {
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      const slice = bytes.subarray(i, Math.min(i + chunk, bytes.length));
      bin += String.fromCharCode(...slice);
    }
    return btoa(bin);
  }
  let out = '';
  for (let i = 0; i < bytes.length; i += 3) {
    const b0 = bytes[i];
    const b1 = i + 1 < bytes.length ? bytes[i + 1] : 0;
    const b2 = i + 2 < bytes.length ? bytes[i + 2] : 0;
    const triplet = (b0 << 16) | (b1 << 8) | b2;
    out += B64_ALPHA[(triplet >> 18) & 63];
    out += B64_ALPHA[(triplet >> 12) & 63];
    out += i + 1 < bytes.length ? B64_ALPHA[(triplet >> 6) & 63] : '=';
    out += i + 2 < bytes.length ? B64_ALPHA[triplet & 63] : '=';
  }
  return out;
}

function decodeHexToBytes(raw: string): Uint8Array | null {
  const clean = raw.trim().replace(/^(?:0x|\\x|\\\\x)/i, '').replace(/\s+/g, '');
  if (clean.length < 2 || clean.length % 2 !== 0 || !/^[0-9a-fA-F]+$/.test(clean)) {
    return null;
  }
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function decodeBase64ToBytes(raw: string): Uint8Array | null {
  const clean = raw.trim().replace(/\s+/g, '');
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
      const c0 = B64_ALPHA.indexOf(clean[i]);
      const c1 = B64_ALPHA.indexOf(clean[i + 1]);
      const c2 = clean[i + 2] === '=' ? 0 : B64_ALPHA.indexOf(clean[i + 2]);
      const c3 = clean[i + 3] === '=' ? 0 : B64_ALPHA.indexOf(clean[i + 3]);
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

function formatShortHexPreview(bytes: Uint8Array, maxBytes = 32): string {
  const lim = Math.min(bytes.length, maxBytes);
  const parts: string[] = [];
  for (let i = 0; i < lim; i += 1) {
    parts.push(bytes[i].toString(16).padStart(2, '0').toUpperCase());
  }
  return bytes.length > maxBytes ? `${parts.join(' ')} …` : parts.join(' ');
}

function sniffMagicBytes(bytes: Uint8Array): {
  kind: BinaryPayloadKind;
  label: string;
  mime: string;
  ext: string;
  isImage: boolean;
  isGzip: boolean;
  isPdf: boolean;
  pdfVersion?: string;
} {
  // PNG: 89 50 4E 47 0D 0A 1A 0A
  if (
    bytes.length >= 8 &&
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47 &&
    bytes[4] === 0x0d &&
    bytes[5] === 0x0a &&
    bytes[6] === 0x1a &&
    bytes[7] === 0x0a
  ) {
    return { kind: 'png', label: 'PNG 图片', mime: 'image/png', ext: 'png', isImage: true, isGzip: false, isPdf: false };
  }

  // JPEG: FF D8 FF
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return { kind: 'jpeg', label: 'JPEG 图片', mime: 'image/jpeg', ext: 'jpg', isImage: true, isGzip: false, isPdf: false };
  }

  // GIF: GIF87a / GIF89a
  if (
    bytes.length >= 6 &&
    bytes[0] === 0x47 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x38 &&
    (bytes[4] === 0x37 || bytes[4] === 0x39) &&
    bytes[5] === 0x61
  ) {
    return { kind: 'gif', label: 'GIF 动图', mime: 'image/gif', ext: 'gif', isImage: true, isGzip: false, isPdf: false };
  }

  // WebP: RIFF....WEBP
  if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    return { kind: 'webp', label: 'WebP 图片', mime: 'image/webp', ext: 'webp', isImage: true, isGzip: false, isPdf: false };
  }

  // PDF: %PDF-
  if (
    bytes.length >= 5 &&
    bytes[0] === 0x25 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x44 &&
    bytes[3] === 0x46 &&
    bytes[4] === 0x2d
  ) {
    const head = new TextDecoder('utf-8', { fatal: false }).decode(bytes.subarray(0, 16));
    const verMatch = head.match(/^%PDF-(\d+\.\d+)/);
    return {
      kind: 'pdf',
      label: 'PDF 文档',
      mime: 'application/pdf',
      ext: 'pdf',
      isImage: false,
      isGzip: false,
      isPdf: true,
      pdfVersion: verMatch ? verMatch[1] : undefined,
    };
  }

  // Gzip: 1F 8B
  if (bytes.length >= 2 && bytes[0] === 0x1f && bytes[1] === 0x8b) {
    return { kind: 'gzip', label: 'Gzip 压缩流', mime: 'application/gzip', ext: 'gz', isImage: false, isGzip: true, isPdf: false };
  }

  // SVG XML payload
  const headText = new TextDecoder('utf-8', { fatal: false })
    .decode(bytes.subarray(0, Math.min(bytes.length, 512)))
    .trimStart();
  if (/^<svg\b/i.test(headText) || (/^<\?xml\b/i.test(headText) && /<svg\b/i.test(headText))) {
    return { kind: 'svg', label: 'SVG 矢量图', mime: 'image/svg+xml', ext: 'svg', isImage: true, isGzip: false, isPdf: false };
  }

  return {
    kind: 'binary',
    label: '通用二进制',
    mime: 'application/octet-stream',
    ext: 'bin',
    isImage: false,
    isGzip: false,
    isPdf: false,
  };
}

/**
 * Decodes `0x...` hex, `\x...` PG bytea, base64, data URI, raw `<svg>`, or byte arrays into `Uint8Array`
 * and sniffs magic headers for PNG / JPEG / GIF / WebP / SVG / PDF / Gzip / generic binary.
 */
export function inspectBinaryCellPayload(value: unknown): BinaryPayloadInspection | null {
  if (value === null || value === undefined) return null;

  let bytes: Uint8Array | null = null;
  let sourceEncoding: BinaryPayloadInspection['sourceEncoding'] | null = null;
  let explicitBinarySource = false;

  if (value instanceof Uint8Array) {
    bytes = value;
    sourceEncoding = 'bytes';
    explicitBinarySource = true;
  } else if (
    Array.isArray(value) &&
    value.length > 0 &&
    value.every((n) => typeof n === 'number' && Number.isInteger(n) && n >= 0 && n <= 255)
  ) {
    bytes = Uint8Array.from(value as number[]);
    sourceEncoding = 'bytes';
    explicitBinarySource = true;
  } else if (typeof value === 'string') {
    const trimmed = value.trim();
    if (!trimmed) return null;

    // 1. Data URI
    const dataUri = trimmed.match(/^data:([^;]+);base64,([A-Za-z0-9+/=\s]+)$/i);
    if (dataUri) {
      const dec = decodeBase64ToBytes(dataUri[2]);
      if (dec) {
        bytes = dec;
        sourceEncoding = 'data_uri';
        explicitBinarySource = true;
      }
    }

    // 2. PG bytea (\x... or \\x...)
    if (!bytes && /^(?:\\x|\\\\x)[0-9a-fA-F]{2,}$/i.test(trimmed)) {
      const dec = decodeHexToBytes(trimmed);
      if (dec) {
        bytes = dec;
        sourceEncoding = 'pg_bytea';
        explicitBinarySource = true;
      }
    }

    // 3. Standard hex (0x...)
    if (!bytes && /^0x[0-9a-fA-F]{2,}$/i.test(trimmed)) {
      const dec = decodeHexToBytes(trimmed);
      if (dec) {
        bytes = dec;
        sourceEncoding = 'hex';
        explicitBinarySource = true;
      }
    }

    // 4. Raw SVG markup
    if (
      !bytes &&
      (/^<svg\b[\s\S]*<\/svg>\s*$/i.test(trimmed) ||
        (/^<\?xml\b/i.test(trimmed) && /<svg\b[\s\S]*<\/svg>\s*$/i.test(trimmed)))
    ) {
      bytes = new TextEncoder().encode(trimmed);
      sourceEncoding = 'svg_text';
      explicitBinarySource = true;
    }

    // 5. Base64 string (only accepted if magic header matches a known binary/media format)
    if (!bytes && trimmed.length >= 8 && trimmed.length % 4 === 0 && /^[A-Za-z0-9+/]+=*$/.test(trimmed)) {
      const dec = decodeBase64ToBytes(trimmed);
      if (dec && dec.length >= 2) {
        const sniff = sniffMagicBytes(dec);
        if (sniff.kind !== 'binary') {
          bytes = dec;
          sourceEncoding = 'base64';
        }
      }
    }
  }

  if (!bytes || bytes.length === 0 || !sourceEncoding) return null;

  const sniff = sniffMagicBytes(bytes);
  if (!explicitBinarySource && sniff.kind === 'binary') {
    return null;
  }

  const dataUrl =
    sniff.isImage || sniff.isPdf ? `data:${sniff.mime};base64,${bytesToBase64(bytes)}` : null;

  return {
    kind: sniff.kind,
    label: sniff.label,
    mime: sniff.mime,
    ext: sniff.ext,
    bytes,
    byteLength: bytes.length,
    sourceEncoding,
    isImage: sniff.isImage,
    isGzip: sniff.isGzip,
    isPdf: sniff.isPdf,
    dataUrl,
    pdfVersion: sniff.pdfVersion,
    hexPreview: formatShortHexPreview(bytes),
  };
}

export async function decompressGzipBytesToUtf8(
  bytes: Uint8Array,
): Promise<{ ok: boolean; text: string; byteLength: number; error?: string }> {
  if (typeof DecompressionStream === 'undefined') {
    return {
      ok: false,
      text: '',
      byteLength: 0,
      error: '当前运行环境不支持原生 Gzip 解压流',
    };
  }
  try {
    const safeBytes = new Uint8Array(bytes.byteLength);
    safeBytes.set(bytes);
    const stream = new Blob([safeBytes]).stream().pipeThrough(new DecompressionStream('gzip'));
    const ab = await new Response(stream).arrayBuffer();
    const outBytes = new Uint8Array(ab);
    const text = new TextDecoder('utf-8', { fatal: false }).decode(outBytes);
    return { ok: true, text, byteLength: outBytes.byteLength };
  } catch (err) {
    return {
      ok: false,
      text: '',
      byteLength: 0,
      error: err instanceof Error ? err.message : String(err),
    };
  }
}

// ==================== 6. Safe Zero-Eval Custom Scripted Template Extractors ====================

export const CUSTOM_EXTRACTORS_STORAGE_KEY = 'pacer.customExtractors.v1';

export interface CustomExtractorTemplate {
  id: string;
  name: string;
  description: string;
  template: string;
  extension?: string;
  builtIn?: boolean;
}

export const BUILTIN_CUSTOM_EXTRACTORS: ReadonlyArray<CustomExtractorTemplate> = [
  {
    id: 'builtin-mysql-upsert',
    name: 'MySQL ON DUPLICATE KEY UPDATE',
    description: '生成支持幂等写入与冲突更新的 MySQL Upsert 批量 SQL',
    extension: 'sql',
    builtIn: true,
    template:
      '{{#rows}}INSERT INTO `{{table}}` ({{quotedColumns}}) VALUES ({{sqlValues}}) ON DUPLICATE KEY UPDATE {{mysqlUpdateAssignments}};\n{{/rows}}',
  },
  {
    id: 'builtin-pg-upsert',
    name: 'PostgreSQL ON CONFLICT DO UPDATE',
    description: '按主键生成 PostgreSQL 冲突更新 Upsert SQL',
    extension: 'sql',
    builtIn: true,
    template:
      '{{#rows}}INSERT INTO "{{table}}" ({{quotedColumns}}) VALUES ({{sqlValues}}) ON CONFLICT ({{pgConflictKey}}) DO UPDATE SET {{pgUpdateAssignments}};\n{{/rows}}',
  },
  {
    id: 'builtin-curl-json',
    name: '批量 cURL JSON 请求',
    description: '将每行结果转换为可直接执行的 POST JSON cURL 脚本',
    extension: 'sh',
    builtIn: true,
    template:
      '{{#rows}}curl -X POST "https://api.example.com/{{table}}" -H "Content-Type: application/json" -d \'{{jsonRow}}\'\n{{/rows}}',
  },
  {
    id: 'builtin-feishu-card',
    name: '飞书 / Markdown 播报卡片',
    description: '生成适合群机器人或文档汇报的 Markdown 数据播报卡片',
    extension: 'md',
    builtIn: true,
    template:
      '### 数据播报：{{table}}（共 {{rowCount}} 条）\n> 生成时间：{{now}}\n\n| # | {{mdHeader}} |\n| --- | {{mdSep}} |\n{{#rows}}| {{rowNum}} | {{mdCells}} |\n{{/rows}}',
  },
];

function rowToRawString(val: unknown): string {
  if (val === null || val === undefined) return '';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

function escapeMdCell(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  const s = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
}

function renderRowSection(
  body: string,
  columns: string[],
  row: Record<string, unknown>,
  rowIndex: number,
  totalRows: number,
  globalVars: Record<string, string>,
  engineKey: string,
  primaryKeys: string[],
): string {
  const isFirst = rowIndex === 0;
  const isLast = rowIndex === totalRows - 1;
  const colByLower = new Map<string, string>();
  for (const c of columns) colByLower.set(c.toLowerCase(), c);

  const getCell = (colToken: string): unknown => {
    const clean = colToken.trim();
    if (Object.prototype.hasOwnProperty.call(row, clean)) return row[clean];
    const actual = colByLower.get(clean.toLowerCase());
    return actual !== undefined ? row[actual] : undefined;
  };

  // Conditional blocks inside row: {{#first}}...{{/first}}, {{#last}}...{{/last}}, {{^last}}...{{/last}}
  let rendered = body
    .replace(/\{\{#first\}\}([\s\S]*?)\{\{\/first\}\}/g, (_, inner: string) => (isFirst ? inner : ''))
    .replace(/\{\{\^first\}\}([\s\S]*?)\{\{\/first\}\}/g, (_, inner: string) => (!isFirst ? inner : ''))
    .replace(/\{\{#last\}\}([\s\S]*?)\{\{\/last\}\}/g, (_, inner: string) => (isLast ? inner : ''))
    .replace(/\{\{\^last\}\}([\s\S]*?)\{\{\/last\}\}/g, (_, inner: string) => (!isLast ? inner : ''));

  // Nested column loop: {{#cols}}...{{/cols}}
  rendered = rendered.replace(/\{\{#cols\}\}([\s\S]*?)\{\{\/cols\}\}/g, (_, colBody: string) =>
    columns
      .map((col, cIdx) => {
        const cFirst = cIdx === 0;
        const cLast = cIdx === columns.length - 1;
        const cellVal = row[col];
        let seg = colBody
          .replace(/\{\{#first\}\}([\s\S]*?)\{\{\/first\}\}/g, (__, i: string) => (cFirst ? i : ''))
          .replace(/\{\{\^first\}\}([\s\S]*?)\{\{\/first\}\}/g, (__, i: string) => (!cFirst ? i : ''))
          .replace(/\{\{#last\}\}([\s\S]*?)\{\{\/last\}\}/g, (__, i: string) => (cLast ? i : ''))
          .replace(/\{\{\^last\}\}([\s\S]*?)\{\{\/last\}\}/g, (__, i: string) => (!cLast ? i : ''));
        return seg.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, (__, expr: string) => {
          if (expr === 'col') return col;
          if (expr === 'quotedCol') return quoteDialectIdent(col, engineKey);
          if (expr === 'val') return rowToRawString(cellVal);
          if (expr === 'sqlVal') return formatSqlValueLiteral(cellVal);
          if (expr === 'jsonVal') return JSON.stringify(cellVal ?? null);
          return '';
        });
      })
      .join(''),
  );

  const rowObjSubset: Record<string, unknown> = {};
  for (const col of columns) {
    rowObjSubset[col] = row[col] === undefined ? null : row[col];
  }

  const pkLowerSet = new Set(primaryKeys.map((p) => p.toLowerCase()));
  const updateCols = columns.filter((c) => !pkLowerSet.has(c.toLowerCase()));
  const effectiveUpdateCols = updateCols.length > 0 ? updateCols : columns;
  const effectiveConflictCols =
    primaryKeys.length > 0 ? primaryKeys : columns.length > 0 ? [columns[0]] : ['id'];

  const rowBuiltins: Record<string, string> = {
    ...globalVars,
    index: String(rowIndex),
    rowNum: String(rowIndex + 1),
    jsonRow: JSON.stringify(rowObjSubset),
    sqlValues: columns.map((c) => formatSqlValueLiteral(row[c])).join(', '),
    mysqlUpdateAssignments: effectiveUpdateCols
      .map((c) => `${quoteDialectIdent(c, 'mysql')} = VALUES(${quoteDialectIdent(c, 'mysql')})`)
      .join(', '),
    pgConflictKey: effectiveConflictCols.map((c) => quoteDialectIdent(c, 'postgres')).join(', '),
    pgUpdateAssignments: effectiveUpdateCols
      .map((c) => `${quoteDialectIdent(c, 'postgres')} = EXCLUDED.${quoteDialectIdent(c, 'postgres')}`)
      .join(', '),
    mdCells: columns.map((c) => escapeMdCell(row[c])).join(' | '),
  };

  return rendered.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, (_, rawExpr: string) => {
    const expr = rawExpr.trim();
    if (expr.startsWith('sqlVal ')) {
      return formatSqlValueLiteral(getCell(expr.slice(7)));
    }
    if (expr.startsWith('jsonVal ')) {
      const v = getCell(expr.slice(8));
      return JSON.stringify(v === undefined ? null : v);
    }
    if (Object.prototype.hasOwnProperty.call(rowBuiltins, expr)) {
      return rowBuiltins[expr];
    }
    const directCell = getCell(expr);
    if (directCell !== undefined) {
      return rowToRawString(directCell);
    }
    return '';
  });
}

/**
 * Safe zero-eval template extractor engine supporting:
 * - `{{table}}`, `{{quotedTable}}`, `{{columns}}`, `{{quotedColumns}}`, `{{rowCount}}`, `{{now}}`
 * - `{{#rows}}...{{/rows}}` loop with `{{colName}}`, `{{sqlVal colName}}`, `{{jsonVal colName}}`, `{{jsonRow}}`,
 *   `{{sqlValues}}`, `{{mysqlUpdateAssignments}}`, `{{pgConflictKey}}`, `{{pgUpdateAssignments}}`, `{{mdCells}}`,
 *   `{{index}}`, `{{rowNum}}`, `{{#first}}`, `{{#last}}`, `{{^last}}`, and nested `{{#cols}}...{{/cols}}`.
 */
export function renderCustomExtractor(
  template: string,
  columns: string[],
  rows: Array<Record<string, unknown>>,
  tableName = 'target_table',
  opts?: { engineKey?: string; primaryKeys?: string[]; now?: Date },
): string {
  const safeTable = stripQualifiedTableName(tableName) || 'target_table';
  const engineKey = opts?.engineKey || 'mysql';
  const primaryKeys = opts?.primaryKeys ?? [];
  const isPgTemplate =
    template.includes('ON CONFLICT') || template.includes('pgConflictKey') || template.includes('pgUpdateAssignments');
  const effectiveEngine = isPgTemplate ? 'postgres' : engineKey;

  const globalVars: Record<string, string> = {
    table: safeTable,
    quotedTable: quoteDialectIdent(safeTable, effectiveEngine),
    columns: columns.join(', '),
    quotedColumns: columns.map((c) => quoteDialectIdent(c, effectiveEngine)).join(', '),
    rowCount: String(rows.length),
    now: formatNowSqlTimestamp(opts?.now),
    mdHeader: columns.map((c) => escapeMdCell(c)).join(' | '),
    mdSep: columns.map(() => '---').join(' | '),
  };

  let output = template.replace(/\{\{#rows\}\}([\s\S]*?)\{\{\/rows\}\}/g, (_, rowBody: string) =>
    rows
      .map((row, idx) =>
        renderRowSection(rowBody, columns, row, idx, rows.length, globalVars, effectiveEngine, primaryKeys),
      )
      .join(''),
  );

  output = output.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, (_, rawExpr: string) => {
    const expr = rawExpr.trim();
    if (Object.prototype.hasOwnProperty.call(globalVars, expr)) {
      return globalVars[expr];
    }
    return '';
  });

  return output.trimEnd();
}

function sanitizeCustomExtractor(raw: unknown): CustomExtractorTemplate | null {
  if (!raw || typeof raw !== 'object') return null;
  const obj = raw as Record<string, unknown>;
  const name = String(obj.name ?? '').trim();
  const template = String(obj.template ?? '');
  if (!name || !template.trim()) return null;
  const id =
    typeof obj.id === 'string' && obj.id.trim()
      ? obj.id.trim()
      : `ext-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  return {
    id,
    name,
    description: String(obj.description ?? '').trim(),
    template,
    extension: typeof obj.extension === 'string' && obj.extension.trim() ? obj.extension.trim() : 'txt',
    builtIn: false,
  };
}

export function loadCustomExtractors(storage?: GridStorageReadLike | null): CustomExtractorTemplate[] {
  const store = storage === undefined ? getDefaultLocalStorage() : storage;
  const userList: CustomExtractorTemplate[] = [];
  if (store) {
    try {
      const raw = store.getItem(CUSTOM_EXTRACTORS_STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          for (const item of parsed) {
            const clean = sanitizeCustomExtractor(item);
            if (clean) userList.push(clean);
          }
        }
      }
    } catch {
      // Ignore malformed stored extractors
    }
  }
  return [...BUILTIN_CUSTOM_EXTRACTORS.map((b) => ({ ...b })), ...userList];
}

export function saveCustomExtractors(
  extractors: CustomExtractorTemplate[],
  storage?: GridStorageWriteLike | null,
): CustomExtractorTemplate[] {
  const userOnly: CustomExtractorTemplate[] = [];
  for (const item of extractors) {
    if (item.builtIn) continue;
    const clean = sanitizeCustomExtractor(item);
    if (clean) userOnly.push(clean);
  }
  const store = storage === undefined ? getDefaultLocalStorage() : storage;
  if (store) {
    try {
      store.setItem(CUSTOM_EXTRACTORS_STORAGE_KEY, JSON.stringify(userOnly));
    } catch {
      // Ignore storage quota errors
    }
  }
  return [...BUILTIN_CUSTOM_EXTRACTORS.map((b) => ({ ...b })), ...userOnly];
}

export function upsertCustomExtractor(
  item: Omit<CustomExtractorTemplate, 'id' | 'builtIn'> & { id?: string },
  storage?: GridStorageLike | null,
): CustomExtractorTemplate[] {
  const all = loadCustomExtractors(storage);
  const userOnly = all.filter((e) => !e.builtIn);
  const id =
    item.id?.trim() && !item.id.startsWith('builtin-')
      ? item.id.trim()
      : `ext-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  const clean = sanitizeCustomExtractor({ ...item, id });
  if (!clean) return all;
  const idx = userOnly.findIndex((e) => e.id === id);
  const nextUser = idx >= 0 ? userOnly.map((e, i) => (i === idx ? clean : e)) : [...userOnly, clean];
  return saveCustomExtractors(nextUser, storage);
}

export function deleteCustomExtractor(
  id: string,
  storage?: GridStorageLike | null,
): CustomExtractorTemplate[] {
  const all = loadCustomExtractors(storage);
  const nextUser = all.filter((e) => !e.builtIn && e.id !== id);
  return saveCustomExtractors(nextUser, storage);
}
