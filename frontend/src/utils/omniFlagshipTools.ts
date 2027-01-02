/**
 * Omni Flagship Enterprise Web Workbench Pure Utilities (v0.10.28).
 *
 * Pure TypeScript module (zero DOM / framework runtime dependencies):
 * 1. DataGrip-style Postfix SQL expansion (.sel, .cnt, .nn, .null, .in, .join, .grp, .ord)
 * 2. Multi-feature GIS spatial parser (WKT/EWKT, Hex WKB/EWKB with SRID, GeoJSON),
 *    SVG viewport projector, ST_Intersects / ST_Within / ST_DWithin SQL builder & .geojson exporter
 * 3. Sticky Grid Totals (count, nonNull, sum, avg, min, max, p95) & safe AST Virtual Formula evaluator
 * 4. Clipboard TSV/Excel Paste-to-Insert/Upsert builder (MySQL, PG/SQLite, SQL Server MERGE)
 * 5. Named SQL parameter extraction (:param, ${var}, @param), profile substitution & profile persistence
 */

// ============================================================================
// 1. DataGrip-style Postfix SQL Expansion
// ============================================================================

export interface PostfixExpandOptions {
  knownTables?: string[]
  primaryTable?: string
  joinTargetTable?: string
}

export interface PostfixTemplateSpec {
  suffix: string
  label: string
  description: string
  example: string
}

export interface PostfixExpansionResult {
  suffix: string
  target: string
  expanded: string
  sql: string
  replacedFrom: number
  replacedTo: number
  cursorOffset: number
  label: string
  description: string
}

export const OMNI_POSTFIX_TEMPLATES: readonly PostfixTemplateSpec[] = [
  {
    suffix: '.sel',
    label: '快捷查询前 100 行',
    description: '展开为 SELECT * FROM <表名> LIMIT 100;',
    example: 'orders.sel → SELECT * FROM orders LIMIT 100;'
  },
  {
    suffix: '.cnt',
    label: '统计总行数',
    description: '展开为 SELECT COUNT(*) FROM <表名>;',
    example: 'orders.cnt → SELECT COUNT(*) FROM orders;'
  },
  {
    suffix: '.nn',
    label: '非空过滤条件',
    description: '展开为 <字段> IS NOT NULL',
    example: 'u.email.nn → u.email IS NOT NULL'
  },
  {
    suffix: '.null',
    label: '空值过滤条件',
    description: '展开为 <字段> IS NULL',
    example: 'deleted_at.null → deleted_at IS NULL'
  },
  {
    suffix: '.in',
    label: '集合包含过滤',
    description: '展开为 <字段> IN (...)',
    example: 'status.in → status IN ()'
  },
  {
    suffix: '.join',
    label: '外键/关联表连接模板',
    description: '根据外键列或目标表智能展开 JOIN ... ON ...',
    example: 'o.user_id.join → JOIN users ON o.user_id = users.id'
  },
  {
    suffix: '.grp',
    label: '分组聚合子句',
    description: '展开为 GROUP BY <字段>',
    example: 'status.grp → GROUP BY status'
  },
  {
    suffix: '.ord',
    label: '倒序排序子句',
    description: '展开为 ORDER BY <字段> DESC',
    example: 'created_at.ord → ORDER BY created_at DESC'
  }
] as const

function stripIdentQuotes(raw: string): string {
  const s = raw.trim()
  if (s.length >= 2) {
    if ((s.startsWith('`') && s.endsWith('`')) || (s.startsWith('"') && s.endsWith('"'))) {
      return s.slice(1, -1)
    }
    if (s.startsWith('[') && s.endsWith(']')) {
      return s.slice(1, -1)
    }
  }
  return s
}

function singularizeName(name: string): string {
  const clean = stripIdentQuotes(name)
  if (/ies$/i.test(clean) && clean.length > 3) return `${clean.slice(0, -3)}y`
  if (/ses$/i.test(clean) && clean.length > 3) return clean.slice(0, -2)
  if (/s$/i.test(clean) && !/ss$/i.test(clean) && clean.length > 2) return clean.slice(0, -1)
  return clean
}

function pluralizeName(name: string): string {
  const clean = stripIdentQuotes(name)
  if (/y$/i.test(clean) && !/[aeiou]y$/i.test(clean)) return `${clean.slice(0, -1)}ies`
  if (/(?:s|x|z|ch|sh)$/i.test(clean)) return `${clean}es`
  if (/s$/i.test(clean)) return clean
  return `${clean}s`
}

function resolveBestTableMatch(baseEntity: string, knownTables?: string[]): string {
  const plural = pluralizeName(baseEntity)
  if (!knownTables || knownTables.length === 0) return plural
  const lowerBase = baseEntity.toLowerCase()
  const lowerPlural = plural.toLowerCase()
  const exactPlural = knownTables.find((t) => t.toLowerCase() === lowerPlural)
  if (exactPlural) return exactPlural
  const exactSingular = knownTables.find((t) => t.toLowerCase() === lowerBase)
  if (exactSingular) return exactSingular
  const suffixHit = knownTables.find(
    (t) => t.toLowerCase().endsWith(`_${lowerPlural}`) || t.toLowerCase().endsWith(`_${lowerBase}`)
  )
  return suffixHit || plural
}

function buildJoinExpansion(expr: string, options?: PostfixExpandOptions): { snippet: string; cursorDelta: number } {
  const parts = expr.split('.')
  const lastPart = stripIdentQuotes(parts[parts.length - 1] || expr)
  const hasQualifier = parts.length > 1

  // Case 1: FK column pattern like `o.user_id`, `orders.account_id`, or `user_id`
  const fkMatch = /^(.+)_id$/i.exec(lastPart)
  if (fkMatch && fkMatch[1]) {
    const targetTable = options?.joinTargetTable || resolveBestTableMatch(fkMatch[1], options?.knownTables)
    const lhs = !hasQualifier && options?.primaryTable ? `${options.primaryTable}.${expr}` : expr
    const snippet = `JOIN ${targetTable} ON ${lhs} = ${targetTable}.id`
    return { snippet, cursorDelta: snippet.length }
  }

  // Case 2: Qualified non-id column like `o.order_no.join`
  if (hasQualifier) {
    const targetTable = options?.joinTargetTable || 'target_table'
    const snippet = `JOIN ${targetTable} ON ${expr} = ${targetTable}.${lastPart}`
    return { snippet, cursorDelta: snippet.length }
  }

  // Case 3: Bare table name like `users.join`
  if (options?.primaryTable && options.primaryTable.toLowerCase() !== lastPart.toLowerCase()) {
    const fkCol = `${singularizeName(lastPart)}_id`
    const snippet = `JOIN ${expr} ON ${options.primaryTable}.${fkCol} = ${expr}.id`
    return { snippet, cursorDelta: snippet.length }
  }

  const snippet = `JOIN ${expr} ON ${expr}.id = `
  return { snippet, cursorDelta: snippet.length }
}

function isOffsetInsideStringOrComment(sql: string, targetOffset: number): boolean {
  let i = 0
  const n = Math.min(targetOffset, sql.length)
  let inSingle = false
  let inLineComment = false
  let inBlockComment = false

  while (i < n) {
    const ch = sql[i]
    const next = i + 1 < sql.length ? sql[i + 1] : ''
    if (inLineComment) {
      if (ch === '\n') inLineComment = false
      i += 1
      continue
    }
    if (inBlockComment) {
      if (ch === '*' && next === '/') {
        inBlockComment = false
        i += 2
        continue
      }
      i += 1
      continue
    }
    if (inSingle) {
      if (ch === '\\' && i + 1 < n) {
        i += 2
        continue
      }
      if (ch === "'" && next === "'") {
        i += 2
        continue
      }
      if (ch === "'") inSingle = false
      i += 1
      continue
    }
    if (ch === '-' && next === '-') {
      inLineComment = true
      i += 2
      continue
    }
    if (ch === '/' && next === '*') {
      inBlockComment = true
      i += 2
      continue
    }
    if (ch === "'") {
      inSingle = true
      i += 1
      continue
    }
    i += 1
  }
  return inSingle || inLineComment || inBlockComment
}

function renderPostfixBySuffix(
  suffix: string,
  expr: string,
  options?: PostfixExpandOptions
): { snippet: string; cursorDelta: number } | null {
  switch (suffix) {
    case '.sel': {
      const snippet = `SELECT * FROM ${expr} LIMIT 100;`
      return { snippet, cursorDelta: snippet.length }
    }
    case '.cnt': {
      const snippet = `SELECT COUNT(*) FROM ${expr};`
      return { snippet, cursorDelta: snippet.length }
    }
    case '.nn': {
      const snippet = `${expr} IS NOT NULL`
      return { snippet, cursorDelta: snippet.length }
    }
    case '.null': {
      const snippet = `${expr} IS NULL`
      return { snippet, cursorDelta: snippet.length }
    }
    case '.in': {
      const prefix = `${expr} IN (`
      const snippet = `${prefix})`
      return { snippet, cursorDelta: prefix.length }
    }
    case '.join':
      return buildJoinExpansion(expr, options)
    case '.grp': {
      const snippet = `GROUP BY ${expr}`
      return { snippet, cursorDelta: snippet.length }
    }
    case '.ord':
    case '.desc': {
      const snippet = `ORDER BY ${expr} DESC`
      return { snippet, cursorDelta: snippet.length }
    }
    default:
      return null
  }
}

const POSTFIX_TAIL_RE =
  /((?:`[^`]+`|"[^"]+"|\[[^\]]+\]|[A-Za-z_][A-Za-z0-9_$]*)(?:\.(?:`[^`]+`|"[^"]+"|\[[^\]]+\]|[A-Za-z_][A-Za-z0-9_$]*))?)\.([A-Za-z]{2,8})$/

const POSTFIX_SUGGEST_RE =
  /((?:`[^`]+`|"[^"]+"|\[[^\]]+\]|[A-Za-z_][A-Za-z0-9_$]*)(?:\.(?:`[^`]+`|"[^"]+"|\[[^\]]+\]|[A-Za-z_][A-Za-z0-9_$]*))?)\.([A-Za-z]*)$/

/**
 * Expands a DataGrip-style postfix SQL token ending at `cursorOffset` (defaults to end of `sqlText`).
 */
export function expandPostfixSql(
  sqlText: string,
  cursorOffset?: number,
  options?: PostfixExpandOptions
): PostfixExpansionResult | null {
  if (!sqlText) return null
  const pos = cursorOffset === undefined ? sqlText.length : Math.max(0, Math.min(cursorOffset, sqlText.length))
  if (isOffsetInsideStringOrComment(sqlText, pos)) return null

  const lineStart = sqlText.lastIndexOf('\n', Math.max(0, pos - 1)) + 1
  const linePrefix = sqlText.slice(lineStart, pos)
  const m = POSTFIX_TAIL_RE.exec(linePrefix)
  if (!m) return null

  const target = m[1]
  const suffix = `.${m[2].toLowerCase()}`
  const rendered = renderPostfixBySuffix(suffix, target, options)
  if (!rendered) return null

  const meta =
    OMNI_POSTFIX_TEMPLATES.find((t) => t.suffix === suffix) ||
    OMNI_POSTFIX_TEMPLATES.find((t) => t.suffix === '.ord')!

  const replacedFrom = pos - m[0].length
  const replacedTo = pos
  const nextSql = sqlText.slice(0, replacedFrom) + rendered.snippet + sqlText.slice(replacedTo)

  return {
    suffix,
    target,
    expanded: rendered.snippet,
    sql: nextSql,
    replacedFrom,
    replacedTo,
    cursorOffset: replacedFrom + rendered.cursorDelta,
    label: meta.label,
    description: meta.description
  }
}

export interface PostfixCompletionCandidate {
  suffix: string
  target: string
  replaceLength: number
  expanded: string
  snippetText: string
  label: string
  description: string
}

export function listPostfixSqlCompletions(
  linePrefix: string,
  options?: PostfixExpandOptions
): PostfixCompletionCandidate[] {
  if (!linePrefix) return []
  const m = POSTFIX_SUGGEST_RE.exec(linePrefix)
  if (!m) return []
  const target = m[1]
  const typed = `.${(m[2] || '').toLowerCase()}`
  const replaceLength = m[0].length

  return OMNI_POSTFIX_TEMPLATES.filter((t) => t.suffix.startsWith(typed)).map((tpl) => {
    const rendered = renderPostfixBySuffix(tpl.suffix, target, options)!
    const snippetText = tpl.suffix === '.in' ? `${target} IN ($0)` : rendered.snippet
    return {
      suffix: tpl.suffix,
      target,
      replaceLength,
      expanded: rendered.snippet,
      snippetText,
      label: tpl.label,
      description: tpl.description
    }
  })
}

// ============================================================================
// 2. Multi-Feature GIS Spatial Parser, SVG Projector, Spatial SQL & GeoJSON
// ============================================================================

export type SpatialGeometryType =
  | 'Point'
  | 'LineString'
  | 'Polygon'
  | 'MultiPoint'
  | 'MultiLineString'
  | 'MultiPolygon'

export type SpatialEncodingFormat = 'WKT' | 'EWKT' | 'WKB' | 'EWKB' | 'GeoJSON'

export interface SpatialBBox {
  minX: number
  minY: number
  maxX: number
  maxY: number
}

export type Coord2D = [number, number]

export interface ParsedSpatialFeature {
  id: string
  format: SpatialEncodingFormat
  geometryType: SpatialGeometryType
  srid: number | null
  coordinates:
    | Coord2D
    | Coord2D[]
    | Coord2D[][]
    | Coord2D[][][]
  bbox: SpatialBBox
  vertexCount: number
  properties: Record<string, unknown>
}

export interface SpatialGridLine {
  axis: 'x' | 'y'
  worldValue: number
  svgPos: number
  label: string
}

export interface ProjectedSpatialItem {
  id: string
  feature: ParsedSpatialFeature
  geometryType: SpatialGeometryType
  color: string
  svgPaths: string[]
  svgPoints: Array<{ cx: number; cy: number; lon: number; lat: number }>
  labelPoint: { x: number; y: number }
}

export interface ProjectedSpatialViewport {
  width: number
  height: number
  padding: number
  bbox: SpatialBBox
  srid: number | null
  scale: number
  featureCount: number
  totalVertices: number
  gridLines: SpatialGridLine[]
  items: ProjectedSpatialItem[]
  worldToSvg: (lon: number, lat: number) => { x: number; y: number }
  svgToWorld: (x: number, y: number) => { lon: number; lat: number }
}

const LAYER_PALETTE = [
  '#2563eb',
  '#059669',
  '#d97706',
  '#7c3aed',
  '#dc2626',
  '#0891b2',
  '#db2777',
  '#4f46e5'
]

function createEmptyBBox(): SpatialBBox {
  return {
    minX: Number.POSITIVE_INFINITY,
    minY: Number.POSITIVE_INFINITY,
    maxX: Number.NEGATIVE_INFINITY,
    maxY: Number.NEGATIVE_INFINITY
  }
}

function extendBBox(bbox: SpatialBBox, x: number, y: number): void {
  if (x < bbox.minX) bbox.minX = x
  if (y < bbox.minY) bbox.minY = y
  if (x > bbox.maxX) bbox.maxX = x
  if (y > bbox.maxY) bbox.maxY = y
}

function stripOneOuterParen(input: string): string {
  const s = input.trim()
  if (!s.startsWith('(') || !s.endsWith(')')) return s
  let depth = 0
  for (let i = 0; i < s.length; i += 1) {
    if (s[i] === '(') depth += 1
    else if (s[i] === ')') {
      depth -= 1
      if (depth === 0 && i < s.length - 1) {
        return s
      }
    }
  }
  return depth === 0 ? s.slice(1, -1).trim() : s
}

function splitTopLevelCommas(input: string): string[] {
  const parts: string[] = []
  let depth = 0
  let start = 0
  for (let i = 0; i < input.length; i += 1) {
    const ch = input[i]
    if (ch === '(') depth += 1
    else if (ch === ')') depth = Math.max(0, depth - 1)
    else if (ch === ',' && depth === 0) {
      parts.push(input.slice(start, i).trim())
      start = i + 1
    }
  }
  const tail = input.slice(start).trim()
  if (tail) parts.push(tail)
  return parts
}

function parseWktPointCoord(token: string): Coord2D | null {
  const clean = stripOneOuterParen(token)
  if (!clean) return null
  const nums = clean.split(/\s+/).map(Number)
  if (nums.length < 2 || !Number.isFinite(nums[0]) || !Number.isFinite(nums[1])) return null
  return [nums[0], nums[1]]
}

function parseWktCoordSequence(seqText: string): Coord2D[] | null {
  const inner = stripOneOuterParen(seqText)
  if (!inner) return null
  const rawTokens = splitTopLevelCommas(inner)
  const out: Coord2D[] = []
  for (const tok of rawTokens) {
    const pt = parseWktPointCoord(tok)
    if (!pt) return null
    out.push(pt)
  }
  return out.length > 0 ? out : null
}

function parseWktPolygonRings(polyText: string): Coord2D[][] | null {
  const inner = stripOneOuterParen(polyText)
  if (!inner) return null
  const ringTexts = splitTopLevelCommas(inner)
  const rings: Coord2D[][] = []
  for (const rt of ringTexts) {
    const ring = parseWktCoordSequence(rt)
    if (!ring || ring.length < 3) return null
    rings.push(ring)
  }
  return rings.length > 0 ? rings : null
}

function finalizeSpatialFeature(
  format: SpatialEncodingFormat,
  geometryType: SpatialGeometryType,
  coordinates: ParsedSpatialFeature['coordinates'],
  srid: number | null,
  options?: { rowIndex?: number; properties?: Record<string, unknown>; id?: string }
): ParsedSpatialFeature | null {
  const bbox = createEmptyBBox()
  let vertexCount = 0

  const visitCoord = (pt: unknown): boolean => {
    if (!Array.isArray(pt) || pt.length < 2) return false
    const x = Number(pt[0])
    const y = Number(pt[1])
    if (!Number.isFinite(x) || !Number.isFinite(y)) return false
    extendBBox(bbox, x, y)
    vertexCount += 1
    return true
  }

  let valid = true
  if (geometryType === 'Point') {
    valid = visitCoord(coordinates)
  } else if (geometryType === 'LineString' || geometryType === 'MultiPoint') {
    const arr = coordinates as Coord2D[]
    if (!Array.isArray(arr) || arr.length === 0) return null
    for (const pt of arr) {
      if (!visitCoord(pt)) { valid = false; break }
    }
  } else if (geometryType === 'Polygon' || geometryType === 'MultiLineString') {
    const rings = coordinates as Coord2D[][]
    if (!Array.isArray(rings) || rings.length === 0) return null
    for (const ring of rings) {
      if (!Array.isArray(ring) || ring.length === 0) { valid = false; break }
      for (const pt of ring) {
        if (!visitCoord(pt)) { valid = false; break }
      }
      if (!valid) break
    }
  } else if (geometryType === 'MultiPolygon') {
    const polys = coordinates as Coord2D[][][]
    if (!Array.isArray(polys) || polys.length === 0) return null
    for (const poly of polys) {
      if (!Array.isArray(poly) || poly.length === 0) { valid = false; break }
      for (const ring of poly) {
        if (!Array.isArray(ring) || ring.length === 0) { valid = false; break }
        for (const pt of ring) {
          if (!visitCoord(pt)) { valid = false; break }
        }
        if (!valid) break
      }
      if (!valid) break
    }
  } else {
    return null
  }

  if (!valid || vertexCount === 0 || !Number.isFinite(bbox.minX)) return null

  const id =
    options?.id ||
    (options?.rowIndex !== undefined ? `feat_${options.rowIndex + 1}` : `feat_${Math.random().toString(36).slice(2, 8)}`)

  return {
    id,
    format,
    geometryType,
    srid,
    coordinates,
    bbox,
    vertexCount,
    properties: options?.properties ? { ...options.properties } : {}
  }
}

function tryParseWkt(
  text: string,
  options?: { rowIndex?: number; properties?: Record<string, unknown>; id?: string }
): ParsedSpatialFeature | null {
  let s = text.trim()
  let srid: number | null = null
  let format: SpatialEncodingFormat = 'WKT'

  const sridMatch = /^SRID\s*=\s*(\d+)\s*;\s*/i.exec(s)
  if (sridMatch) {
    srid = Number(sridMatch[1])
    format = 'EWKT'
    s = s.slice(sridMatch[0].length).trim()
  }

  const headMatch =
    /^(POINT|LINESTRING|POLYGON|MULTIPOINT|MULTILINESTRING|MULTIPOLYGON)\s*(?:ZM|Z|M)?\s*(\([\s\S]+\))$/i.exec(s)
  if (!headMatch) return null

  const upperType = headMatch[1].toUpperCase()
  const body = headMatch[2].trim()

  if (upperType === 'POINT') {
    const pt = parseWktPointCoord(body)
    return pt ? finalizeSpatialFeature(format, 'Point', pt, srid, options) : null
  }
  if (upperType === 'LINESTRING') {
    const line = parseWktCoordSequence(body)
    return line && line.length >= 2
      ? finalizeSpatialFeature(format, 'LineString', line, srid, options)
      : null
  }
  if (upperType === 'POLYGON') {
    const rings = parseWktPolygonRings(body)
    return rings ? finalizeSpatialFeature(format, 'Polygon', rings, srid, options) : null
  }
  if (upperType === 'MULTIPOINT') {
    const pts = parseWktCoordSequence(body)
    return pts ? finalizeSpatialFeature(format, 'MultiPoint', pts, srid, options) : null
  }
  if (upperType === 'MULTILINESTRING') {
    const inner = stripOneOuterParen(body)
    const parts = splitTopLevelCommas(inner)
    const lines: Coord2D[][] = []
    for (const p of parts) {
      const line = parseWktCoordSequence(p)
      if (!line || line.length < 2) return null
      lines.push(line)
    }
    return lines.length > 0 ? finalizeSpatialFeature(format, 'MultiLineString', lines, srid, options) : null
  }
  if (upperType === 'MULTIPOLYGON') {
    const inner = stripOneOuterParen(body)
    const polyParts = splitTopLevelCommas(inner)
    const polys: Coord2D[][][] = []
    for (const pp of polyParts) {
      const rings = parseWktPolygonRings(pp)
      if (!rings) return null
      polys.push(rings)
    }
    return polys.length > 0 ? finalizeSpatialFeature(format, 'MultiPolygon', polys, srid, options) : null
  }
  return null
}

function tryParseHexWkb(
  rawText: string,
  options?: { rowIndex?: number; properties?: Record<string, unknown>; id?: string }
): ParsedSpatialFeature | null {
  let hex = rawText.trim()
  if (hex.startsWith('0x') || hex.startsWith('0X') || hex.startsWith('\\x') || hex.startsWith('\\X')) {
    hex = hex.slice(2)
  }
  // Minimum WKB Point is 1 (endian) + 4 (type) + 16 (2 float64) = 21 bytes = 42 hex chars
  if (hex.length < 42 || hex.length % 2 !== 0 || !/^[0-9a-fA-F]+$/.test(hex)) return null
  const firstByte = hex.slice(0, 2)
  if (firstByte !== '00' && firstByte !== '01') return null

  const bytes = new Uint8Array(hex.length / 2)
  for (let i = 0; i < bytes.length; i += 1) {
    bytes[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16)
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const cursor = { offset: 0, topSrid: null as number | null, hasEwkbFlag: false }

  const readPointCoords = (dims: number, le: boolean): Coord2D | null => {
    if (cursor.offset + dims * 8 > view.byteLength) return null
    const x = view.getFloat64(cursor.offset, le)
    const y = view.getFloat64(cursor.offset + 8, le)
    cursor.offset += dims * 8
    if (!Number.isFinite(x) || !Number.isFinite(y)) return null
    return [x, y]
  }

  const readLinearRing = (dims: number, le: boolean): Coord2D[] | null => {
    if (cursor.offset + 4 > view.byteLength) return null
    const count = view.getUint32(cursor.offset, le)
    cursor.offset += 4
    if (count === 0 || count > 500000 || cursor.offset + count * dims * 8 > view.byteLength) return null
    const pts: Coord2D[] = []
    for (let i = 0; i < count; i += 1) {
      const pt = readPointCoords(dims, le)
      if (!pt) return null
      pts.push(pt)
    }
    return pts
  }

  const readGeometry = (depth: number): { type: SpatialGeometryType; coords: any } | null => {
    if (depth > 6 || cursor.offset + 5 > view.byteLength) return null
    const byteOrder = view.getUint8(cursor.offset)
    if (byteOrder !== 0 && byteOrder !== 1) return null
    const le = byteOrder === 1
    cursor.offset += 1

    const typeWord = view.getUint32(cursor.offset, le)
    cursor.offset += 4

    let hasZ = (typeWord & 0x80000000) !== 0
    let hasM = (typeWord & 0x40000000) !== 0
    const hasSrid = (typeWord & 0x20000000) !== 0
    if (hasZ || hasM || hasSrid) {
      cursor.hasEwkbFlag = true
    }

    let baseType = typeWord & 0x1fffffff
    if (baseType >= 3000 && baseType < 4000) {
      hasZ = true
      hasM = true
      baseType -= 3000
    } else if (baseType >= 2000 && baseType < 3000) {
      hasM = true
      baseType -= 2000
    } else if (baseType >= 1000 && baseType < 2000) {
      hasZ = true
      baseType -= 1000
    }

    if (hasSrid) {
      if (cursor.offset + 4 > view.byteLength) return null
      const srid = view.getUint32(cursor.offset, le)
      cursor.offset += 4
      if (cursor.topSrid === null) cursor.topSrid = srid
    }

    const dims = 2 + (hasZ ? 1 : 0) + (hasM ? 1 : 0)

    if (baseType === 1) {
      const pt = readPointCoords(dims, le)
      return pt ? { type: 'Point', coords: pt } : null
    }
    if (baseType === 2) {
      const pts = readLinearRing(dims, le)
      return pts && pts.length >= 2 ? { type: 'LineString', coords: pts } : null
    }
    if (baseType === 3) {
      if (cursor.offset + 4 > view.byteLength) return null
      const ringCount = view.getUint32(cursor.offset, le)
      cursor.offset += 4
      if (ringCount === 0 || ringCount > 50000) return null
      const rings: Coord2D[][] = []
      for (let r = 0; r < ringCount; r += 1) {
        const ring = readLinearRing(dims, le)
        if (!ring) return null
        rings.push(ring)
      }
      return { type: 'Polygon', coords: rings }
    }
    if (baseType === 4 || baseType === 5 || baseType === 6) {
      if (cursor.offset + 4 > view.byteLength) return null
      const numGeoms = view.getUint32(cursor.offset, le)
      cursor.offset += 4
      if (numGeoms === 0 || numGeoms > 100000) return null
      const subCoords: any[] = []
      for (let g = 0; g < numGeoms; g += 1) {
        const sub = readGeometry(depth + 1)
        if (!sub) return null
        subCoords.push(sub.coords)
      }
      const multiType: SpatialGeometryType =
        baseType === 4 ? 'MultiPoint' : baseType === 5 ? 'MultiLineString' : 'MultiPolygon'
      return { type: multiType, coords: subCoords }
    }
    return null
  }

  const parsed = readGeometry(0)
  if (!parsed) return null
  const format: SpatialEncodingFormat = cursor.hasEwkbFlag || cursor.topSrid !== null ? 'EWKB' : 'WKB'
  return finalizeSpatialFeature(format, parsed.type, parsed.coords, cursor.topSrid, options)
}

const CANON_GEOJSON_TYPES: Record<string, SpatialGeometryType> = {
  point: 'Point',
  linestring: 'LineString',
  polygon: 'Polygon',
  multipoint: 'MultiPoint',
  multilinestring: 'MultiLineString',
  multipolygon: 'MultiPolygon'
}

function extractCrsSrid(obj: any): number | null {
  const crsName = obj?.crs?.properties?.name
  if (typeof crsName === 'string') {
    const m = /(?:EPSG|SRID)[:]+(\d+)/i.exec(crsName)
    if (m) return Number(m[1])
  }
  if (typeof obj?.srid === 'number' && Number.isFinite(obj.srid)) {
    return obj.srid
  }
  return null
}

function normalizeGeoJsonCoords(type: SpatialGeometryType, rawCoords: any): any {
  if (type === 'Point') {
    return Array.isArray(rawCoords) && rawCoords.length >= 2
      ? [Number(rawCoords[0]), Number(rawCoords[1])]
      : null
  }
  if (type === 'LineString' || type === 'MultiPoint') {
    return Array.isArray(rawCoords)
      ? rawCoords.map((c: any) => (Array.isArray(c) ? [Number(c[0]), Number(c[1])] : null))
      : null
  }
  if (type === 'Polygon' || type === 'MultiLineString') {
    return Array.isArray(rawCoords)
      ? rawCoords.map((ring: any) =>
          Array.isArray(ring) ? ring.map((c: any) => (Array.isArray(c) ? [Number(c[0]), Number(c[1])] : null)) : null
        )
      : null
  }
  if (type === 'MultiPolygon') {
    return Array.isArray(rawCoords)
      ? rawCoords.map((poly: any) =>
          Array.isArray(poly)
            ? poly.map((ring: any) =>
                Array.isArray(ring)
                  ? ring.map((c: any) => (Array.isArray(c) ? [Number(c[0]), Number(c[1])] : null))
                  : null
              )
            : null
        )
      : null
  }
  return null
}

function tryParseGeoJsonObject(
  obj: any,
  inheritedSrid: number | null,
  options?: { rowIndex?: number; properties?: Record<string, unknown>; id?: string }
): ParsedSpatialFeature | null {
  if (!obj || typeof obj !== 'object') return null
  const rawType = String(obj.type || '').toLowerCase()
  const srid = extractCrsSrid(obj) ?? inheritedSrid

  if (rawType === 'feature') {
    const mergedProps = {
      ...(obj.properties && typeof obj.properties === 'object' ? obj.properties : {}),
      ...(options?.properties || {})
    }
    const id = options?.id || (obj.id !== undefined ? String(obj.id) : undefined)
    return tryParseGeoJsonObject(obj.geometry, srid, {
      rowIndex: options?.rowIndex,
      properties: mergedProps,
      id
    })
  }

  if (rawType === 'featurecollection' && Array.isArray(obj.features) && obj.features.length > 0) {
    if (obj.features.length === 1) {
      return tryParseGeoJsonObject(obj.features[0], srid, options)
    }
    // Combine homogeneous collections or return first valid geometry with collection count metadata
    const subFeatures = obj.features
      .map((f: any, idx: number) => tryParseGeoJsonObject(f, srid, { rowIndex: idx }))
      .filter((f: ParsedSpatialFeature | null): f is ParsedSpatialFeature => Boolean(f))
    if (subFeatures.length === 0) return null
    const firstType = subFeatures[0].geometryType
    if (subFeatures.every((f: ParsedSpatialFeature) => f.geometryType === 'Point')) {
      return finalizeSpatialFeature(
        'GeoJSON',
        'MultiPoint',
        subFeatures.map((f: ParsedSpatialFeature) => f.coordinates as Coord2D),
        srid,
        options
      )
    }
    if (subFeatures.every((f: ParsedSpatialFeature) => f.geometryType === 'LineString')) {
      return finalizeSpatialFeature(
        'GeoJSON',
        'MultiLineString',
        subFeatures.map((f: ParsedSpatialFeature) => f.coordinates as Coord2D[]),
        srid,
        options
      )
    }
    if (subFeatures.every((f: ParsedSpatialFeature) => f.geometryType === 'Polygon')) {
      return finalizeSpatialFeature(
        'GeoJSON',
        'MultiPolygon',
        subFeatures.map((f: ParsedSpatialFeature) => f.coordinates as Coord2D[][]),
        srid,
        options
      )
    }
    return {
      ...subFeatures[0],
      id: options?.id || subFeatures[0].id,
      geometryType: firstType,
      properties: { ...subFeatures[0].properties, ...(options?.properties || {}) }
    }
  }

  const canonType = CANON_GEOJSON_TYPES[rawType]
  if (!canonType) return null
  const coords = normalizeGeoJsonCoords(canonType, obj.coordinates)
  if (!coords) return null
  return finalizeSpatialFeature('GeoJSON', canonType, coords, srid, options)
}

/**
 * Parses WKT / EWKT, Hex WKB / EWKB (with SRID), or GeoJSON into a normalized spatial feature.
 */
export function parseSpatialFeature(
  raw: unknown,
  options?: { rowIndex?: number; properties?: Record<string, unknown>; id?: string }
): ParsedSpatialFeature | null {
  if (raw === null || raw === undefined) return null
  if (typeof raw === 'object') {
    return tryParseGeoJsonObject(raw, null, options)
  }
  if (typeof raw !== 'string') return null
  const trimmed = raw.trim()
  if (!trimmed || trimmed.length > 2 * 1024 * 1024) return null

  if (trimmed.startsWith('{')) {
    try {
      const parsed = JSON.parse(trimmed)
      return tryParseGeoJsonObject(parsed, null, options)
    } catch {
      return null
    }
  }

  const wkt = tryParseWkt(trimmed, options)
  if (wkt) return wkt

  return tryParseHexWkb(trimmed, options)
}

function formatCoordTick(val: number): string {
  const abs = Math.abs(val)
  if (abs === 0) return '0'
  if (abs >= 100) return val.toFixed(2)
  if (abs >= 1) return val.toFixed(4)
  return val.toFixed(5)
}

/**
 * Projects multiple parsed spatial features onto a unified aspect-preserving SVG coordinate space
 * with grid lines, world/screen converters, paths, and points.
 */
export function projectSpatialLayers(
  features: ParsedSpatialFeature[],
  options?: { width?: number; height?: number; padding?: number; gridDivisions?: number }
): ProjectedSpatialViewport {
  const width = Math.max(120, options?.width ?? 720)
  const height = Math.max(120, options?.height ?? 440)
  const padding = Math.max(12, Math.min(80, options?.padding ?? 36))
  const gridDivisions = Math.max(2, Math.min(10, options?.gridDivisions ?? 4))

  if (!features || features.length === 0) {
    const fallbackBox: SpatialBBox = { minX: -180, minY: -90, maxX: 180, maxY: 90 }
    return {
      width,
      height,
      padding,
      bbox: fallbackBox,
      srid: null,
      scale: 1,
      featureCount: 0,
      totalVertices: 0,
      gridLines: [],
      items: [],
      worldToSvg: (lon, lat) => ({ x: lon, y: -lat }),
      svgToWorld: (x, y) => ({ lon: x, lat: -y })
    }
  }

  const globalBox = createEmptyBBox()
  let detectedSrid: number | null = null
  let totalVertices = 0

  for (const f of features) {
    extendBBox(globalBox, f.bbox.minX, f.bbox.minY)
    extendBBox(globalBox, f.bbox.maxX, f.bbox.maxY)
    totalVertices += f.vertexCount
    if (detectedSrid === null && f.srid !== null) {
      detectedSrid = f.srid
    }
  }

  // Ensure non-zero span for single point or collinear geometries
  if (Math.abs(globalBox.maxX - globalBox.minX) < 1e-9) {
    globalBox.minX -= 0.01
    globalBox.maxX += 0.01
  }
  if (Math.abs(globalBox.maxY - globalBox.minY) < 1e-9) {
    globalBox.minY -= 0.01
    globalBox.maxY += 0.01
  }

  const innerW = Math.max(16, width - padding * 2)
  const innerH = Math.max(16, height - padding * 2)
  const spanX = globalBox.maxX - globalBox.minX
  const spanY = globalBox.maxY - globalBox.minY
  const scale = Math.min(innerW / spanX, innerH / spanY)

  const drawnW = spanX * scale
  const drawnH = spanY * scale
  const offsetX = padding + (innerW - drawnW) / 2
  const offsetY = padding + (innerH - drawnH) / 2

  const worldToSvg = (lon: number, lat: number) => ({
    x: Number((offsetX + (lon - globalBox.minX) * scale).toFixed(2)),
    y: Number((offsetY + (globalBox.maxY - lat) * scale).toFixed(2))
  })

  const svgToWorld = (x: number, y: number) => ({
    lon: Number((globalBox.minX + (x - offsetX) / scale).toFixed(6)),
    lat: Number((globalBox.maxY - (y - offsetY) / scale).toFixed(6))
  })

  const gridLines: SpatialGridLine[] = []
  for (let i = 0; i <= gridDivisions; i += 1) {
    const ratio = i / gridDivisions
    const wx = globalBox.minX + spanX * ratio
    const wy = globalBox.minY + spanY * ratio
    const sx = worldToSvg(wx, globalBox.minY).x
    const sy = worldToSvg(globalBox.minX, wy).y
    gridLines.push({ axis: 'x', worldValue: wx, svgPos: sx, label: formatCoordTick(wx) })
    gridLines.push({ axis: 'y', worldValue: wy, svgPos: sy, label: formatCoordTick(wy) })
  }

  const ringToPathD = (ring: Coord2D[], closeRing: boolean): string => {
    if (ring.length === 0) return ''
    const parts = ring.map((pt, idx) => {
      const p = worldToSvg(pt[0], pt[1])
      return `${idx === 0 ? 'M' : 'L'} ${p.x} ${p.y}`
    })
    if (closeRing) parts.push('Z')
    return parts.join(' ')
  }

  const items: ProjectedSpatialItem[] = features.map((f, idx) => {
    const color = LAYER_PALETTE[idx % LAYER_PALETTE.length]
    const svgPaths: string[] = []
    const svgPoints: Array<{ cx: number; cy: number; lon: number; lat: number }> = []

    if (f.geometryType === 'Point') {
      const c = f.coordinates as Coord2D
      const p = worldToSvg(c[0], c[1])
      svgPoints.push({ cx: p.x, cy: p.y, lon: c[0], lat: c[1] })
    } else if (f.geometryType === 'MultiPoint') {
      for (const c of f.coordinates as Coord2D[]) {
        const p = worldToSvg(c[0], c[1])
        svgPoints.push({ cx: p.x, cy: p.y, lon: c[0], lat: c[1] })
      }
    } else if (f.geometryType === 'LineString') {
      const d = ringToPathD(f.coordinates as Coord2D[], false)
      if (d) svgPaths.push(d)
    } else if (f.geometryType === 'MultiLineString') {
      for (const line of f.coordinates as Coord2D[][]) {
        const d = ringToPathD(line, false)
        if (d) svgPaths.push(d)
      }
    } else if (f.geometryType === 'Polygon') {
      const d = (f.coordinates as Coord2D[][])
        .map((ring) => ringToPathD(ring, true))
        .filter(Boolean)
        .join(' ')
      if (d) svgPaths.push(d)
    } else if (f.geometryType === 'MultiPolygon') {
      for (const poly of f.coordinates as Coord2D[][][]) {
        const d = poly
          .map((ring) => ringToPathD(ring, true))
          .filter(Boolean)
          .join(' ')
        if (d) svgPaths.push(d)
      }
    }

    const centerWorldX = (f.bbox.minX + f.bbox.maxX) / 2
    const centerWorldY = (f.bbox.minY + f.bbox.maxY) / 2
    const labelPoint = worldToSvg(centerWorldX, centerWorldY)

    return {
      id: f.id,
      feature: f,
      geometryType: f.geometryType,
      color,
      svgPaths,
      svgPoints,
      labelPoint
    }
  })

  return {
    width,
    height,
    padding,
    bbox: globalBox,
    srid: detectedSrid,
    scale,
    featureCount: features.length,
    totalVertices,
    gridLines,
    items,
    worldToSvg,
    svgToWorld
  }
}

export interface SpatialFilterSqlParams {
  column: string
  tableName?: string
  operator: 'ST_Intersects' | 'ST_Within' | 'ST_DWithin'
  bbox?: SpatialBBox
  center?: Coord2D
  distanceMeters?: number
  srid?: number | null
  dialect?: 'postgres' | 'mysql' | 'generic'
  limit?: number
}

function sanitizeSqlIdent(ident: string, dialect: 'postgres' | 'mysql' | 'sqlite' | 'mssql' | 'generic'): string {
  const clean = stripIdentQuotes(ident).replace(/[^A-Za-z0-9_$.]/g, '')
  if (!clean) return 'geom'
  if (clean.includes('.')) {
    return clean
      .split('.')
      .filter(Boolean)
      .map((seg) => sanitizeSqlIdent(seg, dialect))
      .join('.')
  }
  if (dialect === 'mysql') return `\`${clean}\``
  if (dialect === 'mssql') return `[${clean}]`
  if (dialect === 'postgres' || dialect === 'sqlite') return `"${clean}"`
  return clean
}

function roundCoord(n: number): number {
  return Number((Number.isFinite(n) ? n : 0).toFixed(6))
}

/**
 * Builds dialect-aware spatial filter SQL (`ST_Intersects`, `ST_Within`, `ST_DWithin`).
 */
export function buildSpatialFilterSql(params: SpatialFilterSqlParams): string {
  const dialect = params.dialect ?? 'postgres'
  const srid = params.srid && Number.isFinite(params.srid) && params.srid > 0 ? Math.trunc(params.srid) : 4326
  const colIdent = sanitizeSqlIdent(params.column || 'geom', dialect)
  const op = params.operator || 'ST_Intersects'

  let predicate = ''
  if (op === 'ST_DWithin') {
    const cx = roundCoord(
      params.center
        ? params.center[0]
        : params.bbox
          ? (params.bbox.minX + params.bbox.maxX) / 2
          : 0
    )
    const cy = roundCoord(
      params.center
        ? params.center[1]
        : params.bbox
          ? (params.bbox.minY + params.bbox.maxY) / 2
          : 0
    )
    const dist = Math.max(1, Math.round(Number(params.distanceMeters ?? 1000) || 1000))
    if (dialect === 'mysql') {
      predicate = `ST_Distance_Sphere(${colIdent}, ST_GeomFromText('POINT(${cx} ${cy})', ${srid})) <= ${dist}`
    } else if (dialect === 'postgres' && srid === 4326) {
      predicate = `ST_DWithin(${colIdent}::geography, ST_SetSRID(ST_MakePoint(${cx}, ${cy}), ${srid})::geography, ${dist})`
    } else {
      predicate = `ST_DWithin(${colIdent}, ST_GeomFromText('POINT(${cx} ${cy})', ${srid}), ${dist})`
    }
  } else {
    const box = params.bbox ?? { minX: -180, minY: -90, maxX: 180, maxY: 90 }
    const minX = roundCoord(Math.min(box.minX, box.maxX))
    const minY = roundCoord(Math.min(box.minY, box.maxY))
    const maxX = roundCoord(Math.max(box.minX, box.maxX))
    const maxY = roundCoord(Math.max(box.minY, box.maxY))
    const fn = op === 'ST_Within' ? 'ST_Within' : 'ST_Intersects'

    if (dialect === 'postgres') {
      predicate = `${fn}(${colIdent}, ST_MakeEnvelope(${minX}, ${minY}, ${maxX}, ${maxY}, ${srid}))`
    } else {
      const polyWkt = `POLYGON((${minX} ${minY}, ${maxX} ${minY}, ${maxX} ${maxY}, ${minX} ${maxY}, ${minX} ${minY}))`
      predicate = `${fn}(${colIdent}, ST_GeomFromText('${polyWkt}', ${srid}))`
    }
  }

  if (params.tableName && params.tableName.trim()) {
    const tblIdent = sanitizeSqlIdent(params.tableName, dialect)
    const lim = Math.max(1, Math.min(10000, Math.trunc(params.limit ?? 100)))
    return `SELECT * FROM ${tblIdent} WHERE ${predicate} LIMIT ${lim};`
  }
  return predicate
}

/**
 * Exports parsed spatial features into a standard RFC 7946 GeoJSON FeatureCollection string.
 */
export function exportFeaturesToGeoJson(features: ParsedSpatialFeature[], pretty = true): string {
  const collection = {
    type: 'FeatureCollection',
    features: (features || []).map((f) => {
      const props: Record<string, unknown> = { ...f.properties }
      if (f.srid !== null && props._srid === undefined) {
        props._srid = f.srid
      }
      return {
        type: 'Feature',
        id: f.id,
        geometry: {
          type: f.geometryType,
          coordinates: f.coordinates
        },
        properties: props
      }
    })
  }
  return JSON.stringify(collection, null, pretty ? 2 : undefined)
}

// ============================================================================
// 3. Sticky Grid Totals & Safe AST Virtual Formula Evaluator (ZERO dynamic eval)
// ============================================================================

export interface GridColumnStats {
  column: string
  count: number
  nonNull: number
  nullCount: number
  numericCount: number
  sum: number | null
  avg: number | null
  min: number | null
  max: number | null
  p95: number | null
}

const STRICT_NUMERIC_STR_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/

function toFiniteMetricNumber(val: unknown): number | null {
  if (val === null || val === undefined || typeof val === 'boolean') return null
  if (typeof val === 'number') return Number.isFinite(val) ? val : null
  if (typeof val === 'string') {
    const s = val.trim()
    if (!s || s.toUpperCase() === 'NULL') return null
    if (!STRICT_NUMERIC_STR_RE.test(s)) return null
    const n = Number(s)
    return Number.isFinite(n) ? n : null
  }
  return null
}

function cleanFloat(n: number): number {
  return Number(n.toFixed(6))
}

/**
 * Computes live column aggregations (`count`, `nonNull`, `sum`, `avg`, `min`, `max`, `p95`).
 */
export function computeGridColumnStats(
  rows: ReadonlyArray<Record<string, unknown>>,
  column: string
): GridColumnStats {
  const safeRows = Array.isArray(rows) ? rows : []
  const count = safeRows.length
  let nonNull = 0
  const nums: number[] = []

  for (let i = 0; i < count; i += 1) {
    const val = safeRows[i]?.[column]
    if (val !== null && val !== undefined && val !== 'NULL') {
      nonNull += 1
      const num = toFiniteMetricNumber(val)
      if (num !== null) nums.push(num)
    }
  }

  if (nums.length === 0) {
    return {
      column,
      count,
      nonNull,
      nullCount: count - nonNull,
      numericCount: 0,
      sum: null,
      avg: null,
      min: null,
      max: null,
      p95: null
    }
  }

  nums.sort((a, b) => a - b)
  let rawSum = 0
  for (let i = 0; i < nums.length; i += 1) rawSum += nums[i]

  const pIdx = 0.95 * (nums.length - 1)
  const lo = Math.floor(pIdx)
  const hi = Math.ceil(pIdx)
  const rawP95 = nums[lo] + (nums[hi] - nums[lo]) * (pIdx - lo)

  return {
    column,
    count,
    nonNull,
    nullCount: count - nonNull,
    numericCount: nums.length,
    sum: cleanFloat(rawSum),
    avg: cleanFloat(rawSum / nums.length),
    min: cleanFloat(nums[0]),
    max: cleanFloat(nums[nums.length - 1]),
    p95: cleanFloat(rawP95)
  }
}

// ---- Safe Recursive-Descent Formula Tokenizer & AST Evaluator ----

type FormulaValue = string | number | boolean | null

type FormulaTok =
  | { kind: 'num'; value: number }
  | { kind: 'str'; value: string }
  | { kind: 'col'; name: string }
  | { kind: 'ident'; name: string }
  | { kind: 'op'; op: string }
  | { kind: 'lparen' }
  | { kind: 'rparen' }
  | { kind: 'comma' }

type FormulaAst =
  | { type: 'lit'; value: FormulaValue }
  | { type: 'col'; name: string }
  | { type: 'unary'; op: '+' | '-' | 'NOT'; arg: FormulaAst }
  | { type: 'binary'; op: string; left: FormulaAst; right: FormulaAst }
  | { type: 'call'; fn: string; args: FormulaAst[] }

function tokenizeFormula(expr: string): FormulaTok[] {
  const tokens: FormulaTok[] = []
  const n = expr.length
  let i = 0

  while (i < n) {
    const ch = expr[i]
    if (/\s/.test(ch)) {
      i += 1
      continue
    }

    // String literal '...' or "..."
    if (ch === "'" || ch === '"') {
      const q = ch
      i += 1
      let buf = ''
      while (i < n) {
        if (expr[i] === '\\' && i + 1 < n) {
          buf += expr[i + 1]
          i += 2
          continue
        }
        if (expr[i] === q) {
          if (expr[i + 1] === q) {
            buf += q
            i += 2
            continue
          }
          i += 1
          break
        }
        buf += expr[i]
        i += 1
      }
      tokens.push({ kind: 'str', value: buf })
      continue
    }

    // Explicit column reference: [col], {col}, or `col`
    if (ch === '[' || ch === '{' || ch === '`') {
      const closeCh = ch === '[' ? ']' : ch === '{' ? '}' : '`'
      const end = expr.indexOf(closeCh, i + 1)
      if (end === -1) throw new Error(`未闭合的字段引用 ${ch}`)
      const colName = expr.slice(i + 1, end).trim()
      if (!colName) throw new Error('空的字段引用')
      tokens.push({ kind: 'col', name: colName })
      i = end + 1
      continue
    }

    // Number literal
    if ((ch >= '0' && ch <= '9') || (ch === '.' && i + 1 < n && expr[i + 1] >= '0' && expr[i + 1] <= '9')) {
      const start = i
      i += 1
      while (i < n && ((expr[i] >= '0' && expr[i] <= '9') || expr[i] === '.')) i += 1
      const num = Number(expr.slice(start, i))
      if (!Number.isFinite(num)) throw new Error(`非法数值: ${expr.slice(start, i)}`)
      tokens.push({ kind: 'num', value: num })
      continue
    }

    if (ch === '(') {
      tokens.push({ kind: 'lparen' })
      i += 1
      continue
    }
    if (ch === ')') {
      tokens.push({ kind: 'rparen' })
      i += 1
      continue
    }
    if (ch === ',') {
      tokens.push({ kind: 'comma' })
      i += 1
      continue
    }

    // Two-char operators
    const two = expr.slice(i, i + 2)
    if (two === '||' || two === '==' || two === '!=' || two === '<>' || two === '<=' || two === '>=') {
      tokens.push({ kind: 'op', op: two })
      i += 2
      continue
    }

    // Single-char operators
    if ('+-*/%=<>!'.includes(ch)) {
      tokens.push({ kind: 'op', op: ch })
      i += 1
      continue
    }

    // Identifier (column name, keyword, or function name)
    if (/[A-Za-z_$\u0080-\uffff]/.test(ch)) {
      const start = i
      i += 1
      while (i < n && /[A-Za-z0-9_$\u0080-\uffff]/.test(expr[i])) i += 1
      const word = expr.slice(start, i)
      const upper = word.toUpperCase()
      if (upper === 'AND' || upper === 'OR' || upper === 'NOT') {
        tokens.push({ kind: 'op', op: upper })
      } else {
        tokens.push({ kind: 'ident', name: word })
      }
      continue
    }

    throw new Error(`不支持的公式符号: ${ch}`)
  }

  return tokens
}

function parseFormulaAst(tokens: FormulaTok[]): FormulaAst {
  let pos = 0
  const peek = (): FormulaTok | undefined => tokens[pos]
  const consume = (): FormulaTok => tokens[pos++]

  const parseOr = (): FormulaAst => {
    let left = parseAnd()
    while (peek()?.kind === 'op' && (peek() as any).op === 'OR') {
      consume()
      left = { type: 'binary', op: 'OR', left, right: parseAnd() }
    }
    return left
  }

  const parseAnd = (): FormulaAst => {
    let left = parseComparison()
    while (peek()?.kind === 'op' && (peek() as any).op === 'AND') {
      consume()
      left = { type: 'binary', op: 'AND', left, right: parseComparison() }
    }
    return left
  }

  const parseComparison = (): FormulaAst => {
    let left = parseConcat()
    const CMP_OPS = new Set(['=', '==', '!=', '<>', '<', '<=', '>', '>='])
    while (peek()?.kind === 'op' && CMP_OPS.has((peek() as any).op)) {
      const op = (consume() as any).op as string
      left = { type: 'binary', op, left, right: parseConcat() }
    }
    return left
  }

  const parseConcat = (): FormulaAst => {
    let left = parseAddSub()
    while (peek()?.kind === 'op' && (peek() as any).op === '||') {
      consume()
      left = { type: 'binary', op: '||', left, right: parseAddSub() }
    }
    return left
  }

  const parseAddSub = (): FormulaAst => {
    let left = parseMulDiv()
    while (peek()?.kind === 'op' && ((peek() as any).op === '+' || (peek() as any).op === '-')) {
      const op = (consume() as any).op as string
      left = { type: 'binary', op, left, right: parseMulDiv() }
    }
    return left
  }

  const parseMulDiv = (): FormulaAst => {
    let left = parseUnary()
    while (
      peek()?.kind === 'op' &&
      ((peek() as any).op === '*' || (peek() as any).op === '/' || (peek() as any).op === '%')
    ) {
      const op = (consume() as any).op as string
      left = { type: 'binary', op, left, right: parseUnary() }
    }
    return left
  }

  const parseUnary = (): FormulaAst => {
    const t = peek()
    if (t?.kind === 'op' && (t.op === '+' || t.op === '-' || t.op === 'NOT' || t.op === '!')) {
      consume()
      const normOp: '+' | '-' | 'NOT' = t.op === '!' ? 'NOT' : (t.op as '+' | '-' | 'NOT')
      return { type: 'unary', op: normOp, arg: parseUnary() }
    }
    return parsePrimary()
  }

  const parsePrimary = (): FormulaAst => {
    const t = peek()
    if (!t) throw new Error('公式意外结束')

    if (t.kind === 'num') {
      consume()
      return { type: 'lit', value: t.value }
    }
    if (t.kind === 'str') {
      consume()
      return { type: 'lit', value: t.value }
    }
    if (t.kind === 'col') {
      consume()
      return { type: 'col', name: t.name }
    }
    if (t.kind === 'lparen') {
      consume()
      const inner = parseOr()
      if (peek()?.kind !== 'rparen') throw new Error('缺少闭合右括号 )')
      consume()
      return inner
    }
    if (t.kind === 'ident') {
      consume()
      if (peek()?.kind === 'lparen') {
        consume() // '('
        const args: FormulaAst[] = []
        if (peek()?.kind !== 'rparen') {
          args.push(parseOr())
          while (peek()?.kind === 'comma') {
            consume()
            args.push(parseOr())
          }
        }
        if (peek()?.kind !== 'rparen') throw new Error(`函数 ${t.name} 缺少右括号 )`)
        consume()
        return { type: 'call', fn: t.name.toUpperCase(), args }
      }
      const upper = t.name.toUpperCase()
      if (upper === 'NULL') return { type: 'lit', value: null }
      if (upper === 'TRUE') return { type: 'lit', value: true }
      if (upper === 'FALSE') return { type: 'lit', value: false }
      return { type: 'col', name: t.name }
    }

    throw new Error('公式语法错误')
  }

  const root = parseOr()
  if (pos < tokens.length) {
    throw new Error('公式包含多余尾部符号')
  }
  return root
}

function resolveRowField(row: Record<string, unknown>, colName: string): FormulaValue {
  if (!row || typeof row !== 'object') return null
  let raw: unknown
  if (Object.prototype.hasOwnProperty.call(row, colName)) {
    raw = row[colName]
  } else {
    const lower = colName.toLowerCase()
    const key = Object.keys(row).find((k) => k.toLowerCase() === lower)
    raw = key ? row[key] : null
  }
  if (raw === null || raw === undefined || raw === 'NULL') return null
  if (typeof raw === 'number' || typeof raw === 'boolean') return raw
  if (typeof raw === 'string') return raw
  return JSON.stringify(raw)
}

function asFormulaNumber(v: FormulaValue): number | null {
  if (v === null) return null
  if (typeof v === 'number') return Number.isFinite(v) ? v : null
  if (typeof v === 'boolean') return v ? 1 : 0
  const s = v.trim()
  if (!s || !STRICT_NUMERIC_STR_RE.test(s)) return null
  const n = Number(s)
  return Number.isFinite(n) ? n : null
}

function asFormulaString(v: FormulaValue): string {
  if (v === null) return ''
  return String(v)
}

function asFormulaBool(v: FormulaValue): boolean {
  if (v === null) return false
  if (typeof v === 'boolean') return v
  if (typeof v === 'number') return v !== 0
  const s = v.trim().toLowerCase()
  return s !== '' && s !== 'false' && s !== '0'
}

function evalFormulaAst(node: FormulaAst, row: Record<string, unknown>): FormulaValue {
  if (node.type === 'lit') return node.value
  if (node.type === 'col') return resolveRowField(row, node.name)

  if (node.type === 'unary') {
    const val = evalFormulaAst(node.arg, row)
    if (node.op === 'NOT') return !asFormulaBool(val)
    const num = asFormulaNumber(val)
    if (num === null) return null
    return node.op === '-' ? cleanFloat(-num) : cleanFloat(num)
  }

  if (node.type === 'binary') {
    if (node.op === 'AND') {
      return asFormulaBool(evalFormulaAst(node.left, row)) && asFormulaBool(evalFormulaAst(node.right, row))
    }
    if (node.op === 'OR') {
      return asFormulaBool(evalFormulaAst(node.left, row)) || asFormulaBool(evalFormulaAst(node.right, row))
    }

    const lv = evalFormulaAst(node.left, row)
    const rv = evalFormulaAst(node.right, row)

    if (node.op === '||') {
      return `${asFormulaString(lv)}${asFormulaString(rv)}`
    }

    if (node.op === '+') {
      const ln = asFormulaNumber(lv)
      const rn = asFormulaNumber(rv)
      if (ln !== null && rn !== null) return cleanFloat(ln + rn)
      if (lv === null && rv === null) return null
      if (typeof lv === 'string' || typeof rv === 'string') {
        return `${asFormulaString(lv)}${asFormulaString(rv)}`
      }
      return null
    }

    if (node.op === '-' || node.op === '*' || node.op === '/' || node.op === '%') {
      const ln = asFormulaNumber(lv)
      const rn = asFormulaNumber(rv)
      if (ln === null || rn === null) return null
      if (node.op === '-') return cleanFloat(ln - rn)
      if (node.op === '*') return cleanFloat(ln * rn)
      if (rn === 0) return null
      return node.op === '/' ? cleanFloat(ln / rn) : cleanFloat(ln % rn)
    }

    // Comparisons
    if (lv === null || rv === null) {
      if (node.op === '=' || node.op === '==') return lv === rv
      if (node.op === '!=' || node.op === '<>') return lv !== rv
      return false
    }
    const ln = asFormulaNumber(lv)
    const rn = asFormulaNumber(rv)
    const cmpLeft: number | string = ln !== null && rn !== null ? ln : String(lv)
    const cmpRight: number | string = ln !== null && rn !== null ? rn : String(rv)
    switch (node.op) {
      case '=':
      case '==':
        return cmpLeft === cmpRight
      case '!=':
      case '<>':
        return cmpLeft !== cmpRight
      case '<':
        return cmpLeft < cmpRight
      case '<=':
        return cmpLeft <= cmpRight
      case '>':
        return cmpLeft > cmpRight
      case '>=':
        return cmpLeft >= cmpRight
      default:
        return null
    }
  }

  // Built-in pure functions
  const evaluatedArgs = node.args.map((a) => evalFormulaAst(a, row))
  switch (node.fn) {
    case 'CONCAT':
      return evaluatedArgs.map(asFormulaString).join('')
    case 'COALESCE':
    case 'IFNULL': {
      for (const item of evaluatedArgs) {
        if (item !== null && item !== '') return item
      }
      return null
    }
    case 'IF':
      return asFormulaBool(evaluatedArgs[0] ?? null)
        ? (evaluatedArgs[1] ?? null)
        : (evaluatedArgs[2] ?? null)
    case 'ROUND': {
      const n = asFormulaNumber(evaluatedArgs[0] ?? null)
      if (n === null) return null
      const digits = Math.max(0, Math.min(8, Math.trunc(asFormulaNumber(evaluatedArgs[1] ?? 0) ?? 0)))
      const factor = 10 ** digits
      return Math.round(n * factor) / factor
    }
    case 'FLOOR': {
      const n = asFormulaNumber(evaluatedArgs[0] ?? null)
      return n === null ? null : Math.floor(n)
    }
    case 'CEIL':
    case 'CEILING': {
      const n = asFormulaNumber(evaluatedArgs[0] ?? null)
      return n === null ? null : Math.ceil(n)
    }
    case 'ABS': {
      const n = asFormulaNumber(evaluatedArgs[0] ?? null)
      return n === null ? null : cleanFloat(Math.abs(n))
    }
    case 'UPPER':
      return evaluatedArgs[0] === null || evaluatedArgs[0] === undefined
        ? null
        : String(evaluatedArgs[0]).toUpperCase()
    case 'LOWER':
      return evaluatedArgs[0] === null || evaluatedArgs[0] === undefined
        ? null
        : String(evaluatedArgs[0]).toLowerCase()
    case 'TRIM':
      return evaluatedArgs[0] === null || evaluatedArgs[0] === undefined
        ? null
        : String(evaluatedArgs[0]).trim()
    case 'LEN':
    case 'LENGTH':
      return evaluatedArgs[0] === null || evaluatedArgs[0] === undefined
        ? 0
        : String(evaluatedArgs[0]).length
    case 'SUBSTR':
    case 'SUBSTRING': {
      if (evaluatedArgs[0] === null || evaluatedArgs[0] === undefined) return null
      const s = String(evaluatedArgs[0])
      const start1 = Math.max(1, Math.trunc(asFormulaNumber(evaluatedArgs[1] ?? 1) ?? 1))
      const len = evaluatedArgs.length >= 3 ? Math.max(0, Math.trunc(asFormulaNumber(evaluatedArgs[2]) ?? s.length)) : s.length
      return s.slice(start1 - 1, start1 - 1 + len)
    }
    default:
      throw new Error(`不支持的公式函数: ${node.fn}`)
  }
}

export function compileVirtualFormula(expression: string): (row: Record<string, unknown>) => FormulaValue {
  const trimmed = (expression || '').trim()
  if (!trimmed) return () => null
  const ast = parseFormulaAst(tokenizeFormula(trimmed))
  return (row: Record<string, unknown>) => evalFormulaAst(ast, row)
}

/**
 * Safely evaluates a virtual formula expression on a single grid row using a pure AST parser.
 */
export function evaluateVirtualFormulaColumn(
  expression: string,
  row: Record<string, unknown>
): FormulaValue {
  const fn = compileVirtualFormula(expression)
  return fn(row)
}

// ============================================================================
// 4. Clipboard TSV / Excel Paste-to-Insert / Upsert SQL Builder
// ============================================================================

export interface ParsedClipboardTable {
  delimiter: '\t' | ','
  columns: string[]
  rows: Array<Record<string, unknown>>
  rawMatrix: Array<Array<string | null>>
}

function parseDelimitedGrid(text: string, delimiter: '\t' | ','): string[][] {
  const rows: string[][] = []
  let curRow: string[] = []
  let curCell = ''
  let inQuotes = false
  const n = text.length
  let i = 0

  while (i < n) {
    const ch = text[i]
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          curCell += '"'
          i += 2
          continue
        }
        inQuotes = false
        i += 1
        continue
      }
      curCell += ch
      i += 1
      continue
    }

    if (ch === '"' && curCell === '') {
      inQuotes = true
      i += 1
      continue
    }
    if (ch === delimiter) {
      curRow.push(curCell)
      curCell = ''
      i += 1
      continue
    }
    if (ch === '\r') {
      if (text[i + 1] === '\n') i += 1
      curRow.push(curCell)
      rows.push(curRow)
      curRow = []
      curCell = ''
      i += 1
      continue
    }
    if (ch === '\n') {
      curRow.push(curCell)
      rows.push(curRow)
      curRow = []
      curCell = ''
      i += 1
      continue
    }
    curCell += ch
    i += 1
  }

  if (curCell.length > 0 || curRow.length > 0) {
    curRow.push(curCell)
    rows.push(curRow)
  }

  // Drop trailing blank line produced by spreadsheet clipboard copy
  while (rows.length > 0 && rows[rows.length - 1].length === 1 && rows[rows.length - 1][0] === '') {
    rows.pop()
  }
  return rows
}

/**
 * Parses clipboard TSV/CSV tabular data pasted from Excel, Numbers, or Sheets.
 */
export function parseClipboardTabularData(
  rawText: string,
  options?: {
    hasHeader?: boolean
    targetColumns?: string[]
    emptyAsNull?: boolean
    nullTokens?: string[]
  }
): ParsedClipboardTable {
  const input = String(rawText ?? '')
  if (!input.trim()) {
    return { delimiter: '\t', columns: [], rows: [], rawMatrix: [] }
  }

  const firstLineEnd = input.indexOf('\n')
  const firstLine = firstLineEnd === -1 ? input : input.slice(0, firstLineEnd)
  const tabCount = (firstLine.match(/\t/g) || []).length
  const commaCount = (firstLine.match(/,/g) || []).length
  const delimiter: '\t' | ',' = tabCount > 0 || commaCount === 0 ? '\t' : ','

  const grid = parseDelimitedGrid(input, delimiter)
  if (grid.length === 0) {
    return { delimiter, columns: [], rows: [], rawMatrix: [] }
  }

  const nullSet = new Set(
    (options?.nullTokens ?? ['NULL', 'null', '\\N', '<NULL>']).map((t) => t)
  )
  const emptyAsNull = Boolean(options?.emptyAsNull)

  const hasHeader = options?.hasHeader !== undefined ? options.hasHeader : !options?.targetColumns?.length
  const maxCols = grid.reduce((m, r) => Math.max(m, r.length), 0)

  let columns: string[] = []
  let dataStartIdx = 0

  if (hasHeader) {
    columns = Array.from({ length: maxCols }, (_, idx) => {
      const rawName = (grid[0][idx] || '').trim()
      return rawName || options?.targetColumns?.[idx] || `col_${idx + 1}`
    })
    dataStartIdx = 1
  } else {
    columns = Array.from({ length: maxCols }, (_, idx) => options?.targetColumns?.[idx] || `col_${idx + 1}`)
    dataStartIdx = 0
  }

  const rawMatrix: Array<Array<string | null>> = []
  const rows: Array<Record<string, unknown>> = []

  for (let r = dataStartIdx; r < grid.length; r += 1) {
    const srcRow = grid[r]
    if (srcRow.every((c) => c === '')) continue
    const normCells: Array<string | null> = []
    const obj: Record<string, unknown> = {}
    for (let c = 0; c < columns.length; c += 1) {
      const cell = srcRow[c] ?? ''
      const trimmed = cell.trim()
      const isNull = nullSet.has(trimmed) || (emptyAsNull && cell === '')
      const val = isNull ? null : cell
      normCells.push(val)
      obj[columns[c]] = val
    }
    rawMatrix.push(normCells)
    rows.push(obj)
  }

  return { delimiter, columns, rows, rawMatrix }
}

export type UpsertSqlDialect = 'mysql' | 'postgres' | 'postgresql' | 'sqlite' | 'mssql' | 'sqlserver' | 'oracle'

export interface BatchUpsertSqlParams {
  tableName: string
  columns: string[]
  rows: ReadonlyArray<Record<string, unknown> | ReadonlyArray<unknown>>
  dialect?: UpsertSqlDialect
  mode?: 'INSERT' | 'UPSERT'
  conflictColumns?: string[]
  updateColumns?: string[]
  batchSize?: number
}

function normalizeUpsertDialect(d?: UpsertSqlDialect): 'mysql' | 'postgres' | 'sqlite' | 'mssql' {
  const low = (d || 'mysql').toLowerCase()
  if (low === 'postgres' || low === 'postgresql') return 'postgres'
  if (low === 'sqlite') return 'sqlite'
  if (low === 'mssql' || low === 'sqlserver' || low === 'oracle') return 'mssql'
  return 'mysql'
}

function formatSqlBatchValue(val: unknown, dialect: 'mysql' | 'postgres' | 'sqlite' | 'mssql'): string {
  if (val === null || val === undefined) return 'NULL'
  if (typeof val === 'boolean') {
    if (dialect === 'mssql' || dialect === 'sqlite') return val ? '1' : '0'
    return val ? 'TRUE' : 'FALSE'
  }
  if (typeof val === 'number') {
    return Number.isFinite(val) ? String(val) : 'NULL'
  }
  if (typeof val === 'string') {
    const trimmed = val.trim()
    if (trimmed.toUpperCase() === 'NULL') return 'NULL'
    // Preserve leading-zero strings (phones/codes) and >15 digit snowflake IDs as strings
    if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(trimmed) && trimmed.replace(/[-.]/g, '').length <= 15) {
      return trimmed
    }
    return `'${val.replace(/'/g, "''")}'`
  }
  return `'${JSON.stringify(val).replace(/'/g, "''")}'`
}

/**
 * Generates multi-row INSERT or dialect-native UPSERT SQL:
 * - MySQL: `ON DUPLICATE KEY UPDATE`
 * - PostgreSQL / SQLite: `ON CONFLICT (...) DO UPDATE SET`
 * - SQL Server: `MERGE INTO ... USING (VALUES ...) WHEN MATCHED / NOT MATCHED`
 */
export function buildBatchUpsertSql(params: BatchUpsertSqlParams): string {
  const columns = (params.columns || []).map((c) => stripIdentQuotes(c).trim()).filter(Boolean)
  if (!params.tableName || columns.length === 0 || !params.rows || params.rows.length === 0) {
    return ''
  }

  const dialect = normalizeUpsertDialect(params.dialect)
  const mode = params.mode ?? 'UPSERT'
  const tblIdent = sanitizeSqlIdent(params.tableName, dialect)
  const quotedCols = columns.map((c) => sanitizeSqlIdent(c, dialect))
  const batchSize = Math.max(1, Math.min(2000, Math.trunc(params.batchSize ?? 500)))

  const conflictCols =
    params.conflictColumns && params.conflictColumns.length > 0
      ? params.conflictColumns.map((c) => stripIdentQuotes(c).trim()).filter((c) => columns.includes(c))
      : [columns[0]]
  const effectiveKeys = conflictCols.length > 0 ? conflictCols : [columns[0]]
  const keySet = new Set(effectiveKeys.map((k) => k.toLowerCase()))

  const updateCols =
    params.updateColumns && params.updateColumns.length > 0
      ? params.updateColumns.map((c) => stripIdentQuotes(c).trim()).filter((c) => columns.includes(c))
      : columns.filter((c) => !keySet.has(c.toLowerCase()))

  const rowTuples = params.rows.map((row) => {
    const vals = Array.isArray(row)
      ? columns.map((_, idx) => formatSqlBatchValue(row[idx], dialect))
      : columns.map((col) => formatSqlBatchValue((row as Record<string, unknown>)[col], dialect))
    return `(${vals.join(', ')})`
  })

  const statements: string[] = []
  for (let offset = 0; offset < rowTuples.length; offset += batchSize) {
    const chunk = rowTuples.slice(offset, offset + batchSize)

    if (mode === 'INSERT') {
      statements.push(`INSERT INTO ${tblIdent} (${quotedCols.join(', ')})\nVALUES\n  ${chunk.join(',\n  ')};`)
      continue
    }

    if (dialect === 'mysql') {
      const updates = (updateCols.length > 0 ? updateCols : effectiveKeys).map((c) => {
        const q = sanitizeSqlIdent(c, 'mysql')
        return `${q} = VALUES(${q})`
      })
      statements.push(
        `INSERT INTO ${tblIdent} (${quotedCols.join(', ')})\nVALUES\n  ${chunk.join(',\n  ')}\nON DUPLICATE KEY UPDATE\n  ${updates.join(',\n  ')};`
      )
    } else if (dialect === 'postgres' || dialect === 'sqlite') {
      const quotedKeys = effectiveKeys.map((c) => sanitizeSqlIdent(c, dialect)).join(', ')
      if (updateCols.length === 0) {
        statements.push(
          `INSERT INTO ${tblIdent} (${quotedCols.join(', ')})\nVALUES\n  ${chunk.join(',\n  ')}\nON CONFLICT (${quotedKeys}) DO NOTHING;`
        )
      } else {
        const updates = updateCols.map((c) => {
          const q = sanitizeSqlIdent(c, dialect)
          return `${q} = EXCLUDED.${q}`
        })
        statements.push(
          `INSERT INTO ${tblIdent} (${quotedCols.join(', ')})\nVALUES\n  ${chunk.join(',\n  ')}\nON CONFLICT (${quotedKeys}) DO UPDATE SET\n  ${updates.join(',\n  ')};`
        )
      }
    } else {
      // SQL Server MERGE
      const onClause = effectiveKeys
        .map((c) => {
          const q = sanitizeSqlIdent(c, 'mssql')
          return `target.${q} = source.${q}`
        })
        .join(' AND ')
      const updateSet = (updateCols.length > 0 ? updateCols : effectiveKeys)
        .map((c) => {
          const q = sanitizeSqlIdent(c, 'mssql')
          return `target.${q} = source.${q}`
        })
        .join(', ')
      const sourceCols = quotedCols.map((q) => `source.${q}`).join(', ')

      statements.push(
        [
          `MERGE INTO ${tblIdent} AS target`,
          `USING (VALUES\n  ${chunk.join(',\n  ')}\n) AS source (${quotedCols.join(', ')})`,
          `ON (${onClause})`,
          `WHEN MATCHED THEN UPDATE SET ${updateSet}`,
          `WHEN NOT MATCHED THEN INSERT (${quotedCols.join(', ')}) VALUES (${sourceCols});`
        ].join('\n')
      )
    }
  }

  return statements.join('\n\n')
}

// ============================================================================
// 5. Named SQL Parameter Extraction & Profile Substitution (:param, ${var}, @param)
// ============================================================================

export type SqlParamSyntax = 'colon' | 'dollar_brace' | 'at'

export interface ExtractedSqlParam {
  name: string
  label: string
  type: 'string' | 'number' | 'date'
  defaultValue: string
  syntax: SqlParamSyntax
  token: string
}

export interface SqlParamProfile {
  id: string
  name: string
  values: Record<string, string>
  updatedAt: number
}

interface SqlParamOccurrence {
  from: number
  to: number
  name: string
  syntax: SqlParamSyntax
  token: string
}

function scanSqlParamOccurrences(sql: string): SqlParamOccurrence[] {
  if (!sql) return []
  const hits: SqlParamOccurrence[] = []
  const n = sql.length
  let i = 0

  while (i < n) {
    const ch = sql[i]
    const next = i + 1 < n ? sql[i + 1] : ''

    // Line comments
    if (ch === '-' && next === '-') {
      i += 2
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    if (ch === '#' && next !== '{') {
      i += 1
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    // Block comments
    if (ch === '/' && next === '*') {
      const end = sql.indexOf('*/', i + 2)
      i = end === -1 ? n : end + 2
      continue
    }
    // Quoted literals / identifiers
    if (ch === "'" || ch === '"' || ch === '`') {
      const q = ch
      i += 1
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
          i += 1
          break
        }
        i += 1
      }
      continue
    }

    // ${varName}
    if (ch === '$' && next === '{') {
      const close = sql.indexOf('}', i + 2)
      if (close > i + 2) {
        const inner = sql.slice(i + 2, close).trim()
        if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(inner)) {
          hits.push({
            from: i,
            to: close + 1,
            name: inner,
            syntax: 'dollar_brace',
            token: sql.slice(i, close + 1)
          })
          i = close + 1
          continue
        }
      }
    }

    // PostgreSQL dollar-quoted string $$...$$ or $tag$...$tag$
    if (ch === '$') {
      const dm = /^\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i, Math.min(n, i + 48)))
      if (dm) {
        const tag = dm[0]
        const end = sql.indexOf(tag, i + tag.length)
        i = end === -1 ? n : end + tag.length
        continue
      }
    }

    // :paramName (ignore ::cast and := assignment)
    if (ch === ':') {
      if (next === ':' || next === '=') {
        i += 2
        continue
      }
      const prev = i > 0 ? sql[i - 1] : ''
      if (!/[A-Za-z0-9_:]/.test(prev) && /[A-Za-z_]/.test(next)) {
        let end = i + 2
        while (end < n && /[A-Za-z0-9_]/.test(sql[end])) end += 1
        const name = sql.slice(i + 1, end)
        hits.push({
          from: i,
          to: end,
          name,
          syntax: 'colon',
          token: sql.slice(i, end)
        })
        i = end
        continue
      }
    }

    // @paramName (ignore @@system_variable)
    if (ch === '@') {
      if (next === '@') {
        i += 2
        while (i < n && /[A-Za-z0-9_.]/.test(sql[i])) i += 1
        continue
      }
      const prev = i > 0 ? sql[i - 1] : ''
      if (!/[A-Za-z0-9_@]/.test(prev) && /[A-Za-z_]/.test(next)) {
        let end = i + 2
        while (end < n && /[A-Za-z0-9_]/.test(sql[end])) end += 1
        const name = sql.slice(i + 1, end)
        hits.push({
          from: i,
          to: end,
          name,
          syntax: 'at',
          token: sql.slice(i, end)
        })
        i = end
        continue
      }
    }

    i += 1
  }

  return hits
}

function inferParamDataType(name: string): ExtractedSqlParam['type'] {
  const lower = name.toLowerCase()
  if (/(?:^|_)(?:id|uid|limit|offset|count|num|amount|price|days|hours|page|size|age|qty)(?:$|_)/i.test(lower)) {
    return 'number'
  }
  if (/(?:date|time|start|end|from|to|day|created|updated)/i.test(lower)) {
    return 'date'
  }
  return 'string'
}

/**
 * Extracts unique `:param`, `${var}`, and `@param` named parameters from SQL,
 * ignoring comments, quoted literals, `::cast`, `:=`, and `@@global_var`.
 */
export function extractSqlNamedParams(sql: string): ExtractedSqlParam[] {
  const occurrences = scanSqlParamOccurrences(sql)
  const seen = new Set<string>()
  const out: ExtractedSqlParam[] = []

  for (const occ of occurrences) {
    if (seen.has(occ.name)) continue
    seen.add(occ.name)
    out.push({
      name: occ.name,
      label: occ.name,
      type: inferParamDataType(occ.name),
      defaultValue: '',
      syntax: occ.syntax,
      token: occ.token
    })
  }
  return out
}

function formatAppliedParamScalar(
  raw: unknown,
  hintType?: 'string' | 'number' | 'date' | 'boolean' | 'raw_list' | 'null'
): string {
  if (raw === null || hintType === 'null') return 'NULL'
  if (Array.isArray(raw)) {
    return raw.map((item) => formatAppliedParamScalar(item)).join(', ')
  }
  if (typeof raw === 'boolean') return raw ? 'TRUE' : 'FALSE'
  if (typeof raw === 'number') return Number.isFinite(raw) ? String(raw) : 'NULL'

  const str = String(raw)
  const trimmed = str.trim()
  if (trimmed.toUpperCase() === 'NULL') return 'NULL'

  if (hintType === 'raw_list') {
    return trimmed
      .split(',')
      .map((part) => formatAppliedParamScalar(part.trim()))
      .join(', ')
  }
  if (hintType === 'boolean' && /^(?:true|false)$/i.test(trimmed)) {
    return trimmed.toUpperCase()
  }
  if (
    (hintType === 'number' || hintType === undefined) &&
    /^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(trimmed) &&
    trimmed.replace(/[-.]/g, '').length <= 15
  ) {
    return trimmed
  }
  return `'${str.replace(/'/g, "''")}'`
}

/**
 * Applies a named parameter profile (`values`) onto a SQL template, leaving comments,
 * string literals, and unfilled parameters untouched.
 */
export function applySqlParamProfile(
  sql: string,
  values: Record<string, unknown>,
  options?: {
    paramTypes?: Record<string, 'string' | 'number' | 'date' | 'boolean' | 'raw_list' | 'null'>
  }
): string {
  if (!sql || !values) return sql || ''
  const occurrences = scanSqlParamOccurrences(sql)
  if (occurrences.length === 0) return sql

  let out = ''
  let cursor = 0
  for (const occ of occurrences) {
    out += sql.slice(cursor, occ.from)
    const hasVal = Object.prototype.hasOwnProperty.call(values, occ.name)
    const rawVal = hasVal ? values[occ.name] : undefined
    if (!hasVal || rawVal === undefined || rawVal === '') {
      out += occ.token
    } else {
      const hint = options?.paramTypes?.[occ.name]
      out += formatAppliedParamScalar(rawVal, hint)
    }
    cursor = occ.to
  }
  out += sql.slice(cursor)
  return out
}

export function parseParamProfiles(jsonRaw: string | null | undefined): SqlParamProfile[] {
  if (!jsonRaw) return []
  try {
    const parsed = JSON.parse(jsonRaw)
    if (!Array.isArray(parsed)) return []
    return parsed
      .filter((p) => p && typeof p.id === 'string' && typeof p.name === 'string')
      .slice(0, 30)
      .map((p) => ({
        id: String(p.id),
        name: String(p.name),
        values: p.values && typeof p.values === 'object' ? { ...p.values } : {},
        updatedAt: Number(p.updatedAt) || Date.now()
      }))
  } catch {
    return []
  }
}

export function upsertParamProfile(
  profiles: ReadonlyArray<SqlParamProfile>,
  input: { id?: string; name: string; values: Record<string, string> }
): SqlParamProfile[] {
  const cleanName = (input.name || '').trim() || '默认参数集'
  const now = Date.now()
  const existingIdx = profiles.findIndex(
    (p) => (input.id && p.id === input.id) || p.name === cleanName
  )
  const entry: SqlParamProfile = {
    id: existingIdx >= 0 ? profiles[existingIdx].id : input.id || `prof_${now}`,
    name: cleanName,
    values: { ...input.values },
    updatedAt: now
  }
  const next = [...profiles]
  if (existingIdx >= 0) {
    next.splice(existingIdx, 1, entry)
  } else {
    next.unshift(entry)
  }
  return next.slice(0, 30)
}

export function removeParamProfile(
  profiles: ReadonlyArray<SqlParamProfile>,
  profileId: string
): SqlParamProfile[] {
  return profiles.filter((p) => p.id !== profileId)
}
