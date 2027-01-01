import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  buildSideBySideDdlDiff,
  computeWebDataProfile,
  expandWebPostfixAtOffset,
  extractSqlNamedParams,
  extractWebExecutableRanges,
  generateReverseRollbackDdl,
  groupSchemaCompareObjects,
  matchWebPostfixSuggestions,
  mergeOrmLogToSql,
  parseWebExplainVisualPlan,
  renderParameterizedSqlPreview
} from '../src/utils/webSqlIntel.ts'

const SRC_ROOT = resolve(process.cwd(), 'src')
const readSrc = (relPath: string) => readFileSync(resolve(SRC_ROOT, relPath), 'utf8')

test('1. extractWebExecutableRanges orders nested subqueries innermost to outermost', () => {
  const sql = `SELECT * FROM (
  SELECT user_id, SUM(amount) AS total
  FROM (SELECT user_id, amount FROM orders WHERE status = 'PAID') inner_o
  GROUP BY user_id
) agg WHERE agg.total > 100;`
  const innerPos = sql.indexOf("status = 'PAID'")
  const ranges = extractWebExecutableRanges(sql, innerPos)

  assert.equal(ranges.length, 3)
  assert.equal(ranges[0].kind, 'inner_subquery')
  assert.ok(ranges[0].sql.includes("FROM orders WHERE status = 'PAID'"))
  assert.equal(ranges[1].kind, 'inner_subquery')
  assert.ok(ranges[1].sql.includes('GROUP BY user_id'))
  assert.equal(ranges[2].kind, 'top_statement')
  assert.ok(ranges[2].sql.includes('WHERE agg.total > 100'))
})

test('2. extractWebExecutableRanges resolves transitive CTE dependencies and recursive CTEs', () => {
  const sql = `WITH base_orders AS (
  SELECT id, user_id, amount FROM orders WHERE amount > 0
),
vip_summary AS (
  SELECT user_id, SUM(amount) AS total_amt FROM base_orders GROUP BY user_id
)
SELECT * FROM vip_summary ORDER BY total_amt DESC;`
  const cteCursor = sql.indexOf('SUM(amount)')
  const ranges = extractWebExecutableRanges(sql, cteCursor)

  const cteRange = ranges.find((r) => r.kind === 'cte_body')
  assert.ok(cteRange, 'should find enclosing cte_body')
  assert.ok(cteRange.sql.startsWith('WITH base_orders AS ('), 'should prepend transitive dependency CTE')
  assert.ok(cteRange.sql.includes('FROM base_orders GROUP BY user_id'))

  const recursiveSql = `WITH RECURSIVE org_tree AS (
  SELECT id, parent_id FROM org WHERE parent_id IS NULL
  UNION ALL
  SELECT o.id, o.parent_id FROM org o JOIN org_tree t ON o.parent_id = t.id
)
SELECT * FROM org_tree;`
  const recRanges = extractWebExecutableRanges(recursiveSql, recursiveSql.indexOf('UNION ALL'))
  const recCte = recRanges.find((r) => r.kind === 'cte_body')
  assert.ok(recCte)
  assert.ok(recCte.sql.includes('WITH RECURSIVE org_tree AS'))
  assert.ok(recCte.sql.includes('SELECT * FROM org_tree'))
})

test('3. extractWebExecutableRanges splits multi-statement scripts and ignores semicolons in strings/comments', () => {
  const sql = `-- comment ; ignored
SELECT ';' AS semi_val FROM dual;
SELECT * FROM orders WHERE note = 'a;b' LIMIT 10;`
  const ranges = extractWebExecutableRanges(sql, sql.indexOf("note = 'a;b'"))
  assert.equal(ranges.length, 2)
  assert.equal(ranges[0].kind, 'top_statement')
  assert.ok(ranges[0].sql.includes("WHERE note = 'a;b'"))
  assert.equal(ranges[1].kind, 'full_script')
})

test('4. expandWebPostfixAtOffset expands .sel, .cnt, .nn, .desc, .grp and qualified columns', () => {
  const sel = expandWebPostfixAtOffset('orders.sel', 'orders.sel'.length)
  assert.ok(sel)
  assert.equal(sel.newText, 'SELECT * FROM orders LIMIT 100;')

  const cnt = expandWebPostfixAtOffset('shop.orders.cnt', 'shop.orders.cnt'.length)
  assert.ok(cnt)
  assert.equal(cnt.newText, 'SELECT COUNT(*) AS total_cnt FROM shop.orders;')

  const nn = expandWebPostfixAtOffset('SELECT * FROM users u WHERE u.email.nn', 'SELECT * FROM users u WHERE u.email.nn'.length)
  assert.ok(nn)
  assert.equal(nn.newText, 'SELECT * FROM users u WHERE u.email IS NOT NULL')

  const desc = expandWebPostfixAtOffset('created_at.desc', 'created_at.desc'.length)
  assert.ok(desc)
  assert.equal(desc.newText, 'ORDER BY created_at DESC')

  const grp = expandWebPostfixAtOffset('status.grp', 'status.grp'.length)
  assert.ok(grp)
  assert.equal(grp.newText, 'GROUP BY status')

  assert.equal(expandWebPostfixAtOffset('orders.unknown', 'orders.unknown'.length), null)
})

test('5. matchWebPostfixSuggestions filters postfix candidates by typed prefix', () => {
  const allHits = matchWebPostfixSuggestions('orders.')
  assert.ok(allHits.length >= 5)
  const narrowHits = matchWebPostfixSuggestions('orders.se')
  assert.equal(narrowHits.length, 1)
  assert.equal(narrowHits[0].template.suffix, '.sel')
  assert.equal(narrowHits[0].expanded, 'SELECT * FROM orders LIMIT 100;')
})

test('6. mergeOrmLogToSql merges MyBatis Preparing + Parameters with escaping, numbers, and null', () => {
  const log = `2027-01-01 10:00:01 DEBUG OrderMapper - ==>  Preparing: SELECT * FROM orders WHERE user_id = ? AND buyer = ? AND remark = ? AND created_at >= ? AND tag <> '?'
2027-01-01 10:00:01 DEBUG OrderMapper - ==> Parameters: 10086(Long), O'Brien(String), null, 2027-01-01 00:00:00(Timestamp)`

  const res = mergeOrmLogToSql(log)
  assert.equal(res.success, true)
  assert.equal(res.dialectHint, 'MyBatis')
  assert.equal(res.paramCount, 4)
  assert.equal(res.unfilledPlaceholders, 0)
  assert.ok(res.mergedSql.includes('user_id = 10086'))
  assert.ok(res.mergedSql.includes("buyer = 'O''Brien'"))
  assert.ok(res.mergedSql.includes('remark = NULL'))
  assert.ok(res.mergedSql.includes("created_at >= '2027-01-01 00:00:00'"))
  assert.ok(res.mergedSql.includes("tag <> '?'"), 'question mark inside string literal must not be replaced')
})

test('7. mergeOrmLogToSql merges Hibernate SQL and binding parameter entries', () => {
  const log = `Hibernate: select u.id, u.email from sys_user u where u.tenant_id=? and u.status=? and u.deleted=?
2027-01-01 11:20:00 TRACE BasicBinder - binding parameter [1] as [BIGINT] - [42]
2027-01-01 11:20:00 TRACE BasicBinder - binding parameter [2] as [VARCHAR] - [ACTIVE]
2027-01-01 11:20:00 TRACE BasicBinder - binding parameter [3] as [BOOLEAN] - [false]`

  const res = mergeOrmLogToSql(log)
  assert.equal(res.success, true)
  assert.equal(res.dialectHint, 'Hibernate')
  assert.equal(res.paramCount, 3)
  assert.ok(res.mergedSql.includes('u.tenant_id=42'))
  assert.ok(res.mergedSql.includes("u.status='ACTIVE'"))
  assert.ok(res.mergedSql.includes('u.deleted=FALSE'))
})

test('8. computeWebDataProfile computes null%, distinct%, percentiles, histogram, and quality flags', () => {
  const cols = ['id', 'amount', 'status', 'remark']
  const rows = [
    { id: 1, amount: 10, status: 'PAID', remark: null },
    { id: 2, amount: 20, status: 'PAID', remark: null },
    { id: 3, amount: 30, status: 'PAID', remark: 'vip' },
    { id: 4, amount: 40, status: 'PAID', remark: null },
    { id: 5, amount: 100, status: 'PAID', remark: 'ok' }
  ]
  const report = computeWebDataProfile(cols, rows, 'orders')
  assert.equal(report.sampledRows, 5)
  assert.equal(report.columnCount, 4)

  const idCol = report.columns.find((c) => c.columnName === 'id')!
  assert.equal(idCol.distinctPct, 100)
  assert.ok(idCol.qualityFlags.includes('全唯一/疑似键'))

  const amtCol = report.columns.find((c) => c.columnName === 'amount')!
  assert.equal(amtCol.inferredType, 'number')
  assert.equal(amtCol.minValue, '10')
  assert.equal(amtCol.maxValue, '100')
  assert.equal(amtCol.avgValue, 40)
  assert.equal(amtCol.p50Value, 30)

  const statusCol = report.columns.find((c) => c.columnName === 'status')!
  assert.ok(statusCol.qualityFlags.includes('单值常量列'))
  assert.equal(statusCol.topValues[0].value, 'PAID')
  assert.equal(statusCol.topValues[0].count, 5)

  const remarkCol = report.columns.find((c) => c.columnName === 'remark')!
  assert.equal(remarkCol.nullCount, 3)
  assert.equal(remarkCol.nullPct, 60)
  assert.ok(remarkCol.qualityFlags.includes('高空值率'))
})

test('9. parseWebExplainVisualPlan builds MySQL operator tree, flame bars, and full-scan warnings', () => {
  const explain = {
    sql: 'SELECT * FROM orders o JOIN users u ON o.user_id = u.id ORDER BY o.created_at DESC',
    columns: ['id', 'select_type', 'table', 'type', 'key', 'rows', 'filtered', 'Extra'],
    rows: [
      { id: 1, select_type: 'SIMPLE', table: 'o', type: 'ALL', key: 'NULL', rows: 120000, filtered: 10, Extra: 'Using filesort' },
      { id: 1, select_type: 'SIMPLE', table: 'u', type: 'eq_ref', key: 'PRIMARY', rows: 1, filtered: 100, Extra: '' }
    ]
  }
  const plan = parseWebExplainVisualPlan(explain)
  assert.equal(plan.nodes.length, 2)
  assert.equal(plan.edges.length, 1)
  assert.equal(plan.bottleneckNodeId, 'n_1')
  assert.equal(plan.nodes[0].isBottleneck, true)
  assert.ok(plan.warnings.some((w) => w.includes('全表扫描')))
  assert.ok(plan.warnings.some((w) => w.includes('Using filesort')))
  assert.ok(plan.flameBars[0].pct > plan.flameBars[1].pct)
  assert.ok(plan.healthScore < 70)
})

test('10. parseWebExplainVisualPlan parses PostgreSQL QUERY PLAN and flags >=10x row skew', () => {
  const pgExplain = {
    columns: ['QUERY PLAN'],
    rows: [
      { 'QUERY PLAN': 'Sort  (cost=980.00..1010.00 rows=50 width=64) (actual time=12.1..14.8 rows=5000 loops=1)' },
      { 'QUERY PLAN': '  ->  Seq Scan on orders  (cost=0.00..820.00 rows=50 width=64) (actual time=0.02..8.4 rows=5000 loops=1)' }
    ]
  }
  const plan = parseWebExplainVisualPlan(pgExplain)
  assert.equal(plan.nodes.length, 2)
  assert.equal(plan.nodes[1].parentId, plan.nodes[0].id)
  assert.equal(plan.nodes[1].skewRatio, 100)
  assert.ok(plan.warnings.some((w) => w.includes('Seq Scan')))
  assert.ok(plan.warnings.some((w) => w.includes('偏差')))
})

test('11. extractSqlNamedParams and renderParameterizedSqlPreview ignore PG casts and strings', () => {
  const sql = "SELECT id::text, amount FROM orders WHERE user_id = :user_id AND status = :status AND note <> ':literal_not_param'"
  const params = extractSqlNamedParams(sql)
  assert.deepEqual(
    params.map((p) => p.name),
    ['user_id', 'status']
  )
  assert.equal(params[0].type, 'number')
  assert.equal(params[1].type, 'string')

  const rendered = renderParameterizedSqlPreview(sql, { user_id: '9001', status: 'PAID' }, params)
  assert.ok(rendered.includes('user_id = 9001'))
  assert.ok(rendered.includes("status = 'PAID'"))
  assert.ok(rendered.includes('id::text'))
})

test('12. groupSchemaCompareObjects, generateReverseRollbackDdl, and buildSideBySideDdlDiff handle full dimensions', () => {
  const compareResp = {
    tables: [
      {
        table: 'orders',
        type: 'MODIFIED',
        changes: ['新增字段 trace_id', '新增索引 idx_orders_trace (trace_id)', '表字符集变更 utf8 -> utf8mb4'],
        ddl: [
          'ALTER TABLE orders ADD COLUMN trace_id VARCHAR(64)',
          'ALTER TABLE orders ADD INDEX idx_orders_trace (trace_id)',
          'ALTER TABLE orders CONVERT TO CHARACTER SET utf8mb4'
        ]
      }
    ],
    views: [{ name: 'v_paid_orders', type: 'ADDED', changes: ['目标库缺少视图'], ddl: ['CREATE VIEW v_paid_orders AS SELECT * FROM orders'] }],
    functions: [{ name: 'fn_calc_fee', type: 'ADDED', changes: ['新增函数'], ddl: ['CREATE FUNCTION fn_calc_fee() RETURNS INT RETURN 1'] }],
    procedures: [{ name: 'sp_close_order', type: 'ADDED', changes: ['新增存储过程'], ddl: ['CREATE PROCEDURE sp_close_order() BEGIN END'] }],
    triggers: [{ name: 'trg_orders_audit', type: 'ADDED', changes: ['新增触发器'], ddl: ['CREATE TRIGGER trg_orders_audit AFTER INSERT ON orders FOR EACH ROW BEGIN END'] }]
  }

  const objects = groupSchemaCompareObjects(compareResp)
  const kinds = new Set(objects.map((o) => o.objectType))
  for (const k of ['TABLE', 'VIEW', 'FUNCTION', 'PROCEDURE', 'TRIGGER', 'INDEX', 'CHARSET'] as const) {
    assert.ok(kinds.has(k), `missing schema compare object kind: ${k}`)
  }

  const rollback = generateReverseRollbackDdl([
    'CREATE TABLE t_demo (id BIGINT PRIMARY KEY);',
    'ALTER TABLE orders ADD COLUMN trace_id VARCHAR(64);',
    'ALTER TABLE orders ADD INDEX idx_orders_trace (trace_id);',
    'CREATE VIEW v_paid_orders AS SELECT 1;'
  ])
  assert.ok(rollback.includes('DROP TABLE IF EXISTS t_demo;'))
  assert.ok(rollback.includes('ALTER TABLE orders DROP COLUMN trace_id;'))
  assert.ok(rollback.includes('ALTER TABLE orders DROP INDEX idx_orders_trace;'))
  assert.ok(rollback.includes('DROP VIEW IF EXISTS v_paid_orders;'))

  const sideDiff = buildSideBySideDdlDiff('line1\nold_col INT\nline3', 'line1\nnew_col BIGINT\nline3')
  assert.equal(sideDiff.addedCount, 1)
  assert.equal(sideDiff.removedCount, 1)
  assert.equal(sideDiff.rows[1].leftType, 'REMOVED')
  assert.equal(sideDiff.rows[1].rightType, 'ADDED')
})

test('13. EnterpriseOpsHub.vue wires all 5 tabs and agreed backend REST endpoints', () => {
  const src = readSrc('views/EnterpriseOpsHub.vue')
  for (const endpoint of [
    '/v1/power-ops/flashback/preview',
    '/v1/power-ops/flashback/create-ticket',
    '/v1/power-ops/sensitive-discovery/scan',
    '/v1/power-ops/sensitive-discovery/findings',
    '/v1/power-ops/sensitive-discovery/apply-rules',
    '/v1/power-ops/partition-policies',
    '/v1/inspection/generate',
    '/v1/inspection/reports',
    '/export-html',
    '/v1/release/topology',
    '/v1/asset/overview',
    '/v1/asset/lineage',
    '/v1/power-ops/migration-assess'
  ]) {
    assert.ok(src.includes(endpoint), `EnterpriseOpsHub.vue missing endpoint ${endpoint}`)
  }
})

test('14. /enterprise-ops route is wired into router, Layout sidebar + Ctrl+K, and permissions', () => {
  const routerSrc = readSrc('router/index.ts')
  const layoutSrc = readSrc('views/Layout.vue')
  const permSrc = readSrc('utils/permissions.ts')

  assert.ok(routerSrc.includes("path: 'enterprise-ops'") && routerSrc.includes('EnterpriseOpsHub.vue'))
  assert.ok(layoutSrc.includes('index="/enterprise-ops"') && layoutSrc.includes("path: '/enterprise-ops'"))
  assert.ok(permSrc.includes("id: '/enterprise-ops'"))
})

test('15. DataQuery, WebQueryPowerDrawers, and DataQueryExplainDialog wire all SQL power features', () => {
  const dqSrc = readSrc('views/DataQuery.vue')
  const drawerSrc = readSrc('components/query/WebQueryPowerDrawers.vue')
  const explainSrc = readSrc('components/DataQueryExplainDialog.vue')

  assert.ok(dqSrc.includes('WebQueryPowerDrawers'))
  assert.ok(dqSrc.includes('extractWebExecutableRanges'))
  assert.ok(dqSrc.includes('route.query.permalink'))
  assert.ok(dqSrc.includes('handleExpandPostfixAtCursor'))

  assert.ok(drawerSrc.includes('/v1/power-ops/federated-query/execute'))
  assert.ok(drawerSrc.includes('/v1/team-queries/list'))
  assert.ok(drawerSrc.includes('/v1/team-queries/save'))
  assert.ok(drawerSrc.includes('/v1/team-queries/permalink/'))
  assert.ok(drawerSrc.includes('/v1/power-ops/data-profile'))
  assert.ok(drawerSrc.includes('computeWebDataProfile'))
  assert.ok(drawerSrc.includes('mergeOrmLogToSql'))

  assert.ok(explainSrc.includes('parseWebExplainVisualPlan'))
  assert.ok(explainSrc.includes('图形化算子拓扑树'))
  assert.ok(explainSrc.includes('火焰图'))
})

test('16. SessionManage.vue and SchemaCompare.vue wire blocking tree, deadlock replay, and rollback prefill', () => {
  const sessSrc = readSrc('views/SessionManage.vue')
  const cmpSrc = readSrc('views/SchemaCompare.vue')
  const prefillSrc = readSrc('utils/ticketPrefill.ts')

  assert.ok(sessSrc.includes('/v1/power-ops/blocking-tree'))
  assert.ok(sessSrc.includes('ROOT BLOCKER'))
  assert.ok(sessSrc.includes('deadlockCycles'))

  assert.ok(cmpSrc.includes('groupSchemaCompareObjects'))
  assert.ok(cmpSrc.includes('buildSideBySideDdlDiff'))
  assert.ok(cmpSrc.includes('generateReverseRollbackDdl'))
  assert.ok(cmpSrc.includes('rollbackSqlText: effectiveRollbackScript.value'))
  assert.ok(prefillSrc.includes('rollbackSqlText?: string'))
})

test('17. BatchRelease, SchemaDrift, GitOps, OnlineDDL, and Flashback ticket cards wire all P6 contracts', () => {
  const batchSrc = readSrc('views/BatchRelease.vue')
  const driftSrc = readSrc('components/SchemaDriftPanel.vue')
  const gitopsSrc = readSrc('components/GitOpsConfigPanel.vue')
  const execSrc = readSrc('components/ExecutionProgressPanel.vue')
  const ddlCardSrc = readSrc('components/ticket/TicketOnlineDdlControlCard.vue')
  const fbCardSrc = readSrc('components/ticket/TicketFlashbackQuickCard.vue')
  const tdSrc = readSrc('views/TicketDetail.vue')
  const ctSrc = readSrc('views/CreateTicket.vue')

  assert.ok(batchSrc.includes('/precheck-stage'))
  assert.ok(batchSrc.includes('DEV') && batchSrc.includes('GRAY') && batchSrc.includes('PROD'))
  assert.ok(batchSrc.includes('maxConcurrency') && batchSrc.includes('failureThresholdPct'))

  assert.ok(driftSrc.includes('AUTHORIZED_TICKET'))
  assert.ok(driftSrc.includes('合法工单变更') && driftSrc.includes('计划外私改漂移'))
  assert.ok(driftSrc.includes('/accept-current'))
  assert.ok(driftSrc.includes('/create-repair-ticket'))

  assert.ok(gitopsSrc.includes('cli/pacer_sql_review_ci.py'))
  assert.ok(gitopsSrc.includes('/api/v1/openapi/sql-review-ci'))
  assert.ok(gitopsSrc.includes('autoReviewPr'))

  assert.ok(ddlCardSrc.includes('/v1/online-ddl/precheck'))
  assert.ok(ddlCardSrc.includes('/throttle'))
  assert.ok(ddlCardSrc.includes('/pause'))
  assert.ok(ddlCardSrc.includes('/resume'))
  assert.ok(ddlCardSrc.includes('/approve-cutover'))

  assert.ok(execSrc.includes('TicketOnlineDdlControlCard'))
  assert.ok(tdSrc.includes('TicketOnlineDdlControlCard') && tdSrc.includes('TicketFlashbackQuickCard'))
  assert.ok(ctSrc.includes('TicketFlashbackQuickCard') && ctSrc.includes('p.rollbackSqlText'))
  assert.ok(fbCardSrc.includes('/enterprise-ops'))
})

test('18. All new and modified Vue SFC templates contain zero inline if (...) event expressions', () => {
  const filesToCheck = [
    'views/EnterpriseOpsHub.vue',
    'views/DataQuery.vue',
    'views/SessionManage.vue',
    'views/SchemaCompare.vue',
    'views/BatchRelease.vue',
    'views/TicketDetail.vue',
    'views/CreateTicket.vue',
    'components/DataQueryExplainDialog.vue',
    'components/query/WebQueryPowerDrawers.vue',
    'components/SchemaDriftPanel.vue',
    'components/GitOpsConfigPanel.vue',
    'components/ExecutionProgressPanel.vue',
    'components/ticket/TicketOnlineDdlControlCard.vue',
    'components/ticket/TicketFlashbackQuickCard.vue'
  ]

  const inlineIfEventRe = /@[a-zA-Z0-9._:-]+\s*=\s*"[^"]*\bif\s*\(/
  for (const rel of filesToCheck) {
    const content = readSrc(rel)
    const tplMatch = /<template>([\s\S]*?)<\/template>/.exec(content)
    assert.ok(tplMatch, `missing <template> in ${rel}`)
    assert.equal(
      inlineIfEventRe.test(tplMatch[1]),
      false,
      `Found forbidden inline if (...) in template event handler of ${rel}`
    )
  }
})
