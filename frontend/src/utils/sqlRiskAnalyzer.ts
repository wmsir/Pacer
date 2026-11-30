/**
 * 词法感知 SQL 静态风险分析器（语句级）：
 *  - 逐字符词法扫描，正确跳过 `--`、`#`、`/* ... *\/` 注释，
 *    以及 `'...'`（支持 `''` 与 `\'`）、`"..."`、`` `...` ``、PostgreSQL `$tag$...$tag$` 字符串；
 *  - 仅在顶层（括号深度为 0）`;` 处切分语句，并记录每条语句的 1-based 行列范围、
 *    前导注释、行内/同行尾注释与非注释 token 列表；
 *  - 基于真实 token 执行高/中/低三级静态风险审查，消除逐行正则误报。
 */

export type SqlTokenKind = 'word' | 'string' | 'quoted_ident' | 'number' | 'symbol'

export interface SqlToken {
  kind: SqlTokenKind
  text: string
  upper: string
  offset: number
  endOffset: number
  startLine: number
  startCol: number
  endLine: number
  endCol: number
  /** 当前 token 所处的圆括号嵌套深度（0 表示顶层） */
  depth: number
  /** 是否紧跟在 `.` 之后（限定标识符如 u.order） */
  afterDot: boolean
  /** 是否紧跟在 `.` 之前（限定前缀如 order.id） */
  beforeDot: boolean
}

export type SqlCommentKind = 'dash' | 'hash' | 'block'

export interface SqlComment {
  kind: SqlCommentKind
  text: string
  offset: number
  endOffset: number
  startLine: number
  startCol: number
  endLine: number
  endCol: number
}

export interface SqlStatement {
  startLine: number
  startCol: number
  endLine: number
  endCol: number
  firstTokenOffset: number
  lastTokenOffset: number
  leadingComments: SqlComment[]
  inlineComments: SqlComment[]
  tokens: SqlToken[]
}

export type SqlRiskLevel = 'HIGH' | 'MEDIUM' | 'LOW'

export interface SqlRiskItem {
  line: number
  col: number
  endLine: number
  endCol: number
  level: SqlRiskLevel
  levelText: string
  snippet: string
  reason: string
  suggestion: string
  canAutoFix: boolean
}

export interface SqlAnalysisResult {
  statements: SqlStatement[]
  stmtCount: number
  dmlCount: number
  risks: SqlRiskItem[]
}

/** 书写规范（LOW）检查的核心 SQL 关键字集合（全小写形式） */
export const SQL_STYLE_KEYWORDS: ReadonlySet<string> = new Set([
  'select', 'insert', 'update', 'delete',
  'from', 'where', 'into', 'values', 'set',
  'join', 'order', 'group', 'limit',
  'alter', 'create', 'table',
])

const DML_VERBS: ReadonlySet<string> = new Set([
  'INSERT', 'UPDATE', 'DELETE', 'REPLACE', 'MERGE',
])

const CTE_MAIN_VERBS: ReadonlySet<string> = new Set([
  'SELECT', 'INSERT', 'UPDATE', 'DELETE', 'REPLACE', 'MERGE',
])

const SELECT_LIST_TERMINATORS: ReadonlySet<string> = new Set([
  'FROM', 'INTO', 'WHERE', 'GROUP', 'HAVING', 'ORDER', 'LIMIT',
  'UNION', 'EXCEPT', 'INTERSECT', 'WINDOW', 'QUALIFY', 'FOR', 'FETCH',
])

const SELECT_WILDCARD_PRECEDERS: ReadonlySet<string> = new Set([
  'SELECT', 'DISTINCT', 'DISTINCTROW', 'ALL', 'STRAIGHT_JOIN',
  'HIGH_PRIORITY', 'SQL_SMALL_RESULT', 'SQL_BIG_RESULT',
  'SQL_BUFFER_RESULT', 'SQL_NO_CACHE', 'SQL_CACHE', 'SQL_CALC_FOUND_ROWS',
  'PERCENT',
])

/** ALTER TABLE ... DROP 后非删除列的 DDL 关键字 */
const ALTER_DROP_NON_COLUMN_TARGETS: ReadonlySet<string> = new Set([
  'INDEX', 'KEY', 'PRIMARY', 'FOREIGN', 'CONSTRAINT', 'CHECK',
  'PARTITION', 'DEFAULT', 'NOT', 'IDENTITY', 'EXPRESSION',
  'TRIGGER', 'RULE', 'POLICY', 'STATISTICS', 'FULLTEXT', 'SPATIAL', 'UNIQUE',
])

const isWordStart = (c: string) => (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c === '_'
const isWordChar = (c: string) =>
  isWordStart(c) || (c >= '0' && c <= '9') || c === '$'
const isDigit = (c: string) => c >= '0' && c <= '9'
const isSpace = (c: string) =>
  c === ' ' || c === '\t' || c === '\n' || c === '\r' || c === '\f' || c === '\v'

function extractLeadingComments(pendingComments: SqlComment[], stmtStartLine: number): SqlComment[] {
  if (pendingComments.length === 0) return []
  const picked: SqlComment[] = []
  let anchorLine = stmtStartLine
  // 允许注释块与语句首行之间最多隔 1 个空行；多行连续注释块内部允许紧邻（0 空行）
  let maxGap = 1
  for (let k = pendingComments.length - 1; k >= 0; k--) {
    const cmt = pendingComments[k]
    const blankLines = anchorLine - cmt.endLine - 1
    if (blankLines <= maxGap) {
      picked.push(cmt)
      anchorLine = cmt.startLine
      maxGap = 0
    } else {
      break
    }
  }
  picked.reverse()
  return picked
}

function finalizeTokensDotFlags(tokens: SqlToken[]): void {
  for (let i = 0; i < tokens.length; i++) {
    const prev = i > 0 ? tokens[i - 1] : null
    const next = i + 1 < tokens.length ? tokens[i + 1] : null
    tokens[i].afterDot = prev !== null && prev.kind === 'symbol' && prev.text === '.'
    tokens[i].beforeDot = next !== null && next.kind === 'symbol' && next.text === '.'
  }
}

/**
 * 词法扫描并将 SQL 切分为真实语句列表。
 */
export function parseSqlStatements(sql: string): SqlStatement[] {
  if (!sql) return []
  const src = sql
  const n = src.length
  const statements: SqlStatement[] = []

  let i = 0
  let line = 1
  let col = 1
  let parenDepth = 0

  let currentTokens: SqlToken[] = []
  let currentInlineComments: SqlComment[] = []
  let pendingComments: SqlComment[] = []
  // 刚结束的语句及分号所在行，用于判定分号同行尾部注释归属
  let lastStatement: SqlStatement | null = null
  let lastStmtSemiLine = -1
  let trailingCandidateComments: SqlComment[] = []

  const advanceTo = (target: number) => {
    while (i < target) {
      const ch = src[i]
      if (ch === '\r') {
        if (i + 1 < target && src[i + 1] === '\n') {
          i += 2
        } else {
          i += 1
        }
        line++
        col = 1
      } else if (ch === '\n') {
        i += 1
        line++
        col = 1
      } else {
        i += 1
        col++
      }
    }
  }

  const flushTrailingToPrevious = () => {
    if (trailingCandidateComments.length > 0 && lastStatement) {
      lastStatement.inlineComments.push(...trailingCandidateComments)
    }
    trailingCandidateComments = []
    lastStmtSemiLine = -1
  }

  const flushStatement = (semiLine: number) => {
    if (currentTokens.length === 0) {
      // 空语句（例如连续 ;; 或仅注释后跟 ;）：不影响紧邻语句的前导注释判断，仅清理无效状态
      return
    }
    finalizeTokensDotFlags(currentTokens)
    const first = currentTokens[0]
    const last = currentTokens[currentTokens.length - 1]
    const stmt: SqlStatement = {
      startLine: first.startLine,
      startCol: first.startCol,
      endLine: last.endLine,
      endCol: last.endCol,
      firstTokenOffset: first.offset,
      lastTokenOffset: last.endOffset,
      leadingComments: extractLeadingComments(pendingComments, first.startLine),
      inlineComments: currentInlineComments,
      tokens: currentTokens,
    }
    statements.push(stmt)
    lastStatement = stmt
    lastStmtSemiLine = semiLine
    currentTokens = []
    currentInlineComments = []
    pendingComments = []
    parenDepth = 0
  }

  const pushComment = (cmt: SqlComment) => {
    if (currentTokens.length > 0) {
      currentInlineComments.push(cmt)
      return
    }
    if (lastStatement && lastStmtSemiLine === cmt.startLine && pendingComments.length === 0) {
      if (cmt.kind === 'dash' || cmt.kind === 'hash') {
        // 行注释延续至行尾，必然归属上一条语句同行尾部
        if (trailingCandidateComments.length > 0) {
          lastStatement.inlineComments.push(...trailingCandidateComments)
          trailingCandidateComments = []
        }
        lastStatement.inlineComments.push(cmt)
        lastStmtSemiLine = -1
      } else {
        trailingCandidateComments.push(cmt)
      }
      return
    }
    if (trailingCandidateComments.length > 0 && cmt.startLine > lastStmtSemiLine) {
      flushTrailingToPrevious()
    }
    pendingComments.push(cmt)
  }

  const pushToken = (tok: SqlToken) => {
    if (currentTokens.length === 0 && trailingCandidateComments.length > 0) {
      if (tok.startLine === lastStmtSemiLine) {
        // 同一行在 /* ... */ 之后立即出现新语句，注释属于新语句前导注释
        pendingComments = [...trailingCandidateComments, ...pendingComments]
        trailingCandidateComments = []
        lastStmtSemiLine = -1
      } else {
        flushTrailingToPrevious()
      }
    } else if (currentTokens.length === 0 && lastStmtSemiLine !== -1 && tok.startLine > lastStmtSemiLine) {
      lastStmtSemiLine = -1
    }
    currentTokens.push(tok)
  }

  while (i < n) {
    const c = src[i]
    const next = i + 1 < n ? src[i + 1] : ''

    // 空白字符
    if (isSpace(c)) {
      if (c === '\r' && next === '\n') {
        i += 2
        line++
        col = 1
      } else if (c === '\n' || c === '\r') {
        i += 1
        line++
        col = 1
      } else {
        i += 1
        col++
      }
      continue
    }

    // 行注释：-- 或 #
    if ((c === '-' && next === '-') || c === '#') {
      const startOffset = i
      const startLine = line
      const startCol = col
      let j = i + (c === '#' ? 1 : 2)
      while (j < n && src[j] !== '\n' && src[j] !== '\r') j++
      advanceTo(j)
      pushComment({
        kind: c === '#' ? 'hash' : 'dash',
        text: src.slice(startOffset, j),
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
      })
      continue
    }

    // 块注释 /* ... */
    if (c === '/' && next === '*') {
      const startOffset = i
      const startLine = line
      const startCol = col
      const endIdx = src.indexOf('*/', i + 2)
      const j = endIdx === -1 ? n : endIdx + 2
      advanceTo(j)
      pushComment({
        kind: 'block',
        text: src.slice(startOffset, j),
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
      })
      continue
    }

    // 单引号字符串（支持 '' 与 \' 转义）
    if (c === '\'') {
      const startOffset = i
      const startLine = line
      const startCol = col
      let j = i + 1
      while (j < n) {
        if (src[j] === '\\' && j + 1 < n) {
          j += 2
          continue
        }
        if (src[j] === '\'') {
          if (src[j + 1] === '\'') {
            j += 2
            continue
          }
          j++
          break
        }
        j++
      }
      advanceTo(j)
      const text = src.slice(startOffset, j)
      pushToken({
        kind: 'string',
        text,
        upper: text,
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
        depth: parenDepth,
        afterDot: false,
        beforeDot: false,
      })
      continue
    }

    // 双引号 / 反引号标识符或字符串（支持成对转义及双引号内 \" 转义）
    if (c === '"' || c === '`') {
      const startOffset = i
      const startLine = line
      const startCol = col
      let j = i + 1
      while (j < n) {
        if (c === '"' && src[j] === '\\' && j + 1 < n) {
          j += 2
          continue
        }
        if (src[j] === c) {
          if (src[j + 1] === c) {
            j += 2
            continue
          }
          j++
          break
        }
        j++
      }
      advanceTo(j)
      const text = src.slice(startOffset, j)
      pushToken({
        kind: 'quoted_ident',
        text,
        upper: text,
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
        depth: parenDepth,
        afterDot: false,
        beforeDot: false,
      })
      continue
    }

    // PostgreSQL 美元引号字符串 $$...$$ 或 $tag$...$tag$
    if (c === '$') {
      const m = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(src.slice(i, i + 64))
      if (m) {
        const startOffset = i
        const startLine = line
        const startCol = col
        const tag = m[0]
        const endIdx = src.indexOf(tag, i + tag.length)
        const j = endIdx === -1 ? n : endIdx + tag.length
        advanceTo(j)
        const text = src.slice(startOffset, j)
        pushToken({
          kind: 'string',
          text,
          upper: text,
          offset: startOffset,
          endOffset: j,
          startLine,
          startCol,
          endLine: line,
          endCol: col,
          depth: parenDepth,
          afterDot: false,
          beforeDot: false,
        })
        continue
      }
    }

    // 顶层分号：切分语句
    if (c === ';' && parenDepth === 0) {
      const semiLine = line
      i++
      col++
      flushStatement(semiLine)
      continue
    }

    // 数字字面量（含 3.14 / 1e5 / 0x1F）
    if (isDigit(c)) {
      const startOffset = i
      const startLine = line
      const startCol = col
      let j = i + 1
      while (j < n && (isWordChar(src[j]) || src[j] === '.')) j++
      advanceTo(j)
      const text = src.slice(startOffset, j)
      pushToken({
        kind: 'number',
        text,
        upper: text.toUpperCase(),
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
        depth: parenDepth,
        afterDot: false,
        beforeDot: false,
      })
      continue
    }

    // 标识符 / 关键字
    if (isWordStart(c)) {
      const startOffset = i
      const startLine = line
      const startCol = col
      let j = i + 1
      while (j < n && isWordChar(src[j])) j++
      advanceTo(j)
      const text = src.slice(startOffset, j)
      pushToken({
        kind: 'word',
        text,
        upper: text.toUpperCase(),
        offset: startOffset,
        endOffset: j,
        startLine,
        startCol,
        endLine: line,
        endCol: col,
        depth: parenDepth,
        afterDot: false,
        beforeDot: false,
      })
      continue
    }

    // 圆括号与其它符号
    const startOffset = i
    const startLine = line
    const startCol = col
    let tokenDepth = parenDepth
    if (c === ')') {
      parenDepth = Math.max(0, parenDepth - 1)
      tokenDepth = parenDepth
    }
    i++
    col++
    pushToken({
      kind: 'symbol',
      text: c,
      upper: c,
      offset: startOffset,
      endOffset: i,
      startLine,
      startCol,
      endLine: line,
      endCol: col,
      depth: tokenDepth,
      afterDot: false,
      beforeDot: false,
    })
    if (c === '(') {
      parenDepth++
    }
  }

  flushTrailingToPrevious()
  flushStatement(-1)

  return statements
}

function isTopLevelKeyword(tok: SqlToken, upperWord: string): boolean {
  return (
    tok.kind === 'word' &&
    tok.depth === 0 &&
    !tok.afterDot &&
    !tok.beforeDot &&
    tok.upper === upperWord
  )
}

/**
 * 识别语句的主动词（支持 WITH ... CTE 语法）。
 */
function findMainVerbIndex(tokens: SqlToken[]): number {
  if (tokens.length === 0) return -1
  const first = tokens[0]
  if (first.kind !== 'word') return 0
  if (first.upper !== 'WITH') return 0

  for (let i = 1; i < tokens.length; i++) {
    const tok = tokens[i]
    if (
      tok.kind === 'word' &&
      tok.depth === 0 &&
      !tok.afterDot &&
      !tok.beforeDot &&
      CTE_MAIN_VERBS.has(tok.upper)
    ) {
      const next = i + 1 < tokens.length ? tokens[i + 1] : null
      // 跳过碰巧与关键字同名的 CTE 名称（后跟 AS 或 (）
      if (next && (next.upper === 'AS' || next.text === '(')) continue
      return i
    }
  }
  return 0
}

function buildCompactSnippet(sql: string, from: number, to: number, maxLen = 54): string {
  const collapsed = sql.slice(from, to).replace(/\s+/g, ' ').trim()
  if (collapsed.length <= maxLen) return collapsed
  return `${collapsed.slice(0, maxLen - 1)}…`
}

function extractLineSnippet(lines: string[], lineNum: number, maxLen = 50): string {
  const raw = (lines[lineNum - 1] ?? '').trim()
  if (raw.length <= maxLen) return raw
  return `${raw.slice(0, maxLen - 1)}…`
}

function isAlterTableStatement(tokens: SqlToken[]): number {
  if (tokens.length < 2) return -1
  if (!isTopLevelKeyword(tokens[0], 'ALTER')) return -1
  if (isTopLevelKeyword(tokens[1], 'TABLE')) return 1
  if (
    tokens.length >= 3 &&
    isTopLevelKeyword(tokens[1], 'IGNORE') &&
    isTopLevelKeyword(tokens[2], 'TABLE')
  ) {
    return 2
  }
  return -1
}

function findAlterDropColumnSpan(
  tokens: SqlToken[],
  tableKeywordIdx: number
): { start: SqlToken; end: SqlToken } | null {
  for (let i = tableKeywordIdx + 1; i < tokens.length; i++) {
    const tok = tokens[i]
    if (!isTopLevelKeyword(tok, 'DROP')) continue

    const next = i + 1 < tokens.length ? tokens[i + 1] : null
    if (!next || next.depth !== 0) continue

    if (next.kind === 'word' && !next.afterDot && next.upper === 'COLUMN') {
      // ALTER TABLE t DROP COLUMN [IF EXISTS] col
      let endTok = next
      let cursor = i + 2
      if (
        cursor + 1 < tokens.length &&
        tokens[cursor].kind === 'word' &&
        tokens[cursor].upper === 'IF' &&
        tokens[cursor + 1].kind === 'word' &&
        tokens[cursor + 1].upper === 'EXISTS'
      ) {
        cursor += 2
      }
      if (cursor < tokens.length && (tokens[cursor].kind === 'word' || tokens[cursor].kind === 'quoted_ident')) {
        endTok = tokens[cursor]
      }
      return { start: tok, end: endTok }
    }

    if (next.kind === 'quoted_ident') {
      return { start: tok, end: next }
    }

    if (next.kind === 'word' && !next.afterDot) {
      if (ALTER_DROP_NON_COLUMN_TARGETS.has(next.upper)) {
        continue
      }
      // 例如 MySQL 简写：ALTER TABLE t DROP col_name
      return { start: tok, end: next }
    }
  }
  return null
}

function findSelectStarSpan(tokens: SqlToken[]): { start: SqlToken; end: SqlToken } | null {
  const inSelectListAtDepth = new Map<number, boolean>()

  for (let i = 0; i < tokens.length; i++) {
    const tok = tokens[i]

    if (tok.kind === 'symbol' && tok.text === ')') {
      inSelectListAtDepth.delete(tok.depth + 1)
      continue
    }

    if (tok.kind === 'word' && !tok.afterDot && !tok.beforeDot) {
      if (tok.upper === 'SELECT') {
        inSelectListAtDepth.set(tok.depth, true)
        continue
      }
      if (SELECT_LIST_TERMINATORS.has(tok.upper)) {
        inSelectListAtDepth.set(tok.depth, false)
        continue
      }
    }

    if (tok.kind === 'symbol' && tok.text === '*' && inSelectListAtDepth.get(tok.depth) === true) {
      const prev = i > 0 ? tokens[i - 1] : null
      if (!prev) continue

      // SELECT alias.* 或 SELECT db.tbl.*
      if (prev.kind === 'symbol' && prev.text === '.') {
        const qual = i >= 2 ? tokens[i - 2] : null
        if (qual && (qual.kind === 'word' || qual.kind === 'quoted_ident')) {
          let startIdx = i - 2
          while (
            startIdx >= 2 &&
            tokens[startIdx - 1].kind === 'symbol' &&
            tokens[startIdx - 1].text === '.' &&
            (tokens[startIdx - 2].kind === 'word' || tokens[startIdx - 2].kind === 'quoted_ident')
          ) {
            startIdx -= 2
          }
          return { start: tokens[startIdx], end: tok }
        }
        continue
      }

      // SELECT * / SELECT DISTINCT * / SELECT id, * / SELECT TOP 10 *
      if (prev.kind === 'symbol' && prev.text === ',') {
        return { start: tok, end: tok }
      }
      if (prev.kind === 'word' && !prev.afterDot && SELECT_WILDCARD_PRECEDERS.has(prev.upper)) {
        return { start: tok, end: tok }
      }
      if (
        prev.kind === 'number' &&
        i >= 2 &&
        tokens[i - 2].kind === 'word' &&
        tokens[i - 2].upper === 'TOP'
      ) {
        return { start: tok, end: tok }
      }
    }
  }

  return null
}

function hasExpectedRowsComment(stmt: SqlStatement): boolean {
  const isAllowedComment = (c: SqlComment) => c.kind === 'dash' || c.kind === 'block'
  return stmt.leadingComments.some(isAllowedComment) || stmt.inlineComments.some(isAllowedComment)
}

/**
 * 对 SQL 脚本进行词法切分、语句统计及高/中/低三级静态风险审查。
 */
export function analyzeSqlStatements(sql: string): SqlAnalysisResult {
  if (!sql || !sql.trim()) {
    return { statements: [], stmtCount: 0, dmlCount: 0, risks: [] }
  }

  const statements = parseSqlStatements(sql)
  const lines = sql.split(/\r?\n/)
  const risks: SqlRiskItem[] = []
  let dmlCount = 0

  for (const stmt of statements) {
    const tokens = stmt.tokens
    if (tokens.length === 0) continue

    const mainVerbIdx = findMainVerbIndex(tokens)
    const mainVerb = mainVerbIdx >= 0 ? tokens[mainVerbIdx] : tokens[0]
    const verbUpper = mainVerb.kind === 'word' ? mainVerb.upper : ''
    const stmtSnippet = buildCompactSnippet(sql, stmt.firstTokenOffset, stmt.lastTokenOffset)

    if (DML_VERBS.has(verbUpper)) {
      dmlCount++
    }

    // ==================== 1. HIGH 高危规则 ====================
    // 1.1 DROP TABLE / DROP DATABASE / DROP SCHEMA
    if (verbUpper === 'DROP') {
      let targetIdx = mainVerbIdx + 1
      if (
        targetIdx < tokens.length &&
        tokens[targetIdx].kind === 'word' &&
        (tokens[targetIdx].upper === 'TEMPORARY' || tokens[targetIdx].upper === 'TEMP')
      ) {
        targetIdx++
      }
      const targetTok = targetIdx < tokens.length ? tokens[targetIdx] : null
      if (
        targetTok &&
        targetTok.kind === 'word' &&
        (targetTok.upper === 'TABLE' || targetTok.upper === 'DATABASE' || targetTok.upper === 'SCHEMA')
      ) {
        risks.push({
          line: stmt.startLine,
          col: stmt.startCol,
          endLine: stmt.endLine,
          endCol: stmt.endCol,
          level: 'HIGH',
          levelText: '高风险 (拦截)',
          snippet: stmtSnippet,
          reason: '检测到破坏性 DROP 指令，将彻底销毁物理表/库/模式，不可恢复！',
          suggestion: '严禁在线执行 DROP。建议将物理表更名为 _bak 备份表，或提交 DBA 离线归档流程。',
          canAutoFix: false,
        })
      }
    }

    // 1.2 TRUNCATE
    if (verbUpper === 'TRUNCATE') {
      risks.push({
        line: stmt.startLine,
        col: stmt.startCol,
        endLine: stmt.endLine,
        endCol: stmt.endCol,
        level: 'HIGH',
        levelText: '高风险 (拦截)',
        snippet: stmtSnippet,
        reason: '检测到 TRUNCATE 指令，将重置数据页并绕过行级事务日志，数据无法恢复！',
        suggestion: '如需清空数据，请使用带 WHERE 条件与 LIMIT 的分批 DELETE 语句。',
        canAutoFix: false,
      })
    }

    // 1.3 DELETE 无顶层 WHERE
    if (verbUpper === 'DELETE') {
      let hasTopWhere = false
      for (let i = mainVerbIdx + 1; i < tokens.length; i++) {
        if (isTopLevelKeyword(tokens[i], 'WHERE')) {
          hasTopWhere = true
          break
        }
      }
      if (!hasTopWhere) {
        risks.push({
          line: stmt.startLine,
          col: stmt.startCol,
          endLine: stmt.endLine,
          endCol: stmt.endCol,
          level: 'HIGH',
          levelText: '高风险 (无条件删除)',
          snippet: stmtSnippet,
          reason: 'DELETE 语句缺少 WHERE 过滤子句，执行将清空整张表全部行数据！',
          suggestion: '必须补充明确的 WHERE 条件主键范围，并在上方添加 -- 1 安全行数注释。',
          canAutoFix: false,
        })
      }
    }

    // 1.4 UPDATE 含 SET 且无顶层 WHERE
    if (verbUpper === 'UPDATE') {
      let setIdx = -1
      for (let i = mainVerbIdx + 1; i < tokens.length; i++) {
        if (isTopLevelKeyword(tokens[i], 'SET')) {
          setIdx = i
          break
        }
      }
      if (setIdx !== -1) {
        let hasTopWhere = false
        for (let i = setIdx + 1; i < tokens.length; i++) {
          if (isTopLevelKeyword(tokens[i], 'WHERE')) {
            hasTopWhere = true
            break
          }
        }
        if (!hasTopWhere) {
          risks.push({
            line: stmt.startLine,
            col: stmt.startCol,
            endLine: stmt.endLine,
            endCol: stmt.endCol,
            level: 'HIGH',
            levelText: '高风险 (无条件更新)',
            snippet: stmtSnippet,
            reason: 'UPDATE 语句缺少 WHERE 过滤子句，执行将全表字段覆盖更新！',
            suggestion: '必须严格指定 WHERE 匹配字段；单条更新务必加上主键 ID。',
            canAutoFix: false,
          })
        }
      }
    }

    // 1.5 ALTER TABLE ... DROP COLUMN (或 DROP col)
    const alterTableIdx = isAlterTableStatement(tokens)
    if (alterTableIdx !== -1) {
      const dropColSpan = findAlterDropColumnSpan(tokens, alterTableIdx)
      if (dropColSpan) {
        risks.push({
          line: dropColSpan.start.startLine,
          col: dropColSpan.start.startCol,
          endLine: dropColSpan.end.endLine,
          endCol: dropColSpan.end.endCol,
          level: 'HIGH',
          levelText: '高风险 (删除字段)',
          snippet: buildCompactSnippet(sql, dropColSpan.start.offset, dropColSpan.end.endOffset),
          reason: '线上删除表字段容易引发存量应用读取报 Unknown column 错误！',
          suggestion: '需分步执行：先将应用层涉及字段的代码下线，并确认无依赖后再执行 DDL。',
          canAutoFix: false,
        })
      }
    }

    // ==================== 2. MEDIUM 中危规则 ====================
    // 2.1 SELECT * 或 SELECT alias.*（排除 COUNT(*)）
    const selectStarSpan = findSelectStarSpan(tokens)
    if (selectStarSpan) {
      risks.push({
        line: selectStarSpan.start.startLine,
        col: selectStarSpan.start.startCol,
        endLine: selectStarSpan.end.endLine,
        endCol: selectStarSpan.end.endCol,
        level: 'MEDIUM',
        levelText: '中风险 (全字段查询)',
        snippet: stmtSnippet,
        reason: '使用 SELECT * 会加载大字段与无用列，浪费带宽并导致无法使用覆盖索引。',
        suggestion: '列出显式所需的字段名称清单 (如 id, name, status)。',
        canAutoFix: false,
      })
    }

    // 2.2 ALTER TABLE ... ADD 未指定 ALGORITHM
    if (alterTableIdx !== -1) {
      let hasAdd = false
      let hasAlgorithm = false
      for (let i = alterTableIdx + 1; i < tokens.length; i++) {
        if (isTopLevelKeyword(tokens[i], 'ADD')) hasAdd = true
        if (isTopLevelKeyword(tokens[i], 'ALGORITHM')) hasAlgorithm = true
      }
      if (hasAdd && !hasAlgorithm) {
        risks.push({
          line: stmt.startLine,
          col: stmt.startCol,
          endLine: stmt.endLine,
          endCol: stmt.endCol,
          level: 'MEDIUM',
          levelText: '中风险 (大表锁表隐患)',
          snippet: stmtSnippet,
          reason: '大表加字段未显式指定 ALGORITHM=INPLACE 可能触发 Copy Table 导致锁表。',
          suggestion: '建议在末尾指定 ALGORITHM=INPLACE, LOCK=NONE，或使用 gh-ost / pt-osc 变更。',
          canAutoFix: false,
        })
      }
    }

    // 2.3 UPDATE / DELETE 缺少预期影响行数注释（-- ... 或 /* ... */）
    if ((verbUpper === 'UPDATE' || verbUpper === 'DELETE') && !hasExpectedRowsComment(stmt)) {
      risks.push({
        line: mainVerb.startLine,
        col: mainVerb.startCol,
        endLine: mainVerb.endLine,
        endCol: mainVerb.endCol,
        level: 'MEDIUM',
        levelText: '中风险 (未指定影响行)',
        snippet: stmtSnippet,
        reason: 'DML 语句缺少预期影响行数声明注释，无法激活 PacerSQL 事务级精准防爆保护。',
        suggestion: '请在语句上方增加 "-- 预期行数" (例如: -- 1) 注释。',
        canAutoFix: false,
      })
    }

    // ==================== 3. LOW 规范建议 ====================
    // 每条语句至多报告一次，精确定位在第一个非全大写 SQL 关键字 token 上
    for (let i = 0; i < tokens.length; i++) {
      const tok = tokens[i]
      if (
        tok.kind === 'word' &&
        !tok.afterDot &&
        !tok.beforeDot &&
        SQL_STYLE_KEYWORDS.has(tok.text.toLowerCase()) &&
        tok.text !== tok.upper
      ) {
        risks.push({
          line: tok.startLine,
          col: tok.startCol,
          endLine: tok.endLine,
          endCol: tok.endCol,
          level: 'LOW',
          levelText: '低风险 (书写规范)',
          snippet: extractLineSnippet(lines, tok.startLine),
          reason: `SQL 关键字 "${tok.text}" 未使用大写，不符合企业级标准 SQL 规范。`,
          suggestion: '建议将 SELECT、INSERT、UPDATE、DELETE 等关键字统一转为大写。',
          canAutoFix: true,
        })
        break
      }
    }
  }

  return {
    statements,
    stmtCount: statements.length,
    dmlCount,
    risks,
  }
}

export default analyzeSqlStatements
