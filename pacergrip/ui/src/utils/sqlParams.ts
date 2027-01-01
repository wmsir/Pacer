/**
 * SQL Parameter Placeholder Parser, Formatter, Preview, ORM Log Restorer,
 * History & Named Parameter Profile Snapshot Store.
 *
 * Pure TypeScript module with zero external dependencies so it runs directly
 * under both bundled runtimes and Node 24 native test runner.
 */

export type SqlParamSyntax =
  | 'colon'
  | 'mybatis'
  | 'dollar'
  | 'pg_positional'
  | 'mssql_at'
  | 'positional';

export type SqlParamValueType = 'string' | 'number' | 'boolean' | 'null' | 'raw' | 'list';

export interface SqlParamOccurrence {
  from: number;
  to: number;
  raw: string;
  syntax: SqlParamSyntax;
}

export interface SqlParameterDescriptor {
  /** Unique binding key (e.g. `userId`, `$1`, `@p1`, or `?1`, `?2` for positional `?`). */
  key: string;
  /** Display name (e.g. `userId`, `$1`, `@p1`, or `参数 #1`). */
  name: string;
  /** Placeholder syntax kind. */
  syntax: SqlParamSyntax;
  /** Suggested default value type inferred from syntax, jdbcType & surrounding SQL. */
  defaultType: SqlParamValueType;
  /** 1-based positional index for `?` or `$1` parameters, null for named parameters. */
  position: number | null;
  /** Optional MyBatis jdbcType hint extracted from `#{param, jdbcType=BIGINT}`. */
  jdbcType?: string | null;
  /** True when the placeholder sits directly inside an `IN (<param>)` list clause. */
  isInClause?: boolean;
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

export interface SqlParamProfileSnapshot {
  id: string;
  name: string;
  updatedAt: number;
  bindings: Record<string, SqlParamBindingValue>;
}

export interface SqlParamSubstitutionResult {
  sql: string;
  missingKeys: string[];
  errors: Record<string, string>;
  replacedCount: number;
  parameters: SqlParameterDescriptor[];
}

export interface OrmLogParamEntry {
  index: number;
  rawValue: string;
  javaType: string;
  inferredType: SqlParamValueType;
}

export interface OrmLogRestoreResult {
  matched: boolean;
  framework: 'mybatis' | 'hibernate' | 'generic' | 'unknown';
  preparingSql: string;
  parameters: OrmLogParamEntry[];
  restoredSql: string;
  warnings: string[];
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

export const SQL_PARAM_HISTORY_STORAGE_KEY = 'pacer.sqlParamHistory.v1';
export const SQL_PARAM_PROFILES_STORAGE_KEY = 'pacer.sqlParamProfiles.v1';

const MAX_RECENT_VALUES_PER_PARAM = 6;
const MAX_STORED_PARAMS = 200;
const MAX_STORED_FINGERPRINTS = 80;
const MAX_PROFILES_PER_SQL = 20;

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

function isPlaceholderInClause(sql: string, from: number, to: number): boolean {
  const before = sql.slice(Math.max(0, from - 32), from);
  const after = sql.slice(to, Math.min(sql.length, to + 16));
  return /\bIN\s*\(\s*$/i.test(before) && /^\s*\)/.test(after);
}

function inferTypeFromJdbcOrJavaType(typeHint?: string | null): SqlParamValueType | null {
  if (!typeHint) return null;
  const t = typeHint.trim().toUpperCase();
  if (!t) return null;
  if (t === 'NULL') return 'null';
  if (
    /^(?:INT|INTEGER|BIGINT|SMALLINT|TINYINT|LONG|SHORT|BYTE|DECIMAL|NUMERIC|DOUBLE|FLOAT|REAL|BIGDECIMAL|NUMBER|BIGINTEGER)$/.test(
      t,
    )
  ) {
    return 'number';
  }
  if (/^(?:BOOL|BOOLEAN|BIT)$/.test(t)) {
    return 'boolean';
  }
  if (
    /^(?:VARCHAR|NVARCHAR|CHAR|NCHAR|LONGVARCHAR|CLOB|TEXT|STRING|DATE|TIME|TIMESTAMP|LOCALDATE|LOCALDATETIME|OFFSETDATETIME|INSTANT|UUID|ENUM)$/.test(
      t,
    )
  ) {
    return 'string';
  }
  return null;
}

function inferDefaultParamType(
  sql: string,
  from: number,
  to: number,
  name: string,
  syntax: SqlParamSyntax,
  jdbcType?: string | null,
): { defaultType: SqlParamValueType; isInClause: boolean } {
  const inClause = isPlaceholderInClause(sql, from, to);
  if (inClause) {
    return { defaultType: 'list', isInClause: true };
  }
  if (syntax === 'dollar') return { defaultType: 'raw', isInClause: false };

  const fromJdbc = inferTypeFromJdbcOrJavaType(jdbcType);
  if (fromJdbc) return { defaultType: fromJdbc, isInClause: false };

  const before = sql.slice(Math.max(0, from - 40), from);
  if (/\b(?:limit|offset|top|fetch\s+(?:first|next))\s*(?:[0-9]+\s*,\s*)?$/i.test(before)) {
    return { defaultType: 'number', isInClause: false };
  }
  const lowName = name.toLowerCase();
  if (
    /^(?:limit|offset|page|page_?size|top_?n|count|age|year|month|day|port|amount|price|qty|quantity)$/.test(
      lowName,
    ) ||
    /(?:_id|_count|_num|_size|_limit|_offset|Id|Count|Num|Size)$/.test(name)
  ) {
    return { defaultType: 'number', isInClause: false };
  }
  if (/^(?:is_|has_|enabled|active|deleted|flag)/.test(lowName)) {
    return { defaultType: 'boolean', isInClause: false };
  }
  return { defaultType: 'string', isInClause: false };
}

/**
 * Parses SQL parameter placeholders (`:name`, `#{name,jdbcType=...}`, `${name}`,
 * PostgreSQL `$1/$2`, SQL Server `@p1/@name`, and positional `?`) while strictly
 * skipping string literals, quoted identifiers, dollar-quoted blocks, Oracle q-quotes,
 * MySQL session assignments (`@x := 1`), system vars (`@@version`), and comments.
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
    jdbcType?: string | null,
  ) => {
    const existing = byKey.get(key);
    if (existing) {
      existing.occurrences.push({ from, to, raw, syntax });
      if (!existing.jdbcType && jdbcType) existing.jdbcType = jdbcType;
      if (!existing.isInClause && isPlaceholderInClause(sql, from, to)) {
        existing.isInClause = true;
        existing.defaultType = 'list';
      }
      return;
    }
    const inferred = inferDefaultParamType(sql, from, to, name, syntax, jdbcType);
    const desc: SqlParameterDescriptor = {
      key,
      name,
      syntax,
      defaultType: inferred.defaultType,
      position,
      jdbcType: jdbcType ?? null,
      isInClause: inferred.isInClause,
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

    // 3. MyBatis parameter `#{name}` / `#{name, jdbcType=BIGINT}` (MUST precede MySQL `#` comment)
    if (ch === '#' && next === '{') {
      const closeIdx = sql.indexOf('}', i + 2);
      if (closeIdx > i + 2) {
        const inner = sql.slice(i + 2, closeIdx).trim();
        const parts = inner.split(',');
        const mainPart = parts[0]?.trim() ?? '';
        let jdbcType: string | null = null;
        for (let pi = 1; pi < parts.length; pi += 1) {
          const m = parts[pi].match(/\bjdbcType\s*=\s*([A-Za-z0-9_]+)/i);
          if (m) {
            jdbcType = m[1].toUpperCase();
            break;
          }
        }
        if (mainPart && !/\s/.test(mainPart)) {
          const raw = sql.slice(i, closeIdx + 1);
          recordParam(mainPart, mainPart, 'mybatis', i, closeIdx + 1, raw, null, jdbcType);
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

    // 11. Template `${name}`, PostgreSQL dollar-quoted `$$...$$`, or PostgreSQL positional `$1, $2`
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

      // Dollar-quoted string `$$...$$` or `$tag$...$tag$`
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

      // PostgreSQL positional parameter `$1`, `$2`, ...
      const prev = i > 0 ? sql[i - 1] : '';
      if (!isWordChar(prev)) {
        const pgPos = /^\$([1-9]\d*)(?![A-Za-z0-9_$])/.exec(sql.slice(i, Math.min(n, i + 16)));
        if (pgPos) {
          const raw = pgPos[0];
          const posNum = Number(pgPos[1]);
          recordParam(raw, raw, 'pg_positional', i, i + raw.length, raw, posNum);
          i += raw.length;
          continue;
        }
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
      if (next === ':') {
        i += 2;
        continue;
      }
      i += 1;
      continue;
    }

    // 13. SQL Server / T-SQL parameter `@p1`, `@userId` (skip `@@sysvar`, MySQL `@x := 1`, and `word@host`)
    if (ch === '@') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (next === '@') {
        // Consume `@@system_var` together
        let j = i + 2;
        while (j < n && isParamIdentPart(sql[j])) j += 1;
        i = j;
        continue;
      }
      if (prev !== '@' && !isWordChar(prev) && isParamIdentStart(next)) {
        let j = i + 2;
        while (j < n && isParamIdentPart(sql[j])) j += 1;
        // Skip MySQL user variable assignment `@x := ...`
        let k = j;
        while (k < n && (sql[k] === ' ' || sql[k] === '\t')) k += 1;
        if (sql[k] === ':' && sql[k + 1] === '=') {
          i = k + 2;
          continue;
        }
        const raw = sql.slice(i, j);
        recordParam(raw, raw, 'mssql_at', i, j, raw, null);
        i = j;
        continue;
      }
      i += 1;
      continue;
    }

    // 14. Positional parameter `?` (skip PG JSONB `?|` and `?&` operators)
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

function escapeSqlString(value: string, engineKey?: string): string {
  const bs = usesBackslashEscapes(engineKey);
  let escaped = value;
  if (bs) {
    escaped = escaped.replace(/\\/g, '\\\\');
  }
  escaped = escaped.replace(/'/g, "''");
  return `'${escaped}'`;
}

function splitListParamItems(raw: string): string[] {
  const items: string[] = [];
  let cur = '';
  let quote: "'" | '"' | null = null;
  for (let i = 0; i < raw.length; i += 1) {
    const ch = raw[i];
    if (quote) {
      if (ch === '\\' && i + 1 < raw.length) {
        cur += ch + raw[i + 1];
        i += 1;
      } else if (ch === quote) {
        cur += ch;
        quote = null;
      } else {
        cur += ch;
      }
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      cur += ch;
      continue;
    }
    if (ch === ',' || ch === '\n' || ch === '\r') {
      const trimmed = cur.trim();
      if (trimmed) items.push(trimmed);
      cur = '';
      continue;
    }
    cur += ch;
  }
  const tail = cur.trim();
  if (tail) items.push(tail);
  return items;
}

/**
 * Safely formats a parameter binding value into a SQL literal according to its type and dialect.
 * Supports `list` for automatic `IN (:ids)` array expansion!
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

  if (type === 'list') {
    const cleanRaw = value.trim().replace(/^\[|\]$/g, '');
    const items = splitListParamItems(cleanRaw);
    if (items.length === 0) {
      return { literal: '', error: '数组列表不能为空，请输入逗号分隔值，如 1, 2, 3' };
    }
    const formatted = items.map((item) => {
      const t = item.trim();
      if (/^null$/i.test(t)) return 'NULL';
      if (/^[+-]?(?:\d+\.?\d*|\.\d+)$/.test(t)) return t;
      if ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith('"') && t.endsWith('"'))) {
        const inner = t.slice(1, -1).replace(/\\'/g, "'").replace(/''/g, "'");
        return escapeSqlString(inner, engineKey);
      }
      return escapeSqlString(t, engineKey);
    });
    return { literal: formatted.join(', ') };
  }

  // type === 'string'
  return { literal: escapeSqlString(value, engineKey) };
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
      if (binding.type === 'number' || binding.type === 'raw' || binding.type === 'list') {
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

// ==================== MyBatis / Hibernate ORM Log Parser & Restorer ====================

function parseMyBatisParametersLine(rawParams: string): OrmLogParamEntry[] {
  const trimmed = rawParams.trim();
  if (!trimmed) return [];

  // Match entries of form `value(JavaType)` or standalone `null`, handling commas inside values!
  const entries: OrmLogParamEntry[] = [];
  const tokenRe = /(?:^|,\s*)(null|[\s\S]*?\(([A-Za-z0-9_$.]+)\))(?=\s*(?:,\s*|$))/g;
  let match: RegExpExecArray | null = null;
  let idx = 0;

  while ((match = tokenRe.exec(trimmed)) !== null) {
    idx += 1;
    const full = match[1].trim();
    if (full.toLowerCase() === 'null') {
      entries.push({
        index: idx,
        rawValue: '',
        javaType: 'null',
        inferredType: 'null',
      });
      continue;
    }
    const javaType = match[2] || 'String';
    const suffixLen = javaType.length + 2; // `(${javaType})`
    const val = full.slice(0, full.length - suffixLen);
    const shortType = javaType.includes('.') ? javaType.slice(javaType.lastIndexOf('.') + 1) : javaType;
    const inferred = inferTypeFromJdbcOrJavaType(shortType) ?? 'string';
    entries.push({
      index: idx,
      rawValue: val,
      javaType: shortType,
      inferredType: inferred,
    });
  }

  // Fallback simple split if regex couldn't match untyped parameters
  if (entries.length === 0) {
    const parts = trimmed.split(',').map((s) => s.trim()).filter(Boolean);
    parts.forEach((p, i) => {
      if (p.toLowerCase() === 'null') {
        entries.push({ index: i + 1, rawValue: '', javaType: 'null', inferredType: 'null' });
      } else if (/^[+-]?(?:\d+\.?\d*|\.\d+)$/.test(p)) {
        entries.push({ index: i + 1, rawValue: p, javaType: 'Number', inferredType: 'number' });
      } else if (/^(?:true|false)$/i.test(p)) {
        entries.push({ index: i + 1, rawValue: p.toLowerCase(), javaType: 'Boolean', inferredType: 'boolean' });
      } else {
        entries.push({ index: i + 1, rawValue: p, javaType: 'String', inferredType: 'string' });
      }
    });
  }

  return entries;
}

/**
 * Parses MyBatis (`Preparing:` + `Parameters:`) or Hibernate (`Hibernate:` + `binding parameter`)
 * log snippets and restores a ready-to-run SQL statement with all parameters bound safely.
 */
export function parseOrmSqlLog(
  logText: string,
  options: { engineKey?: string } = {},
): OrmLogRestoreResult {
  const raw = (logText ?? '').trim();
  if (!raw) {
    return {
      matched: false,
      framework: 'unknown',
      preparingSql: '',
      parameters: [],
      restoredSql: '',
      warnings: ['日志内容为空'],
    };
  }

  const lines = raw.split(/\r?\n/);
  const warnings: string[] = [];

  // 1. MyBatis format: `==>  Preparing: <SQL>` + `==> Parameters: <p1(Type), p2(Type)>`
  let mybatisSql = '';
  let mybatisParamLine = '';
  for (const line of lines) {
    const prepMatch = line.match(/Preparing:\s*(.+)$/i);
    if (prepMatch) {
      mybatisSql = prepMatch[1].trim();
      continue;
    }
    const paramMatch = line.match(/Parameters:\s*(.*)$/i);
    if (paramMatch && mybatisSql) {
      mybatisParamLine = paramMatch[1].trim();
      break;
    }
  }

  if (mybatisSql) {
    const params = parseMyBatisParametersLine(mybatisParamLine);
    const bindings: Record<string, SqlParamBindingValue> = {};
    for (const p of params) {
      bindings[`?${p.index}`] = { value: p.rawValue, type: p.inferredType };
    }
    const sub = applySqlParameters(mybatisSql, bindings, options);
    if (sub.missingKeys.length > 0) {
      warnings.push(`尚有 ${sub.missingKeys.length} 个占位符未在 Parameters 中提供值`);
    }
    return {
      matched: true,
      framework: 'mybatis',
      preparingSql: mybatisSql,
      parameters: params,
      restoredSql: sub.sql,
      warnings,
    };
  }

  // 2. Hibernate 5 / 6 format:
  //    `Hibernate: select ... where id=? and name=?`
  //    `binding parameter [1] as [BIGINT] - [1001]`
  //    or Hibernate 6: `binding parameter (1:BIGINT) <- [1001]`
  let hibSql = '';
  const hibParams: OrmLogParamEntry[] = [];
  for (const line of lines) {
    const sqlMatch = line.match(/Hibernate:\s*(.+)$/i);
    if (sqlMatch) {
      hibSql = sqlMatch[1].trim();
      continue;
    }
    const h5 = line.match(/binding parameter\s*\[(\d+)\]\s*as\s*\[([A-Za-z0-9_]+)\]\s*-\s*\[([\s\S]*)\]$/i);
    if (h5) {
      const idx = Number(h5[1]);
      const jType = h5[2];
      const val = h5[3];
      const isNull = val.trim().toLowerCase() === 'null';
      hibParams.push({
        index: idx,
        rawValue: isNull ? '' : val,
        javaType: isNull ? 'null' : jType,
        inferredType: isNull ? 'null' : (inferTypeFromJdbcOrJavaType(jType) ?? 'string'),
      });
      continue;
    }
    const h6 = line.match(/binding parameter\s*\((\d+):([A-Za-z0-9_]+)\)\s*<-\s*\[([\s\S]*)\]$/i);
    if (h6) {
      const idx = Number(h6[1]);
      const jType = h6[2];
      const val = h6[3];
      const isNull = val.trim().toLowerCase() === 'null';
      hibParams.push({
        index: idx,
        rawValue: isNull ? '' : val,
        javaType: isNull ? 'null' : jType,
        inferredType: isNull ? 'null' : (inferTypeFromJdbcOrJavaType(jType) ?? 'string'),
      });
    }
  }

  if (hibSql || hibParams.length > 0) {
    hibParams.sort((a, b) => a.index - b.index);
    const bindings: Record<string, SqlParamBindingValue> = {};
    for (const p of hibParams) {
      bindings[`?${p.index}`] = { value: p.rawValue, type: p.inferredType };
    }
    const sub = hibSql ? applySqlParameters(hibSql, bindings, options) : null;
    if (sub && sub.missingKeys.length > 0) {
      warnings.push(`尚有 ${sub.missingKeys.length} 个占位符未在绑定日志中提供值`);
    }
    return {
      matched: true,
      framework: 'hibernate',
      preparingSql: hibSql,
      parameters: hibParams,
      restoredSql: sub ? sub.sql : '',
      warnings,
    };
  }

  // 3. Fallback: single line of MyBatis-like Parameters without Preparing
  if (/\([A-Za-z][A-Za-z0-9_$.]*\)/.test(raw)) {
    const params = parseMyBatisParametersLine(raw);
    if (params.length > 0) {
      return {
        matched: true,
        framework: 'generic',
        preparingSql: '',
        parameters: params,
        restoredSql: '',
        warnings: ['仅解析到参数列表，将直接填充到当前 SQL 参数表'],
      };
    }
  }

  return {
    matched: false,
    framework: 'unknown',
    preparingSql: '',
    parameters: [],
    restoredSql: '',
    warnings: ['未识别到 MyBatis (Preparing:/Parameters:) 或 Hibernate (binding parameter) 日志格式'],
  };
}

// ==================== Storage, History & Named Parameter Profiles ====================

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

function isValidParamValueType(t: unknown): t is SqlParamValueType {
  return (
    t === 'string' ||
    t === 'number' ||
    t === 'boolean' ||
    t === 'null' ||
    t === 'raw' ||
    t === 'list'
  );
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
      const type: SqlParamValueType = isValidParamValueType(obj.type) ? obj.type : 'string';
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

/**
 * Deterministic SQL fingerprint normalizing comments & whitespace so named
 * Parameter Profile Snapshots stay bound to the same logical query template.
 */
export function computeSqlParamFingerprint(sql: string): string {
  const normalized = (sql ?? '')
    .replace(/--[^\n]*/g, ' ')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .toLowerCase();
  let hash = 0x811c9dc5;
  for (let i = 0; i < normalized.length; i += 1) {
    hash ^= normalized.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193);
  }
  return `fp_${(hash >>> 0).toString(16).padStart(8, '0')}`;
}

function loadAllParamProfilesMap(
  storage?: StorageLike | null,
): Record<string, SqlParamProfileSnapshot[]> {
  const store = resolveDefaultStorage(storage);
  if (!store) return {};
  try {
    const raw = store.getItem(SQL_PARAM_PROFILES_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    if (!parsed || typeof parsed !== 'object') return {};
    const out: Record<string, SqlParamProfileSnapshot[]> = {};
    for (const [fp, list] of Object.entries(parsed)) {
      if (!Array.isArray(list)) continue;
      out[fp] = list
        .filter(
          (x): x is SqlParamProfileSnapshot =>
            Boolean(x && typeof x === 'object' && typeof x.id === 'string' && typeof x.name === 'string'),
        )
        .slice(0, MAX_PROFILES_PER_SQL);
    }
    return out;
  } catch {
    return {};
  }
}

function writeAllParamProfilesMap(
  map: Record<string, SqlParamProfileSnapshot[]>,
  storage?: StorageLike | null,
): void {
  const store = resolveDefaultStorage(storage);
  if (!store) return;
  const fps = Object.keys(map);
  if (fps.length > MAX_STORED_FINGERPRINTS) {
    fps.sort((a, b) => {
      const la = map[a]?.[0]?.updatedAt ?? 0;
      const lb = map[b]?.[0]?.updatedAt ?? 0;
      return lb - la;
    });
    const trimmed: Record<string, SqlParamProfileSnapshot[]> = {};
    for (const fp of fps.slice(0, MAX_STORED_FINGERPRINTS)) {
      trimmed[fp] = map[fp];
    }
    map = trimmed;
  }
  try {
    store.setItem(SQL_PARAM_PROFILES_STORAGE_KEY, JSON.stringify(map));
  } catch {
    // Ignore quota errors
  }
}

export function loadParamProfilesForSql(
  sql: string,
  storage?: StorageLike | null,
): SqlParamProfileSnapshot[] {
  const fp = computeSqlParamFingerprint(sql);
  const all = loadAllParamProfilesMap(storage);
  return all[fp] ?? [];
}

export function saveParamProfileForSql(
  sql: string,
  name: string,
  bindings: Record<string, SqlParamBindingValue>,
  storage?: StorageLike | null,
): SqlParamProfileSnapshot[] {
  const cleanName = name.trim();
  if (!cleanName) return loadParamProfilesForSql(sql, storage);
  const fp = computeSqlParamFingerprint(sql);
  const all = loadAllParamProfilesMap(storage);
  const existing = (all[fp] ?? []).filter(
    (p) => p.name.toLowerCase() !== cleanName.toLowerCase(),
  );
  const clonedBindings: Record<string, SqlParamBindingValue> = {};
  for (const [k, v] of Object.entries(bindings)) {
    clonedBindings[k] = { value: v.value, type: v.type };
  }
  const snap: SqlParamProfileSnapshot = {
    id: `prof_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
    name: cleanName,
    updatedAt: Date.now(),
    bindings: clonedBindings,
  };
  const next = [snap, ...existing].slice(0, MAX_PROFILES_PER_SQL);
  all[fp] = next;
  writeAllParamProfilesMap(all, storage);
  return next;
}

export function deleteParamProfileForSql(
  sql: string,
  profileId: string,
  storage?: StorageLike | null,
): SqlParamProfileSnapshot[] {
  const fp = computeSqlParamFingerprint(sql);
  const all = loadAllParamProfilesMap(storage);
  const next = (all[fp] ?? []).filter((p) => p.id !== profileId);
  if (next.length > 0) {
    all[fp] = next;
  } else {
    delete all[fp];
  }
  writeAllParamProfilesMap(all, storage);
  return next;
}
