/**
 * SQL Parameter Placeholder Parser, Formatter, Preview & History Store.
 *
 * Pure TypeScript module with zero external dependencies so it runs directly
 * under both Vite/browser runtimes and Node 24 native test runner.
 */

export type SqlParamSyntax = 'colon' | 'mybatis' | 'dollar' | 'positional';

export type SqlParamValueType = 'string' | 'number' | 'boolean' | 'null' | 'raw';

export interface SqlParamOccurrence {
  from: number;
  to: number;
  raw: string;
  syntax: SqlParamSyntax;
}

export interface SqlParameterDescriptor {
  /** Unique binding key (e.g. `userId`, or `?1`, `?2` for positional `?`). */
  key: string;
  /** Display name (e.g. `userId`, or `参数 #1`). */
  name: string;
  /** Placeholder syntax kind. */
  syntax: SqlParamSyntax;
  /** Suggested default value type inferred from syntax & surrounding SQL. */
  defaultType: SqlParamValueType;
  /** 1-based positional index for `?` parameters, null for named parameters. */
  position: number | null;
  /** All occurrences of this parameter in document order. */
  occurrences: SqlParamOccurrence[];
}

export interface SqlParamBindingValue {
  value: string;
  type: SqlParamValueType;
}

export interface SqlParamHistoryEntry {
  value: string;
  type: SqlParamValueType;
  updatedAt: number;
  recentValues: string[];
}

export interface SqlParamSubstitutionResult {
  sql: string;
  missingKeys: string[];
  errors: Record<string, string>;
  replacedCount: number;
  parameters: SqlParameterDescriptor[];
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

export const SQL_PARAM_HISTORY_STORAGE_KEY = 'pacer.sqlParamHistory.v1';

const MAX_RECENT_VALUES_PER_PARAM = 6;
const MAX_STORED_PARAMS = 200;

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

function isParamIdentStart(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c >= 0x80;
}

function isParamIdentPart(ch: string): boolean {
  if (!ch) return false;
  const c = ch.charCodeAt(0);
  return (
    (c >= 65 && c <= 90) ||
    (c >= 97 && c <= 122) ||
    (c >= 48 && c <= 57) ||
    c === 95 ||
    c >= 0x80
  );
}

function isWordChar(ch: string): boolean {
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

function inferDefaultParamType(
  sql: string,
  from: number,
  name: string,
  syntax: SqlParamSyntax,
): SqlParamValueType {
  if (syntax === 'dollar') return 'raw';

  const before = sql.slice(Math.max(0, from - 40), from);
  if (/\b(?:limit|offset|top|fetch\s+(?:first|next))\s*(?:[0-9]+\s*,\s*)?$/i.test(before)) {
    return 'number';
  }
  const lowName = name.toLowerCase();
  if (
    /^(?:limit|offset|page|page_?size|top_?n|count|age|year|month|day|port|amount|price|qty|quantity)$/.test(
      lowName,
    ) ||
    /(?:_id|_count|_num|_size|_limit|_offset|Id|Count|Num|Size)$/.test(name)
  ) {
    return 'number';
  }
  if (/^(?:is_|has_|enabled|active|deleted|flag)/.test(lowName)) {
    return 'boolean';
  }
  return 'string';
}

/**
 * Parses SQL parameter placeholders (`:name`, `#{name}`, `${name}`, `?`) while
 * strictly skipping string literals, quoted identifiers, dollar-quoted blocks,
 * Oracle q-quotes, and `--` / `#` / `/* *\/` comments.
 */
export function parseSqlParameters(
  sql: string,
  options: { engineKey?: string } = {},
): SqlParameterDescriptor[] {
  if (!sql) return [];
  const backslashEscapes = usesBackslashEscapes(options.engineKey);
  const n = sql.length;
  let i = 0;

  const byKey = new Map<string, SqlParameterDescriptor>();
  const ordered: SqlParameterDescriptor[] = [];
  let positionalSeq = 0;

  const recordParam = (
    key: string,
    name: string,
    syntax: SqlParamSyntax,
    from: number,
    to: number,
    raw: string,
    position: number | null,
  ) => {
    const existing = byKey.get(key);
    if (existing) {
      existing.occurrences.push({ from, to, raw, syntax });
      return;
    }
    const desc: SqlParameterDescriptor = {
      key,
      name,
      syntax,
      defaultType: inferDefaultParamType(sql, from, name, syntax),
      position,
      occurrences: [{ from, to, raw, syntax }],
    };
    byKey.set(key, desc);
    ordered.push(desc);
  };

  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';

    // 1. Line comment `-- ...`
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // 2. Block comment `/* ... */`
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      continue;
    }

    // 3. MyBatis parameter `#{name}` (MUST be checked before MySQL `#` line comment!)
    if (ch === '#' && next === '{') {
      const closeIdx = sql.indexOf('}', i + 2);
      if (closeIdx > i + 2) {
        const inner = sql.slice(i + 2, closeIdx).trim();
        // Support MyBatis extras like `#{userId, jdbcType=BIGINT}`
        const mainPart = inner.split(',')[0]?.trim() ?? '';
        if (mainPart && !/\s/.test(mainPart)) {
          const raw = sql.slice(i, closeIdx + 1);
          recordParam(mainPart, mainPart, 'mybatis', i, closeIdx + 1, raw, null);
          i = closeIdx + 1;
          continue;
        }
      }
      i += 2;
      continue;
    }

    // 4. MySQL `#` line comment (skip PG JSON operators `#>`, `#>>`, `#-`)
    if (ch === '#' && next !== '>' && next !== '-') {
      i += 1;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }

    // 5. Oracle q-quote literal `q'[...]'`
    if (
      (ch === 'q' || ch === 'Q') &&
      next === "'" &&
      i + 2 < n &&
      (i === 0 || !isWordChar(sql[i - 1]))
    ) {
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
      continue;
    }

    // 6. Prefixed string literal `N'...'`, `E'...'`, `X'...'`, `B'...'`
    if (
      (ch === 'N' ||
        ch === 'n' ||
        ch === 'E' ||
        ch === 'e' ||
        ch === 'X' ||
        ch === 'x' ||
        ch === 'B' ||
        ch === 'b') &&
      next === "'" &&
      (i === 0 || !isWordChar(sql[i - 1]))
    ) {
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
      continue;
    }

    // 7. Single-quoted string `'...'`
    if (ch === "'") {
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
      continue;
    }

    // 8. Double-quoted string / identifier `"..."`
    if (ch === '"') {
      i += 1;
      while (i < n) {
        if (backslashEscapes && sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === '"') {
          if (sql[i + 1] === '"') {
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

    // 9. Backtick identifier `` `...` ``
    if (ch === '`') {
      i += 1;
      while (i < n) {
        if (sql[i] === '`') {
          if (sql[i + 1] === '`') {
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

    // 10. SQL Server bracket identifier `[...]`
    if (ch === '[') {
      const closeBracket = sql.indexOf(']', i + 1);
      if (closeBracket > i) {
        let j = i + 1;
        while (j < n) {
          if (sql[j] === ']') {
            if (sql[j + 1] === ']') {
              j += 2;
              continue;
            }
            j += 1;
            break;
          }
          j += 1;
        }
        i = j;
        continue;
      }
    }

    // 11. Template parameter `${name}` vs PostgreSQL dollar-quoted string `$$...$$` / `$tag$...$tag$`
    if (ch === '$') {
      if (next === '{') {
        const closeIdx = sql.indexOf('}', i + 2);
        if (closeIdx > i + 2) {
          const inner = sql.slice(i + 2, closeIdx).trim();
          const mainPart = inner.split(',')[0]?.trim() ?? '';
          if (mainPart && !/\s/.test(mainPart)) {
            const raw = sql.slice(i, closeIdx + 1);
            recordParam(mainPart, mainPart, 'dollar', i, closeIdx + 1, raw, null);
            i = closeIdx + 1;
            continue;
          }
        }
        i += 2;
        continue;
      }
      const dollarTag = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(
        sql.slice(i, Math.min(n, i + 64)),
      );
      if (dollarTag) {
        const tag = dollarTag[0];
        i += tag.length;
        const endIdx = sql.indexOf(tag, i);
        i = endIdx >= 0 ? endIdx + tag.length : n;
        continue;
      }
      i += 1;
      continue;
    }

    // 12. Named colon parameter `:name` (skip `::type` cast and `:=` assignment)
    if (ch === ':') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (prev !== ':' && next !== ':' && next !== '=' && isParamIdentStart(next)) {
        let j = i + 2;
        while (j < n && isParamIdentPart(sql[j])) j += 1;
        const name = sql.slice(i + 1, j);
        const raw = sql.slice(i, j);
        recordParam(name, name, 'colon', i, j, raw, null);
        i = j;
        continue;
      }
      // Consume `::` together so the second `:` is never misread as `:type`
      if (next === ':') {
        i += 2;
        continue;
      }
      i += 1;
      continue;
    }

    // 13. Positional parameter `?` (skip PG JSONB `?|` and `?&` operators)
    if (ch === '?') {
      if (next === '|' || next === '&') {
        i += 2;
        continue;
      }
      positionalSeq += 1;
      const key = `?${positionalSeq}`;
      recordParam(key, `参数 #${positionalSeq}`, 'positional', i, i + 1, '?', positionalSeq);
      i += 1;
      continue;
    }

    i += 1;
  }

  return ordered;
}

export function hasSqlParameters(sql: string, options: { engineKey?: string } = {}): boolean {
  return parseSqlParameters(sql, options).length > 0;
}

/**
 * Safely formats a parameter binding value into a SQL literal according to its type and dialect.
 */
export function formatSqlParamValue(
  value: string,
  type: SqlParamValueType,
  engineKey?: string,
): { literal: string; error?: string } {
  if (type === 'null') {
    return { literal: 'NULL' };
  }

  if (type === 'boolean') {
    const norm = value.trim().toLowerCase();
    if (!norm || norm === 'true' || norm === '1' || norm === 'yes' || norm === 'on') {
      return { literal: 'TRUE' };
    }
    if (norm === 'false' || norm === '0' || norm === 'no' || norm === 'off') {
      return { literal: 'FALSE' };
    }
    return { literal: 'FALSE', error: `布尔值仅支持 true / false / 1 / 0，当前输入：${value}` };
  }

  if (type === 'number') {
    const trimmed = value.trim();
    if (!trimmed) {
      return { literal: '0', error: '请输入有效数字' };
    }
    if (!/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(trimmed)) {
      return { literal: trimmed, error: `无效数值格式：${trimmed}` };
    }
    return { literal: trimmed };
  }

  if (type === 'raw') {
    return { literal: value };
  }

  // type === 'string'
  const bs = usesBackslashEscapes(engineKey);
  let escaped = value;
  if (bs) {
    escaped = escaped.replace(/\\/g, '\\\\');
  }
  escaped = escaped.replace(/'/g, "''");
  return { literal: `'${escaped}'` };
}

/**
 * Substitutes all parsed SQL parameters with their formatted values (right-to-left)
 * and returns a safe executable SQL preview along with missing/error diagnostics.
 */
export function applySqlParameters(
  sql: string,
  values: Record<string, SqlParamBindingValue | undefined>,
  options: { engineKey?: string } = {},
): SqlParamSubstitutionResult {
  const parameters = parseSqlParameters(sql, options);
  if (parameters.length === 0) {
    return {
      sql,
      missingKeys: [],
      errors: {},
      replacedCount: 0,
      parameters: [],
    };
  }

  const missingKeys: string[] = [];
  const errors: Record<string, string> = {};
  const resolvedLiterals = new Map<string, string>();

  for (const param of parameters) {
    const binding = values[param.key];
    if (!binding) {
      missingKeys.push(param.key);
      continue;
    }
    if (binding.type !== 'null' && binding.type !== 'boolean' && binding.value === '') {
      if (binding.type === 'number' || binding.type === 'raw') {
        missingKeys.push(param.key);
        continue;
      }
    }
    const formatted = formatSqlParamValue(binding.value, binding.type, options.engineKey);
    if (formatted.error) {
      errors[param.key] = formatted.error;
    }
    resolvedLiterals.set(param.key, formatted.literal);
  }

  // Flatten all occurrences with their replacement text and apply right-to-left
  const replacements: Array<{ from: number; to: number; literal: string }> = [];
  for (const param of parameters) {
    const literal = resolvedLiterals.get(param.key);
    if (literal === undefined) continue;
    for (const occ of param.occurrences) {
      replacements.push({ from: occ.from, to: occ.to, literal });
    }
  }

  replacements.sort((a, b) => b.from - a.from);
  let out = sql;
  for (const r of replacements) {
    out = out.slice(0, r.from) + r.literal + out.slice(r.to);
  }

  return {
    sql: out,
    missingKeys,
    errors,
    replacedCount: replacements.length,
    parameters,
  };
}

function resolveDefaultStorage(explicit?: StorageLike | null): StorageLike | null {
  if (explicit !== undefined) return explicit;
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch {
    // Ignore restricted storage access
  }
  return null;
}

export function loadParamHistory(
  storage?: StorageLike | null,
): Record<string, SqlParamHistoryEntry> {
  const store = resolveDefaultStorage(storage);
  if (!store) return {};
  try {
    const raw = store.getItem(SQL_PARAM_HISTORY_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    if (!parsed || typeof parsed !== 'object') return {};
    const result: Record<string, SqlParamHistoryEntry> = {};
    for (const [k, v] of Object.entries(parsed)) {
      if (!v || typeof v !== 'object') continue;
      const obj = v as Partial<SqlParamHistoryEntry>;
      const type: SqlParamValueType =
        obj.type === 'string' ||
        obj.type === 'number' ||
        obj.type === 'boolean' ||
        obj.type === 'null' ||
        obj.type === 'raw'
          ? obj.type
          : 'string';
      result[k] = {
        value: typeof obj.value === 'string' ? obj.value : '',
        type,
        updatedAt: typeof obj.updatedAt === 'number' ? obj.updatedAt : 0,
        recentValues: Array.isArray(obj.recentValues)
          ? obj.recentValues.filter((x): x is string => typeof x === 'string').slice(0, MAX_RECENT_VALUES_PER_PARAM)
          : [],
      };
    }
    return result;
  } catch {
    return {};
  }
}

export function getRememberedParamValue(
  paramKey: string,
  storage?: StorageLike | null,
): SqlParamHistoryEntry | null {
  const history = loadParamHistory(storage);
  return history[paramKey] ?? null;
}

export function saveParamHistory(
  bindings: Record<string, SqlParamBindingValue>,
  storage?: StorageLike | null,
): void {
  const store = resolveDefaultStorage(storage);
  if (!store) return;
  const current = loadParamHistory(store);
  const now = Date.now();

  for (const [key, binding] of Object.entries(bindings)) {
    if (!key) continue;
    const prev = current[key];
    const nextRecent = prev ? [...prev.recentValues] : [];
    if (binding.type !== 'null' && binding.value.trim() !== '') {
      const idx = nextRecent.indexOf(binding.value);
      if (idx >= 0) nextRecent.splice(idx, 1);
      nextRecent.unshift(binding.value);
    }
    current[key] = {
      value: binding.value,
      type: binding.type,
      updatedAt: now,
      recentValues: nextRecent.slice(0, MAX_RECENT_VALUES_PER_PARAM),
    };
  }

  // Bound total remembered keys by most recently updated
  const keys = Object.keys(current);
  if (keys.length > MAX_STORED_PARAMS) {
    keys.sort((a, b) => (current[b]?.updatedAt ?? 0) - (current[a]?.updatedAt ?? 0));
    const trimmed: Record<string, SqlParamHistoryEntry> = {};
    for (const k of keys.slice(0, MAX_STORED_PARAMS)) {
      trimmed[k] = current[k];
    }
    try {
      store.setItem(SQL_PARAM_HISTORY_STORAGE_KEY, JSON.stringify(trimmed));
    } catch {
      // Ignore quota errors
    }
    return;
  }

  try {
    store.setItem(SQL_PARAM_HISTORY_STORAGE_KEY, JSON.stringify(current));
  } catch {
    // Ignore quota errors
  }
}

export function clearParamHistory(storage?: StorageLike | null): void {
  const store = resolveDefaultStorage(storage);
  if (!store) return;
  try {
    if (store.removeItem) {
      store.removeItem(SQL_PARAM_HISTORY_STORAGE_KEY);
    } else {
      store.setItem(SQL_PARAM_HISTORY_STORAGE_KEY, '{}');
    }
  } catch {
    // Ignore storage errors
  }
}
