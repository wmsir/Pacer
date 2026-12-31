import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  computeHorizontalColumnWindow,
  computeQuickPivot,
  computeRangeStats,
  computeVerticalWindow,
  estimateAutoFitColumnWidth,
  extractGeoSvgPreview,
  formatColumnNamesCopy,
  formatGridRowsAs,
  inspectCellWhitespace,
  isCellInSelection,
  normalizeSelectionBounds,
  sortGridRows,
  toggleMultiColumnSort,
  type GridSortSpec
} from '../src/utils/webGridTools.ts'
import {
  buildTicketDraftSnapshot,
  formatDraftSavedAt,
  hasTicketDraftContent
} from '../src/composables/useTicketSqlDraft.ts'
import { getAllTabKeys } from '../src/utils/permissions.ts'

test('1. normalizeSelectionBounds & computeRangeStats accurately aggregate rectangular ranges', () => {
  const cols = ['id', 'dept', 'amount', 'note']
  const rows = [
    { id: 1, dept: 'Fin', amount: 10, note: 'ok' },
    { id: 2, dept: 'Fin', amount: 20, note: null },
    { id: 3, dept: 'Ops', amount: '30', note: 'ok' },
    { id: 4, dept: 'Ops', amount: 100, note: undefined }
  ]

  // 反向拖拽（从右下角到左上角）也能正确归一化
  const bounds = normalizeSelectionBounds(
    { start: { row: 3, col: 3 }, end: { row: 0, col: 1 } },
    rows.length,
    cols.length
  )
  assert.deepEqual(bounds, { minRow: 0, maxRow: 3, minCol: 1, maxCol: 3 })
  assert.equal(isCellInSelection(2, 2, bounds), true)
  assert.equal(isCellInSelection(2, 0, bounds), false)

  const stats = computeRangeStats(rows, cols, bounds)
  assert.equal(stats.count, 12)
  assert.equal(stats.nonNull, 10)
  assert.equal(stats.distinct, 7) // Fin, Ops, 10, 20, 30, 100, ok
  assert.equal(stats.numericCount, 4)
  assert.equal(stats.sum, 160)
  assert.equal(stats.avg, 40)
  assert.equal(stats.median, 25) // (20 + 30) / 2
  assert.equal(stats.min, 10)
  assert.equal(stats.max, 100)
})

test('2. toggleMultiColumnSort & sortGridRows handle Shift+Click multi-column priority sorting and NULL-last', () => {
  let specs: GridSortSpec[] = []
  specs = toggleMultiColumnSort(specs, 'dept', false)
  assert.deepEqual(specs, [{ column: 'dept', direction: 'asc' }])

  // Shift+Click 添加次级排序列
  specs = toggleMultiColumnSort(specs, 'score', true)
  assert.deepEqual(specs, [
    { column: 'dept', direction: 'asc' },
    { column: 'score', direction: 'asc' }
  ])

  // Shift+Click 再次点击次级列切换降序
  specs = toggleMultiColumnSort(specs, 'score', true)
  assert.deepEqual(specs, [
    { column: 'dept', direction: 'asc' },
    { column: 'score', direction: 'desc' }
  ])

  const cols = ['dept', 'score']
  const rows = [
    { dept: 'B', score: 10 },
    { dept: 'A', score: 50 },
    { dept: 'A', score: null },
    { dept: 'A', score: 90 },
    { dept: null, score: 100 },
    { dept: 'B', score: 40 }
  ]

  const sorted = sortGridRows(rows, cols, specs)
  assert.deepEqual(sorted, [
    { dept: 'A', score: 90 },
    { dept: 'A', score: 50 },
    { dept: 'A', score: null },
    { dept: 'B', score: 40 },
    { dept: 'B', score: 10 },
    { dept: null, score: 100 }
  ])
})

test('3. Dual-axis virtual window scales cleanly to 10,000 rows x 320 columns', () => {
  const vWin = computeVerticalWindow(10000, 32, 32000, 416, 6)
  assert.equal(vWin.totalHeightPx, 320000)
  assert.equal(vWin.startIndex, 994)
  assert.equal(vWin.endIndex, 1019)
  assert.equal(vWin.topSpacerPx, 994 * 32)
  assert.equal(vWin.bottomSpacerPx, (10000 - 1019) * 32)

  const colWidths = Array.from({ length: 320 }, (_, i) => 120 + (i % 4) * 20)
  const expectedTotalWidth = colWidths.reduce((a, b) => a + b, 0)
  const hWin = computeHorizontalColumnWindow(colWidths, 15000, 900, 200)
  assert.equal(hWin.totalWidthPx, expectedTotalWidth)
  assert.ok(hWin.startIndex > 90 && hWin.startIndex < 110)
  assert.ok(hWin.endIndex > hWin.startIndex && hWin.endIndex - hWin.startIndex < 20)

  const visibleSum = colWidths.slice(hWin.startIndex, hWin.endIndex).reduce((a, b) => a + b, 0)
  assert.equal(hWin.leftSpacerPx + visibleSum + hWin.rightSpacerPx, expectedTotalWidth)
})

test('4. estimateAutoFitColumnWidth handles CJK & long ASCII values within bounds', () => {
  const cols = ['short', 'title']
  const rows = [
    { short: '1', title: '企业级冷热数据归档治理策略配置详情' },
    { short: '2', title: 'A'.repeat(200) }
  ]
  const wShort = estimateAutoFitColumnWidth('short', rows, 0)
  const wTitle = estimateAutoFitColumnWidth('title', rows, 1)
  assert.ok(wShort >= 96 && wShort <= 160)
  assert.equal(wTitle, 420)
})

test('5. inspectCellWhitespace distinguishes <NULL>, "", trailing spaces, tabs, newlines and zero-width chars', () => {
  const nullInfo = inspectCellWhitespace(null)
  assert.equal(nullInfo.isNull, true)
  assert.equal(nullInfo.visualPreview, '<NULL>')

  const emptyInfo = inspectCellWhitespace('')
  assert.equal(emptyInfo.isEmptyString, true)
  assert.equal(emptyInfo.isNull, false)
  assert.equal(emptyInfo.visualPreview, '""')

  const wsInfo = inspectCellWhitespace('  hello\tworld\n\u200B   ')
  assert.equal(wsInfo.leadingSpaces, 2)
  assert.equal(wsInfo.trailingSpaces, 3)
  assert.equal(wsInfo.hasTab, true)
  assert.equal(wsInfo.hasNewline, true)
  assert.equal(wsInfo.hasZeroWidth, true)
  assert.equal(wsInfo.hasAnomaly, true)
  assert.equal(wsInfo.visualPreview, '··hello→world↵⦸···')
})

test('6. computeQuickPivot computes Group-By count, sum, avg and share percentages', () => {
  const cols = ['region', 'sales']
  const rows = [
    { region: 'East', sales: 100 },
    { region: 'East', sales: 200 },
    { region: 'West', sales: 50 },
    { region: null, sales: 150 }
  ]

  const sumPivot = computeQuickPivot(rows, cols, 'region', 'sales', 'sum')
  assert.equal(sumPivot.totalRows, 4)
  assert.equal(sumPivot.groups[0].groupKey, 'East')
  assert.equal(sumPivot.groups[0].value, 300)
  assert.equal(sumPivot.groups[0].sharePct, 50)
  assert.equal(sumPivot.groups[1].groupKey, '<NULL>')
  assert.equal(sumPivot.groups[1].value, 150)

  const avgPivot = computeQuickPivot(rows, cols, 'region', 'sales', 'avg')
  const east = avgPivot.groups.find((g) => g.groupKey === 'East')
  assert.equal(east?.value, 150)
})

test('7. extractGeoSvgPreview parses WKT and GeoJSON offline into SVG paths and points', () => {
  const wktPoly = extractGeoSvgPreview('SRID=4326;POLYGON((0 0, 10 0, 10 10, 0 10, 0 0))', 200, 200, 20)
  assert.ok(wktPoly)
  assert.equal(wktPoly.kind, 'WKT')
  assert.equal(wktPoly.geometryType, 'POLYGON')
  assert.equal(wktPoly.paths.length, 1)
  assert.ok(wktPoly.paths[0].startsWith('M '))
  assert.ok(wktPoly.paths[0].endsWith(' Z'))
  assert.equal(wktPoly.vertexCount, 5)
  assert.deepEqual(wktPoly.bbox, { minX: 0, minY: 0, maxX: 10, maxY: 10 })

  const geoJson = JSON.stringify({
    type: 'FeatureCollection',
    features: [
      { type: 'Feature', geometry: { type: 'Point', coordinates: [116.4, 39.9] }, properties: {} },
      {
        type: 'Feature',
        geometry: { type: 'LineString', coordinates: [[116.3, 39.8], [116.5, 40.0]] },
        properties: {}
      }
    ]
  })
  const gjPreview = extractGeoSvgPreview(geoJson)
  assert.ok(gjPreview)
  assert.equal(gjPreview.kind, 'GeoJSON')
  assert.equal(gjPreview.geometryType, 'FeatureCollection')
  assert.equal(gjPreview.points.length, 1)
  assert.equal(gjPreview.paths.length, 1)

  assert.equal(extractGeoSvgPreview('plain text not spatial'), null)
})

test('8. formatColumnNamesCopy & formatGridRowsAs generate Markdown, CSV, JSON, TypeScript, Java, and Python', () => {
  assert.equal(formatColumnNamesCopy(['id', 'user_name'], 'plain'), 'id\nuser_name')
  assert.equal(formatColumnNamesCopy(['id', 'user_name'], 'comma'), 'id, user_name')
  assert.equal(formatColumnNamesCopy(['id', 'user_name'], 'quoted'), '`id`, `user_name`')

  const cols = ['id', 'name', 'active', 'formula']
  const rows = [
    { id: 1, name: 'Alice', active: true, formula: '=CMD()' },
    { id: 2, name: null, active: false, formula: 'normal' }
  ]

  const md = formatGridRowsAs('markdown', cols, rows, 'users')
  assert.ok(md.includes('| id | name | active | formula |'))
  assert.ok(md.includes('| 2 | NULL | false | normal |'))

  const csv = formatGridRowsAs('csv', cols, rows, 'users')
  assert.ok(csv.includes("'=CMD()"), 'CSV export must neutralize formula injection')

  const json = JSON.parse(formatGridRowsAs('json', cols, rows, 'users'))
  assert.equal(json.length, 2)
  assert.equal(json[1].name, null)

  const ts = formatGridRowsAs('typescript', cols, rows, 'order_items')
  assert.ok(ts.includes('export interface OrderItemsRow'))
  assert.ok(ts.includes('name: string | null'))

  const java = formatGridRowsAs('java', cols, rows, 'order_items')
  assert.ok(java.includes('public record OrderItemsRow('))
  assert.ok(java.includes('Long id'))
  assert.ok(java.includes('new OrderItemsRow(1L, "Alice", true, "=CMD()")'))

  const py = formatGridRowsAs('python', cols, rows, 'order_items')
  assert.ok(py.includes('order_items_rows = ['))
  assert.ok(py.includes('"name": None'))
  assert.ok(py.includes('"active": True'))
})

test('9. useTicketSqlDraft pure helpers validate, cap, and format draft snapshots', () => {
  assert.equal(hasTicketDraftContent(null), false)
  assert.equal(hasTicketDraftContent({ sqlText: '   ', rollbackSqlText: '', reason: '' }), false)
  assert.equal(hasTicketDraftContent({ sqlText: 'UPDATE t SET a = 1 WHERE id = 1;' }), true)

  const snap = buildTicketDraftSnapshot(
    {
      resourceGroup: 'core',
      instanceId: 7,
      dbName: 'orders',
      type: 'SQL_AUDIT',
      sqlSubtype: 'DML_CHANGE',
      reason: 'fix order status',
      sqlText: 'UPDATE orders SET status = 2 WHERE id = 9;',
      rollbackSqlText: 'UPDATE orders SET status = 1 WHERE id = 9;'
    },
    'TEXT',
    'TEXT',
    1700000000000
  )
  assert.equal(snap.instanceId, 7)
  assert.equal(snap.savedAt, 1700000000000)
  assert.ok(formatDraftSavedAt(snap.savedAt).length > 4)
  assert.equal(formatDraftSavedAt(null), '最近一次编辑')
})

test('10. DataArchiving, SlowQuery Index Advisor, and extracted SFC modules are properly wired', () => {
  const permKeys = getAllTabKeys()
  assert.ok(permKeys.includes('/data-archiving'), 'permissions tree must include /data-archiving')

  const root = resolve(process.cwd(), 'src')
  const routerSrc = readFileSync(resolve(root, 'router/index.ts'), 'utf8')
  assert.ok(routerSrc.includes("path: 'data-archiving'"))
  assert.ok(routerSrc.includes("DataArchiving.vue"))
  assert.ok(routerSrc.includes("userStore.hasPermission('/data-export')"))

  const layoutSrc = readFileSync(resolve(root, 'views/Layout.vue'), 'utf8')
  assert.ok(layoutSrc.includes('index="/data-archiving"'))
  assert.ok(layoutSrc.includes("path: '/data-archiving'"))

  const archivingSrc = readFileSync(resolve(root, 'views/DataArchiving.vue'), 'utf8')
  assert.ok(archivingSrc.includes('/v1/data-archiving/policies'))
  assert.ok(archivingSrc.includes('/dry-run'))
  assert.ok(archivingSrc.includes('/execute'))
  assert.ok(archivingSrc.includes('/v1/data-archiving/jobs'))

  const slowQuerySrc = readFileSync(resolve(root, 'views/SlowQueryAnalysis.vue'), 'utf8')
  assert.ok(slowQuerySrc.includes('/v1/slow-query/index-advisor'))
  assert.ok(slowQuerySrc.includes('/ticket-create'))
  assert.ok(slowQuerySrc.includes('setTicketPrefill'))

  const dataQuerySrc = readFileSync(resolve(root, 'views/DataQuery.vue'), 'utf8')
  assert.ok(dataQuerySrc.includes('WebVirtualResultGrid'))

  const createTicketSrc = readFileSync(resolve(root, 'views/CreateTicket.vue'), 'utf8')
  assert.ok(createTicketSrc.includes('TicketRiskSummaryStrip'))
  assert.ok(createTicketSrc.includes('useTicketSqlDraft'))

  const ticketDetailSrc = readFileSync(resolve(root, 'views/TicketDetail.vue'), 'utf8')
  assert.ok(ticketDetailSrc.includes('TicketRiskSummaryStrip'))

  const workflowSrc = readFileSync(resolve(root, 'views/WorkflowDesigner.vue'), 'utf8')
  assert.ok(workflowSrc.includes('WorkflowLegendPanel'))
})
