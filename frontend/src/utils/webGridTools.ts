/**
 * 企业级 Web 双轴虚拟结果网格纯工具库
 * 提供矩形选区统计、多列优先级排序、横纵双向虚拟窗口计算、空白/NULL 显影检测、
 * 快捷分组透视汇总、离线 WKT/GeoJSON 矢量 SVG 提取以及多格式数据/代码复制。
 */

export type GridRow = Record<string, unknown> | unknown[]

export interface GridCellCoord {
  row: number
  col: number
}

export interface GridSelectionRange {
  start: GridCellCoord
  end: GridCellCoord
}

export interface NormalizedGridBounds {
  minRow: number
  maxRow: number
  minCol: number
  maxCol: number
}

export interface GridRangeStats {
  count: number
  nonNull: number
  distinct: number
  numericCount: number
  sum: number | null
  avg: number | null
  median: number | null
  min: number | null
  max: number | null
}

export interface GridSortSpec {
  column: string
  direction: 'asc' | 'desc'
}

export interface VerticalWindow {
  startIndex: number
  endIndex: number
  topSpacerPx: number
  bottomSpacerPx: number
  totalHeightPx: number
}

export interface HorizontalColumnWindow {
  startIndex: number
  endIndex: number
  leftSpacerPx: number
  rightSpacerPx: number
  totalWidthPx: number
}

export interface CellWhitespaceInfo {
  isNull: boolean
  isEmptyString: boolean
  leadingSpaces: number
  trailingSpaces: number
  hasTab: boolean
  hasNewline: boolean
  hasZeroWidth: boolean
  hasAnomaly: boolean
  visualPreview: string
}

export type PivotAggregation = 'count' | 'sum' | 'avg' | 'min' | 'max'

export interface PivotRow {
  groupKey: string
  count: number
  value: number | null
  sharePct: number
}

export interface PivotSummaryResult {
  groupColumn: string
  valueColumn: string | null
  aggregation: PivotAggregation
  totalRows: number
  groups: PivotRow[]
}

export interface GeoSvgPoint {
  cx: number
  cy: number
}

export interface GeoSvgPreview {
  kind: 'WKT' | 'GeoJSON'
  geometryType: string
  width: number
  height: number
  viewBox: string
  paths: string[]
  points: GeoSvgPoint[]
  bbox: {
    minX: number
    minY: number
    maxX: number
    maxY: number
  }
  vertexCount: number
}

export type GridCopyFormat = 'markdown' | 'csv' | 'json' | 'typescript' | 'java' | 'python'

export interface NullHandlingOptions {
  treatStringNull?: boolean
}

const STRICT_NUM_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/
const PURE_INT_RE = /^[+-]?\d+$/
const CSV_FORMULA_PREFIX_RE = /^[\t\r ]*[=+\-@]/
const ZERO_WIDTH_RE = /[\u200B-\u200D\uFEFF]/
const COLLATOR = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' })

export function getGridCellValue(row: GridRow, column: string, colIndex: number): unknown {
  if (Array.isArray(row)) {
    return row[colIndex]
  }
  if (row && typeof row === 'object') {
    return (row as Record<string, unknown>)[column]
  }
  return undefined
}

export function isNullCell(val: unknown, options?: NullHandlingOptions): boolean {
  if (val === null || val === undefined) return true
  if (options?.treatStringNull && val === 'NULL') return true
  return false
}

export function stringifyGridCell(val: unknown): string {
  if (val === null || val === undefined) return ''
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val)
}

export function parseNumericCell(val: unknown): number | null {
  if (typeof val === 'number') {
    return Number.isFinite(val) ? val : null
  }
  if (typeof val === 'bigint') {
    const n = Number(val)
    return Number.isFinite(n) ? n : null
  }
  if (typeof val === 'string') {
    const trimmed = val.trim()
    if (!trimmed || !STRICT_NUM_RE.test(trimmed)) return null
    const n = Number(trimmed)
    return Number.isFinite(n) ? n : null
  }
  return null
}

// ==================== 1. 矩形选区边界与即时统计 ====================

export function normalizeSelectionBounds(
  range: GridSelectionRange | null,
  rowCount?: number,
  colCount?: number
): NormalizedGridBounds | null {
  if (!range) return null
  let minRow = Math.min(range.start.row, range.end.row)
  let maxRow = Math.max(range.start.row, range.end.row)
  let minCol = Math.min(range.start.col, range.end.col)
  let maxCol = Math.max(range.start.col, range.end.col)

  if (typeof rowCount === 'number') {
    if (rowCount <= 0) return null
    minRow = Math.max(0, Math.min(minRow, rowCount - 1))
    maxRow = Math.max(0, Math.min(maxRow, rowCount - 1))
  }
  if (typeof colCount === 'number') {
    if (colCount <= 0) return null
    minCol = Math.max(0, Math.min(minCol, colCount - 1))
    maxCol = Math.max(0, Math.min(maxCol, colCount - 1))
  }
  if (minRow > maxRow || minCol > maxCol) return null
  return { minRow, maxRow, minCol, maxCol }
}

export function isCellInSelection(
  row: number,
  col: number,
  bounds: NormalizedGridBounds | null
): boolean {
  if (!bounds) return false
  return row >= bounds.minRow && row <= bounds.maxRow && col >= bounds.minCol && col <= bounds.maxCol
}

export function computeRangeStats(
  rows: GridRow[],
  columns: string[],
  bounds: NormalizedGridBounds | null,
  options?: NullHandlingOptions
): GridRangeStats {
  if (!bounds || rows.length === 0 || columns.length === 0) {
    return {
      count: 0,
      nonNull: 0,
      distinct: 0,
      numericCount: 0,
      sum: null,
      avg: null,
      median: null,
      min: null,
      max: null
    }
  }

  const clamped = normalizeSelectionBounds(
    {
      start: { row: bounds.minRow, col: bounds.minCol },
      end: { row: bounds.maxRow, col: bounds.maxCol }
    },
    rows.length,
    columns.length
  )
  if (!clamped) {
    return {
      count: 0,
      nonNull: 0,
      distinct: 0,
      numericCount: 0,
      sum: null,
      avg: null,
      median: null,
      min: null,
      max: null
    }
  }

  let count = 0
  let nonNull = 0
  const distinctSet = new Set<string>()
  const numbers: number[] = []

  for (let r = clamped.minRow; r <= clamped.maxRow; r += 1) {
    const row = rows[r]
    for (let c = clamped.minCol; c <= clamped.maxCol; c += 1) {
      count += 1
      const val = getGridCellValue(row, columns[c], c)
      if (isNullCell(val, options)) continue
      nonNull += 1
      distinctSet.add(stringifyGridCell(val))
      const num = parseNumericCell(val)
      if (num !== null) {
        numbers.push(num)
      }
    }
  }

  if (numbers.length === 0) {
    return {
      count,
      nonNull,
      distinct: distinctSet.size,
      numericCount: 0,
      sum: null,
      avg: null,
      median: null,
      min: null,
      max: null
    }
  }

  numbers.sort((a, b) => a - b)
  let sum = 0
  for (let i = 0; i < numbers.length; i += 1) {
    sum += numbers[i]
  }
  const mid = Math.floor(numbers.length / 2)
  const median =
    numbers.length % 2 === 1 ? numbers[mid] : (numbers[mid - 1] + numbers[mid]) / 2

  return {
    count,
    nonNull,
    distinct: distinctSet.size,
    numericCount: numbers.length,
    sum,
    avg: sum / numbers.length,
    median,
    min: numbers[0],
    max: numbers[numbers.length - 1]
  }
}

// ==================== 2. 多列优先级排序 (Shift+Click) ====================

export function toggleMultiColumnSort(
  current: GridSortSpec[],
  column: string,
  multi: boolean
): GridSortSpec[] {
  const existingIdx = current.findIndex((s) => s.column === column)
  if (!multi) {
    if (existingIdx !== -1 && current.length === 1) {
      const existing = current[0]
      if (existing.direction === 'asc') {
        return [{ column, direction: 'desc' }]
      }
      return []
    }
    return [{ column, direction: 'asc' }]
  }

  const next = current.map((s) => ({ ...s }))
  if (existingIdx === -1) {
    next.push({ column, direction: 'asc' })
  } else if (next[existingIdx].direction === 'asc') {
    next[existingIdx].direction = 'desc'
  } else {
    next.splice(existingIdx, 1)
  }
  return next
}

function compareNonNullGridValues(a: unknown, b: unknown): number {
  const na = parseNumericCell(a)
  const nb = parseNumericCell(b)
  if (na !== null && nb !== null) {
    const sa = typeof a === 'string' ? a.trim() : ''
    const sb = typeof b === 'string' ? b.trim() : ''
    if (
      sa.length > 15 &&
      sb.length > 15 &&
      PURE_INT_RE.test(sa) &&
      PURE_INT_RE.test(sb)
    ) {
      try {
        const ba = BigInt(sa)
        const bb = BigInt(sb)
        return ba < bb ? -1 : ba > bb ? 1 : 0
      } catch {
        // fall through to numeric comparison
      }
    }
    return na - nb
  }
  return COLLATOR.compare(stringifyGridCell(a), stringifyGridCell(b))
}

export function sortGridRows<T extends GridRow>(
  rows: T[],
  columns: string[],
  sortSpecs: GridSortSpec[],
  options?: NullHandlingOptions
): T[] {
  if (!sortSpecs.length || rows.length <= 1) return [...rows]
  const resolvedSpecs = sortSpecs
    .map((spec) => ({
      column: spec.column,
      colIndex: columns.indexOf(spec.column),
      factor: spec.direction === 'desc' ? -1 : 1
    }))
    .filter((s) => s.colIndex >= 0)

  if (resolvedSpecs.length === 0) return [...rows]

  return [...rows].sort((ra, rb) => {
    for (let i = 0; i < resolvedSpecs.length; i += 1) {
      const spec = resolvedSpecs[i]
      const va = getGridCellValue(ra, spec.column, spec.colIndex)
      const vb = getGridCellValue(rb, spec.column, spec.colIndex)
      const aNull = isNullCell(va, options)
      const bNull = isNullCell(vb, options)
      if (aNull && bNull) continue
      if (aNull) return 1
      if (bNull) return -1
      const cmp = compareNonNullGridValues(va, vb)
      if (cmp !== 0) return cmp * spec.factor
    }
    return 0
  })
}

// ==================== 3. 横纵双轴虚拟窗口计算 ====================

export function computeVerticalWindow(
  totalRows: number,
  rowHeight: number,
  scrollTop: number,
  viewportHeight: number,
  overscanRows = 8
): VerticalWindow {
  const safeRowHeight = Math.max(1, rowHeight)
  const totalHeightPx = Math.max(0, totalRows) * safeRowHeight
  if (totalRows <= 0) {
    return {
      startIndex: 0,
      endIndex: 0,
      topSpacerPx: 0,
      bottomSpacerPx: 0,
      totalHeightPx: 0
    }
  }

  const safeScroll = Math.max(0, scrollTop)
  const safeViewport = Math.max(safeRowHeight, viewportHeight)
  const rawStart = Math.floor(safeScroll / safeRowHeight)
  const visibleCount = Math.ceil(safeViewport / safeRowHeight)
  const startIndex = Math.max(0, rawStart - overscanRows)
  const endIndex = Math.min(totalRows, rawStart + visibleCount + overscanRows)

  return {
    startIndex,
    endIndex,
    topSpacerPx: startIndex * safeRowHeight,
    bottomSpacerPx: Math.max(0, (totalRows - endIndex) * safeRowHeight),
    totalHeightPx
  }
}

export function computeHorizontalColumnWindow(
  columnWidths: number[],
  scrollLeft: number,
  viewportWidth: number,
  overscanPx = 240
): HorizontalColumnWindow {
  const count = columnWidths.length
  if (count === 0) {
    return {
      startIndex: 0,
      endIndex: 0,
      leftSpacerPx: 0,
      rightSpacerPx: 0,
      totalWidthPx: 0
    }
  }

  const prefix = new Array<number>(count + 1)
  prefix[0] = 0
  for (let i = 0; i < count; i += 1) {
    prefix[i + 1] = prefix[i] + Math.max(40, columnWidths[i] || 140)
  }
  const totalWidthPx = prefix[count]

  const safeScroll = Math.max(0, scrollLeft)
  const safeViewport = Math.max(120, viewportWidth)
  const minX = Math.max(0, safeScroll - overscanPx)
  const maxX = Math.min(totalWidthPx, safeScroll + safeViewport + overscanPx)

  // 二分定位首个右边界 > minX 的列索引
  let lo = 0
  let hi = count - 1
  let startIndex = 0
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (prefix[mid + 1] > minX) {
      startIndex = mid
      hi = mid - 1
    } else {
      lo = mid + 1
    }
  }

  // 二分定位最后一个左边界 < maxX 的列索引 + 1
  lo = startIndex
  hi = count
  let endIndex = count
  while (lo < hi) {
    const mid = (lo + hi) >> 1
    if (prefix[mid] < maxX) {
      lo = mid + 1
    } else {
      hi = mid
    }
  }
  endIndex = Math.max(startIndex + 1, Math.min(count, lo))

  const leftSpacerPx = prefix[startIndex]
  const rightSpacerPx = Math.max(0, totalWidthPx - prefix[endIndex])

  return {
    startIndex,
    endIndex,
    leftSpacerPx,
    rightSpacerPx,
    totalWidthPx
  }
}

function measureApproxTextPx(text: string): number {
  let px = 0
  const maxLen = Math.min(text.length, 90)
  for (let i = 0; i < maxLen; i += 1) {
    const code = text.charCodeAt(i)
    px += code > 0x2e80 ? 13 : 7.8
  }
  return px
}

export function estimateAutoFitColumnWidth(
  columnName: string,
  rows: GridRow[],
  colIndex: number,
  minWidth = 96,
  maxWidth = 420,
  sampleSize = 200
): number {
  let best = measureApproxTextPx(columnName) + 56
  const limit = Math.min(rows.length, sampleSize)
  for (let i = 0; i < limit; i += 1) {
    const val = getGridCellValue(rows[i], columnName, colIndex)
    if (val === null || val === undefined) continue
    const text = stringifyGridCell(val).replace(/\r?\n/g, ' ')
    const w = measureApproxTextPx(text) + 28
    if (w > best) best = w
  }
  return Math.round(Math.max(minWidth, Math.min(maxWidth, best)))
}

// ==================== 4. 空白 / NULL / 空串 / 尾随空格显影检测 ====================

export function inspectCellWhitespace(
  rawVal: unknown,
  options?: NullHandlingOptions
): CellWhitespaceInfo {
  if (isNullCell(rawVal, options)) {
    return {
      isNull: true,
      isEmptyString: false,
      leadingSpaces: 0,
      trailingSpaces: 0,
      hasTab: false,
      hasNewline: false,
      hasZeroWidth: false,
      hasAnomaly: false,
      visualPreview: '<NULL>'
    }
  }

  const str = stringifyGridCell(rawVal)
  if (str.length === 0) {
    return {
      isNull: false,
      isEmptyString: true,
      leadingSpaces: 0,
      trailingSpaces: 0,
      hasTab: false,
      hasNewline: false,
      hasZeroWidth: false,
      hasAnomaly: false,
      visualPreview: '""'
    }
  }

  const leadMatch = /^ +/.exec(str)
  const leadingSpaces = leadMatch ? leadMatch[0].length : 0
  const trailMatch = / +$/.exec(str)
  const trailingSpaces =
    leadingSpaces === str.length ? 0 : trailMatch ? trailMatch[0].length : 0
  const hasTab = str.includes('\t')
  const hasNewline = str.includes('\n') || str.includes('\r')
  const hasZeroWidth = ZERO_WIDTH_RE.test(str)
  const hasAnomaly =
    leadingSpaces > 0 || trailingSpaces > 0 || hasTab || hasNewline || hasZeroWidth

  let core = str
  if (leadingSpaces > 0) {
    core = '·'.repeat(leadingSpaces) + core.slice(leadingSpaces)
  }
  if (trailingSpaces > 0) {
    core = core.slice(0, core.length - trailingSpaces) + '·'.repeat(trailingSpaces)
  }
  const visualPreview = core
    .replace(/\t/g, '→')
    .replace(/\r\n|\r|\n/g, '↵')
    .replace(/[\u200B-\u200D\uFEFF]/g, '⦸')

  return {
    isNull: false,
    isEmptyString: false,
    leadingSpaces,
    trailingSpaces,
    hasTab,
    hasNewline,
    hasZeroWidth,
    hasAnomaly,
    visualPreview
  }
}

// ==================== 5. 快捷分组透视汇总 (Quick Pivot) ====================

export function computeQuickPivot(
  rows: GridRow[],
  columns: string[],
  groupColumn: string,
  valueColumn?: string | null,
  aggregation: PivotAggregation = 'count',
  maxGroups = 200,
  options?: NullHandlingOptions
): PivotSummaryResult {
  const groupIdx = columns.indexOf(groupColumn)
  const valCol = valueColumn && columns.includes(valueColumn) ? valueColumn : null
  const valIdx = valCol ? columns.indexOf(valCol) : -1

  if (groupIdx < 0 || rows.length === 0) {
    return {
      groupColumn,
      valueColumn: valCol,
      aggregation,
      totalRows: rows.length,
      groups: []
    }
  }

  interface Bucket {
    count: number
    numCount: number
    sum: number
    min: number
    max: number
  }

  const buckets = new Map<string, Bucket>()
  for (let i = 0; i < rows.length; i += 1) {
    const rawGroup = getGridCellValue(rows[i], groupColumn, groupIdx)
    const groupKey = isNullCell(rawGroup, options)
      ? '<NULL>'
      : stringifyGridCell(rawGroup) === ''
        ? '""'
        : stringifyGridCell(rawGroup)

    let b = buckets.get(groupKey)
    if (!b) {
      b = {
        count: 0,
        numCount: 0,
        sum: 0,
        min: Number.POSITIVE_INFINITY,
        max: Number.NEGATIVE_INFINITY
      }
      buckets.set(groupKey, b)
    }
    b.count += 1

    if (valIdx >= 0 && valCol) {
      const rawVal = getGridCellValue(rows[i], valCol, valIdx)
      const num = parseNumericCell(rawVal)
      if (num !== null) {
        b.numCount += 1
        b.sum += num
        if (num < b.min) b.min = num
        if (num > b.max) b.max = num
      }
    }
  }

  const totalRows = rows.length
  const groups: PivotRow[] = []
  for (const [groupKey, b] of buckets.entries()) {
    let metricValue: number | null = b.count
    if (aggregation !== 'count') {
      if (b.numCount === 0) {
        metricValue = null
      } else if (aggregation === 'sum') {
        metricValue = b.sum
      } else if (aggregation === 'avg') {
        metricValue = b.sum / b.numCount
      } else if (aggregation === 'min') {
        metricValue = b.min
      } else if (aggregation === 'max') {
        metricValue = b.max
      }
    }
    groups.push({
      groupKey,
      count: b.count,
      value: metricValue,
      sharePct: totalRows > 0 ? Math.round((b.count / totalRows) * 10000) / 100 : 0
    })
  }

  groups.sort((a, b) => {
    const va = a.value ?? Number.NEGATIVE_INFINITY
    const vb = b.value ?? Number.NEGATIVE_INFINITY
    if (vb !== va) return vb - va
    if (b.count !== a.count) return b.count - a.count
    return COLLATOR.compare(a.groupKey, b.groupKey)
  })

  return {
    groupColumn,
    valueColumn: valCol,
    aggregation,
    totalRows,
    groups: groups.slice(0, maxGroups)
  }
}

// ==================== 6. 离线 WKT / GeoJSON 轻量级 SVG 提取器 ====================

type Coord2D = [number, number]

interface RawGeoShapes {
  kind: 'WKT' | 'GeoJSON'
  geometryType: string
  points: Coord2D[]
  polylines: Array<{ coords: Coord2D[]; closed: boolean }>
}

function parseCoordSequence(text: string): Coord2D[] {
  const out: Coord2D[] = []
  const parts = text.split(',')
  for (const part of parts) {
    const nums = part
      .trim()
      .replace(/^[()]+|[()]+$/g, '')
      .split(/\s+/)
      .filter(Boolean)
    if (nums.length >= 2) {
      const x = Number(nums[0])
      const y = Number(nums[1])
      if (Number.isFinite(x) && Number.isFinite(y)) {
        out.push([x, y])
      }
    }
  }
  return out
}

function splitTopLevelGroups(body: string): string[] {
  const groups: string[] = []
  let depth = 0
  let start = -1
  for (let i = 0; i < body.length; i += 1) {
    const ch = body[i]
    if (ch === '(') {
      if (depth === 0) start = i + 1
      depth += 1
    } else if (ch === ')') {
      depth -= 1
      if (depth === 0 && start >= 0) {
        groups.push(body.slice(start, i))
        start = -1
      }
    }
  }
  return groups
}

function parseWktShapes(input: string): RawGeoShapes | null {
  const cleaned = input.trim().replace(/^SRID\s*=\s*\d+\s*;\s*/i, '')
  const header = /^(POINT|MULTIPOINT|LINESTRING|MULTILINESTRING|POLYGON|MULTIPOLYGON|GEOMETRYCOLLECTION)\s*(?:ZM|Z|M)?\s*\(([\s\S]*)\)$/i.exec(
    cleaned
  )
  if (!header) return null
  const geomType = header[1].toUpperCase()
  const body = header[2].trim()
  if (!body || /^EMPTY$/i.test(body)) return null

  const points: Coord2D[] = []
  const polylines: Array<{ coords: Coord2D[]; closed: boolean }> = []

  if (geomType === 'POINT') {
    const coords = parseCoordSequence(body)
    if (coords.length > 0) points.push(coords[0])
  } else if (geomType === 'MULTIPOINT') {
    const coords = parseCoordSequence(body)
    points.push(...coords)
  } else if (geomType === 'LINESTRING') {
    const coords = parseCoordSequence(body)
    if (coords.length >= 2) polylines.push({ coords, closed: false })
  } else if (geomType === 'MULTILINESTRING') {
    for (const g of splitTopLevelGroups(body)) {
      const coords = parseCoordSequence(g)
      if (coords.length >= 2) polylines.push({ coords, closed: false })
    }
  } else if (geomType === 'POLYGON') {
    for (const ring of splitTopLevelGroups(body)) {
      const coords = parseCoordSequence(ring)
      if (coords.length >= 3) polylines.push({ coords, closed: true })
    }
  } else if (geomType === 'MULTIPOLYGON') {
    for (const poly of splitTopLevelGroups(body)) {
      for (const ring of splitTopLevelGroups(poly)) {
        const coords = parseCoordSequence(ring)
        if (coords.length >= 3) polylines.push({ coords, closed: true })
      }
    }
  } else if (geomType === 'GEOMETRYCOLLECTION') {
    // 提取集合内的各子几何体
    const subRe = /(?:POINT|MULTIPOINT|LINESTRING|MULTILINESTRING|POLYGON|MULTIPOLYGON)\s*(?:ZM|Z|M)?\s*\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)/gi
    let m: RegExpExecArray | null
    while ((m = subRe.exec(body)) !== null) {
      const sub = parseWktShapes(m[0])
      if (sub) {
        points.push(...sub.points)
        polylines.push(...sub.polylines)
      }
    }
  }

  if (points.length === 0 && polylines.length === 0) return null
  return { kind: 'WKT', geometryType: geomType, points, polylines }
}

function toCoord2D(pair: unknown): Coord2D | null {
  if (!Array.isArray(pair) || pair.length < 2) return null
  const x = Number(pair[0])
  const y = Number(pair[1])
  if (!Number.isFinite(x) || !Number.isFinite(y)) return null
  return [x, y]
}

function collectGeoJsonObject(
  obj: any,
  points: Coord2D[],
  polylines: Array<{ coords: Coord2D[]; closed: boolean }>
): string | null {
  if (!obj || typeof obj !== 'object' || typeof obj.type !== 'string') return null
  const type = obj.type
  if (type === 'Feature') {
    return collectGeoJsonObject(obj.geometry, points, polylines) ? 'Feature' : null
  }
  if (type === 'FeatureCollection' && Array.isArray(obj.features)) {
    let any = false
    for (const f of obj.features) {
      if (collectGeoJsonObject(f, points, polylines)) any = true
    }
    return any ? 'FeatureCollection' : null
  }
  if (type === 'GeometryCollection' && Array.isArray(obj.geometries)) {
    let any = false
    for (const g of obj.geometries) {
      if (collectGeoJsonObject(g, points, polylines)) any = true
    }
    return any ? 'GeometryCollection' : null
  }
  if (type === 'Point') {
    const pt = toCoord2D(obj.coordinates)
    if (pt) {
      points.push(pt)
      return type
    }
    return null
  }
  if (type === 'MultiPoint' && Array.isArray(obj.coordinates)) {
    for (const item of obj.coordinates) {
      const pt = toCoord2D(item)
      if (pt) points.push(pt)
    }
    return points.length > 0 ? type : null
  }
  if (type === 'LineString' && Array.isArray(obj.coordinates)) {
    const coords = obj.coordinates.map(toCoord2D).filter((c: Coord2D | null): c is Coord2D => c !== null)
    if (coords.length >= 2) {
      polylines.push({ coords, closed: false })
      return type
    }
    return null
  }
  if (type === 'MultiLineString' && Array.isArray(obj.coordinates)) {
    for (const line of obj.coordinates) {
      if (!Array.isArray(line)) continue
      const coords = line.map(toCoord2D).filter((c: Coord2D | null): c is Coord2D => c !== null)
      if (coords.length >= 2) polylines.push({ coords, closed: false })
    }
    return polylines.length > 0 ? type : null
  }
  if (type === 'Polygon' && Array.isArray(obj.coordinates)) {
    for (const ring of obj.coordinates) {
      if (!Array.isArray(ring)) continue
      const coords = ring.map(toCoord2D).filter((c: Coord2D | null): c is Coord2D => c !== null)
      if (coords.length >= 3) polylines.push({ coords, closed: true })
    }
    return polylines.length > 0 ? type : null
  }
  if (type === 'MultiPolygon' && Array.isArray(obj.coordinates)) {
    for (const poly of obj.coordinates) {
      if (!Array.isArray(poly)) continue
      for (const ring of poly) {
        if (!Array.isArray(ring)) continue
        const coords = ring.map(toCoord2D).filter((c: Coord2D | null): c is Coord2D => c !== null)
        if (coords.length >= 3) polylines.push({ coords, closed: true })
      }
    }
    return polylines.length > 0 ? type : null
  }
  return null
}

function parseGeoJsonShapes(rawVal: unknown): RawGeoShapes | null {
  let obj: unknown = rawVal
  if (typeof rawVal === 'string') {
    const trimmed = rawVal.trim()
    if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return null
    try {
      obj = JSON.parse(trimmed)
    } catch {
      return null
    }
  }
  if (!obj || typeof obj !== 'object') return null
  const points: Coord2D[] = []
  const polylines: Array<{ coords: Coord2D[]; closed: boolean }> = []
  const geomType = collectGeoJsonObject(obj, points, polylines)
  if (!geomType || (points.length === 0 && polylines.length === 0)) return null
  return { kind: 'GeoJSON', geometryType: geomType, points, polylines }
}

export function extractGeoSvgPreview(
  rawVal: unknown,
  width = 320,
  height = 220,
  padding = 16
): GeoSvgPreview | null {
  if (rawVal === null || rawVal === undefined) return null
  let shapes: RawGeoShapes | null = null
  if (typeof rawVal === 'string') {
    shapes = parseWktShapes(rawVal) || parseGeoJsonShapes(rawVal)
  } else if (typeof rawVal === 'object') {
    shapes = parseGeoJsonShapes(rawVal)
  }
  if (!shapes) return null

  let minX = Number.POSITIVE_INFINITY
  let minY = Number.POSITIVE_INFINITY
  let maxX = Number.NEGATIVE_INFINITY
  let maxY = Number.NEGATIVE_INFINITY
  let vertexCount = 0

  const track = ([x, y]: Coord2D) => {
    vertexCount += 1
    if (x < minX) minX = x
    if (x > maxX) maxX = x
    if (y < minY) minY = y
    if (y > maxY) maxY = y
  }

  for (const pt of shapes.points) track(pt)
  for (const pl of shapes.polylines) {
    for (const pt of pl.coords) track(pt)
  }
  if (vertexCount === 0) return null

  const innerW = Math.max(10, width - padding * 2)
  const innerH = Math.max(10, height - padding * 2)
  const spanX = maxX - minX
  const spanY = maxY - minY

  const project = ([x, y]: Coord2D): [number, number] => {
    const scale =
      spanX === 0 && spanY === 0
        ? 1
        : Math.min(
            spanX > 0 ? innerW / spanX : Number.POSITIVE_INFINITY,
            spanY > 0 ? innerH / spanY : Number.POSITIVE_INFINITY
          )
    const offsetX = padding + (innerW - spanX * scale) / 2
    const offsetY = padding + (innerH - spanY * scale) / 2
    const px = spanX === 0 ? width / 2 : offsetX + (x - minX) * scale
    const py = spanY === 0 ? height / 2 : height - (offsetY + (y - minY) * scale)
    return [Math.round(px * 100) / 100, Math.round(py * 100) / 100]
  }

  const paths = shapes.polylines.map((pl) => {
    const segs = pl.coords.map((pt, idx) => {
      const [px, py] = project(pt)
      return `${idx === 0 ? 'M' : 'L'} ${px} ${py}`
    })
    if (pl.closed) segs.push('Z')
    return segs.join(' ')
  })

  const projectedPoints: GeoSvgPoint[] = shapes.points.map((pt) => {
    const [cx, cy] = project(pt)
    return { cx, cy }
  })

  return {
    kind: shapes.kind,
    geometryType: shapes.geometryType,
    width,
    height,
    viewBox: `0 0 ${width} ${height}`,
    paths,
    points: projectedPoints,
    bbox: { minX, minY, maxX, maxY },
    vertexCount
  }
}

// ==================== 7. 列名复制与多格式数据 / 代码导出 ====================

export function formatColumnNamesCopy(
  columnNames: string[],
  mode: 'plain' | 'comma' | 'quoted',
  quoteChar = '`'
): string {
  const clean = columnNames.filter((c) => typeof c === 'string' && c.length > 0)
  if (clean.length === 0) return ''
  if (mode === 'plain') return clean.join('\n')
  if (mode === 'comma') return clean.join(', ')
  return clean.map((c) => `${quoteChar}${c.replaceAll(quoteChar, quoteChar + quoteChar)}${quoteChar}`).join(', ')
}

function toPascalCase(name: string): string {
  const parts = name
    .replace(/[^A-Za-z0-9]+/g, ' ')
    .trim()
    .split(/\s+/)
    .filter(Boolean)
  if (parts.length === 0) return 'QueryResult'
  const joined = parts.map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join('')
  return /^\d/.test(joined) ? `T${joined}` : joined
}

function toCamelCase(name: string): string {
  const pascal = toPascalCase(name)
  return pascal.charAt(0).toLowerCase() + pascal.slice(1)
}

function toSnakeCase(name: string): string {
  const s = name
    .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
    .replace(/[^A-Za-z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '')
    .toLowerCase()
  if (!s) return 'query_result'
  return /^\d/.test(s) ? `t_${s}` : s
}

function sanitizeIdentifier(col: string, idx: number, used: Set<string>): string {
  let id = toCamelCase(col)
  if (!/^[A-Za-z_$]/.test(id)) id = `col${idx + 1}`
  const reserved = new Set([
    'class', 'default', 'return', 'import', 'export', 'package', 'public', 'private',
    'static', 'void', 'int', 'long', 'double', 'boolean', 'new', 'null', 'true', 'false',
    'switch', 'case', 'for', 'while', 'if', 'else', 'try', 'catch', 'finally', 'interface', 'type'
  ])
  if (reserved.has(id)) id = `${id}Value`
  let candidate = id
  let suffix = 2
  while (used.has(candidate)) {
    candidate = `${id}${suffix}`
    suffix += 1
  }
  used.add(candidate)
  return candidate
}

type InferredKind = 'int' | 'float' | 'boolean' | 'string'

function inferColumnKind(
  rows: GridRow[],
  col: string,
  colIdx: number
): { kind: InferredKind; nullable: boolean } {
  let nullable = false
  let sawInt = false
  let sawFloat = false
  let sawBool = false
  let sawStr = false

  const limit = Math.min(rows.length, 200)
  for (let i = 0; i < limit; i += 1) {
    const v = getGridCellValue(rows[i], col, colIdx)
    if (v === null || v === undefined) {
      nullable = true
      continue
    }
    if (typeof v === 'boolean') {
      sawBool = true
    } else if (typeof v === 'number' && Number.isFinite(v)) {
      if (Number.isInteger(v)) sawInt = true
      else sawFloat = true
    } else {
      sawStr = true
    }
  }

  if (sawStr || (sawBool && (sawInt || sawFloat))) return { kind: 'string', nullable }
  if (sawFloat) return { kind: 'float', nullable }
  if (sawInt) return { kind: 'int', nullable }
  if (sawBool) return { kind: 'boolean', nullable }
  return { kind: 'string', nullable: true }
}

function escapeCsvCellSafe(val: unknown): string {
  if (val === null || val === undefined) return ''
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : ''
  let s = stringifyGridCell(val)
  if (!STRICT_NUM_RE.test(s.trim()) && CSV_FORMULA_PREFIX_RE.test(s)) {
    s = `'${s}`
  }
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

function escapeMarkdownCell(val: unknown): string {
  if (val === null || val === undefined) return 'NULL'
  return stringifyGridCell(val).replace(/\|/g, '\\|').replace(/\r?\n/g, '<br>')
}

function toJavaLiteral(val: unknown, kind: InferredKind): string {
  if (val === null || val === undefined) return 'null'
  if (kind === 'int') {
    const n = parseNumericCell(val)
    if (n !== null && Number.isInteger(n)) return `${n}L`
  }
  if (kind === 'float') {
    const n = parseNumericCell(val)
    if (n !== null) return `${n}d`
  }
  if (kind === 'boolean') {
    return val ? 'true' : 'false'
  }
  const s = stringifyGridCell(val)
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\r/g, '\\r')
    .replace(/\n/g, '\\n')
  return `"${s}"`
}

function toPythonLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'None'
  if (typeof val === 'boolean') return val ? 'True' : 'False'
  if (typeof val === 'number' && Number.isFinite(val)) return String(val)
  return JSON.stringify(stringifyGridCell(val))
}

export function formatGridRowsAs(
  format: GridCopyFormat,
  columns: string[],
  rows: GridRow[],
  tableNameHint = 'QueryResult'
): string {
  if (columns.length === 0) return ''

  if (format === 'markdown') {
    const header = `| ${columns.map(escapeMarkdownCell).join(' | ')} |`
    const sep = `| ${columns.map(() => '---').join(' | ')} |`
    const body = rows.map(
      (r) => `| ${columns.map((c, idx) => escapeMarkdownCell(getGridCellValue(r, c, idx))).join(' | ')} |`
    )
    return [header, sep, ...body].join('\n')
  }

  if (format === 'csv') {
    const header = columns.map(escapeCsvCellSafe).join(',')
    const body = rows.map((r) =>
      columns.map((c, idx) => escapeCsvCellSafe(getGridCellValue(r, c, idx))).join(',')
    )
    return [header, ...body].join('\n')
  }

  if (format === 'json') {
    const objs = rows.map((r) => {
      const rec: Record<string, unknown> = {}
      columns.forEach((c, idx) => {
        const val = getGridCellValue(r, c, idx)
        rec[c] = val === undefined ? null : val
      })
      return rec
    })
    return JSON.stringify(objs, null, 2)
  }

  const pascalName = toPascalCase(tableNameHint)
  const camelName = toCamelCase(tableNameHint)
  const snakeName = toSnakeCase(tableNameHint)

  if (format === 'typescript') {
    const usedIds = new Set<string>()
    const fieldSpecs = columns.map((c, idx) => {
      const meta = inferColumnKind(rows, c, idx)
      const tsBase =
        meta.kind === 'int' || meta.kind === 'float'
          ? 'number'
          : meta.kind === 'boolean'
            ? 'boolean'
            : 'string'
      const tsType = meta.nullable ? `${tsBase} | null` : tsBase
      const safeKey = /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(c) ? c : JSON.stringify(c)
      return { col: c, idx, safeKey, tsType, id: sanitizeIdentifier(c, idx, usedIds) }
    })

    const ifaceLines = [
      `export interface ${pascalName}Row {`,
      ...fieldSpecs.map((f) => `  ${f.safeKey}: ${f.tsType}`),
      '}'
    ]
    const objs = rows.map((r) => {
      const rec: Record<string, unknown> = {}
      columns.forEach((c, idx) => {
        const v = getGridCellValue(r, c, idx)
        rec[c] = v === undefined ? null : v
      })
      return rec
    })
    return `${ifaceLines.join('\n')}\n\nexport const ${camelName}Rows: ${pascalName}Row[] = ${JSON.stringify(objs, null, 2)}\n`
  }

  if (format === 'java') {
    const usedIds = new Set<string>()
    const fieldSpecs = columns.map((c, idx) => {
      const meta = inferColumnKind(rows, c, idx)
      const javaType =
        meta.kind === 'int'
          ? 'Long'
          : meta.kind === 'float'
            ? 'Double'
            : meta.kind === 'boolean'
              ? 'Boolean'
              : 'String'
      return {
        col: c,
        idx,
        fieldName: sanitizeIdentifier(c, idx, usedIds),
        javaType,
        kind: meta.kind
      }
    })

    const recordDecl = `public record ${pascalName}Row(\n${fieldSpecs
      .map((f) => `    ${f.javaType} ${f.fieldName}`)
      .join(',\n')}\n) {}`

    const rowInits = rows.map((r) => {
      const args = fieldSpecs
        .map((f) => toJavaLiteral(getGridCellValue(r, f.col, f.idx), f.kind))
        .join(', ')
      return `    new ${pascalName}Row(${args})`
    })

    return `${recordDecl}\n\njava.util.List<${pascalName}Row> ${camelName}Rows = java.util.List.of(\n${rowInits.join(',\n')}\n);\n`
  }

  // python
  const pyRows = rows.map((r) => {
    const pairs = columns.map((c, idx) => {
      const v = getGridCellValue(r, c, idx)
      return `${JSON.stringify(c)}: ${toPythonLiteral(v)}`
    })
    return `    {${pairs.join(', ')}},`
  })
  return `${snakeName}_rows = [\n${pyRows.join('\n')}\n]\n`
}
