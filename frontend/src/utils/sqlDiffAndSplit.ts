export type DiffLineType = 'CONTEXT' | 'ADDED' | 'REMOVED'

export interface DiffLine {
  type: DiffLineType
  oldLineNo: number | null
  newLineNo: number | null
  text: string
}

export interface SqlLineDiffResult {
  lines: DiffLine[]
  addedCount: number
  removedCount: number
  unchangedCount: number
}

export type SqlStatementCategory = 'DDL' | 'DML' | 'OTHER'

export interface ClassifiedSqlStatement {
  index: number
  sql: string
  category: SqlStatementCategory
  firstKeyword: string
  startLine: number
  endLine: number
}

export interface SplitSegment {
  order: number
  category: SqlStatementCategory
  label: string
  statementCount: number
  statements: ClassifiedSqlStatement[]
  sqlText: string
  startLine: number
  endLine: number
}

export interface MixedSqlAnalysisResult {
  isMixed: boolean
  hasDdl: boolean
  hasDml: boolean
  hasImplicitCommitRisk: boolean
  ddlCount: number
  dmlCount: number
  otherCount: number
  totalStatements: number
  statements: ClassifiedSqlStatement[]
  segments: SplitSegment[]
  riskSummary: string
}

const DDL_KEYWORDS = new Set(['CREATE', 'ALTER', 'DROP', 'TRUNCATE', 'RENAME'])
const DML_KEYWORDS = new Set(['INSERT', 'UPDATE', 'DELETE', 'MERGE', 'REPLACE'])
const MAX_LCS_CELLS = 2_000_000

function splitNormalizedLines(text: string): string[] {
  if (!text) return []
  return text.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n')
}

/**
 * Pure line-by-line LCS SQL diff engine.
 * Trims common prefix/suffix before running dynamic programming for optimal performance.
 */
export function computeSqlLineDiff(oldSql: string, newSql: string): SqlLineDiffResult {
  const oldLines = splitNormalizedLines(oldSql || '')
  const newLines = splitNormalizedLines(newSql || '')

  let prefixLen = 0
  while (
    prefixLen < oldLines.length &&
    prefixLen < newLines.length &&
    oldLines[prefixLen] === newLines[prefixLen]
  ) {
    prefixLen += 1
  }

  let suffixLen = 0
  while (
    suffixLen < oldLines.length - prefixLen &&
    suffixLen < newLines.length - prefixLen &&
    oldLines[oldLines.length - 1 - suffixLen] === newLines[newLines.length - 1 - suffixLen]
  ) {
    suffixLen += 1
  }

  const lines: DiffLine[] = []
  let addedCount = 0
  let removedCount = 0
  let unchangedCount = 0

  for (let i = 0; i < prefixLen; i += 1) {
    lines.push({
      type: 'CONTEXT',
      oldLineNo: i + 1,
      newLineNo: i + 1,
      text: oldLines[i]
    })
    unchangedCount += 1
  }

  const midOld = oldLines.slice(prefixLen, oldLines.length - suffixLen)
  const midNew = newLines.slice(prefixLen, newLines.length - suffixLen)
  const m = midOld.length
  const n = midNew.length

  if (m === 0 && n > 0) {
    for (let j = 0; j < n; j += 1) {
      lines.push({
        type: 'ADDED',
        oldLineNo: null,
        newLineNo: prefixLen + j + 1,
        text: midNew[j]
      })
      addedCount += 1
    }
  } else if (n === 0 && m > 0) {
    for (let i = 0; i < m; i += 1) {
      lines.push({
        type: 'REMOVED',
        oldLineNo: prefixLen + i + 1,
        newLineNo: null,
        text: midOld[i]
      })
      removedCount += 1
    }
  } else if (m > 0 && n > 0) {
    if (m * n <= MAX_LCS_CELLS) {
      const cols = n + 1
      const dp = new Uint32Array((m + 1) * cols)
      for (let i = m - 1; i >= 0; i -= 1) {
        const rowOffset = i * cols
        const nextRowOffset = (i + 1) * cols
        for (let j = n - 1; j >= 0; j -= 1) {
          if (midOld[i] === midNew[j]) {
            dp[rowOffset + j] = dp[nextRowOffset + j + 1] + 1
          } else {
            const down = dp[nextRowOffset + j]
            const right = dp[rowOffset + j + 1]
            dp[rowOffset + j] = down >= right ? down : right
          }
        }
      }

      let i = 0
      let j = 0
      while (i < m && j < n) {
        if (midOld[i] === midNew[j]) {
          lines.push({
            type: 'CONTEXT',
            oldLineNo: prefixLen + i + 1,
            newLineNo: prefixLen + j + 1,
            text: midOld[i]
          })
          unchangedCount += 1
          i += 1
          j += 1
        } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
          lines.push({
            type: 'REMOVED',
            oldLineNo: prefixLen + i + 1,
            newLineNo: null,
            text: midOld[i]
          })
          removedCount += 1
          i += 1
        } else {
          lines.push({
            type: 'ADDED',
            oldLineNo: null,
            newLineNo: prefixLen + j + 1,
            text: midNew[j]
          })
          addedCount += 1
          j += 1
        }
      }

      while (i < m) {
        lines.push({
          type: 'REMOVED',
          oldLineNo: prefixLen + i + 1,
          newLineNo: null,
          text: midOld[i]
        })
        removedCount += 1
        i += 1
      }
      while (j < n) {
        lines.push({
          type: 'ADDED',
          oldLineNo: null,
          newLineNo: prefixLen + j + 1,
          text: midNew[j]
        })
        addedCount += 1
        j += 1
      }
    } else {
      // Safe linear fallback for ultra-large scripts exceeding LCS matrix budget
      for (let i = 0; i < m; i += 1) {
        lines.push({
          type: 'REMOVED',
          oldLineNo: prefixLen + i + 1,
          newLineNo: null,
          text: midOld[i]
        })
        removedCount += 1
      }
      for (let j = 0; j < n; j += 1) {
        lines.push({
          type: 'ADDED',
          oldLineNo: null,
          newLineNo: prefixLen + j + 1,
          text: midNew[j]
        })
        addedCount += 1
      }
    }
  }

  for (let k = 0; k < suffixLen; k += 1) {
    const oldIdx = oldLines.length - suffixLen + k
    const newIdx = newLines.length - suffixLen + k
    lines.push({
      type: 'CONTEXT',
      oldLineNo: oldIdx + 1,
      newLineNo: newIdx + 1,
      text: oldLines[oldIdx]
    })
    unchangedCount += 1
  }

  return {
    lines,
    addedCount,
    removedCount,
    unchangedCount
  }
}

interface RawSplitStatement {
  rawSql: string
  strippedSql: string
  startLine: number
  endLine: number
}

function matchDollarQuoteTag(sql: string, pos: number): string | null {
  if (sql[pos] !== '$') return null
  const slice = sql.slice(pos)
  const match = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(slice)
  return match ? match[0] : null
}

function splitTopLevelSqlStatements(sqlText: string): RawSplitStatement[] {
  const normalized = (sqlText || '').replace(/\r\n/g, '\n').replace(/\r/g, '\n')
  const results: RawSplitStatement[] = []
  let rawBuf = ''
  let strippedBuf = ''
  let line = 1
  let stmtStartLine: number | null = null
  let stmtLastNonWsLine = 1

  let inSingleQuote = false
  let inDoubleQuote = false
  let inBacktick = false
  let inLineComment = false
  let inBlockComment = false
  let dollarTag: string | null = null

  const flushStatement = () => {
    const trimmedRaw = rawBuf.trim()
    const trimmedStripped = strippedBuf.trim()
    if (trimmedStripped.length > 0) {
      results.push({
        rawSql: trimmedRaw,
        strippedSql: trimmedStripped,
        startLine: stmtStartLine ?? line,
        endLine: Math.max(stmtStartLine ?? line, stmtLastNonWsLine)
      })
    }
    rawBuf = ''
    strippedBuf = ''
    stmtStartLine = null
  }

  for (let i = 0; i < normalized.length; i += 1) {
    const ch = normalized[i]
    const next = i + 1 < normalized.length ? normalized[i + 1] : ''

    if (inLineComment) {
      rawBuf += ch
      if (ch === '\n') {
        inLineComment = false
        strippedBuf += '\n'
        line += 1
      }
      continue
    }

    if (inBlockComment) {
      rawBuf += ch
      if (ch === '\n') {
        line += 1
        strippedBuf += '\n'
      } else if (ch === '*' && next === '/') {
        rawBuf += '/'
        strippedBuf += ' '
        inBlockComment = false
        i += 1
      }
      continue
    }

    if (dollarTag !== null) {
      if (normalized.startsWith(dollarTag, i)) {
        rawBuf += dollarTag
        strippedBuf += ' '
        i += dollarTag.length - 1
        dollarTag = null
        stmtLastNonWsLine = line
      } else {
        rawBuf += ch
        if (ch === '\n') {
          line += 1
          strippedBuf += '\n'
        } else {
          stmtLastNonWsLine = line
        }
      }
      continue
    }

    if (inSingleQuote) {
      rawBuf += ch
      if (ch === '\n') {
        line += 1
        strippedBuf += '\n'
      } else if (ch === '\\' && next) {
        rawBuf += next
        i += 1
        stmtLastNonWsLine = line
      } else if (ch === '\'' && next === '\'') {
        rawBuf += '\''
        i += 1
        stmtLastNonWsLine = line
      } else if (ch === '\'') {
        inSingleQuote = false
        strippedBuf += ' '
        stmtLastNonWsLine = line
      } else {
        stmtLastNonWsLine = line
      }
      continue
    }

    if (inDoubleQuote) {
      rawBuf += ch
      if (ch === '\n') {
        line += 1
        strippedBuf += '\n'
      } else if (ch === '\\' && next) {
        rawBuf += next
        i += 1
        stmtLastNonWsLine = line
      } else if (ch === '"' && next === '"') {
        rawBuf += '"'
        i += 1
        stmtLastNonWsLine = line
      } else if (ch === '"') {
        inDoubleQuote = false
        strippedBuf += ' '
        stmtLastNonWsLine = line
      } else {
        stmtLastNonWsLine = line
      }
      continue
    }

    if (inBacktick) {
      rawBuf += ch
      if (ch === '\n') {
        line += 1
        strippedBuf += '\n'
      } else if (ch === '`' && next === '`') {
        rawBuf += '`'
        i += 1
        stmtLastNonWsLine = line
      } else if (ch === '`') {
        inBacktick = false
        strippedBuf += ' '
        stmtLastNonWsLine = line
      } else {
        stmtLastNonWsLine = line
      }
      continue
    }

    // Outside quotes and comments: detect comment starts
    if (ch === '-' && next === '-') {
      inLineComment = true
      rawBuf += '--'
      i += 1
      continue
    }
    if (ch === '#') {
      inLineComment = true
      rawBuf += ch
      continue
    }
    if (ch === '/' && next === '*') {
      inBlockComment = true
      rawBuf += '/*'
      i += 1
      continue
    }

    // Detect quoted strings & identifiers
    if (ch === '\'') {
      if (stmtStartLine === null) stmtStartLine = line
      inSingleQuote = true
      rawBuf += ch
      strippedBuf += ' '
      stmtLastNonWsLine = line
      continue
    }
    if (ch === '"') {
      if (stmtStartLine === null) stmtStartLine = line
      inDoubleQuote = true
      rawBuf += ch
      strippedBuf += ' '
      stmtLastNonWsLine = line
      continue
    }
    if (ch === '`') {
      if (stmtStartLine === null) stmtStartLine = line
      inBacktick = true
      rawBuf += ch
      strippedBuf += ' '
      stmtLastNonWsLine = line
      continue
    }
    if (ch === '$') {
      const matchedTag = matchDollarQuoteTag(normalized, i)
      if (matchedTag) {
        if (stmtStartLine === null) stmtStartLine = line
        dollarTag = matchedTag
        rawBuf += matchedTag
        strippedBuf += ' '
        i += matchedTag.length - 1
        stmtLastNonWsLine = line
        continue
      }
    }

    // Statement boundary semicolon
    if (ch === ';') {
      flushStatement()
      continue
    }

    if (ch === '\n') {
      rawBuf += ch
      strippedBuf += ch
      line += 1
      continue
    }

    if (!/\s/.test(ch)) {
      if (stmtStartLine === null) stmtStartLine = line
      stmtLastNonWsLine = line
    }
    rawBuf += ch
    strippedBuf += ch
  }

  flushStatement()
  return results
}

function extractLeadingSqlKeyword(strippedSql: string): string {
  const cleaned = strippedSql.replace(/^[\s(]+/, '')
  const firstMatch = /^([A-Za-z_][A-Za-z0-9_]*)/.exec(cleaned)
  if (!firstMatch) return ''
  const firstWord = firstMatch[1].toUpperCase()
  if (firstWord !== 'WITH') {
    return firstWord
  }

  // Handle CTEs: WITH [RECURSIVE] name AS (...), name2 AS (...) <MAIN_KEYWORD>
  let depth = 0
  let i = firstMatch[0].length
  while (i < cleaned.length) {
    const ch = cleaned[i]
    if (ch === '(') {
      depth += 1
      i += 1
      continue
    }
    if (ch === ')') {
      depth = Math.max(0, depth - 1)
      i += 1
      continue
    }
    if (depth === 0 && /[A-Za-z_]/.test(ch)) {
      const tokenMatch = /^([A-Za-z_][A-Za-z0-9_]*)/.exec(cleaned.slice(i))
      if (tokenMatch) {
        const kw = tokenMatch[1].toUpperCase()
        if (DML_KEYWORDS.has(kw) || DDL_KEYWORDS.has(kw) || kw === 'SELECT') {
          return kw
        }
        i += tokenMatch[0].length
        continue
      }
    }
    i += 1
  }
  return firstWord
}

function classifyKeyword(keyword: string): SqlStatementCategory {
  if (DDL_KEYWORDS.has(keyword)) return 'DDL'
  if (DML_KEYWORDS.has(keyword)) return 'DML'
  return 'OTHER'
}

/**
 * Analyzes SQL scripts for mixed DDL + DML transaction boundary risks (implicit commit)
 * and groups contiguous runs into ordered executable segments.
 */
export function analyzeMixedSqlScript(sqlText: string): MixedSqlAnalysisResult {
  const rawStatements = splitTopLevelSqlStatements(sqlText || '')
  const statements: ClassifiedSqlStatement[] = rawStatements.map((item, idx) => {
    const firstKeyword = extractLeadingSqlKeyword(item.strippedSql)
    const category = classifyKeyword(firstKeyword)
    return {
      index: idx + 1,
      sql: item.rawSql,
      category,
      firstKeyword,
      startLine: item.startLine,
      endLine: item.endLine
    }
  })

  let ddlCount = 0
  let dmlCount = 0
  let otherCount = 0
  for (const stmt of statements) {
    if (stmt.category === 'DDL') ddlCount += 1
    else if (stmt.category === 'DML') dmlCount += 1
    else otherCount += 1
  }

  const hasDdl = ddlCount > 0
  const hasDml = dmlCount > 0
  const isMixed = hasDdl && hasDml

  const segments: SplitSegment[] = []
  for (const stmt of statements) {
    const prev = segments[segments.length - 1]
    if (prev && prev.category === stmt.category) {
      prev.statements.push(stmt)
      prev.statementCount = prev.statements.length
      prev.endLine = stmt.endLine
    } else {
      const order = segments.length + 1
      const categoryLabel =
        stmt.category === 'DDL' ? 'DDL 结构变更' : stmt.category === 'DML' ? 'DML 数据变更' : '辅助控制语句'
      segments.push({
        order,
        category: stmt.category,
        label: `子单 ${order} · ${stmt.category} (${categoryLabel})`,
        statementCount: 1,
        statements: [stmt],
        sqlText: '',
        startLine: stmt.startLine,
        endLine: stmt.endLine
      })
    }
  }

  for (const seg of segments) {
    seg.sqlText = seg.statements
      .map(s => (s.sql.endsWith(';') ? s.sql : `${s.sql};`))
      .join('\n')
  }

  const riskSummary = isMixed
    ? `检测到 ${ddlCount} 条 DDL 结构变更与 ${dmlCount} 条 DML 数据变更混排：执行 DDL 时数据库会触发隐式提交，若后续 DML 异常将无法整体回滚，建议拆分为 ${segments.length} 个有序关联子工单分步审批执行。`
    : ''

  return {
    isMixed,
    hasDdl,
    hasDml,
    hasImplicitCommitRisk: isMixed,
    ddlCount,
    dmlCount,
    otherCount,
    totalStatements: statements.length,
    statements,
    segments,
    riskSummary
  }
}
