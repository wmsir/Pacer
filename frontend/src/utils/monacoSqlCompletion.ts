import { monaco } from './monacoSql'
import request from './request'
import { matchWebPostfixSuggestions } from './webSqlIntel'
import {
  COMPLETION_CACHE_TTL_MS,
  MAX_CACHED_INSTANCES_DBS,
  MAX_CACHED_TABLES,
  clearSqlCompletionCache,
  columnInFlight,
  columnListCache,
  getCurrentTenantId,
  lruGetTimed,
  lruSetTimed,
  tableInFlight,
  tableListCache,
  type WebColumnMeta,
  type WebTableMeta,
} from './sqlCompletionCache'

export { clearSqlCompletionCache, type WebColumnMeta, type WebTableMeta }

export interface SqlCompletionContextConfig {
  getInstanceId: () => string | number | null | undefined
  getDbName: () => string | null | undefined
  getTablesOverride?: () => WebTableMeta[]
}

const SQL_KEYWORDS = [
  'SELECT', 'FROM', 'WHERE', 'AND', 'OR', 'NOT', 'IN', 'IS NULL', 'IS NOT NULL',
  'LIKE', 'BETWEEN', 'EXISTS', 'DISTINCT', 'ORDER BY', 'GROUP BY', 'HAVING', 'LIMIT', 'OFFSET',
  'LEFT JOIN', 'RIGHT JOIN', 'INNER JOIN', 'JOIN', 'ON', 'AS', 'UNION', 'UNION ALL',
  'INSERT INTO', 'VALUES', 'UPDATE', 'SET', 'DELETE FROM', 'CREATE TABLE', 'ALTER TABLE',
  'DROP TABLE', 'ADD COLUMN', 'COUNT(*)', 'SUM(', 'AVG(', 'MAX(', 'MIN(', 'CASE WHEN', 'THEN', 'ELSE', 'END',
  'DESC', 'ASC', 'NOW()', 'COALESCE(', 'CAST('
]

function normalizeTableRow(raw: any): WebTableMeta | null {
  if (!raw) return null
  if (typeof raw === 'string') return { tableName: raw, tableComment: '' }
  const name = raw.tableName || raw.TABLE_NAME || raw.name || raw.tablename || ''
  if (!name) return null
  const comment = raw.tableComment || raw.TABLE_COMMENT || raw.comment || raw.comments || ''
  return { tableName: String(name), tableComment: String(comment || '') }
}

function normalizeColumnRow(raw: any): WebColumnMeta | null {
  if (!raw) return null
  const name = raw.columnName || raw.COLUMN_NAME || raw.name || raw.column_name || ''
  if (!name) return null
  return {
    columnName: String(name),
    columnType: String(raw.columnType || raw.COLUMN_TYPE || raw.dataType || raw.DATA_TYPE || ''),
    dataType: String(raw.dataType || raw.DATA_TYPE || raw.columnType || ''),
    columnComment: String(raw.columnComment || raw.COLUMN_COMMENT || raw.comment || raw.comments || ''),
    isNullable: String(raw.isNullable || raw.IS_NULLABLE || ''),
    columnKey: String(raw.columnKey || raw.COLUMN_KEY || ''),
  }
}

function buildTablesCacheKey(instanceId: string | number, dbName: string): string {
  return `${getCurrentTenantId()}:${instanceId}:${dbName}`
}

function buildColumnsCacheKey(instanceId: string | number, dbName: string, tableName: string): string {
  return `${getCurrentTenantId()}:${instanceId}:${dbName}:${tableName.toLowerCase()}`
}

export function seedWebTablesCache(instanceId: string | number, dbName: string, rawList: any[]) {
  if (!instanceId || !dbName) return
  const key = buildTablesCacheKey(instanceId, dbName)
  const normalized = (rawList || []).map(normalizeTableRow).filter((x): x is WebTableMeta => Boolean(x))
  if (normalized.length > 0) {
    lruSetTimed(tableListCache, key, normalized, MAX_CACHED_INSTANCES_DBS, COMPLETION_CACHE_TTL_MS)
  }
}

export function seedWebColumnsCache(instanceId: string | number, dbName: string, tableName: string, rawList: any[]) {
  if (!instanceId || !dbName || !tableName) return
  const key = buildColumnsCacheKey(instanceId, dbName, tableName)
  const normalized = (rawList || []).map(normalizeColumnRow).filter((x): x is WebColumnMeta => Boolean(x))
  if (normalized.length > 0) {
    lruSetTimed(columnListCache, key, normalized, MAX_CACHED_TABLES, COMPLETION_CACHE_TTL_MS)
  }
}

export async function fetchWebTablesCached(instanceId: string | number, dbName: string): Promise<WebTableMeta[]> {
  if (!instanceId || !dbName) return []
  const key = buildTablesCacheKey(instanceId, dbName)
  const cached = lruGetTimed(tableListCache, key)
  if (cached) return cached
  const pending = tableInFlight.get(key)
  if (pending) return pending

  const p = request
    .get(`/v1/instance/${encodeURIComponent(String(instanceId))}/databases/${encodeURIComponent(dbName)}/tables`, {
      // @ts-expect-error custom flag supported by request interceptor to suppress noisy toast on background completion fetch
      silentError: true,
    })
    .then((res: any) => {
      if (!Array.isArray(res?.data)) return [] as WebTableMeta[]
      const normalized = res.data
        .map(normalizeTableRow)
        .filter((x: WebTableMeta | null): x is WebTableMeta => Boolean(x))
      if (normalized.length > 0) {
        lruSetTimed(tableListCache, key, normalized, MAX_CACHED_INSTANCES_DBS, COMPLETION_CACHE_TTL_MS)
      }
      return normalized
    })
    .catch(() => [] as WebTableMeta[])
    .finally(() => {
      tableInFlight.delete(key)
    })

  tableInFlight.set(key, p)
  return p
}

export async function fetchWebColumnsCached(
  instanceId: string | number,
  dbName: string,
  tableName: string,
): Promise<WebColumnMeta[]> {
  if (!instanceId || !dbName || !tableName) return []
  const key = buildColumnsCacheKey(instanceId, dbName, tableName)
  const cached = lruGetTimed(columnListCache, key)
  if (cached) return cached
  const pending = columnInFlight.get(key)
  if (pending) return pending

  const p = request
    .get(
      `/v1/instance/${encodeURIComponent(String(instanceId))}/databases/${encodeURIComponent(dbName)}/tables/${encodeURIComponent(tableName)}/columns`,
      {
        // @ts-expect-error custom flag supported by request interceptor
        silentError: true,
      },
    )
    .then((res: any) => {
      if (!Array.isArray(res?.data)) return [] as WebColumnMeta[]
      const normalized = res.data
        .map(normalizeColumnRow)
        .filter((x: WebColumnMeta | null): x is WebColumnMeta => Boolean(x))
      if (normalized.length > 0) {
        lruSetTimed(columnListCache, key, normalized, MAX_CACHED_TABLES, COMPLETION_CACHE_TTL_MS)
      }
      return normalized
    })
    .catch(() => [] as WebColumnMeta[])
    .finally(() => {
      columnInFlight.delete(key)
    })

  columnInFlight.set(key, p)
  return p
}

const RESERVED_ALIAS_WORDS = new Set([
  'where', 'on', 'set', 'values', 'value', 'select', 'from', 'join', 'left', 'right',
  'inner', 'outer', 'cross', 'group', 'order', 'having', 'limit', 'offset', 'union',
  'into', 'using', 'returning', 'for', 'and', 'or', 'as',
])

export function extractSqlTableReferences(stmtText: string): {
  tables: string[]
  aliases: Record<string, string>
} {
  const tables: string[] = []
  const aliases: Record<string, string> = {}
  const cleaned = stmtText
    .replace(/--[^\n]*/g, ' ')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/'(?:''|\\.|[^'\\])*'/g, "''")

  const re =
    /\b(?:from|join|into|update|table)\s+(?:[`"\[]?[A-Za-z0-9_$]+[`"\]]?\s*\.\s*)?([`"\[]?[A-Za-z0-9_$]+[`"\]]?)(?:\s+(?:as\s+)?([A-Za-z_][A-Za-z0-9_$]*))?/gi
  let m: RegExpExecArray | null
  while ((m = re.exec(cleaned)) !== null) {
    const rawTable = m[1].replace(/^[`"\[]|[`"\]]$/g, '')
    if (!rawTable || RESERVED_ALIAS_WORDS.has(rawTable.toLowerCase())) continue
    if (!tables.some((t) => t.toLowerCase() === rawTable.toLowerCase())) {
      tables.push(rawTable)
    }
    const maybeAlias = m[2]
    if (maybeAlias && !RESERVED_ALIAS_WORDS.has(maybeAlias.toLowerCase())) {
      aliases[maybeAlias.toLowerCase()] = rawTable
    }
  }
  return { tables, aliases }
}

/**
 * Extracts the single SQL statement enclosing `offset` (respecting quotes & comments).
 */
export function extractCurrentSqlStatement(sql: string, offset: number): string {
  if (!sql || !sql.trim()) return ''
  const n = sql.length
  const ranges: Array<{ from: number; to: number }> = []
  let segStart = 0
  let i = 0

  while (i < n) {
    const ch = sql[i]
    const next = i + 1 < n ? sql[i + 1] : ''
    if (ch === '-' && next === '-') {
      i += 2
      while (i < n && sql[i] !== '\n') i++
      continue
    }
    if (ch === '#' && next !== '{') {
      i += 1
      while (i < n && sql[i] !== '\n') i++
      continue
    }
    if (ch === '/' && next === '*') {
      const end = sql.indexOf('*/', i + 2)
      i = end === -1 ? n : end + 2
      continue
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      const q = ch
      i++
      while (i < n) {
        if (q !== '`' && sql[i] === '\\' && i + 1 < n) {
          i += 2
          continue
        }
        if (sql[i] === q) {
          if (sql[i + 1] === q) {
            i += 2
            continue
          }
          i++
          break
        }
        i++
      }
      continue
    }
    if (ch === ';') {
      const slice = sql.slice(segStart, i + 1)
      if (slice.trim()) {
        ranges.push({ from: segStart, to: i + 1 })
      }
      segStart = i + 1
      i++
      continue
    }
    i++
  }

  if (segStart < n && sql.slice(segStart).trim()) {
    ranges.push({ from: segStart, to: n })
  }
  if (ranges.length === 0) return sql.trim()

  const clamped = Math.max(0, Math.min(offset, n))
  for (const r of ranges) {
    if (clamped >= r.from && clamped <= r.to) {
      return sql.slice(r.from, r.to).trim()
    }
  }
  return sql.slice(ranges[ranges.length - 1].from, ranges[ranges.length - 1].to).trim()
}

function detectUpdateSetTarget(beforeCursor: string): string | null {
  const lastSemi = beforeCursor.lastIndexOf(';')
  const stmt = lastSemi >= 0 ? beforeCursor.slice(lastSemi + 1) : beforeCursor
  const m =
    /\bupdate\s+(?:ignore\s+)?(?:[`"\[]?[A-Za-z0-9_$]+[`"\]]?\s*\.\s*)?([`"\[]?[A-Za-z0-9_$]+[`"\]]?)(?:\s+(?:as\s+)?(?!set\b)[A-Za-z0-9_$]+)?\s+set\b([\s\S]*)$/i.exec(
      stmt,
    )
  if (!m) return null
  const afterSet = m[2]
  if (/\b(?:where|order\s+by|limit|returning)\b/i.test(afterSet)) return null
  let inQ: string | null = null
  let depth = 0
  let seenEq = false
  for (let i = 0; i < afterSet.length; i++) {
    const ch = afterSet[i]
    if (inQ) {
      if (ch === '\\' && inQ === "'") { i++; continue }
      if (ch === inQ) {
        if (afterSet[i + 1] === inQ) { i++; continue }
        inQ = null
      }
      continue
    }
    if (ch === "'" || ch === '"' || ch === '`') { inQ = ch; continue }
    if (ch === '(') depth++
    else if (ch === ')' && depth > 0) depth--
    else if (depth === 0) {
      if (ch === '=') seenEq = true
      else if (ch === ',') seenEq = false
    }
  }
  return seenEq ? null : m[1].replace(/^[`"\[]|[`"\]]$/g, '')
}

// Single global SQL completion provider registry keyed by model URI so multiple Monaco instances never duplicate items.
const modelConfigs = new Map<string, SqlCompletionContextConfig>()
let globalProviderDisposable: monaco.IDisposable | null = null

const COMPLETION_CONTEXT_HALF_WINDOW = 16 * 1024
const SPACE_TRIGGER_CLAUSE_RE =
  /(?:\b(?:from|join|into|update|table|select|where|set|on|and|or|by|describe|desc)\s+|,\s+)$/i

function ensureGlobalSqlCompletionProvider() {
  if (globalProviderDisposable) return
  globalProviderDisposable = monaco.languages.registerCompletionItemProvider(['sql', 'mysql', 'pgsql'], {
    triggerCharacters: ['.', ' ', '`', '"'],
    async provideCompletionItems(model, position, context) {
      const cfg = modelConfigs.get(model.uri.toString())
      if (!cfg) return { suggestions: [] }

      const lineBefore = model.getLineContent(position.lineNumber).slice(0, position.column - 1)
      if (
        context?.triggerKind === monaco.languages.CompletionTriggerKind.TriggerCharacter &&
        context.triggerCharacter === ' ' &&
        !SPACE_TRIGGER_CLAUSE_RE.test(lineBefore)
      ) {
        return { suggestions: [] }
      }

      const wordInfo = model.getWordUntilPosition(position)
      const range: monaco.IRange = {
        startLineNumber: position.lineNumber,
        endLineNumber: position.lineNumber,
        startColumn: wordInfo.startColumn,
        endColumn: wordInfo.endColumn,
      }

      const offset = model.getOffsetAt(position)
      const docLen = model.getValueLength()
      const winStart = Math.max(0, offset - COMPLETION_CONTEXT_HALF_WINDOW)
      const winEnd = Math.min(docLen, offset + COMPLETION_CONTEXT_HALF_WINDOW)
      const winStartPos = model.getPositionAt(winStart)
      const winEndPos = model.getPositionAt(winEnd)
      const windowText = model.getValueInRange(
        new monaco.Range(winStartPos.lineNumber, winStartPos.column, winEndPos.lineNumber, winEndPos.column),
      )
      const relOffset = offset - winStart
      const currentStmt = extractCurrentSqlStatement(windowText, relOffset)
      const beforeCursor = windowText.slice(Math.max(0, relOffset - 2048), relOffset)

      const instanceId = cfg.getInstanceId()
      const dbName = cfg.getDbName()
      const hasContext = Boolean(instanceId && dbName)

      const getTables = async (): Promise<WebTableMeta[]> => {
        const override = cfg.getTablesOverride?.()
        if (override && override.length > 0) return override
        if (!hasContext) return []
        return fetchWebTablesCached(instanceId!, dbName!)
      }

      const resolveKnownTable = (name: string, tables: WebTableMeta[]): string | null => {
        if (tables.length === 0) return name
        const lower = name.toLowerCase()
        const found = tables.find((t) => t.tableName.toLowerCase() === lower)
        return found ? found.tableName : null
      }

      const buildColSuggestion = (
        tblName: string,
        col: WebColumnMeta,
        sortPrefix: string,
      ): monaco.languages.CompletionItem => {
        const typeStr = col.columnType || col.dataType || ''
        const pkBadge = col.columnKey === 'PRI' ? ' · PK' : ''
        const cmt = col.columnComment ? ` · ${col.columnComment}` : ''
        return {
          label: col.columnName,
          kind: monaco.languages.CompletionItemKind.Field,
          insertText: col.columnName,
          detail: `${typeStr}${pkBadge}${cmt}`.replace(/^\s*·\s*/, '') || `${tblName} 字段`,
          documentation: {
            value: `**${tblName}.${col.columnName}**${typeStr ? ` \`${typeStr}\`` : ''}${pkBadge}\n\n${col.columnComment || ''}`,
          },
          sortText: `${sortPrefix}_${col.columnName}`,
          range,
        }
      }

      // 0. Postfix suffix quick-expand completions (`.sel`, `.cnt`, `.nn`, `.null`, `.in`, `.join`, `.ord`, `.grp`, etc.)
      const postfixHits = matchWebPostfixSuggestions(lineBefore)
      const postfixSuggestions: monaco.languages.CompletionItem[] = postfixHits.map((hit, idx) => {
        const snippetOut = hit.template.snippetText ? hit.template.snippetText(hit.expression) : hit.expanded
        return {
          label: `${hit.expression}${hit.template.suffix}`,
          kind: monaco.languages.CompletionItemKind.Snippet,
          insertText: snippetOut,
          insertTextRules: hit.template.snippetText
            ? monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet
            : undefined,
          detail: `${hit.template.label} · ${hit.template.description}`,
          documentation: { value: `\`${hit.expanded}\`` },
          sortText: `0_pf_${idx}_${hit.template.suffix}`,
          filterText: `${hit.expression}${hit.template.suffix}`,
          range: {
            startLineNumber: position.lineNumber,
            endLineNumber: position.lineNumber,
            startColumn: Math.max(1, position.column - hit.replaceLen),
            endColumn: position.column
          }
        }
      })

      // 1. Qualified `alias.` or `table.` column completion (require unquoted qualifier to start with [A-Za-z_] so decimals like `10.` never trigger)
      const qualMatch =
        /(?:^|[^A-Za-z0-9_$])(?:`([^`]+)`|"([^"]+)"|([A-Za-z_][A-Za-z0-9_$]*))\.\s*([A-Za-z0-9_$]*)$/.exec(
          lineBefore,
        )
      if (qualMatch && hasContext) {
        const qual = qualMatch[1] || qualMatch[2] || qualMatch[3] || ''
        if (qual) {
          const { aliases } = extractSqlTableReferences(currentStmt)
          const tables = await getTables()
          const targetRaw = aliases[qual.toLowerCase()] ?? qual
          const targetTable = resolveKnownTable(targetRaw, tables)
          if (targetTable) {
            const cols = await fetchWebColumnsCached(instanceId!, dbName!, targetTable)
            if (cols.length > 0) {
              return {
                suggestions: [
                  ...cols.map((c) => buildColSuggestion(targetTable, c, '0')),
                  ...postfixSuggestions
                ],
              }
            }
          }
        }
      }
      if (postfixSuggestions.length > 0 && /\.[A-Za-z]{2,8}$/.test(lineBefore)) {
        return { suggestions: postfixSuggestions }
      }

      // 2. Table completion directly after FROM / JOIN / INTO / UPDATE / TABLE / DESCRIBE
      if (/\b(?:from|join|into|update|table|describe|desc)\s+[`"\[]?[A-Za-z0-9_$]*$/i.test(lineBefore)) {
        const tables = await getTables()
        if (tables.length > 0) {
          return {
            suggestions: tables.map((t, idx) => ({
              label: t.tableName,
              kind: monaco.languages.CompletionItemKind.Class,
              insertText: t.tableName,
              detail: t.tableComment ? `${t.tableComment} · 数据表` : '数据表',
              documentation: t.tableComment ? { value: `**${t.tableName}**\n\n${t.tableComment}` } : undefined,
              sortText: `0_${String(idx).padStart(4, '0')}_${t.tableName}`,
              range,
            })),
          }
        }
      }

      // 3. UPDATE <table> SET col completion
      const updateTarget = detectUpdateSetTarget(beforeCursor)
      if (updateTarget && hasContext) {
        const tables = await getTables()
        const targetTable = resolveKnownTable(updateTarget, tables)
        if (targetTable) {
          const cols = await fetchWebColumnsCached(instanceId!, dbName!, targetTable)
          if (cols.length > 0) {
            return {
              suggestions: cols.map((c) => buildColSuggestion(targetTable, c, '0')),
            }
          }
        }
      }

      // 4. General context: columns of referenced tables + tables + SQL keywords
      const suggestions: monaco.languages.CompletionItem[] = []
      if (hasContext) {
        const { tables: refTables } = extractSqlTableReferences(currentStmt)
        const allTables = await getTables()

        const resolvedTargets: string[] = []
        for (const rt of refTables.slice(0, 4)) {
          const canon = resolveKnownTable(rt, allTables)
          if (canon && !resolvedTargets.some((t) => t.toLowerCase() === canon.toLowerCase())) {
            resolvedTargets.push(canon)
          }
        }

        const fetchedLists = await Promise.all(
          resolvedTargets.map((canon) => fetchWebColumnsCached(instanceId!, dbName!, canon)),
        )

        const seenCols = new Set<string>()
        for (let i = 0; i < resolvedTargets.length; i += 1) {
          const canon = resolvedTargets[i]
          const cols = fetchedLists[i]
          for (const c of cols) {
            const k = `${canon}.${c.columnName}`.toLowerCase()
            if (seenCols.has(k)) continue
            seenCols.add(k)
            suggestions.push(buildColSuggestion(canon, c, '1'))
          }
        }

        for (let i = 0; i < Math.min(allTables.length, 200); i++) {
          const t = allTables[i]
          suggestions.push({
            label: t.tableName,
            kind: monaco.languages.CompletionItemKind.Class,
            insertText: t.tableName,
            detail: t.tableComment ? `${t.tableComment} · 数据表` : '数据表',
            sortText: `2_${t.tableName}`,
            range,
          })
        }
      }

      for (const kw of SQL_KEYWORDS) {
        suggestions.push({
          label: kw,
          kind: monaco.languages.CompletionItemKind.Keyword,
          insertText: kw,
          detail: 'SQL 关键字',
          sortText: `3_${kw}`,
          range,
        })
      }

      return { suggestions }
    },
  })
}

export function attachSqlCompletionToModel(
  model: monaco.editor.ITextModel,
  config: SqlCompletionContextConfig,
): monaco.IDisposable {
  ensureGlobalSqlCompletionProvider()
  const key = model.uri.toString()
  modelConfigs.set(key, config)
  return {
    dispose() {
      modelConfigs.delete(key)
    },
  }
}
