/**
 * v0.10.28 Omni Flagship Desktop Studio Pure Engines & Utilities.
 *
 * Pure TypeScript with zero framework/DOM dependencies and ZERO dynamic code evaluation
 * so Node native unit tests and desktop runtime both execute deterministically.
 */

// ============================================================================
// 1. DataGrip Postfix SQL Expander (.sel, .cnt, .nn, .null, .in, .join, .ord, .grp, .lim)
// ============================================================================

export type StudioPostfixTrigger =
  | 'sel'
  | 'cnt'
  | 'nn'
  | 'null'
  | 'in'
  | 'join'
  | 'ord'
  | 'grp'
  | 'lim';

export interface StudioPostfixFkHint {
  childTable: string;
  childColumn: string;
  parentTable: string;
  parentColumn: string;
}

export interface StudioPostfixExpandOptions {
  dialect?: string;
  defaultLimit?: number;
  schemaMap?: Record<string, string[]>;
  fkHints?: StudioPostfixFkHint[];
}

export interface StudioPostfixSpec {
  trigger: StudioPostfixTrigger;
  targetKind: 'table' | 'column' | 'any';
  description: string;
}

export interface StudioPostfixExpansionResult {
  trigger: StudioPostfixTrigger;
  expr: string;
  replaceFrom: number;
  replaceTo: number;
  insertText: string;
  cursorOffset: number;
  expandedSql: string;
  newCursorPos: number;
  description: string;
}

export const STUDIO_POSTFIX_CATALOG: ReadonlyArray<StudioPostfixSpec> = [
  { trigger: 'sel', targetKind: 'table', description: 'SELECT * FROM <table> WHERE …' },
  { trigger: 'cnt', targetKind: 'table', description: 'SELECT COUNT(*) FROM <table>' },
  { trigger: 'nn', targetKind: 'column', description: '<col> IS NOT NULL' },
  { trigger: 'null', targetKind: 'column', description: '<col> IS NULL' },
  { trigger: 'in', targetKind: 'column', description: '<col> IN (…)' },
  { trigger: 'join', targetKind: 'table', description: 'JOIN <table> ON …' },
  { trigger: 'ord', targetKind: 'column', description: 'ORDER BY <col>' },
  { trigger: 'grp', targetKind: 'column', description: 'GROUP BY <col>' },
  { trigger: 'lim', targetKind: 'any', description: 'LIMIT <n> / SELECT * FROM <table> LIMIT <n>' },
];

function stripIdentQuotes(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2) {
    if (s.startsWith('`') && s.endsWith('`')) return s.slice(1, -1).replace(/``/g, '`');
    if (s.startsWith('"') && s.endsWith('"')) return s.slice(1, -1).replace(/""/g, '"');
    if (s.startsWith('[') && s.endsWith(']')) return s.slice(1, -1).replace(/\]\]/g, ']');
  }
  return s;
}

function isPosInsideSqlLiteralOrComment(sql: string, pos: number): boolean {
  let i = 0;
  const end = Math.min(pos, sql.length);
  while (i < end) {
    const ch = sql[i];
    const next = i + 1 < sql.length ? sql[i + 1] : '';
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < end && sql[i] !== '\n') i += 1;
      if (i >= end) return true;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < end && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      if (i >= end) return true;
      i += 2;
      continue;
    }
    if (ch === "'") {
      i += 1;
      while (i < end) {
        if (sql[i] === '\\' && i + 1 < end) {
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
      if (i >= end && sql[end - 1] !== "'") return true;
      continue;
    }
    i += 1;
  }
  return false;
}

function formatDialectLimitSuffix(dialect: string | undefined, n: number): string {
  const d = (dialect || 'mysql').toLowerCase();
  const safeN = Math.max(1, Math.trunc(n || 100));
  if (d.includes('oracle') || d.includes('db2') || d.includes('dameng') || d === 'dm') {
    return `FETCH FIRST ${safeN} ROWS ONLY`;
  }
  if (d.includes('mssql') || d.includes('sqlserver')) {
    return `OFFSET 0 ROWS FETCH NEXT ${safeN} ROWS ONLY`;
  }
  return `LIMIT ${safeN}`;
}

function buildSinglePostfixExpansion(
  spec: StudioPostfixSpec,
  expr: string,
  sqlBeforeExpr: string,
  fullSql: string,
  replaceFrom: number,
  replaceTo: number,
  options: StudioPostfixExpandOptions,
): StudioPostfixExpansionResult {
  const limitNum = options.defaultLimit && options.defaultLimit > 0 ? Math.trunc(options.defaultLimit) : 100;
  let insertText = '';
  let cursorOffset = 0;

  switch (spec.trigger) {
    case 'sel': {
      insertText = `SELECT * FROM ${expr} WHERE `;
      cursorOffset = insertText.length;
      break;
    }
    case 'cnt': {
      insertText = `SELECT COUNT(*) FROM ${expr}`;
      cursorOffset = insertText.length;
      break;
    }
    case 'nn': {
      insertText = `${expr} IS NOT NULL`;
      cursorOffset = insertText.length;
      break;
    }
    case 'null': {
      insertText = `${expr} IS NULL`;
      cursorOffset = insertText.length;
      break;
    }
    case 'in': {
      const prefix = `${expr} IN (`;
      insertText = `${prefix})`;
      cursorOffset = prefix.length;
      break;
    }
    case 'join': {
      const bareTarget = stripIdentQuotes(expr.includes('.') ? expr.split('.').pop()! : expr);
      const fromMatch = /\bFROM\s+([`"\[]?[A-Za-z0-9_$\u0080-\uFFFF]+[`"\]]?)(?:\s+(?:AS\s+)?([A-Za-z_][A-Za-z0-9_]*))?/i.exec(
        sqlBeforeExpr,
      );
      const baseTable = fromMatch ? stripIdentQuotes(fromMatch[1]) : '';
      const baseRef = fromMatch?.[2] && !/^(where|join|left|right|inner|order|group|limit)$/i.test(fromMatch[2])
        ? fromMatch[2]
        : fromMatch?.[1] || '';

      const fk = (options.fkHints ?? []).find((h) => {
        const cLow = h.childTable.toLowerCase();
        const pLow = h.parentTable.toLowerCase();
        const tLow = bareTarget.toLowerCase();
        const bLow = baseTable.toLowerCase();
        if (bLow) {
          return (cLow === tLow && pLow === bLow) || (pLow === tLow && cLow === bLow);
        }
        return cLow === tLow || pLow === tLow;
      });

      if (fk && baseRef) {
        const isTargetChild = fk.childTable.toLowerCase() === bareTarget.toLowerCase();
        const targetCol = isTargetChild ? fk.childColumn : fk.parentColumn;
        const baseCol = isTargetChild ? fk.parentColumn : fk.childColumn;
        insertText = `JOIN ${expr} ON ${expr}.${targetCol} = ${baseRef}.${baseCol}`;
        cursorOffset = insertText.length;
      } else if (baseRef && baseTable) {
        const singularBase = baseTable.replace(/s$/i, '');
        insertText = `JOIN ${expr} ON ${expr}.${singularBase}_id = ${baseRef}.id`;
        cursorOffset = insertText.length;
      } else {
        insertText = `JOIN ${expr} ON ${expr}.id = `;
        cursorOffset = insertText.length;
      }
      break;
    }
    case 'ord': {
      insertText = `ORDER BY ${expr}`;
      cursorOffset = insertText.length;
      break;
    }
    case 'grp': {
      insertText = `GROUP BY ${expr}`;
      cursorOffset = insertText.length;
      break;
    }
    case 'lim': {
      if (/^\d+$/.test(expr)) {
        insertText = formatDialectLimitSuffix(options.dialect, Number(expr));
      } else {
        const d = (options.dialect || 'mysql').toLowerCase();
        const trimmedBefore = sqlBeforeExpr.trimEnd();
        const isStandalone =
          trimmedBefore.length === 0 || trimmedBefore.endsWith(';') || trimmedBefore.endsWith('(');
        if (isStandalone) {
          if (d.includes('mssql') || d.includes('sqlserver')) {
            insertText = `SELECT TOP ${limitNum} * FROM ${expr}`;
          } else {
            insertText = `SELECT * FROM ${expr} ${formatDialectLimitSuffix(options.dialect, limitNum)}`;
          }
        } else {
          insertText = `${expr} ${formatDialectLimitSuffix(options.dialect, limitNum)}`;
        }
      }
      cursorOffset = insertText.length;
      break;
    }
  }

  const expandedSql = fullSql.slice(0, replaceFrom) + insertText + fullSql.slice(replaceTo);
  return {
    trigger: spec.trigger,
    expr,
    replaceFrom,
    replaceTo,
    insertText,
    cursorOffset,
    expandedSql,
    newCursorPos: replaceFrom + cursorOffset,
    description: spec.description,
  };
}

/**
 * Lists matching DataGrip-style postfix suggestions before `cursorOffset`.
 */
export function listStudioPostfixSuggestions(
  sql: string,
  cursorOffset = sql.length,
  options: StudioPostfixExpandOptions = {},
): StudioPostfixExpansionResult[] {
  if (!sql || cursorOffset <= 1 || cursorOffset > sql.length) return [];
  if (isPosInsideSqlLiteralOrComment(sql, cursorOffset)) return [];

  const lineStart = sql.lastIndexOf('\n', cursorOffset - 1) + 1;
  const linePrefix = sql.slice(lineStart, cursorOffset);

  const match =
    /(\d+|(?:[`"\[]?[A-Za-z_\u0080-\uFFFF][A-Za-z0-9_$\u0080-\uFFFF]*[`"\]]?\.)?[`"\[]?[A-Za-z_\u0080-\uFFFF][A-Za-z0-9_$\u0080-\uFFFF]*[`"\]]?)\.([A-Za-z]*)$/.exec(
      linePrefix,
    );
  if (!match) return [];

  const fullToken = match[0];
  const expr = match[1];
  const typedSuffix = (match[2] ?? '').toLowerCase();
  const replaceFrom = cursorOffset - fullToken.length;
  const replaceTo = cursorOffset;

  if (replaceFrom > 0 && /[A-Za-z0-9_$]/.test(sql[replaceFrom - 1])) {
    return [];
  }
  // Numeric literal before dot (`100.lim`) only matches `.lim` (avoid decimal numbers like `3.14`)
  const isNumericExpr = /^\d+$/.test(expr);
  const sqlBeforeExpr = sql.slice(0, replaceFrom);

  const out: StudioPostfixExpansionResult[] = [];
  for (const spec of STUDIO_POSTFIX_CATALOG) {
    if (isNumericExpr && spec.trigger !== 'lim') continue;
    if (typedSuffix && !spec.trigger.startsWith(typedSuffix)) continue;
    out.push(
      buildSinglePostfixExpansion(
        spec,
        expr,
        sqlBeforeExpr,
        sql,
        replaceFrom,
        replaceTo,
        options,
      ),
    );
  }
  return out;
}

/**
 * Expands an exact DataGrip-style postfix expression at `cursorOffset`
 * (`.sel`, `.cnt`, `.nn`, `.null`, `.in`, `.join`, `.ord`, `.grp`, `.lim`).
 */
export function expandStudioPostfixSql(
  sql: string,
  cursorOffset = sql.length,
  options: StudioPostfixExpandOptions = {},
): StudioPostfixExpansionResult | null {
  const candidates = listStudioPostfixSuggestions(sql, cursorOffset, options);
  if (candidates.length === 0) return null;

  const lineStart = sql.lastIndexOf('\n', cursorOffset - 1) + 1;
  const linePrefix = sql.slice(lineStart, cursorOffset);
  const dotIdx = linePrefix.lastIndexOf('.');
  if (dotIdx < 0) return null;
  const exactSuffix = linePrefix.slice(dotIdx + 1).toLowerCase();
  if (!exactSuffix) return null;

  const exact = candidates.find((c) => c.trigger === exactSuffix);
  if (!exact) return null;

  // Guard against shadowing a real column on a known schema table (`orders.in` if `in` were a column)
  if (options.schemaMap && !/^\d+$/.test(exact.expr)) {
    const bareExpr = stripIdentQuotes(
      exact.expr.includes('.') ? exact.expr.split('.').pop()! : exact.expr,
    ).toLowerCase();
    for (const [tbl, cols] of Object.entries(options.schemaMap)) {
      if (tbl.toLowerCase() === bareExpr) {
        if (cols.some((col) => col.toLowerCase() === exactSuffix)) {
          return null;
        }
      }
    }
  }

  return exact;
}

// ============================================================================
// 2. Named SQL Parameter Profiles Manager (:param, ${var}, @param)
// ============================================================================

export type StudioParamValueKind = 'string' | 'number' | 'boolean' | 'null' | 'raw' | 'list';

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

export interface ExtractedNamedSqlParam {
  name: string;
  token: string;
  syntax: 'colon' | 'dollar_brace' | 'at';
  offset: number;
}

export interface StudioParamProfile {
  id: string;
  name: string;
  scopeKey: string;
  sqlFingerprint: string;
  values: Record<string, string>;
  types: Record<string, StudioParamValueKind>;
  updatedAt: string;
}

export interface SaveParamProfileInput {
  id?: string;
  name: string;
  values: Record<string, string | number | boolean | null>;
  types?: Record<string, StudioParamValueKind>;
  sql?: string;
  scopeKey?: string;
}

const PARAM_PROFILES_STORAGE_KEY = 'pacer.omni.namedParamProfiles.v1';
const memoryFallbackStore = new Map<string, string>();

function resolveStorage(custom?: StorageLike): StorageLike {
  if (custom) return custom;
  if (typeof globalThis !== 'undefined' && globalThis.localStorage) {
    return globalThis.localStorage;
  }
  return {
    getItem: (k) => memoryFallbackStore.get(k) ?? null,
    setItem: (k, v) => {
      memoryFallbackStore.set(k, v);
    },
    removeItem: (k) => {
      memoryFallbackStore.delete(k);
    },
  };
}

export function computeSqlParamFingerprint(sql?: string): string {
  if (!sql || !sql.trim()) return 'global';
  const params = extractNamedSqlParams(sql)
    .map((p) => p.name.toLowerCase())
    .sort();
  if (params.length === 0) return 'global';
  return params.join('|');
}

/**
 * Extracts named SQL parameters (`:param`, `${var}`, `@param`) while skipping
 * string literals, quoted identifiers, comments, PG `::cast`, and MySQL `@@sysvar`.
 */
export function extractNamedSqlParams(sql: string): ExtractedNamedSqlParam[] {
  const out: ExtractedNamedSqlParam[] = [];
  const seen = new Set<string>();
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';

    // Skip `--` line comments
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }
    // Skip `/* ... */` block comments
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i += 2;
      continue;
    }
    // Skip single-quoted strings
    if (ch === "'") {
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
      continue;
    }
    // Skip double-quoted or backtick identifiers
    if (ch === '"' || ch === '`') {
      const q = ch;
      i += 1;
      while (i < n && sql[i] !== q) i += 1;
      i += 1;
      continue;
    }

    // `${var}`
    if (ch === '$' && next === '{') {
      const closeIdx = sql.indexOf('}', i + 2);
      if (closeIdx > i + 2) {
        const inner = sql.slice(i + 2, closeIdx).trim();
        if (/^[A-Za-z_][A-Za-z0-9_.]*$/.test(inner)) {
          if (!seen.has(inner)) {
            seen.add(inner);
            out.push({
              name: inner,
              token: sql.slice(i, closeIdx + 1),
              syntax: 'dollar_brace',
              offset: i,
            });
          }
          i = closeIdx + 1;
          continue;
        }
      }
    }

    // `:param` (ignore `::type` and `:=` assignment)
    if (ch === ':') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (next === ':' || prev === ':' || next === '=') {
        i += next === ':' ? 2 : 1;
        continue;
      }
      const m = /^:([A-Za-z_][A-Za-z0-9_]*)/.exec(sql.slice(i));
      if (m) {
        const name = m[1];
        if (!seen.has(name)) {
          seen.add(name);
          out.push({ name, token: m[0], syntax: 'colon', offset: i });
        }
        i += m[0].length;
        continue;
      }
    }

    // `@param` (ignore `@@global` and email-like `a@b`)
    if (ch === '@') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (next === '@' || prev === '@' || /[A-Za-z0-9_]/.test(prev)) {
        i += next === '@' ? 2 : 1;
        continue;
      }
      const m = /^@([A-Za-z_][A-Za-z0-9_]*)/.exec(sql.slice(i));
      if (m) {
        const name = m[1];
        if (!seen.has(name)) {
          seen.add(name);
          out.push({ name, token: m[0], syntax: 'at', offset: i });
        }
        i += m[0].length;
        continue;
      }
    }

    i += 1;
  }

  return out;
}

function readAllStoredParamProfiles(storage?: StorageLike): StudioParamProfile[] {
  const store = resolveStorage(storage);
  try {
    const raw = store.getItem(PARAM_PROFILES_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter(
      (item): item is StudioParamProfile =>
        Boolean(item && typeof item.id === 'string' && typeof item.name === 'string' && item.values),
    );
  } catch {
    return [];
  }
}

function writeAllStoredParamProfiles(list: StudioParamProfile[], storage?: StorageLike): void {
  const store = resolveStorage(storage);
  try {
    store.setItem(PARAM_PROFILES_STORAGE_KEY, JSON.stringify(list.slice(0, 120)));
  } catch {
    // Non-fatal quota guard
  }
}

export function saveParamProfile(
  input: SaveParamProfileInput,
  storage?: StorageLike,
): StudioParamProfile[] {
  const cleanName = input.name.trim() || '未命名参数集';
  const scopeKey = (input.scopeKey ?? 'workspace').trim() || 'workspace';
  const sqlFingerprint = computeSqlParamFingerprint(input.sql);
  const existing = readAllStoredParamProfiles(storage);

  const normalizedValues: Record<string, string> = {};
  const normalizedTypes: Record<string, StudioParamValueKind> = { ...(input.types ?? {}) };

  for (const [k, v] of Object.entries(input.values)) {
    if (v === null) {
      normalizedValues[k] = '';
      if (!normalizedTypes[k]) normalizedTypes[k] = 'null';
    } else if (typeof v === 'number') {
      normalizedValues[k] = String(v);
      if (!normalizedTypes[k]) normalizedTypes[k] = 'number';
    } else if (typeof v === 'boolean') {
      normalizedValues[k] = v ? 'true' : 'false';
      if (!normalizedTypes[k]) normalizedTypes[k] = 'boolean';
    } else {
      normalizedValues[k] = String(v);
      if (!normalizedTypes[k]) normalizedTypes[k] = 'string';
    }
  }

  const nowIso = new Date().toISOString();
  const matchIdx = existing.findIndex(
    (p) =>
      (input.id && p.id === input.id) ||
      (p.name === cleanName && p.scopeKey === scopeKey && p.sqlFingerprint === sqlFingerprint),
  );

  const entry: StudioParamProfile = {
    id:
      matchIdx >= 0
        ? existing[matchIdx].id
        : input.id || `pprof_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`,
    name: cleanName,
    scopeKey,
    sqlFingerprint,
    values: normalizedValues,
    types: normalizedTypes,
    updatedAt: nowIso,
  };

  let next: StudioParamProfile[];
  if (matchIdx >= 0) {
    const copy = [...existing];
    copy.splice(matchIdx, 1);
    next = [entry, ...copy];
  } else {
    next = [entry, ...existing];
  }
  writeAllStoredParamProfiles(next, storage);
  return loadParamProfiles({ sql: input.sql, scopeKey: input.scopeKey }, storage);
}

export function loadParamProfiles(
  filter?: { sql?: string; scopeKey?: string; includeGlobal?: boolean },
  storage?: StorageLike,
): StudioParamProfile[] {
  const all = readAllStoredParamProfiles(storage);
  if (!filter || (!filter.sql && !filter.scopeKey)) {
    return all;
  }
  const fp = filter.sql ? computeSqlParamFingerprint(filter.sql) : null;
  const includeGlobal = filter.includeGlobal !== false;
  return all.filter((item) => {
    if (filter.scopeKey && item.scopeKey !== filter.scopeKey) return false;
    if (fp && fp !== 'global') {
      return item.sqlFingerprint === fp || (includeGlobal && item.sqlFingerprint === 'global');
    }
    return true;
  });
}

export function deleteParamProfile(profileId: string, storage?: StorageLike): StudioParamProfile[] {
  const next = readAllStoredParamProfiles(storage).filter((p) => p.id !== profileId);
  writeAllStoredParamProfiles(next, storage);
  return next;
}

function formatBoundParamSqlLiteral(
  val: string | number | boolean | null,
  explicitKind?: StudioParamValueKind,
): string {
  if (val === null || explicitKind === 'null') return 'NULL';
  if (explicitKind === 'raw') return String(val);
  if (explicitKind === 'list') {
    const items = String(val)
      .split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0);
    if (items.length === 0) return 'NULL';
    return items
      .map((it) => (/^-?\d+(?:\.\d+)?$/.test(it) ? it : `'${it.replace(/'/g, "''")}'`))
      .join(', ');
  }
  if (typeof val === 'number' || explicitKind === 'number') {
    const num = Number(val);
    return Number.isFinite(num) ? String(num) : '0';
  }
  if (typeof val === 'boolean' || explicitKind === 'boolean') {
    const truthy = typeof val === 'boolean' ? val : /^(true|1|yes)$/i.test(String(val).trim());
    return truthy ? 'TRUE' : 'FALSE';
  }
  return `'${String(val).replace(/'/g, "''")}'`;
}

/**
 * Applies named parameter profile values onto `:param`, `${var}`, and `@param` tokens
 * safely outside comments and quoted strings.
 */
export function applyParamProfileValues(
  sql: string,
  values: Record<string, string | number | boolean | null>,
  options: {
    types?: Record<string, StudioParamValueKind>;
    rawDollarVars?: boolean;
  } = {},
): { sql: string; appliedKeys: string[]; missingKeys: string[] } {
  const applied = new Set<string>();
  const missing = new Set<string>();
  const hasKey = (k: string) => Object.prototype.hasOwnProperty.call(values, k);

  let out = '';
  const n = sql.length;
  let i = 0;

  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';

    if (ch === '-' && next === '-') {
      const start = i;
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      out += sql.slice(start, i);
      continue;
    }
    if (ch === '/' && next === '*') {
      const start = i;
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      out += sql.slice(start, i);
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
      out += sql.slice(start, i);
      continue;
    }
    if (ch === '"' || ch === '`') {
      const q = ch;
      const start = i;
      i += 1;
      while (i < n && sql[i] !== q) i += 1;
      i = Math.min(n, i + 1);
      out += sql.slice(start, i);
      continue;
    }

    // `${var}`
    if (ch === '$' && next === '{') {
      const closeIdx = sql.indexOf('}', i + 2);
      if (closeIdx > i + 2) {
        const name = sql.slice(i + 2, closeIdx).trim();
        if (/^[A-Za-z_][A-Za-z0-9_.]*$/.test(name)) {
          if (hasKey(name)) {
            applied.add(name);
            const explicitType =
              options.types?.[name] ?? (options.rawDollarVars ? 'raw' : undefined);
            out += formatBoundParamSqlLiteral(values[name], explicitType);
          } else {
            missing.add(name);
            out += sql.slice(i, closeIdx + 1);
          }
          i = closeIdx + 1;
          continue;
        }
      }
    }

    // `:param`
    if (ch === ':') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (next === ':' || prev === ':' || next === '=') {
        if (next === ':') {
          out += '::';
          i += 2;
        } else {
          out += ch;
          i += 1;
        }
        continue;
      }
      const m = /^:([A-Za-z_][A-Za-z0-9_]*)/.exec(sql.slice(i));
      if (m) {
        const name = m[1];
        if (hasKey(name)) {
          applied.add(name);
          out += formatBoundParamSqlLiteral(values[name], options.types?.[name]);
        } else {
          missing.add(name);
          out += m[0];
        }
        i += m[0].length;
        continue;
      }
    }

    // `@param`
    if (ch === '@') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (next === '@' || prev === '@' || /[A-Za-z0-9_]/.test(prev)) {
        if (next === '@') {
          out += '@@';
          i += 2;
        } else {
          out += ch;
          i += 1;
        }
        continue;
      }
      const m = /^@([A-Za-z_][A-Za-z0-9_]*)/.exec(sql.slice(i));
      if (m) {
        const name = m[1];
        if (hasKey(name)) {
          applied.add(name);
          out += formatBoundParamSqlLiteral(values[name], options.types?.[name]);
        } else {
          missing.add(name);
          out += m[0];
        }
        i += m[0].length;
        continue;
      }
    }

    out += ch;
    i += 1;
  }

  return {
    sql: out,
    appliedKeys: Array.from(applied),
    missingKeys: Array.from(missing),
  };
}

// ============================================================================
// 3. Multi-Feature GIS Spatial Parser (WKT, Hex WKB/EWKB with SRID, GeoJSON),
//    SVG Viewport Projector, ST_Intersects/ST_Within/ST_DWithin SQL & .geojson
// ============================================================================

export type GisCoord = [number, number];

export type GisGeometryKind =
  | 'Point'
  | 'MultiPoint'
  | 'LineString'
  | 'MultiLineString'
  | 'Polygon'
  | 'MultiPolygon';

export interface GisBoundingBox {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
}

export interface ParsedGisFeature {
  id: string;
  kind: GisGeometryKind;
  srid: number | null;
  points: GisCoord[];
  lines: GisCoord[][];
  polygons: GisCoord[][][];
  bbox: GisBoundingBox;
  centroid: GisCoord;
  properties: Record<string, unknown>;
  rawFormat: 'wkt' | 'ewkt' | 'wkb' | 'ewkb' | 'geojson';
}

function computeCoordsBboxAndCentroid(coords: GisCoord[]): {
  bbox: GisBoundingBox;
  centroid: GisCoord;
} {
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  let sumX = 0;
  let sumY = 0;
  let count = 0;
  for (const [x, y] of coords) {
    if (!Number.isFinite(x) || !Number.isFinite(y)) continue;
    if (x < minX) minX = x;
    if (y < minY) minY = y;
    if (x > maxX) maxX = x;
    if (y > maxY) maxY = y;
    sumX += x;
    sumY += y;
    count += 1;
  }
  if (count === 0) {
    return {
      bbox: { minX: 0, minY: 0, maxX: 0, maxY: 0 },
      centroid: [0, 0],
    };
  }
  return {
    bbox: { minX, minY, maxX, maxY },
    centroid: [Number((sumX / count).toFixed(6)), Number((sumY / count).toFixed(6))],
  };
}

function buildFeatureResult(
  id: string,
  kind: GisGeometryKind,
  srid: number | null,
  rawFormat: ParsedGisFeature['rawFormat'],
  properties: Record<string, unknown>,
  payload: { points?: GisCoord[]; lines?: GisCoord[][]; polygons?: GisCoord[][][] },
): ParsedGisFeature | null {
  const points = payload.points ?? [];
  const lines = payload.lines ?? [];
  const polygons = payload.polygons ?? [];
  const flat: GisCoord[] = [...points];
  for (const ln of lines) flat.push(...ln);
  for (const poly of polygons) {
    for (const ring of poly) flat.push(...ring);
  }
  if (flat.length === 0) return null;
  const { bbox, centroid } = computeCoordsBboxAndCentroid(flat);
  return {
    id,
    kind,
    srid,
    points,
    lines,
    polygons,
    bbox,
    centroid,
    properties,
    rawFormat,
  };
}

function parseWktCoordPair(token: string): GisCoord | null {
  const clean = token.trim().replace(/^[()]+|[()]+$/g, '').trim();
  if (!clean) return null;
  const parts = clean.split(/\s+/);
  if (parts.length < 2) return null;
  const x = Number(parts[0]);
  const y = Number(parts[1]);
  if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
  return [x, y];
}

function splitTopLevelParenGroups(body: string): string[] {
  const groups: string[] = [];
  let depth = 0;
  let start = -1;
  for (let i = 0; i < body.length; i += 1) {
    const ch = body[i];
    if (ch === '(') {
      if (depth === 0) start = i + 1;
      depth += 1;
    } else if (ch === ')') {
      depth -= 1;
      if (depth === 0 && start >= 0) {
        groups.push(body.slice(start, i));
        start = -1;
      }
    }
  }
  return groups;
}

function parseWktString(
  raw: string,
  id: string,
  properties: Record<string, unknown>,
): ParsedGisFeature | null {
  let text = raw.trim();
  let srid: number | null = null;
  let format: 'wkt' | 'ewkt' = 'wkt';

  const sridMatch = /^SRID\s*=\s*(\d+)\s*;\s*/i.exec(text);
  if (sridMatch) {
    srid = Number(sridMatch[1]);
    format = 'ewkt';
    text = text.slice(sridMatch[0].length).trim();
  }

  const headMatch =
    /^(POINT|MULTIPOINT|LINESTRING|MULTILINESTRING|POLYGON|MULTIPOLYGON)\s*(?:Z|M|ZM)?\s*\(([\s\S]+)\)$/i.exec(
      text,
    );
  if (!headMatch) return null;
  const upperType = headMatch[1].toUpperCase();
  const inner = headMatch[2].trim();

  if (upperType === 'POINT') {
    const pt = parseWktCoordPair(inner);
    return pt ? buildFeatureResult(id, 'Point', srid, format, properties, { points: [pt] }) : null;
  }
  if (upperType === 'MULTIPOINT') {
    const pts = inner
      .split(',')
      .map(parseWktCoordPair)
      .filter((p): p is GisCoord => p !== null);
    return buildFeatureResult(id, 'MultiPoint', srid, format, properties, { points: pts });
  }
  if (upperType === 'LINESTRING') {
    const line = inner
      .split(',')
      .map(parseWktCoordPair)
      .filter((p): p is GisCoord => p !== null);
    return buildFeatureResult(id, 'LineString', srid, format, properties, { lines: [line] });
  }
  if (upperType === 'MULTILINESTRING') {
    const groups = splitTopLevelParenGroups(inner);
    const lines = (groups.length > 0 ? groups : [inner])
      .map((g) =>
        g
          .split(',')
          .map(parseWktCoordPair)
          .filter((p): p is GisCoord => p !== null),
      )
      .filter((l) => l.length > 0);
    return buildFeatureResult(id, 'MultiLineString', srid, format, properties, { lines });
  }
  if (upperType === 'POLYGON') {
    const ringGroups = splitTopLevelParenGroups(inner);
    const rings = (ringGroups.length > 0 ? ringGroups : [inner])
      .map((g) =>
        g
          .split(',')
          .map(parseWktCoordPair)
          .filter((p): p is GisCoord => p !== null),
      )
      .filter((r) => r.length >= 3);
    return buildFeatureResult(id, 'Polygon', srid, format, properties, {
      polygons: rings.length > 0 ? [rings] : [],
    });
  }
  if (upperType === 'MULTIPOLYGON') {
    const polyGroups = splitTopLevelParenGroups(inner);
    const polygons: GisCoord[][][] = [];
    for (const pg of polyGroups) {
      const ringGroups = splitTopLevelParenGroups(pg);
      const rings = (ringGroups.length > 0 ? ringGroups : [pg])
        .map((rg) =>
          rg
            .split(',')
            .map(parseWktCoordPair)
            .filter((p): p is GisCoord => p !== null),
        )
        .filter((r) => r.length >= 3);
      if (rings.length > 0) polygons.push(rings);
    }
    return buildFeatureResult(id, 'MultiPolygon', srid, format, properties, { polygons });
  }
  return null;
}

function parseHexWkbOrEwkb(
  rawHex: string,
  id: string,
  properties: Record<string, unknown>,
): ParsedGisFeature | null {
  let clean = rawHex.trim();
  if (clean.startsWith('0x') || clean.startsWith('0X') || clean.startsWith('\\x')) {
    clean = clean.slice(2);
  }
  if (clean.length < 18 || clean.length % 2 !== 0 || !/^[0-9A-Fa-f]+$/.test(clean)) {
    return null;
  }

  const bytes = new Uint8Array(clean.length / 2);
  for (let i = 0; i < bytes.length; i += 1) {
    bytes[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  const view = new DataView(bytes.buffer);
  let offset = 0;
  let rootSrid: number | null = null;
  let hasEwkbSrid = false;

  const readCoord = (le: boolean, hasZ: boolean, hasM: boolean): GisCoord | null => {
    const stride = 16 + (hasZ ? 8 : 0) + (hasM ? 8 : 0);
    if (offset + stride > bytes.length) return null;
    const x = view.getFloat64(offset, le);
    const y = view.getFloat64(offset + 8, le);
    offset += stride;
    if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
    return [x, y];
  };

  interface SubGeom {
    baseType: number;
    points: GisCoord[];
    lines: GisCoord[][];
    polygons: GisCoord[][][];
  }

  const readGeometry = (isRoot: boolean): SubGeom | null => {
    if (offset + 5 > bytes.length) return null;
    const byteOrder = view.getUint8(offset);
    if (byteOrder !== 0 && byteOrder !== 1) return null;
    const le = byteOrder === 1;
    offset += 1;

    const rawType = view.getUint32(offset, le);
    offset += 4;

    let hasZ = (rawType & 0x80000000) !== 0;
    let hasM = (rawType & 0x40000000) !== 0;
    const hasSrid = (rawType & 0x20000000) !== 0;
    let baseType = rawType & 0x0000ffff;

    // ISO SQL/MM Z/M type offsets (1000=Z, 2000=M, 3000=ZM)
    if (baseType >= 3000 && baseType < 4000) {
      hasZ = true;
      hasM = true;
      baseType -= 3000;
    } else if (baseType >= 2000 && baseType < 3000) {
      hasM = true;
      baseType -= 2000;
    } else if (baseType >= 1000 && baseType < 2000) {
      hasZ = true;
      baseType -= 1000;
    }

    if (hasSrid) {
      if (offset + 4 > bytes.length) return null;
      const srid = view.getUint32(offset, le);
      offset += 4;
      hasEwkbSrid = true;
      if (isRoot || rootSrid === null) rootSrid = srid;
    }

    if (baseType === 1) {
      // Point
      const pt = readCoord(le, hasZ, hasM);
      return pt ? { baseType, points: [pt], lines: [], polygons: [] } : null;
    }
    if (baseType === 2) {
      // LineString
      if (offset + 4 > bytes.length) return null;
      const count = view.getUint32(offset, le);
      offset += 4;
      if (count > 100_000) return null;
      const line: GisCoord[] = [];
      for (let i = 0; i < count; i += 1) {
        const pt = readCoord(le, hasZ, hasM);
        if (!pt) return null;
        line.push(pt);
      }
      return { baseType, points: [], lines: [line], polygons: [] };
    }
    if (baseType === 3) {
      // Polygon
      if (offset + 4 > bytes.length) return null;
      const numRings = view.getUint32(offset, le);
      offset += 4;
      if (numRings > 10_000) return null;
      const rings: GisCoord[][] = [];
      for (let r = 0; r < numRings; r += 1) {
        if (offset + 4 > bytes.length) return null;
        const numPts = view.getUint32(offset, le);
        offset += 4;
        if (numPts > 100_000) return null;
        const ring: GisCoord[] = [];
        for (let p = 0; p < numPts; p += 1) {
          const pt = readCoord(le, hasZ, hasM);
          if (!pt) return null;
          ring.push(pt);
        }
        if (ring.length > 0) rings.push(ring);
      }
      return { baseType, points: [], lines: [], polygons: rings.length > 0 ? [rings] : [] };
    }
    if (baseType === 4 || baseType === 5 || baseType === 6) {
      // MultiPoint / MultiLineString / MultiPolygon
      if (offset + 4 > bytes.length) return null;
      const numSub = view.getUint32(offset, le);
      offset += 4;
      if (numSub > 50_000) return null;
      const points: GisCoord[] = [];
      const lines: GisCoord[][] = [];
      const polygons: GisCoord[][][] = [];
      for (let s = 0; s < numSub; s += 1) {
        const sub = readGeometry(false);
        if (!sub) return null;
        points.push(...sub.points);
        lines.push(...sub.lines);
        polygons.push(...sub.polygons);
      }
      return { baseType, points, lines, polygons };
    }
    return null;
  };

  const geom = readGeometry(true);
  if (!geom) return null;
  const rawFormat: 'wkb' | 'ewkb' = hasEwkbSrid ? 'ewkb' : 'wkb';
  const kindMap: Record<number, GisGeometryKind> = {
    1: 'Point',
    2: 'LineString',
    3: 'Polygon',
    4: 'MultiPoint',
    5: 'MultiLineString',
    6: 'MultiPolygon',
  };
  const kind = kindMap[geom.baseType];
  if (!kind) return null;
  return buildFeatureResult(id, kind, rootSrid, rawFormat, properties, geom);
}

function parseGeoJsonObject(
  obj: unknown,
  id: string,
  baseProps: Record<string, unknown>,
): ParsedGisFeature | null {
  if (!obj || typeof obj !== 'object') return null;
  const rec = obj as Record<string, any>;

  let srid: number | null = null;
  const crsName = rec?.crs?.properties?.name;
  if (typeof crsName === 'string') {
    const m = /(\d{3,6})$/.exec(crsName);
    if (m) srid = Number(m[1]);
  }

  if (rec.type === 'Feature' && rec.geometry) {
    const mergedProps = {
      ...baseProps,
      ...(rec.properties && typeof rec.properties === 'object' ? rec.properties : {}),
    };
    const sub = parseGeoJsonObject(rec.geometry, id, mergedProps);
    if (sub && srid !== null && sub.srid === null) sub.srid = srid;
    return sub;
  }
  if (rec.type === 'FeatureCollection' && Array.isArray(rec.features) && rec.features.length > 0) {
    return parseGeoJsonObject(rec.features[0], id, baseProps);
  }

  const gType = String(rec.type || '');
  const coords = rec.coordinates;
  if (!Array.isArray(coords)) return null;

  const toPt = (c: any): GisCoord | null =>
    Array.isArray(c) && c.length >= 2 && Number.isFinite(Number(c[0])) && Number.isFinite(Number(c[1]))
      ? [Number(c[0]), Number(c[1])]
      : null;

  if (gType === 'Point') {
    const pt = toPt(coords);
    return pt ? buildFeatureResult(id, 'Point', srid, 'geojson', baseProps, { points: [pt] }) : null;
  }
  if (gType === 'MultiPoint') {
    const pts = coords.map(toPt).filter((p): p is GisCoord => p !== null);
    return buildFeatureResult(id, 'MultiPoint', srid, 'geojson', baseProps, { points: pts });
  }
  if (gType === 'LineString') {
    const line = coords.map(toPt).filter((p): p is GisCoord => p !== null);
    return buildFeatureResult(id, 'LineString', srid, 'geojson', baseProps, { lines: [line] });
  }
  if (gType === 'MultiLineString') {
    const lines = coords
      .map((ln: any) => (Array.isArray(ln) ? ln.map(toPt).filter((p): p is GisCoord => p !== null) : []))
      .filter((ln: GisCoord[]) => ln.length > 0);
    return buildFeatureResult(id, 'MultiLineString', srid, 'geojson', baseProps, { lines });
  }
  if (gType === 'Polygon') {
    const rings = coords
      .map((r: any) => (Array.isArray(r) ? r.map(toPt).filter((p): p is GisCoord => p !== null) : []))
      .filter((r: GisCoord[]) => r.length >= 3);
    return buildFeatureResult(id, 'Polygon', srid, 'geojson', baseProps, {
      polygons: rings.length > 0 ? [rings] : [],
    });
  }
  if (gType === 'MultiPolygon') {
    const polygons = coords
      .map((poly: any) =>
        Array.isArray(poly)
          ? poly
              .map((r: any) => (Array.isArray(r) ? r.map(toPt).filter((p): p is GisCoord => p !== null) : []))
              .filter((r: GisCoord[]) => r.length >= 3)
          : [],
      )
      .filter((p: GisCoord[][]) => p.length > 0);
    return buildFeatureResult(id, 'MultiPolygon', srid, 'geojson', baseProps, { polygons });
  }
  return null;
}

/**
 * Parses a single spatial value from WKT/EWKT, Hex WKB/EWKB (with SRID), or GeoJSON.
 */
export function parseSpatialFeatureValue(
  raw: unknown,
  id = 'feat_0',
  properties: Record<string, unknown> = {},
): ParsedGisFeature | null {
  if (raw === null || raw === undefined) return null;
  if (typeof raw === 'object') {
    return parseGeoJsonObject(raw, id, properties);
  }
  if (typeof raw !== 'string') return null;
  const text = raw.trim();
  if (!text) return null;

  if (text.startsWith('{')) {
    try {
      return parseGeoJsonObject(JSON.parse(text), id, properties);
    } catch {
      return null;
    }
  }
  if (/^(?:SRID\s*=\s*\d+\s*;\s*)?(?:POINT|MULTIPOINT|LINESTRING|MULTILINESTRING|POLYGON|MULTIPOLYGON)\b/i.test(text)) {
    return parseWktString(text, id, properties);
  }
  if (/^(?:0x|\\x)?[0-9A-Fa-f]{18,}$/.test(text)) {
    return parseHexWkbOrEwkb(text, id, properties);
  }
  return null;
}

/**
 * Scans result grid rows to auto-detect a geometry column (or use `preferredCol`)
 * and extracts all spatial features with non-geometry row columns attached as `properties`.
 */
export function extractSpatialFeaturesFromRows(
  rows: ReadonlyArray<Record<string, unknown>>,
  preferredCol?: string,
): { column: string; features: ParsedGisFeature[]; bbox: GisBoundingBox | null; srid: number | null } {
  if (rows.length === 0) {
    return { column: preferredCol ?? '', features: [], bbox: null, srid: null };
  }
  const sampleCols = Object.keys(rows[0] ?? {});
  const candidateCols = preferredCol
    ? [preferredCol, ...sampleCols.filter((c) => c !== preferredCol)]
    : sampleCols;

  let chosenCol = '';
  for (const col of candidateCols) {
    for (let i = 0; i < Math.min(rows.length, 25); i += 1) {
      if (parseSpatialFeatureValue(rows[i]?.[col], `probe_${i}`)) {
        chosenCol = col;
        break;
      }
    }
    if (chosenCol) break;
  }
  if (!chosenCol) {
    return { column: preferredCol ?? '', features: [], bbox: null, srid: null };
  }

  const features: ParsedGisFeature[] = [];
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  let detectedSrid: number | null = null;

  rows.forEach((row, idx) => {
    const props: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(row)) {
      if (k !== chosenCol) props[k] = v;
    }
    const feat = parseSpatialFeatureValue(row[chosenCol], `row_${idx + 1}`, props);
    if (!feat) return;
    features.push(feat);
    if (detectedSrid === null && feat.srid !== null) detectedSrid = feat.srid;
    if (feat.bbox.minX < minX) minX = feat.bbox.minX;
    if (feat.bbox.minY < minY) minY = feat.bbox.minY;
    if (feat.bbox.maxX > maxX) maxX = feat.bbox.maxX;
    if (feat.bbox.maxY > maxY) maxY = feat.bbox.maxY;
  });

  return {
    column: chosenCol,
    features,
    bbox: features.length > 0 ? { minX, minY, maxX, maxY } : null,
    srid: detectedSrid,
  };
}

export interface ProjectedSvgFeatureItem {
  id: string;
  kind: GisGeometryKind;
  srid: number | null;
  svgPoints: Array<{ x: number; y: number }>;
  svgPathD: string;
  centroidSvg: { x: number; y: number };
  properties: Record<string, unknown>;
}

export interface ProjectedGisSvgLayer {
  width: number;
  height: number;
  worldBbox: GisBoundingBox;
  items: ProjectedSvgFeatureItem[];
  graticuleLines: Array<{ x1: number; y1: number; x2: number; y2: number; label: string }>;
  screenToWorld: (svgX: number, svgY: number) => GisCoord;
}

/**
 * Projects multi-feature GIS geometries into an aspect-ratio-preserving SVG viewport.
 */
export function projectGisFeaturesToSvg(
  features: ReadonlyArray<ParsedGisFeature>,
  viewport: {
    width?: number;
    height?: number;
    padding?: number;
    zoom?: number;
    panX?: number;
    panY?: number;
  } = {},
): ProjectedGisSvgLayer {
  const width = Math.max(120, viewport.width ?? 680);
  const height = Math.max(120, viewport.height ?? 420);
  const padding = Math.max(12, viewport.padding ?? 32);
  const zoom = Math.max(0.25, Math.min(32, viewport.zoom ?? 1));
  const panX = viewport.panX ?? 0;
  const panY = viewport.panY ?? 0;

  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const f of features) {
    if (f.bbox.minX < minX) minX = f.bbox.minX;
    if (f.bbox.minY < minY) minY = f.bbox.minY;
    if (f.bbox.maxX > maxX) maxX = f.bbox.maxX;
    if (f.bbox.maxY > maxY) maxY = f.bbox.maxY;
  }
  if (!Number.isFinite(minX)) {
    minX = -180;
    maxX = 180;
    minY = -90;
    maxY = 90;
  }
  if (Math.abs(maxX - minX) < 1e-6) {
    minX -= 0.01;
    maxX += 0.01;
  }
  if (Math.abs(maxY - minY) < 1e-6) {
    minY -= 0.01;
    maxY += 0.01;
  }

  const innerW = Math.max(20, width - padding * 2);
  const innerH = Math.max(20, height - padding * 2);
  const spanX = maxX - minX;
  const spanY = maxY - minY;
  const baseScale = Math.min(innerW / spanX, innerH / spanY);
  const scale = baseScale * zoom;
  const centerX = (minX + maxX) / 2;
  const centerY = (minY + maxY) / 2;

  const projectCoord = ([wx, wy]: GisCoord): { x: number; y: number } => ({
    x: Number((width / 2 + (wx - centerX) * scale + panX).toFixed(2)),
    y: Number((height / 2 - (wy - centerY) * scale + panY).toFixed(2)),
  });

  const screenToWorld = (sx: number, sy: number): GisCoord => [
    Number((centerX + (sx - panX - width / 2) / scale).toFixed(6)),
    Number((centerY - (sy - panY - height / 2) / scale).toFixed(6)),
  ];

  const items: ProjectedSvgFeatureItem[] = features.map((f) => {
    const svgPoints = f.points.map(projectCoord);
    const pathParts: string[] = [];

    for (const ln of f.lines) {
      if (ln.length === 0) continue;
      const pts = ln.map(projectCoord);
      pathParts.push(
        pts.map((p, idx) => `${idx === 0 ? 'M' : 'L'}${p.x},${p.y}`).join(' '),
      );
    }
    for (const poly of f.polygons) {
      for (const ring of poly) {
        if (ring.length === 0) continue;
        const pts = ring.map(projectCoord);
        pathParts.push(
          `${pts.map((p, idx) => `${idx === 0 ? 'M' : 'L'}${p.x},${p.y}`).join(' ')} Z`,
        );
      }
    }

    return {
      id: f.id,
      kind: f.kind,
      srid: f.srid,
      svgPoints,
      svgPathD: pathParts.join(' '),
      centroidSvg: projectCoord(f.centroid),
      properties: f.properties,
    };
  });

  const graticuleLines: ProjectedGisSvgLayer['graticuleLines'] = [];
  for (let step = 0; step <= 4; step += 1) {
    const ratio = step / 4;
    const wx = minX + spanX * ratio;
    const wy = minY + spanY * ratio;
    const vxTop = projectCoord([wx, maxY]);
    const vxBot = projectCoord([wx, minY]);
    graticuleLines.push({
      x1: vxTop.x,
      y1: padding,
      x2: vxBot.x,
      y2: height - padding,
      label: wx.toFixed(3),
    });
    const hyLeft = projectCoord([minX, wy]);
    const hyRight = projectCoord([maxX, wy]);
    graticuleLines.push({
      x1: padding,
      y1: hyLeft.y,
      x2: width - padding,
      y2: hyRight.y,
      label: wy.toFixed(3),
    });
  }

  return {
    width,
    height,
    worldBbox: { minX, minY, maxX, maxY },
    items,
    graticuleLines,
    screenToWorld,
  };
}

export interface SpatialSqlBuilderOptions {
  tableName: string;
  geomColumn: string;
  predicate: 'ST_Intersects' | 'ST_Within' | 'ST_DWithin';
  bbox?: GisBoundingBox;
  center?: GisCoord;
  distanceMeters?: number;
  srid?: number;
  dialect?: string;
  limit?: number;
}

/**
 * Generates dialect-aware `ST_Intersects`, `ST_Within`, or `ST_DWithin` spatial filter SQL.
 */
export function buildSpatialFilterSql(opts: SpatialSqlBuilderOptions): string {
  const dialect = (opts.dialect || 'postgres').toLowerCase();
  const srid = opts.srid && opts.srid > 0 ? Math.trunc(opts.srid) : 4326;
  const limit = opts.limit && opts.limit > 0 ? Math.trunc(opts.limit) : 200;
  const tbl = opts.tableName.trim() || 'spatial_table';
  const col = opts.geomColumn.trim() || 'geom';
  const box = opts.bbox ?? { minX: 116.3, minY: 39.85, maxX: 116.5, maxY: 39.98 };

  if (opts.predicate === 'ST_DWithin') {
    const cx = opts.center?.[0] ?? Number(((box.minX + box.maxX) / 2).toFixed(6));
    const cy = opts.center?.[1] ?? Number(((box.minY + box.maxY) / 2).toFixed(6));
    const dist = Math.max(1, opts.distanceMeters ?? 1000);
    if (dialect.includes('mysql') || dialect.includes('tidb') || dialect.includes('mariadb')) {
      return `SELECT *\nFROM ${tbl}\nWHERE ST_Distance_Sphere(${col}, ST_SRID(POINT(${cx}, ${cy}), ${srid})) <= ${dist}\nLIMIT ${limit};`;
    }
    return `SELECT *\nFROM ${tbl}\nWHERE ST_DWithin(${col}::geography, ST_SetSRID(ST_MakePoint(${cx}, ${cy}), ${srid})::geography, ${dist})\nLIMIT ${limit};`;
  }

  const polyWkt = `POLYGON((${box.minX} ${box.minY}, ${box.maxX} ${box.minY}, ${box.maxX} ${box.maxY}, ${box.minX} ${box.maxY}, ${box.minX} ${box.minY}))`;
  if (dialect.includes('mysql') || dialect.includes('tidb') || dialect.includes('mariadb')) {
    return `SELECT *\nFROM ${tbl}\nWHERE ${opts.predicate}(${col}, ST_GeomFromText('${polyWkt}', ${srid}))\nLIMIT ${limit};`;
  }
  if (dialect.includes('sqlite') || dialect.includes('duck')) {
    return `SELECT *\nFROM ${tbl}\nWHERE ${opts.predicate}(${col}, ST_GeomFromText('${polyWkt}'))\nLIMIT ${limit};`;
  }
  return `SELECT *\nFROM ${tbl}\nWHERE ${opts.predicate}(${col}, ST_MakeEnvelope(${box.minX}, ${box.minY}, ${box.maxX}, ${box.maxY}, ${srid}))\nLIMIT ${limit};`;
}

/**
 * Exports parsed GIS features into an RFC 7946 `.geojson` FeatureCollection document.
 */
export function exportFeaturesAsGeoJson(
  features: ReadonlyArray<ParsedGisFeature>,
  pretty = true,
): string {
  const geoFeatures = features.map((f) => {
    let geometry: Record<string, unknown>;
    switch (f.kind) {
      case 'Point':
        geometry = { type: 'Point', coordinates: f.points[0] ?? [0, 0] };
        break;
      case 'MultiPoint':
        geometry = { type: 'MultiPoint', coordinates: f.points };
        break;
      case 'LineString':
        geometry = { type: 'LineString', coordinates: f.lines[0] ?? [] };
        break;
      case 'MultiLineString':
        geometry = { type: 'MultiLineString', coordinates: f.lines };
        break;
      case 'Polygon':
        geometry = { type: 'Polygon', coordinates: f.polygons[0] ?? [] };
        break;
      case 'MultiPolygon':
        geometry = { type: 'MultiPolygon', coordinates: f.polygons };
        break;
    }
    return {
      type: 'Feature',
      id: f.id,
      properties: {
        ...f.properties,
        ...(f.srid !== null ? { _srid: f.srid } : {}),
      },
      geometry,
    };
  });

  const srid = features.find((f) => f.srid !== null)?.srid ?? null;
  const collection: Record<string, unknown> = {
    type: 'FeatureCollection',
    ...(srid !== null
      ? { crs: { type: 'name', properties: { name: `EPSG:${srid}` } } }
      : {}),
    features: geoFeatures,
  };
  return JSON.stringify(collection, null, pretty ? 2 : 0);
}

// ============================================================================
// 4. Sticky Grid Totals (COUNT, NON_NULL, SUM, AVG, MIN, MAX, P95) &
//    Zero-Eval Recursive-Descent Virtual Formula Column Evaluator
// ============================================================================

export interface GridColumnTotalSummary {
  column: string;
  count: number;
  nonNull: number;
  numericCount: number;
  sum: number | null;
  avg: number | null;
  min: number | string | null;
  max: number | string | null;
  p95: number | null;
}

function parseFiniteNumericCell(val: unknown): number | null {
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  if (typeof val === 'string') {
    const trimmed = val.trim();
    if (!trimmed) return null;
    if (/^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(trimmed)) {
      const n = Number(trimmed);
      return Number.isFinite(n) ? n : null;
    }
  }
  return null;
}

export function computeStickyGridTotals(
  rows: ReadonlyArray<Record<string, unknown>>,
  columns: ReadonlyArray<string>,
): Record<string, GridColumnTotalSummary> {
  const result: Record<string, GridColumnTotalSummary> = {};
  const rowCount = rows.length;

  for (const col of columns) {
    let nonNull = 0;
    let sum = 0;
    const nums: number[] = [];
    let minStr: string | null = null;
    let maxStr: string | null = null;

    for (let i = 0; i < rowCount; i += 1) {
      const val = rows[i]?.[col];
      if (val === null || val === undefined || val === '') continue;
      nonNull += 1;
      const num = parseFiniteNumericCell(val);
      if (num !== null) {
        nums.push(num);
        sum += num;
      } else {
        const s = String(val);
        if (minStr === null || s < minStr) minStr = s;
        if (maxStr === null || s > maxStr) maxStr = s;
      }
    }

    if (nums.length > 0) {
      nums.sort((a, b) => a - b);
      const minNum = nums[0];
      const maxNum = nums[nums.length - 1];
      const avgNum = Number((sum / nums.length).toFixed(4));
      const p95Idx = (nums.length - 1) * 0.95;
      const lo = Math.floor(p95Idx);
      const hi = Math.ceil(p95Idx);
      const frac = p95Idx - lo;
      const p95Val = Number((nums[lo] + (nums[hi] - nums[lo]) * frac).toFixed(4));

      result[col] = {
        column: col,
        count: rowCount,
        nonNull,
        numericCount: nums.length,
        sum: Number(sum.toFixed(4)),
        avg: avgNum,
        min: minNum,
        max: maxNum,
        p95: p95Val,
      };
    } else {
      result[col] = {
        column: col,
        count: rowCount,
        nonNull,
        numericCount: 0,
        sum: null,
        avg: null,
        min: minStr,
        max: maxStr,
        p95: null,
      };
    }
  }

  return result;
}

// ---- Safe Recursive-Descent Formula Parser & Evaluator (ZERO eval / ZERO Function) ----

export interface VirtualFormulaColumnDef {
  id: string;
  name: string;
  expression: string;
  precision?: number;
}

type FormulaTokenKind =
  | 'num'
  | 'str'
  | 'ident'
  | 'col_ref'
  | 'op'
  | 'lparen'
  | 'rparen'
  | 'comma'
  | 'eof';

interface FormulaToken {
  kind: FormulaTokenKind;
  value: string;
}

type FormulaValue = string | number | boolean | null;

type FormulaAstNode =
  | { type: 'literal'; value: FormulaValue }
  | { type: 'column'; name: string }
  | { type: 'unary'; op: '-' | '+' | 'NOT'; arg: FormulaAstNode }
  | { type: 'binary'; op: string; left: FormulaAstNode; right: FormulaAstNode }
  | { type: 'call'; fnName: string; args: FormulaAstNode[] };

function tokenizeSafeFormula(expr: string): FormulaToken[] {
  const tokens: FormulaToken[] = [];
  const n = expr.length;
  let i = 0;

  while (i < n) {
    const ch = expr[i];
    if (/\s/.test(ch)) {
      i += 1;
      continue;
    }
    if (ch === '(') {
      tokens.push({ kind: 'lparen', value: '(' });
      i += 1;
      continue;
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen', value: ')' });
      i += 1;
      continue;
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma', value: ',' });
      i += 1;
      continue;
    }
    // Bracketed or braced column reference: `[unit_price]`, `{unit_price}`, or `` `unit_price` ``
    if (ch === '[' || ch === '{' || ch === '`') {
      const closeCh = ch === '[' ? ']' : ch === '{' ? '}' : '`';
      const endIdx = expr.indexOf(closeCh, i + 1);
      if (endIdx < 0) {
        throw new Error(`未闭合的字段引用括号: ${ch}`);
      }
      const colName = expr.slice(i + 1, endIdx).trim();
      if (!colName) throw new Error('空的字段引用');
      tokens.push({ kind: 'col_ref', value: colName });
      i = endIdx + 1;
      continue;
    }
    // String literal `'...'` or `"..."`
    if (ch === "'" || ch === '"') {
      const q = ch;
      i += 1;
      let buf = '';
      let closed = false;
      while (i < n) {
        if (expr[i] === '\\' && i + 1 < n) {
          buf += expr[i + 1];
          i += 2;
          continue;
        }
        if (expr[i] === q) {
          if (expr[i + 1] === q) {
            buf += q;
            i += 2;
            continue;
          }
          closed = true;
          i += 1;
          break;
        }
        buf += expr[i];
        i += 1;
      }
      if (!closed) throw new Error('未闭合的字符串字面量');
      tokens.push({ kind: 'str', value: buf });
      continue;
    }
    // Number literal
    if (/\d/.test(ch) || (ch === '.' && i + 1 < n && /\d/.test(expr[i + 1]))) {
      const m = /^\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(expr.slice(i));
      if (!m) throw new Error(`非法数字: ${expr.slice(i, i + 8)}`);
      tokens.push({ kind: 'num', value: m[0] });
      i += m[0].length;
      continue;
    }
    // Multi-char operators
    const two = expr.slice(i, i + 2);
    if (two === '<=' || two === '>=' || two === '!=' || two === '<>' || two === '==' || two === '||' || two === '&&') {
      tokens.push({ kind: 'op', value: two });
      i += 2;
      continue;
    }
    if ('+-*/%<>=!'.includes(ch)) {
      tokens.push({ kind: 'op', value: ch });
      i += 1;
      continue;
    }
    // Identifier / keyword / function / bare column name (supports CJK & underscore)
    if (/[A-Za-z_\u0080-\uFFFF]/.test(ch)) {
      const m = /^[A-Za-z_\u0080-\uFFFF][A-Za-z0-9_$\u0080-\uFFFF]*/.exec(expr.slice(i));
      if (!m) throw new Error(`无法识别的标识符: ${ch}`);
      const word = m[0];
      const upper = word.toUpperCase();
      if (upper === 'AND' || upper === 'OR' || upper === 'NOT') {
        tokens.push({ kind: 'op', value: upper });
      } else {
        tokens.push({ kind: 'ident', value: word });
      }
      i += word.length;
      continue;
    }

    throw new Error(`不支持的公式字符: ${ch}`);
  }

  tokens.push({ kind: 'eof', value: '' });
  return tokens;
}

const ALLOWED_SAFE_FUNCTIONS = new Set([
  'ROUND',
  'ABS',
  'CEIL',
  'CEILING',
  'FLOOR',
  'MIN',
  'MAX',
  'POW',
  'SQRT',
  'COALESCE',
  'IFNULL',
  'NULLIF',
  'IF',
  'IFF',
  'UPPER',
  'LOWER',
  'TRIM',
  'LEN',
  'LENGTH',
  'CONCAT',
  'SUBSTR',
]);

function parseSafeFormulaAst(expr: string): FormulaAstNode {
  const tokens = tokenizeSafeFormula(expr);
  let pos = 0;

  const peek = (): FormulaToken => tokens[pos] ?? { kind: 'eof', value: '' };
  const consume = (): FormulaToken => tokens[pos++];

  const parseOr = (): FormulaAstNode => {
    let left = parseAnd();
    while (peek().kind === 'op' && (peek().value === 'OR' || peek().value === '||')) {
      const op = consume().value;
      // Note: `||` in SQL can also mean string concat; handle `OR` vs `||` in evaluator
      const right = parseAnd();
      left = { type: 'binary', op, left, right };
    }
    return left;
  };

  const parseAnd = (): FormulaAstNode => {
    let left = parseComparison();
    while (peek().kind === 'op' && (peek().value === 'AND' || peek().value === '&&')) {
      const op = consume().value;
      const right = parseComparison();
      left = { type: 'binary', op: op === '&&' ? 'AND' : op, left, right };
    }
    return left;
  };

  const parseComparison = (): FormulaAstNode => {
    let left = parseAdditive();
    while (
      peek().kind === 'op' &&
      ['=', '==', '!=', '<>', '<', '<=', '>', '>='].includes(peek().value)
    ) {
      const op = consume().value;
      const right = parseAdditive();
      left = { type: 'binary', op, left, right };
    }
    return left;
  };

  const parseAdditive = (): FormulaAstNode => {
    let left = parseMultiplicative();
    while (peek().kind === 'op' && (peek().value === '+' || peek().value === '-')) {
      const op = consume().value;
      const right = parseMultiplicative();
      left = { type: 'binary', op, left, right };
    }
    return left;
  };

  const parseMultiplicative = (): FormulaAstNode => {
    let left = parseUnary();
    while (
      peek().kind === 'op' &&
      (peek().value === '*' || peek().value === '/' || peek().value === '%')
    ) {
      const op = consume().value;
      const right = parseUnary();
      left = { type: 'binary', op, left, right };
    }
    return left;
  };

  const parseUnary = (): FormulaAstNode => {
    const t = peek();
    if (t.kind === 'op' && (t.value === '-' || t.value === '+' || t.value === 'NOT' || t.value === '!')) {
      consume();
      const normOp = t.value === '!' ? 'NOT' : (t.value as '-' | '+' | 'NOT');
      return { type: 'unary', op: normOp, arg: parseUnary() };
    }
    return parsePrimary();
  };

  const parsePrimary = (): FormulaAstNode => {
    const t = peek();
    if (t.kind === 'num') {
      consume();
      return { type: 'literal', value: Number(t.value) };
    }
    if (t.kind === 'str') {
      consume();
      return { type: 'literal', value: t.value };
    }
    if (t.kind === 'col_ref') {
      consume();
      return { type: 'column', name: t.value };
    }
    if (t.kind === 'lparen') {
      consume();
      const inner = parseOr();
      if (peek().kind !== 'rparen') {
        throw new Error('缺少右括号 )');
      }
      consume();
      return inner;
    }
    if (t.kind === 'ident') {
      consume();
      const upper = t.value.toUpperCase();
      if (peek().kind === 'lparen') {
        consume(); // '('
        if (!ALLOWED_SAFE_FUNCTIONS.has(upper)) {
          throw new Error(`不支持的公式函数: ${t.value}`);
        }
        const args: FormulaAstNode[] = [];
        if (peek().kind !== 'rparen') {
          args.push(parseOr());
          while (peek().kind === 'comma') {
            consume();
            args.push(parseOr());
          }
        }
        if (peek().kind !== 'rparen') {
          throw new Error(`函数 ${t.value} 缺少闭合括号 )`);
        }
        consume();
        return { type: 'call', fnName: upper, args };
      }
      if (upper === 'TRUE') return { type: 'literal', value: true };
      if (upper === 'FALSE') return { type: 'literal', value: false };
      if (upper === 'NULL') return { type: 'literal', value: null };
      return { type: 'column', name: t.value };
    }
    throw new Error(`意外的公式符号: ${t.value || t.kind}`);
  };

  const root = parseOr();
  if (peek().kind !== 'eof') {
    throw new Error(`公式末尾存在多余内容: ${peek().value}`);
  }
  return root;
}

function toNumOrNull(v: FormulaValue): number | null {
  if (v === null || v === undefined) return null;
  if (typeof v === 'number') return Number.isFinite(v) ? v : null;
  if (typeof v === 'boolean') return v ? 1 : 0;
  const trimmed = v.trim();
  if (!trimmed) return null;
  const n = Number(trimmed);
  return Number.isFinite(n) ? n : null;
}

function toTruthy(v: FormulaValue): boolean {
  if (v === null || v === undefined) return false;
  if (typeof v === 'boolean') return v;
  if (typeof v === 'number') return v !== 0 && !Number.isNaN(v);
  const low = v.trim().toLowerCase();
  return low.length > 0 && low !== 'false' && low !== '0';
}

function evalAstNode(node: FormulaAstNode, row: Record<string, unknown>): FormulaValue {
  switch (node.type) {
    case 'literal':
      return node.value;
    case 'column': {
      if (Object.prototype.hasOwnProperty.call(row, node.name)) {
        const raw = row[node.name];
        if (raw === null || raw === undefined) return null;
        if (typeof raw === 'number' || typeof raw === 'boolean' || typeof raw === 'string') {
          return raw;
        }
        return JSON.stringify(raw);
      }
      const lower = node.name.toLowerCase();
      for (const [k, raw] of Object.entries(row)) {
        if (k.toLowerCase() === lower) {
          if (raw === null || raw === undefined) return null;
          if (typeof raw === 'number' || typeof raw === 'boolean' || typeof raw === 'string') {
            return raw;
          }
          return JSON.stringify(raw);
        }
      }
      return null;
    }
    case 'unary': {
      const val = evalAstNode(node.arg, row);
      if (node.op === 'NOT') return !toTruthy(val);
      const n = toNumOrNull(val);
      if (n === null) return null;
      return node.op === '-' ? -n : n;
    }
    case 'binary': {
      const op = node.op;
      if (op === 'AND') {
        return toTruthy(evalAstNode(node.left, row)) && toTruthy(evalAstNode(node.right, row));
      }
      if (op === 'OR') {
        return toTruthy(evalAstNode(node.left, row)) || toTruthy(evalAstNode(node.right, row));
      }
      const l = evalAstNode(node.left, row);
      const r = evalAstNode(node.right, row);
      if (op === '||') {
        if (typeof l === 'boolean' && typeof r === 'boolean') return l || r;
        return `${l ?? ''}${r ?? ''}`;
      }
      if (op === '=' || op === '==') return l === r || String(l ?? '') === String(r ?? '') && (l !== null) === (r !== null);
      if (op === '!=' || op === '<>') return !(l === r);
      if (op === '<' || op === '<=' || op === '>' || op === '>=') {
        if (l === null || r === null) return false;
        const ln = toNumOrNull(l);
        const rn = toNumOrNull(r);
        if (ln !== null && rn !== null) {
          if (op === '<') return ln < rn;
          if (op === '<=') return ln <= rn;
          if (op === '>') return ln > rn;
          return ln >= rn;
        }
        const ls = String(l);
        const rs = String(r);
        if (op === '<') return ls < rs;
        if (op === '<=') return ls <= rs;
        if (op === '>') return ls > rs;
        return ls >= rs;
      }
      if (op === '+') {
        const ln = toNumOrNull(l);
        const rn = toNumOrNull(r);
        if (ln !== null && rn !== null) return ln + rn;
        if (typeof l === 'string' || typeof r === 'string') {
          if (l === null || r === null) return null;
          return `${l}${r}`;
        }
        return null;
      }
      const ln = toNumOrNull(l);
      const rn = toNumOrNull(r);
      if (ln === null || rn === null) return null;
      if (op === '-') return ln - rn;
      if (op === '*') return ln * rn;
      if (op === '/') return rn === 0 ? null : ln / rn;
      if (op === '%') return rn === 0 ? null : ln % rn;
      return null;
    }
    case 'call': {
      const fn = node.fnName;
      if (fn === 'IF' || fn === 'IFF') {
        const cond = toTruthy(evalAstNode(node.args[0] ?? { type: 'literal', value: false }, row));
        return cond
          ? evalAstNode(node.args[1] ?? { type: 'literal', value: null }, row)
          : evalAstNode(node.args[2] ?? { type: 'literal', value: null }, row);
      }
      const vals = node.args.map((a) => evalAstNode(a, row));
      if (fn === 'COALESCE' || fn === 'IFNULL') {
        for (const v of vals) {
          if (v !== null && v !== undefined) return v;
        }
        return null;
      }
      if (fn === 'NULLIF') {
        return vals[0] === vals[1] ? null : (vals[0] ?? null);
      }
      if (fn === 'CONCAT') {
        return vals.map((v) => (v === null ? '' : String(v))).join('');
      }
      if (fn === 'UPPER') return vals[0] === null ? null : String(vals[0]).toUpperCase();
      if (fn === 'LOWER') return vals[0] === null ? null : String(vals[0]).toLowerCase();
      if (fn === 'TRIM') return vals[0] === null ? null : String(vals[0]).trim();
      if (fn === 'LEN' || fn === 'LENGTH') return vals[0] === null ? null : String(vals[0]).length;
      if (fn === 'SUBSTR') {
        if (vals[0] === null) return null;
        const s = String(vals[0]);
        const start = Math.max(0, (toNumOrNull(vals[1] ?? 1) ?? 1) - 1);
        const len = vals[2] !== undefined ? (toNumOrNull(vals[2]) ?? s.length) : s.length;
        return s.slice(start, start + Math.max(0, len));
      }
      const n0 = toNumOrNull(vals[0] ?? null);
      if (n0 === null) return null;
      if (fn === 'ABS') return Math.abs(n0);
      if (fn === 'CEIL' || fn === 'CEILING') return Math.ceil(n0);
      if (fn === 'FLOOR') return Math.floor(n0);
      if (fn === 'SQRT') return n0 < 0 ? null : Math.sqrt(n0);
      if (fn === 'ROUND') {
        const digits = Math.max(0, Math.min(10, Math.trunc(toNumOrNull(vals[1] ?? 0) ?? 0)));
        const factor = 10 ** digits;
        return Math.round(n0 * factor) / factor;
      }
      if (fn === 'POW') {
        const exp = toNumOrNull(vals[1] ?? 1) ?? 1;
        return n0 ** exp;
      }
      if (fn === 'MIN' || fn === 'MAX') {
        const nums = vals.map(toNumOrNull).filter((x): x is number => x !== null);
        if (nums.length === 0) return null;
        return fn === 'MIN' ? Math.min(...nums) : Math.max(...nums);
      }
      return null;
    }
  }
}

export function validateSafeFormulaExpression(expression: string): {
  valid: boolean;
  error?: string;
} {
  const trimmed = expression.trim();
  if (!trimmed) {
    return { valid: false, error: '计算公式不能为空' };
  }
  try {
    parseSafeFormulaAst(trimmed);
    return { valid: true };
  } catch (err) {
    return { valid: false, error: err instanceof Error ? err.message : String(err) };
  }
}

export function evaluateSafeRowFormula(
  expression: string,
  row: Record<string, unknown>,
  precision?: number,
): FormulaValue {
  const trimmed = expression.trim();
  if (!trimmed) return null;
  try {
    const ast = parseSafeFormulaAst(trimmed);
    const raw = evalAstNode(ast, row);
    if (typeof raw === 'number') {
      if (!Number.isFinite(raw)) return null;
      if (typeof precision === 'number' && precision >= 0 && precision <= 10) {
        const factor = 10 ** Math.trunc(precision);
        return Math.round(raw * factor) / factor;
      }
      return Number(raw.toFixed(6));
    }
    return raw;
  } catch {
    return null;
  }
}

export function computeVirtualFormulaColumnValues(
  rows: ReadonlyArray<Record<string, unknown>>,
  defs: ReadonlyArray<VirtualFormulaColumnDef>,
): Array<Record<string, FormulaValue>> {
  const compiled = defs
    .map((def) => {
      try {
        return { def, ast: parseSafeFormulaAst(def.expression.trim()) };
      } catch {
        return { def, ast: null };
      }
    })
    .filter((item) => item.def.name.trim().length > 0);

  return rows.map((row) => {
    const computedRow: Record<string, FormulaValue> = {};
    const workingContext: Record<string, unknown> = { ...row };
    for (const { def, ast } of compiled) {
      let val: FormulaValue = null;
      if (ast) {
        const raw = evalAstNode(ast, workingContext);
        if (typeof raw === 'number') {
          if (Number.isFinite(raw)) {
            const p = typeof def.precision === 'number' ? Math.max(0, Math.min(10, def.precision)) : 4;
            val = Number(raw.toFixed(p));
          }
        } else {
          val = raw;
        }
      }
      computedRow[def.name] = val;
      workingContext[def.name] = val;
    }
    return computedRow;
  });
}

// ============================================================================
// 5. Clipboard TSV/Excel Multi-Row INSERT & Dialect-Aware UPSERT SQL Builder
//    + Local Direct Data File (.parquet/.csv/.xlsx/.ndjson) SQL Helper
// ============================================================================

function splitCsvOrTsvLine(line: string, delimiter: string): string[] {
  const cells: string[] = [];
  let cur = '';
  let inQuotes = false;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (ch === '"') {
      if (inQuotes && line[i + 1] === '"') {
        cur += '"';
        i += 1;
      } else {
        inQuotes = !inQuotes;
      }
    } else if (ch === delimiter && !inQuotes) {
      cells.push(cur);
      cur = '';
    } else {
      cur += ch;
    }
  }
  cells.push(cur);
  return cells;
}

function normalizeClipboardCell(raw: string): string | null {
  const trimmed = raw.trim();
  if (trimmed === 'NULL' || trimmed === '<NULL>' || trimmed === '\\N' || trimmed === '(null)') {
    return null;
  }
  return raw;
}

export function parseClipboardTabularRows(
  rawText: string,
  targetColumns: ReadonlyArray<string> = [],
): {
  format: 'tsv' | 'csv' | 'json';
  columns: string[];
  rows: Array<Record<string, unknown>>;
  usedHeaderRow: boolean;
} {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return { format: 'tsv', columns: [...targetColumns], rows: [], usedHeaderRow: false };
  }

  if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
    try {
      const parsed = JSON.parse(trimmed);
      if (Array.isArray(parsed) && parsed.length > 0 && typeof parsed[0] === 'object' && parsed[0] !== null) {
        const cols =
          targetColumns.length > 0
            ? [...targetColumns]
            : Array.from(
                new Set(parsed.flatMap((r) => (r && typeof r === 'object' ? Object.keys(r) : []))),
              );
        return {
          format: 'json',
          columns: cols,
          rows: parsed as Array<Record<string, unknown>>,
          usedHeaderRow: true,
        };
      }
    } catch {
      // Fall through to TSV/CSV
    }
  }

  const lines = rawText
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .split('\n')
    .filter((ln) => ln.trim().length > 0);
  if (lines.length === 0) {
    return { format: 'tsv', columns: [...targetColumns], rows: [], usedHeaderRow: false };
  }

  const isTsv = lines[0].includes('\t');
  const delimiter = isTsv ? '\t' : ',';
  const matrix = lines.map((ln) => splitCsvOrTsvLine(ln, delimiter));
  const firstRow = matrix[0].map((c) => c.trim());

  const targetLowerMap = new Map(targetColumns.map((c) => [c.toLowerCase(), c]));
  let usedHeaderRow = false;
  let columns: string[] = [];

  if (targetColumns.length > 0) {
    const matchCount = firstRow.filter((h) => targetLowerMap.has(h.toLowerCase())).length;
    if (matrix.length >= 2 && matchCount >= Math.max(1, Math.ceil(firstRow.length * 0.5))) {
      usedHeaderRow = true;
      columns = firstRow.map((h, idx) => targetLowerMap.get(h.toLowerCase()) || h || `col_${idx + 1}`);
    } else {
      columns = targetColumns.slice(0, Math.max(firstRow.length, targetColumns.length));
    }
  } else if (matrix.length >= 2 && firstRow.every((h) => /^[A-Za-z_\u0080-\uFFFF]/.test(h))) {
    usedHeaderRow = true;
    columns = firstRow;
  } else {
    columns = firstRow.map((_, idx) => `col_${idx + 1}`);
  }

  const dataRows = usedHeaderRow ? matrix.slice(1) : matrix;
  const rows: Array<Record<string, unknown>> = dataRows.map((cells) => {
    const rec: Record<string, unknown> = {};
    columns.forEach((col, idx) => {
      const cell = idx < cells.length ? cells[idx] : '';
      rec[col] = normalizeClipboardCell(cell);
    });
    return rec;
  });

  return {
    format: isTsv ? 'tsv' : 'csv',
    columns,
    rows,
    usedHeaderRow,
  };
}

function quoteDialectIdent(ident: string, dialect: string): string {
  const clean = stripIdentQuotes(ident);
  if (!clean) return 'col';
  if (clean.includes('.')) {
    return clean
      .split('.')
      .map((part) => quoteDialectIdent(part, dialect))
      .join('.');
  }
  const d = dialect.toLowerCase();
  if (d.includes('mysql') || d.includes('tidb') || d.includes('mariadb') || d.includes('doris') || d.includes('clickhouse')) {
    return `\`${clean.replace(/`/g, '``')}\``;
  }
  if (d.includes('mssql') || d.includes('sqlserver')) {
    return `[${clean.replace(/\]/g, ']]')}]`;
  }
  return `"${clean.replace(/"/g, '""')}"`;
}

function formatSqlCellLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'NULL';
  if (typeof val === 'boolean') return val ? 'TRUE' : 'FALSE';
  if (typeof val === 'string') {
    const trimmed = val.trim();
    if (trimmed === 'NULL' || trimmed === '<NULL>') return 'NULL';
    if (/^-?\d+(?:\.\d+)?$/.test(trimmed) && !(trimmed.length > 1 && trimmed.startsWith('0') && !trimmed.startsWith('0.'))) {
      // Preserve long snowflake IDs (>=16 digits) as strings if needed, safe numeric for <=15 digits
      if (trimmed.replace(/^-/, '').replace(/\..*$/, '').length <= 15) {
        return trimmed;
      }
    }
    return `'${val.replace(/'/g, "''")}'`;
  }
  return `'${JSON.stringify(val).replace(/'/g, "''")}'`;
}

export interface ClipboardInsertUpsertOptions {
  rawText?: string;
  rows?: ReadonlyArray<Record<string, unknown>>;
  tableName: string;
  dialect: string;
  mode: 'insert' | 'upsert';
  columns?: ReadonlyArray<string>;
  conflictColumns?: ReadonlyArray<string>;
  updateColumns?: ReadonlyArray<string>;
  batchSize?: number;
}

export interface ClipboardInsertUpsertResult {
  sql: string;
  statements: string[];
  rowCount: number;
  columns: string[];
  dialectClause: 'INSERT' | 'ON DUPLICATE KEY UPDATE' | 'ON CONFLICT DO UPDATE' | 'ON CONFLICT DO NOTHING' | 'MERGE';
}

/**
 * Builds multi-row `INSERT` or dialect-aware `UPSERT` SQL from clipboard TSV/CSV/JSON or row objects:
 * - MySQL / TiDB / MariaDB / Doris -> `ON DUPLICATE KEY UPDATE`
 * - PostgreSQL / SQLite / DuckDB / Kingbase -> `ON CONFLICT (...) DO UPDATE SET`
 * - Oracle / SQL Server / Dameng / DB2 -> `MERGE INTO ... USING ... WHEN MATCHED / NOT MATCHED`
 */
export function buildClipboardInsertOrUpsertSql(
  opts: ClipboardInsertUpsertOptions,
): ClipboardInsertUpsertResult {
  const parsed = opts.rows
    ? {
        columns:
          opts.columns && opts.columns.length > 0
            ? [...opts.columns]
            : Object.keys(opts.rows[0] ?? {}),
        rows: [...opts.rows],
      }
    : parseClipboardTabularRows(opts.rawText ?? '', opts.columns ?? []);

  const cols = parsed.columns.filter((c) => c.trim().length > 0);
  const rows = parsed.rows;
  const dialect = (opts.dialect || 'mysql').toLowerCase();
  const tableIdent = quoteDialectIdent(opts.tableName.trim() || 'target_table', dialect);
  const batchSize = Math.max(1, Math.min(1000, opts.batchSize ?? 200));

  if (cols.length === 0 || rows.length === 0) {
    return {
      sql: '',
      statements: [],
      rowCount: 0,
      columns: cols,
      dialectClause: 'INSERT',
    };
  }

  const keyCols =
    opts.conflictColumns && opts.conflictColumns.length > 0
      ? opts.conflictColumns.filter((k) => cols.includes(k))
      : [cols[0]];
  const effectiveKeys = keyCols.length > 0 ? keyCols : [cols[0]];
  const keySet = new Set(effectiveKeys.map((k) => k.toLowerCase()));
  const updCols =
    opts.updateColumns && opts.updateColumns.length > 0
      ? opts.updateColumns.filter((u) => cols.includes(u))
      : cols.filter((c) => !keySet.has(c.toLowerCase()));

  const isMergeDialect =
    dialect.includes('oracle') ||
    dialect.includes('mssql') ||
    dialect.includes('sqlserver') ||
    dialect.includes('dameng') ||
    dialect === 'dm' ||
    dialect.includes('db2');

  const isMySqlFamily =
    dialect.includes('mysql') ||
    dialect.includes('tidb') ||
    dialect.includes('mariadb') ||
    dialect.includes('doris') ||
    dialect.includes('starrocks') ||
    dialect.includes('oceanbase');

  if (opts.mode === 'upsert' && isMergeDialect) {
    const isOracleLike =
      dialect.includes('oracle') || dialect.includes('dameng') || dialect === 'dm';
    const statements: string[] = [];

    for (let start = 0; start < rows.length; start += batchSize) {
      const chunk = rows.slice(start, start + batchSize);
      let sourceSubquery = '';
      if (isOracleLike) {
        const selects = chunk.map(
          (r) =>
            `SELECT ${cols
              .map((c) => `${formatSqlCellLiteral(r[c])} AS ${quoteDialectIdent(c, dialect)}`)
              .join(', ')} FROM DUAL`,
        );
        sourceSubquery = `(\n  ${selects.join('\n  UNION ALL\n  ')}\n) src`;
      } else {
        const tuples = chunk.map(
          (r) => `(${cols.map((c) => formatSqlCellLiteral(r[c])).join(', ')})`,
        );
        const colList = cols.map((c) => quoteDialectIdent(c, dialect)).join(', ');
        sourceSubquery = `(\n  VALUES\n    ${tuples.join(',\n    ')}\n) AS src (${colList})`;
      }

      const onCond = effectiveKeys
        .map((k) => {
          const qk = quoteDialectIdent(k, dialect);
          return `tgt.${qk} = src.${qk}`;
        })
        .join(' AND ');

      const matchedClause =
        updCols.length > 0
          ? `\nWHEN MATCHED THEN\n  UPDATE SET ${updCols
              .map((u) => {
                const qu = quoteDialectIdent(u, dialect);
                return `tgt.${qu} = src.${qu}`;
              })
              .join(', ')}`
          : '';

      const insertCols = cols.map((c) => quoteDialectIdent(c, dialect)).join(', ');
      const insertVals = cols.map((c) => `src.${quoteDialectIdent(c, dialect)}`).join(', ');
      const stmt = `MERGE INTO ${tableIdent} tgt\nUSING ${sourceSubquery}\nON (${onCond})${matchedClause}\nWHEN NOT MATCHED THEN\n  INSERT (${insertCols})\n  VALUES (${insertVals});`;
      statements.push(stmt);
    }

    return {
      sql: statements.join('\n\n'),
      statements,
      rowCount: rows.length,
      columns: cols,
      dialectClause: 'MERGE',
    };
  }

  // Standard multi-row INSERT / MySQL ON DUPLICATE KEY UPDATE / PG-SQLite ON CONFLICT
  const quotedCols = cols.map((c) => quoteDialectIdent(c, dialect)).join(', ');
  const statements: string[] = [];
  let dialectClause: ClipboardInsertUpsertResult['dialectClause'] = 'INSERT';

  for (let start = 0; start < rows.length; start += batchSize) {
    const chunk = rows.slice(start, start + batchSize);
    const valuesBlock = chunk
      .map((r) => `  (${cols.map((c) => formatSqlCellLiteral(r[c])).join(', ')})`)
      .join(',\n');

    let suffix = '';
    if (opts.mode === 'upsert') {
      if (isMySqlFamily) {
        dialectClause = 'ON DUPLICATE KEY UPDATE';
        const targetUpd = updCols.length > 0 ? updCols : effectiveKeys;
        const assignments = targetUpd
          .map((u) => {
            const qu = quoteDialectIdent(u, dialect);
            return `${qu} = VALUES(${qu})`;
          })
          .join(', ');
        suffix = `\nON DUPLICATE KEY UPDATE\n  ${assignments}`;
      } else {
        const conflictList = effectiveKeys.map((k) => quoteDialectIdent(k, dialect)).join(', ');
        if (updCols.length > 0) {
          dialectClause = 'ON CONFLICT DO UPDATE';
          const assignments = updCols
            .map((u) => {
              const qu = quoteDialectIdent(u, dialect);
              return `${qu} = EXCLUDED.${qu}`;
            })
            .join(', ');
          suffix = `\nON CONFLICT (${conflictList}) DO UPDATE SET\n  ${assignments}`;
        } else {
          dialectClause = 'ON CONFLICT DO NOTHING';
          suffix = `\nON CONFLICT (${conflictList}) DO NOTHING`;
        }
      }
    }

    statements.push(`INSERT INTO ${tableIdent} (${quotedCols})\nVALUES\n${valuesBlock}${suffix};`);
  }

  return {
    sql: statements.join('\n\n'),
    statements,
    rowCount: rows.length,
    columns: cols,
    dialectClause,
  };
}

export function isDirectQueryableDataFile(filePath: string): boolean {
  return /\.(?:parquet|csv|tsv|xlsx|ndjson|jsonl)$/i.test(filePath.trim());
}

export function buildDirectFileQuerySql(
  filePath: string,
  limit = 200,
): { format: 'parquet' | 'csv' | 'xlsx' | 'ndjson'; sql: string } {
  const normalized = filePath.trim().replace(/\\/g, '/').replace(/'/g, "''");
  const low = normalized.toLowerCase();
  const safeLimit = Math.max(1, Math.trunc(limit));

  if (low.endsWith('.parquet')) {
    return {
      format: 'parquet',
      sql: `-- 本地数据文件直查 (Parquet)\nSELECT *\nFROM read_parquet('${normalized}')\nLIMIT ${safeLimit};`,
    };
  }
  if (low.endsWith('.xlsx')) {
    return {
      format: 'xlsx',
      sql: `-- 本地数据文件直查 (Excel 工作簿)\nSELECT *\nFROM st_read('${normalized}')\nLIMIT ${safeLimit};`,
    };
  }
  if (low.endsWith('.ndjson') || low.endsWith('.jsonl')) {
    return {
      format: 'ndjson',
      sql: `-- 本地数据文件直查 (NDJSON / JSON Lines)\nSELECT *\nFROM read_json_auto('${normalized}')\nLIMIT ${safeLimit};`,
    };
  }
  return {
    format: 'csv',
    sql: `-- 本地数据文件直查 (CSV / TSV)\nSELECT *\nFROM read_csv_auto('${normalized}', header = true)\nLIMIT ${safeLimit};`,
  };
}
