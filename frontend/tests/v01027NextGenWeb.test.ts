import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  buildColumnLineageSvgLayout,
  buildCurlInvokeSnippet,
  categorizeDbParam,
  classifyParamDiffEntries,
  computeInlineSqlDiff,
  computeSplitPaneSizes,
  evaluateParamBaselineRule,
  extractLocalColumnLineageFromSql,
  extractSqlFromAiResponse,
  formatOpenApiSpecSummary,
  normalizeSplitMode,
  parseAlterColumnImpactLocal,
  parseMigrationScriptMeta,
  resolveMaskLevelMeta
} from '../src/utils/nextGenGovernanceTools.ts'
import { getAllTabKeys, PRESET_PERMISSION_PACKAGES } from '../src/utils/permissions.ts'

const SRC_ROOT = resolve(process.cwd(), 'src')
const readSrc = (relPath: string) => readFileSync(resolve(SRC_ROOT, relPath), 'utf8')
const countLines = (relPath: string) => readSrc(relPath).split(/\r?\n/).length

// ==================== 1~5: 内联 AI SQL 改写 Diff 与抽取测试 ====================

test('1. computeInlineSqlDiff computes LCS additions, removals, unchanged context, and line numbers', () => {
  const before = [
    'SELECT *',
    'FROM orders',
    'WHERE YEAR(created_at) = 2026',
    'ORDER BY id DESC;'
  ].join('\n')

  const after = [
    'SELECT id, order_no, amount',
    'FROM orders',
    "WHERE created_at >= '2026-01-01' AND created_at < '2027-01-01'",
    'ORDER BY id DESC',
    'LIMIT 100;'
  ].join('\n')

  const diff = computeInlineSqlDiff(before, after)
  assert.equal(diff.hasChanges, true)
  assert.equal(diff.unchangedCount, 1)
  assert.equal(diff.removedCount, 3)
  assert.equal(diff.addedCount, 4)

  const sameLine = diff.lines.find((l) => l.kind === 'SAME')
  assert.ok(sameLine)
  assert.equal(sameLine.text, 'FROM orders')
  assert.equal(sameLine.oldLineNo, 2)
  assert.equal(sameLine.newLineNo, 2)
})

test('2. computeInlineSqlDiff reports hasChanges=false for identical SQL and handles CRLF cleanly', () => {
  const diff = computeInlineSqlDiff('SELECT 1;\r\nSELECT 2;', 'SELECT 1;\nSELECT 2;')
  assert.equal(diff.hasChanges, false)
  assert.equal(diff.addedCount, 0)
  assert.equal(diff.removedCount, 0)
  assert.equal(diff.unchangedCount, 2)

  const empty = computeInlineSqlDiff('', '')
  assert.equal(empty.lines.length, 0)
  assert.equal(empty.hasChanges, false)
})

test('3. extractSqlFromAiResponse extracts fenced SQL blocks, labeled rewrites, and object payloads', () => {
  const fenced = '建议优化如下：\n```sql\nSELECT id FROM orders WHERE status = 1 LIMIT 50;\n```\n可避免全表扫描。'
  assert.equal(extractSqlFromAiResponse(fenced), 'SELECT id FROM orders WHERE status = 1 LIMIT 50;')

  const fromObj = extractSqlFromAiResponse({
    summary: 'index ok',
    rewrittenSql: '```mysql\nSELECT id FROM users WHERE tenant_id = 1;\n```'
  })
  assert.equal(fromObj, 'SELECT id FROM users WHERE tenant_id = 1;')

  const labeled = '优化后 SQL:\nSELECT COUNT(*) FROM orders WHERE amount > 0;'
  assert.equal(extractSqlFromAiResponse(labeled), 'SELECT COUNT(*) FROM orders WHERE amount > 0;')
})

// ==================== 4~9: 字段级血缘 SVG 布局与 ALTER 爆炸半径解析 ====================

test('4. buildColumnLineageSvgLayout creates deduplicated source/target nodes, Bezier paths, and max mask rank', () => {
  const layout = buildColumnLineageSvgLayout([
    {
      sourceTable: 'users',
      sourceColumn: 'buyer_phone',
      targetType: 'VIEW',
      targetName: 'v_order_summary',
      targetColumn: 'contact_phone',
      transformExpr: 'u.buyer_phone',
      inheritedMaskLevel: 'L3'
    },
    {
      sourceTable: 'users',
      sourceColumn: 'buyer_phone',
      targetType: 'REPORT_SUB',
      targetName: 'daily_crm_report',
      targetColumn: 'phone_masked',
      transformExpr: 'u.buyer_phone',
      inheritedMaskLevel: 'L4'
    },
    {
      sourceTable: 'orders',
      sourceColumn: 'amount',
      targetType: 'VIEW',
      targetName: 'v_order_summary',
      targetColumn: 'total_amount',
      transformExpr: 'SUM(o.amount)',
      inheritedMaskLevel: 'NONE'
    }
  ])

  assert.equal(layout.sourceNodes.length, 2)
  assert.equal(layout.targetNodes.length, 3)
  assert.equal(layout.edges.length, 3)

  const phoneSrc = layout.sourceNodes.find((n) => n.columnName === 'buyer_phone')!
  assert.equal(phoneSrc.maskMeta.level, 'L4')
  assert.ok(layout.edges.every((e) => e.pathD.startsWith('M ') && e.pathD.includes(' C ')))
  assert.ok(layout.height >= 190)
})

test('5. buildColumnLineageSvgLayout returns safe empty shell on empty edges', () => {
  const empty = buildColumnLineageSvgLayout([])
  assert.equal(empty.sourceNodes.length, 0)
  assert.equal(empty.targetNodes.length, 0)
  assert.equal(empty.edges.length, 0)
  assert.ok(empty.width >= 640)
})

test('6. resolveMaskLevelMeta assigns distinct colors for L1, L2, L3, L4, and NONE', () => {
  const levels = ['L4', 'L3', 'L2', 'L1', 'NONE']
  const metas = levels.map((lvl) => resolveMaskLevelMeta(lvl))
  assert.deepEqual(metas.map((m) => m.level), levels)
  const strokes = new Set(metas.map((m) => m.stroke))
  assert.equal(strokes.size, 5)
})

test('7. extractLocalColumnLineageFromSql traces CREATE VIEW / JOIN aliases and guesses sensitive columns', () => {
  const sql = `CREATE VIEW v_order_customer AS
    SELECT o.order_no, u.buyer_phone AS contact_phone, u.id_card, SUM(o.amount) AS gmv
    FROM orders o
    JOIN users u ON o.user_id = u.id
    WHERE o.status = 'PAID'`

  const edges = extractLocalColumnLineageFromSql(sql)
  assert.equal(edges.length, 4)
  assert.equal(edges[0].sourceTable, 'orders')
  assert.equal(edges[0].sourceColumn, 'order_no')
  assert.equal(edges[0].targetName, 'v_order_customer')
  assert.equal(edges[0].targetType, 'VIEW')

  const phoneEdge = edges.find((e) => e.sourceColumn === 'buyer_phone')!
  assert.equal(phoneEdge.sourceTable, 'users')
  assert.equal(phoneEdge.targetColumn, 'contact_phone')
  assert.equal(phoneEdge.inheritedMaskLevel, 'L3')

  const idCardEdge = edges.find((e) => e.sourceColumn === 'id_card')!
  assert.equal(idCardEdge.inheritedMaskLevel, 'L4')
})

test('8. extractLocalColumnLineageFromSql parses INSERT INTO target(cols) SELECT source cols', () => {
  const sql = 'INSERT INTO dw_orders(oid, cust_email) SELECT id, email FROM raw_orders;'
  const edges = extractLocalColumnLineageFromSql(sql)
  assert.equal(edges.length, 2)
  assert.equal(edges[0].targetType, 'TABLE')
  assert.equal(edges[0].targetName, 'dw_orders')
  assert.equal(edges[0].targetColumn, 'oid')
  assert.equal(edges[1].sourceColumn, 'email')
  assert.equal(edges[1].targetColumn, 'cust_email')
  assert.equal(edges[1].inheritedMaskLevel, 'L3')
})

test('9. parseAlterColumnImpactLocal extracts DROP, MODIFY, CHANGE, and RENAME COLUMN clauses while ignoring DROP INDEX', () => {
  const ddl = `
    ALTER TABLE shop.users
      DROP COLUMN buyer_phone,
      DROP INDEX idx_users_old,
      MODIFY COLUMN id_card VARCHAR(64) NOT NULL,
      CHANGE COLUMN nick_name display_name VARCHAR(100);
    ALTER TABLE orders RENAME COLUMN remark TO order_note;
  `
  const clauses = parseAlterColumnImpactLocal(ddl)
  assert.equal(clauses.length, 4)
  assert.deepEqual(clauses[0], { tableName: 'users', action: 'DROP_COLUMN', columnName: 'buyer_phone' })
  assert.deepEqual(clauses[1], { tableName: 'users', action: 'MODIFY_COLUMN', columnName: 'id_card' })
  assert.deepEqual(clauses[2], { tableName: 'users', action: 'CHANGE_COLUMN', columnName: 'nick_name', newColumnName: 'display_name' })
  assert.deepEqual(clauses[3], { tableName: 'orders', action: 'RENAME_COLUMN', columnName: 'remark', newColumnName: 'order_note' })
})

// ==================== 10~12: OpenAPI 3.0 格式化与 cURL 片段 ====================

test('10. formatOpenApiSpecSummary parses OpenAPI 3.0 path, HTTP methods, query/body params, and security schemes', () => {
  const spec = {
    openapi: '3.0.3',
    info: { title: '订单只读服务', version: '1.2.0' },
    components: {
      securitySchemes: {
        PacerApiToken: { type: 'apiKey', in: 'header', name: 'X-Pacer-Api-Token' }
      }
    },
    paths: {
      '/api/v1/nextgen-gov/data-apis/invoke/orders-by-status': {
        get: {
          parameters: [
            { name: 'status', in: 'query', required: true, schema: { type: 'string' } }
          ]
        },
        post: {
          requestBody: {
            content: {
              'application/json': {
                schema: {
                  required: ['status'],
                  properties: {
                    status: { type: 'string' },
                    limit_cnt: { type: 'integer' }
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  const summary = formatOpenApiSpecSummary(spec)
  assert.equal(summary.valid, true)
  assert.equal(summary.openapiVersion, '3.0.3')
  assert.equal(summary.title, '订单只读服务')
  assert.deepEqual(summary.methods, ['GET', 'POST'])
  assert.deepEqual(summary.securitySchemes, ['PacerApiToken'])
  assert.equal(summary.parameters.length, 2)
  assert.equal(summary.parameters[0].name, 'status')
  assert.equal(summary.parameters[1].name, 'limit_cnt')
  assert.ok(summary.prettyJson.includes('"openapi": "3.0.3"'))
})

test('11. formatOpenApiSpecSummary gracefully handles malformed JSON string or null', () => {
  const bad = formatOpenApiSpecSummary('{broken json')
  assert.equal(bad.valid, false)
  assert.equal(bad.methods.length, 0)
  assert.equal(formatOpenApiSpecSummary(null).valid, false)
})

test('12. buildCurlInvokeSnippet formats clean POST cURL without leaking tokens', () => {
  const cmd = buildCurlInvokeSnippet('/orders-by-status', { status: 'PAID' }, 'pacer_abc***', 'https://db.example.com/')
  assert.ok(cmd.includes('https://db.example.com/pacer/api/v1/nextgen-gov/data-apis/invoke/orders-by-status'))
  assert.ok(cmd.includes('X-Pacer-Api-Token: pacer_abc***'))
  assert.ok(cmd.includes('"status":"PAID"'))
})

// ==================== 13~16: 内核参数分类、CIS 基线评估与分类统计 ====================

test('13. categorizeDbParam maps MySQL and PostgreSQL kernel parameters into accurate categories', () => {
  assert.equal(categorizeDbParam('local_infile').category, 'SECURITY')
  assert.equal(categorizeDbParam('require_secure_transport').category, 'SECURITY')
  assert.equal(categorizeDbParam('sync_binlog').category, 'DURABILITY_LOG')
  assert.equal(categorizeDbParam('fsync').category, 'DURABILITY_LOG')
  assert.equal(categorizeDbParam('max_connections').category, 'CONCURRENCY_LOCK')
  assert.equal(categorizeDbParam('innodb_buffer_pool_size').category, 'MEMORY_BUFFER')
  assert.equal(categorizeDbParam('shared_buffers').category, 'MEMORY_BUFFER')
  assert.equal(categorizeDbParam('character_set_server').category, 'CHARSET_SQL_MODE')
  assert.equal(categorizeDbParam('hostname').category, 'OTHER')
})

test('14. evaluateParamBaselineRule flags CIS critical/high/warn deviations accurately', () => {
  assert.equal(evaluateParamBaselineRule('local_infile', 'ON').severity, 'CRITICAL')
  assert.equal(evaluateParamBaselineRule('local_infile', 'OFF').severity, 'OK')
  assert.equal(evaluateParamBaselineRule('fsync', 'off').severity, 'CRITICAL')
  assert.equal(evaluateParamBaselineRule('sync_binlog', '0').severity, 'HIGH')
  assert.equal(evaluateParamBaselineRule('sync_binlog', '1').severity, 'OK')
  assert.equal(evaluateParamBaselineRule('innodb_flush_log_at_trx_commit', '2').severity, 'HIGH')
  assert.equal(evaluateParamBaselineRule('character_set_server', 'latin1').severity, 'WARN')
  assert.equal(evaluateParamBaselineRule('character_set_server', 'utf8mb4').severity, 'OK')
  assert.equal(evaluateParamBaselineRule('max_connections', '100').severity, 'WARN')
  assert.equal(evaluateParamBaselineRule('max_connections', '1000').severity, 'OK')
})

test('15. classifyParamDiffEntries computes totals, changedCount, alertCount, criticalCount, and category breakdown', () => {
  const res = classifyParamDiffEntries([
    { name: 'local_infile', sourceValue: 'OFF', targetValue: 'ON' },
    { name: 'sync_binlog', sourceValue: '1', targetValue: '0' },
    { name: 'max_connections', sourceValue: '500', targetValue: '500' },
    { name: 'innodb_buffer_pool_size', sourceValue: '4G', targetValue: '16G' }
  ])

  assert.equal(res.stats.total, 4)
  assert.equal(res.stats.changedCount, 3)
  assert.equal(res.stats.alertCount, 2)
  assert.equal(res.stats.criticalCount, 1)
  assert.equal(res.stats.byCategory.SECURITY, 1)
  assert.equal(res.stats.byCategory.DURABILITY_LOG, 1)
  assert.equal(res.stats.byCategory.CONCURRENCY_LOCK, 1)
  assert.equal(res.stats.byCategory.MEMORY_BUFFER, 1)
})

// ==================== 16~18: 分屏编辑器与 V__/R__/U__ 迁移脚本解析 ====================

test('16. normalizeSplitMode and computeSplitPaneSizes clamp ratios and produce exact CSS grid templates', () => {
  assert.equal(normalizeSplitMode('horizontal'), 'horizontal')
  assert.equal(normalizeSplitMode('vertical'), 'vertical')
  assert.equal(normalizeSplitMode('invalid'), 'none')

  const none = computeSplitPaneSizes('none', 50)
  assert.equal(none.isSplit, false)
  assert.equal(none.gridTemplateColumns, '1fr')

  const horiz = computeSplitPaneSizes('horizontal', 90)
  assert.equal(horiz.isSplit, true)
  assert.equal(horiz.primaryPct, 75)
  assert.equal(horiz.secondaryPct, 25)
  assert.equal(horiz.gridTemplateColumns, '75fr 25fr')

  const vert = computeSplitPaneSizes('vertical', 10)
  assert.equal(vert.isSplit, true)
  assert.equal(vert.primaryPct, 25)
  assert.equal(vert.secondaryPct, 75)
  assert.equal(vert.gridTemplateRows, '25fr 75fr')
})

test('17. parseMigrationScriptMeta recognizes V__, R__, and U__ migration scripts cleanly', () => {
  const v = parseMigrationScriptMeta('V2.3.1__add_trace_column.sql')!
  assert.equal(v.scriptKind, 'VERSIONED')
  assert.equal(v.versionTag, 'V2.3.1')
  assert.equal(v.description, 'add trace column')

  const r = parseMigrationScriptMeta('R__refresh_order_views.sql')!
  assert.equal(r.scriptKind, 'REPEATABLE')
  assert.equal(r.versionTag, 'R__refresh_order_views')

  const u = parseMigrationScriptMeta('U2.3.1__drop_trace_column.sql')!
  assert.equal(u.scriptKind, 'UNDO')
  assert.equal(u.versionTag, 'U2.3.1')

  assert.equal(parseMigrationScriptMeta('random.txt'), null)
})

// ==================== 18~28: 路由、权限、组件接线、瘦身目标与静态导入门禁 ====================

test('18. /data-service-hub route is statically wired into router, Layout sidebar + breadcrumb + Ctrl+K, and permissions', () => {
  const permKeys = getAllTabKeys()
  assert.ok(permKeys.includes('/data-service-hub'), 'permissions tree must include /data-service-hub')
  assert.ok(PRESET_PERMISSION_PACKAGES.DBA.paths.includes('/data-service-hub'))
  assert.ok(PRESET_PERMISSION_PACKAGES.AUDITOR.paths.includes('/data-service-hub'))

  const routerSrc = readSrc('router/index.ts')
  assert.ok(routerSrc.includes("import DataServiceAndLineageHub from '../views/DataServiceAndLineageHub.vue'"))
  assert.ok(routerSrc.includes("path: 'data-service-hub'"))
  assert.ok(routerSrc.includes('component: DataServiceAndLineageHub'))

  const layoutSrc = readSrc('views/Layout.vue')
  assert.ok(layoutSrc.includes('index="/data-service-hub"'))
  assert.ok(layoutSrc.includes("'/data-service-hub':"))
  assert.ok(layoutSrc.includes("path: '/data-service-hub'"))
})

test('19. DataServiceAndLineageHub.vue integrates all 4 governance tabs and /v1/nextgen-gov endpoints', () => {
  const src = readSrc('views/DataServiceAndLineageHub.vue')
  for (const ep of [
    '/v1/nextgen-gov/lineage/analyze-sql',
    '/v1/nextgen-gov/lineage/graph',
    '/v1/nextgen-gov/lineage/impact-radius',
    '/v1/nextgen-gov/data-apis',
    '/rotate-token',
    '/openapi-spec',
    '/v1/nextgen-gov/data-apis/invoke/',
    '/v1/nextgen-gov/db-params/capture',
    '/v1/nextgen-gov/db-params/snapshots',
    '/v1/nextgen-gov/db-params/compare',
    '/v1/nextgen-gov/quality-assertions',
    '/v1/nextgen-gov/quality-assertions/run-suite',
    '/v1/nextgen-gov/subset/export'
  ]) {
    assert.ok(src.includes(ep), `DataServiceAndLineageHub.vue missing endpoint ${ep}`)
  }
  assert.ok(src.includes('buildColumnLineageSvgLayout'))
  assert.ok(src.includes('formatOpenApiSpecSummary'))
  assert.ok(src.includes('classifyParamDiffEntries'))
})

test('20. DataQuery.vue integrates SplitSqlEditorPane, InlineAiDiffWidget (Ctrl+I), LiveCollabRoomBar, and quick SQL Lineage', () => {
  const dqSrc = readSrc('views/DataQuery.vue')
  assert.ok(dqSrc.includes('SplitSqlEditorPane'))
  assert.ok(dqSrc.includes('InlineAiDiffWidget'))
  assert.ok(dqSrc.includes('LiveCollabRoomBar'))
  assert.ok(dqSrc.includes('SQL 字段血缘'))
  assert.ok(dqSrc.includes('/v1/nextgen-gov/lineage/analyze-sql'))
  assert.ok(dqSrc.includes("e.key.toLowerCase() === 'i'"))

  const aiDiffSrc = readSrc('components/query/InlineAiDiffWidget.vue')
  assert.ok(aiDiffSrc.includes('/v1/ai/agent/diagnose'))
  assert.ok(aiDiffSrc.includes('/v1/ai/optimize'))
  assert.ok(aiDiffSrc.includes('采纳改写 (Tab)'))
  assert.ok(aiDiffSrc.includes('放弃 (Esc)'))

  const collabSrc = readSrc('components/query/LiveCollabRoomBar.vue')
  assert.ok(collabSrc.includes('/v1/nextgen-gov/collab-rooms'))
  assert.ok(collabSrc.includes('/sync-state'))
  assert.ok(collabSrc.includes('/execute-shared'))

  const splitSrc = readSrc('components/query/SplitSqlEditorPane.vue')
  assert.ok(splitSrc.includes('computeSplitPaneSizes'))
  assert.ok(splitSrc.includes('表结构 DDL'))
})

test('21. MonacoSqlEditor.vue wires Ctrl+I inline-ai command, cursor-change event, and replaceSelectionOrAll', () => {
  const src = readSrc('components/MonacoSqlEditor.vue')
  assert.ok(src.includes('KeyCode.KeyI'))
  assert.ok(src.includes("emit('inline-ai'"))
  assert.ok(src.includes("emit('cursor-change'"))
  assert.ok(src.includes('replaceSelectionOrAll'))
})

test('22. V15 panels (Notebook, CDC, MigrationLedger, WorkloadReplay, EnterpriseOpsHub) include all v0.10.27 upgrades', () => {
  const nbSrc = readSrc('views/SqlNotebookWorkspace.vue')
  assert.ok(nbSrc.includes('50,000') && nbSrc.includes('isCrossInstanceFederatedCell'))

  const cdcSrc = readSrc('components/ops/CdcPipelinePanel.vue')
  assert.ok(cdcSrc.includes('deletedRowsSynced') && cdcSrc.includes('isContinuousDaemonRunning'))

  const migSrc = readSrc('components/ops/MigrationLedgerPanel.vue')
  assert.ok(migSrc.includes('parseMigrationScriptMeta'))
  assert.ok(migSrc.includes('/v1/platform-parity/migrations/git-webhook'))
  assert.ok(migSrc.includes('/undo-ticket'))
  assert.ok(migSrc.includes('R__') && migSrc.includes('U__'))

  const repSrc = readSrc('components/ops/WorkloadReplayPanel.vue')
  assert.ok(repSrc.includes('10000') || repSrc.includes('10,000'))
  assert.ok(repSrc.includes('timestampPacing'))
  assert.ok(repSrc.includes('fullScanRegressions'))
  assert.ok(repSrc.includes('/status'))

  const opsSrc = readSrc('views/EnterpriseOpsHub.vue')
  assert.ok(opsSrc.includes('useBinaryDumpProtocol'))
  assert.ok(opsSrc.includes('/v1/power-ops/flashback/decode-row-binlog'))
})

test('23. CreateTicket.vue integrates CreateTicketGovernanceGateCard (Blast Radius + Quality Assertions) and slimmed below 3,600 lines', () => {
  const ctLines = countLines('views/CreateTicket.vue')
  assert.ok(ctLines < 3600, `Expected CreateTicket.vue < 3600 lines, got ${ctLines}`)

  const ctSrc = readSrc('views/CreateTicket.vue')
  assert.ok(ctSrc.includes('CreateTicketHeaderAndSteps'))
  assert.ok(ctSrc.includes('CreateTicketGovernanceGateCard'))
  assert.ok(ctSrc.includes('qualityAssertionIds'))

  const gateSrc = readSrc('components/ticket/CreateTicketGovernanceGateCard.vue')
  assert.ok(gateSrc.includes('/v1/nextgen-gov/lineage/impact-radius'))
  assert.ok(gateSrc.includes('/v1/nextgen-gov/quality-assertions'))
})

test('24. TicketDetail.vue and WorkflowDesigner.vue are slimmed below 3,600L and 2,900L via static sub-components', () => {
  const tdLines = countLines('views/TicketDetail.vue')
  const wdLines = countLines('views/WorkflowDesigner.vue')
  assert.ok(tdLines < 3600, `Expected TicketDetail.vue < 3600 lines, got ${tdLines}`)
  assert.ok(wdLines < 2900, `Expected WorkflowDesigner.vue < 2900 lines, got ${wdLines}`)

  assert.ok(readSrc('views/TicketDetail.vue').includes('TicketWorkflowFlowCard'))
  const wdSrc = readSrc('views/WorkflowDesigner.vue')
  assert.ok(wdSrc.includes('WorkflowBpmnPalette'))
  assert.ok(wdSrc.includes('WorkflowQuickBindDialog'))
  assert.ok(wdSrc.includes('WorkflowAuxiliaryModals'))
})

test('25. 100% STATIC SYNCHRONOUS imports across all new/modified components and zero unguarded dynamic import()', () => {
  const files = [
    'views/DataServiceAndLineageHub.vue',
    'views/DataQuery.vue',
    'views/SqlNotebookWorkspace.vue',
    'views/EnterpriseOpsHub.vue',
    'views/TicketDetail.vue',
    'views/CreateTicket.vue',
    'views/WorkflowDesigner.vue',
    'components/query/SplitSqlEditorPane.vue',
    'components/query/InlineAiDiffWidget.vue',
    'components/query/LiveCollabRoomBar.vue',
    'components/ops/CdcPipelinePanel.vue',
    'components/ops/MigrationLedgerPanel.vue',
    'components/ops/WorkloadReplayPanel.vue',
    'components/ticket/TicketWorkflowFlowCard.vue',
    'components/ticket/CreateTicketHeaderAndSteps.vue',
    'components/ticket/CreateTicketGovernanceGateCard.vue',
    'components/workflow/WorkflowBpmnPalette.vue',
    'components/workflow/WorkflowQuickBindDialog.vue',
    'components/workflow/WorkflowAuxiliaryModals.vue'
  ]

  for (const rel of files) {
    const src = readSrc(rel)
    assert.equal(src.includes('defineAsyncComponent'), false, `Found defineAsyncComponent in ${rel}`)
    assert.equal(/\bimport\s*\(/.test(src), false, `Found dynamic import() in ${rel}`)
  }
})

test('26. Zero inline if (...) template event handlers and zero forbidden tech-stack copy in all new/modified SFCs', () => {
  const files = [
    'views/DataServiceAndLineageHub.vue',
    'views/DataQuery.vue',
    'views/SqlNotebookWorkspace.vue',
    'views/EnterpriseOpsHub.vue',
    'views/TicketDetail.vue',
    'views/CreateTicket.vue',
    'views/WorkflowDesigner.vue',
    'components/query/SplitSqlEditorPane.vue',
    'components/query/InlineAiDiffWidget.vue',
    'components/query/LiveCollabRoomBar.vue',
    'components/ops/CdcPipelinePanel.vue',
    'components/ops/MigrationLedgerPanel.vue',
    'components/ops/WorkloadReplayPanel.vue',
    'components/ticket/TicketWorkflowFlowCard.vue',
    'components/ticket/CreateTicketHeaderAndSteps.vue',
    'components/ticket/CreateTicketGovernanceGateCard.vue',
    'components/workflow/WorkflowBpmnPalette.vue',
    'components/workflow/WorkflowQuickBindDialog.vue',
    'components/workflow/WorkflowAuxiliaryModals.vue'
  ]

  const inlineIfEventRe = /@[a-zA-Z0-9._:-]+\s*=\s*"[^"]*\bif\s*\(/
  const forbiddenUiRe = /\b(?:Tauri|Vue\s*3|React\s*1[89]|Flutter|Electron|Spring\s*Boot|CodeMirror|Monaco\s*Editor|ECharts|WebView2|WebCrypto|WebAssembly|Tailwind\s*CSS|Chromium|GitHub)\b/i

  for (const rel of files) {
    const src = readSrc(rel)
    const tpl = /<template>([\s\S]*?)<\/template>/.exec(src)
    assert.ok(tpl, `missing <template> in ${rel}`)
    assert.equal(inlineIfEventRe.test(tpl[1]), false, `inline if(...) event handler in ${rel}`)
    assert.equal(forbiddenUiRe.test(tpl[1]), false, `forbidden tech-stack word in template of ${rel}`)
  }
})
