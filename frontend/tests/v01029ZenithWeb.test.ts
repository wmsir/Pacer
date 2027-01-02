import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  CUSTOM_DATA_EXTRACTOR_SPECS,
  buildInlineSparklineSvgPoints,
  buildSqlStructureOutline,
  buildSurgicalJsonUpdateSql,
  computeCellDataBarPct,
  computeColumnHeatmapStyle,
  computeColumnNumericRange,
  extractDataWithFormat,
  extractIsolatedCteExecutionSql,
  mapTransposedCellToOriginal,
  mutateJsonAtPath,
  parseJsonPathSegments,
  parseJsonToTreeNodes,
  transposeResultGrid,
  type CustomDataExtractorFormat
} from '../src/utils/zenithWorkbenchTools.ts'
import { getAllTabKeys, PRESET_PERMISSION_PACKAGES } from '../src/utils/permissions.ts'

const SRC_ROOT = resolve(process.cwd(), 'src')
const readSrc = (relPath: string) => readFileSync(resolve(SRC_ROOT, relPath), 'utf8')
const countLines = (relPath: string) => readSrc(relPath).split(/\r?\n/).length

// ==================== 1~4: Transpose Grid Matrix & Diff Highlighter ====================

test('1. transposeResultGrid swaps rows and columns and accurately marks hasDiff per field', () => {
  const columns = ['id', 'env', 'status', 'amount']
  const rows = [
    { id: 101, env: 'PROD', status: 'PAID', amount: 88.5 },
    { id: 102, env: 'PROD', status: 'REFUNDED', amount: 88.5 },
    { id: 103, env: 'PROD', status: 'PAID', amount: 120.0 }
  ]

  const mat = transposeResultGrid(columns, rows)
  assert.equal(mat.recordColumns.length, 3)
  assert.equal(mat.totalFieldCount, 4)
  assert.equal(mat.diffFieldCount, 3) // id, status, amount differ; env is identical
  assert.equal(mat.rows.length, 4)
  assert.equal(mat.rows[0].fieldName, 'id')
  assert.equal(mat.rows[0].hasDiff, true)
  assert.equal(mat.rows[1].fieldName, 'env')
  assert.equal(mat.rows[1].hasDiff, false)
  assert.equal(mat.rows[1].distinctCount, 1)
  assert.deepEqual(mat.rows[2].values, ['PAID', 'REFUNDED', 'PAID'])
})

test('2. transposeResultGrid filters diffOnly rows and reverse-maps (fieldRowIdx, recordColIdx) to (originalRowIdx, colName)', () => {
  const columns = ['tenant_id', 'order_no', 'currency', 'total']
  const rows = [
    { tenant_id: 'T1', order_no: 'ORD-1', currency: 'CNY', total: 50 },
    { tenant_id: 'T1', order_no: 'ORD-2', currency: 'CNY', total: 95 }
  ]

  const diffMat = transposeResultGrid(columns, rows, { diffOnly: true })
  assert.equal(diffMat.totalFieldCount, 4)
  assert.equal(diffMat.diffFieldCount, 2)
  assert.deepEqual(
    diffMat.rows.map((r) => r.fieldName),
    ['order_no', 'total']
  )

  const origin0 = diffMat.mapCellToOriginal(0, 1)
  assert.deepEqual(origin0, { originalRowIdx: 1, colName: 'order_no', originalColIdx: 1 })

  const origin1 = mapTransposedCellToOriginal(diffMat, 1, 0)
  assert.deepEqual(origin1, { originalRowIdx: 0, colName: 'total', originalColIdx: 3 })
  assert.equal(diffMat.mapCellToOriginal(99, 0), null)
})

test('3. transposeResultGrid handles single-row datasets, NULL differentiation, and maxRecords slicing', () => {
  const single = transposeResultGrid(['a', 'b'], [{ a: 1, b: 'x' }])
  assert.equal(single.diffFieldCount, 0)
  assert.equal(single.rows[0].hasDiff, false)

  const withNull = transposeResultGrid(
    ['note'],
    [{ note: null }, { note: 'NULL' }, { note: 'hello' }],
    { treatStringNull: true, maxRecords: 2 }
  )
  assert.equal(withNull.recordColumns.length, 2)
  assert.equal(withNull.rows[0].nullCount, 2)
  assert.equal(withNull.rows[0].hasDiff, false)
})

// ==================== 4~9: 12 Custom Data Extractors ====================

test('4. CUSTOM_DATA_EXTRACTOR_SPECS exposes all 12 required formats with unique IDs', () => {
  const expected: CustomDataExtractorFormat[] = [
    'confluence_wiki',
    'jira_table',
    'latex',
    'asciidoc',
    'html_table',
    'xml',
    'yaml',
    'go_struct',
    'python_dataclass',
    'ts_interface',
    'java_record',
    'urlencoded'
  ]
  const actual = CUSTOM_DATA_EXTRACTOR_SPECS.map((s) => s.format)
  assert.equal(actual.length, 12)
  for (const fmt of expected) {
    assert.ok(actual.includes(fmt), `Missing custom data extractor format ${fmt}`)
  }
})

test('5. extractDataWithFormat renders confluence_wiki, jira_table, latex, and asciidoc with special character escaping', () => {
  const cols = ['key_name', 'expr_val']
  const rows = [
    { key_name: 'a|b', expr_val: '100% & $5_0 #1 {x}' },
    { key_name: 'c[0]', expr_val: null }
  ]

  const conf = extractDataWithFormat('confluence_wiki', cols, rows)
  assert.ok(conf.startsWith('|| key_name || expr_val ||'))
  assert.ok(conf.includes('a\\|b'))
  assert.ok(conf.includes('\\{x\\}'))

  const jira = extractDataWithFormat('jira_table', cols, rows)
  assert.ok(jira.startsWith('||key_name||expr_val||'))
  assert.ok(jira.includes('c\\[0\\]'))

  const tex = extractDataWithFormat('latex', cols, rows)
  assert.ok(tex.includes('\\begin{tabular}{l | l}'))
  assert.ok(tex.includes('100\\% \\& \\$5\\_0 \\#1 \\{x\\}'))
  assert.ok(tex.includes('\\textit{NULL}'))

  const adoc = extractDataWithFormat('asciidoc', cols, rows)
  assert.ok(adoc.includes('[cols="1,1", options="header"]'))
  assert.ok(adoc.includes('a\\|b'))
})

test('6. extractDataWithFormat renders html_table, xml, yaml, and urlencoded safely', () => {
  const cols = ['id', 'title', 'remark']
  const rows = [
    { id: 1, title: '<script>alert("x")</script>', remark: 'a: b # comment' },
    { id: 2, title: 'plain & simple', remark: null }
  ]

  const html = extractDataWithFormat('html_table', cols, rows)
  assert.ok(html.includes('&lt;script&gt;alert(&quot;x&quot;)&lt;/script&gt;'))
  assert.ok(html.includes('<em>NULL</em>'))

  const xml = extractDataWithFormat('xml', cols, rows, { tableName: 'orders' })
  assert.ok(xml.includes('<?xml version="1.0" encoding="UTF-8"?>'))
  assert.ok(xml.includes('<dataset table="orders">'))
  assert.ok(xml.includes('&lt;script&gt;'))
  assert.ok(xml.includes('<remark nil="true" />'))

  const yaml = extractDataWithFormat('yaml', cols, rows)
  assert.ok(yaml.includes('- id: 1'))
  assert.ok(yaml.includes('remark: "a: b # comment"'))
  assert.ok(yaml.includes('remark: null'))

  const urlenc = extractDataWithFormat('urlencoded', cols, rows)
  const lines = urlenc.split('\n')
  assert.equal(lines.length, 2)
  assert.ok(lines[0].includes('id=1&title=%3Cscript%3E'))
  assert.ok(lines[1].endsWith('remark='))
})

test('7. extractDataWithFormat infers types accurately for go_struct and python_dataclass', () => {
  const cols = ['order_id', 'unit_price', 'is_vip', 'note']
  const rows = [
    { order_id: 1001, unit_price: 19.95, is_vip: true, note: 'urgent' },
    { order_id: 1002, unit_price: 25.5, is_vip: false, note: null }
  ]

  const goCode = extractDataWithFormat('go_struct', cols, rows, { tableName: 'order_items' })
  assert.ok(goCode.includes('type OrderItems struct {'))
  assert.ok(goCode.includes('OrderId int64 `json:"order_id" db:"order_id"`'))
  assert.ok(goCode.includes('UnitPrice float64 `json:"unit_price" db:"unit_price"`'))
  assert.ok(goCode.includes('IsVip bool `json:"is_vip" db:"is_vip"`'))
  assert.ok(goCode.includes('Note *string `json:"note" db:"note"`'))
  assert.ok(goCode.includes('ptr("urgent")'))

  const pyCode = extractDataWithFormat('python_dataclass', cols, rows, { tableName: 'order_items' })
  assert.ok(pyCode.includes('@dataclass'))
  assert.ok(pyCode.includes('class OrderItems:'))
  assert.ok(pyCode.includes('order_id: int'))
  assert.ok(pyCode.includes('unit_price: float'))
  assert.ok(pyCode.includes('is_vip: bool'))
  assert.ok(pyCode.includes('note: Optional[str]'))
  assert.ok(pyCode.includes('is_vip=True'))
  assert.ok(pyCode.includes('note=None'))
})

test('8. extractDataWithFormat infers types accurately for ts_interface and java_record', () => {
  const cols = ['user_id', 'balance', 'active', 'nickname']
  const rows = [
    { user_id: 7, balance: 102.4, active: true, nickname: 'Ada' },
    { user_id: 8, balance: null, active: false, nickname: 'Grace' }
  ]

  const tsCode = extractDataWithFormat('ts_interface', cols, rows, { tableName: 'user_wallets' })
  assert.ok(tsCode.includes('export interface UserWallets {'))
  assert.ok(tsCode.includes('user_id: number'))
  assert.ok(tsCode.includes('balance: number | null'))
  assert.ok(tsCode.includes('active: boolean'))
  assert.ok(tsCode.includes('nickname: string'))

  const javaCode = extractDataWithFormat('java_record', cols, rows, { tableName: 'user_wallets' })
  assert.ok(javaCode.includes('public record UserWallets('))
  assert.ok(javaCode.includes('Long userId,'))
  assert.ok(javaCode.includes('Double balance,'))
  assert.ok(javaCode.includes('Boolean active,'))
  assert.ok(javaCode.includes('String nickname'))
  assert.ok(javaCode.includes('new UserWallets(7L, 102.4, true, "Ada")'))
})

// ==================== 9~13: JSON Tree Node Builder & Surgical Partial Update SQL ====================

test('9. parseJsonToTreeNodes flattens nested JSON into expandable $.a.b[0] path nodes and mutates cleanly', () => {
  const sample = JSON.stringify({
    profile: { tier: 'gold', tags: ['vip', 'beta'] },
    active: true,
    'meta.key': 42
  })
  const parsed = parseJsonToTreeNodes(sample)
  assert.equal(parsed.valid, true)
  const paths = parsed.nodes.map((n) => n.path)
  assert.ok(paths.includes('$'))
  assert.ok(paths.includes('$.profile'))
  assert.ok(paths.includes('$.profile.tier'))
  assert.ok(paths.includes('$.profile.tags[0]'))
  assert.ok(paths.includes('$.profile.tags[1]'))
  assert.ok(paths.includes('$."meta.key"'))

  const tag0 = parsed.nodes.find((n) => n.path === '$.profile.tags[0]')!
  assert.equal(tag0.depth, 3)
  assert.equal(tag0.value, 'vip')

  const mutatedSet = mutateJsonAtPath(parsed.rootValue, parseJsonPathSegments('$.profile.tags[1]'), 'SET', 'ga') as any
  assert.equal(mutatedSet.profile.tags[1], 'ga')
  const mutatedRm = mutateJsonAtPath(parsed.rootValue, parseJsonPathSegments('$.profile.tier'), 'REMOVE') as any
  assert.equal('tier' in mutatedRm.profile, false)
})

test('10. parseJsonToTreeNodes handles malformed JSON and node truncation safely', () => {
  const bad = parseJsonToTreeNodes('{bad json')
  assert.equal(bad.valid, false)
  assert.equal(bad.nodes.length, 0)

  const huge = Array.from({ length: 30 }, (_, i) => ({ idx: i, v: i * 2 }))
  const capped = parseJsonToTreeNodes(huge, { maxNodes: 12 })
  assert.equal(capped.valid, true)
  assert.equal(capped.truncated, true)
  assert.equal(capped.nodes.length, 12)
})

test('11. buildSurgicalJsonUpdateSql generates MySQL JSON_SET/JSON_REMOVE and PostgreSQL jsonb_set/#- with PK + optimistic WHERE', () => {
  const mysqlSet = buildSurgicalJsonUpdateSql({
    dialect: 'mysql',
    tableName: 'users',
    jsonColumn: 'ext_info',
    jsonPath: '$.profile.tier',
    operation: 'SET',
    newValue: 'platinum',
    oldValue: 'gold',
    primaryKeys: { id: 1001 }
  })
  assert.equal(mysqlSet.hasPrimaryKey, true)
  assert.equal(mysqlSet.hasOptimisticGuard, true)
  assert.ok(mysqlSet.sql.includes('UPDATE `users`'))
  assert.ok(mysqlSet.sql.includes("JSON_SET(COALESCE(`ext_info`, JSON_OBJECT()), '$.profile.tier', 'platinum')"))
  assert.ok(mysqlSet.sql.includes('WHERE `id` = 1001'))
  assert.ok(mysqlSet.sql.includes("JSON_EXTRACT(`ext_info`, '$.profile.tier')"))

  const mysqlRm = buildSurgicalJsonUpdateSql({
    dialect: 'mysql',
    tableName: 'users',
    jsonColumn: 'ext_info',
    jsonPath: '$.profile.tags[0]',
    operation: 'REMOVE',
    primaryKeys: { id: 1001 }
  })
  assert.ok(mysqlRm.sql.includes("JSON_REMOVE(`ext_info`, '$.profile.tags[0]')"))

  const pgSet = buildSurgicalJsonUpdateSql({
    dialect: 'postgresql',
    tableName: 'users',
    jsonColumn: 'ext_info',
    jsonPath: '$.profile.tags[0]',
    operation: 'SET',
    newValue: 'enterprise',
    oldValue: 'vip',
    primaryKeys: { id: 1001 }
  })
  assert.equal(pgSet.pgPathLiteral, '{profile,tags,0}')
  assert.ok(pgSet.sql.includes("jsonb_set(COALESCE(\"ext_info\"::jsonb, '{}'::jsonb), '{profile,tags,0}', '\"enterprise\"'::jsonb, true)"))
  assert.ok(pgSet.sql.includes('"ext_info"::jsonb #> \'{profile,tags,0}\' = \'"vip"\'::jsonb'))

  const pgRm = buildSurgicalJsonUpdateSql({
    dialect: 'postgres',
    tableName: 'users',
    jsonColumn: 'ext_info',
    jsonPath: '$.profile.tier',
    operation: 'REMOVE',
    primaryKeys: { id: 1001 }
  })
  assert.ok(pgRm.sql.includes("\"ext_info\"::jsonb #- '{profile,tier}'"))
})

test('12. buildSurgicalJsonUpdateSql generates SQLite json_set, SQL Server JSON_MODIFY, and fail-closed WHERE when PK missing', () => {
  const sqliteSql = buildSurgicalJsonUpdateSql({
    dialect: 'sqlite',
    tableName: 'configs',
    jsonColumn: 'doc',
    jsonPath: '$.retry.count',
    operation: 'SET',
    newValue: 5,
    oldValue: 3,
    primaryKeys: { config_key: 'sync_job' }
  })
  assert.ok(sqliteSql.sql.includes("json_set(COALESCE(\"doc\", '{}'), '$.retry.count', 5)"))
  assert.ok(sqliteSql.sql.includes("json_extract(\"doc\", '$.retry.count') = 3"))

  const mssqlSql = buildSurgicalJsonUpdateSql({
    dialect: 'mssql',
    tableName: 'configs',
    jsonColumn: 'doc',
    jsonPath: '$.retry.enabled',
    operation: 'SET',
    newValue: true,
    oldValue: 'false',
    primaryKeys: { id: 9 }
  })
  assert.ok(mssqlSql.sql.includes('UPDATE [configs]'))
  assert.ok(mssqlSql.sql.includes("JSON_MODIFY(COALESCE([doc], N'{}'), '$.retry.enabled', CAST(1 AS BIT))"))
  assert.ok(mssqlSql.sql.includes("JSON_VALUE([doc], '$.retry.enabled') = N'false'"))

  const noPk = buildSurgicalJsonUpdateSql({
    dialect: 'mysql',
    tableName: 'configs',
    jsonColumn: 'doc',
    jsonPath: '$.x',
    newValue: 1,
    primaryKeys: {}
  })
  assert.equal(noPk.hasPrimaryKey, false)
  assert.ok(noPk.sql.includes('WHERE 1 = 0'))
})

// ==================== 13~16: SQL AST Structure Outline & Single-CTE Runner ====================

test('13. buildSqlStructureOutline extracts multi-statement blocks, CTE dependency graph, physical tables, subquery depth, and 1-based line numbers', () => {
  const sql = [
    '-- Step 1: analytics CTE pipeline',
    'WITH',
    'base_orders AS (',
    '  SELECT id, user_id, amount FROM shop.orders WHERE status = \'PAID\'',
    '),',
    'vip_orders AS (',
    '  SELECT b.id, b.user_id, b.amount',
    '  FROM base_orders b',
    '  JOIN users u ON b.user_id = u.id',
    '  WHERE u.id IN (SELECT user_id FROM vip_members WHERE tier IN (SELECT code FROM tier_dict))',
    '),',
    'final_agg AS (',
    '  SELECT user_id, SUM(amount) AS total_amt FROM vip_orders GROUP BY user_id',
    ')',
    'SELECT * FROM final_agg ORDER BY total_amt DESC;',
    '',
    'SELECT COUNT(*) FROM audit_logs;'
  ].join('\n')

  const outline = buildSqlStructureOutline(sql)
  assert.equal(outline.statements.length, 2)
  assert.equal(outline.allCtes.length, 3)

  const stmt1 = outline.statements[0]
  assert.equal(stmt1.kind, 'WITH')
  assert.equal(stmt1.startLine, 2)
  assert.equal(stmt1.endLine, 15)
  assert.equal(stmt1.subqueryDepth, 2)
  assert.deepEqual(
    stmt1.ctes.map((c) => ({ name: c.name, deps: c.dependencies, line: c.startLine })),
    [
      { name: 'base_orders', deps: [], line: 3 },
      { name: 'vip_orders', deps: ['base_orders'], line: 6 },
      { name: 'final_agg', deps: ['vip_orders'], line: 12 }
    ]
  )
  // Physical tables must exclude CTE names
  assert.ok(stmt1.referencedTables.includes('shop.orders'))
  assert.ok(stmt1.referencedTables.includes('users'))
  assert.equal(stmt1.referencedTables.includes('base_orders'), false)
  assert.equal(stmt1.referencedTables.includes('vip_orders'), false)

  const stmt2 = outline.statements[1]
  assert.equal(stmt2.kind, 'SELECT')
  assert.equal(stmt2.startLine, 17)
  assert.deepEqual(stmt2.referencedTables, ['audit_logs'])
})

test('14. extractIsolatedCteExecutionSql includes transitive upstream CTEs in declaration order and omits downstream siblings', () => {
  const sql = `
    WITH
      raw_events AS (SELECT id, user_id FROM events),
      enriched AS (SELECT r.id, u.region FROM raw_events r JOIN users u ON r.user_id = u.id),
      unrelated_cte AS (SELECT * FROM legacy_logs),
      regional_summary AS (SELECT region, COUNT(*) AS cnt FROM enriched GROUP BY region)
    SELECT * FROM regional_summary JOIN unrelated_cte ON 1=1;
  `

  const mid = extractIsolatedCteExecutionSql(sql, 'enriched', { limit: 50 })!
  assert.deepEqual(mid.includedCtes, ['raw_events', 'enriched'])
  assert.ok(mid.sql.includes('raw_events AS'))
  assert.ok(mid.sql.includes('enriched AS'))
  assert.equal(mid.sql.includes('unrelated_cte'), false)
  assert.equal(mid.sql.includes('regional_summary'), false)
  assert.ok(mid.sql.endsWith('SELECT * FROM enriched LIMIT 50;'))

  const top = extractIsolatedCteExecutionSql(sql, 'regional_summary', { dialect: 'mssql', limit: 25 })!
  assert.deepEqual(top.includedCtes, ['raw_events', 'enriched', 'regional_summary'])
  assert.ok(top.sql.endsWith('SELECT TOP 25 * FROM regional_summary;'))

  assert.equal(extractIsolatedCteExecutionSql(sql, 'does_not_exist'), null)
})

test('15. buildSqlStructureOutline & extractIsolatedCteExecutionSql preserve WITH RECURSIVE and ignore semicolons in strings/comments', () => {
  const sql = `
    WITH RECURSIVE org_tree AS (
      SELECT id, parent_id, 'a;b' AS sep FROM departments WHERE parent_id IS NULL
      UNION ALL
      SELECT d.id, d.parent_id, d.name FROM departments d JOIN org_tree t ON d.parent_id = t.id
    )
    SELECT * FROM org_tree;
  `
  const outline = buildSqlStructureOutline(sql)
  assert.equal(outline.statements.length, 1)
  assert.equal(outline.statements[0].isRecursiveWith, true)
  assert.equal(outline.statements[0].ctes[0].recursive, true)

  const iso = extractIsolatedCteExecutionSql(sql, 'org_tree')!
  assert.equal(iso.recursive, true)
  assert.ok(iso.sql.startsWith('WITH RECURSIVE\n'))
})

// ==================== 16~19: Conditional Heatmap, Data Bar & Inline SVG Sparkline ====================

test('16. computeColumnHeatmapStyle scales ratio [0..1] cleanly across palettes and constant ranges', () => {
  const low = computeColumnHeatmapStyle(10, 10, 110)!
  const mid = computeColumnHeatmapStyle(60, 10, 110)!
  const high = computeColumnHeatmapStyle(110, 10, 110)!
  assert.equal(low.ratio, 0)
  assert.equal(low.level, 'low')
  assert.equal(mid.ratio, 0.5)
  assert.equal(mid.level, 'mid')
  assert.equal(high.ratio, 1)
  assert.equal(high.level, 'high')
  assert.ok(low.backgroundColor.startsWith('rgba('))
  assert.notEqual(low.backgroundColor, high.backgroundColor)

  // Constant min==max must not produce NaN
  const flat = computeColumnHeatmapStyle(42, 42, 42, { palette: 'emerald', dark: true })!
  assert.equal(flat.ratio, 0.5)
  assert.equal(computeColumnHeatmapStyle('not-a-number', 0, 100), null)
})

test('17. computeCellDataBarPct and computeColumnNumericRange calculate accurate percentages including negatives', () => {
  const rows = [{ score: 25 }, { score: 50 }, { score: 100 }, { score: null }]
  const range = computeColumnNumericRange(rows, 'score')!
  assert.deepEqual(range, { min: 25, max: 100, count: 3 })

  assert.equal(computeCellDataBarPct(25, 25, 100), 25)
  assert.equal(computeCellDataBarPct(100, 25, 100), 100)
  assert.equal(computeCellDataBarPct(25, 25, 100, { zeroBaseline: false }), 0)
  assert.equal(computeCellDataBarPct(0, -50, 50), 50)
  assert.equal(computeCellDataBarPct('abc', 0, 100), null)
})

test('18. buildInlineSparklineSvgPoints generates valid SVG polyline & area paths without NaN for all input cardinalities', () => {
  const spark = buildInlineSparklineSvgPoints([10, 30, 20, 50], { width: 100, height: 24, padding: 2 })
  assert.equal(spark.coords.length, 4)
  assert.equal(spark.min, 10)
  assert.equal(spark.max, 50)
  assert.equal(spark.lastValue, 50)
  assert.equal(spark.deltaPct, 400)
  assert.equal(spark.points.includes('NaN'), false)
  assert.ok(spark.linePath.startsWith('M '))
  assert.ok(spark.areaPath.endsWith('Z'))
  // Highest value (50) has smaller SVG y than lowest value (10)
  assert.ok(spark.coords[3].y < spark.coords[0].y)

  const single = buildInlineSparklineSvgPoints([42])
  assert.equal(single.coords.length, 1)
  assert.equal(single.points.includes('NaN'), false)

  const empty = buildInlineSparklineSvgPoints([null, undefined])
  assert.equal(empty.coords.length, 0)
  assert.equal(empty.points, '')
})

test('19. zenithWorkbenchTools.ts contains zero eval() or new Function() dynamic code execution', () => {
  const src = readSrc('utils/zenithWorkbenchTools.ts')
  assert.equal(/\beval\s*\(/.test(src), false, 'eval() is strictly forbidden')
  assert.equal(/\bnew\s+Function\b/.test(src), false, 'new Function() is strictly forbidden')
})

// ==================== 20~28: Route, 6-Tab Hub, DataQuery < 2,800L, Static Imports & Copy Policy ====================

test('20. /zenith-gov-hub route is statically wired into router, permissions, and Layout sidebar + breadcrumb + Ctrl+K', () => {
  const permKeys = getAllTabKeys()
  assert.ok(permKeys.includes('/zenith-gov-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.DBA.paths.includes('/zenith-gov-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.DEV_LEAD.paths.includes('/zenith-gov-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.AUDITOR.paths.includes('/zenith-gov-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.OPS.paths.includes('/zenith-gov-hub'))

  const routerSrc = readSrc('router/index.ts')
  assert.ok(routerSrc.includes("import ZenithOpsAndPolicyHub from '../views/ZenithOpsAndPolicyHub.vue'"))
  assert.ok(routerSrc.includes("path: 'zenith-gov-hub'"))
  assert.ok(routerSrc.includes('component: ZenithOpsAndPolicyHub'))

  const layoutSrc = readSrc('views/Layout.vue')
  assert.ok(layoutSrc.includes('index="/zenith-gov-hub"'))
  assert.ok(layoutSrc.includes("'/zenith-gov-hub':"))
  assert.ok(layoutSrc.includes("path: '/zenith-gov-hub'"))
})

test('21. ZenithOpsAndPolicyHub.vue wires all 6 enterprise tabs and /api/v1/zenith-gov/** endpoints', () => {
  const src = readSrc('views/ZenithOpsAndPolicyHub.vue')
  const requiredEndpoints = [
    '/api/v1/zenith-gov/plan-baselines',
    '/api/v1/zenith-gov/plan-baselines/check',
    '/pin-hint',
    '/api/v1/zenith-gov/replication/topology',
    '/api/v1/zenith-gov/jit/grants',
    '/approve',
    '/reject',
    '/revoke',
    '/transcript',
    '/api/v1/zenith-gov/change-calendar',
    '/api/v1/zenith-gov/policy-dsl/rules',
    '/api/v1/zenith-gov/policy-dsl/evaluate',
    '/api/v1/zenith-gov/policy-dsl/sandbox-test',
    '/api/v1/zenith-gov/rls/policies',
    '/api/v1/zenith-gov/rls/simulate',
    '/api/v1/zenith-gov/rollback-snapshots',
    '/create-restore-ticket'
  ]
  for (const ep of requiredEndpoints) {
    assert.ok(src.includes(ep), `ZenithOpsAndPolicyHub.vue missing endpoint ${ep}`)
  }
  for (const tabName of ['plan-regression', 'replication', 'jit-access', 'change-calendar', 'policy-dsl', 'rls-rollback']) {
    assert.ok(src.includes(`name="${tabName}"`), `ZenithOpsAndPolicyHub.vue missing tab ${tabName}`)
  }
  for (const dslKind of [
    'TABLE_REQUIRED_COLUMNS',
    'MAX_INDEX_COUNT',
    'MAX_VARCHAR_LEN',
    'MAX_IN_ITEMS',
    'NAMING_REGEX',
    'FORBIDDEN_AST_CLAUSE',
    'REQUIRE_COMMENT'
  ]) {
    assert.ok(src.includes(dslKind), `ZenithOpsAndPolicyHub.vue missing DSL kind ${dslKind}`)
  }
})

test('22. DataQuery.vue remains strictly under 2,800 lines and integrates all new query components and shortcuts', () => {
  const dqLines = countLines('views/DataQuery.vue')
  assert.ok(dqLines < 2800, `Expected DataQuery.vue < 2,800 lines, got ${dqLines}`)

  const dqSrc = readSrc('views/DataQuery.vue')
  assert.ok(dqSrc.includes('WebJsonTreeEditorDrawer'))
  assert.ok(dqSrc.includes('WebLiveTableTailBar'))
  assert.ok(dqSrc.includes('WebSqlOutlineAndQuickDoc'))
  assert.ok(dqSrc.includes("e.key === '7'"))
  assert.ok(dqSrc.includes("e.key.toLowerCase() === 'q'"))
})

test('23. WebVirtualResultGrid.vue statically wires WebTransposedGridPanel, 12 extractors, heatmap, data bar, sparklines, and JSON tree trigger', () => {
  const src = readSrc('components/query/WebVirtualResultGrid.vue')
  assert.ok(src.includes("import WebTransposedGridPanel from './WebTransposedGridPanel.vue'"))
  assert.ok(src.includes('CUSTOM_DATA_EXTRACTOR_SPECS'))
  assert.ok(src.includes('extractDataWithFormat'))
  assert.ok(src.includes('computeColumnHeatmapStyle'))
  assert.ok(src.includes('computeCellDataBarPct'))
  assert.ok(src.includes('buildInlineSparklineSvgPoints'))
  assert.ok(src.includes('open-json-tree'))
})

test('24. All 4 new query sub-components wire pure zenithWorkbenchTools helpers and required UI features', () => {
  const transposeSrc = readSrc('components/query/WebTransposedGridPanel.vue')
  assert.ok(transposeSrc.includes('transposeResultGrid'))
  assert.ok(transposeSrc.includes('extractDataWithFormat'))
  assert.ok(transposeSrc.includes('仅看差异字段'))

  const jsonTreeSrc = readSrc('components/query/WebJsonTreeEditorDrawer.vue')
  assert.ok(jsonTreeSrc.includes('parseJsonToTreeNodes'))
  assert.ok(jsonTreeSrc.includes('buildSurgicalJsonUpdateSql'))
  assert.ok(jsonTreeSrc.includes('JSON_SET'))
  assert.ok(jsonTreeSrc.includes('jsonb_set'))

  const tailSrc = readSrc('components/query/WebLiveTableTailBar.vue')
  assert.ok(tailSrc.includes('Live Table Tail'))
  assert.ok(tailSrc.includes('buildInlineSparklineSvgPoints'))
  assert.ok(tailSrc.includes('暂停流'))

  const outlineSrc = readSrc('components/query/WebSqlOutlineAndQuickDoc.vue')
  assert.ok(outlineSrc.includes('buildSqlStructureOutline'))
  assert.ok(outlineSrc.includes('extractIsolatedCteExecutionSql'))
  assert.ok(outlineSrc.includes('Alt+7'))
  assert.ok(outlineSrc.includes('Ctrl+Q'))
})

test('25. MonacoSqlEditor.vue registers Alt+7 outline, Ctrl+Q quick doc, jumpToLine, and getWordAtCursor', () => {
  const src = readSrc('components/MonacoSqlEditor.vue')
  assert.ok(src.includes('KeyCode.Digit7'))
  assert.ok(src.includes('KeyCode.KeyQ'))
  assert.ok(src.includes('jumpToLine'))
  assert.ok(src.includes('getWordAtCursor'))
})

test('26. 100% static synchronous imports across all new and modified files (zero defineAsyncComponent / dynamic import)', () => {
  const files = [
    'views/ZenithOpsAndPolicyHub.vue',
    'views/DataQuery.vue',
    'components/MonacoSqlEditor.vue',
    'components/query/WebVirtualResultGrid.vue',
    'components/query/WebTransposedGridPanel.vue',
    'components/query/WebJsonTreeEditorDrawer.vue',
    'components/query/WebLiveTableTailBar.vue',
    'components/query/WebSqlOutlineAndQuickDoc.vue',
    'components/query/DataQueryQuickModals.vue'
  ]
  for (const rel of files) {
    const src = readSrc(rel)
    assert.equal(src.includes('defineAsyncComponent'), false, `defineAsyncComponent forbidden in ${rel}`)
    assert.equal(/\bimport\s*\(/.test(src), false, `dynamic import() forbidden in ${rel}`)
  }
})

test('27. Zero inline if (...) template event handlers across all new and modified Vue SFCs', () => {
  const files = [
    'views/ZenithOpsAndPolicyHub.vue',
    'views/DataQuery.vue',
    'views/Layout.vue',
    'components/MonacoSqlEditor.vue',
    'components/query/WebVirtualResultGrid.vue',
    'components/query/WebTransposedGridPanel.vue',
    'components/query/WebJsonTreeEditorDrawer.vue',
    'components/query/WebLiveTableTailBar.vue',
    'components/query/WebSqlOutlineAndQuickDoc.vue',
    'components/query/DataQueryQuickModals.vue'
  ]
  const inlineIfEventRe = /@[a-zA-Z0-9._:-]+\s*=\s*"[^"]*\bif\s*\(/
  for (const rel of files) {
    const src = readSrc(rel)
    const tpl = /<template>([\s\S]*?)<\/template>/.exec(src)
    assert.ok(tpl, `missing <template> in ${rel}`)
    assert.equal(inlineIfEventRe.test(tpl[1]), false, `inline if(...) event handler in ${rel}`)
  }
})

test('28. Zero forbidden tech-stack or GitHub words in user-facing templates and pure tool metadata', () => {
  const files = [
    'views/ZenithOpsAndPolicyHub.vue',
    'views/DataQuery.vue',
    'views/Layout.vue',
    'components/query/WebVirtualResultGrid.vue',
    'components/query/WebTransposedGridPanel.vue',
    'components/query/WebJsonTreeEditorDrawer.vue',
    'components/query/WebLiveTableTailBar.vue',
    'components/query/WebSqlOutlineAndQuickDoc.vue',
    'components/query/DataQueryQuickModals.vue',
    'utils/zenithWorkbenchTools.ts'
  ]
  const forbiddenUiRe =
    /\b(?:Tauri|Vue\s*3|React\s*1[89]|Flutter|Electron|ArkTS|ArkWeb|Spring\s*Boot|CodeMirror|Monaco\s*Editor|ECharts|SQLCipher|WebView2|WKWebView|WebCrypto|WebAssembly|Tailwind\s*CSS|Chromium|GitHub|Rust\s*\+|纯\s*Rust)\b/i

  for (const rel of files) {
    const src = readSrc(rel)
    const target = rel.endsWith('.vue')
      ? (/<template>([\s\S]*?)<\/template>/.exec(src)?.[1] || '')
      : src
    assert.equal(forbiddenUiRe.test(target), false, `forbidden tech-stack or GitHub copy found in ${rel}`)
  }
})
