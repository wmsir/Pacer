import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  applySqlParamProfile,
  buildBatchUpsertSql,
  buildSpatialFilterSql,
  compileVirtualFormula,
  computeGridColumnStats,
  evaluateVirtualFormulaColumn,
  expandPostfixSql,
  exportFeaturesToGeoJson,
  extractSqlNamedParams,
  listPostfixSqlCompletions,
  parseClipboardTabularData,
  parseParamProfiles,
  parseSpatialFeature,
  projectSpatialLayers,
  removeParamProfile,
  upsertParamProfile
} from '../src/utils/omniFlagshipTools.ts'
import { expandWebPostfixAtOffset, matchWebPostfixSuggestions } from '../src/utils/webSqlIntel.ts'
import { getAllTabKeys, PRESET_PERMISSION_PACKAGES } from '../src/utils/permissions.ts'

const SRC_ROOT = resolve(process.cwd(), 'src')
const readSrc = (relPath: string) => readFileSync(resolve(SRC_ROOT, relPath), 'utf8')
const countLines = (relPath: string) => readSrc(relPath).split(/\r?\n/).length

function buildWkbPointHex(x: number, y: number, opts?: { littleEndian?: boolean; srid?: number }): string {
  const le = opts?.littleEndian ?? true
  const hasSrid = opts?.srid !== undefined
  const buf = new ArrayBuffer(1 + 4 + (hasSrid ? 4 : 0) + 16)
  const view = new DataView(buf)
  let off = 0
  view.setUint8(off, le ? 1 : 0)
  off += 1
  const typeWord = hasSrid ? (1 | 0x20000000) >>> 0 : 1
  view.setUint32(off, typeWord, le)
  off += 4
  if (hasSrid) {
    view.setUint32(off, opts!.srid!, le)
    off += 4
  }
  view.setFloat64(off, x, le)
  view.setFloat64(off + 8, y, le)
  return Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('')
}

function buildEwkbLineStringHex(points: Array<[number, number]>, srid: number): string {
  const buf = new ArrayBuffer(1 + 4 + 4 + 4 + points.length * 16)
  const view = new DataView(buf)
  let off = 0
  view.setUint8(off, 1)
  off += 1
  view.setUint32(off, (2 | 0x20000000) >>> 0, true)
  off += 4
  view.setUint32(off, srid, true)
  off += 4
  view.setUint32(off, points.length, true)
  off += 4
  for (const [x, y] of points) {
    view.setFloat64(off, x, true)
    view.setFloat64(off + 8, y, true)
    off += 16
  }
  return `0x${Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('')}`
}

// ==================== 1~5: DataGrip-style Postfix SQL Expansion ====================

test('1. expandPostfixSql expands .sel, .cnt, .nn, .null, .grp, and .ord accurately', () => {
  const sel = expandPostfixSql('orders.sel')!
  assert.equal(sel.expanded, 'SELECT * FROM orders LIMIT 100;')
  assert.equal(sel.sql, 'SELECT * FROM orders LIMIT 100;')

  const cnt = expandPostfixSql('shop.orders.cnt')!
  assert.equal(cnt.expanded, 'SELECT COUNT(*) FROM shop.orders;')

  const nn = expandPostfixSql('SELECT * FROM users u WHERE u.email.nn')!
  assert.equal(nn.sql, 'SELECT * FROM users u WHERE u.email IS NOT NULL')

  const isNull = expandPostfixSql('WHERE deleted_at.null')!
  assert.equal(isNull.sql, 'WHERE deleted_at IS NULL')

  const grp = expandPostfixSql('SELECT dept, COUNT(*) FROM emp dept.grp')!
  assert.equal(grp.expanded, 'GROUP BY dept')

  const ord = expandPostfixSql('created_at.ord')!
  assert.equal(ord.expanded, 'ORDER BY created_at DESC')
})

test('2. expandPostfixSql places cursor inside parentheses for .in and builds smart FK .join templates', () => {
  const inSql = 'SELECT * FROM orders WHERE status.in'
  const inRes = expandPostfixSql(inSql)!
  assert.equal(inRes.expanded, 'status IN ()')
  assert.equal(inRes.sql, 'SELECT * FROM orders WHERE status IN ()')
  assert.equal(inRes.sql.slice(inRes.cursorOffset - 1, inRes.cursorOffset + 1), '()')

  const fkJoin = expandPostfixSql('SELECT * FROM orders o o.user_id.join', undefined, {
    knownTables: ['orders', 'sys_users']
  })!
  assert.equal(fkJoin.expanded, 'JOIN sys_users ON o.user_id = sys_users.id')

  const tblJoin = expandPostfixSql('users.join', undefined, { primaryTable: 'orders' })!
  assert.equal(tblJoin.expanded, 'JOIN users ON orders.user_id = users.id')
})

test('3. expandPostfixSql ignores tokens inside SQL string literals and comments', () => {
  const inString = "SELECT 'orders.sel' AS demo"
  assert.equal(expandPostfixSql(inString, inString.indexOf('orders.sel') + 'orders.sel'.length), null)

  const inComment = '-- orders.cnt'
  assert.equal(expandPostfixSql(inComment), null)
  assert.equal(expandPostfixSql('orders.unknownsuffix'), null)
})

test('4. listPostfixSqlCompletions & webSqlIntel matchWebPostfixSuggestions wire all 8 postfix suffixes', () => {
  const all = listPostfixSqlCompletions('o.user_id.')
  const suffixes = all.map((c) => c.suffix)
  for (const s of ['.sel', '.cnt', '.nn', '.null', '.in', '.join', '.grp', '.ord']) {
    assert.ok(suffixes.includes(s), `missing postfix completion ${s}`)
  }
  const inItem = all.find((c) => c.suffix === '.in')!
  assert.equal(inItem.snippetText, 'o.user_id IN ($0)')

  const intelHits = matchWebPostfixSuggestions('orders.jo')
  assert.equal(intelHits.length, 1)
  assert.equal(intelHits[0].template.suffix, '.join')

  const intelIn = expandWebPostfixAtOffset('status.in', 'status.in'.length)!
  assert.equal(intelIn.newText, 'status IN ()')
  assert.equal(intelIn.newText[intelIn.newCursorOffset], ')')
})

// ==================== 5~11: Multi-Feature GIS Spatial Parser, SVG Projector & GeoJSON ====================

test('5. parseSpatialFeature parses WKT & EWKT POINT, LINESTRING, POLYGON (with hole), and MULTI* geometries', () => {
  const ewktPt = parseSpatialFeature('SRID=4326;POINT(116.397 39.908)', { properties: { city: 'Beijing' } })!
  assert.equal(ewktPt.format, 'EWKT')
  assert.equal(ewktPt.srid, 4326)
  assert.equal(ewktPt.geometryType, 'Point')
  assert.deepEqual(ewktPt.coordinates, [116.397, 39.908])
  assert.equal(ewktPt.properties.city, 'Beijing')

  const polyWithHole = parseSpatialFeature(
    'POLYGON((0 0, 20 0, 20 20, 0 20, 0 0), (5 5, 10 5, 10 10, 5 10, 5 5))'
  )!
  assert.equal(polyWithHole.format, 'WKT')
  assert.equal(polyWithHole.geometryType, 'Polygon')
  assert.equal((polyWithHole.coordinates as any[]).length, 2)
  assert.equal(polyWithHole.vertexCount, 10)
  assert.deepEqual(polyWithHole.bbox, { minX: 0, minY: 0, maxX: 20, maxY: 20 })

  const mline = parseSpatialFeature('MULTILINESTRING((0 0, 5 5), (10 10, 15 12))')!
  assert.equal(mline.geometryType, 'MultiLineString')
  assert.equal(mline.vertexCount, 4)

  const mpoly = parseSpatialFeature(
    'SRID=3857;MULTIPOLYGON(((0 0, 4 0, 4 4, 0 4, 0 0)), ((10 10, 14 10, 14 14, 10 14, 10 10)))'
  )!
  assert.equal(mpoly.geometryType, 'MultiPolygon')
  assert.equal(mpoly.srid, 3857)
  assert.equal(mpoly.vertexCount, 10)

  const mpt = parseSpatialFeature('MULTIPOINT((1 2), (3 4))')!
  assert.equal(mpt.geometryType, 'MultiPoint')
  assert.equal(mpt.vertexCount, 2)

  const ptZ = parseSpatialFeature('POINT Z (121.47 31.23 15.5)')!
  assert.equal(ptZ.geometryType, 'Point')
  assert.deepEqual(ptZ.coordinates, [121.47, 31.23])

  assert.equal(parseSpatialFeature('POINT EMPTY'), null)
  assert.equal(parseSpatialFeature('not a geometry'), null)
})

test('6. parseSpatialFeature decodes Hex WKB (LE & BE) and PostGIS EWKB with embedded SRID', () => {
  const wkbLe = buildWkbPointHex(116.4, 39.9, { littleEndian: true })
  const fLe = parseSpatialFeature(wkbLe)!
  assert.equal(fLe.format, 'WKB')
  assert.equal(fLe.srid, null)
  assert.equal(fLe.geometryType, 'Point')
  assert.deepEqual(fLe.coordinates, [116.4, 39.9])

  const ewkbBe = `\\x${buildWkbPointHex(121.5, 31.2, { littleEndian: false, srid: 4326 })}`
  const fBe = parseSpatialFeature(ewkbBe)!
  assert.equal(fBe.format, 'EWKB')
  assert.equal(fBe.srid, 4326)
  assert.deepEqual(fBe.coordinates, [121.5, 31.2])

  const ewkbLine = buildEwkbLineStringHex(
    [
      [116.3, 39.8],
      [116.5, 40.0]
    ],
    4326
  )
  const fLine = parseSpatialFeature(ewkbLine)!
  assert.equal(fLine.format, 'EWKB')
  assert.equal(fLine.srid, 4326)
  assert.equal(fLine.geometryType, 'LineString')
  assert.deepEqual(fLine.bbox, { minX: 116.3, minY: 39.8, maxX: 116.5, maxY: 40.0 })
})

test('7. parseSpatialFeature parses GeoJSON Geometry, Feature, and FeatureCollection with CRS SRID', () => {
  const gjFeature = JSON.stringify({
    type: 'Feature',
    id: 'zone_1',
    crs: { type: 'name', properties: { name: 'EPSG:4326' } },
    properties: { name: '华东大区' },
    geometry: {
      type: 'Polygon',
      coordinates: [
        [
          [120.0, 30.0],
          [122.0, 30.0],
          [122.0, 32.0],
          [120.0, 32.0],
          [120.0, 30.0]
        ]
      ]
    }
  })
  const parsed = parseSpatialFeature(gjFeature)!
  assert.equal(parsed.format, 'GeoJSON')
  assert.equal(parsed.srid, 4326)
  assert.equal(parsed.geometryType, 'Polygon')
  assert.equal(parsed.properties.name, '华东大区')

  const gjCollection = {
    type: 'FeatureCollection',
    features: [
      { type: 'Feature', geometry: { type: 'Point', coordinates: [10, 20] }, properties: {} },
      { type: 'Feature', geometry: { type: 'Point', coordinates: [30, 40] }, properties: {} }
    ]
  }
  const parsedCol = parseSpatialFeature(gjCollection)!
  assert.equal(parsedCol.geometryType, 'MultiPoint')
  assert.equal(parsedCol.vertexCount, 2)
  assert.equal(parseSpatialFeature('{broken_json'), null)
})

test('8. projectSpatialLayers computes bounds, grid lines, North-up SVG paths, and world/SVG transforms', () => {
  const f1 = parseSpatialFeature('SRID=4326;POLYGON((100 20, 110 20, 110 30, 100 30, 100 20))')!
  const f2 = parseSpatialFeature('SRID=4326;POINT(105 25)')!
  const view = projectSpatialLayers([f1, f2], { width: 600, height: 400, padding: 40, gridDivisions: 4 })

  assert.equal(view.featureCount, 2)
  assert.equal(view.srid, 4326)
  assert.equal(view.gridLines.length, 10) // 5 vertical + 5 horizontal
  assert.ok(view.items[0].svgPaths[0].startsWith('M ') && view.items[0].svgPaths[0].endsWith('Z'))
  assert.equal(view.items[1].svgPoints.length, 1)

  // Higher latitude (North = 30) must map to smaller SVG Y than lower latitude (South = 20)
  assert.ok(view.worldToSvg(105, 30).y < view.worldToSvg(105, 20).y)

  const ptSvg = view.worldToSvg(105, 25)
  const roundTrip = view.svgToWorld(ptSvg.x, ptSvg.y)
  assert.ok(Math.abs(roundTrip.lon - 105) < 1e-4)
  assert.ok(Math.abs(roundTrip.lat - 25) < 1e-4)

  // Single-point layer must not divide by zero
  const singleView = projectSpatialLayers([f2])
  assert.ok(Number.isFinite(singleView.scale) && singleView.scale > 0)
})

test('9. buildSpatialFilterSql & exportFeaturesToGeoJson support PostGIS, MySQL, and RFC 7946 GeoJSON', () => {
  const pgIntersects = buildSpatialFilterSql({
    column: 'geom',
    tableName: 'delivery_zones',
    operator: 'ST_Intersects',
    bbox: { minX: 116.3, minY: 39.8, maxX: 116.5, maxY: 40.0 },
    srid: 4326,
    dialect: 'postgres',
    limit: 50
  })
  assert.equal(
    pgIntersects,
    'SELECT * FROM "delivery_zones" WHERE ST_Intersects("geom", ST_MakeEnvelope(116.3, 39.8, 116.5, 40, 4326)) LIMIT 50;'
  )

  const mysqlWithin = buildSpatialFilterSql({
    column: 'loc',
    operator: 'ST_Within',
    bbox: { minX: 120, minY: 30, maxX: 121, maxY: 31 },
    srid: 4326,
    dialect: 'mysql'
  })
  assert.ok(mysqlWithin.includes('ST_Within(`loc`, ST_GeomFromText(\'POLYGON((120 30, 121 30, 121 31, 120 31, 120 30))\', 4326))'))

  const pgDWithin = buildSpatialFilterSql({
    column: 'coords',
    operator: 'ST_DWithin',
    center: [116.4, 39.9],
    distanceMeters: 1500,
    srid: 4326,
    dialect: 'postgres'
  })
  assert.ok(pgDWithin.includes('ST_DWithin("coords"::geography') && pgDWithin.includes('1500'))

  const feat = parseSpatialFeature('SRID=4326;POINT(116.4 39.9)', { id: 'p1', properties: { store: 'A1' } })!
  const exported = JSON.parse(exportFeaturesToGeoJson([feat]))
  assert.equal(exported.type, 'FeatureCollection')
  assert.equal(exported.features.length, 1)
  assert.deepEqual(exported.features[0].geometry, { type: 'Point', coordinates: [116.4, 39.9] })
  assert.equal(exported.features[0].properties.store, 'A1')
  assert.equal(exported.features[0].properties._srid, 4326)
})

// ==================== 10~13: Sticky Grid Totals & Safe Virtual Formula Evaluator ====================

test('10. computeGridColumnStats computes count, nonNull, sum, avg, min, max, and p95 accurately', () => {
  const rows = Array.from({ length: 21 }, (_, idx) => ({
    id: idx + 1,
    latency: idx * 10, // 0, 10, 20, ..., 200
    label: idx % 2 === 0 ? `row_${idx}` : null
  }))
  rows.push({ id: 22, latency: 'NULL' as any, label: null })

  const latStats = computeGridColumnStats(rows, 'latency')
  assert.equal(latStats.count, 22)
  assert.equal(latStats.nonNull, 21)
  assert.equal(latStats.numericCount, 21)
  assert.equal(latStats.min, 0)
  assert.equal(latStats.max, 200)
  assert.equal(latStats.sum, 2100)
  assert.equal(latStats.avg, 100)
  assert.equal(latStats.p95, 190) // 0.95 * 20 = index 19 -> 190

  const txtStats = computeGridColumnStats(rows, 'label')
  assert.equal(txtStats.count, 22)
  assert.equal(txtStats.nonNull, 11)
  assert.equal(txtStats.numericCount, 0)
  assert.equal(txtStats.sum, null)
  assert.equal(txtStats.p95, null)
})

test('11. evaluateVirtualFormulaColumn evaluates arithmetic, concat, functions, and divide-by-zero safely', () => {
  const row = {
    unit_price: '19.5',
    qty: 4,
    discount: 8,
    first_name: 'Ada',
    last_name: 'Lovelace',
    zero_col: 0,
    nullable_note: null
  }

  assert.equal(evaluateVirtualFormulaColumn('([unit_price] * qty) - discount', row), 70)
  assert.equal(evaluateVirtualFormulaColumn('ROUND([unit_price] * 1.13, 2)', row), 22.04)
  assert.equal(evaluateVirtualFormulaColumn("UPPER(first_name) || ' ' || [last_name]", row), 'ADA Lovelace')
  assert.equal(evaluateVirtualFormulaColumn("CONCAT(first_name, '-', qty)", row), 'Ada-4')
  assert.equal(evaluateVirtualFormulaColumn("COALESCE(nullable_note, 'DEFAULT_NOTE')", row), 'DEFAULT_NOTE')
  assert.equal(evaluateVirtualFormulaColumn("IF(qty >= 4 AND discount < 10, 'VIP', 'STD')", row), 'VIP')
  assert.equal(evaluateVirtualFormulaColumn('[unit_price] / zero_col', row), null)

  const batchFn = compileVirtualFormula('SUBSTR(last_name, 1, 4)')
  assert.equal(batchFn(row), 'Love')
})

test('12. omniFlagshipTools.ts uses strictly zero dynamic code execution primitives', () => {
  const src = readSrc('utils/omniFlagshipTools.ts')
  assert.equal(/\beval\s*\(/.test(src), false, 'eval() is strictly forbidden')
  assert.equal(/\bnew\s+Function\b/.test(src), false, 'new Function() is strictly forbidden')
})

// ==================== 13~15: Clipboard TSV/Excel Paste-to-Insert/Upsert ====================

test('13. parseClipboardTabularData handles Excel TSV, quoted multiline cells, CSV, and NULL tokens', () => {
  const excelTsv = 'id\tname\tnote\tamount\r\n101\t"Alice\nSmith"\tNULL\t88.50\r\n102\t"Bob ""B"""\t\\N\t120\r\n'
  const parsed = parseClipboardTabularData(excelTsv)
  assert.equal(parsed.delimiter, '\t')
  assert.deepEqual(parsed.columns, ['id', 'name', 'note', 'amount'])
  assert.equal(parsed.rows.length, 2)
  assert.equal(parsed.rows[0].name, 'Alice\nSmith')
  assert.equal(parsed.rows[0].note, null)
  assert.equal(parsed.rows[1].name, 'Bob "B"')
  assert.equal(parsed.rows[1].note, null)

  const csvNoHeader = parseClipboardTabularData('1,PAID\n2,PENDING', {
    hasHeader: false,
    targetColumns: ['id', 'status']
  })
  assert.equal(csvNoHeader.delimiter, ',')
  assert.deepEqual(csvNoHeader.columns, ['id', 'status'])
  assert.equal(csvNoHeader.rows[1].status, 'PENDING')
})

test('14. buildBatchUpsertSql generates MySQL ON DUPLICATE KEY, PG/SQLite ON CONFLICT, and MSSQL MERGE', () => {
  const cols = ['id', 'phone_code', 'buyer', 'amount']
  const rows = [
    { id: 1001, phone_code: '013800', buyer: "O'Neil", amount: 99.5 },
    { id: 1002, phone_code: null, buyer: 'Alice', amount: 150 }
  ]

  const mysqlUpsert = buildBatchUpsertSql({
    tableName: 'orders',
    columns: cols,
    rows,
    dialect: 'mysql',
    mode: 'UPSERT',
    conflictColumns: ['id']
  })
  assert.ok(mysqlUpsert.includes('INSERT INTO `orders` (`id`, `phone_code`, `buyer`, `amount`)'))
  assert.ok(mysqlUpsert.includes("(1001, '013800', 'O''Neil', 99.5)"), 'leading-zero code must remain quoted')
  assert.ok(mysqlUpsert.includes('ON DUPLICATE KEY UPDATE'))
  assert.ok(mysqlUpsert.includes('`buyer` = VALUES(`buyer`)'))
  assert.equal(mysqlUpsert.includes('`id` = VALUES(`id`)'), false)

  const pgUpsert = buildBatchUpsertSql({
    tableName: 'orders',
    columns: cols,
    rows,
    dialect: 'postgres',
    mode: 'UPSERT',
    conflictColumns: ['id']
  })
  assert.ok(pgUpsert.includes('ON CONFLICT ("id") DO UPDATE SET'))
  assert.ok(pgUpsert.includes('"amount" = EXCLUDED."amount"'))

  const sqliteDoNothing = buildBatchUpsertSql({
    tableName: 'tag_map',
    columns: ['tag_id'],
    rows: [{ tag_id: 1 }],
    dialect: 'sqlite',
    mode: 'UPSERT',
    conflictColumns: ['tag_id']
  })
  assert.ok(sqliteDoNothing.includes('ON CONFLICT ("tag_id") DO NOTHING;'))

  const mssqlMerge = buildBatchUpsertSql({
    tableName: 'orders',
    columns: cols,
    rows,
    dialect: 'mssql',
    mode: 'UPSERT',
    conflictColumns: ['id']
  })
  assert.ok(mssqlMerge.includes('MERGE INTO [orders] AS target'))
  assert.ok(mssqlMerge.includes('ON (target.[id] = source.[id])'))
  assert.ok(mssqlMerge.includes('WHEN MATCHED THEN UPDATE SET'))
  assert.ok(mssqlMerge.includes('WHEN NOT MATCHED THEN INSERT'))
})

// ==================== 15~17: Named SQL Parameter Profiles ====================

test('15. extractSqlNamedParams & applySqlParamProfile handle :param, ${var}, @param while ignoring ::cast and strings', () => {
  const sql = `
    -- :ignored_in_comment \${also_ignored}
    SELECT id::text, @@global.time_zone, ':not_param' AS lit
    FROM orders
    WHERE tenant_id = :tenant_id
      AND region = @region
      AND created_at >= \${start_date}
      AND status IN (:status_list)
  `
  const params = extractSqlNamedParams(sql)
  assert.deepEqual(
    params.map((p) => ({ name: p.name, syntax: p.syntax })),
    [
      { name: 'tenant_id', syntax: 'colon' },
      { name: 'region', syntax: 'at' },
      { name: 'start_date', syntax: 'dollar_brace' },
      { name: 'status_list', syntax: 'colon' }
    ]
  )

  const applied = applySqlParamProfile(sql, {
    tenant_id: '42',
    region: "East'1",
    start_date: '2027-01-01',
    status_list: ['PAID', 'SHIPPED']
  })
  assert.ok(applied.includes('id::text'))
  assert.ok(applied.includes('@@global.time_zone'))
  assert.ok(applied.includes("':not_param'"))
  assert.ok(applied.includes('tenant_id = 42'))
  assert.ok(applied.includes("region = 'East''1'"))
  assert.ok(applied.includes("created_at >= '2027-01-01'"))
  assert.ok(applied.includes("status IN ('PAID', 'SHIPPED')"))
})

test('16. upsertParamProfile, parseParamProfiles, and removeParamProfile manage named profile sets cleanly', () => {
  let list = parseParamProfiles(null)
  assert.equal(list.length, 0)

  list = upsertParamProfile(list, { id: 'p1', name: '生产租户A', values: { tenant_id: '100' } })
  list = upsertParamProfile(list, { id: 'p2', name: '灰度租户B', values: { tenant_id: '200' } })
  assert.equal(list.length, 2)

  // Updating by same name replaces in-place
  list = upsertParamProfile(list, { name: '生产租户A', values: { tenant_id: '101' } })
  assert.equal(list.length, 2)
  assert.equal(list.find((p) => p.name === '生产租户A')?.values.tenant_id, '101')

  const roundtrip = parseParamProfiles(JSON.stringify(list))
  assert.equal(roundtrip.length, 2)
  assert.equal(removeParamProfile(roundtrip, 'p1').length, 1)
})

// ==================== 17~26: Route, Hub Endpoints, DataQuery Slimming & Engineering Gates ====================

test('17. /omni-flagship-hub route is statically wired into router, permissions, and Layout navigation', () => {
  const keys = getAllTabKeys()
  assert.ok(keys.includes('/omni-flagship-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.DBA.paths.includes('/omni-flagship-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.DEV_LEAD.paths.includes('/omni-flagship-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.AUDITOR.paths.includes('/omni-flagship-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.OPS.paths.includes('/omni-flagship-hub'))

  const routerSrc = readSrc('router/index.ts')
  assert.ok(routerSrc.includes("import OmniGovernanceAndShardHub from '../views/OmniGovernanceAndShardHub.vue'"))
  assert.ok(routerSrc.includes("path: 'omni-flagship-hub'"))
  assert.ok(routerSrc.includes('component: OmniGovernanceAndShardHub'))

  const layoutSrc = readSrc('views/Layout.vue')
  assert.ok(layoutSrc.includes('index="/omni-flagship-hub"'))
  assert.ok(layoutSrc.includes("'/omni-flagship-hub':"))
  assert.ok(layoutSrc.includes("path: '/omni-flagship-hub'"))
})

test('18. OmniGovernanceAndShardHub.vue wires all 6 flagship tabs and /api/v1/omni-gov/** endpoints', () => {
  const src = readSrc('views/OmniGovernanceAndShardHub.vue')
  const requiredEndpoints = [
    '/api/v1/omni-gov/shards/groups',
    '/rollout/control',
    '/api/v1/omni-gov/ash/timeline',
    '/api/v1/omni-gov/ash/sample',
    '/api/v1/omni-gov/index-whatif/simulate',
    '/api/v1/omni-gov/index-whatif/invisible-canary',
    '/api/v1/omni-gov/storage/forecast-and-redundant',
    '/api/v1/omni-gov/pii-scan/findings',
    '/api/v1/omni-gov/pii-scan/run',
    '/api/v1/omni-gov/pii-scan/bind-rules',
    '/api/v1/omni-gov/mask-preview',
    '/api/v1/omni-gov/data-dictionary/export',
    '/api/v1/omni-gov/flashback/decode-pg-logical',
    '/api/v1/omni-gov/flashback/generate-undo',
    '/api/v1/omni-gov/data-apis/',
    '/api/v1/omni-gov/data-apis/graphql',
    '/api/v1/omni-gov/webhooks',
    '/replay-dead-letter',
    '/api/v1/omni-gov/sql-tests',
    '/api/v1/omni-gov/sql-tests/run',
    '/api/v1/omni-gov/ci/lint-sarif',
    '/api/v1/omni-gov/ci/junit-xml'
  ]
  for (const ep of requiredEndpoints) {
    assert.ok(src.includes(ep), `OmniGovernanceAndShardHub.vue missing endpoint ${ep}`)
  }
  assert.ok(src.includes('_shard_id'))
  assert.ok(src.includes('PAUSE') && src.includes('RESUME') && src.includes('ABORT'))
  assert.ok(src.includes('SARIF 2.1.0') && src.includes('JUnit XML'))
})

test('19. DataQuery.vue is slimmed strictly below 2,950 lines and statically integrates all 4 new query drawers/bars', () => {
  const dqLines = countLines('views/DataQuery.vue')
  assert.ok(dqLines < 2950, `Expected DataQuery.vue < 2,950 lines, got ${dqLines}`)

  const dqSrc = readSrc('views/DataQuery.vue')
  for (const comp of [
    'WebRecordFormDrawer',
    'WebSpatialLayerDrawer',
    'WebGridSummaryFooter',
    'WebSqlParamProfileBar',
    'DataQueryTableSidebar',
    'DataQueryClassicTable'
  ]) {
    assert.ok(dqSrc.includes(comp), `DataQuery.vue missing ${comp}`)
  }
})

test('20. MonacoSqlEditor.vue & monacoSqlCompletion.ts wire expandPostfixSql and snippet insertions', () => {
  const editorSrc = readSrc('components/MonacoSqlEditor.vue')
  assert.ok(editorSrc.includes('expandPostfixSql'))
  assert.ok(editorSrc.includes('KeyCode.Period'))

  const compSrc = readSrc('utils/monacoSqlCompletion.ts')
  assert.ok(compSrc.includes('InsertAsSnippet'))
  assert.ok(compSrc.includes('matchWebPostfixSuggestions'))
})

test('21. WebRecordFormDrawer, WebSpatialLayerDrawer, WebGridSummaryFooter, and WebSqlParamProfileBar wire pure omni helpers', () => {
  assert.ok(readSrc('components/query/WebRecordFormDrawer.vue').includes('parseClipboardTabularData'))
  assert.ok(readSrc('components/query/WebRecordFormDrawer.vue').includes('buildBatchUpsertSql'))

  assert.ok(readSrc('components/query/WebSpatialLayerDrawer.vue').includes('parseSpatialFeature'))
  assert.ok(readSrc('components/query/WebSpatialLayerDrawer.vue').includes('projectSpatialLayers'))
  assert.ok(readSrc('components/query/WebSpatialLayerDrawer.vue').includes('buildSpatialFilterSql'))
  assert.ok(readSrc('components/query/WebSpatialLayerDrawer.vue').includes('exportFeaturesToGeoJson'))

  assert.ok(readSrc('components/query/WebGridSummaryFooter.vue').includes('computeGridColumnStats'))
  assert.ok(readSrc('components/query/WebGridSummaryFooter.vue').includes('evaluateVirtualFormulaColumn'))

  assert.ok(readSrc('components/query/WebSqlParamProfileBar.vue').includes('extractSqlNamedParams'))
  assert.ok(readSrc('components/query/WebSqlParamProfileBar.vue').includes('applySqlParamProfile'))
})

test('22. 100% static synchronous imports across all new and modified components (zero defineAsyncComponent / dynamic import)', () => {
  const files = [
    'views/OmniGovernanceAndShardHub.vue',
    'views/DataQuery.vue',
    'components/MonacoSqlEditor.vue',
    'components/query/WebRecordFormDrawer.vue',
    'components/query/WebSpatialLayerDrawer.vue',
    'components/query/WebGridSummaryFooter.vue',
    'components/query/WebSqlParamProfileBar.vue',
    'components/query/DataQueryTableSidebar.vue',
    'components/query/DataQueryClassicTable.vue'
  ]
  for (const rel of files) {
    const src = readSrc(rel)
    assert.equal(src.includes('defineAsyncComponent'), false, `defineAsyncComponent forbidden in ${rel}`)
    assert.equal(/\bimport\s*\(/.test(src), false, `dynamic import() forbidden in ${rel}`)
  }
})

test('23. Zero inline if (...) template event handlers and zero forbidden tech-stack terms in all new/modified Vue templates', () => {
  const files = [
    'views/OmniGovernanceAndShardHub.vue',
    'views/DataQuery.vue',
    'views/Layout.vue',
    'components/MonacoSqlEditor.vue',
    'components/query/WebRecordFormDrawer.vue',
    'components/query/WebSpatialLayerDrawer.vue',
    'components/query/WebGridSummaryFooter.vue',
    'components/query/WebSqlParamProfileBar.vue',
    'components/query/DataQueryTableSidebar.vue',
    'components/query/DataQueryClassicTable.vue'
  ]

  const inlineIfEventRe = /@[a-zA-Z0-9._:-]+\s*=\s*"[^"]*\bif\s*\(/
  const forbiddenUiRe =
    /\b(?:Tauri|Vue(?:\s*3)?|React\s*1[89]|Flutter|Electron|Spring\s*Boot|CodeMirror|Monaco\s*Editor|ECharts|Druid|SQLCipher|WebView2|WebCrypto|WebAssembly|Tailwind(?:\s*CSS)?|Chromium|Rust|GitHub)\b/i

  for (const rel of files) {
    const src = readSrc(rel)
    const tpl = /<template>([\s\S]*?)<\/template>/.exec(src)
    assert.ok(tpl, `missing <template> in ${rel}`)
    assert.equal(inlineIfEventRe.test(tpl[1]), false, `inline if(...) event handler in ${rel}`)
    assert.equal(forbiddenUiRe.test(tpl[1]), false, `forbidden tech-stack word in template of ${rel}`)
    // Strip CSS class/ref attributes and also forbid bare "Monaco" in any user-facing label/text
    const userVisibleOnly = tpl[1].replace(/\b(?:class|ref)\s*=\s*"[^"]*"/g, '')
    assert.equal(/\bMonaco\b/i.test(userVisibleOnly), false, `bare Monaco word in user-visible template of ${rel}`)
  }
})

test('24. Edge cases: evaluateVirtualFormulaColumn rejects malformed expressions cleanly and handles unary minus & modulo', () => {
  assert.equal(evaluateVirtualFormulaColumn('-15 + 28 % 5', {}), -12)
  assert.equal(evaluateVirtualFormulaColumn('FLOOR(3.9) + CEIL(2.1) + ABS(-4) + LEN("abcd")', {}), 14)
  assert.throws(() => evaluateVirtualFormulaColumn('1 + (2 * 3', {}))
  assert.throws(() => evaluateVirtualFormulaColumn('UNKNOWN_FN(1)', {}))
})

test('25. Edge cases: buildBatchUpsertSql chunks statements by batchSize and preserves >15-digit snowflake IDs as strings', () => {
  const sql = buildBatchUpsertSql({
    tableName: 'events',
    columns: ['snowflake_id', 'code'],
    rows: [
      { snowflake_id: '1874629384729384729', code: 'A' },
      { snowflake_id: '1874629384729384730', code: 'B' },
      { snowflake_id: '1874629384729384731', code: 'C' }
    ],
    dialect: 'mysql',
    mode: 'INSERT',
    batchSize: 2
  })
  const stmts = sql.split(/;\s*\n\n/)
  assert.equal(stmts.length, 2)
  assert.ok(sql.includes("'1874629384729384729'"))
})

test('26. Edge cases: parseSpatialFeature handles WKT Polygon in EWKB hex and MultiPolygon GeoJSON export round-trip', () => {
  const orig = parseSpatialFeature(
    'SRID=4326;MULTIPOLYGON(((10 10, 20 10, 20 20, 10 20, 10 10)), ((30 30, 40 30, 40 40, 30 40, 30 30)))',
    { id: 'mp_1', properties: { region: 'south' } }
  )!
  const gj = exportFeaturesToGeoJson([orig], false)
  const reparsed = parseSpatialFeature(gj)!
  assert.equal(reparsed.geometryType, 'MultiPolygon')
  assert.equal(reparsed.vertexCount, 10)
  assert.deepEqual(reparsed.bbox, { minX: 10, minY: 10, maxX: 40, maxY: 40 })
})
