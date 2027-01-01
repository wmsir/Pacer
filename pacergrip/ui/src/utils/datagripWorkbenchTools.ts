/**
 * Pacer Studio — DataGrip Workbench Power Utilities.
 *
 * Self-contained pure TypeScript module (zero relative runtime imports) so it runs
 * identically inside the desktop/web UI bundle and directly under `node --test`.
 *
 * Covers:
 *  1. Search Everywhere camelCase / snake_case initials fuzzy scorer
 *  2. Database Tree prefix auto-grouping, Speed Search & 6-color object tagging
 *  3. Multi-object FK-topologically-sorted SQL Generator (Ctrl+Alt+G)
 *  4. Visual Explain plan SVG tree layout & Cost/Time flamegraph diagnostics
 *  5. Terminal ASCII (mysql> / psql) / Markdown / CSV / TSV / JSON -> Virtual Grid parser
 *  6. Clipboard history store & side-by-side line diff (Selection vs Clipboard)
 *  7. Result set comparison with ignored columns & numeric tolerance (±)
 *  8. Lossless incremental Modify Table (Ctrl+F6) ALTER TABLE diff (reorder AFTER/FIRST,
 *     generated columns, CHECK, FK cascades, Charset/Collation)
 *  9. Global Scratches & Attached External Dirs storage helpers
 */

// ==================== Shared Storage Interface ====================

export interface WorkbenchStorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

function resolveStorage(explicit?: WorkbenchStorageLike | null): WorkbenchStorageLike | null {
  if (explicit !== undefined) return explicit;
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch {
    // Ignore restricted storage environments
  }
  return null;
}

// ==================== 1. Search Everywhere & Camel/Snake Fuzzy Scorer ====================

export type SearchEverywhereScope =
  | 'all'
  | 'tables'
  | 'columns'
  | 'routines'
  | 'files'
  | 'actions';

export interface SearchEverywhereSymbolItem {
  id: string;
  kind:
    | 'table'
    | 'view'
    | 'materialized_view'
    | 'column'
    | 'routine'
    | 'trigger'
    | 'sequence'
    | 'synonym';
  name: string;
  profileId: string;
  profileName?: string;
  dbName: string;
  tableName?: string;
  dataType?: string;
  comment?: string | null;
  badge?: string;
}

export interface SearchEverywhereFileItem {
  id?: string;
  path: string;
  name: string;
  dirLabel?: string;
  isScratch?: boolean;
  extension?: string | null;
}

export interface FuzzyMatchResult {
  score: number;
  matchedIndices: number[];
}

function isWordBoundaryAt(text: string, idx: number): boolean {
  if (idx === 0) return true;
  const prev = text[idx - 1];
  const cur = text[idx];
  if (prev === '_' || prev === '-' || prev === '.' || prev === '/' || prev === ' ' || prev === ':') {
    return true;
  }
  // camelCase transition: lower/digit -> Upper
  if (/[a-z0-9]/.test(prev) && /[A-Z]/.test(cur)) {
    return true;
  }
  // Acronym boundary: ABCDef -> D
  if (
    idx + 1 < text.length &&
    /[A-Z]/.test(prev) &&
    /[A-Z]/.test(cur) &&
    /[a-z]/.test(text[idx + 1])
  ) {
    return true;
  }
  return false;
}

function extractBoundaryInitials(text: string): { initials: string; positions: number[] } {
  let initials = '';
  const positions: number[] = [];
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '_' || ch === '-' || ch === '.' || ch === '/' || ch === ' ') continue;
    if (isWordBoundaryAt(text, i)) {
      initials += ch.toLowerCase();
      positions.push(i);
    }
  }
  return { initials, positions };
}

function matchSingleTokenFuzzy(rawToken: string, candidate: string): FuzzyMatchResult {
  const tok = rawToken.trim().toLowerCase();
  if (!tok || !candidate) return { score: 0, matchedIndices: [] };
  const candLow = candidate.toLowerCase();

  // 1. Exact match
  if (candLow === tok) {
    return {
      score: 400,
      matchedIndices: Array.from({ length: candidate.length }, (_, i) => i),
    };
  }

  // 2. Direct prefix match
  if (candLow.startsWith(tok)) {
    return {
      score: 300 - Math.min(40, candidate.length - tok.length),
      matchedIndices: Array.from({ length: tok.length }, (_, i) => i),
    };
  }

  // 3. Word-boundary initials exact/prefix match (e.g. "oi" -> "order_items", "uoi" -> "userOrderId")
  const { initials, positions } = extractBoundaryInitials(candidate);
  if (initials === tok) {
    return { score: 280 - Math.min(25, candidate.length), matchedIndices: positions };
  }
  if (initials.startsWith(tok)) {
    return {
      score: 255 - Math.min(30, candidate.length - tok.length),
      matchedIndices: positions.slice(0, tok.length),
    };
  }

  // 4. Word-boundary substring match (e.g. "items" in "order_items")
  const subIdx = candLow.indexOf(tok);
  if (subIdx >= 0) {
    const atBoundary = isWordBoundaryAt(candidate, subIdx);
    const base = atBoundary ? 235 : 190;
    return {
      score: base - Math.min(35, subIdx * 2) - Math.min(25, candidate.length - tok.length),
      matchedIndices: Array.from({ length: tok.length }, (_, k) => subIdx + k),
    };
  }

  // 5. Dynamic programming camelCase/snake_case boundary-aware subsequence match
  //    e.g. "pno" -> "policy_no" (p at 0, n at 7, o at 8)
  const qLen = tok.length;
  const cLen = candLow.length;
  if (qLen > cLen) return { score: 0, matchedIndices: [] };

  // Precompute boundaries
  const isBound = new Uint8Array(cLen);
  for (let i = 0; i < cLen; i += 1) {
    isBound[i] = isWordBoundaryAt(candidate, i) ? 1 : 0;
  }

  // DP: bestScore[qi][ci] = best score matching tok[0..qi] ending exactly at cand[ci]
  const NEG = -1_000_000;
  const dp: number[][] = Array.from({ length: qLen }, () => new Array<number>(cLen).fill(NEG));
  const prevIdx: number[][] = Array.from({ length: qLen }, () => new Array<number>(cLen).fill(-1));

  for (let ci = 0; ci < cLen; ci += 1) {
    if (candLow[ci] === tok[0]) {
      let s = 20;
      if (ci === 0) s += 45;
      else if (isBound[ci]) s += 32;
      else s -= Math.min(18, ci);
      dp[0][ci] = s;
    }
  }

  for (let qi = 1; qi < qLen; qi += 1) {
    const targetChar = tok[qi];
    for (let ci = qi; ci < cLen; ci += 1) {
      if (candLow[ci] !== targetChar) continue;
      let best = NEG;
      let bestPrev = -1;
      for (let pi = qi - 1; pi < ci; pi += 1) {
        const prevVal = dp[qi - 1][pi];
        if (prevVal <= NEG / 2) continue;
        const gap = ci - pi - 1;
        let step = 16;
        if (gap === 0) {
          step += 28; // consecutive chars (e.g. "no" in "policy_no")
        } else if (isBound[ci]) {
          step += 30 - Math.min(12, gap); // jumped cleanly to next word boundary!
        } else {
          step -= Math.min(20, gap * 2);
        }
        // Extra bonus if uppercase matches uppercase query char
        if (rawToken[qi] && rawToken[qi] === candidate[ci] && /[A-Z]/.test(rawToken[qi])) {
          step += 6;
        }
        const total = prevVal + step;
        if (total > best) {
          best = total;
          bestPrev = pi;
        }
      }
      if (bestPrev >= 0) {
        dp[qi][ci] = best;
        prevIdx[qi][ci] = bestPrev;
      }
    }
  }

  let bestEnd = -1;
  let bestScore = NEG;
  for (let ci = qLen - 1; ci < cLen; ci += 1) {
    if (dp[qLen - 1][ci] > bestScore) {
      bestScore = dp[qLen - 1][ci];
      bestEnd = ci;
    }
  }

  if (bestEnd < 0 || bestScore <= NEG / 2) {
    return { score: 0, matchedIndices: [] };
  }

  const matchedIndices = new Array<number>(qLen);
  let cur = bestEnd;
  for (let qi = qLen - 1; qi >= 0; qi -= 1) {
    matchedIndices[qi] = cur;
    cur = prevIdx[qi][cur];
  }

  // Slight length tie-breaker favoring tighter names
  const finalScore = Math.max(10, bestScore - Math.min(30, Math.floor((cLen - qLen) * 0.8)));
  return { score: finalScore, matchedIndices };
}

/**
 * Scores a candidate name against a query using DataGrip-style camelCase & snake_case
 * initial/boundary fuzzy matching (e.g., `oi` -> `order_items`, `pno` -> `policy_no`).
 */
export function scoreCamelSnakeFuzzy(
  rawQuery: string,
  candidate: string,
  extraText?: string,
): FuzzyMatchResult {
  const q = rawQuery.trim();
  if (!q) return { score: 1, matchedIndices: [] };
  const tokens = q.split(/\s+/).filter(Boolean);

  if (tokens.length === 1) {
    const primary = matchSingleTokenFuzzy(tokens[0], candidate);
    if (primary.score > 0) return primary;
    if (extraText) {
      const secondary = matchSingleTokenFuzzy(tokens[0], extraText);
      if (secondary.score > 0) {
        return { score: Math.max(8, Math.round(secondary.score * 0.55)), matchedIndices: [] };
      }
    }
    return { score: 0, matchedIndices: [] };
  }

  // Multi-token: every token must match either candidate or extraText
  let sum = 0;
  const matchedSet = new Set<number>();
  for (const tok of tokens) {
    const p = matchSingleTokenFuzzy(tok, candidate);
    if (p.score > 0) {
      sum += p.score;
      for (const idx of p.matchedIndices) matchedSet.add(idx);
      continue;
    }
    if (extraText) {
      const s = matchSingleTokenFuzzy(tok, extraText);
      if (s.score > 0) {
        sum += Math.max(8, Math.round(s.score * 0.6));
        continue;
      }
    }
    return { score: 0, matchedIndices: [] };
  }
  return {
    score: sum,
    matchedIndices: Array.from(matchedSet).sort((a, b) => a - b),
  };
}

export function scoreSpeedSearchCandidate(query: string, label: string): number {
  return scoreCamelSnakeFuzzy(query, label).score;
}

// ==================== 2. Database Tree Prefix Grouping & 6-Color Object Tagging ====================

export interface TablePrefixGroupNode<T extends { name: string }> {
  kind: 'group' | 'table';
  id: string;
  prefix?: string;
  label: string;
  tables?: T[];
  table?: T;
}

export function extractTablePrefix(tableName: string): string | null {
  const clean = tableName.trim();
  const idx = clean.indexOf('_');
  if (idx <= 0 || idx >= clean.length - 1) return null;
  const prefix = clean.slice(0, idx + 1);
  // Require at least 2 alphanumeric chars before underscore to avoid noisy single-letter groups
  if (idx < 2 || !/^[A-Za-z][A-Za-z0-9]*_$/.test(prefix)) return null;
  return prefix;
}

/**
 * Automatically collapses 2+ tables sharing the same `prefix_` (e.g. `sys_*`, `ord_*`)
 * into virtual folder nodes while keeping singletons flat.
 */
export function groupTablesByPrefix<T extends { name: string }>(
  tables: T[],
  minGroupSize = 2,
): TablePrefixGroupNode<T>[] {
  const threshold = Math.max(2, minGroupSize);
  const buckets = new Map<string, { displayPrefix: string; items: T[] }>();

  for (const tbl of tables) {
    const pref = extractTablePrefix(tbl.name);
    if (!pref) continue;
    const key = pref.toLowerCase();
    let b = buckets.get(key);
    if (!b) {
      b = { displayPrefix: pref, items: [] };
      buckets.set(key, b);
    }
    b.items.push(tbl);
  }

  const emittedGroups = new Set<string>();
  const result: TablePrefixGroupNode<T>[] = [];

  for (const tbl of tables) {
    const pref = extractTablePrefix(tbl.name);
    const key = pref?.toLowerCase();
    const bucket = key ? buckets.get(key) : undefined;
    if (key && bucket && bucket.items.length >= threshold) {
      if (!emittedGroups.has(key)) {
        emittedGroups.add(key);
        result.push({
          kind: 'group',
          id: `prefix:${key}`,
          prefix: bucket.displayPrefix,
          label: `${bucket.displayPrefix}*`,
          tables: bucket.items,
        });
      }
    } else {
      result.push({
        kind: 'table',
        id: `table:${tbl.name}`,
        label: tbl.name,
        table: tbl,
      });
    }
  }

  return result;
}

export interface TreeObjectColorPreset {
  id: string;
  label: string;
  color: string;
  bg: string;
}

export const TREE_OBJECT_COLOR_PRESETS: TreeObjectColorPreset[] = [
  { id: 'rose', label: '红色', color: '#e5484d', bg: 'rgba(229, 72, 77, 0.14)' },
  { id: 'amber', label: '橙色', color: '#f76b15', bg: 'rgba(247, 107, 21, 0.14)' },
  { id: 'gold', label: '黄色', color: '#e5a000', bg: 'rgba(229, 160, 0, 0.15)' },
  { id: 'emerald', label: '绿色', color: '#30a46c', bg: 'rgba(48, 164, 108, 0.14)' },
  { id: 'cobalt', label: '蓝色', color: '#0090ff', bg: 'rgba(0, 144, 255, 0.14)' },
  { id: 'violet', label: '紫色', color: '#8e4ec6', bg: 'rgba(142, 78, 198, 0.15)' },
];

export const TREE_OBJECT_COLORS_STORAGE_KEY = 'pacer.treeObjectColors.v1';

export function resolveTreeObjectColor(colorId?: string | null): TreeObjectColorPreset | null {
  if (!colorId) return null;
  return TREE_OBJECT_COLOR_PRESETS.find((c) => c.id === colorId) ?? null;
}

export function loadTreeObjectColors(
  storage?: WorkbenchStorageLike | null,
): Record<string, string> {
  const store = resolveStorage(storage);
  if (!store) return {};
  try {
    const raw = store.getItem(TREE_OBJECT_COLORS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    if (!parsed || typeof parsed !== 'object') return {};
    const out: Record<string, string> = {};
    const valid = new Set(TREE_OBJECT_COLOR_PRESETS.map((c) => c.id));
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'string' && valid.has(v)) out[k] = v;
    }
    return out;
  } catch {
    return {};
  }
}

export function saveTreeObjectColor(
  objectKey: string,
  colorId: string | null,
  storage?: WorkbenchStorageLike | null,
): Record<string, string> {
  const current = loadTreeObjectColors(storage);
  if (!colorId) {
    delete current[objectKey];
  } else {
    current[objectKey] = colorId;
  }
  const store = resolveStorage(storage);
  if (store) {
    try {
      store.setItem(TREE_OBJECT_COLORS_STORAGE_KEY, JSON.stringify(current));
    } catch {
      // Ignore quota errors
    }
  }
  return current;
}

// ==================== 3. Multi-Object SQL Generator with FK Topological Sort ====================

type DialectFam = 'mysql' | 'postgres' | 'sqlite' | 'mssql' | 'oracle' | 'clickhouse';

function detectDialect(engineKey: string): DialectFam {
  const e = (engineKey || 'mysql').toLowerCase();
  if (e.includes('sqlite')) return 'sqlite';
  if (e.includes('sqlserver') || e.includes('mssql')) return 'mssql';
  if (e.includes('oracle') || e.includes('dameng') || e === 'dm') return 'oracle';
  if (e.includes('clickhouse')) return 'clickhouse';
  if (e.includes('postgres') || e.includes('kingbase') || e.includes('gauss') || e === 'pg') {
    return 'postgres';
  }
  return 'mysql';
}

function qId(ident: string, engineKey: string): string {
  const clean = ident.trim();
  const fam = detectDialect(engineKey);
  if (fam === 'mssql') return `[${clean.replace(/\]/g, ']]')}]`;
  if (fam === 'postgres' || fam === 'oracle') return `"${clean.replace(/"/g, '""')}"`;
  return `\`${clean.replace(/`/g, '``')}\``;
}

function qStr(val: string): string {
  return `'${val.replace(/'/g, "''")}'`;
}

function qualifyObj(dbName: string | undefined, name: string, engineKey: string): string {
  const cleanDb = (dbName ?? '').trim();
  const fam = detectDialect(engineKey);
  const skip = !cleanDb || cleanDb === 'default' || (fam === 'sqlite' && cleanDb === 'main');
  return skip ? qId(name, engineKey) : `${qId(cleanDb, engineKey)}.${qId(name, engineKey)}`;
}

function fmtDefaultVal(raw: string): string {
  const def = raw.trim();
  if (!def) return '';
  if (
    /^(?:CURRENT_TIMESTAMP(?:\(\d*\))?|CURRENT_DATE|CURRENT_TIME|NOW\(\)|GETDATE\(\)|SYSDATE|NULL|TRUE|FALSE|-?\d+(?:\.\d+)?)$/i.test(
      def,
    ) ||
    (def.startsWith("'") && def.endsWith("'")) ||
    (def.startsWith('(') && def.endsWith(')'))
  ) {
    return def;
  }
  return qStr(def);
}

export interface SqlGeneratorObjectInput {
  kind: 'table' | 'view' | 'materialized_view' | 'routine' | 'trigger' | 'sequence';
  name: string;
  dbName?: string;
  rawDdl?: string | null;
  routineKind?: string;
  columns?: Array<{
    name: string;
    dataType: string;
    nullable: boolean;
    isPrimaryKey?: boolean;
    defaultValue?: string | null;
    comment?: string | null;
  }>;
  indexes?: Array<{
    name: string;
    unique: boolean;
    columns: string[];
    indexType?: string | null;
  }>;
  foreignKeys?: Array<{
    name: string;
    columnName: string;
    referencedTable: string;
    referencedColumn: string;
    onDelete?: string | null;
    onUpdate?: string | null;
  }>;
  comment?: string | null;
  grants?: string[];
}

export interface SqlGeneratorOptions {
  engineKey: string;
  dbName?: string;
  includeDropIfExists: boolean;
  includePrimaryAndForeignKeys: boolean;
  includeIndexes: boolean;
  includeComments: boolean;
  includeGrants: boolean;
  topologicalSortByFk: boolean;
  grantTargetUser?: string;
}

export interface SqlGeneratorResult {
  sql: string;
  orderedNames: string[];
  hasCycle: boolean;
  cycleTables: string[];
  warnings: string[];
}

/**
 * Generates multi-object DDL script with optional FK topological ordering,
 * DROP IF EXISTS (in reverse dependency order), PK/FK, Indexes, Comments, and GRANTs.
 */
export function generateMultiObjectSqlScript(
  objects: SqlGeneratorObjectInput[],
  options: SqlGeneratorOptions,
): SqlGeneratorResult {
  const engineKey = options.engineKey || 'mysql';
  const fam = detectDialect(engineKey);
  const warnings: string[] = [];

  const tables = objects.filter((o) => o.kind === 'table');
  const nonTables = objects.filter((o) => o.kind !== 'table');

  // Topological sort for tables (referenced parent before referencing child)
  let orderedTables = [...tables];
  let hasCycle = false;
  let cycleTables: string[] = [];

  if (options.topologicalSortByFk && tables.length > 1) {
    const byLower = new Map<string, SqlGeneratorObjectInput>();
    for (const t of tables) {
      byLower.set(t.name.toLowerCase(), t);
    }
    const dependents = new Map<string, Set<string>>();
    const inDegree = new Map<string, number>();
    for (const t of tables) {
      const k = t.name.toLowerCase();
      dependents.set(k, new Set());
      inDegree.set(k, 0);
    }

    for (const child of tables) {
      const childKey = child.name.toLowerCase();
      for (const fk of child.foreignKeys ?? []) {
        const parentKey = fk.referencedTable.trim().toLowerCase();
        if (!parentKey || parentKey === childKey || !byLower.has(parentKey)) continue;
        const deps = dependents.get(parentKey)!;
        if (!deps.has(childKey)) {
          deps.add(childKey);
          inDegree.set(childKey, (inDegree.get(childKey) ?? 0) + 1);
        }
      }
    }

    const queue: string[] = [];
    for (const t of tables) {
      const k = t.name.toLowerCase();
      if ((inDegree.get(k) ?? 0) === 0) queue.push(k);
    }

    const sorted: SqlGeneratorObjectInput[] = [];
    const visited = new Set<string>();
    while (queue.length > 0) {
      const cur = queue.shift()!;
      if (visited.has(cur)) continue;
      visited.add(cur);
      sorted.push(byLower.get(cur)!);
      for (const nxt of dependents.get(cur) ?? []) {
        const deg = (inDegree.get(nxt) ?? 1) - 1;
        inDegree.set(nxt, deg);
        if (deg === 0) queue.push(nxt);
      }
    }

    const remaining = tables.filter((t) => !visited.has(t.name.toLowerCase()));
    if (remaining.length > 0) {
      hasCycle = true;
      cycleTables = remaining.map((t) => t.name);
      warnings.push(
        `检测到循环外键依赖 (${cycleTables.join(', ')})，已自动将外键约束延后至表创建完成后追加。`,
      );
      sorted.push(...remaining);
    }
    orderedTables = sorted;
  }

  // Order non-tables: sequences -> views -> materialized_views -> routines -> triggers
  const kindRank: Record<SqlGeneratorObjectInput['kind'], number> = {
    sequence: 1,
    table: 2,
    view: 3,
    materialized_view: 4,
    routine: 5,
    trigger: 6,
  };
  const orderedNonTables = [...nonTables].sort((a, b) => kindRank[a.kind] - kindRank[b.kind]);
  const orderedAll = [
    ...orderedNonTables.filter((o) => o.kind === 'sequence'),
    ...orderedTables,
    ...orderedNonTables.filter((o) => o.kind !== 'sequence'),
  ];

  const blocks: string[] = [];
  const deferredFks: string[] = [];
  const deferCycleFks = hasCycle && fam !== 'sqlite';

  // 1. DROP IF EXISTS section (reverse dependency order so children drop first)
  if (options.includeDropIfExists) {
    const dropOrder = [...orderedAll].reverse();
    const dropLines: string[] = [];
    for (const obj of dropOrder) {
      const qual = qualifyObj(obj.dbName ?? options.dbName, obj.name, engineKey);
      if (obj.kind === 'table') {
        dropLines.push(
          fam === 'oracle' ? `DROP TABLE ${qual} CASCADE CONSTRAINTS;` : `DROP TABLE IF EXISTS ${qual};`,
        );
      } else if (obj.kind === 'view') {
        dropLines.push(`DROP VIEW IF EXISTS ${qual};`);
      } else if (obj.kind === 'materialized_view') {
        dropLines.push(`DROP MATERIALIZED VIEW IF EXISTS ${qual};`);
      } else if (obj.kind === 'routine') {
        const rk = (obj.routineKind ?? '').toUpperCase().includes('FUNC') ? 'FUNCTION' : 'PROCEDURE';
        dropLines.push(`DROP ${rk} IF EXISTS ${qual};`);
      } else if (obj.kind === 'trigger') {
        dropLines.push(`DROP TRIGGER IF EXISTS ${qual};`);
      } else if (obj.kind === 'sequence') {
        dropLines.push(`DROP SEQUENCE IF EXISTS ${qual};`);
      }
    }
    if (dropLines.length > 0) {
      blocks.push(`-- DROP 对象（按依赖逆序）\n${dropLines.join('\n')}`);
    }
  }

  // 2. CREATE definitions
  for (const obj of orderedAll) {
    const db = obj.dbName ?? options.dbName;
    const qual = qualifyObj(db, obj.name, engineKey);

    if (obj.kind === 'table' && obj.columns && obj.columns.length > 0) {
      const colLines: string[] = [];
      const pkCols = obj.columns.filter((c) => c.isPrimaryKey);
      for (const col of obj.columns) {
        const parts = [qId(col.name, engineKey), col.dataType || 'VARCHAR(128)'];
        if (!col.nullable || (options.includePrimaryAndForeignKeys && col.isPrimaryKey)) {
          parts.push('NOT NULL');
        }
        if (col.defaultValue && col.defaultValue.trim()) {
          parts.push(`DEFAULT ${fmtDefaultVal(col.defaultValue)}`);
        }
        if (options.includeComments && fam === 'mysql' && col.comment?.trim()) {
          parts.push(`COMMENT ${qStr(col.comment.trim())}`);
        }
        colLines.push(`  ${parts.join(' ')}`);
      }

      if (options.includePrimaryAndForeignKeys && pkCols.length > 0 && fam !== 'clickhouse') {
        colLines.push(`  PRIMARY KEY (${pkCols.map((c) => qId(c.name, engineKey)).join(', ')})`);
      }

      // Indexes
      const postStmts: string[] = [];
      if (options.includeIndexes && obj.indexes?.length) {
        for (const idx of obj.indexes) {
          if (idx.name.toUpperCase() === 'PRIMARY' || idx.indexType?.toUpperCase() === 'PRIMARY') {
            continue;
          }
          const colsSql = idx.columns.map((c) => qId(c, engineKey)).join(', ');
          if (!colsSql) continue;
          if (fam === 'mysql') {
            const kw = idx.unique ? 'UNIQUE KEY' : 'KEY';
            colLines.push(`  ${kw} ${qId(idx.name, engineKey)} (${colsSql})`);
          } else {
            const kw = idx.unique ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
            postStmts.push(`${kw} ${qId(idx.name, engineKey)} ON ${qual} (${colsSql});`);
          }
        }
      }

      // Foreign Keys
      if (options.includePrimaryAndForeignKeys && obj.foreignKeys?.length) {
        for (let i = 0; i < obj.foreignKeys.length; i += 1) {
          const fk = obj.foreignKeys[i];
          if (fam === 'clickhouse') continue;
          const fkName = fk.name?.trim() || `fk_${obj.name}_${fk.columnName}_${i + 1}`;
          const refQual = qualifyObj(db, fk.referencedTable, engineKey);
          const onDel = fk.onDelete && fk.onDelete !== 'NO ACTION' ? ` ON DELETE ${fk.onDelete}` : '';
          const onUpd =
            fam !== 'oracle' && fk.onUpdate && fk.onUpdate !== 'NO ACTION'
              ? ` ON UPDATE ${fk.onUpdate}`
              : '';
          const clause = `CONSTRAINT ${qId(fkName, engineKey)} FOREIGN KEY (${qId(fk.columnName, engineKey)}) REFERENCES ${refQual} (${qId(fk.referencedColumn, engineKey)})${onDel}${onUpd}`;
          if (deferCycleFks) {
            deferredFks.push(`ALTER TABLE ${qual} ADD ${clause};`);
          } else {
            colLines.push(`  ${clause}`);
          }
        }
      }

      let suffix = ';';
      if (fam === 'mysql') {
        const cmt =
          options.includeComments && obj.comment?.trim()
            ? ` COMMENT=${qStr(obj.comment.trim())}`
            : '';
        suffix = ` ENGINE=InnoDB DEFAULT CHARSET=utf8mb4${cmt};`;
      } else if (fam === 'clickhouse') {
        const orderBy = pkCols.length > 0 ? pkCols.map((c) => qId(c.name, engineKey)).join(', ') : 'tuple()';
        suffix = ` ENGINE = MergeTree() ORDER BY (${orderBy});`;
      }

      const tblStmts = [`CREATE TABLE ${qual} (\n${colLines.join(',\n')}\n)${suffix}`];

      if (options.includeComments && (fam === 'postgres' || fam === 'oracle')) {
        if (obj.comment?.trim()) {
          tblStmts.push(`COMMENT ON TABLE ${qual} IS ${qStr(obj.comment.trim())};`);
        }
        for (const col of obj.columns) {
          if (col.comment?.trim()) {
            tblStmts.push(
              `COMMENT ON COLUMN ${qual}.${qId(col.name, engineKey)} IS ${qStr(col.comment.trim())};`,
            );
          }
        }
      }

      tblStmts.push(...postStmts);
      blocks.push(tblStmts.join('\n'));
    } else if (obj.rawDdl && obj.rawDdl.trim()) {
      const cleaned = obj.rawDdl.trim().replace(/;+\s*$/, '') + ';';
      blocks.push(cleaned);
    } else {
      blocks.push(`-- 对象 ${obj.kind.toUpperCase()} ${qual} 未获取到源码定义`);
    }
  }

  if (deferredFks.length > 0) {
    blocks.push(`-- 延后外键约束（打破循环依赖）\n${deferredFks.join('\n')}`);
  }

  // 3. GRANT statements
  if (options.includeGrants) {
    const grantee = (options.grantTargetUser ?? '').trim() || (fam === 'mysql' ? `'app_user'@'%'` : 'app_user');
    const grantLines: string[] = [];
    for (const obj of orderedAll) {
      if (obj.grants && obj.grants.length > 0) {
        for (const g of obj.grants) {
          grantLines.push(g.trim().endsWith(';') ? g.trim() : `${g.trim()};`);
        }
        continue;
      }
      const qual = qualifyObj(obj.dbName ?? options.dbName, obj.name, engineKey);
      if (obj.kind === 'table') {
        grantLines.push(`GRANT SELECT, INSERT, UPDATE, DELETE ON ${qual} TO ${grantee};`);
      } else if (obj.kind === 'view' || obj.kind === 'materialized_view') {
        grantLines.push(`GRANT SELECT ON ${qual} TO ${grantee};`);
      } else if (obj.kind === 'routine') {
        const rk = (obj.routineKind ?? '').toUpperCase().includes('FUNC') ? 'FUNCTION' : 'PROCEDURE';
        grantLines.push(`GRANT EXECUTE ON ${rk} ${qual} TO ${grantee};`);
      }
    }
    if (grantLines.length > 0) {
      blocks.push(`-- 权限授权 (GRANT)\n${grantLines.join('\n')}`);
    }
  }

  return {
    sql: blocks.join('\n\n'),
    orderedNames: orderedAll.map((o) => o.name),
    hasCycle,
    cycleTables,
    warnings,
  };
}

// ==================== 4. Visual Explain Tree Layout & Flamegraph ====================

export interface ExplainNodeLike {
  id: string;
  parentId?: string | null;
  operation: string;
  objectName?: string | null;
  indexName?: string | null;
  totalCost: number;
  selfCost: number;
  costPct: number;
  actualTimeMs?: number | null;
  estRows: number;
  actualRows?: number | null;
  rowSkewRatio?: number | null;
  warnings: string[];
  filter?: string | null;
}

export interface ExplainLayoutNode {
  node: ExplainNodeLike;
  x: number;
  y: number;
  width: number;
  height: number;
  depth: number;
  severity: 'normal' | 'warn' | 'critical';
  badges: string[];
}

export interface ExplainLayoutEdge {
  fromId: string;
  toId: string;
  pathD: string;
}

export interface ExplainTreeLayoutResult {
  nodes: ExplainLayoutNode[];
  edges: ExplainLayoutEdge[];
  width: number;
  height: number;
}

export function classifyExplainNodeDiagnostics(node: ExplainNodeLike): {
  severity: 'normal' | 'warn' | 'critical';
  badges: string[];
} {
  const badges: string[] = [];
  const opLow = node.operation.toLowerCase();
  const warnJoin = node.warnings.join(' ').toLowerCase();

  if (
    opLow.includes('seq scan') ||
    opLow.includes('full table') ||
    opLow.includes('all') && !node.indexName ||
    warnJoin.includes('全表') ||
    warnJoin.includes('full scan')
  ) {
    badges.push('全表扫描');
  }
  if (
    opLow.includes('filesort') ||
    opLow.includes('temporary') ||
    opLow.includes('sort') ||
    warnJoin.includes('临时') ||
    warnJoin.includes('filesort') ||
    warnJoin.includes('排序')
  ) {
    badges.push('临时排序');
  }
  if (
    (node.rowSkewRatio !== null && node.rowSkewRatio !== undefined && (node.rowSkewRatio >= 5 || node.rowSkewRatio <= 0.2)) ||
    warnJoin.includes('偏差') ||
    warnJoin.includes('skew')
  ) {
    badges.push('预估行数偏差');
  }
  if (node.costPct >= 45 && badges.length === 0) {
    badges.push('高开销算子');
  }

  let severity: 'normal' | 'warn' | 'critical' = 'normal';
  if (badges.includes('全表扫描') || badges.includes('预估行数偏差') || node.costPct >= 50) {
    severity = 'critical';
  } else if (badges.length > 0 || node.warnings.length > 0 || node.costPct >= 25) {
    severity = 'warn';
  }
  return { severity, badges };
}

export function computeExplainTreeLayout(
  rawNodes: ExplainNodeLike[],
  bottleneckNodeId?: string | null,
): ExplainTreeLayoutResult {
  if (rawNodes.length === 0) {
    return { nodes: [], edges: [], width: 600, height: 220 };
  }

  const cardW = 228;
  const cardH = 88;
  const gapX = 36;
  const gapY = 54;
  const pad = 28;

  const byId = new Map(rawNodes.map((n) => [n.id, n]));
  const childrenMap = new Map<string, ExplainNodeLike[]>();
  const roots: ExplainNodeLike[] = [];

  for (const n of rawNodes) {
    childrenMap.set(n.id, []);
  }
  for (const n of rawNodes) {
    if (n.parentId && byId.has(n.parentId) && n.parentId !== n.id) {
      childrenMap.get(n.parentId)!.push(n);
    } else {
      roots.push(n);
    }
  }
  if (roots.length === 0) roots.push(rawNodes[0]);

  // Compute leaf-width allocation recursively
  const subtreeLeafCount = new Map<string, number>();
  const visited = new Set<string>();
  function measure(id: string): number {
    if (visited.has(id)) return 1;
    visited.add(id);
    const kids = childrenMap.get(id) ?? [];
    if (kids.length === 0) {
      subtreeLeafCount.set(id, 1);
      return 1;
    }
    let sum = 0;
    for (const k of kids) sum += measure(k.id);
    const total = Math.max(1, sum);
    subtreeLeafCount.set(id, total);
    return total;
  }
  for (const r of roots) measure(r.id);

  const layoutNodes: ExplainLayoutNode[] = [];
  const posById = new Map<string, ExplainLayoutNode>();
  const placed = new Set<string>();

  function place(node: ExplainNodeLike, leftSlot: number, depth: number) {
    if (placed.has(node.id)) return;
    placed.add(node.id);
    const span = subtreeLeafCount.get(node.id) ?? 1;
    const centerSlot = leftSlot + (span - 1) / 2;
    const x = pad + Math.round(centerSlot * (cardW + gapX));
    const y = pad + depth * (cardH + gapY);
    const diag = classifyExplainNodeDiagnostics(node);
    const severity = node.id === bottleneckNodeId ? 'critical' : diag.severity;
    const item: ExplainLayoutNode = {
      node,
      x,
      y,
      width: cardW,
      height: cardH,
      depth,
      severity,
      badges: diag.badges,
    };
    layoutNodes.push(item);
    posById.set(node.id, item);

    let cursor = leftSlot;
    for (const child of childrenMap.get(node.id) ?? []) {
      place(child, cursor, depth + 1);
      cursor += subtreeLeafCount.get(child.id) ?? 1;
    }
  }

  let rootCursor = 0;
  for (const r of roots) {
    place(r, rootCursor, 0);
    rootCursor += subtreeLeafCount.get(r.id) ?? 1;
  }
  // Place any unvisited orphan nodes
  for (const n of rawNodes) {
    if (!placed.has(n.id)) {
      place(n, rootCursor, 0);
      rootCursor += 1;
    }
  }

  const edges: ExplainLayoutEdge[] = [];
  for (const ln of layoutNodes) {
    const pid = ln.node.parentId;
    if (!pid) continue;
    const parent = posById.get(pid);
    if (!parent) continue;
    const x1 = parent.x + parent.width / 2;
    const y1 = parent.y + parent.height;
    const x2 = ln.x + ln.width / 2;
    const y2 = ln.y;
    const midY = Math.round((y1 + y2) / 2);
    edges.push({
      fromId: parent.node.id,
      toId: ln.node.id,
      pathD: `M ${x1} ${y1} C ${x1} ${midY}, ${x2} ${midY}, ${x2} ${y2}`,
    });
  }

  const maxX = Math.max(...layoutNodes.map((n) => n.x + n.width), 560);
  const maxY = Math.max(...layoutNodes.map((n) => n.y + n.height), 180);

  return {
    nodes: layoutNodes,
    edges,
    width: maxX + pad,
    height: maxY + pad,
  };
}

export interface ExplainFlameBarItem {
  id: string;
  label: string;
  objectName: string;
  costPct: number;
  timePct: number;
  valueLabel: string;
  severity: 'normal' | 'warn' | 'critical';
  badges: string[];
}

export function computeExplainFlameBars(
  nodes: ExplainNodeLike[],
  totalCost: number,
  totalTimeMs?: number | null,
  bottleneckNodeId?: string | null,
): ExplainFlameBarItem[] {
  const safeCost = totalCost > 0 ? totalCost : Math.max(1, nodes.reduce((acc, n) => acc + Math.max(0, n.selfCost || n.totalCost), 0));
  const safeTime =
    totalTimeMs && totalTimeMs > 0
      ? totalTimeMs
      : nodes.reduce((acc, n) => acc + (n.actualTimeMs && n.actualTimeMs > 0 ? n.actualTimeMs : 0), 0);

  return nodes
    .map((n) => {
      const diag = classifyExplainNodeDiagnostics(n);
      const severity = n.id === bottleneckNodeId ? 'critical' : diag.severity;
      const costPct = Number.isFinite(n.costPct) && n.costPct > 0
        ? Math.min(100, Math.round(n.costPct * 10) / 10)
        : Math.min(100, Math.round(((Math.max(0, n.selfCost || n.totalCost) / safeCost) * 100) * 10) / 10);
      const timePct =
        safeTime > 0 && n.actualTimeMs !== null && n.actualTimeMs !== undefined && n.actualTimeMs >= 0
          ? Math.min(100, Math.round(((n.actualTimeMs / safeTime) * 100) * 10) / 10)
          : costPct;
      const valueLabel =
        n.actualTimeMs !== null && n.actualTimeMs !== undefined
          ? `${n.actualTimeMs.toFixed(2)} ms (${costPct}%)`
          : `Cost ${n.totalCost.toFixed(1)} (${costPct}%)`;
      return {
        id: n.id,
        label: n.operation,
        objectName: n.objectName || '',
        costPct,
        timePct,
        valueLabel,
        severity,
        badges: diag.badges,
      };
    })
    .sort((a, b) => b.costPct - a.costPct);
}

// ==================== 5. Terminal ASCII / psql / Markdown / CSV / JSON -> Virtual Grid ====================

export type VirtualGridFormat =
  | 'mysql-ascii'
  | 'psql'
  | 'markdown'
  | 'json'
  | 'tsv'
  | 'csv'
  | 'empty';

export interface VirtualGridParseResult {
  format: VirtualGridFormat;
  columns: string[];
  rows: Record<string, unknown>[];
  warnings: string[];
}

function deduplicateColumns(rawCols: string[]): string[] {
  const counts = new Map<string, number>();
  return rawCols.map((c, idx) => {
    const base = c.trim() || `col_${idx + 1}`;
    const seen = counts.get(base) ?? 0;
    counts.set(base, seen + 1);
    return seen === 0 ? base : `${base}_${seen + 1}`;
  });
}

function coerceParsedCell(raw: string): unknown {
  const trimmed = raw.trim();
  if (trimmed === 'NULL' || trimmed === '\\N' || trimmed === '<NULL>') return null;
  return trimmed;
}

function parseDelimitedLine(line: string, delimiter: string): string[] {
  const fields: string[] = [];
  let cur = '';
  let inQuotes = false;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (inQuotes) {
      if (ch === '"') {
        if (line[i + 1] === '"') {
          cur += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        cur += ch;
      }
    } else if (ch === '"' && cur === '') {
      inQuotes = true;
    } else if (ch === delimiter) {
      fields.push(cur);
      cur = '';
    } else {
      cur += ch;
    }
  }
  fields.push(cur);
  return fields;
}

function splitPipeRow(line: string): string[] {
  const trimmed = line.trim();
  let inner = trimmed;
  if (inner.startsWith('|') || inner.startsWith('│')) inner = inner.slice(1);
  if (inner.endsWith('|') || inner.endsWith('│')) inner = inner.slice(0, -1);
  // Split on unescaped `|` or box-drawing `│`
  const cells: string[] = [];
  let cur = '';
  for (let i = 0; i < inner.length; i += 1) {
    const ch = inner[i];
    if (ch === '\\' && inner[i + 1] === '|') {
      cur += '|';
      i += 1;
      continue;
    }
    if (ch === '|' || ch === '│') {
      cells.push(cur.trim());
      cur = '';
      continue;
    }
    cur += ch;
  }
  cells.push(cur.trim());
  return cells;
}

function buildRowsFromCells(columns: string[], rowCells: string[][]): Record<string, unknown>[] {
  return rowCells.map((cells) => {
    const obj: Record<string, unknown> = {};
    for (let i = 0; i < columns.length; i += 1) {
      obj[columns[i]] = i < cells.length ? coerceParsedCell(cells[i]) : null;
    }
    return obj;
  });
}

/**
 * Parses terminal `mysql>` ASCII box tables, `psql` tables, Markdown pipe tables,
 * CSV/TSV text, or JSON object arrays into an interactive virtual result grid payload.
 */
export function parseTextTableToVirtualGrid(rawInput: string): VirtualGridParseResult {
  const text = (rawInput ?? '').trim();
  if (!text) {
    return { format: 'empty', columns: [], rows: [], warnings: [] };
  }

  // 1. JSON array / single object / NDJSON
  if (text.startsWith('[') || text.startsWith('{')) {
    try {
      const parsed: unknown = JSON.parse(text);
      const arr = Array.isArray(parsed)
        ? parsed
        : parsed && typeof parsed === 'object'
          ? [parsed]
          : null;
      if (arr && arr.length > 0 && arr.every((x) => x && typeof x === 'object' && !Array.isArray(x))) {
        const colOrder: string[] = [];
        const colSet = new Set<string>();
        for (const item of arr as Array<Record<string, unknown>>) {
          for (const k of Object.keys(item)) {
            if (!colSet.has(k)) {
              colSet.add(k);
              colOrder.push(k);
            }
          }
        }
        const rows = (arr as Array<Record<string, unknown>>).map((item) => {
          const out: Record<string, unknown> = {};
          for (const col of colOrder) {
            const v = item[col];
            out[col] = v === undefined ? null : v;
          }
          return out;
        });
        return { format: 'json', columns: colOrder, rows, warnings: [] };
      }
    } catch {
      // Try NDJSON (one JSON object per line)
      const lines = text.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
      if (lines.length >= 2 && lines.every((l) => l.startsWith('{') && l.endsWith('}'))) {
        try {
          const objs = lines.map((l) => JSON.parse(l) as Record<string, unknown>);
          const colOrder: string[] = [];
          const colSet = new Set<string>();
          for (const item of objs) {
            for (const k of Object.keys(item)) {
              if (!colSet.has(k)) {
                colSet.add(k);
                colOrder.push(k);
              }
            }
          }
          const rows = objs.map((item) => {
            const out: Record<string, unknown> = {};
            for (const col of colOrder) out[col] = item[col] === undefined ? null : item[col];
            return out;
          });
          return { format: 'json', columns: colOrder, rows, warnings: [] };
        } catch {
          // Fall through to text parsers
        }
      }
    }
  }

  const rawLines = text.split(/\r?\n/).filter((l) => l.trim().length > 0);
  // Strip common CLI footers like "3 rows in set (0.01 sec)" or "(3 rows)"
  const lines = rawLines.filter(
    (l) =>
      !/^\d+\s+rows?\s+in\s+set\b/i.test(l.trim()) &&
      !/^\(\d+\s+rows?\)$/i.test(l.trim()) &&
      !/^Empty set\b/i.test(l.trim()),
  );

  // 2. MySQL ASCII box table (`+---+---+` & `| ... |`) or Unicode box table (`┌─┬─┐` & `│ ... │`)
  const isMysqlBorder = (l: string) =>
    /^\+(?:[-=]+\+)+$/.test(l.trim()) || /^[┌├└](?:[─━]+[┬┼┴])+[─━]+[┐┤┘]$/.test(l.trim());
  const isPipeRow = (l: string) => {
    const t = l.trim();
    return (t.startsWith('|') && t.endsWith('|')) || (t.startsWith('│') && t.endsWith('│'));
  };

  if (lines.some(isMysqlBorder) && lines.some(isPipeRow)) {
    const dataPipeLines = lines.filter((l) => !isMysqlBorder(l) && isPipeRow(l));
    if (dataPipeLines.length >= 1) {
      const header = deduplicateColumns(splitPipeRow(dataPipeLines[0]));
      const bodyCells = dataPipeLines.slice(1).map(splitPipeRow);
      return {
        format: 'mysql-ascii',
        columns: header,
        rows: buildRowsFromCells(header, bodyCells),
        warnings: [],
      };
    }
  }

  // 3. Markdown pipe table (`| a | b |` + `| --- | ---: |`)
  const isMdSeparator = (l: string) =>
    /^\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?$/.test(l.trim());
  if (lines.length >= 2 && isMdSeparator(lines[1]) && lines[0].includes('|')) {
    const header = deduplicateColumns(splitPipeRow(lines[0]));
    const bodyCells = lines
      .slice(2)
      .filter((l) => l.includes('|'))
      .map(splitPipeRow);
    return {
      format: 'markdown',
      columns: header,
      rows: buildRowsFromCells(header, bodyCells),
      warnings: [],
    };
  }

  // 4. psql table (` col1 | col2` + `------+------`)
  const isPsqlSeparator = (l: string) => /^-+(?:\+-+)+$/.test(l.trim());
  if (lines.length >= 2 && isPsqlSeparator(lines[1]) && lines[0].includes('|')) {
    const header = deduplicateColumns(splitPipeRow(lines[0]));
    const bodyCells = lines
      .slice(2)
      .filter((l) => l.includes('|') && !isPsqlSeparator(l))
      .map(splitPipeRow);
    return {
      format: 'psql',
      columns: header,
      rows: buildRowsFromCells(header, bodyCells),
      warnings: [],
    };
  }

  // 5. TSV or CSV
  const firstLine = lines[0] ?? '';
  const tabCount = (firstLine.match(/\t/g) ?? []).length;
  const commaCount = (firstLine.match(/,/g) ?? []).length;
  const semiCount = (firstLine.match(/;/g) ?? []).length;
  let delimiter = ',';
  let format: VirtualGridFormat = 'csv';
  if (tabCount > 0 && tabCount >= commaCount && tabCount >= semiCount) {
    delimiter = '\t';
    format = 'tsv';
  } else if (semiCount > commaCount && commaCount === 0) {
    delimiter = ';';
    format = 'csv';
  }

  const parsedLines = lines.map((l) => parseDelimitedLine(l, delimiter));
  const header = deduplicateColumns(parsedLines[0] ?? []);
  const body = parsedLines.slice(1);
  return {
    format,
    columns: header,
    rows: buildRowsFromCells(header, body),
    warnings: body.length === 0 ? ['仅解析到表头行，未包含数据行'] : [],
  };
}

// ==================== 6. Clipboard History & Selection vs Clipboard Line Diff ====================

export interface ClipboardHistoryEntry {
  id: string;
  text: string;
  createdAt: number;
  source?: string;
}

export const CLIPBOARD_HISTORY_STORAGE_KEY = 'pacer.clipboardHistory.v1';
const MAX_CLIPBOARD_HISTORY = 20;

export function loadClipboardHistory(
  storage?: WorkbenchStorageLike | null,
): ClipboardHistoryEntry[] {
  const store = resolveStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(CLIPBOARD_HISTORY_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed
      .filter(
        (x): x is ClipboardHistoryEntry =>
          Boolean(x && typeof x === 'object' && typeof x.text === 'string' && x.text.length > 0),
      )
      .slice(0, MAX_CLIPBOARD_HISTORY);
  } catch {
    return [];
  }
}

export function pushClipboardHistoryEntry(
  text: string,
  source = 'editor',
  storage?: WorkbenchStorageLike | null,
): ClipboardHistoryEntry[] {
  const clean = text ?? '';
  if (!clean.trim()) return loadClipboardHistory(storage);
  const existing = loadClipboardHistory(storage).filter((e) => e.text !== clean);
  const next: ClipboardHistoryEntry[] = [
    {
      id: `cb_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
      text: clean,
      createdAt: Date.now(),
      source,
    },
    ...existing,
  ].slice(0, MAX_CLIPBOARD_HISTORY);

  const store = resolveStorage(storage);
  if (store) {
    try {
      store.setItem(CLIPBOARD_HISTORY_STORAGE_KEY, JSON.stringify(next));
    } catch {
      // Ignore quota errors
    }
  }
  return next;
}

export function clearClipboardHistory(storage?: WorkbenchStorageLike | null): void {
  const store = resolveStorage(storage);
  if (!store) return;
  try {
    if (store.removeItem) store.removeItem(CLIPBOARD_HISTORY_STORAGE_KEY);
    else store.setItem(CLIPBOARD_HISTORY_STORAGE_KEY, '[]');
  } catch {
    // Ignore
  }
}

export interface ClipboardLineDiffRow {
  kind: 'same' | 'removed' | 'added' | 'changed';
  leftLineNo: number | null;
  rightLineNo: number | null;
  leftText: string;
  rightText: string;
}

export interface ClipboardLineDiffResult {
  rows: ClipboardLineDiffRow[];
  sameCount: number;
  addedCount: number;
  removedCount: number;
  changedCount: number;
}

/**
 * Computes an LCS-aligned side-by-side line diff between editor selection and clipboard text.
 */
export function computeLineDiffForClipboard(
  leftText: string,
  rightText: string,
): ClipboardLineDiffResult {
  const a = leftText === '' ? [] : leftText.replace(/\r\n/g, '\n').split('\n');
  const b = rightText === '' ? [] : rightText.replace(/\r\n/g, '\n').split('\n');
  const m = a.length;
  const n = b.length;

  // Guard LCS DP size for very large inputs by falling back to linear index comparison
  if (m * n > 400_000) {
    const maxLen = Math.max(m, n);
    const rows: ClipboardLineDiffRow[] = [];
    let sameCount = 0;
    let addedCount = 0;
    let removedCount = 0;
    let changedCount = 0;
    for (let i = 0; i < maxLen; i += 1) {
      const hasL = i < m;
      const hasR = i < n;
      if (hasL && hasR && a[i] === b[i]) {
        sameCount += 1;
        rows.push({ kind: 'same', leftLineNo: i + 1, rightLineNo: i + 1, leftText: a[i], rightText: b[i] });
      } else if (hasL && hasR) {
        changedCount += 1;
        rows.push({ kind: 'changed', leftLineNo: i + 1, rightLineNo: i + 1, leftText: a[i], rightText: b[i] });
      } else if (hasL) {
        removedCount += 1;
        rows.push({ kind: 'removed', leftLineNo: i + 1, rightLineNo: null, leftText: a[i], rightText: '' });
      } else {
        addedCount += 1;
        rows.push({ kind: 'added', leftLineNo: null, rightLineNo: i + 1, leftText: '', rightText: b[i] });
      }
    }
    return { rows, sameCount, addedCount, removedCount, changedCount };
  }

  const dp: Uint32Array[] = Array.from({ length: m + 1 }, () => new Uint32Array(n + 1));
  for (let i = m - 1; i >= 0; i -= 1) {
    for (let j = n - 1; j >= 0; j -= 1) {
      if (a[i] === b[j]) {
        dp[i][j] = dp[i + 1][j + 1] + 1;
      } else {
        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
      }
    }
  }

  type Op = { kind: 'same' | 'removed' | 'added'; leftLineNo: number | null; rightLineNo: number | null; text: string };
  const ops: Op[] = [];
  let i = 0;
  let j = 0;
  while (i < m && j < n) {
    if (a[i] === b[j]) {
      ops.push({ kind: 'same', leftLineNo: i + 1, rightLineNo: j + 1, text: a[i] });
      i += 1;
      j += 1;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      ops.push({ kind: 'removed', leftLineNo: i + 1, rightLineNo: null, text: a[i] });
      i += 1;
    } else {
      ops.push({ kind: 'added', leftLineNo: null, rightLineNo: j + 1, text: b[j] });
      j += 1;
    }
  }
  while (i < m) {
    ops.push({ kind: 'removed', leftLineNo: i + 1, rightLineNo: null, text: a[i] });
    i += 1;
  }
  while (j < n) {
    ops.push({ kind: 'added', leftLineNo: null, rightLineNo: j + 1, text: b[j] });
    j += 1;
  }

  // Pair adjacent removed + added chunks into side-by-side 'changed' rows
  const rows: ClipboardLineDiffRow[] = [];
  let sameCount = 0;
  let addedCount = 0;
  let removedCount = 0;
  let changedCount = 0;

  let k = 0;
  while (k < ops.length) {
    const op = ops[k];
    if (op.kind === 'same') {
      sameCount += 1;
      rows.push({
        kind: 'same',
        leftLineNo: op.leftLineNo,
        rightLineNo: op.rightLineNo,
        leftText: op.text,
        rightText: op.text,
      });
      k += 1;
      continue;
    }
    const dels: Op[] = [];
    const adds: Op[] = [];
    while (k < ops.length && ops[k].kind !== 'same') {
      if (ops[k].kind === 'removed') dels.push(ops[k]);
      else adds.push(ops[k]);
      k += 1;
    }
    const pairLen = Math.max(dels.length, adds.length);
    for (let p = 0; p < pairLen; p += 1) {
      const d = dels[p];
      const ad = adds[p];
      if (d && ad) {
        changedCount += 1;
        rows.push({
          kind: 'changed',
          leftLineNo: d.leftLineNo,
          rightLineNo: ad.rightLineNo,
          leftText: d.text,
          rightText: ad.text,
        });
      } else if (d) {
        removedCount += 1;
        rows.push({
          kind: 'removed',
          leftLineNo: d.leftLineNo,
          rightLineNo: null,
          leftText: d.text,
          rightText: '',
        });
      } else if (ad) {
        addedCount += 1;
        rows.push({
          kind: 'added',
          leftLineNo: null,
          rightLineNo: ad.rightLineNo,
          leftText: '',
          rightText: ad.text,
        });
      }
    }
  }

  return { rows, sameCount, addedCount, removedCount, changedCount };
}

// ==================== 7. Result Comparison with Ignored Columns & Numeric Tolerance ====================

export type EnhancedCompareMode = 'key' | 'index';
export type EnhancedCompareRowStatus = 'same' | 'modified' | 'left_only' | 'right_only';

export interface EnhancedCompareRowDiff {
  rowKey: string;
  leftIndex: number | null;
  rightIndex: number | null;
  status: EnhancedCompareRowStatus;
  leftRow: Record<string, unknown> | null;
  rightRow: Record<string, unknown> | null;
  diffColumns: string[];
}

export interface EnhancedCompareSummary {
  mode: EnhancedCompareMode;
  keyColumns: string[];
  columns: string[];
  ignoredColumns: string[];
  numericTolerance: number;
  leftOnlyColumns: string[];
  rightOnlyColumns: string[];
  sameCount: number;
  modifiedCount: number;
  leftOnlyCount: number;
  rightOnlyCount: number;
  diffCellCount: number;
  rows: EnhancedCompareRowDiff[];
}

function parseFiniteNum(v: unknown): number | null {
  if (typeof v === 'number') return Number.isFinite(v) ? v : null;
  if (typeof v === 'string') {
    const t = v.trim();
    if (!t || !/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(t)) return null;
    const n = Number(t);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

function compareCellsWithTolerance(
  a: unknown,
  b: unknown,
  loose: boolean,
  numericTolerance: number,
): boolean {
  const aNull = a === null || a === undefined;
  const bNull = b === null || b === undefined;
  if (aNull && bNull) return true;
  if (aNull !== bNull) return false;
  if (Object.is(a, b)) return true;

  if (numericTolerance > 0) {
    const na = parseFiniteNum(a);
    const nb = parseFiniteNum(b);
    if (na !== null && nb !== null) {
      return Math.abs(na - nb) <= numericTolerance + 1e-12;
    }
  }

  const aStr = typeof a === 'object' ? JSON.stringify(a) : String(a);
  const bStr = typeof b === 'object' ? JSON.stringify(b) : String(b);
  if (loose) return aStr === bStr;
  return typeof a === typeof b && aStr === bStr;
}

function buildCompositeKey(row: Record<string, unknown>, keyCols: string[]): string {
  return keyCols
    .map((col) => {
      const v = row[col];
      if (v === null || v === undefined) return '<NULL>';
      return typeof v === 'object' ? JSON.stringify(v) : String(v);
    })
    .join(' | ');
}

export function compareResultSetsWithTolerance(
  left: { columns: string[]; rows: Array<Record<string, unknown>> },
  right: { columns: string[]; rows: Array<Record<string, unknown>> },
  opts: {
    mode: EnhancedCompareMode;
    keyColumns?: string[];
    looseCompare?: boolean;
    ignoredColumns?: string[];
    numericTolerance?: number;
  },
): EnhancedCompareSummary {
  const leftColSet = new Set(left.columns);
  const rightColSet = new Set(right.columns);
  const columns = [...left.columns];
  for (const c of right.columns) {
    if (!leftColSet.has(c)) columns.push(c);
  }
  const leftOnlyColumns = left.columns.filter((c) => !rightColSet.has(c));
  const rightOnlyColumns = right.columns.filter((c) => !leftColSet.has(c));

  const ignoredSet = new Set(opts.ignoredColumns ?? []);
  const activeCompareCols = columns.filter((c) => !ignoredSet.has(c));
  const tol = Math.max(0, Number.isFinite(opts.numericTolerance ?? 0) ? (opts.numericTolerance ?? 0) : 0);
  const loose = Boolean(opts.looseCompare);
  const validKeys = (opts.keyColumns ?? []).filter((c) => leftColSet.has(c) && rightColSet.has(c));
  const effectiveMode: EnhancedCompareMode =
    opts.mode === 'key' && validKeys.length > 0 ? 'key' : 'index';

  const diffs: EnhancedCompareRowDiff[] = [];
  let sameCount = 0;
  let modifiedCount = 0;
  let leftOnlyCount = 0;
  let rightOnlyCount = 0;
  let diffCellCount = 0;

  const evalPair = (
    rowKey: string,
    leftIndex: number,
    rightIndex: number,
    lRow: Record<string, unknown>,
    rRow: Record<string, unknown>,
  ) => {
    const diffCols: string[] = [];
    for (const col of activeCompareCols) {
      if (!compareCellsWithTolerance(lRow[col], rRow[col], loose, tol)) {
        diffCols.push(col);
      }
    }
    if (diffCols.length === 0) {
      sameCount += 1;
      diffs.push({
        rowKey,
        leftIndex,
        rightIndex,
        status: 'same',
        leftRow: lRow,
        rightRow: rRow,
        diffColumns: [],
      });
    } else {
      modifiedCount += 1;
      diffCellCount += diffCols.length;
      diffs.push({
        rowKey,
        leftIndex,
        rightIndex,
        status: 'modified',
        leftRow: lRow,
        rightRow: rRow,
        diffColumns: diffCols,
      });
    }
  };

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
          diffColumns: left.columns.filter((c) => !ignoredSet.has(c)),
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
          diffColumns: right.columns.filter((c) => !ignoredSet.has(c)),
        });
      } else if (lRow && rRow) {
        evalPair(`#${i + 1}`, i, i, lRow, rRow);
      }
    }
  } else {
    const rightBuckets = new Map<string, Array<{ idx: number; row: Record<string, unknown> }>>();
    for (let i = 0; i < right.rows.length; i += 1) {
      const k = buildCompositeKey(right.rows[i], validKeys);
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
      const baseKey = buildCompositeKey(lRow, validKeys);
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
          diffColumns: left.columns.filter((c) => !ignoredSet.has(c)),
        });
      } else {
        evalPair(displayKey, i, rMatch.idx, lRow, rMatch.row);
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
          diffColumns: right.columns.filter((c) => !ignoredSet.has(c)),
        });
      }
    }
  }

  return {
    mode: effectiveMode,
    keyColumns: effectiveMode === 'key' ? validKeys : [],
    columns,
    ignoredColumns: Array.from(ignoredSet),
    numericTolerance: tol,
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

// ==================== 8. Lossless Incremental Modify Table (Ctrl+F6) ALTER TABLE Diff ====================

export interface EnhancedAlterColumnSpec {
  originalName?: string;
  name: string;
  dataType: string;
  length?: string;
  nullable: boolean;
  primaryKey?: boolean;
  autoIncrement?: boolean;
  unsigned?: boolean;
  defaultValue: string;
  comment: string;
  generatedExpr?: string;
  generatedKind?: '' | 'VIRTUAL' | 'STORED';
  isNew?: boolean;
  deleted?: boolean;
}

export interface EnhancedAlterIndexSpec {
  originalName?: string;
  name: string;
  indexKind: 'NORMAL' | 'UNIQUE' | 'FULLTEXT';
  columns: string;
  method?: '' | 'BTREE' | 'HASH';
  comment?: string;
  isNew?: boolean;
  deleted?: boolean;
}

export interface EnhancedAlterFkSpec {
  originalName?: string;
  name: string;
  columns: string;
  refTable: string;
  refColumns: string;
  onDelete: 'RESTRICT' | 'CASCADE' | 'SET NULL' | 'NO ACTION';
  onUpdate: 'RESTRICT' | 'CASCADE' | 'SET NULL' | 'NO ACTION';
  isNew?: boolean;
  deleted?: boolean;
}

export interface EnhancedAlterCheckSpec {
  originalName?: string;
  name: string;
  expression: string;
  enforced?: boolean;
  isNew?: boolean;
  deleted?: boolean;
}

export interface EnhancedAlterTriggerSpec {
  originalName?: string;
  name: string;
  timing: 'BEFORE' | 'AFTER';
  event: 'INSERT' | 'UPDATE' | 'DELETE';
  body: string;
  isNew?: boolean;
  deleted?: boolean;
}

export interface EnhancedAlterPartitionSpec {
  enabled: boolean;
  method: 'RANGE' | 'HASH' | 'LIST';
  expression: string;
  hashCount?: number;
  definitions: Array<{ name: string; valuesExpr: string }>;
}

export interface EnhancedAlterTableOptions {
  engine?: string;
  charset?: string;
  collation?: string;
  autoIncrementStart?: string;
  comment?: string;
}

export interface EnhancedAlterTableSpec {
  dbName?: string;
  tableName: string;
  originalColumns: Array<{
    name: string;
    dataType: string;
    nullable: boolean;
    defaultValue?: string | null;
    comment?: string | null;
    generatedExpr?: string | null;
    generatedKind?: '' | 'VIRTUAL' | 'STORED';
  }>;
  draftColumns: EnhancedAlterColumnSpec[];
  originalIndexes: Array<{ name: string; unique: boolean; columns: string[]; indexType?: string | null }>;
  draftIndexes: EnhancedAlterIndexSpec[];
  originalForeignKeys: Array<{
    name: string;
    columnName: string;
    referencedTable: string;
    referencedColumn: string;
    onDelete?: string | null;
    onUpdate?: string | null;
  }>;
  draftForeignKeys: EnhancedAlterFkSpec[];
  draftChecks: EnhancedAlterCheckSpec[];
  draftTriggers: EnhancedAlterTriggerSpec[];
  partition?: EnhancedAlterPartitionSpec;
  originalOptions?: EnhancedAlterTableOptions;
  draftOptions?: EnhancedAlterTableOptions;
}

export interface EnhancedAlterDdlResult {
  statements: string[];
  warnings: string[];
  summary: {
    columnChanges: number;
    reorderedColumns: number;
    indexChanges: number;
    fkChanges: number;
    checkChanges: number;
    triggerChanges: number;
    optionChanges: number;
  };
}

function normDef(v?: string | null): string {
  return (v ?? '').trim().replace(/^'+|'+$/g, '').toLowerCase();
}

function buildColumnDefSql(col: EnhancedAlterColumnSpec, engineKey: string): string {
  const fam = detectDialect(engineKey);
  let typeExpr = col.dataType.trim() || 'VARCHAR(128)';
  if (col.length?.trim() && !typeExpr.includes('(')) {
    typeExpr = `${typeExpr}(${col.length.trim()})`;
  }
  if (
    fam === 'mysql' &&
    col.unsigned &&
    /INT|DECIMAL|FLOAT|DOUBLE/i.test(typeExpr) &&
    !/UNSIGNED/i.test(typeExpr)
  ) {
    typeExpr = `${typeExpr} UNSIGNED`;
  }

  const parts = [qId(col.name.trim(), engineKey), typeExpr];
  const genExpr = (col.generatedExpr ?? '').trim();
  const genKind = col.generatedKind || (genExpr ? 'VIRTUAL' : '');

  if (genExpr) {
    if (fam === 'postgres') {
      parts.push(`GENERATED ALWAYS AS (${genExpr}) STORED`);
    } else if (fam === 'mssql') {
      const persisted = genKind === 'STORED' ? ' PERSISTED' : '';
      return `${qId(col.name.trim(), engineKey)} AS (${genExpr})${persisted}`;
    } else if (fam === 'oracle') {
      parts.push(`GENERATED ALWAYS AS (${genExpr}) VIRTUAL`);
    } else {
      parts.push(`GENERATED ALWAYS AS (${genExpr}) ${genKind || 'VIRTUAL'}`);
    }
  } else {
    parts.push(col.nullable ? 'NULL' : 'NOT NULL');
    if (col.defaultValue.trim()) {
      parts.push(`DEFAULT ${fmtDefaultVal(col.defaultValue)}`);
    }
  }

  if (fam === 'mysql' && col.comment.trim()) {
    parts.push(`COMMENT ${qStr(col.comment.trim())}`);
  }
  return parts.join(' ');
}

/**
 * Generates minimal lossless incremental ALTER TABLE DDL including:
 * - MySQL/MariaDB/TiDB column position movement (`FIRST` / `AFTER prev_col`)
 * - Virtual/Stored generated columns (`GENERATED ALWAYS AS (...) VIRTUAL|STORED`)
 * - CHECK constraints
 * - Foreign key ON DELETE / ON UPDATE cascade diffs (including editing existing FKs!)
 * - Table Engine / Charset / Collation / Comment diffs
 */
export function buildEnhancedAlterTableDdl(
  spec: EnhancedAlterTableSpec,
  engineKey: string,
): EnhancedAlterDdlResult {
  const fam = detectDialect(engineKey);
  const qualTbl = qualifyObj(spec.dbName, spec.tableName, engineKey);
  const statements: string[] = [];
  const warnings: string[] = [];
  const summary = {
    columnChanges: 0,
    reorderedColumns: 0,
    indexChanges: 0,
    fkChanges: 0,
    checkChanges: 0,
    triggerChanges: 0,
    optionChanges: 0,
  };

  const origColMap = new Map(spec.originalColumns.map((c) => [c.name, c]));
  const activeDraftCols = spec.draftColumns.filter((c) => !c.deleted && c.name.trim());
  const survivingOrigNames = spec.originalColumns
    .filter((oc) =>
      activeDraftCols.some((dc) => !dc.isNew && (dc.originalName ?? dc.name.trim()) === oc.name),
    )
    .map((oc) => oc.name);

  // Track which existing columns actually moved relative to surviving original order
  const activeExistingOrigNames = activeDraftCols
    .filter((dc) => !dc.isNew && origColMap.has(dc.originalName ?? dc.name.trim()))
    .map((dc) => dc.originalName ?? dc.name.trim());

  const movedOrigCols = new Set<string>();
  if (survivingOrigNames.length === activeExistingOrigNames.length) {
    // Minimal set of moved columns using longest increasing subsequence on original indices
    const origIdxMap = new Map(survivingOrigNames.map((n, i) => [n, i]));
    const seq = activeExistingOrigNames.map((n) => origIdxMap.get(n) ?? -1);
    const lisLen = new Array<number>(seq.length).fill(1);
    const lisPrev = new Array<number>(seq.length).fill(-1);
    let bestEnd = 0;
    for (let i = 0; i < seq.length; i += 1) {
      for (let j = 0; j < i; j += 1) {
        if (seq[j] < seq[i] && lisLen[j] + 1 > lisLen[i]) {
          lisLen[i] = lisLen[j] + 1;
          lisPrev[i] = j;
        }
      }
      if (lisLen[i] > lisLen[bestEnd]) bestEnd = i;
    }
    const stationary = new Set<number>();
    let cur = seq.length > 0 ? bestEnd : -1;
    while (cur >= 0) {
      stationary.add(cur);
      cur = lisPrev[cur];
    }
    for (let i = 0; i < activeExistingOrigNames.length; i += 1) {
      if (!stationary.has(i)) {
        movedOrigCols.add(activeExistingOrigNames[i]);
      }
    }
  }

  // 1a. Dropped columns first
  for (const col of spec.draftColumns) {
    if (col.isNew || !col.deleted) continue;
    const orig = origColMap.get(col.originalName ?? col.name.trim());
    if (!orig) continue;
    warnings.push(`将永久删除字段 ${orig.name} 及其数据，请执行前确认备份。`);
    statements.push(`ALTER TABLE ${qualTbl} DROP COLUMN ${qId(orig.name, engineKey)};`);
    summary.columnChanges += 1;
  }

  // 1b. Added, modified, and reordered columns in target top-to-bottom order
  for (let activeIdx = 0; activeIdx < activeDraftCols.length; activeIdx += 1) {
    const col = activeDraftCols[activeIdx];
    const cleanName = col.name.trim();
    const prevColName = activeIdx > 0 ? activeDraftCols[activeIdx - 1].name.trim() : null;
    const mysqlPosClause =
      fam === 'mysql'
        ? prevColName
          ? ` AFTER ${qId(prevColName, engineKey)}`
          : ' FIRST'
        : '';

    if (col.isNew) {
      const addPos = fam === 'mysql' && activeIdx < activeDraftCols.length - 1 ? mysqlPosClause : fam === 'mysql' && prevColName ? ` AFTER ${qId(prevColName, engineKey)}` : '';
      statements.push(
        `ALTER TABLE ${qualTbl} ADD COLUMN ${buildColumnDefSql(col, engineKey)}${addPos};`,
      );
      if ((fam === 'postgres' || fam === 'oracle') && col.comment.trim()) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${qId(cleanName, engineKey)} IS ${qStr(col.comment.trim())};`,
        );
      }
      summary.columnChanges += 1;
      continue;
    }

    const origKey = col.originalName ?? cleanName;
    const orig = origColMap.get(origKey);
    if (!orig) continue;

    const renamed = Boolean(cleanName && cleanName !== orig.name);
    const fullType =
      col.length?.trim() && !col.dataType.includes('(')
        ? `${col.dataType.trim()}(${col.length.trim()})`
        : col.dataType.trim();
    const typeChanged = fullType.toLowerCase() !== orig.dataType.trim().toLowerCase();
    const nullChanged = col.nullable !== orig.nullable;
    const defChanged = normDef(col.defaultValue) !== normDef(orig.defaultValue);
    const commentChanged = col.comment.trim() !== (orig.comment ?? '').trim();
    const genChanged =
      (col.generatedExpr ?? '').trim() !== (orig.generatedExpr ?? '').trim() ||
      ((col.generatedExpr ?? '').trim().length > 0 &&
        (col.generatedKind || 'VIRTUAL') !== (orig.generatedKind || 'VIRTUAL'));
    const positionChanged = movedOrigCols.has(orig.name);

    if (positionChanged) {
      summary.reorderedColumns += 1;
      if (fam !== 'mysql') {
        warnings.push(
          `当前方言 (${engineKey}) 不支持原地调整列 ${cleanName} 的物理顺序（仅 MySQL/MariaDB/TiDB 支持 AFTER / FIRST）。`,
        );
      }
    }

    if (!renamed && !typeChanged && !nullChanged && !defChanged && !commentChanged && !genChanged && !positionChanged) {
      continue;
    }

    summary.columnChanges += 1;

    if (fam === 'mysql') {
      const frag = buildColumnDefSql({ ...col, name: cleanName || orig.name }, engineKey);
      const posSuffix = positionChanged ? mysqlPosClause : '';
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} CHANGE COLUMN ${qId(orig.name, engineKey)} ${frag}${posSuffix};`);
      } else {
        statements.push(`ALTER TABLE ${qualTbl} MODIFY COLUMN ${frag}${posSuffix};`);
      }
    } else if (fam === 'postgres') {
      let curName = orig.name;
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${qId(orig.name, engineKey)} TO ${qId(cleanName, engineKey)};`);
        curName = cleanName;
      }
      if (genChanged) {
        warnings.push(`PostgreSQL 修改生成列表达式 (${curName}) 需要先删除再重建列，请确认数据安全。`);
        statements.push(
          `-- 重建生成列 ${curName}\nALTER TABLE ${qualTbl} DROP COLUMN ${qId(curName, engineKey)};\nALTER TABLE ${qualTbl} ADD COLUMN ${buildColumnDefSql({ ...col, name: curName }, engineKey)};`,
        );
      } else {
        if (typeChanged) {
          statements.push(`ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(curName, engineKey)} TYPE ${fullType};`);
        }
        if (nullChanged) {
          statements.push(
            `ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(curName, engineKey)} ${col.nullable ? 'DROP NOT NULL' : 'SET NOT NULL'};`,
          );
        }
        if (defChanged) {
          const def = col.defaultValue.trim();
          statements.push(
            def
              ? `ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(curName, engineKey)} SET DEFAULT ${fmtDefaultVal(def)};`
              : `ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(curName, engineKey)} DROP DEFAULT;`,
          );
        }
      }
      if (commentChanged) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${qId(curName, engineKey)} IS ${qStr(col.comment.trim())};`,
        );
      }
    } else if (fam === 'mssql') {
      let curName = orig.name;
      if (renamed) {
        statements.push(`EXEC sp_rename N'${spec.tableName}.${orig.name}', N'${cleanName}', N'COLUMN';`);
        curName = cleanName;
      }
      if (typeChanged || nullChanged) {
        statements.push(
          `ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(curName, engineKey)} ${fullType} ${col.nullable ? 'NULL' : 'NOT NULL'};`,
        );
      }
    } else if (fam === 'oracle') {
      let curName = orig.name;
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${qId(orig.name, engineKey)} TO ${qId(cleanName, engineKey)};`);
        curName = cleanName;
      }
      if (typeChanged || nullChanged || defChanged) {
        const defPart = col.defaultValue.trim() ? ` DEFAULT ${fmtDefaultVal(col.defaultValue)}` : '';
        statements.push(
          `ALTER TABLE ${qualTbl} MODIFY (${qId(curName, engineKey)} ${fullType}${defPart} ${col.nullable ? 'NULL' : 'NOT NULL'});`,
        );
      }
      if (commentChanged) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${qId(curName, engineKey)} IS ${qStr(col.comment.trim())};`,
        );
      }
    } else if (renamed && !typeChanged && !nullChanged && !defChanged) {
      statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${qId(orig.name, engineKey)} TO ${qId(cleanName, engineKey)};`);
    } else if (typeChanged || nullChanged || defChanged || genChanged) {
      warnings.push(`当前方言 (${engineKey}) 对修改列 ${orig.name} 存在限制，请核对生成语句。`);
      statements.push(`ALTER TABLE ${qualTbl} ALTER COLUMN ${qId(cleanName || orig.name, engineKey)} TYPE ${fullType};`);
    }
  }

  // 2. Indexes
  for (const idx of spec.draftIndexes) {
    const cleanName = idx.name.trim();
    const colsFormatted = idx.columns
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
      .map((part) => {
        const m = part.match(/^([A-Za-z0-9_$-]+)\s*(?:\(\s*(\d+)\s*\))?(?:\s+(ASC|DESC))?$/i);
        if (!m) return qId(part, engineKey);
        const prefix = m[2] && fam === 'mysql' ? `(${m[2]})` : '';
        const dir = m[3] ? ` ${m[3].toUpperCase()}` : '';
        return `${qId(m[1], engineKey)}${prefix}${dir}`;
      })
      .join(', ');
    if (idx.isNew) {
      if (idx.deleted || !cleanName || !colsFormatted) continue;
      summary.indexChanges += 1;
      const methodPart = idx.method ? ` USING ${idx.method}` : '';
      if (fam === 'mysql') {
        const kw =
          idx.indexKind === 'UNIQUE'
            ? 'ADD UNIQUE INDEX'
            : idx.indexKind === 'FULLTEXT'
              ? 'ADD FULLTEXT INDEX'
              : 'ADD INDEX';
        const cmtPart = idx.comment?.trim() ? ` COMMENT ${qStr(idx.comment.trim())}` : '';
        statements.push(`ALTER TABLE ${qualTbl} ${kw} ${qId(cleanName, engineKey)} (${colsFormatted})${methodPart}${cmtPart};`);
      } else {
        const kw = idx.indexKind === 'UNIQUE' ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
        const pgUsing = fam === 'postgres' && idx.method ? ` USING ${idx.method}` : '';
        statements.push(`${kw} ${qId(cleanName, engineKey)} ON ${qualTbl}${pgUsing} (${colsFormatted});`);
      }
    } else if (idx.deleted && (idx.originalName || cleanName)) {
      summary.indexChanges += 1;
      const dropName = idx.originalName ?? cleanName;
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl} DROP INDEX ${qId(dropName, engineKey)};`);
      } else if (fam === 'mssql') {
        statements.push(`DROP INDEX ${qId(dropName, engineKey)} ON ${qualTbl};`);
      } else {
        statements.push(`DROP INDEX ${qualifyObj(spec.dbName, dropName, engineKey)};`);
      }
    }
  }

  // 3. Foreign Keys (supports adding, deleting, AND editing ON DELETE / ON UPDATE cascades on existing FKs!)
  const origFkMap = new Map(spec.originalForeignKeys.map((fk) => [fk.name, fk]));
  const formatAddFk = (fk: EnhancedAlterFkSpec) => {
    const cname = fk.name.trim() || `fk_${spec.tableName}_${fk.columns.split(',')[0].trim()}`;
    const localCols = fk.columns.split(',').map((s) => s.trim()).filter(Boolean).map((c) => qId(c, engineKey)).join(', ');
    const refCols = fk.refColumns.split(',').map((s) => s.trim()).filter(Boolean).map((c) => qId(c, engineKey)).join(', ');
    const refQual = qualifyObj(spec.dbName, fk.refTable.trim(), engineKey);
    const onDel = fk.onDelete && fk.onDelete !== 'NO ACTION' ? ` ON DELETE ${fk.onDelete}` : '';
    const onUpd = fam !== 'oracle' && fk.onUpdate && fk.onUpdate !== 'NO ACTION' ? ` ON UPDATE ${fk.onUpdate}` : '';
    return `ALTER TABLE ${qualTbl} ADD CONSTRAINT ${qId(cname, engineKey)} FOREIGN KEY (${localCols}) REFERENCES ${refQual} (${refCols})${onDel}${onUpd};`;
  };
  const formatDropFk = (fkName: string) =>
    fam === 'mysql'
      ? `ALTER TABLE ${qualTbl} DROP FOREIGN KEY ${qId(fkName, engineKey)};`
      : `ALTER TABLE ${qualTbl} DROP CONSTRAINT ${qId(fkName, engineKey)};`;

  for (const fk of spec.draftForeignKeys) {
    const fkName = fk.name.trim();
    if (fk.isNew) {
      if (fk.deleted || !fk.columns.trim() || !fk.refTable.trim() || !fk.refColumns.trim()) continue;
      summary.fkChanges += 1;
      statements.push(formatAddFk(fk));
      continue;
    }
    const origKey = fk.originalName ?? fkName;
    if (fk.deleted && origKey) {
      summary.fkChanges += 1;
      statements.push(formatDropFk(origKey));
      continue;
    }
    const orig = origFkMap.get(origKey);
    if (!orig) continue;
    const origDel = (orig.onDelete ?? 'RESTRICT').toUpperCase();
    const origUpd = (orig.onUpdate ?? 'RESTRICT').toUpperCase();
    const fkModified =
      fkName !== orig.name ||
      fk.columns.trim() !== orig.columnName.trim() ||
      fk.refTable.trim() !== orig.referencedTable.trim() ||
      fk.refColumns.trim() !== orig.referencedColumn.trim() ||
      fk.onDelete.toUpperCase() !== origDel ||
      fk.onUpdate.toUpperCase() !== origUpd;
    if (fkModified) {
      summary.fkChanges += 1;
      statements.push(formatDropFk(orig.name));
      statements.push(formatAddFk(fk));
    }
  }

  // 4. CHECK Constraints
  for (const chk of spec.draftChecks) {
    const cname = chk.name.trim();
    if (chk.isNew) {
      if (chk.deleted || !chk.expression.trim()) continue;
      summary.checkChanges += 1;
      const enforced = fam === 'mysql' && chk.enforced === false ? ' NOT ENFORCED' : '';
      if (cname) {
        statements.push(
          `ALTER TABLE ${qualTbl} ADD CONSTRAINT ${qId(cname, engineKey)} CHECK (${chk.expression.trim()})${enforced};`,
        );
      } else {
        statements.push(`ALTER TABLE ${qualTbl} ADD CHECK (${chk.expression.trim()})${enforced};`);
      }
    } else if (chk.deleted && (chk.originalName || cname)) {
      summary.checkChanges += 1;
      const dropChk = chk.originalName ?? cname;
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl} DROP CHECK ${qId(dropChk, engineKey)};`);
      } else {
        statements.push(`ALTER TABLE ${qualTbl} DROP CONSTRAINT ${qId(dropChk, engineKey)};`);
      }
    }
  }

  // 5. Triggers
  for (const trig of spec.draftTriggers) {
    const tname = trig.name.trim();
    if (trig.isNew) {
      if (trig.deleted || !tname) continue;
      summary.triggerChanges += 1;
      const body = (trig.body || '').trim() || '-- 触发器逻辑';
      const qualTrig = qualifyObj(spec.dbName, tname, engineKey);
      if (fam === 'postgres') {
        const fnName = qualifyObj(spec.dbName, `fn_${tname}`, engineKey);
        const bodyWithRet = /\bRETURN\b/i.test(body) ? body : `${body}\n  RETURN NEW;`;
        statements.push(
          `CREATE OR REPLACE FUNCTION ${fnName}() RETURNS TRIGGER AS $$\nBEGIN\n  ${bodyWithRet}\nEND;\n$$ LANGUAGE plpgsql;\nCREATE TRIGGER ${qId(tname, engineKey)} ${trig.timing} ${trig.event} ON ${qualTbl} FOR EACH ROW EXECUTE FUNCTION ${fnName}();`,
        );
      } else if (fam === 'mssql') {
        const tm = trig.timing === 'BEFORE' ? 'INSTEAD OF' : 'AFTER';
        statements.push(
          `CREATE TRIGGER ${qualTrig} ON ${qualTbl}\n${tm} ${trig.event}\nAS\nBEGIN\n  SET NOCOUNT ON;\n  ${body}\nEND;`,
        );
      } else {
        const wrapped = /^BEGIN\b/i.test(body) ? body : `BEGIN\n  ${body}\nEND`;
        statements.push(`CREATE TRIGGER ${qualTrig}\n${trig.timing} ${trig.event} ON ${qualTbl}\nFOR EACH ROW\n${wrapped};`);
      }
    } else if (trig.deleted && (trig.originalName || tname)) {
      summary.triggerChanges += 1;
      const dropTrig = trig.originalName ?? tname;
      statements.push(
        fam === 'postgres'
          ? `DROP TRIGGER IF EXISTS ${qId(dropTrig, engineKey)} ON ${qualTbl};`
          : `DROP TRIGGER IF EXISTS ${qualifyObj(spec.dbName, dropTrig, engineKey)};`,
      );
    }
  }

  // 6. Partition rebuild / setup
  if (spec.partition?.enabled && spec.partition.expression.trim()) {
    const expr = spec.partition.expression.trim();
    if (fam === 'mysql') {
      summary.optionChanges += 1;
      if (spec.partition.method === 'HASH') {
        const cnt = Math.max(1, Number(spec.partition.hashCount) || 4);
        statements.push(`ALTER TABLE ${qualTbl}\nPARTITION BY HASH (${expr})\nPARTITIONS ${cnt};`);
      } else {
        const kw = spec.partition.method === 'RANGE' ? 'VALUES LESS THAN' : 'VALUES IN';
        const defs = spec.partition.definitions
          .filter((d) => d.name.trim() && d.valuesExpr.trim())
          .map((d) => `  PARTITION ${qId(d.name.trim(), engineKey)} ${kw} (${d.valuesExpr.trim()})`);
        const body = defs.length > 0 ? ` (\n${defs.join(',\n')}\n)` : '';
        statements.push(`ALTER TABLE ${qualTbl}\nPARTITION BY ${spec.partition.method} (${expr})${body};`);
      }
    } else {
      warnings.push(`当前引擎 (${engineKey}) 变更已存在表分区需重建或挂载子分区，已生成参考注释。`);
      statements.push(`-- 分区变更参考 (${spec.partition.method} BY ${expr})`);
    }
  }

  // 7. Table Options diff (Engine / Charset / Collation / Auto Increment / Comment)
  const origOpt = spec.originalOptions ?? {};
  const draftOpt = spec.draftOptions ?? {};
  if (fam === 'mysql') {
    const optChanges: string[] = [];
    if (draftOpt.engine?.trim() && draftOpt.engine.trim() !== (origOpt.engine ?? '').trim()) {
      optChanges.push(`ENGINE=${draftOpt.engine.trim()}`);
    }
    const charsetChanged =
      Boolean(draftOpt.charset?.trim()) &&
      draftOpt.charset!.trim() !== (origOpt.charset ?? '').trim();
    const collationChanged =
      Boolean(draftOpt.collation?.trim()) &&
      draftOpt.collation!.trim() !== (origOpt.collation ?? '').trim();

    if (charsetChanged) {
      const colPart = draftOpt.collation?.trim() ? ` COLLATE ${draftOpt.collation.trim()}` : '';
      optChanges.push(`CONVERT TO CHARACTER SET ${draftOpt.charset!.trim()}${colPart}`);
    } else if (collationChanged) {
      optChanges.push(`COLLATE=${draftOpt.collation!.trim()}`);
    }
    if (
      draftOpt.autoIncrementStart?.trim() &&
      /^\d+$/.test(draftOpt.autoIncrementStart.trim()) &&
      draftOpt.autoIncrementStart.trim() !== (origOpt.autoIncrementStart ?? '').trim()
    ) {
      optChanges.push(`AUTO_INCREMENT=${draftOpt.autoIncrementStart.trim()}`);
    }
    if (
      draftOpt.comment !== undefined &&
      draftOpt.comment.trim() !== (origOpt.comment ?? '').trim()
    ) {
      optChanges.push(`COMMENT=${qStr(draftOpt.comment.trim())}`);
    }
    if (optChanges.length > 0) {
      summary.optionChanges += optChanges.length;
      statements.push(`ALTER TABLE ${qualTbl} ${optChanges.join(', ')};`);
    }
  } else if (
    (fam === 'postgres' || fam === 'oracle') &&
    draftOpt.comment !== undefined &&
    draftOpt.comment.trim() !== (origOpt.comment ?? '').trim()
  ) {
    summary.optionChanges += 1;
    statements.push(`COMMENT ON TABLE ${qualTbl} IS ${qStr(draftOpt.comment.trim())};`);
  }

  return { statements, warnings, summary };
}

// ==================== 9. Global Scratches & Attached External Dirs ====================

export interface ScratchFileMeta {
  id: string;
  name: string;
  path?: string;
  updatedAt: string;
}

export interface AttachedExternalDirItem {
  path: string;
  name: string;
  addedAt: number;
}

export const SCRATCHES_STORAGE_KEY = 'pacer.scratches.v1';
export const ATTACHED_DIRS_STORAGE_KEY = 'pacer.attachedDirs.v1';

export function suggestNextScratchName(existingNames: string[]): string {
  const used = new Set(existingNames.map((n) => n.trim().toLowerCase()));
  for (let i = 1; i <= 9999; i += 1) {
    const candidate = `scratch_${i}.sql`;
    if (!used.has(candidate)) return candidate;
  }
  return `scratch_${Date.now()}.sql`;
}

export function loadLocalScratches(storage?: WorkbenchStorageLike | null): ScratchFileMeta[] {
  const store = resolveStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(SCRATCHES_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter(
      (x): x is ScratchFileMeta => Boolean(x && typeof x.id === 'string' && typeof x.name === 'string'),
    );
  } catch {
    return [];
  }
}

export function saveLocalScratches(
  items: ScratchFileMeta[],
  storage?: WorkbenchStorageLike | null,
): void {
  const store = resolveStorage(storage);
  if (!store) return;
  try {
    store.setItem(SCRATCHES_STORAGE_KEY, JSON.stringify(items.slice(0, 100)));
  } catch {
    // Ignore quota errors
  }
}

function dirBaseName(rawPath: string): string {
  const norm = rawPath.replace(/\\/g, '/').replace(/\/+$/, '');
  const parts = norm.split('/');
  return parts[parts.length - 1] || rawPath;
}

export function loadAttachedExternalDirs(
  storage?: WorkbenchStorageLike | null,
): AttachedExternalDirItem[] {
  const store = resolveStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(ATTACHED_DIRS_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter(
      (x): x is AttachedExternalDirItem =>
        Boolean(x && typeof x.path === 'string' && x.path.trim().length > 0),
    );
  } catch {
    return [];
  }
}

export function addAttachedExternalDir(
  dirPath: string,
  storage?: WorkbenchStorageLike | null,
): AttachedExternalDirItem[] {
  const clean = dirPath.trim();
  if (!clean) return loadAttachedExternalDirs(storage);
  const normLow = clean.replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();
  const current = loadAttachedExternalDirs(storage).filter(
    (d) => d.path.replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase() !== normLow,
  );
  const next: AttachedExternalDirItem[] = [
    ...current,
    { path: clean, name: dirBaseName(clean), addedAt: Date.now() },
  ];
  const store = resolveStorage(storage);
  if (store) {
    try {
      store.setItem(ATTACHED_DIRS_STORAGE_KEY, JSON.stringify(next));
    } catch {
      // Ignore quota errors
    }
  }
  return next;
}

export function removeAttachedExternalDir(
  dirPath: string,
  storage?: WorkbenchStorageLike | null,
): AttachedExternalDirItem[] {
  const normLow = dirPath.trim().replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();
  const next = loadAttachedExternalDirs(storage).filter(
    (d) => d.path.replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase() !== normLow,
  );
  const store = resolveStorage(storage);
  if (store) {
    try {
      store.setItem(ATTACHED_DIRS_STORAGE_KEY, JSON.stringify(next));
    } catch {
      // Ignore quota errors
    }
  }
  return next;
}
