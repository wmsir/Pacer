import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { deflateSync, gzipSync } from 'node:zlib'
import {
  bytesToHex,
  decodeBase64ToBytes,
  decodeJwtToken,
  decodeMessagePack,
  decodeProtobufWire,
  encodeBytesToBase64,
  hexToBytes,
  inspectBinaryPayload,
  inspectBinaryPayloadSync,
  parseCustomProtoFieldMap,
  protobufFieldsToObject
} from '../src/utils/binaryPayloadDecoder.ts'
import {
  buildInlineSvgChartData,
  buildNotebookStandaloneHtml,
  computeSquarifiedTreemap,
  diffPinnedResultSets,
  extractCellReferences,
  freezeTabResultSnapshot,
  renderInlineSvgChartMarkup,
  resolveBloatHeatColor,
  resolveCellTemplatePreview
} from '../src/utils/ultimateParityHelpers.ts'
import { getAllTabKeys } from '../src/utils/permissions.ts'

const SRC_ROOT = resolve(process.cwd(), 'src')
const readSrc = (relPath: string) => readFileSync(resolve(SRC_ROOT, relPath), 'utf8')

function toBase64Url(obj: unknown): string {
  return Buffer.from(JSON.stringify(obj), 'utf8')
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
}

// ==================== 1~12: binaryPayloadDecoder.ts 测试 ====================

test('1. hexToBytes and bytesToHex handle 0x and PostgreSQL \\x bytea formats cleanly', () => {
  const b1 = hexToBytes('0x48656c6c6f')
  assert.ok(b1)
  assert.equal(Buffer.from(b1).toString('utf8'), 'Hello')
  assert.equal(bytesToHex(b1), '48 65 6c 6c 6f')

  const b2 = hexToBytes('\\xdeadbeef')
  assert.ok(b2)
  assert.deepEqual(Array.from(b2), [0xde, 0xad, 0xbe, 0xef])
  assert.equal(hexToBytes('0x123'), null)
})

test('2. inspectBinaryPayloadSync decodes Base64 JSON and Base64 UTF-8 while ignoring plain English words', () => {
  const b64Json = Buffer.from(JSON.stringify({ orderNo: 'ORD-99', amount: 88.5 }), 'utf8').toString('base64')
  const r1 = inspectBinaryPayloadSync(b64Json)
  assert.equal(r1.detected, true)
  assert.equal(r1.kind, 'BASE64_JSON')
  assert.deepEqual(r1.decodedJson, { orderNo: 'ORD-99', amount: 88.5 })

  const b64Text = Buffer.from('hello enterprise db!', 'utf8').toString('base64')
  const r2 = inspectBinaryPayloadSync(b64Text)
  assert.equal(r2.detected, true)
  assert.equal(r2.kind, 'BASE64_TEXT')
  assert.equal(r2.decodedText, 'hello enterprise db!')

  // 普通 8 字节纯字母单词不应误判为 Base64
  const plain = inspectBinaryPayloadSync('password')
  assert.equal(plain.detected, false)
  assert.equal(plain.kind, 'PLAIN_TEXT')
})

test('3. decodeJwtToken parses valid JWT header, payload claims, and remaining expiry', () => {
  const now = 1760000000
  const jwt = `${toBase64Url({ alg: 'HS256', typ: 'JWT' })}.${toBase64Url({
    sub: 'user_42',
    iss: 'pacer-auth',
    iat: now - 60,
    exp: now + 7200
  })}.sig_placeholder`

  const decoded = decodeJwtToken(jwt, now)
  assert.ok(decoded)
  assert.equal(decoded.algorithm, 'HS256')
  assert.equal(decoded.subject, 'user_42')
  assert.equal(decoded.issuer, 'pacer-auth')
  assert.equal(decoded.status, 'VALID')
  assert.ok(decoded.statusMessage.includes('有效'))
})

test('4. inspectBinaryPayloadSync flags expired and not-yet-valid JWT tokens accurately', () => {
  const now = 1760000000
  const expiredJwt = `${toBase64Url({ alg: 'RS256', typ: 'JWT' })}.${toBase64Url({
    sub: 'admin',
    exp: now - 120
  })}.sig`
  const rExp = inspectBinaryPayloadSync(expiredJwt, {}, now)
  assert.equal(rExp.detected, true)
  assert.equal(rExp.kind, 'JWT')
  assert.equal(rExp.jwt?.status, 'EXPIRED')
  assert.ok(rExp.warnings.some((w) => w.includes('过期')))

  const futureJwt = `${toBase64Url({ alg: 'ES256', typ: 'JWT' })}.${toBase64Url({
    sub: 'future_user',
    nbf: now + 600,
    exp: now + 3600
  })}.sig`
  const rNbf = inspectBinaryPayloadSync(futureJwt, {}, now)
  assert.equal(rNbf.jwt?.status, 'NOT_YET_VALID')
})

test('5. inspectBinaryPayload detects Gzip magic and decompresses JSON payload via DecompressionStream', async () => {
  const sourceObj = { service: 'billing', ok: true, items: [1, 2, 3] }
  const gz = gzipSync(Buffer.from(JSON.stringify(sourceObj), 'utf8'))
  const b64 = gz.toString('base64')

  const res = await inspectBinaryPayload(b64)
  assert.equal(res.detected, true)
  assert.equal(res.kind, 'GZIP')
  assert.equal(res.compression?.algorithm, 'gzip')
  assert.deepEqual(res.decodedJson, sourceObj)
  assert.ok(res.decodedText?.includes('"billing"'))
})

test('6. inspectBinaryPayload detects Zlib magic from PG bytea hex and decompresses text', async () => {
  const text = 'Zlib compressed audit payload for PacerSQL'
  const zl = deflateSync(Buffer.from(text, 'utf8'))
  const pgHex = `\\x${zl.toString('hex')}`

  const res = await inspectBinaryPayload(pgHex)
  assert.equal(res.detected, true)
  assert.equal(res.kind, 'ZLIB')
  assert.equal(res.encodingSource, 'pg_bytea')
  assert.equal(res.decodedText, text)
})

test('7. inspectBinaryPayloadSync detects Zstd, Snappy, PNG, and PDF magic headers', () => {
  const zstd = inspectBinaryPayloadSync('0x28b52ffd04581100')
  assert.equal(zstd.kind, 'ZSTD')
  assert.equal(zstd.compression?.algorithm, 'zstd')

  const snappy = inspectBinaryPayloadSync('0xff060000734e6150705900')
  assert.equal(snappy.kind, 'SNAPPY')

  const png = inspectBinaryPayloadSync('0x89504e470d0a1a0a0000000d')
  assert.equal(png.kind, 'IMAGE')
  assert.equal(png.mediaMime, 'image/png')
  assert.ok(png.mediaDataUrl?.startsWith('data:image/png;base64,'))

  const pdf = inspectBinaryPayloadSync('0x255044462d312e37')
  assert.equal(pdf.kind, 'PDF')
  assert.equal(pdf.mediaMime, 'application/pdf')
})

test('8. decodeMessagePack decodes nested maps, arrays, strings, booleans, ints, and null', () => {
  // fixmap(3): "ok" -> true, "n" -> 42, "tags" -> fixarray(2)["a", null]
  const buf = new Uint8Array([
    0x83,
    0xa2, 0x6f, 0x6b, 0xc3,
    0xa1, 0x6e, 0x2a,
    0xa4, 0x74, 0x61, 0x67, 0x73, 0x92, 0xa1, 0x61, 0xc0
  ])
  const mp = decodeMessagePack(buf)
  assert.equal(mp.ok, true)
  if (mp.ok) {
    assert.deepEqual(mp.value, { ok: true, n: 42, tags: ['a', null] })
  }

  const viaInspect = inspectBinaryPayloadSync(`0x${Buffer.from(buf).toString('hex')}`)
  assert.equal(viaInspect.detected, true)
  assert.equal(viaInspect.kind, 'MSGPACK')
  assert.deepEqual(viaInspect.decodedJson, { ok: true, n: 42, tags: ['a', null] })
})

test('9. decodeProtobufWire decodes varint, string, nested message, and applies custom fieldNameMap', () => {
  // Field 1 (varint): tag=(1<<3)|0 = 0x08, value=150 (0x96 0x01)
  // Field 2 (length-delimited string "bob"): tag=(2<<3)|2 = 0x12, len=3, "bob"
  // Field 3 (embedded message { field 1 = 7 }): tag=(3<<3)|2 = 0x1a, len=2, 0x08, 0x07
  const pb = new Uint8Array([
    0x08, 0x96, 0x01,
    0x12, 0x03, 0x62, 0x6f, 0x62,
    0x1a, 0x02, 0x08, 0x07
  ])
  const fieldMap = parseCustomProtoFieldMap('1=user_id, 2=username\nmessage Sub { int32 role = 3; }')
  assert.equal(fieldMap[1], 'user_id')
  assert.equal(fieldMap[2], 'username')
  assert.equal(fieldMap[3], 'role')

  const fields = decodeProtobufWire(pb, fieldMap)
  assert.ok(fields)
  assert.equal(fields.length, 3)
  assert.equal(fields[0].fieldName, 'user_id')
  assert.equal(fields[0].value, 150)
  assert.equal(fields[1].fieldName, 'username')
  assert.equal(fields[1].value, 'bob')
  assert.ok(fields[2].nested && fields[2].nested.length === 1)
  assert.equal(fields[2].nested![0].value, 7)

  const obj = protobufFieldsToObject(fields)
  assert.equal(obj.user_id, 150)
  assert.equal(obj.username, 'bob')
  assert.deepEqual(obj.role, { field_1: 7 })
})

test('10. encodeBytesToBase64 and decodeBase64ToBytes roundtrip arbitrary binary bytes', () => {
  const sample = new Uint8Array([0, 1, 127, 128, 254, 255, 42, 99])
  const b64 = encodeBytesToBase64(sample)
  const back = decodeBase64ToBytes(b64)
  assert.ok(back)
  assert.deepEqual(Array.from(back), Array.from(sample))
})

// ==================== 11~18: ultimateParityHelpers.ts 测试 ====================

test('11. extractCellReferences extracts unique $cell_N refs and ignores SQL strings/comments', () => {
  const sql = `-- reference to $cell_99 in comment
SELECT a.*, b.total, '$cell_88' AS literal_ref
FROM $cell_1 a
JOIN $cell_2 b ON a.id = b.id
/* block $cell_77 */
WHERE a.flag IN (SELECT flag FROM $cell_1)`
  const refs = extractCellReferences(sql)
  assert.deepEqual(refs, ['cell_1', 'cell_2'])
})

test('12. resolveCellTemplatePreview identifies satisfied and missing upstream cell aliases', () => {
  const res = resolveCellTemplatePreview(
    'SELECT * FROM $cell_1 JOIN $cell_3 ON $cell_1.id = $cell_3.id',
    { cell_1: { columns: ['id'], rows: [{ id: 1 }, { id: 2 }] } }
  )
  assert.deepEqual(res.refs, ['cell_1', 'cell_3'])
  assert.deepEqual(res.missingRefs, ['cell_3'])
  assert.ok(res.resolvedSql.includes('/* cell_1: 2 rows */ cell_1'))
})

test('13. buildInlineSvgChartData and renderInlineSvgChartMarkup produce bar, line, and pie SVGs', () => {
  const cols = ['region', 'gmv']
  const rows = [
    { region: '华东', gmv: 420 },
    { region: '华北', gmv: 280 },
    { region: '华南', gmv: 300 }
  ]

  const bar = buildInlineSvgChartData(cols, rows, 'region', 'gmv', 'bar')
  assert.equal(bar.points.length, 3)
  assert.ok(renderInlineSvgChartMarkup(bar).includes('<rect'))

  const line = buildInlineSvgChartData(cols, rows, 'region', 'gmv', 'line')
  assert.ok(line.linePath.startsWith('M '))
  assert.ok(line.areaPath.endsWith('Z'))
  assert.ok(renderInlineSvgChartMarkup(line).includes('<circle'))

  const pie = buildInlineSvgChartData(cols, rows, 'region', 'gmv', 'pie')
  assert.equal(pie.points.length, 3)
  assert.ok(pie.points.every((p) => Boolean(p.arcPath)))
  assert.equal(Math.round(pie.points.reduce((a, p) => a + p.pct, 0)), 100)
  assert.ok(renderInlineSvgChartMarkup(pie).includes('<path'))
})

test('14. buildNotebookStandaloneHtml exports offline HTML with strict XSS escaping', () => {
  const html = buildNotebookStandaloneHtml({
    title: '月度对账 <script>alert(1)</script>',
    description: '安全审计报告',
    cells: [
      {
        id: 'c1',
        alias: 'md_1',
        type: 'MARKDOWN',
        title: '背景',
        content: '检查 <b>异常订单</b>'
      },
      {
        id: 'c2',
        alias: 'cell_1',
        type: 'SQL',
        title: '汇总',
        content: 'SELECT region, gmv FROM stats',
        chartType: 'bar',
        chartLabelCol: 'region',
        chartValueCol: 'gmv',
        pinnedSnapshot: true,
        result: {
          columns: ['region', 'gmv'],
          rows: [{ region: '<img onerror=x>', gmv: 120 }]
        }
      }
    ]
  })
  assert.ok(html.startsWith('<!DOCTYPE html>'))
  assert.equal(html.includes('<script>alert(1)</script>'), false)
  assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;'))
  assert.equal(html.includes('<img onerror=x>'), false)
  assert.ok(html.includes('已固化快照'))
  assert.ok(html.includes('<svg'))
})

test('15. diffPinnedResultSets compares snapshots by primary key column (SAME, MODIFIED, ADDED, REMOVED)', () => {
  const pinned = {
    columns: ['id', 'status', 'amount'],
    rows: [
      { id: 1, status: 'PAID', amount: 100 },
      { id: 2, status: 'PENDING', amount: 200 },
      { id: 3, status: 'PAID', amount: 300 }
    ]
  }
  const current = {
    columns: ['id', 'status', 'amount'],
    rows: [
      { id: 1, status: 'PAID', amount: 100 },
      { id: 2, status: 'PAID', amount: 250 },
      { id: 4, status: 'NEW', amount: 400 }
    ]
  }

  const diff = diffPinnedResultSets(pinned, current, 'id')
  assert.deepEqual(diff.summary, { same: 1, modified: 1, added: 1, removed: 1, total: 4 })
  const modRow = diff.rows.find((r) => r.rowKey === '2')!
  assert.equal(modRow.kind, 'MODIFIED')
  assert.equal(modRow.cells.find((c) => c.column === 'status')?.changed, true)
  assert.equal(modRow.cells.find((c) => c.column === 'amount')?.leftValue, '200')
  assert.equal(modRow.cells.find((c) => c.column === 'amount')?.rightValue, '250')
})

test('16. diffPinnedResultSets falls back to positional comparison when keyColumn is omitted', () => {
  const diff = diffPinnedResultSets(
    { columns: ['k', 'v'], rows: [{ k: 'a', v: 1 }, { k: 'b', v: 2 }] },
    { columns: ['k', 'v'], rows: [{ k: 'a', v: 1 }, { k: 'b', v: 9 }, { k: 'c', v: 3 }] },
    null
  )
  assert.equal(diff.keyColumn, null)
  assert.equal(diff.summary.same, 1)
  assert.equal(diff.summary.modified, 1)
  assert.equal(diff.summary.added, 1)
  assert.equal(diff.summary.removed, 0)
})

test('17. computeSquarifiedTreemap conserves total area, keeps valid bounds, and color-codes bloat', () => {
  const rects = computeSquarifiedTreemap(
    [
      { id: 't1', label: 'orders', sizeMb: 500, bloatPct: 40 },
      { id: 't2', label: 'order_items', sizeMb: 300, bloatPct: 22 },
      { id: 't3', label: 'users', sizeMb: 120, bloatPct: 12 },
      { id: 't4', label: 'logs', sizeMb: 80, bloatPct: 2 }
    ],
    800,
    300
  )
  assert.equal(rects.length, 4)
  const totalArea = rects.reduce((acc, r) => acc + r.w * r.h, 0)
  assert.ok(Math.abs(totalArea - 800 * 300) < 250, `expected ~240000, got ${totalArea}`)
  for (const r of rects) {
    assert.ok(r.x >= 0 && r.y >= 0 && r.w > 0 && r.h > 0)
    assert.ok(r.x + r.w <= 801 && r.y + r.h <= 301)
  }
  assert.equal(resolveBloatHeatColor(40), '#dc2626')
  assert.equal(resolveBloatHeatColor(22), '#ea580c')
  assert.equal(resolveBloatHeatColor(12), '#d97706')
  assert.equal(resolveBloatHeatColor(6), '#0284c7')
  assert.equal(resolveBloatHeatColor(1), '#059669')
})

test('18. freezeTabResultSnapshot freezes result envelope, columns, rows array, and each row object', () => {
  const raw = {
    success: true,
    columns: ['id', 'name'],
    rows: [
      { id: 1, name: 'Alice' },
      { id: 2, name: 'Bob' }
    ]
  }
  const frozen = freezeTabResultSnapshot(raw)
  assert.equal(Object.isFrozen(frozen), true)
  assert.equal(Object.isFrozen(frozen.columns), true)
  assert.equal(Object.isFrozen(frozen.rows), true)
  assert.equal(Object.isFrozen(frozen.rows[0]), true)
  assert.equal(Object.isFrozen(frozen.rows[1]), true)
})

// ==================== 19~25: 组件接线、路由权限与工程门禁完整性测试 ====================

test('19. /sql-notebook route is wired into router, Layout sidebar + Ctrl+K, and permissions', () => {
  const permKeys = getAllTabKeys()
  assert.ok(permKeys.includes('/sql-notebook'), 'permissions tree must include /sql-notebook')

  const routerSrc = readSrc('router/index.ts')
  const layoutSrc = readSrc('views/Layout.vue')
  assert.ok(routerSrc.includes("path: 'sql-notebook'") && routerSrc.includes('SqlNotebookWorkspace.vue'))
  assert.ok(layoutSrc.includes('index="/sql-notebook"') && layoutSrc.includes("path: '/sql-notebook'"))
})

test('20. SqlNotebookWorkspace.vue integrates all 3 tabs and platform-parity endpoints', () => {
  const src = readSrc('views/SqlNotebookWorkspace.vue')
  for (const ep of [
    '/v1/platform-parity/notebooks',
    '/execute-cell',
    '/export-html',
    '/v1/platform-parity/action-cards',
    '/v1/platform-parity/report-subscriptions',
    '/run-now'
  ]) {
    assert.ok(src.includes(ep), `SqlNotebookWorkspace.vue missing endpoint ${ep}`)
  }
  assert.ok(src.includes('buildInlineSvgChartData') && src.includes('buildNotebookStandaloneHtml'))
})

test('21. EnterpriseOpsHub.vue statically integrates all 6 ops panels and live flashback extraction', () => {
  const hubSrc = readSrc('views/EnterpriseOpsHub.vue')
  for (const comp of [
    'CdcPipelinePanel',
    'MigrationLedgerPanel',
    'WorkloadReplayPanel',
    'DatabaseBranchPanel',
    'StorageBloatAdvisorPanel',
    'AiDbaRcaDrawer'
  ]) {
    assert.ok(hubSrc.includes(comp), `EnterpriseOpsHub.vue missing static import/usage of ${comp}`)
  }
  assert.ok(hubSrc.includes('/v1/power-ops/flashback/extract-live'))

  assert.ok(readSrc('components/ops/CdcPipelinePanel.vue').includes('/v1/platform-parity/cdc/pipelines'))
  assert.ok(readSrc('components/ops/MigrationLedgerPanel.vue').includes('/v1/platform-parity/migrations/list'))
  assert.ok(readSrc('components/ops/WorkloadReplayPanel.vue').includes('/v1/platform-parity/replay/capture'))
  assert.ok(readSrc('components/ops/DatabaseBranchPanel.vue').includes('/v1/platform-parity/branches/create'))
  assert.ok(readSrc('components/ops/StorageBloatAdvisorPanel.vue').includes('/v1/power-ops/storage-bloat/'))
  assert.ok(readSrc('components/ops/AiDbaRcaDrawer.vue').includes('/v1/ai/agent/diagnose'))
})

test('22. DataQuery & WebVirtualResultGrid wire Related Rows, Pinned Diff, Binary Decoder, and Tab Freezing', () => {
  const dqSrc = readSrc('views/DataQuery.vue')
  const gridSrc = readSrc('components/query/WebVirtualResultGrid.vue')
  const relSrc = readSrc('components/query/RelatedRowsMasterDetailPane.vue')

  assert.ok(dqSrc.includes('RelatedRowsMasterDetailPane'))
  assert.ok(dqSrc.includes('PinnedResultDiffDialog'))
  assert.ok(dqSrc.includes('DataQueryQuickModals'))
  assert.ok(dqSrc.includes('DataQueryHistoryDrawer'))
  assert.ok(dqSrc.includes('freezeTabResultSnapshot'))
  assert.ok(dqSrc.includes('shallowRef'))

  assert.ok(gridSrc.includes('inspectBinaryPayload'))
  assert.ok(gridSrc.includes('parseCustomProtoFieldMap'))
  assert.ok(gridSrc.includes('drill-related-rows'))
  assert.ok(gridSrc.includes('pin-result'))

  assert.ok(relSrc.includes('/v1/platform-parity/related-rows'))
})

test('23. Online DDL INSTANT analysis, DataArchiving Unarchive, and Ticket modular cards are wired', () => {
  const ddlSrc = readSrc('components/ticket/TicketOnlineDdlControlCard.vue')
  assert.ok(ddlSrc.includes('/v1/online-ddl/analyze-instant'))
  assert.ok(ddlSrc.includes('ALGORITHM='))

  const archSrc = readSrc('views/DataArchiving.vue')
  assert.ok(archSrc.includes('/unarchive'))
  assert.ok(archSrc.includes('一键冷数据回捞'))

  const tdSrc = readSrc('views/TicketDetail.vue')
  assert.ok(tdSrc.includes('TicketAiRcaAndRollbackCard'))
  assert.ok(tdSrc.includes('TicketActionModals'))
  assert.ok(readSrc('components/ticket/TicketAiRcaAndRollbackCard.vue').includes('AiDbaRcaDrawer'))

  const ctSrc = readSrc('views/CreateTicket.vue')
  assert.ok(ctSrc.includes('CreateTicketDryRunPanel'))
})

test('24. All new/modified components use ONLY static synchronous imports (zero defineAsyncComponent)', () => {
  const files = [
    'views/SqlNotebookWorkspace.vue',
    'views/EnterpriseOpsHub.vue',
    'views/DataQuery.vue',
    'views/DataArchiving.vue',
    'views/TicketDetail.vue',
    'views/CreateTicket.vue',
    'components/query/WebVirtualResultGrid.vue',
    'components/query/RelatedRowsMasterDetailPane.vue',
    'components/query/PinnedResultDiffDialog.vue',
    'components/query/DataQueryQuickModals.vue',
    'components/query/DataQueryHistoryDrawer.vue',
    'components/ops/CdcPipelinePanel.vue',
    'components/ops/MigrationLedgerPanel.vue',
    'components/ops/WorkloadReplayPanel.vue',
    'components/ops/DatabaseBranchPanel.vue',
    'components/ops/StorageBloatAdvisorPanel.vue',
    'components/ops/AiDbaRcaDrawer.vue',
    'components/ticket/TicketOnlineDdlControlCard.vue',
    'components/ticket/TicketAiRcaAndRollbackCard.vue',
    'components/ticket/TicketActionModals.vue',
    'components/ticket/CreateTicketDryRunPanel.vue'
  ]
  for (const rel of files) {
    const src = readSrc(rel)
    assert.equal(src.includes('defineAsyncComponent'), false, `Found defineAsyncComponent in ${rel}`)
  }
})

test('25. All new/modified Vue templates contain zero inline if (...) event handlers and zero forbidden tech-stack copy', () => {
  const files = [
    'views/SqlNotebookWorkspace.vue',
    'views/EnterpriseOpsHub.vue',
    'views/DataQuery.vue',
    'views/DataArchiving.vue',
    'views/TicketDetail.vue',
    'views/CreateTicket.vue',
    'components/query/WebVirtualResultGrid.vue',
    'components/query/RelatedRowsMasterDetailPane.vue',
    'components/query/PinnedResultDiffDialog.vue',
    'components/query/DataQueryQuickModals.vue',
    'components/query/DataQueryHistoryDrawer.vue',
    'components/ops/CdcPipelinePanel.vue',
    'components/ops/MigrationLedgerPanel.vue',
    'components/ops/WorkloadReplayPanel.vue',
    'components/ops/DatabaseBranchPanel.vue',
    'components/ops/StorageBloatAdvisorPanel.vue',
    'components/ops/AiDbaRcaDrawer.vue',
    'components/ticket/TicketOnlineDdlControlCard.vue',
    'components/ticket/TicketAiRcaAndRollbackCard.vue',
    'components/ticket/TicketActionModals.vue',
    'components/ticket/CreateTicketDryRunPanel.vue'
  ]

  const inlineIfEventRe = /@[a-zA-Z0-9._:-]+\s*=\s*"[^"]*\bif\s*\(/
  const forbiddenUiRe = /\b(?:Tauri|Vue\s*3|React\s*1[89]|Flutter|Electron|Spring\s*Boot|CodeMirror|Monaco\s*Editor|ECharts|WebView2|WebCrypto|WebAssembly|Tailwind\s*CSS|Chromium)\b/i

  for (const rel of files) {
    const src = readSrc(rel)
    const tpl = /<template>([\s\S]*?)<\/template>/.exec(src)
    assert.ok(tpl, `missing <template> in ${rel}`)
    assert.equal(inlineIfEventRe.test(tpl[1]), false, `inline if(...) event handler in ${rel}`)
    assert.equal(forbiddenUiRe.test(tpl[1]), false, `forbidden tech-stack word in template of ${rel}`)
  }
})
