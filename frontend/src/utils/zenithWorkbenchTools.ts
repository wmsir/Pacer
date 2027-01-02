/**
 * Zenith Enterprise Web Workbench Pure TypeScript Utilities (v0.10.29).
 *
 * Pure TypeScript module (zero DOM dependencies, zero dynamic code execution):
 * 1. Transpose Grid Matrix & Diff Highlighter (`transposeResultGrid`)
 * 2. 12 Custom Data Extractors (`extractDataWithFormat`)
 * 3. JSON Tree Node Builder & Surgical Partial Update SQL (`parseJsonToTreeNodes`, `buildSurgicalJsonUpdateSql`)
 * 4. SQL AST Structure Outline & Single-CTE Isolated Runner (`buildSqlStructureOutline`, `extractIsolatedCteExecutionSql`)
 * 5. Conditional Heatmap, Cell Data Bar & Inline SVG Sparkline Helpers
 */

export type ZenithGridRow = Record<string, unknown> | unknown[]

// ============================================================================
// Shared Cell Helpers
// ============================================================================

const STRICT_NUMERIC_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/
const PURE_INTEGER_RE = /^[+-]?\d+$/

function readCell(row: ZenithGridRow, colName: string, colIndex: number): unknown {
  if (Array.isArray(row)) {
    return row[colIndex]
  }
  if (row && typeof row === 'object') {
    return (row as Record<string, unknown>)[colName]
  }
  return undefined
}

function isNullishCell(value: unknown, treatStringNull = false): boolean {
  if (value === null || value === undefined) return true
  if (treatStringNull && value === 'NULL') return true
  return false
}

function cellToString(value: unknown): string {
  if (value === null || value === undefined) return ''
  if (typeof value === 'object') {
    try {
      return JSON.stringify(value)
    } catch {
      return String(value)
    }
  }
  return String(value)
}

function parseCellNumber(value: unknown): number | null {
  if (typeof value === 'number') {
    return Number.isFinite(value) ? value : null
  }
  if (typeof value === 'bigint') {
    const n = Number(value)
    return Number.isFinite(n) ? n : null
  }
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed || !STRICT_NUMERIC_RE.test(trimmed)) return null
    const n = Number(trimmed)
    return Number.isFinite(n) ? n : null
  }
  return null
}

function normalizeDiffKey(value: unknown, treatStringNull: boolean): string {
  if (isNullishCell(value, treatStringNull)) return '__ZENITH_NULL__'
  if (typeof value === 'object') {
    try {
      return `obj:${JSON.stringify(value)}`
    } catch {
      return `obj:${String(value)}`
    }
  }
  return `${typeof value}:${String(value)}`
}

// ============================================================================
// 1. Transpose Grid Matrix & Diff Highlighter
// ============================================================================

export interface TransposedRecordColumn {
  recordColIdx: number
  originalRowIdx: number
  label: string
}

export interface TransposedFieldRow {
  fieldRowIdx: number
  fieldName: string
  originalColIdx: number
  values: unknown[]
  hasDiff: boolean
  distinctCount: number
  nullCount: number
}

export interface TransposedCellOrigin {
  originalRowIdx: number
  colName: string
  originalColIdx: number
}

export interface TransposeGridOptions {
  diffOnly?: boolean
  maxRecords?: number
  treatStringNull?: boolean
  recordLabelPrefix?: string
}

export interface TransposedGridMatrix {
  recordColumns: TransposedRecordColumn[]
  rows: TransposedFieldRow[]
  totalFieldCount: number
  diffFieldCount: number
  mapCellToOriginal: (fieldRowIdx: number, recordColIdx: number) => TransposedCellOrigin | null
}

export function transposeResultGrid(
  columns: string[],
  rows: ZenithGridRow[],
  options?: TransposeGridOptions
): TransposedGridMatrix {
  const treatStringNull = options?.treatStringNull ?? false
  const diffOnly = Boolean(options?.diffOnly)
  const prefix = options?.recordLabelPrefix ?? '记录 #'
  const maxRecords = Math.max(0, options?.maxRecords ?? rows.length)
  const slicedRows = rows.slice(0, maxRecords)

  const recordColumns: TransposedRecordColumn[] = slicedRows.map((_, idx) => ({
    recordColIdx: idx,
    originalRowIdx: idx,
    label: `${prefix}${idx + 1}`
  }))

  const allFieldRows: TransposedFieldRow[] = columns.map((colName, colIdx) => {
    const values: unknown[] = []
    const distinctKeys = new Set<string>()
    let nullCount = 0

    for (let r = 0; r < slicedRows.length; r += 1) {
      const val = readCell(slicedRows[r], colName, colIdx)
      values.push(val)
      if (isNullishCell(val, treatStringNull)) {
        nullCount += 1
      }
      distinctKeys.add(normalizeDiffKey(val, treatStringNull))
    }

    const hasDiff = slicedRows.length >= 2 && distinctKeys.size > 1
    return {
      fieldRowIdx: colIdx,
      fieldName: colName,
      originalColIdx: colIdx,
      values,
      hasDiff,
      distinctCount: distinctKeys.size,
      nullCount
    }
  })

  const diffFieldCount = allFieldRows.filter((r) => r.hasDiff).length
  const visibleRows = (diffOnly ? allFieldRows.filter((r) => r.hasDiff) : allFieldRows).map(
    (item, visibleIdx) => ({
      ...item,
      fieldRowIdx: visibleIdx
    })
  )

  const mapCellToOriginal = (
    fieldRowIdx: number,
    recordColIdx: number
  ): TransposedCellOrigin | null => {
    const fieldRow = visibleRows[fieldRowIdx]
    const recCol = recordColumns[recordColIdx]
    if (!fieldRow || !recCol) return null
    return {
      originalRowIdx: recCol.originalRowIdx,
      colName: fieldRow.fieldName,
      originalColIdx: fieldRow.originalColIdx
    }
  }

  return {
    recordColumns,
    rows: visibleRows,
    totalFieldCount: columns.length,
    diffFieldCount,
    mapCellToOriginal
  }
}

export function mapTransposedCellToOriginal(
  matrix: TransposedGridMatrix,
  fieldRowIdx: number,
  recordColIdx: number
): TransposedCellOrigin | null {
  return matrix.mapCellToOriginal(fieldRowIdx, recordColIdx)
}

// ============================================================================
// 2. 12 Custom Data Extractors
// ============================================================================

export type CustomDataExtractorFormat =
  | 'confluence_wiki'
  | 'jira_table'
  | 'latex'
  | 'asciidoc'
  | 'html_table'
  | 'xml'
  | 'yaml'
  | 'go_struct'
  | 'python_dataclass'
  | 'ts_interface'
  | 'java_record'
  | 'urlencoded'

export interface CustomDataExtractorSpec {
  format: CustomDataExtractorFormat
  label: string
  category: 'markup' | 'structured' | 'code'
  fileExt: string
  mimeType: string
  description: string
}

export const CUSTOM_DATA_EXTRACTOR_SPECS: readonly CustomDataExtractorSpec[] = [
  {
    format: 'confluence_wiki',
    label: 'Confluence Wiki 表格',
    category: 'markup',
    fileExt: 'txt',
    mimeType: 'text/plain;charset=utf-8;',
    description: '适用于企业知识库文档粘贴的 Wiki 表格语法'
  },
  {
    format: 'jira_table',
    label: 'Jira 表格',
    category: 'markup',
    fileExt: 'txt',
    mimeType: 'text/plain;charset=utf-8;',
    description: '适用于缺陷单与需求评论区的 Jira 表格语法'
  },
  {
    format: 'latex',
    label: 'LaTeX Tabular',
    category: 'markup',
    fileExt: 'tex',
    mimeType: 'application/x-tex;charset=utf-8;',
    description: '自动转义特殊字符的学术/技术报告 LaTeX 表格'
  },
  {
    format: 'asciidoc',
    label: 'AsciiDoc 表格',
    category: 'markup',
    fileExt: 'adoc',
    mimeType: 'text/asciidoc;charset=utf-8;',
    description: '标准 AsciiDoc 技术文档数据表格'
  },
  {
    format: 'html_table',
    label: 'HTML 表格',
    category: 'structured',
    fileExt: 'html',
    mimeType: 'text/html;charset=utf-8;',
    description: '完整 HTML 实体转义的语义化表格片段'
  },
  {
    format: 'xml',
    label: 'XML 数据集',
    category: 'structured',
    fileExt: 'xml',
    mimeType: 'application/xml;charset=utf-8;',
    description: 'UTF-8 XML 结构化行集与空值属性标记'
  },
  {
    format: 'yaml',
    label: 'YAML 列表',
    category: 'structured',
    fileExt: 'yaml',
    mimeType: 'application/x-yaml;charset=utf-8;',
    description: '缩进规范、特殊字符自动加引号的 YAML 记录列表'
  },
  {
    format: 'go_struct',
    label: 'Go Struct 定义与切片',
    category: 'code',
    fileExt: 'go',
    mimeType: 'text/plain;charset=utf-8;',
    description: '自动推断字段类型与 json/db 标签的 Go 结构体'
  },
  {
    format: 'python_dataclass',
    label: 'Python Dataclass 模型',
    category: 'code',
    fileExt: 'py',
    mimeType: 'text/x-python;charset=utf-8;',
    description: '自动推断 Optional 类型注解的 Python 数据类'
  },
  {
    format: 'ts_interface',
    label: 'TypeScript Interface',
    category: 'code',
    fileExt: 'ts',
    mimeType: 'text/typescript;charset=utf-8;',
    description: '自动推断联合空类型的 TypeScript 接口与示例数组'
  },
  {
    format: 'java_record',
    label: 'Java Record 定义',
    category: 'code',
    fileExt: 'java',
    mimeType: 'text/x-java-source;charset=utf-8;',
    description: '自动推断包装类型的 Java Record 与不可变列表'
  },
  {
    format: 'urlencoded',
    label: 'URL Query Encoded',
    category: 'structured',
    fileExt: 'txt',
    mimeType: 'application/x-www-form-urlencoded;charset=utf-8;',
    description: '逐行标准百分号编码键值对表单格式'
  }
] as const

export interface ExtractDataOptions {
  tableName?: string
  treatStringNull?: boolean
  rowLimit?: number
}

type InferredScalarKind = 'int' | 'float' | 'bool' | 'string' | 'any'

interface ColumnTypeProfile {
  column: string
  kind: InferredScalarKind
  nullable: boolean
}

function toPascalIdentifier(raw: string, fallback = 'QueryRow'): string {
  const cleaned = raw.replace(/[^A-Za-z0-9_]+/g, '_').replace(/^_+|_+$/g, '')
  if (!cleaned) return fallback
  const parts = cleaned.split('_').filter(Boolean)
  const pascal = parts.map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join('')
  return /^[A-Za-z_]/.test(pascal) ? pascal : `T${pascal}`
}

function toCamelIdentifier(raw: string, fallback = 'field'): string {
  const pascal = toPascalIdentifier(raw, fallback)
  return pascal.charAt(0).toLowerCase() + pascal.slice(1)
}

function toSnakeIdentifier(raw: string, fallback = 'field'): string {
  const s = raw
    .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
    .replace(/[^A-Za-z0-9_]+/g, '_')
    .replace(/^_+|_+$/g, '')
    .toLowerCase()
  if (!s) return fallback
  return /^[a-z_]/.test(s) ? s : `f_${s}`
}

function toSafeXmlTag(raw: string, index: number): string {
  let tag = raw.replace(/[^A-Za-z0-9_.-]+/g, '_')
  if (!tag || !/^[A-Za-z_]/.test(tag)) {
    tag = `col_${index + 1}_${tag}`
  }
  return tag
}

function inferColumnTypes(
  columns: string[],
  rows: ZenithGridRow[],
  treatStringNull: boolean
): ColumnTypeProfile[] {
  return columns.map((col, colIdx) => {
    let seenInt = false
    let seenFloat = false
    let seenBool = false
    let seenStr = false
    let seenObj = false
    let nullable = false

    for (let r = 0; r < rows.length; r += 1) {
      const val = readCell(rows[r], col, colIdx)
      if (isNullishCell(val, treatStringNull)) {
        nullable = true
        continue
      }
      if (typeof val === 'boolean') {
        seenBool = true
      } else if (typeof val === 'number') {
        if (Number.isInteger(val)) seenInt = true
        else seenFloat = true
      } else if (typeof val === 'bigint') {
        seenInt = true
      } else if (typeof val === 'object') {
        seenObj = true
      } else if (typeof val === 'string') {
        const trimmed = val.trim()
        if (trimmed === 'true' || trimmed === 'false') {
          seenBool = true
        } else if (
          PURE_INTEGER_RE.test(trimmed) &&
          !(trimmed.length > 1 && trimmed.startsWith('0')) &&
          !(trimmed.length > 2 && trimmed.startsWith('-0')) &&
          trimmed.length <= 15
        ) {
          seenInt = true
        } else if (STRICT_NUMERIC_RE.test(trimmed) && trimmed.includes('.')) {
          seenFloat = true
        } else {
          seenStr = true
        }
      } else {
        seenStr = true
      }
    }

    let kind: InferredScalarKind = 'string'
    if (seenObj && !seenStr && !seenInt && !seenFloat && !seenBool) {
      kind = 'any'
    } else if (seenStr || seenObj) {
      kind = 'string'
    } else if (seenBool && !seenInt && !seenFloat) {
      kind = 'bool'
    } else if (seenFloat && !seenBool) {
      kind = 'float'
    } else if (seenInt && !seenBool) {
      kind = 'int'
    } else if (!seenInt && !seenFloat && !seenBool && !seenStr && !seenObj) {
      kind = 'any'
      nullable = true
    } else {
      kind = 'string'
    }

    return { column: col, kind, nullable }
  })
}

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function escapeXml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function escapeConfluenceCell(text: string): string {
  return text
    .replace(/\\/g, '\\\\')
    .replace(/\|/g, '\\|')
    .replace(/\[/g, '\\[')
    .replace(/\]/g, '\\]')
    .replace(/\{/g, '\\{')
    .replace(/\}/g, '\\}')
    .replace(/\r?\n/g, ' \\\\ ')
}

function escapeJiraCell(text: string): string {
  const escaped = text
    .replace(/\|/g, '\\|')
    .replace(/\[/g, '\\[')
    .replace(/\]/g, '\\]')
    .replace(/\r?\n/g, ' ')
  return escaped.length === 0 ? ' ' : escaped
}

function escapeLatex(text: string): string {
  return text
    .replace(/\\/g, '\\textbackslash{}')
    .replace(/&/g, '\\&')
    .replace(/%/g, '\\%')
    .replace(/\$/g, '\\$')
    .replace(/#/g, '\\#')
    .replace(/_/g, '\\_')
    .replace(/\{/g, '\\{')
    .replace(/\}/g, '\\}')
    .replace(/~/g, '\\textasciitilde{}')
    .replace(/\^/g, '\\textasciicircum{}')
    .replace(/\r?\n/g, ' ')
}

function escapeAsciidocCell(text: string): string {
  return text.replace(/\|/g, '\\|').replace(/\r?\n/g, ' +\n')
}

function formatYamlScalar(value: unknown, treatStringNull: boolean): string {
  if (isNullishCell(value, treatStringNull)) return 'null'
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  if (typeof value === 'number') return Number.isFinite(value) ? String(value) : 'null'
  const str = cellToString(value)
  if (str === '') return '""'
  const needsQuote =
    /^(?:true|false|yes|no|on|off|null|~)$/i.test(str) ||
    STRICT_NUMERIC_RE.test(str) ||
    /[:#\[\]{}&*!|>'"%@`,?\n\r\t]/.test(str) ||
    /^\s|\s$/.test(str) ||
    str.startsWith('-')
  if (!needsQuote) return str
  return JSON.stringify(str)
}

function formatYamlKey(key: string): string {
  if (/^[A-Za-z_][A-Za-z0-9_-]*$/.test(key)) return key
  return JSON.stringify(key)
}

function escapeCodeString(text: string): string {
  return text
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\r/g, '\\r')
    .replace(/\n/g, '\\n')
    .replace(/\t/g, '\\t')
}

function coerceTypedLiteral(
  val: unknown,
  profile: ColumnTypeProfile,
  lang: 'go' | 'python' | 'ts' | 'java',
  treatStringNull: boolean
): string {
  const isNull = isNullishCell(val, treatStringNull)
  if (isNull) {
    if (lang === 'python') return 'None'
    if (lang === 'go') return 'nil'
    return 'null'
  }

  const rawStr = cellToString(val)
  if (profile.kind === 'bool') {
    const b = typeof val === 'boolean' ? val : rawStr.trim().toLowerCase() === 'true'
    if (lang === 'python') return b ? 'True' : 'False'
    return b ? 'true' : 'false'
  }
  if (profile.kind === 'int') {
    const n = parseCellNumber(val)
    const intTxt = n !== null ? String(Math.trunc(n)) : '0'
    if (lang === 'java') return `${intTxt}L`
    return intTxt
  }
  if (profile.kind === 'float') {
    const n = parseCellNumber(val)
    const floatTxt = n !== null ? String(n) : '0.0'
    if (lang === 'java') return floatTxt.includes('.') ? floatTxt : `${floatTxt}.0`
    return floatTxt
  }
  return `"${escapeCodeString(rawStr)}"`
}

export function extractDataWithFormat(
  format: CustomDataExtractorFormat,
  columns: string[],
  rows: ZenithGridRow[],
  options?: ExtractDataOptions
): string {
  const treatStringNull = options?.treatStringNull ?? false
  const tableName = options?.tableName?.trim() || 'QueryResult'
  const effectiveRows =
    options?.rowLimit !== undefined ? rows.slice(0, Math.max(0, options.rowLimit)) : rows

  if (columns.length === 0) return ''

  switch (format) {
    case 'confluence_wiki': {
      const header = `|| ${columns.map((c) => escapeConfluenceCell(c)).join(' || ')} ||`
      const body = effectiveRows.map((row) => {
        const cells = columns.map((col, idx) => {
          const val = readCell(row, col, idx)
          return isNullishCell(val, treatStringNull) ? ' ' : escapeConfluenceCell(cellToString(val))
        })
        return `| ${cells.join(' | ')} |`
      })
      return [header, ...body].join('\n')
    }

    case 'jira_table': {
      const header = `||${columns.map((c) => escapeJiraCell(c)).join('||')}||`
      const body = effectiveRows.map((row) => {
        const cells = columns.map((col, idx) => {
          const val = readCell(row, col, idx)
          return isNullishCell(val, treatStringNull) ? ' ' : escapeJiraCell(cellToString(val))
        })
        return `|${cells.join('|')}|`
      })
      return [header, ...body].join('\n')
    }

    case 'latex': {
      const colSpec = columns.map(() => 'l').join(' | ')
      const header = `${columns.map((c) => `\\textbf{${escapeLatex(c)}}`).join(' & ')} \\\\`
      const body = effectiveRows.map((row) => {
        const cells = columns.map((col, idx) => {
          const val = readCell(row, col, idx)
          return isNullishCell(val, treatStringNull) ? '\\textit{NULL}' : escapeLatex(cellToString(val))
        })
        return `${cells.join(' & ')} \\\\`
      })
      return [
        `\\begin{tabular}{${colSpec}}`,
        '\\hline',
        header,
        '\\hline',
        ...body,
        '\\hline',
        '\\end{tabular}'
      ].join('\n')
    }

    case 'asciidoc': {
      const colsAttr = columns.map(() => '1').join(',')
      const header = `| ${columns.map((c) => escapeAsciidocCell(c)).join(' | ')}`
      const bodyBlocks = effectiveRows.map((row) =>
        columns
          .map((col, idx) => {
            const val = readCell(row, col, idx)
            return `| ${isNullishCell(val, treatStringNull) ? '' : escapeAsciidocCell(cellToString(val))}`
          })
          .join('\n')
      )
      return [`[cols="${colsAttr}", options="header"]`, '|===', header, '', ...bodyBlocks, '|==='].join('\n')
    }

    case 'html_table': {
      const ths = columns.map((c) => `      <th>${escapeHtml(c)}</th>`).join('\n')
      const trs = effectiveRows
        .map((row) => {
          const tds = columns
            .map((col, idx) => {
              const val = readCell(row, col, idx)
              if (isNullishCell(val, treatStringNull)) return '      <td><em>NULL</em></td>'
              return `      <td>${escapeHtml(cellToString(val))}</td>`
            })
            .join('\n')
          return `    <tr>\n${tds}\n    </tr>`
        })
        .join('\n')
      return `<table>\n  <thead>\n    <tr>\n${ths}\n    </tr>\n  </thead>\n  <tbody>\n${trs}\n  </tbody>\n</table>`
    }

    case 'xml': {
      const safeTable = escapeXml(tableName)
      const rowLines = effectiveRows.map((row, rowIdx) => {
        const fields = columns
          .map((col, colIdx) => {
            const tag = toSafeXmlTag(col, colIdx)
            const val = readCell(row, col, colIdx)
            if (isNullishCell(val, treatStringNull)) {
              return `    <${tag} nil="true" />`
            }
            return `    <${tag}>${escapeXml(cellToString(val))}</${tag}>`
          })
          .join('\n')
        return `  <row index="${rowIdx + 1}">\n${fields}\n  </row>`
      })
      return [
        '<?xml version="1.0" encoding="UTF-8"?>',
        `<dataset table="${safeTable}">`,
        ...rowLines,
        '</dataset>'
      ].join('\n')
    }

    case 'yaml': {
      if (effectiveRows.length === 0) return '[]'
      return effectiveRows
        .map((row) =>
          columns
            .map((col, idx) => {
              const val = readCell(row, col, idx)
              const prefix = idx === 0 ? '- ' : '  '
              return `${prefix}${formatYamlKey(col)}: ${formatYamlScalar(val, treatStringNull)}`
            })
            .join('\n')
        )
        .join('\n')
    }

    case 'go_struct': {
      const structName = toPascalIdentifier(tableName, 'QueryRow')
      const profiles = inferColumnTypes(columns, effectiveRows, treatStringNull)
      const fieldLines = profiles.map((p, idx) => {
        const fieldName = toPascalIdentifier(p.column, `Col${idx + 1}`)
        const baseType =
          p.kind === 'int'
            ? 'int64'
            : p.kind === 'float'
              ? 'float64'
              : p.kind === 'bool'
                ? 'bool'
                : p.kind === 'any'
                  ? 'any'
                  : 'string'
        const goType = p.nullable && baseType !== 'any' ? `*${baseType}` : baseType
        return `\t${fieldName} ${goType} \`json:"${escapeCodeString(p.column)}" db:"${escapeCodeString(p.column)}"\``
      })
      const helperLines = profiles.some((p) => p.nullable && p.kind !== 'any')
        ? ['', 'func ptr[T any](v T) *T { return &v }']
        : []
      const rowLiterals = effectiveRows.slice(0, 50).map((row) => {
        const kvs = profiles.map((p, idx) => {
          const fieldName = toPascalIdentifier(p.column, `Col${idx + 1}`)
          const val = readCell(row, p.column, idx)
          const lit = coerceTypedLiteral(val, p, 'go', treatStringNull)
          const expr = p.nullable && p.kind !== 'any' && lit !== 'nil' ? `ptr(${lit})` : lit
          return `${fieldName}: ${expr}`
        })
        return `\t{${kvs.join(', ')}},`
      })
      return [
        `type ${structName} struct {`,
        ...fieldLines,
        '}',
        ...helperLines,
        '',
        `var ${toCamelIdentifier(structName)}Rows = []${structName}{`,
        ...rowLiterals,
        '}'
      ].join('\n')
    }

    case 'python_dataclass': {
      const className = toPascalIdentifier(tableName, 'QueryRow')
      const profiles = inferColumnTypes(columns, effectiveRows, treatStringNull)
      const fieldLines = profiles.map((p, idx) => {
        const fieldName = toSnakeIdentifier(p.column, `col_${idx + 1}`)
        const baseType =
          p.kind === 'int'
            ? 'int'
            : p.kind === 'float'
              ? 'float'
              : p.kind === 'bool'
                ? 'bool'
                : p.kind === 'any'
                  ? 'Any'
                  : 'str'
        const pyType = p.nullable && baseType !== 'Any' ? `Optional[${baseType}]` : baseType
        return `    ${fieldName}: ${pyType}`
      })
      const rowLiterals = effectiveRows.slice(0, 50).map((row) => {
        const args = profiles.map((p, idx) => {
          const fieldName = toSnakeIdentifier(p.column, `col_${idx + 1}`)
          const val = readCell(row, p.column, idx)
          return `${fieldName}=${coerceTypedLiteral(val, p, 'python', treatStringNull)}`
        })
        return `    ${className}(${args.join(', ')}),`
      })
      return [
        'from dataclasses import dataclass',
        'from typing import Any, Optional',
        '',
        '@dataclass',
        `class ${className}:`,
        ...fieldLines,
        '',
        `rows: list[${className}] = [`,
        ...rowLiterals,
        ']'
      ].join('\n')
    }

    case 'ts_interface': {
      const ifaceName = toPascalIdentifier(tableName, 'QueryRow')
      const profiles = inferColumnTypes(columns, effectiveRows, treatStringNull)
      const fieldLines = profiles.map((p) => {
        const safeProp = /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(p.column) ? p.column : JSON.stringify(p.column)
        const baseType =
          p.kind === 'int' || p.kind === 'float'
            ? 'number'
            : p.kind === 'bool'
              ? 'boolean'
              : p.kind === 'any'
                ? 'unknown'
                : 'string'
        const tsType = p.nullable ? `${baseType} | null` : baseType
        return `  ${safeProp}: ${tsType}`
      })
      const rowLiterals = effectiveRows.slice(0, 50).map((row) => {
        const propsList = profiles.map((p, idx) => {
          const safeProp = /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(p.column) ? p.column : JSON.stringify(p.column)
          const val = readCell(row, p.column, idx)
          return `${safeProp}: ${coerceTypedLiteral(val, p, 'ts', treatStringNull)}`
        })
        return `  { ${propsList.join(', ')} },`
      })
      return [
        `export interface ${ifaceName} {`,
        ...fieldLines,
        '}',
        '',
        `export const ${toCamelIdentifier(ifaceName)}Rows: ${ifaceName}[] = [`,
        ...rowLiterals,
        ']'
      ].join('\n')
    }

    case 'java_record': {
      const recordName = toPascalIdentifier(tableName, 'QueryRow')
      const profiles = inferColumnTypes(columns, effectiveRows, treatStringNull)
      const compLines = profiles.map((p, idx) => {
        const fieldName = toCamelIdentifier(p.column, `col${idx + 1}`)
        const javaType =
          p.kind === 'int'
            ? 'Long'
            : p.kind === 'float'
              ? 'Double'
              : p.kind === 'bool'
                ? 'Boolean'
                : p.kind === 'any'
                  ? 'Object'
                  : 'String'
        return `  ${javaType} ${fieldName}${idx < profiles.length - 1 ? ',' : ''}`
      })
      const rowLiterals = effectiveRows.slice(0, 50).map((row, rIdx) => {
        const args = profiles.map((p, idx) =>
          coerceTypedLiteral(readCell(row, p.column, idx), p, 'java', treatStringNull)
        )
        return `  new ${recordName}(${args.join(', ')})${rIdx < Math.min(effectiveRows.length, 50) - 1 ? ',' : ''}`
      })
      return [
        `public record ${recordName}(`,
        ...compLines,
        ') {}',
        '',
        `List<${recordName}> rows = List.of(`,
        ...rowLiterals,
        ');'
      ].join('\n')
    }

    case 'urlencoded': {
      return effectiveRows
        .map((row) =>
          columns
            .map((col, idx) => {
              const val = readCell(row, col, idx)
              const encodedKey = encodeURIComponent(col)
              const encodedVal = isNullishCell(val, treatStringNull)
                ? ''
                : encodeURIComponent(cellToString(val))
              return `${encodedKey}=${encodedVal}`
            })
            .join('&')
        )
        .join('\n')
    }

    default:
      return ''
  }
}

// ============================================================================
// 3. JSON Tree Node Builder & Surgical Partial Update SQL
// ============================================================================

export type JsonNodeValueType = 'object' | 'array' | 'string' | 'number' | 'boolean' | 'null'

export interface JsonTreeNode {
  id: string
  path: string
  parentPath: string | null
  key: string
  depth: number
  valueType: JsonNodeValueType
  value: unknown
  preview: string
  childCount: number
  isExpandable: boolean
  pathSegments: Array<string | number>
}

export interface JsonTreeParseResult {
  valid: boolean
  error?: string
  rootValue: unknown
  nodes: JsonTreeNode[]
  totalNodes: number
  truncated: boolean
}

const SIMPLE_JSON_KEY_RE = /^[A-Za-z_$][A-Za-z0-9_$]*$/

export function formatJsonPathSegment(parentPath: string, segment: string | number): string {
  if (typeof segment === 'number') {
    return `${parentPath}[${segment}]`
  }
  if (SIMPLE_JSON_KEY_RE.test(segment)) {
    return `${parentPath}.${segment}`
  }
  const escaped = segment.replace(/\\/g, '\\\\').replace(/"/g, '\\"')
  return `${parentPath}."${escaped}"`
}

export function parseJsonPathSegments(jsonPath: string): Array<string | number> {
  const s = (jsonPath || '$').trim()
  const out: Array<string | number> = []
  let i = s.startsWith('$') ? 1 : 0
  while (i < s.length) {
    const ch = s[i]
    if (ch === '.') {
      i += 1
      if (i < s.length && (s[i] === '"' || s[i] === "'")) {
        const quote = s[i]
        i += 1
        let buf = ''
        while (i < s.length && s[i] !== quote) {
          if (s[i] === '\\' && i + 1 < s.length) {
            buf += s[i + 1]
            i += 2
          } else {
            buf += s[i]
            i += 1
          }
        }
        i += 1
        out.push(buf)
      } else {
        const start = i
        while (i < s.length && s[i] !== '.' && s[i] !== '[') i += 1
        const key = s.slice(start, i).trim()
        if (key) out.push(key)
      }
    } else if (ch === '[') {
      i += 1
      if (i < s.length && (s[i] === "'" || s[i] === '"')) {
        const quote = s[i]
        i += 1
        let buf = ''
        while (i < s.length && s[i] !== quote) {
          if (s[i] === '\\' && i + 1 < s.length) {
            buf += s[i + 1]
            i += 2
          } else {
            buf += s[i]
            i += 1
          }
        }
        i += 1
        while (i < s.length && s[i] !== ']') i += 1
        i += 1
        out.push(buf)
      } else {
        const start = i
        while (i < s.length && s[i] !== ']') i += 1
        const rawIdx = s.slice(start, i).trim()
        i += 1
        if (/^\d+$/.test(rawIdx)) {
          out.push(Number(rawIdx))
        } else if (rawIdx) {
          out.push(rawIdx)
        }
      }
    } else {
      const start = i
      while (i < s.length && s[i] !== '.' && s[i] !== '[') i += 1
      const token = s.slice(start, i).trim()
      if (token) out.push(token)
    }
  }
  return out
}

function classifyJsonValue(val: unknown): JsonNodeValueType {
  if (val === null || val === undefined) return 'null'
  if (Array.isArray(val)) return 'array'
  if (typeof val === 'object') return 'object'
  if (typeof val === 'number') return 'number'
  if (typeof val === 'boolean') return 'boolean'
  return 'string'
}

function formatJsonPreview(val: unknown, valueType: JsonNodeValueType): string {
  if (valueType === 'null') return 'null'
  if (valueType === 'boolean' || valueType === 'number') return String(val)
  if (valueType === 'string') {
    const s = String(val)
    return s.length > 64 ? `"${s.slice(0, 64)}…"` : `"${s}"`
  }
  if (valueType === 'array') return `[${(val as unknown[]).length} 项]`
  return `{${Object.keys(val as Record<string, unknown>).length} 键}`
}

export function parseJsonToTreeNodes(
  input: unknown,
  options?: { maxNodes?: number; rootPath?: string }
): JsonTreeParseResult {
  const maxNodes = Math.max(10, options?.maxNodes ?? 2000)
  const rootPath = options?.rootPath || '$'

  let rootValue: unknown = input
  if (typeof input === 'string') {
    const trimmed = input.trim()
    if (!trimmed) {
      return { valid: false, error: '空 JSON 内容', rootValue: null, nodes: [], totalNodes: 0, truncated: false }
    }
    try {
      rootValue = JSON.parse(trimmed)
    } catch (err: any) {
      return {
        valid: false,
        error: err?.message || '无效的 JSON 语法',
        rootValue: null,
        nodes: [],
        totalNodes: 0,
        truncated: false
      }
    }
  }

  const nodes: JsonTreeNode[] = []
  let truncated = false

  const visit = (
    val: unknown,
    path: string,
    parentPath: string | null,
    key: string,
    depth: number,
    segments: Array<string | number>
  ) => {
    if (nodes.length >= maxNodes) {
      truncated = true
      return
    }
    const valueType = classifyJsonValue(val)
    const childCount =
      valueType === 'array'
        ? (val as unknown[]).length
        : valueType === 'object'
          ? Object.keys(val as Record<string, unknown>).length
          : 0
    const isExpandable = (valueType === 'array' || valueType === 'object') && childCount > 0

    nodes.push({
      id: path,
      path,
      parentPath,
      key,
      depth,
      valueType,
      value: val,
      preview: formatJsonPreview(val, valueType),
      childCount,
      isExpandable,
      pathSegments: segments
    })

    if (valueType === 'array') {
      const arr = val as unknown[]
      for (let i = 0; i < arr.length; i += 1) {
        if (nodes.length >= maxNodes) {
          truncated = true
          break
        }
        visit(arr[i], formatJsonPathSegment(path, i), path, `[${i}]`, depth + 1, [...segments, i])
      }
    } else if (valueType === 'object' && val !== null) {
      const entries = Object.entries(val as Record<string, unknown>)
      for (let i = 0; i < entries.length; i += 1) {
        if (nodes.length >= maxNodes) {
          truncated = true
          break
        }
        const [k, v] = entries[i]
        visit(v, formatJsonPathSegment(path, k), path, k, depth + 1, [...segments, k])
      }
    }
  }

  visit(rootValue, rootPath, null, rootPath, 0, [])

  return {
    valid: true,
    rootValue,
    nodes,
    totalNodes: nodes.length,
    truncated
  }
}

export function mutateJsonAtPath(
  root: unknown,
  pathSegments: Array<string | number>,
  operation: 'SET' | 'REMOVE',
  newValue?: unknown
): unknown {
  if (pathSegments.length === 0) {
    return operation === 'REMOVE' ? null : newValue
  }
  const cloned = JSON.parse(JSON.stringify(root))
  let cur: any = cloned
  for (let i = 0; i < pathSegments.length - 1; i += 1) {
    const seg = pathSegments[i]
    if (cur === null || typeof cur !== 'object' || !(seg in cur)) {
      return cloned
    }
    cur = cur[seg]
  }
  const last = pathSegments[pathSegments.length - 1]
  if (cur !== null && typeof cur === 'object') {
    if (operation === 'REMOVE') {
      if (Array.isArray(cur) && typeof last === 'number') {
        cur.splice(last, 1)
      } else {
        delete cur[last]
      }
    } else {
      cur[last] = newValue
    }
  }
  return cloned
}

export type SurgicalSqlDialect = 'mysql' | 'postgres' | 'sqlite' | 'mssql'

export interface SurgicalJsonUpdateParams {
  dialect: string
  tableName: string
  jsonColumn: string
  jsonPath: string
  operation?: 'SET' | 'REMOVE'
  newValue?: unknown
  oldValue?: unknown
  primaryKeys: Record<string, unknown>
  schemaName?: string
  includeOptimisticCheck?: boolean
}

export interface SurgicalJsonUpdateResult {
  dialect: SurgicalSqlDialect
  operation: 'SET' | 'REMOVE'
  normalizedPath: string
  pgPathLiteral: string
  hasPrimaryKey: boolean
  hasOptimisticGuard: boolean
  sql: string
}

function normalizeDialect(raw: string): SurgicalSqlDialect {
  const s = (raw || 'mysql').toLowerCase()
  if (s.includes('postgres') || s === 'pg' || s.includes('kingbase') || s.includes('opengauss') || s.includes('gauss')) {
    return 'postgres'
  }
  if (s.includes('sqlite')) return 'sqlite'
  if (s.includes('mssql') || s.includes('sqlserver') || s.includes('sql_server') || s.includes('sql server')) {
    return 'mssql'
  }
  return 'mysql'
}

function quoteIdent(name: string, dialect: SurgicalSqlDialect): string {
  const clean = name.trim().replace(/^[`"\[]|[`"\]]$/g, '')
  if (dialect === 'mysql') return `\`${clean.replace(/`/g, '``')}\``
  if (dialect === 'mssql') return `[${clean.replace(/\]/g, ']]')}]`
  return `"${clean.replace(/"/g, '""')}"`
}

function sqlStringLiteral(text: string): string {
  return `'${text.replace(/'/g, "''")}'`
}

function sqlScalarLiteral(value: unknown): string {
  if (value === null || value === undefined) return 'NULL'
  if (typeof value === 'boolean') return value ? 'TRUE' : 'FALSE'
  if (typeof value === 'number') return Number.isFinite(value) ? String(value) : 'NULL'
  const str = String(value)
  if (
    PURE_INTEGER_RE.test(str) &&
    !(str.length > 1 && str.startsWith('0')) &&
    !(str.length > 2 && str.startsWith('-0')) &&
    str.length <= 15
  ) {
    return str
  }
  return sqlStringLiteral(str)
}

function buildPgPathLiteral(segments: Array<string | number>): string {
  const inner = segments
    .map((seg) => {
      const s = String(seg)
      if (/^[A-Za-z0-9_$-]+$/.test(s)) return s
      return `"${s.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`
    })
    .join(',')
  return `{${inner}}`
}

function formatNormalizedJsonPath(segments: Array<string | number>): string {
  let out = '$'
  for (const seg of segments) {
    out = formatJsonPathSegment(out, seg)
  }
  return out
}

function buildJsonValueSqlExpr(value: unknown, dialect: SurgicalSqlDialect): string {
  const jsonEncoded = JSON.stringify(value === undefined ? null : value)
  if (dialect === 'postgres') {
    return `${sqlStringLiteral(jsonEncoded)}::jsonb`
  }
  if (dialect === 'mysql') {
    if (value === null || value === undefined) return "CAST('null' AS JSON)"
    if (typeof value === 'boolean') return `CAST('${value ? 'true' : 'false'}' AS JSON)`
    if (typeof value === 'number' && Number.isFinite(value)) return String(value)
    if (typeof value === 'string') return sqlStringLiteral(value)
    return `CAST(${sqlStringLiteral(jsonEncoded)} AS JSON)`
  }
  if (dialect === 'sqlite') {
    if (value === null || value === undefined) return "json('null')"
    if (typeof value === 'boolean') return `json('${value ? 'true' : 'false'}')`
    if (typeof value === 'number' && Number.isFinite(value)) return String(value)
    if (typeof value === 'string') return sqlStringLiteral(value)
    return `json(${sqlStringLiteral(jsonEncoded)})`
  }
  // mssql
  if (value === null || value === undefined) return 'NULL'
  if (typeof value === 'boolean') return value ? 'CAST(1 AS BIT)' : 'CAST(0 AS BIT)'
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  if (typeof value === 'string') return `N${sqlStringLiteral(value)}`
  return `JSON_QUERY(N${sqlStringLiteral(jsonEncoded)})`
}

export function buildSurgicalJsonUpdateSql(params: SurgicalJsonUpdateParams): SurgicalJsonUpdateResult {
  const dialect = normalizeDialect(params.dialect)
  const operation = params.operation || 'SET'
  const segments = parseJsonPathSegments(params.jsonPath || '$')
  const normalizedPath = formatNormalizedJsonPath(segments)
  const pgPathLiteral = buildPgPathLiteral(segments)

  const tblIdent = params.schemaName
    ? `${quoteIdent(params.schemaName, dialect)}.${quoteIdent(params.tableName, dialect)}`
    : quoteIdent(params.tableName, dialect)
  const colIdent = quoteIdent(params.jsonColumn, dialect)

  const pkEntries = Object.entries(params.primaryKeys || {}).filter(
    ([k, v]) => k.trim().length > 0 && v !== undefined
  )
  const hasPrimaryKey = pkEntries.length > 0

  const whereClauses: string[] = []
  if (hasPrimaryKey) {
    for (const [pkCol, pkVal] of pkEntries) {
      const qCol = quoteIdent(pkCol, dialect)
      whereClauses.push(pkVal === null ? `${qCol} IS NULL` : `${qCol} = ${sqlScalarLiteral(pkVal)}`)
    }
  } else {
    whereClauses.push('1 = 0 /* 安全拦截：请补充主键条件后再执行 */')
  }

  const includeOptimistic = params.includeOptimisticCheck !== false && params.oldValue !== undefined
  if (includeOptimistic) {
    const oldVal = params.oldValue
    if (dialect === 'mysql') {
      if (oldVal === null) {
        whereClauses.push(`JSON_EXTRACT(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = CAST('null' AS JSON)`)
      } else {
        whereClauses.push(
          `JSON_EXTRACT(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = CAST(${sqlStringLiteral(JSON.stringify(oldVal))} AS JSON)`
        )
      }
    } else if (dialect === 'postgres') {
      whereClauses.push(
        `${colIdent}::jsonb #> ${sqlStringLiteral(pgPathLiteral)} = ${sqlStringLiteral(JSON.stringify(oldVal))}::jsonb`
      )
    } else if (dialect === 'sqlite') {
      if (oldVal === null) {
        whereClauses.push(`json_extract(${colIdent}, ${sqlStringLiteral(normalizedPath)}) IS NULL`)
      } else if (typeof oldVal === 'object') {
        whereClauses.push(
          `json_extract(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = json(${sqlStringLiteral(JSON.stringify(oldVal))})`
        )
      } else {
        whereClauses.push(
          `json_extract(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = ${sqlScalarLiteral(oldVal)}`
        )
      }
    } else {
      // mssql
      if (oldVal === null) {
        whereClauses.push(`JSON_VALUE(${colIdent}, ${sqlStringLiteral(normalizedPath)}) IS NULL`)
      } else if (typeof oldVal === 'object') {
        whereClauses.push(
          `JSON_QUERY(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = N${sqlStringLiteral(JSON.stringify(oldVal))}`
        )
      } else {
        whereClauses.push(
          `JSON_VALUE(${colIdent}, ${sqlStringLiteral(normalizedPath)}) = N${sqlStringLiteral(String(oldVal))}`
        )
      }
    }
  }

  let setExpr = ''
  if (dialect === 'mysql') {
    setExpr =
      operation === 'REMOVE'
        ? `${colIdent} = JSON_REMOVE(${colIdent}, ${sqlStringLiteral(normalizedPath)})`
        : `${colIdent} = JSON_SET(COALESCE(${colIdent}, JSON_OBJECT()), ${sqlStringLiteral(normalizedPath)}, ${buildJsonValueSqlExpr(params.newValue, 'mysql')})`
  } else if (dialect === 'postgres') {
    setExpr =
      operation === 'REMOVE'
        ? `${colIdent} = ${colIdent}::jsonb #- ${sqlStringLiteral(pgPathLiteral)}`
        : `${colIdent} = jsonb_set(COALESCE(${colIdent}::jsonb, '{}'::jsonb), ${sqlStringLiteral(pgPathLiteral)}, ${buildJsonValueSqlExpr(params.newValue, 'postgres')}, true)`
  } else if (dialect === 'sqlite') {
    setExpr =
      operation === 'REMOVE'
        ? `${colIdent} = json_remove(${colIdent}, ${sqlStringLiteral(normalizedPath)})`
        : `${colIdent} = json_set(COALESCE(${colIdent}, '{}'), ${sqlStringLiteral(normalizedPath)}, ${buildJsonValueSqlExpr(params.newValue, 'sqlite')})`
  } else {
    // mssql
    setExpr =
      operation === 'REMOVE'
        ? `${colIdent} = JSON_MODIFY(${colIdent}, ${sqlStringLiteral(normalizedPath)}, NULL)`
        : `${colIdent} = JSON_MODIFY(COALESCE(${colIdent}, N'{}'), ${sqlStringLiteral(normalizedPath)}, ${buildJsonValueSqlExpr(params.newValue, 'mssql')})`
  }

  const warningHeader = hasPrimaryKey ? '' : '-- WARNING: 未检测到主键列，已自动启用 WHERE 1 = 0 保护\n'
  const sql = `${warningHeader}UPDATE ${tblIdent}\nSET ${setExpr}\nWHERE ${whereClauses.join('\n  AND ')};`

  return {
    dialect,
    operation,
    normalizedPath,
    pgPathLiteral,
    hasPrimaryKey,
    hasOptimisticGuard: includeOptimistic,
    sql
  }
}

// ============================================================================
// 4. SQL AST Structure Outline & Single-CTE Isolated Runner
// ============================================================================

export type SqlStatementKind = 'SELECT' | 'WITH' | 'INSERT' | 'UPDATE' | 'DELETE' | 'DDL' | 'OTHER'

export interface SqlCteNode {
  name: string
  recursive: boolean
  startLine: number
  endLine: number
  bodySql: string
  rawDefSql: string
  dependencies: string[]
  referencedTables: string[]
  subqueryDepth: number
}

export interface SqlStatementOutlineItem {
  index: number
  kind: SqlStatementKind
  summary: string
  startLine: number
  endLine: number
  startOffset: number
  endOffset: number
  sql: string
  isRecursiveWith: boolean
  ctes: SqlCteNode[]
  referencedTables: string[]
  subqueryDepth: number
}

export interface SqlStructureOutline {
  statements: SqlStatementOutlineItem[]
  allCtes: Array<{ statementIndex: number; cte: SqlCteNode }>
  allReferencedTables: string[]
  maxSubqueryDepth: number
  totalLines: number
}

export interface IsolatedCteSqlResult {
  cteName: string
  includedCtes: string[]
  recursive: boolean
  sql: string
  startLine: number
  endLine: number
}

interface SqlToken {
  type: 'word' | 'ident' | 'symbol' | 'string' | 'number'
  text: string
  upper: string
  start: number
  end: number
  line: number
}

function buildLineStarts(sql: string): number[] {
  const starts = [0]
  for (let i = 0; i < sql.length; i += 1) {
    if (sql[i] === '\n') starts.push(i + 1)
  }
  return starts
}

function offsetToLine(lineStarts: number[], offset: number): number {
  let lo = 0
  let hi = lineStarts.length - 1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (lineStarts[mid] <= offset) {
      lo = mid + 1
    } else {
      hi = mid - 1
    }
  }
  return Math.max(1, hi + 1)
}

function tokenizeSqlClean(sql: string, lineStarts: number[]): SqlToken[] {
  const tokens: SqlToken[] = []
  let i = 0
  const n = sql.length

  while (i < n) {
    const ch = sql[i]
    const next = i + 1 < n ? sql[i + 1] : ''

    if (/\s/.test(ch)) {
      i += 1
      continue
    }

    // Line comment --
    if (ch === '-' && next === '-') {
      i += 2
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    // Line comment # (MySQL)
    if (ch === '#') {
      i += 1
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    // Block comment /* ... */
    if (ch === '/' && next === '*') {
      i += 2
      while (i + 1 < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1
      i = Math.min(n, i + 2)
      continue
    }
    // Single-quoted string
    if (ch === "'") {
      const start = i
      i += 1
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
          i += 2
          continue
        }
        if (sql[i] === "'" && i + 1 < n && sql[i + 1] === "'") {
          i += 2
          continue
        }
        if (sql[i] === "'") {
          i += 1
          break
        }
        i += 1
      }
      const txt = sql.slice(start, i)
      tokens.push({ type: 'string', text: txt, upper: txt, start, end: i, line: offsetToLine(lineStarts, start) })
      continue
    }
    // PostgreSQL dollar-quoted string $tag$...$tag$
    if (ch === '$') {
      const tagMatch = /^\$[A-Za-z0-9_]*\$/.exec(sql.slice(i))
      if (tagMatch) {
        const tag = tagMatch[0]
        const start = i
        const closeIdx = sql.indexOf(tag, i + tag.length)
        i = closeIdx >= 0 ? closeIdx + tag.length : n
        const txt = sql.slice(start, i)
        tokens.push({ type: 'string', text: txt, upper: txt, start, end: i, line: offsetToLine(lineStarts, start) })
        continue
      }
    }
    // Quoted identifiers (`...`, "...", [...])
    if (ch === '`' || ch === '"' || ch === '[') {
      const closeChar = ch === '[' ? ']' : ch
      const start = i
      i += 1
      while (i < n) {
        if (sql[i] === closeChar) {
          if (closeChar !== ']' && i + 1 < n && sql[i + 1] === closeChar) {
            i += 2
            continue
          }
          i += 1
          break
        }
        i += 1
      }
      const txt = sql.slice(start, i)
      const inner = txt.slice(1, txt.endsWith(closeChar) ? -1 : undefined)
      tokens.push({
        type: 'ident',
        text: inner,
        upper: inner.toUpperCase(),
        start,
        end: i,
        line: offsetToLine(lineStarts, start)
      })
      continue
    }
    // Identifier / keyword
    if (/[A-Za-z_]/.test(ch)) {
      const start = i
      i += 1
      while (i < n && /[A-Za-z0-9_$]/.test(sql[i])) i += 1
      const txt = sql.slice(start, i)
      tokens.push({
        type: 'word',
        text: txt,
        upper: txt.toUpperCase(),
        start,
        end: i,
        line: offsetToLine(lineStarts, start)
      })
      continue
    }
    // Number
    if (/[0-9]/.test(ch)) {
      const start = i
      i += 1
      while (i < n && /[0-9.]/.test(sql[i])) i += 1
      const txt = sql.slice(start, i)
      tokens.push({ type: 'number', text: txt, upper: txt, start, end: i, line: offsetToLine(lineStarts, start) })
      continue
    }
    // Symbol
    tokens.push({ type: 'symbol', text: ch, upper: ch, start: i, end: i + 1, line: offsetToLine(lineStarts, i) })
    i += 1
  }

  return tokens
}

function splitTokensIntoStatements(tokens: SqlToken[]): SqlToken[][] {
  const statements: SqlToken[][] = []
  let current: SqlToken[] = []
  let parenDepth = 0

  for (const tok of tokens) {
    if (tok.type === 'symbol' && tok.text === '(') parenDepth += 1
    else if (tok.type === 'symbol' && tok.text === ')') parenDepth = Math.max(0, parenDepth - 1)

    if (tok.type === 'symbol' && tok.text === ';' && parenDepth === 0) {
      if (current.length > 0) {
        statements.push(current)
        current = []
      }
      continue
    }
    current.push(tok)
  }
  if (current.length > 0) {
    statements.push(current)
  }
  return statements
}

const TABLE_CLAUSE_KEYWORDS = new Set(['FROM', 'JOIN', 'INTO', 'UPDATE', 'TABLE'])
const NON_TABLE_FOLLOWERS = new Set([
  'SELECT',
  'WHERE',
  'SET',
  'VALUES',
  'LATERAL',
  'UNNEST',
  'GENERATE_SERIES',
  'JSON_TABLE',
  'ONLY',
  'DUAL'
])

function extractTableReferencesFromTokens(tokens: SqlToken[], excludeLowerSet?: Set<string>): string[] {
  const found: string[] = []
  const seen = new Set<string>()

  const pushTable = (name: string) => {
    const clean = name.trim()
    if (!clean) return
    const low = clean.toLowerCase()
    if (excludeLowerSet?.has(low)) return
    const shortName = low.includes('.') ? low.split('.').pop() || low : low
    if (excludeLowerSet?.has(shortName)) return
    if (!seen.has(low)) {
      seen.add(low)
      found.push(clean)
    }
  }

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i]
    if (tok.type !== 'word' || !TABLE_CLAUSE_KEYWORDS.has(tok.upper)) continue
    // Skip `DELETE FROM` duplicate or `EXTRACT(x FROM y)` where preceding is inside function call
    if (tok.upper === 'FROM' && i >= 2 && tokens[i - 2].type === 'word' && tokens[i - 2].upper === 'EXTRACT') {
      continue
    }

    let j = i + 1
    // Skip optional ONLY / LATERAL
    while (j < tokens.length && tokens[j].type === 'word' && (tokens[j].upper === 'ONLY' || tokens[j].upper === 'LATERAL')) {
      j += 1
    }
    // Skip CREATE [OR REPLACE] [TEMP|TEMPORARY] TABLE [IF NOT EXISTS]
    if (tok.upper === 'TABLE') {
      if (j + 2 < tokens.length && tokens[j].upper === 'IF' && tokens[j + 1].upper === 'NOT' && tokens[j + 2].upper === 'EXISTS') {
        j += 3
      }
    }
    if (j >= tokens.length) continue
    const next = tokens[j]
    if (next.type === 'symbol' && next.text === '(') continue
    if (next.type !== 'word' && next.type !== 'ident') continue
    if (next.type === 'word' && NON_TABLE_FOLLOWERS.has(next.upper)) continue
    // Skip table-valued function calls like `FROM func(...)`
    if (j + 1 < tokens.length && tokens[j + 1].type === 'symbol' && tokens[j + 1].text === '(') continue

    let fullName = next.text
    let k = j + 1
    while (k + 1 < tokens.length && tokens[k].type === 'symbol' && tokens[k].text === '.' && (tokens[k + 1].type === 'word' || tokens[k + 1].type === 'ident')) {
      fullName += `.${tokens[k + 1].text}`
      k += 2
    }
    pushTable(fullName)
  }

  return found
}

function computeSubqueryDepthFromTokens(tokens: SqlToken[]): number {
  let maxDepth = 0
  const stack: boolean[] = [] // true if this paren opened a subquery (SELECT/WITH)

  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i]
    if (tok.type === 'symbol' && tok.text === '(') {
      const next = tokens[i + 1]
      const isSubquery = Boolean(next && next.type === 'word' && (next.upper === 'SELECT' || next.upper === 'WITH'))
      stack.push(isSubquery)
      if (isSubquery) {
        const curDepth = stack.reduce((acc, flag) => acc + (flag ? 1 : 0), 0)
        if (curDepth > maxDepth) maxDepth = curDepth
      }
    } else if (tok.type === 'symbol' && tok.text === ')') {
      stack.pop()
    }
  }
  return maxDepth
}

function classifyStatementKind(firstTok?: SqlToken): SqlStatementKind {
  if (!firstTok || firstTok.type !== 'word') return 'OTHER'
  const u = firstTok.upper
  if (u === 'SELECT' || u === 'VALUES' || u === 'TABLE' || u === 'SHOW' || u === 'DESCRIBE' || u === 'DESC' || u === 'EXPLAIN') {
    return u === 'SELECT' ? 'SELECT' : 'OTHER'
  }
  if (u === 'WITH') return 'WITH'
  if (u === 'INSERT' || u === 'REPLACE' || u === 'MERGE') return 'INSERT'
  if (u === 'UPDATE') return 'UPDATE'
  if (u === 'DELETE' || u === 'TRUNCATE') return 'DELETE'
  if (u === 'CREATE' || u === 'ALTER' || u === 'DROP') return 'DDL'
  return 'OTHER'
}

function parseLeadingCtes(
  sql: string,
  stmtTokens: SqlToken[],
  lineStarts: number[]
): { isRecursive: boolean; ctes: SqlCteNode[]; mainBodyStartIdx: number } {
  if (stmtTokens.length === 0 || stmtTokens[0].type !== 'word' || stmtTokens[0].upper !== 'WITH') {
    return { isRecursive: false, ctes: [], mainBodyStartIdx: 0 }
  }

  let i = 1
  let isRecursive = false
  if (i < stmtTokens.length && stmtTokens[i].type === 'word' && stmtTokens[i].upper === 'RECURSIVE') {
    isRecursive = true
    i += 1
  }

  const rawCtes: Array<{
    name: string
    startOffset: number
    endOffset: number
    bodyStartOffset: number
    bodyEndOffset: number
    bodyTokens: SqlToken[]
  }> = []

  while (i < stmtTokens.length) {
    const nameTok = stmtTokens[i]
    if (!nameTok || (nameTok.type !== 'word' && nameTok.type !== 'ident')) break
    const cteStartOffset = nameTok.start
    const cteName = nameTok.text
    i += 1

    // Optional column alias list: cte_name(a, b)
    if (i < stmtTokens.length && stmtTokens[i].type === 'symbol' && stmtTokens[i].text === '(') {
      let depth = 0
      while (i < stmtTokens.length) {
        if (stmtTokens[i].type === 'symbol' && stmtTokens[i].text === '(') depth += 1
        else if (stmtTokens[i].type === 'symbol' && stmtTokens[i].text === ')') {
          depth -= 1
          if (depth === 0) {
            i += 1
            break
          }
        }
        i += 1
      }
    }

    if (i >= stmtTokens.length || stmtTokens[i].type !== 'word' || stmtTokens[i].upper !== 'AS') {
      break
    }
    i += 1

    // Optional PG materialized hint: AS [NOT] MATERIALIZED (...)
    if (i < stmtTokens.length && stmtTokens[i].type === 'word' && stmtTokens[i].upper === 'NOT') {
      i += 1
    }
    if (i < stmtTokens.length && stmtTokens[i].type === 'word' && stmtTokens[i].upper === 'MATERIALIZED') {
      i += 1
    }

    if (i >= stmtTokens.length || stmtTokens[i].type !== 'symbol' || stmtTokens[i].text !== '(') {
      break
    }

    const openParenIdx = i
    let depth = 0
    let closeParenIdx = -1
    while (i < stmtTokens.length) {
      if (stmtTokens[i].type === 'symbol' && stmtTokens[i].text === '(') depth += 1
      else if (stmtTokens[i].type === 'symbol' && stmtTokens[i].text === ')') {
        depth -= 1
        if (depth === 0) {
          closeParenIdx = i
          i += 1
          break
        }
      }
      i += 1
    }
    if (closeParenIdx < 0) break

    const bodyTokens = stmtTokens.slice(openParenIdx + 1, closeParenIdx)
    rawCtes.push({
      name: cteName,
      startOffset: cteStartOffset,
      endOffset: stmtTokens[closeParenIdx].end,
      bodyStartOffset: stmtTokens[openParenIdx].end,
      bodyEndOffset: stmtTokens[closeParenIdx].start,
      bodyTokens
    })

    if (i < stmtTokens.length && stmtTokens[i].type === 'symbol' && stmtTokens[i].text === ',') {
      i += 1
      continue
    }
    break
  }

  const allCteNamesLower = new Map<string, string>()
  for (const rc of rawCtes) {
    allCteNamesLower.set(rc.name.toLowerCase(), rc.name)
  }
  const cteExcludeSet = new Set(allCteNamesLower.keys())

  const ctes: SqlCteNode[] = rawCtes.map((rc) => {
    const rawRefs = extractTableReferencesFromTokens(rc.bodyTokens)
    const deps: string[] = []
    const depSeen = new Set<string>()
    const physicalTables: string[] = []
    const tblSeen = new Set<string>()

    for (const ref of rawRefs) {
      const low = ref.toLowerCase()
      const matchedCte = allCteNamesLower.get(low)
      if (matchedCte) {
        if (low !== rc.name.toLowerCase() && !depSeen.has(low)) {
          depSeen.add(low)
          deps.push(matchedCte)
        }
      } else if (!tblSeen.has(low)) {
        tblSeen.add(low)
        physicalTables.push(ref)
      }
    }

    const selfRecursive = rawRefs.some((r) => r.toLowerCase() === rc.name.toLowerCase())
    return {
      name: rc.name,
      recursive: isRecursive && selfRecursive,
      startLine: offsetToLine(lineStarts, rc.startOffset),
      endLine: offsetToLine(lineStarts, Math.max(rc.startOffset, rc.endOffset - 1)),
      bodySql: sql.slice(rc.bodyStartOffset, rc.bodyEndOffset).trim(),
      rawDefSql: sql.slice(rc.startOffset, rc.endOffset).trim(),
      dependencies: deps,
      referencedTables: physicalTables.filter((t) => !cteExcludeSet.has(t.toLowerCase())),
      subqueryDepth: computeSubqueryDepthFromTokens(rc.bodyTokens)
    }
  })

  return { isRecursive, ctes, mainBodyStartIdx: i }
}

export function buildSqlStructureOutline(sql: string): SqlStructureOutline {
  const source = sql || ''
  const lineStarts = buildLineStarts(source)
  const totalLines = lineStarts.length
  const tokens = tokenizeSqlClean(source, lineStarts)
  const rawStatements = splitTokensIntoStatements(tokens)

  const statements: SqlStatementOutlineItem[] = []
  const allCtes: Array<{ statementIndex: number; cte: SqlCteNode }> = []
  const globalTables: string[] = []
  const globalTablesSeen = new Set<string>()
  let maxSubqueryDepth = 0

  rawStatements.forEach((stmtTokens, idx) => {
    const startOffset = stmtTokens[0].start
    const endOffset = stmtTokens[stmtTokens.length - 1].end
    const startLine = offsetToLine(lineStarts, startOffset)
    const endLine = offsetToLine(lineStarts, Math.max(startOffset, endOffset - 1))
    const rawStmtSql = source.slice(startOffset, endOffset).trim()
    const kind = classifyStatementKind(stmtTokens[0])
    const { isRecursive, ctes, mainBodyStartIdx } = parseLeadingCtes(source, stmtTokens, lineStarts)

    const cteNameSet = new Set(ctes.map((c) => c.name.toLowerCase()))
    const allStmtTables = extractTableReferencesFromTokens(stmtTokens, cteNameSet)
    const mainTokens = stmtTokens.slice(mainBodyStartIdx)
    const mainSubqueryDepth = computeSubqueryDepthFromTokens(mainTokens)
    const cteMaxDepth = ctes.reduce((m, c) => Math.max(m, c.subqueryDepth), 0)
    const subqueryDepth = Math.max(mainSubqueryDepth, cteMaxDepth)

    if (subqueryDepth > maxSubqueryDepth) maxSubqueryDepth = subqueryDepth

    for (const tbl of allStmtTables) {
      const low = tbl.toLowerCase()
      if (!globalTablesSeen.has(low)) {
        globalTablesSeen.add(low)
        globalTables.push(tbl)
      }
    }

    const compactSummary = rawStmtSql.replace(/\s+/g, ' ').slice(0, 72)
    const stmtIndex = idx + 1

    ctes.forEach((cte) => {
      allCtes.push({ statementIndex: stmtIndex, cte })
    })

    statements.push({
      index: stmtIndex,
      kind,
      summary: compactSummary,
      startLine,
      endLine,
      startOffset,
      endOffset,
      sql: rawStmtSql,
      isRecursiveWith: isRecursive,
      ctes,
      referencedTables: allStmtTables,
      subqueryDepth
    })
  })

  return {
    statements,
    allCtes,
    allReferencedTables: globalTables,
    maxSubqueryDepth,
    totalLines
  }
}

export function extractIsolatedCteExecutionSql(
  sql: string,
  cteName: string,
  options?: { statementIndex?: number; limit?: number; dialect?: string }
): IsolatedCteSqlResult | null {
  const targetClean = (cteName || '').trim()
  if (!targetClean) return null
  const targetLower = targetClean.toLowerCase()
  const outline = buildSqlStructureOutline(sql)

  let matchedStmt: SqlStatementOutlineItem | null = null
  let matchedCte: SqlCteNode | null = null

  for (const stmt of outline.statements) {
    if (options?.statementIndex !== undefined && stmt.index !== options.statementIndex) continue
    const found = stmt.ctes.find((c) => c.name.toLowerCase() === targetLower)
    if (found) {
      matchedStmt = stmt
      matchedCte = found
      break
    }
  }

  if (!matchedStmt || !matchedCte) return null

  // Collect transitive upstream CTE dependencies via DFS, preserving declaration order
  const cteByLower = new Map<string, SqlCteNode>()
  for (const c of matchedStmt.ctes) {
    cteByLower.set(c.name.toLowerCase(), c)
  }

  const neededLower = new Set<string>()
  const visitDeps = (nameLower: string) => {
    if (neededLower.has(nameLower)) return
    neededLower.add(nameLower)
    const node = cteByLower.get(nameLower)
    if (!node) return
    for (const dep of node.dependencies) {
      visitDeps(dep.toLowerCase())
    }
  }
  visitDeps(matchedCte.name.toLowerCase())

  const orderedIncluded = matchedStmt.ctes.filter((c) => neededLower.has(c.name.toLowerCase()))
  const needsRecursive = matchedStmt.isRecursiveWith || orderedIncluded.some((c) => c.recursive)
  const limit = Math.max(1, options?.limit ?? 100)
  const dialect = (options?.dialect || 'mysql').toLowerCase()

  const withHeader = needsRecursive ? 'WITH RECURSIVE' : 'WITH'
  const cteBlocks = orderedIncluded.map((c) => c.rawDefSql).join(',\n')

  let selectTail = `SELECT * FROM ${matchedCte.name} LIMIT ${limit};`
  if (dialect.includes('oracle') || dialect.includes('dameng') || dialect === 'dm') {
    selectTail = `SELECT * FROM ${matchedCte.name} WHERE ROWNUM <= ${limit};`
  } else if (dialect.includes('mssql') || dialect.includes('sqlserver')) {
    selectTail = `SELECT TOP ${limit} * FROM ${matchedCte.name};`
  }

  return {
    cteName: matchedCte.name,
    includedCtes: orderedIncluded.map((c) => c.name),
    recursive: needsRecursive,
    sql: `${withHeader}\n${cteBlocks}\n${selectTail}`,
    startLine: matchedCte.startLine,
    endLine: matchedCte.endLine
  }
}

// ============================================================================
// 5. Conditional Heatmap, Data Bar & Inline SVG Sparkline Helpers
// ============================================================================

export type HeatmapPalette = 'cool_warm' | 'emerald' | 'amber_rose'

export interface HeatmapCellStyle {
  backgroundColor: string
  ratio: number
  level: 'low' | 'mid' | 'high'
}

export interface ColumnNumericRange {
  min: number
  max: number
  count: number
}

export function computeColumnNumericRange(
  rows: ZenithGridRow[],
  colName: string,
  colIndex = 0
): ColumnNumericRange | null {
  let min = Number.POSITIVE_INFINITY
  let max = Number.NEGATIVE_INFINITY
  let count = 0

  for (let i = 0; i < rows.length; i += 1) {
    const n = parseCellNumber(readCell(rows[i], colName, colIndex))
    if (n === null) continue
    if (n < min) min = n
    if (n > max) max = n
    count += 1
  }
  if (count === 0) return null
  return { min, max, count }
}

export function computeColumnHeatmapStyle(
  value: unknown,
  min: number,
  max: number,
  options?: { palette?: HeatmapPalette; dark?: boolean }
): HeatmapCellStyle | null {
  const num = parseCellNumber(value)
  if (num === null || !Number.isFinite(min) || !Number.isFinite(max)) return null

  const rawRatio = max === min ? 0.5 : (num - min) / (max - min)
  const ratio = Math.max(0, Math.min(1, rawRatio))
  const palette = options?.palette ?? 'cool_warm'
  const dark = Boolean(options?.dark)
  const alpha = dark ? (0.14 + ratio * 0.28) : (0.08 + ratio * 0.24)
  const alphaRounded = Number(alpha.toFixed(3))

  let r = 37
  let g = 99
  let b = 235

  if (palette === 'cool_warm') {
    if (ratio <= 0.5) {
      const t = ratio * 2
      // Cool blue (#2563eb) -> Emerald/Neutral (#10b981)
      r = Math.round(37 + (16 - 37) * t)
      g = Math.round(99 + (185 - 99) * t)
      b = Math.round(235 + (129 - 235) * t)
    } else {
      const t = (ratio - 0.5) * 2
      // Amber (#f59e0b) -> Rose/Red (#ef4444)
      r = Math.round(245 + (239 - 245) * t)
      g = Math.round(158 + (68 - 158) * t)
      b = Math.round(11 + (68 - 11) * t)
    }
  } else if (palette === 'emerald') {
    r = 16
    g = 185
    b = 129
  } else {
    // amber_rose
    r = Math.round(245 + (225 - 245) * ratio)
    g = Math.round(158 + (29 - 158) * ratio)
    b = Math.round(11 + (72 - 11) * ratio)
  }

  const level: 'low' | 'mid' | 'high' = ratio < 0.34 ? 'low' : ratio < 0.67 ? 'mid' : 'high'
  return {
    backgroundColor: `rgba(${r}, ${g}, ${b}, ${alphaRounded})`,
    ratio: Number(ratio.toFixed(4)),
    level
  }
}

export function computeCellDataBarPct(
  value: unknown,
  min: number,
  max: number,
  options?: { zeroBaseline?: boolean }
): number | null {
  const num = parseCellNumber(value)
  if (num === null || !Number.isFinite(min) || !Number.isFinite(max)) return null

  const zeroBaseline = options?.zeroBaseline ?? true
  const baseMin = zeroBaseline ? Math.min(0, min) : min
  const baseMax = zeroBaseline ? Math.max(0, max) : max
  const span = baseMax - baseMin

  if (span === 0) {
    return num === 0 ? 0 : 100
  }
  const pct = ((num - baseMin) / span) * 100
  const clamped = Math.max(0, Math.min(100, pct))
  return Math.round(clamped * 10) / 10
}

export interface SparklinePointCoord {
  x: number
  y: number
  value: number
}

export interface SparklineSvgResult {
  points: string
  linePath: string
  areaPath: string
  coords: SparklinePointCoord[]
  min: number
  max: number
  lastValue: number | null
  deltaPct: number | null
  width: number
  height: number
}

export function buildInlineSparklineSvgPoints(
  values: Array<number | string | null | undefined>,
  options?: { width?: number; height?: number; padding?: number }
): SparklineSvgResult {
  const width = Math.max(16, options?.width ?? 96)
  const height = Math.max(10, options?.height ?? 24)
  const padding = Math.max(0, Math.min(Math.floor(Math.min(width, height) / 4), options?.padding ?? 2))

  const nums: number[] = []
  for (const v of values) {
    const parsed = parseCellNumber(v)
    if (parsed !== null) nums.push(parsed)
  }

  if (nums.length === 0) {
    return {
      points: '',
      linePath: '',
      areaPath: '',
      coords: [],
      min: 0,
      max: 0,
      lastValue: null,
      deltaPct: null,
      width,
      height
    }
  }

  const min = Math.min(...nums)
  const max = Math.max(...nums)
  const span = max - min
  const innerW = Math.max(1, width - padding * 2)
  const innerH = Math.max(1, height - padding * 2)
  const baselineY = height - padding

  const coords: SparklinePointCoord[] = nums.map((val, idx) => {
    const x =
      nums.length === 1
        ? padding + innerW / 2
        : padding + (idx / (nums.length - 1)) * innerW
    const norm = span === 0 ? 0.5 : (val - min) / span
    const y = padding + (1 - norm) * innerH
    return {
      x: Number(x.toFixed(2)),
      y: Number(y.toFixed(2)),
      value: val
    }
  })

  const points = coords.map((c) => `${c.x},${c.y}`).join(' ')
  const linePath =
    coords.length === 1
      ? `M ${padding} ${coords[0].y} L ${width - padding} ${coords[0].y}`
      : `M ${coords.map((c) => `${c.x} ${c.y}`).join(' L ')}`
  const areaPath =
    coords.length === 1
      ? `M ${padding} ${baselineY} L ${padding} ${coords[0].y} L ${width - padding} ${coords[0].y} L ${width - padding} ${baselineY} Z`
      : `${linePath} L ${coords[coords.length - 1].x} ${baselineY} L ${coords[0].x} ${baselineY} Z`

  const first = nums[0]
  const lastValue = nums[nums.length - 1]
  const deltaPct =
    nums.length >= 2 && first !== 0
      ? Number((((lastValue - first) / Math.abs(first)) * 100).toFixed(1))
      : null

  return {
    points,
    linePath,
    areaPath,
    coords,
    min,
    max,
    lastValue,
    deltaPct,
    width,
    height
  }
}
