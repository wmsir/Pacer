/**
 * Enterprise Web SQL Intelligence, Profiling, Visual Explain & Schema Diff Utilities.
 * Pure TypeScript with zero browser/DOM/framework dependencies for direct Node unit testing.
 */

import { computeSqlLineDiff } from './sqlDiffAndSplit'
import { expandPostfixSql } from './omniFlagshipTools'

export { expandPostfixSql }

// ==================== Lightweight SQL Lexer ====================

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
  | 'op'

interface LexToken {
  kind: LexKind
  from: number
  to: number
  text: string
  upper: string
}

function isIdentStart(ch: string): boolean {
  if (!ch) return false
  const c = ch.charCodeAt(0)
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c === 36 || c >= 0x80
}

function isIdentPart(ch: string): boolean {
  if (!ch) return false
  const c = ch.charCodeAt(0)
  return (
    (c >= 65 && c <= 90) ||
    (c >= 97 && c <= 122) ||
    (c >= 48 && c <= 57) ||
    c === 95 ||
    c === 36 ||
    c >= 0x80
  )
}

function isDigit(ch: string): boolean {
  if (!ch) return false
  const c = ch.charCodeAt(0)
  return c >= 48 && c <= 57
}

function unquoteIdent(raw: string): string {
  const s = raw.trim()
  if (s.length >= 2) {
    if (s.startsWith('`') && s.endsWith('`')) return s.slice(1, -1).replace(/``/g, '`')
    if (s.startsWith('"') && s.endsWith('"')) return s.slice(1, -1).replace(/""/g, '"')
    if (s.startsWith('[') && s.endsWith(']')) return s.slice(1, -1).replace(/\]\]/g, ']')
  }
  return s
}

function lexSql(sql: string): LexToken[] {
  const tokens: LexToken[] = []
  const n = sql.length
  let i = 0

  while (i < n) {
    const ch = sql[i]
    if (/\s/.test(ch)) {
      i += 1
      continue
    }
    const next = i + 1 < n ? sql[i + 1] : ''

    if (ch === '-' && next === '-') {
      i += 2
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    if (ch === '#' && next !== '{' && next !== '>' && next !== '-') {
      i += 1
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    if (ch === '/' && next === '*') {
      const end = sql.indexOf('*/', i + 2)
      i = end === -1 ? n : end + 2
      continue
    }

    if (ch === "'") {
      const start = i
      i += 1
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
          i += 2
          continue
        }
        if (sql[i] === "'") {
          if (sql[i + 1] === "'") {
            i += 2
            continue
          }
          i += 1
          break
        }
        i += 1
      }
      const text = sql.slice(start, i)
      tokens.push({ kind: 'string', from: start, to: i, text, upper: text })
      continue
    }

    if (ch === '$') {
      const m = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i, Math.min(n, i + 64)))
      if (m) {
        const tag = m[0]
        const start = i
        i += tag.length
        const endIdx = sql.indexOf(tag, i)
        i = endIdx >= 0 ? endIdx + tag.length : n
        const text = sql.slice(start, i)
        tokens.push({ kind: 'string', from: start, to: i, text, upper: text })
        continue
      }
    }

    if (ch === '`' || ch === '"') {
      const q = ch
      const start = i
      i += 1
      while (i < n) {
        if (sql[i] === q) {
          if (sql[i + 1] === q) {
            i += 2
            continue
          }
          i += 1
          break
        }
        i += 1
      }
      const text = sql.slice(start, i)
      tokens.push({ kind: 'quoted', from: start, to: i, text, upper: text.toUpperCase() })
      continue
    }

    if (ch === '(') {
      tokens.push({ kind: 'lparen', from: i, to: i + 1, text: '(', upper: '(' })
      i += 1
      continue
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen', from: i, to: i + 1, text: ')', upper: ')' })
      i += 1
      continue
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma', from: i, to: i + 1, text: ',', upper: ',' })
      i += 1
      continue
    }
    if (ch === '.') {
      tokens.push({ kind: 'dot', from: i, to: i + 1, text: '.', upper: '.' })
      i += 1
      continue
    }
    if (ch === ';') {
      tokens.push({ kind: 'semi', from: i, to: i + 1, text: ';', upper: ';' })
      i += 1
      continue
    }

    if (isDigit(ch)) {
      const start = i
      i += 1
      while (i < n && (isDigit(sql[i]) || (sql[i] === '.' && isDigit(sql[i + 1] ?? '')))) {
        i += 1
      }
      const text = sql.slice(start, i)
      tokens.push({ kind: 'number', from: start, to: i, text, upper: text })
      continue
    }

    if (isIdentStart(ch)) {
      const start = i
      i += 1
      while (i < n && isIdentPart(sql[i])) i += 1
      const text = sql.slice(start, i)
      tokens.push({ kind: 'word', from: start, to: i, text, upper: text.toUpperCase() })
      continue
    }

    tokens.push({ kind: 'op', from: i, to: i + 1, text: ch, upper: ch })
    i += 1
  }

  return tokens
}

function buildLineStarts(text: string): number[] {
  const starts = [0]
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '\n') starts.push(i + 1)
  }
  return starts
}

function offsetToLine(lineStarts: number[], offset: number): number {
  let lo = 0
  let hi = lineStarts.length - 1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (lineStarts[mid] <= offset) lo = mid + 1
    else hi = mid - 1
  }
  return Math.max(0, hi) + 1
}

function findMatchingRparen(tokens: LexToken[], lparenIdx: number): number {
  let depth = 0
  for (let i = lparenIdx; i < tokens.length; i += 1) {
    if (tokens[i].kind === 'lparen') depth += 1
    else if (tokens[i].kind === 'rparen') {
      depth -= 1
      if (depth === 0) return i
    }
  }
  return -1
}

function compactPreview(sql: string, maxLen = 78): string {
  const s = sql.replace(/\s+/g, ' ').trim()
  return s.length <= maxLen ? s : `${s.slice(0, maxLen - 1)}…`
}

// ==================== 1. Subquery & CTE Executable Range Selector ====================

export type WebExecutableRangeKind = 'inner_subquery' | 'cte_body' | 'top_statement' | 'full_script'

export interface WebExecutableRange {
  id: string
  kind: WebExecutableRangeKind
  label: string
  badge: string
  preview: string
  sql: string
  from: number
  to: number
  startLine: number
  endLine: number
}

interface ParsedCteDef {
  name: string
  rawName: string
  defText: string
  bodyFrom: number
  bodyTo: number
  bodySql: string
  bodyTokens: LexToken[]
}

function parseLeadingCtes(
  sql: string,
  stmtTokens: LexToken[]
): { isRecursive: boolean; ctes: ParsedCteDef[] } {
  if (stmtTokens.length < 4 || stmtTokens[0].upper !== 'WITH') {
    return { isRecursive: false, ctes: [] }
  }
  let idx = 1
  let isRecursive = false
  if (stmtTokens[idx]?.upper === 'RECURSIVE') {
    isRecursive = true
    idx += 1
  }
  const ctes: ParsedCteDef[] = []
  while (idx < stmtTokens.length) {
    const nameTok = stmtTokens[idx]
    if (!nameTok || (nameTok.kind !== 'word' && nameTok.kind !== 'quoted')) break
    const cteStartOffset = nameTok.from
    idx += 1

    // Optional column list: cte_name(c1, c2)
    if (stmtTokens[idx]?.kind === 'lparen') {
      const closeCols = findMatchingRparen(stmtTokens, idx)
      if (closeCols < 0) break
      idx = closeCols + 1
    }

    if (stmtTokens[idx]?.upper !== 'AS') break
    idx += 1

    // Optional PostgreSQL MATERIALIZED / NOT MATERIALIZED
    if (stmtTokens[idx]?.upper === 'NOT' && stmtTokens[idx + 1]?.upper === 'MATERIALIZED') {
      idx += 2
    } else if (stmtTokens[idx]?.upper === 'MATERIALIZED') {
      idx += 1
    }

    if (stmtTokens[idx]?.kind !== 'lparen') break
    const lparenIdx = idx
    const rparenIdx = findMatchingRparen(stmtTokens, lparenIdx)
    if (rparenIdx < 0) break

    const bodyFrom = stmtTokens[lparenIdx].to
    const bodyTo = stmtTokens[rparenIdx].from
    const bodySql = sql.slice(bodyFrom, bodyTo).trim()
    const defText = sql.slice(cteStartOffset, stmtTokens[rparenIdx].to).trim()
    ctes.push({
      name: unquoteIdent(nameTok.text).toLowerCase(),
      rawName: nameTok.text,
      defText,
      bodyFrom,
      bodyTo,
      bodySql,
      bodyTokens: stmtTokens.slice(lparenIdx + 1, rparenIdx)
    })

    idx = rparenIdx + 1
    if (stmtTokens[idx]?.kind === 'comma') {
      idx += 1
      continue
    }
    break
  }
  return { isRecursive, ctes }
}

function collectTransitiveCteDeps(targetIdx: number, ctes: ParsedCteDef[]): number[] {
  const needed = new Set<number>()
  const queue = [targetIdx]
  while (queue.length > 0) {
    const cur = queue.shift()!
    const words = new Set(
      ctes[cur].bodyTokens
        .filter((t) => t.kind === 'word' || t.kind === 'quoted')
        .map((t) => unquoteIdent(t.text).toLowerCase())
    )
    for (let prev = 0; prev < cur; prev += 1) {
      if (!needed.has(prev) && words.has(ctes[prev].name)) {
        needed.add(prev)
        queue.push(prev)
      }
    }
  }
  return Array.from(needed).sort((a, b) => a - b)
}

/**
 * Extracts executable SQL ranges around `offset`, ordered from innermost subquery / CTE
 * to enclosing top statement and (when multi-statement) full script.
 */
export function extractWebExecutableRanges(sql: string, offset: number): WebExecutableRange[] {
  if (!sql || !sql.trim()) return []
  const tokens = lexSql(sql)
  if (tokens.length === 0) return []
  const lineStarts = buildLineStarts(sql)
  const clamped = Math.max(0, Math.min(offset, sql.length))

  // Split tokens into top-level statements separated by top-level ';'
  const statements: Array<{ tokens: LexToken[]; from: number; to: number }> = []
  let depth = 0
  let curTokens: LexToken[] = []
  for (const tok of tokens) {
    if (tok.kind === 'lparen') depth += 1
    else if (tok.kind === 'rparen') depth = Math.max(0, depth - 1)
    if (tok.kind === 'semi' && depth === 0) {
      if (curTokens.length > 0) {
        statements.push({
          tokens: curTokens,
          from: curTokens[0].from,
          to: tok.to
        })
        curTokens = []
      }
      continue
    }
    curTokens.push(tok)
  }
  if (curTokens.length > 0) {
    statements.push({
      tokens: curTokens,
      from: curTokens[0].from,
      to: curTokens[curTokens.length - 1].to
    })
  }
  if (statements.length === 0) return []

  // Locate enclosing statement for cursor offset
  let activeStmt = statements[statements.length - 1]
  for (const st of statements) {
    if (clamped >= st.from && clamped <= st.to) {
      activeStmt = st
      break
    }
    if (clamped < st.from) {
      activeStmt = st
      break
    }
  }

  const results: WebExecutableRange[] = []
  const seenSql = new Set<string>()
  const pushCandidate = (item: Omit<WebExecutableRange, 'id'>) => {
    const norm = item.sql.replace(/\s+/g, ' ').trim().toLowerCase()
    if (!norm || seenSql.has(norm)) return
    seenSql.add(norm)
    results.push({
      id: `range_${results.length + 1}`,
      ...item
    })
  }

  // 1. Check CTEs in the enclosing statement
  const { isRecursive, ctes } = parseLeadingCtes(sql, activeStmt.tokens)
  const cteBodySpans = new Set(ctes.map((c) => `${c.bodyFrom}:${c.bodyTo}`))

  // 2. Find nested parenthesized subqueries `(SELECT ...)` or `(WITH ...)` enclosing offset
  const subqueries: Array<{ from: number; to: number; sql: string }> = []
  for (let i = 0; i < activeStmt.tokens.length; i += 1) {
    const tok = activeStmt.tokens[i]
    if (tok.kind !== 'lparen') continue
    const nextTok = activeStmt.tokens[i + 1]
    if (!nextTok || (nextTok.upper !== 'SELECT' && nextTok.upper !== 'WITH')) continue
    const closeIdx = findMatchingRparen(activeStmt.tokens, i)
    if (closeIdx < 0) continue
    const innerFrom = tok.to
    const innerTo = activeStmt.tokens[closeIdx].from
    if (clamped >= innerFrom && clamped <= innerTo) {
      if (cteBodySpans.has(`${innerFrom}:${innerTo}`)) continue
      const innerSql = sql.slice(innerFrom, innerTo).trim()
      if (innerSql) {
        subqueries.push({ from: innerFrom, to: innerTo, sql: innerSql })
      }
    }
  }

  // Order innermost first (smallest span first)
  subqueries.sort((a, b) => a.to - a.from - (b.to - b.from))
  for (let i = 0; i < subqueries.length; i += 1) {
    const sub = subqueries[i]
    // If this subquery sits inside a CTE or references earlier CTEs, preserve needed CTE header
    let finalSubSql = sub.sql
    if (ctes.length > 0) {
      const subTokens = lexSql(sub.sql)
      const subWords = new Set(
        subTokens
          .filter((t) => t.kind === 'word' || t.kind === 'quoted')
          .map((t) => unquoteIdent(t.text).toLowerCase())
      )
      const neededCteIdxs = new Set<number>()
      ctes.forEach((c, idx) => {
        if (subWords.has(c.name) && !(sub.from >= c.bodyFrom && sub.to <= c.bodyTo)) {
          neededCteIdxs.add(idx)
          for (const dep of collectTransitiveCteDeps(idx, ctes)) {
            neededCteIdxs.add(dep)
          }
        }
      })
      if (neededCteIdxs.size > 0) {
        const prefix = Array.from(neededCteIdxs)
          .sort((a, b) => a - b)
          .map((idx) => ctes[idx].defText)
          .join(',\n')
        finalSubSql = `WITH ${isRecursive ? 'RECURSIVE ' : ''}${prefix}\n${sub.sql}`
      }
    }
    pushCandidate({
      kind: 'inner_subquery',
      label: subqueries.length > 1 ? `内层子查询 #${i + 1}` : '当前子查询',
      badge: '子查询',
      preview: compactPreview(finalSubSql),
      sql: finalSubSql,
      from: sub.from,
      to: sub.to,
      startLine: offsetToLine(lineStarts, sub.from),
      endLine: offsetToLine(lineStarts, sub.to)
    })
  }

  // 3. Enclosing CTE body (if cursor is inside a CTE definition)
  for (let i = 0; i < ctes.length; i += 1) {
    const cte = ctes[i]
    if (clamped >= cte.bodyFrom && clamped <= cte.bodyTo) {
      const depIdxs = collectTransitiveCteDeps(i, ctes)
      const selfReferenced =
        isRecursive &&
        cte.bodyTokens.some(
          (t) =>
            (t.kind === 'word' || t.kind === 'quoted') &&
            unquoteIdent(t.text).toLowerCase() === cte.name
        )
      let runnableCteSql = cte.bodySql
      if (selfReferenced) {
        const allNeeded = [...depIdxs, i]
        const header = allNeeded.map((idx) => ctes[idx].defText).join(',\n')
        runnableCteSql = `WITH RECURSIVE ${header}\nSELECT * FROM ${cte.rawName}`
      } else if (depIdxs.length > 0) {
        const header = depIdxs.map((idx) => ctes[idx].defText).join(',\n')
        runnableCteSql = `WITH ${isRecursive ? 'RECURSIVE ' : ''}${header}\n${cte.bodySql}`
      }
      pushCandidate({
        kind: 'cte_body',
        label: `CTE 公共表表达式：${cte.rawName}`,
        badge: 'CTE',
        preview: compactPreview(runnableCteSql),
        sql: runnableCteSql,
        from: cte.bodyFrom,
        to: cte.bodyTo,
        startLine: offsetToLine(lineStarts, cte.bodyFrom),
        endLine: offsetToLine(lineStarts, cte.bodyTo)
      })
      break
    }
  }

  // 4. Enclosing top-level statement
  const topSql = sql.slice(activeStmt.from, activeStmt.to).trim()
  pushCandidate({
    kind: 'top_statement',
    label: statements.length > 1 ? '当前完整语句' : '完整 SQL 语句',
    badge: '主语句',
    preview: compactPreview(topSql),
    sql: topSql,
    from: activeStmt.from,
    to: activeStmt.to,
    startLine: offsetToLine(lineStarts, activeStmt.from),
    endLine: offsetToLine(lineStarts, activeStmt.to)
  })

  // 5. Full script (when multiple statements exist)
  if (statements.length > 1) {
    const fullFrom = statements[0].from
    const fullTo = statements[statements.length - 1].to
    pushCandidate({
      kind: 'full_script',
      label: `全部脚本（共 ${statements.length} 条语句）`,
      badge: '全部脚本',
      preview: compactPreview(sql.trim()),
      sql: sql.trim(),
      from: fullFrom,
      to: fullTo,
      startLine: offsetToLine(lineStarts, fullFrom),
      endLine: offsetToLine(lineStarts, fullTo)
    })
  }

  return results
}

// ==================== 2. Postfix Suffix Quick Expansion ====================

export interface WebPostfixTemplate {
  suffix: string
  label: string
  description: string
  example: string
  snippetText?: (expr: string) => string
  cursorInsideParens?: boolean
  expand: (expr: string) => string
}

function inferWebPostfixJoinTarget(expr: string): string {
  const segs = expr.split('.')
  const last = (segs[segs.length - 1] || expr).replace(/^[`"\[]|[`"\]]$/g, '')
  const fk = /^(.+)_id$/i.exec(last)
  if (fk && fk[1]) {
    const base = fk[1]
    const target = /y$/i.test(base) && !/[aeiou]y$/i.test(base) ? `${base.slice(0, -1)}ies` : `${base}s`
    return `JOIN ${target} ON ${expr} = ${target}.id`
  }
  if (segs.length > 1) {
    return `JOIN target_table ON ${expr} = target_table.${last}`
  }
  return `JOIN ${expr} ON ${expr}.id = `
}

export const WEB_POSTFIX_TEMPLATES: WebPostfixTemplate[] = [
  {
    suffix: '.sel',
    label: 'SELECT * 快捷查询',
    description: '展开为 SELECT * FROM <表名> LIMIT 100;',
    example: 'orders.sel → SELECT * FROM orders LIMIT 100;',
    expand: (expr) => `SELECT * FROM ${expr} LIMIT 100;`
  },
  {
    suffix: '.cnt',
    label: 'COUNT(*) 行数统计',
    description: '展开为 SELECT COUNT(*) AS total_cnt FROM <表名>;',
    example: 'orders.cnt → SELECT COUNT(*) AS total_cnt FROM orders;',
    expand: (expr) => `SELECT COUNT(*) AS total_cnt FROM ${expr};`
  },
  {
    suffix: '.nn',
    label: 'IS NOT NULL 条件',
    description: '展开为 <字段> IS NOT NULL',
    example: 'u.email.nn → u.email IS NOT NULL',
    expand: (expr) => `${expr} IS NOT NULL`
  },
  {
    suffix: '.null',
    label: 'IS NULL 条件',
    description: '展开为 <字段> IS NULL',
    example: 'deleted_at.null → deleted_at IS NULL',
    expand: (expr) => `${expr} IS NULL`
  },
  {
    suffix: '.in',
    label: 'IN (...) 集合条件',
    description: '展开为 <字段> IN (...)',
    example: 'status.in → status IN ()',
    cursorInsideParens: true,
    snippetText: (expr) => `${expr} IN ($0)`,
    expand: (expr) => `${expr} IN ()`
  },
  {
    suffix: '.join',
    label: 'JOIN 关联模板',
    description: '根据外键列或目标表智能生成 JOIN ... ON ...',
    example: 'o.user_id.join → JOIN users ON o.user_id = users.id',
    expand: (expr) => inferWebPostfixJoinTarget(expr)
  },
  {
    suffix: '.ord',
    label: 'ORDER BY ... DESC',
    description: '展开为 ORDER BY <字段> DESC',
    example: 'created_at.ord → ORDER BY created_at DESC',
    expand: (expr) => `ORDER BY ${expr} DESC`
  },
  {
    suffix: '.desc',
    label: 'ORDER BY ... DESC',
    description: '展开为 ORDER BY <字段> DESC',
    example: 'created_at.desc → ORDER BY created_at DESC',
    expand: (expr) => `ORDER BY ${expr} DESC`
  },
  {
    suffix: '.grp',
    label: 'GROUP BY 分组',
    description: '展开为 GROUP BY <字段>',
    example: 'status.grp → GROUP BY status',
    expand: (expr) => `GROUP BY ${expr}`
  },
  {
    suffix: '.dist',
    label: 'SELECT DISTINCT 去重查询',
    description: '展开为 SELECT DISTINCT <字段> FROM ',
    example: 'status.dist → SELECT DISTINCT status FROM ',
    expand: (expr) => `SELECT DISTINCT ${expr} FROM `
  }
]

export interface PostfixExpandResult {
  template: WebPostfixTemplate
  expression: string
  expandedSnippet: string
  replacedFrom: number
  replacedTo: number
  newText: string
  newCursorOffset: number
}

/**
 * Checks whether the text immediately before `offset` ends with a postfix pattern
 * such as `orders.sel`, `u.email.nn`, `created_at.desc`, `status.grp`, or `orders.cnt`.
 */
export function expandWebPostfixAtOffset(text: string, offset: number): PostfixExpandResult | null {
  if (!text) return null
  const pos = Math.max(0, Math.min(offset, text.length))
  const lineStart = text.lastIndexOf('\n', pos - 1) + 1
  const linePrefix = text.slice(lineStart, pos)

  // Match `<ident or schema.ident or alias.col>.<suffix>` at the end of linePrefix
  const m =
    /((?:`[^`]+`|"[^"]+"|[A-Za-z_][A-Za-z0-9_$]*)(?:\.(?:`[^`]+`|"[^"]+"|[A-Za-z_][A-Za-z0-9_$]*))?)\.([A-Za-z]{2,8})$/.exec(
      linePrefix
    )
  if (!m) return null
  const expr = m[1]
  const rawSuffix = `.${m[2].toLowerCase()}`
  const tpl = WEB_POSTFIX_TEMPLATES.find((t) => t.suffix === rawSuffix)
  if (!tpl) return null

  const replacedFrom = pos - m[0].length
  const replacedTo = pos
  const expandedSnippet = tpl.expand(expr)
  const newText = text.slice(0, replacedFrom) + expandedSnippet + text.slice(replacedTo)
  const newCursorOffset = tpl.cursorInsideParens
    ? replacedFrom + expandedSnippet.length - 1
    : replacedFrom + expandedSnippet.length

  return {
    template: tpl,
    expression: expr,
    expandedSnippet,
    replacedFrom,
    replacedTo,
    newText,
    newCursorOffset
  }
}

export function matchWebPostfixSuggestions(
  linePrefix: string
): Array<{ template: WebPostfixTemplate; expression: string; replaceLen: number; expanded: string }> {
  const m =
    /((?:`[^`]+`|"[^"]+"|[A-Za-z_][A-Za-z0-9_$]*)(?:\.(?:`[^`]+`|"[^"]+"|[A-Za-z_][A-Za-z0-9_$]*))?)\.([A-Za-z]*)$/.exec(
      linePrefix
    )
  if (!m) return []
  const expr = m[1]
  const typed = `.${(m[2] || '').toLowerCase()}`
  const replaceLen = m[0].length
  return WEB_POSTFIX_TEMPLATES.filter((t) => t.suffix.startsWith(typed)).map((t) => ({
    template: t,
    expression: expr,
    replaceLen,
    expanded: t.expand(expr)
  }))
}

// ==================== 3. MyBatis / Hibernate Log One-Click SQL Merger ====================

export interface OrmLogMergeResult {
  success: boolean
  dialectHint: 'MyBatis' | 'Hibernate' | 'Generic'
  mergedSql: string
  statements: string[]
  paramCount: number
  unfilledPlaceholders: number
  message: string
}

const NUMERIC_TYPE_RE = /^(?:int|integer|long|bigint|short|byte|tinyint|smallint|double|float|bigdecimal|decimal|numeric|number)$/i
const BOOL_TYPE_RE = /^(?:boolean|bool|bit)$/i

function formatOrmParamLiteral(rawVal: string, typeHint?: string): string {
  const val = rawVal.trim()
  const hint = (typeHint || '').trim()
  if (val.toLowerCase() === 'null' && (!hint || hint.toLowerCase() === 'null')) {
    return 'NULL'
  }
  if (hint && NUMERIC_TYPE_RE.test(hint)) {
    return /^-?\d+(?:\.\d+)?$/.test(val) ? val : `'${val.replace(/'/g, "''")}'`
  }
  if (hint && BOOL_TYPE_RE.test(hint)) {
    if (/^(?:true|false|0|1)$/i.test(val)) return val.toUpperCase()
  }
  if (!hint) {
    if (/^null$/i.test(val)) return 'NULL'
    if (/^(?:true|false)$/i.test(val)) return val.toUpperCase()
    if (/^-?\d+(?:\.\d+)?$/.test(val)) return val
  }
  return `'${val.replace(/'/g, "''")}'`
}

function parseMyBatisParamsLine(paramStr: string): string[] {
  const trimmed = paramStr.trim()
  if (!trimmed) return []
  const out: string[] = []
  let i = 0
  const n = trimmed.length

  while (i < n) {
    while (i < n && (trimmed[i] === ' ' || trimmed[i] === ',')) i += 1
    if (i >= n) break

    // Match either `null` token or `<value>(<Type>)`
    const rest = trimmed.slice(i)
    const nullMatch = /^null(?=\s*(?:,|$))/i.exec(rest)
    if (nullMatch) {
      out.push('NULL')
      i += nullMatch[0].length
      continue
    }

    // Find next `(<JavaType>)` followed by `,` or end-of-line
    const typedMatch = /^(.*?)\(([A-Za-z0-9_.$]+)\)(?=\s*(?:,|$))/.exec(rest)
    if (typedMatch) {
      out.push(formatOrmParamLiteral(typedMatch[1], typedMatch[2]))
      i += typedMatch[0].length
      continue
    }

    // Fallback: split up to next comma
    const nextComma = trimmed.indexOf(',', i)
    const segment = nextComma === -1 ? trimmed.slice(i) : trimmed.slice(i, nextComma)
    out.push(formatOrmParamLiteral(segment))
    i = nextComma === -1 ? n : nextComma + 1
  }
  return out
}

function substituteSqlPlaceholders(
  sqlTemplate: string,
  params: string[]
): { sql: string; usedCount: number; unfilled: number } {
  let out = ''
  let paramIdx = 0
  let unfilled = 0
  const n = sqlTemplate.length
  let i = 0
  let inSingle = false
  let inDouble = false
  let inLineComment = false
  let inBlockComment = false

  while (i < n) {
    const ch = sqlTemplate[i]
    const next = i + 1 < n ? sqlTemplate[i + 1] : ''

    if (inLineComment) {
      out += ch
      if (ch === '\n') inLineComment = false
      i += 1
      continue
    }
    if (inBlockComment) {
      out += ch
      if (ch === '*' && next === '/') {
        out += '/'
        inBlockComment = false
        i += 2
        continue
      }
      i += 1
      continue
    }
    if (inSingle) {
      out += ch
      if (ch === '\\' && next) {
        out += next
        i += 2
        continue
      }
      if (ch === "'" && next === "'") {
        out += "'"
        i += 2
        continue
      }
      if (ch === "'") inSingle = false
      i += 1
      continue
    }
    if (inDouble) {
      out += ch
      if (ch === '"' && next === '"') {
        out += '"'
        i += 2
        continue
      }
      if (ch === '"') inDouble = false
      i += 1
      continue
    }

    if (ch === '-' && next === '-') {
      inLineComment = true
      out += '--'
      i += 2
      continue
    }
    if (ch === '/' && next === '*') {
      inBlockComment = true
      out += '/*'
      i += 2
      continue
    }
    if (ch === "'") {
      inSingle = true
      out += ch
      i += 1
      continue
    }
    if (ch === '"') {
      inDouble = true
      out += ch
      i += 1
      continue
    }

    if (ch === '?') {
      if (paramIdx < params.length) {
        out += params[paramIdx]
        paramIdx += 1
      } else {
        out += '?'
        unfilled += 1
      }
      i += 1
      continue
    }

    out += ch
    i += 1
  }

  return { sql: out.trim(), usedCount: paramIdx, unfilled }
}

/**
 * Merges MyBatis (`Preparing:` + `Parameters:`) or Hibernate (`Hibernate:` + `binding parameter [n]`)
 * logs into executable SQL statements.
 */
export function mergeOrmLogToSql(rawLog: string): OrmLogMergeResult {
  const text = (rawLog || '').replace(/\r\n/g, '\n').replace(/\r/g, '\n').trim()
  if (!text) {
    return {
      success: false,
      dialectHint: 'Generic',
      mergedSql: '',
      statements: [],
      paramCount: 0,
      unfilledPlaceholders: 0,
      message: '请粘贴包含 Preparing / Parameters 或 Hibernate binding parameter 的日志内容'
    }
  }

  const lines = text.split('\n')

  // 1. Try MyBatis format: `==>  Preparing: ...` + `==> Parameters: ...`
  const mybatisPairs: Array<{ sql: string; params: string[] }> = []
  let pendingMyBatisSql: string | null = null
  for (const line of lines) {
    const prepMatch = /(?:==>\s*)?Preparing:\s*(.+)$/i.exec(line)
    if (prepMatch) {
      if (pendingMyBatisSql !== null) {
        mybatisPairs.push({ sql: pendingMyBatisSql, params: [] })
      }
      pendingMyBatisSql = prepMatch[1].trim()
      continue
    }
    const paramMatch = /(?:==>\s*)?Parameters:\s*(.*)$/i.exec(line)
    if (paramMatch && pendingMyBatisSql !== null) {
      mybatisPairs.push({
        sql: pendingMyBatisSql,
        params: parseMyBatisParamsLine(paramMatch[1])
      })
      pendingMyBatisSql = null
    }
  }
  if (pendingMyBatisSql !== null) {
    mybatisPairs.push({ sql: pendingMyBatisSql, params: [] })
  }

  if (mybatisPairs.length > 0) {
    let totalParams = 0
    let totalUnfilled = 0
    const mergedList = mybatisPairs.map((pair) => {
      const sub = substituteSqlPlaceholders(pair.sql, pair.params)
      totalParams += sub.usedCount
      totalUnfilled += sub.unfilled
      return sub.sql.endsWith(';') ? sub.sql : `${sub.sql};`
    })
    return {
      success: true,
      dialectHint: 'MyBatis',
      mergedSql: mergedList.join('\n\n'),
      statements: mergedList,
      paramCount: totalParams,
      unfilledPlaceholders: totalUnfilled,
      message: `已还原 ${mergedList.length} 条预编译 SQL（合并 ${totalParams} 个参数${totalUnfilled > 0 ? `，另有 ${totalUnfilled} 个未绑定占位符` : ''}）`
    }
  }

  // 2. Try Hibernate format: `Hibernate: select ...` + `binding parameter [1] as [VARCHAR] - [foo]`
  const hibEntries: Array<{ sql: string; params: Map<number, string> }> = []
  let currentHib: { sql: string; params: Map<number, string> } | null = null
  for (const line of lines) {
    const sqlMatch = /Hibernate:\s*(.+)$/i.exec(line)
    if (sqlMatch) {
      currentHib = { sql: sqlMatch[1].trim(), params: new Map() }
      hibEntries.push(currentHib)
      continue
    }
    const bindMatch =
      /binding\s+parameter\s+\[(\d+)\]\s+as\s+\[([^\]]+)\]\s*-\s*\[(.*)\]\s*$/i.exec(line)
    if (bindMatch && currentHib) {
      const idx = parseInt(bindMatch[1], 10)
      const sqlType = bindMatch[2].trim()
      const val = bindMatch[3]
      currentHib.params.set(idx, formatOrmParamLiteral(val, sqlType))
    }
  }

  if (hibEntries.length > 0) {
    let totalParams = 0
    let totalUnfilled = 0
    const mergedList = hibEntries.map((entry) => {
      const maxIdx = Math.max(0, ...Array.from(entry.params.keys()))
      const ordered: string[] = []
      for (let k = 1; k <= maxIdx; k += 1) {
        ordered.push(entry.params.get(k) ?? 'NULL')
      }
      const sub = substituteSqlPlaceholders(entry.sql, ordered)
      totalParams += sub.usedCount
      totalUnfilled += sub.unfilled
      return sub.sql.endsWith(';') ? sub.sql : `${sub.sql};`
    })
    return {
      success: true,
      dialectHint: 'Hibernate',
      mergedSql: mergedList.join('\n\n'),
      statements: mergedList,
      paramCount: totalParams,
      unfilledPlaceholders: totalUnfilled,
      message: `已还原 ${mergedList.length} 条 ORM 日志 SQL（绑定 ${totalParams} 个参数）`
    }
  }

  return {
    success: false,
    dialectHint: 'Generic',
    mergedSql: '',
    statements: [],
    paramCount: 0,
    unfilledPlaceholders: 0,
    message: '未识别到标准 Preparing/Parameters 或 Hibernate binding parameter 日志格式'
  }
}

// ==================== 4. Local Result Set Data Quality Profiling ====================

export interface DataProfileTopValue {
  value: string
  count: number
  pct: number
}

export interface DataProfileColumnSummary {
  columnName: string
  inferredType: 'number' | 'string' | 'datetime' | 'boolean' | 'mixed'
  totalRows: number
  nullCount: number
  nullPct: number
  distinctCount: number
  distinctPct: number
  minValue: string | null
  maxValue: string | null
  avgValue: number | null
  p50Value: number | null
  p95Value: number | null
  minLength: number | null
  maxLength: number | null
  topValues: DataProfileTopValue[]
  qualityFlags: string[]
}

export interface WebDataProfileReport {
  sourceLabel: string
  sampledRows: number
  columnCount: number
  columns: DataProfileColumnSummary[]
}

const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}(?:[ T]\d{2}:\d{2}:\d{2}(?:\.\d+)?)?/
const STRICT_NUM_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/

function percentile(sorted: number[], p: number): number | null {
  if (sorted.length === 0) return null
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.floor((sorted.length - 1) * p)))
  return Math.round(sorted[idx] * 10000) / 10000
}

export function computeWebDataProfile(
  columns: string[],
  rows: Array<Record<string, unknown>>,
  sourceLabel = '当前查询结果集'
): WebDataProfileReport {
  const totalRows = rows.length
  const summaries: DataProfileColumnSummary[] = columns.map((col) => {
    let nullCount = 0
    let numCount = 0
    let dateCount = 0
    let boolCount = 0
    let strCount = 0
    let minLen: number | null = null
    let maxLen: number | null = null
    const freq = new Map<string, number>()
    const nums: number[] = []
    let minLex: string | null = null
    let maxLex: string | null = null

    for (let i = 0; i < totalRows; i += 1) {
      const raw = rows[i]?.[col]
      if (raw === null || raw === undefined || raw === 'NULL' || raw === '') {
        nullCount += 1
        continue
      }
      const str = typeof raw === 'object' ? JSON.stringify(raw) : String(raw)
      const len = str.length
      if (minLen === null || len < minLen) minLen = len
      if (maxLen === null || len > maxLen) maxLen = len

      freq.set(str, (freq.get(str) || 0) + 1)

      if (typeof raw === 'boolean' || /^(?:true|false)$/i.test(str.trim())) {
        boolCount += 1
      } else if (typeof raw === 'number' && Number.isFinite(raw)) {
        numCount += 1
        nums.push(raw)
      } else if (STRICT_NUM_RE.test(str.trim()) && str.trim().length <= 16) {
        const parsed = Number(str.trim())
        if (Number.isFinite(parsed)) {
          numCount += 1
          nums.push(parsed)
        } else {
          strCount += 1
        }
      } else if (ISO_DATE_RE.test(str.trim())) {
        dateCount += 1
      } else {
        strCount += 1
      }

      if (minLex === null || str < minLex) minLex = str
      if (maxLex === null || str > maxLex) maxLex = str
    }

    const nonNull = totalRows - nullCount
    let inferredType: DataProfileColumnSummary['inferredType'] = 'string'
    if (nonNull > 0) {
      if (numCount === nonNull) inferredType = 'number'
      else if (dateCount === nonNull) inferredType = 'datetime'
      else if (boolCount === nonNull) inferredType = 'boolean'
      else if (strCount === nonNull) inferredType = 'string'
      else inferredType = 'mixed'
    }

    let minValue = minLex
    let maxValue = maxLex
    let avgValue: number | null = null
    let p50Value: number | null = null
    let p95Value: number | null = null

    if (nums.length > 0 && inferredType === 'number') {
      nums.sort((a, b) => a - b)
      const sum = nums.reduce((acc, v) => acc + v, 0)
      minValue = String(nums[0])
      maxValue = String(nums[nums.length - 1])
      avgValue = Math.round((sum / nums.length) * 10000) / 10000
      p50Value = percentile(nums, 0.5)
      p95Value = percentile(nums, 0.95)
    }

    const nullPct = totalRows > 0 ? Math.round((nullCount / totalRows) * 1000) / 10 : 0
    const distinctCount = freq.size
    const distinctPct = nonNull > 0 ? Math.round((distinctCount / nonNull) * 1000) / 10 : 0

    const topValues: DataProfileTopValue[] = Array.from(freq.entries())
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .slice(0, 10)
      .map(([value, count]) => ({
        value,
        count,
        pct: nonNull > 0 ? Math.round((count / nonNull) * 1000) / 10 : 0
      }))

    const qualityFlags: string[] = []
    if (totalRows > 0 && nullPct >= 30) qualityFlags.push('高空值率')
    if (nonNull >= 5 && distinctCount === 1) qualityFlags.push('单值常量列')
    if (nonNull >= 3 && distinctCount === nonNull) qualityFlags.push('全唯一/疑似键')

    return {
      columnName: col,
      inferredType,
      totalRows,
      nullCount,
      nullPct,
      distinctCount,
      distinctPct,
      minValue,
      maxValue,
      avgValue,
      p50Value,
      p95Value,
      minLength: minLen,
      maxLength: maxLen,
      topValues,
      qualityFlags
    }
  })

  return {
    sourceLabel,
    sampledRows: totalRows,
    columnCount: columns.length,
    columns: summaries
  }
}

// ==================== 5. Visual EXPLAIN Operator Tree & Flame Graph Parser ====================

export interface WebExplainNode {
  id: string
  parentId: string | null
  depth: number
  operator: string
  relation: string
  accessType: string
  indexName: string
  estimatedRows: number
  actualRows: number | null
  filteredPct: number
  selfCost: number
  totalCost: number
  costPct: number
  actualTimeMs: number | null
  skewRatio: number | null
  extra: string
  warnings: string[]
  severity: 'danger' | 'warning' | 'success' | 'info'
  isBottleneck: boolean
}

export interface WebExplainEdge {
  fromId: string
  toId: string
  label: string
}

export interface WebExplainFlameBar {
  nodeId: string
  label: string
  pct: number
  costLabel: string
  severity: 'danger' | 'warning' | 'success' | 'info'
}

export interface WebVisualExplainPlan {
  nodes: WebExplainNode[]
  edges: WebExplainEdge[]
  flameBars: WebExplainFlameBar[]
  warnings: string[]
  bottleneckNodeId: string | null
  totalEstimatedRows: number
  totalCost: number
  healthScore: number
}

function readCiField(row: Record<string, any>, ...names: string[]): any {
  const keys = Object.keys(row || {})
  for (const name of names) {
    if (row[name] !== undefined) return row[name]
    const lower = name.toLowerCase()
    const hit = keys.find((k) => k.toLowerCase() === lower)
    if (hit !== undefined) return row[hit]
  }
  return undefined
}

function computeAccessWeight(accessType: string, extra: string): number {
  const t = accessType.toUpperCase()
  let weight = 1
  if (t === 'ALL' || t.includes('SEQ SCAN') || t.includes('FULL')) weight = 4.5
  else if (t === 'INDEX') weight = 2.4
  else if (t === 'RANGE') weight = 1.6
  else if (t === 'REF' || t === 'EQ_REF' || t === 'CONST' || t === 'SYSTEM') weight = 1.0
  if (/Using filesort/i.test(extra)) weight *= 1.8
  if (/Using temporary/i.test(extra)) weight *= 2.0
  return weight
}

export function parseWebExplainVisualPlan(explainResult: any): WebVisualExplainPlan {
  const empty: WebVisualExplainPlan = {
    nodes: [],
    edges: [],
    flameBars: [],
    warnings: [],
    bottleneckNodeId: null,
    totalEstimatedRows: 0,
    totalCost: 0,
    healthScore: 100
  }
  if (!explainResult) return empty

  // Support already-structured visual explain nodes if returned by backend
  if (Array.isArray(explainResult.nodes) && explainResult.nodes.length > 0) {
    const rawNodes: WebExplainNode[] = explainResult.nodes.map((n: any, idx: number) => {
      const est = Number(n.estimatedRows ?? n.rows ?? 0)
      const act = n.actualRows != null ? Number(n.actualRows) : null
      const skew =
        act !== null && est > 0 ? Math.max(act / est, est / Math.max(act, 1)) : n.skewRatio ?? null
      const warns: string[] = Array.isArray(n.warnings) ? [...n.warnings] : []
      if (skew !== null && skew >= 10 && !warns.some((w) => w.includes('偏差'))) {
        warns.push(`预估行数偏差 ${skew.toFixed(1)}x`)
      }
      const severity: WebExplainNode['severity'] =
        warns.some((w) => /全表|Seq Scan|偏差|临时表/i.test(w))
          ? 'danger'
          : warns.length > 0
            ? 'warning'
            : 'success'
      return {
        id: String(n.id ?? `n_${idx + 1}`),
        parentId: n.parentId ? String(n.parentId) : null,
        depth: Number(n.depth ?? 0),
        operator: String(n.operator ?? n.selectType ?? 'Scan'),
        relation: String(n.relation ?? n.table ?? '-'),
        accessType: String(n.accessType ?? n.type ?? '-'),
        indexName: String(n.indexName ?? n.key ?? ''),
        estimatedRows: est,
        actualRows: act,
        filteredPct: Number(n.filteredPct ?? n.filtered ?? 100),
        selfCost: Number(n.selfCost ?? n.cost ?? 1),
        totalCost: Number(n.totalCost ?? n.cost ?? 1),
        costPct: Number(n.costPct ?? 0),
        actualTimeMs: n.actualTimeMs != null ? Number(n.actualTimeMs) : null,
        skewRatio: skew !== null ? Math.round(skew * 10) / 10 : null,
        extra: String(n.extra ?? ''),
        warnings: warns,
        severity,
        isBottleneck: Boolean(n.isBottleneck)
      }
    })
    return finalizeExplainPlan(rawNodes)
  }

  const rows: Array<Record<string, any>> = Array.isArray(explainResult.rows) ? explainResult.rows : []
  if (rows.length === 0) return empty

  // Detect PostgreSQL / text-line EXPLAIN (`QUERY PLAN` single column)
  const cols: string[] = Array.isArray(explainResult.columns)
    ? explainResult.columns
    : Object.keys(rows[0] || {})
  if (cols.length === 1 && /query plan|plan/i.test(cols[0])) {
    const planLines = rows.map((r) => String(r[cols[0]] ?? ''))
    const nodes: WebExplainNode[] = []
    const stack: Array<{ indent: number; id: string }> = []
    for (let i = 0; i < planLines.length; i += 1) {
      const line = planLines[i]
      if (!line.trim() || /^(?:Planning|Execution)\s+Time/i.test(line.trim())) continue
      const indent = line.search(/\S/)
      const cleaned = line.trim().replace(/^->\s*/, '')
      const costMatch = /\(cost=([\d.]+)\.\.([\d.]+)\s+rows=(\d+)/i.exec(cleaned)
      const actualMatch = /\(actual\s+time=([\d.]+)\.\.([\d.]+)\s+rows=(\d+)/i.exec(cleaned)
      const relMatch = /\bon\s+([A-Za-z0-9_."`]+)/i.exec(cleaned)
      const opName = cleaned.split(/\s+\(/)[0].trim()
      const estRows = costMatch ? parseInt(costMatch[3], 10) : 1
      const totalCost = costMatch ? parseFloat(costMatch[2]) : Math.max(1, estRows)
      const actRows = actualMatch ? parseInt(actualMatch[3], 10) : null
      const actTime = actualMatch ? parseFloat(actualMatch[2]) : null
      const skew =
        actRows !== null && estRows > 0
          ? Math.round(Math.max(actRows / estRows, estRows / Math.max(actRows, 1)) * 10) / 10
          : null

      while (stack.length > 0 && stack[stack.length - 1].indent >= indent) {
        stack.pop()
      }
      const parentId = stack.length > 0 ? stack[stack.length - 1].id : null
      const depth = stack.length
      const id = `pg_${i + 1}`
      stack.push({ indent, id })

      const warnings: string[] = []
      if (/Seq Scan/i.test(opName)) warnings.push('全表顺序扫描 (Seq Scan)')
      if (/Sort/i.test(opName) && /Disk/i.test(cleaned)) warnings.push('外部磁盘排序')
      if (skew !== null && skew >= 10) warnings.push(`统计信息行数偏差 ${skew}x`)

      nodes.push({
        id,
        parentId,
        depth,
        operator: opName,
        relation: relMatch ? relMatch[1] : '-',
        accessType: /Seq Scan/i.test(opName) ? 'ALL' : /Index/i.test(opName) ? 'INDEX' : 'NODE',
        indexName: /using\s+([A-Za-z0-9_]+)/i.exec(cleaned)?.[1] || '',
        estimatedRows: estRows,
        actualRows: actRows,
        filteredPct: 100,
        selfCost: totalCost,
        totalCost,
        costPct: 0,
        actualTimeMs: actTime,
        skewRatio: skew,
        extra: cleaned,
        warnings,
        severity: warnings.length > 0 ? 'danger' : 'success',
        isBottleneck: false
      })
    }
    return finalizeExplainPlan(nodes)
  }

  // Standard MySQL / TiDB / OceanBase tabular EXPLAIN rows
  const nodes: WebExplainNode[] = []
  let prevIdForDepth: Record<number, string> = {}

  for (let i = 0; i < rows.length; i += 1) {
    const r = rows[i]
    const rawStepId = Number(readCiField(r, 'id') ?? i + 1)
    const selectType = String(readCiField(r, 'select_type', 'selectType') ?? 'SIMPLE')
    const table = String(readCiField(r, 'table', 'object_name', 'relation') ?? `step_${i + 1}`)
    const accessType = String(readCiField(r, 'type', 'access_type', 'operation') ?? '-')
    const keyVal = readCiField(r, 'key', 'index_name')
    const indexName = keyVal && String(keyVal).toUpperCase() !== 'NULL' ? String(keyVal) : ''
    const estRows = Math.max(0, Number(readCiField(r, 'rows', 'estRows', 'cardinality') ?? 0) || 0)
    const actRowsRaw = readCiField(r, 'actual_rows', 'actualRows', 'actRows')
    const actRows = actRowsRaw !== undefined && actRowsRaw !== null && actRowsRaw !== '' ? Number(actRowsRaw) : null
    const filtered = Number(readCiField(r, 'filtered') ?? 100) || 100
    const extra = String(readCiField(r, 'Extra', 'extra', 'operator_info') ?? '')

    const weight = computeAccessWeight(accessType, extra)
    const selfCost = Math.round(Math.max(1, Math.max(estRows, 1) * weight) * 10) / 10
    const skew =
      actRows !== null && estRows > 0
        ? Math.round(Math.max(actRows / estRows, estRows / Math.max(actRows, 1)) * 10) / 10
        : null

    const warnings: string[] = []
    if (accessType.toUpperCase() === 'ALL') {
      warnings.push('全表扫描 (type=ALL)')
    }
    if (/Using filesort/i.test(extra)) {
      warnings.push('文件排序 (Using filesort)')
    }
    if (/Using temporary/i.test(extra)) {
      warnings.push('创建临时表 (Using temporary)')
    }
    if (!indexName && accessType.toUpperCase() !== 'CONST' && accessType.toUpperCase() !== 'SYSTEM' && estRows > 100) {
      warnings.push('未命中有效索引')
    }
    if (skew !== null && skew >= 10) {
      warnings.push(`预估行数偏差 ${skew}x`)
    }

    const depth = Math.max(0, Number.isFinite(rawStepId) ? Math.min(rawStepId - 1, 5) : 0)
    const id = `n_${i + 1}`
    const parentId = i === 0 ? null : prevIdForDepth[Math.max(0, depth - 1)] ?? nodes[i - 1].id
    prevIdForDepth[depth] = id

    const severity: WebExplainNode['severity'] =
      accessType.toUpperCase() === 'ALL' || (skew !== null && skew >= 10)
        ? 'danger'
        : warnings.length > 0
          ? 'warning'
          : indexName
            ? 'success'
            : 'info'

    nodes.push({
      id,
      parentId,
      depth,
      operator: `${selectType} · ${accessType}`,
      relation: table,
      accessType,
      indexName,
      estimatedRows: estRows,
      actualRows: actRows,
      filteredPct: filtered,
      selfCost,
      totalCost: selfCost,
      costPct: 0,
      actualTimeMs: null,
      skewRatio: skew,
      extra,
      warnings,
      severity,
      isBottleneck: false
    })
  }

  return finalizeExplainPlan(nodes)
}

function finalizeExplainPlan(nodes: WebExplainNode[]): WebVisualExplainPlan {
  if (nodes.length === 0) {
    return {
      nodes: [],
      edges: [],
      flameBars: [],
      warnings: [],
      bottleneckNodeId: null,
      totalEstimatedRows: 0,
      totalCost: 0,
      healthScore: 100
    }
  }

  const totalCost = nodes.reduce((sum, n) => sum + Math.max(0.1, n.selfCost), 0)
  const totalEstimatedRows = nodes.reduce((sum, n) => sum + n.estimatedRows, 0)

  let bottleneckNode: WebExplainNode = nodes[0]
  for (const n of nodes) {
    n.costPct = totalCost > 0 ? Math.round((n.selfCost / totalCost) * 1000) / 10 : 0
    if (n.selfCost > bottleneckNode.selfCost || (n.severity === 'danger' && bottleneckNode.severity !== 'danger')) {
      bottleneckNode = n
    }
  }
  bottleneckNode.isBottleneck = true

  const edges: WebExplainEdge[] = []
  for (const n of nodes) {
    if (n.parentId) {
      edges.push({
        fromId: n.parentId,
        toId: n.id,
        label: n.estimatedRows > 0 ? `${n.estimatedRows} 行` : ''
      })
    }
  }

  const flameBars: WebExplainFlameBar[] = [...nodes]
    .sort((a, b) => b.costPct - a.costPct)
    .map((n) => ({
      nodeId: n.id,
      label: `${n.relation} (${n.accessType}${n.indexName ? ` · ${n.indexName}` : ''})`,
      pct: Math.max(4, Math.min(100, n.costPct)),
      costLabel: `${n.costPct}% · 预估 ${n.estimatedRows} 行`,
      severity: n.severity
    }))

  const globalWarnings = Array.from(
    new Set(nodes.flatMap((n) => n.warnings.map((w) => `[${n.relation}] ${w}`)))
  )

  let penalty = 0
  for (const n of nodes) {
    if (n.accessType.toUpperCase() === 'ALL') penalty += 28
    if (/Using filesort/i.test(n.extra)) penalty += 14
    if (/Using temporary/i.test(n.extra)) penalty += 16
    if (n.skewRatio !== null && n.skewRatio >= 10) penalty += 18
  }
  const healthScore = Math.max(15, 100 - Math.min(85, penalty))

  return {
    nodes,
    edges,
    flameBars,
    warnings: globalWarnings,
    bottleneckNodeId: bottleneckNode.id,
    totalEstimatedRows,
    totalCost: Math.round(totalCost * 10) / 10,
    healthScore
  }
}

// ==================== 6. Team Shared Query Named Parameters ====================

export interface TeamQueryParamDef {
  name: string
  label: string
  type: 'string' | 'number' | 'date'
  defaultValue: string
}

/**
 * Extracts `:paramName` placeholders from a SQL template while ignoring PostgreSQL `::cast`,
 * string literals, and comments.
 */
export function extractSqlNamedParams(sqlTemplate: string): TeamQueryParamDef[] {
  if (!sqlTemplate) return []
  const cleaned = sqlTemplate
    .replace(/--[^\n]*/g, ' ')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/'(?:''|\\.|[^'\\])*'/g, "''")
    .replace(/::[A-Za-z_][A-Za-z0-9_]*/g, ' ')

  const seen = new Set<string>()
  const defs: TeamQueryParamDef[] = []
  const re = /(?:^|[^:A-Za-z0-9_]):([A-Za-z_][A-Za-z0-9_]*)\b/g
  let m: RegExpExecArray | null
  while ((m = re.exec(cleaned)) !== null) {
    const name = m[1]
    if (seen.has(name)) continue
    seen.add(name)
    const lower = name.toLowerCase()
    const inferredType: TeamQueryParamDef['type'] =
      /(?:^|_)(?:id|uid|limit|offset|count|num|amount|price|days|hours)(?:$|_)/i.test(lower)
        ? 'number'
        : /(?:date|time|start|end|from|to|day)/i.test(lower)
          ? 'date'
          : 'string'
    defs.push({
      name,
      label: name,
      type: inferredType,
      defaultValue: ''
    })
  }
  return defs
}

export function renderParameterizedSqlPreview(
  sqlTemplate: string,
  values: Record<string, string>,
  paramDefs?: TeamQueryParamDef[]
): string {
  if (!sqlTemplate) return ''
  const typeMap = new Map<string, TeamQueryParamDef['type']>()
  for (const d of paramDefs || []) {
    typeMap.set(d.name, d.type)
  }
  return sqlTemplate.replace(/(^|[^:A-Za-z0-9_]):([A-Za-z_][A-Za-z0-9_]*)\b/g, (full, prefix, name) => {
    const raw = values[name]
    if (raw === undefined || raw === '') return full
    const t = typeMap.get(name)
    if (t === 'number' && /^-?\d+(?:\.\d+)?$/.test(raw.trim())) {
      return `${prefix}${raw.trim()}`
    }
    return `${prefix}'${raw.replace(/'/g, "''")}'`
  })
}

// ==================== 7. Schema Compare Multi-Object Grouping, Rollback DDL & Side-by-Side Diff ====================

export type SchemaObjectKind =
  | 'TABLE'
  | 'VIEW'
  | 'FUNCTION'
  | 'PROCEDURE'
  | 'TRIGGER'
  | 'INDEX'
  | 'CHARSET'

export interface NormalizedSchemaDiffObject {
  key: string
  objectType: SchemaObjectKind
  name: string
  diffType: 'ADDED' | 'REMOVED' | 'MODIFIED'
  changes: string[]
  ddl: string[]
  sourceDdl: string
  targetDdl: string
}

export function groupSchemaCompareObjects(result: any): NormalizedSchemaDiffObject[] {
  if (!result) return []
  const items: NormalizedSchemaDiffObject[] = []
  const seenKeys = new Set<string>()

  const pushObj = (obj: NormalizedSchemaDiffObject) => {
    if (seenKeys.has(obj.key)) return
    seenKeys.add(obj.key)
    items.push(obj)
  }

  // 1. Unified `objects` list if backend provides full multi-object array
  if (Array.isArray(result.objects)) {
    for (const raw of result.objects) {
      const ot = String(raw.objectType || raw.category || 'TABLE').toUpperCase() as SchemaObjectKind
      const name = String(raw.name || raw.objectName || raw.table || '')
      if (!name) continue
      pushObj({
        key: `${ot}:${name}`,
        objectType: ['TABLE', 'VIEW', 'FUNCTION', 'PROCEDURE', 'TRIGGER', 'INDEX', 'CHARSET'].includes(ot)
          ? ot
          : 'TABLE',
        name,
        diffType: (String(raw.type || raw.diffType || 'MODIFIED').toUpperCase() as any) || 'MODIFIED',
        changes: Array.isArray(raw.changes) ? raw.changes : [],
        ddl: Array.isArray(raw.ddl) ? raw.ddl : raw.syncDdl ? [String(raw.syncDdl)] : [],
        sourceDdl: String(raw.sourceDdl || ''),
        targetDdl: String(raw.targetDdl || '')
      })
    }
  }

  // 2. Typed object arrays (views, functions, procedures, triggers, indexes, charsets)
  const typedCollections: Array<[string, SchemaObjectKind]> = [
    ['views', 'VIEW'],
    ['functions', 'FUNCTION'],
    ['procedures', 'PROCEDURE'],
    ['triggers', 'TRIGGER'],
    ['indexes', 'INDEX'],
    ['charsets', 'CHARSET']
  ]
  for (const [field, kind] of typedCollections) {
    const arr = result[field]
    if (!Array.isArray(arr)) continue
    for (const raw of arr) {
      const name = String(raw.name || raw.objectName || raw.table || '')
      if (!name) continue
      pushObj({
        key: `${kind}:${name}`,
        objectType: kind,
        name,
        diffType: (String(raw.type || raw.diffType || 'MODIFIED').toUpperCase() as any) || 'MODIFIED',
        changes: Array.isArray(raw.changes) ? raw.changes : [],
        ddl: Array.isArray(raw.ddl) ? raw.ddl : raw.syncDdl ? [String(raw.syncDdl)] : [],
        sourceDdl: String(raw.sourceDdl || ''),
        targetDdl: String(raw.targetDdl || '')
      })
    }
  }

  // 3. Standard `tables` array + derive synthetic INDEX / CHARSET views for fine-grained inspection
  if (Array.isArray(result.tables)) {
    for (const t of result.tables) {
      const name = String(t.table || t.name || '')
      if (!name) continue
      const changes: string[] = Array.isArray(t.changes) ? t.changes : []
      const ddl: string[] = Array.isArray(t.ddl) ? t.ddl : []
      pushObj({
        key: `TABLE:${name}`,
        objectType: 'TABLE',
        name,
        diffType: (String(t.type || 'MODIFIED').toUpperCase() as any) || 'MODIFIED',
        changes,
        ddl,
        sourceDdl: String(t.sourceDdl || (t.type === 'ADDED' ? ddl.join(';\n') : '')),
        targetDdl: String(t.targetDdl || '')
      })

      // Extract index-specific changes for the Index dimension tab
      const indexChanges = changes.filter((c) => /索引|INDEX|主键/i.test(c))
      const indexDdl = ddl.filter((d) => /\b(?:INDEX|KEY|PRIMARY KEY)\b/i.test(d))
      if (indexChanges.length > 0 && t.type === 'MODIFIED') {
        pushObj({
          key: `INDEX:${name}`,
          objectType: 'INDEX',
          name: `${name} (索引变更)`,
          diffType: 'MODIFIED',
          changes: indexChanges,
          ddl: indexDdl.length > 0 ? indexDdl : ddl,
          sourceDdl: indexDdl.join(';\n'),
          targetDdl: ''
        })
      }

      // Extract charset/collation changes for the Charset dimension tab
      const charsetChanges = changes.filter((c) => /字符集|排序规则|charset|collation/i.test(c))
      const charsetDdl = ddl.filter((d) => /\b(?:CHARSET|CHARACTER SET|COLLATE)\b/i.test(d))
      if (charsetChanges.length > 0) {
        pushObj({
          key: `CHARSET:${name}`,
          objectType: 'CHARSET',
          name: `${name} (字符集/排序规则)`,
          diffType: 'MODIFIED',
          changes: charsetChanges,
          ddl: charsetDdl.length > 0 ? charsetDdl : ddl,
          sourceDdl: charsetDdl.join(';\n'),
          targetDdl: ''
        })
      }
    }
  }

  return items
}

/**
 * Generates best-effort reverse rollback DDL for selected schema sync statements.
 */
export function generateReverseRollbackDdl(statements: string[]): string {
  const out: string[] = [
    '-- ============================================================',
    '-- 结构同步逆向回滚脚本（自动生成，执行前请 DBA 复核数据备份）',
    '-- ============================================================'
  ]

  for (const rawStmt of statements) {
    const stmt = (rawStmt || '').trim().replace(/;+\s*$/, '')
    if (!stmt || stmt.startsWith('--')) continue

    const createTable = /^CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"\w.$]+)/i.exec(stmt)
    if (createTable) {
      out.push(`DROP TABLE IF EXISTS ${createTable[1]};`)
      continue
    }

    const createView = /^CREATE\s+(?:OR\s+REPLACE\s+)?VIEW\s+([`"\w.$]+)/i.exec(stmt)
    if (createView) {
      out.push(`DROP VIEW IF EXISTS ${createView[1]};`)
      continue
    }

    const createFunc = /^CREATE\s+(?:OR\s+REPLACE\s+)?(FUNCTION|PROCEDURE|TRIGGER)\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"\w.$]+)/i.exec(stmt)
    if (createFunc) {
      out.push(`DROP ${createFunc[1].toUpperCase()} IF EXISTS ${createFunc[2]};`)
      continue
    }

    const createIdx = /^CREATE\s+(?:UNIQUE\s+)?INDEX\s+([`"\w.$]+)\s+ON\s+([`"\w.$]+)/i.exec(stmt)
    if (createIdx) {
      out.push(`DROP INDEX ${createIdx[1]} ON ${createIdx[2]};`)
      continue
    }

    const addCol = /^ALTER\s+TABLE\s+([`"\w.$]+)\s+ADD\s+(?:COLUMN\s+)?([`"\w$]+)/i.exec(stmt)
    if (addCol && !/^(?:INDEX|KEY|UNIQUE|PRIMARY|CONSTRAINT|FOREIGN)$/i.test(addCol[2].replace(/[`"]/g, ''))) {
      out.push(`ALTER TABLE ${addCol[1]} DROP COLUMN ${addCol[2]};`)
      continue
    }

    const addIdx = /^ALTER\s+TABLE\s+([`"\w.$]+)\s+ADD\s+(?:UNIQUE\s+)?(?:INDEX|KEY)\s+([`"\w$]+)/i.exec(stmt)
    if (addIdx) {
      out.push(`ALTER TABLE ${addIdx[1]} DROP INDEX ${addIdx[2]};`)
      continue
    }

    const dropIdx = /^ALTER\s+TABLE\s+([`"\w.$]+)\s+DROP\s+(?:INDEX|KEY)\s+([`"\w$]+)/i.exec(stmt)
    if (dropIdx) {
      out.push(`-- 请根据目标库变更前快照重建索引 ${dropIdx[2]} ON ${dropIdx[1]}（原始语句：${stmt}）`)
      continue
    }

    out.push(`-- 需结合目标库变更前结构定义人工核对逆向回滚：${stmt};`)
  }

  return out.join('\n')
}

export interface SideBySideDiffRow {
  leftLineNo: number | null
  leftText: string
  leftType: 'CONTEXT' | 'REMOVED' | 'EMPTY'
  rightLineNo: number | null
  rightText: string
  rightType: 'CONTEXT' | 'ADDED' | 'EMPTY'
}

export function buildSideBySideDdlDiff(leftSql: string, rightSql: string): {
  rows: SideBySideDiffRow[]
  addedCount: number
  removedCount: number
  unchangedCount: number
} {
  const diff = computeSqlLineDiff(leftSql || '', rightSql || '')
  const rows: SideBySideDiffRow[] = []

  let i = 0
  while (i < diff.lines.length) {
    const line = diff.lines[i]
    if (line.type === 'CONTEXT') {
      rows.push({
        leftLineNo: line.oldLineNo,
        leftText: line.text,
        leftType: 'CONTEXT',
        rightLineNo: line.newLineNo,
        rightText: line.text,
        rightType: 'CONTEXT'
      })
      i += 1
      continue
    }

    // Collect contiguous REMOVED + ADDED block and align side by side
    const removed: typeof diff.lines = []
    const added: typeof diff.lines = []
    while (i < diff.lines.length && diff.lines[i].type === 'REMOVED') {
      removed.push(diff.lines[i])
      i += 1
    }
    while (i < diff.lines.length && diff.lines[i].type === 'ADDED') {
      added.push(diff.lines[i])
      i += 1
    }
    const maxLen = Math.max(removed.length, added.length)
    for (let k = 0; k < maxLen; k += 1) {
      const r = removed[k]
      const a = added[k]
      rows.push({
        leftLineNo: r ? r.oldLineNo : null,
        leftText: r ? r.text : '',
        leftType: r ? 'REMOVED' : 'EMPTY',
        rightLineNo: a ? a.newLineNo : null,
        rightText: a ? a.text : '',
        rightType: a ? 'ADDED' : 'EMPTY'
      })
    }
  }

  return {
    rows,
    addedCount: diff.addedCount,
    removedCount: diff.removedCount,
    unchangedCount: diff.unchangedCount
  }
}
