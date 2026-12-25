import test from 'node:test'
import assert from 'node:assert/strict'
import {
  WATERMARK_BIT_ONE,
  WATERMARK_BIT_ZERO,
  WATERMARK_END_SENTINEL,
  WATERMARK_START_SENTINEL,
  computeCrc8Hex,
  decodeBlindWatermark,
  embedBlindWatermark,
  encodeBlindWatermark,
  inspectBlindWatermark,
  stripBlindWatermark
} from '../src/utils/blindWatermark.ts'
import {
  analyzeMixedSqlScript,
  computeSqlLineDiff
} from '../src/utils/sqlDiffAndSplit.ts'
import { parseSseChunk } from '../src/composables/useRealtimeSse.ts'

test('blindWatermark roundtrips UTF-8 metadata, detects tampering, and strips cleanly', () => {
  const epochSec = 1775000123
  const rawWatermark = encodeBlindWatermark({
    username: 'alice_dba',
    tenantId: 'tenant_42',
    epochSec,
    sourceTag: 'grid_copy_csv'
  })

  assert.ok(rawWatermark.startsWith(WATERMARK_START_SENTINEL))
  assert.ok(rawWatermark.endsWith(WATERMARK_END_SENTINEL))

  const visibleCsv = 'id,name,phone\n1,张三,138****0001\n2,李四,139****0002'
  const embedded = embedBlindWatermark(visibleCsv, {
    username: 'alice_dba',
    tenantId: 'tenant_42',
    epochSec,
    sourceTag: 'grid_copy_csv'
  })

  // Visible text restored identically by stripBlindWatermark
  assert.equal(stripBlindWatermark(embedded), visibleCsv)
  assert.notEqual(embedded, visibleCsv)

  // Decode verifies exact metadata and CRC-8 checksum
  const decoded = decodeBlindWatermark(embedded)
  assert.ok(decoded)
  assert.equal(decoded.version, 'v1')
  assert.equal(decoded.username, 'alice_dba')
  assert.equal(decoded.tenantId, 'tenant_42')
  assert.equal(decoded.epochSec, epochSec)
  assert.equal(decoded.sourceTag, 'grid_copy_csv')
  assert.equal(decoded.valid, true)
  assert.equal(
    decoded.crc8,
    computeCrc8Hex(`v1|alice_dba|tenant_42|${epochSec}|grid_copy_csv`)
  )

  // Positional signature overload matches object signature identically
  const positional = encodeBlindWatermark('alice_dba', 'tenant_42', epochSec, 'grid_copy_csv')
  assert.equal(positional, rawWatermark)

  // Surrogate pair safe embedding (leading emoji stays intact)
  const emojiText = '🚀订单导出摘要'
  const embeddedEmoji = embedBlindWatermark(emojiText, {
    username: 'bob',
    tenantId: '1',
    epochSec: 1775000200,
    sourceTag: 'cell'
  })
  assert.equal(stripBlindWatermark(embeddedEmoji), emojiText)
  assert.equal(decodeBlindWatermark(embeddedEmoji)?.username, 'bob')

  // UTF-8 BOM preserved cleanly before embedded watermark + truncated prefix recovery
  const bomCsv = '\uFEFF"id","amount"\n"1","99.50"'
  const embeddedBom = embedBlindWatermark(bomCsv, {
    username: 'carol',
    tenantId: '7',
    epochSec: 1775000300,
    sourceTag: 'csv'
  })
  assert.equal(embeddedBom.charCodeAt(0), 0xfeff)
  assert.equal(stripBlindWatermark(embeddedBom), bomCsv)
  assert.equal(decodeBlindWatermark(embeddedBom)?.username, 'carol')

  const truncatedPrefixThenValid =
    `${WATERMARK_START_SENTINEL}${WATERMARK_BIT_ONE}${WATERMARK_BIT_ZERO}noise${embeddedBom}`
  assert.equal(decodeBlindWatermark(truncatedPrefixThenValid)?.username, 'carol')

  // Tamper detection: flipping a single bit inside zero-width payload rejects CRC-8
  const startIdx = embedded.indexOf(WATERMARK_START_SENTINEL)
  const flipPos = startIdx + WATERMARK_START_SENTINEL.length + 10
  const flippedChar =
    embedded[flipPos] === WATERMARK_BIT_ZERO ? WATERMARK_BIT_ONE : WATERMARK_BIT_ZERO
  const tampered = embedded.slice(0, flipPos) + flippedChar + embedded.slice(flipPos + 1)

  assert.equal(decodeBlindWatermark(tampered), null)
  const inspected = inspectBlindWatermark(tampered)
  assert.equal(inspected.found, true)
  assert.equal(inspected.valid, false)
  assert.equal(inspected.tampered, true)
})

test('computeSqlLineDiff accurately computes LCS context, additions, removals, and line numbers', () => {
  const oldSql = [
    'ALTER TABLE orders ADD COLUMN status VARCHAR(32);',
    'UPDATE orders SET status = "OLD" WHERE id = 1;',
    'CREATE INDEX idx_orders_uid ON orders(user_id);'
  ].join('\r\n')

  const newSql = [
    'ALTER TABLE orders ADD COLUMN status VARCHAR(32);',
    'UPDATE orders SET status = "ACTIVE" WHERE id = 1;',
    'UPDATE orders SET updated_at = NOW() WHERE id = 1;',
    'CREATE INDEX idx_orders_uid ON orders(user_id);'
  ].join('\n')

  const diff = computeSqlLineDiff(oldSql, newSql)
  assert.equal(diff.unchangedCount, 2)
  assert.equal(diff.removedCount, 1)
  assert.equal(diff.addedCount, 2)

  assert.deepEqual(
    diff.lines.map(l => ({
      type: l.type,
      oldLineNo: l.oldLineNo,
      newLineNo: l.newLineNo
    })),
    [
      { type: 'CONTEXT', oldLineNo: 1, newLineNo: 1 },
      { type: 'REMOVED', oldLineNo: 2, newLineNo: null },
      { type: 'ADDED', oldLineNo: null, newLineNo: 2 },
      { type: 'ADDED', oldLineNo: null, newLineNo: 3 },
      { type: 'CONTEXT', oldLineNo: 3, newLineNo: 4 }
    ]
  )

  const emptyDiff = computeSqlLineDiff('', 'SELECT 1;\nSELECT 2;')
  assert.equal(emptyDiff.addedCount, 2)
  assert.equal(emptyDiff.removedCount, 0)
  assert.equal(emptyDiff.unchangedCount, 0)
})

test('analyzeMixedSqlScript detects DDL+DML boundaries and ignores comments/strings cleanly', () => {
  // Pure DML with comments & string literals mentioning DDL keywords must NOT false-positive
  const pureDml = `
    -- DROP TABLE fake_table;
    /* ALTER TABLE fake_table ADD COLUMN x INT; */
    UPDATE users SET remark = 'CREATE TABLE fake; TRUNCATE TABLE fake;' WHERE id = 10;
    INSERT INTO audit_note(msg) VALUES ('DROP DATABASE nope;');
  `
  const pureResult = analyzeMixedSqlScript(pureDml)
  assert.equal(pureResult.isMixed, false)
  assert.equal(pureResult.hasDdl, false)
  assert.equal(pureResult.hasDml, true)
  assert.equal(pureResult.dmlCount, 2)
  assert.equal(pureResult.ddlCount, 0)
  assert.equal(pureResult.segments.length, 1)

  // Mixed DDL -> DML -> DML -> DDL script splits into 3 ordered segments
  const mixedSql = `
    -- 阶段一：结构变更
    ALTER TABLE orders ADD COLUMN tag VARCHAR(64) DEFAULT '';
    /* 阶段二：数据回填 */
    UPDATE orders SET tag = 'legacy;v1' WHERE created_at < '2026-01-01';
    INSERT INTO order_tags(order_id, tag) VALUES (1, 'init');
    -- 阶段三：补建索引
    CREATE INDEX idx_orders_tag ON orders(tag);
  `
  const mixed = analyzeMixedSqlScript(mixedSql)
  assert.equal(mixed.isMixed, true)
  assert.equal(mixed.hasImplicitCommitRisk, true)
  assert.equal(mixed.ddlCount, 2)
  assert.equal(mixed.dmlCount, 2)
  assert.equal(mixed.totalStatements, 4)
  assert.equal(mixed.segments.length, 3)

  assert.equal(mixed.segments[0].category, 'DDL')
  assert.equal(mixed.segments[0].statementCount, 1)
  assert.equal(mixed.segments[1].category, 'DML')
  assert.equal(mixed.segments[1].statementCount, 2)
  assert.equal(mixed.segments[2].category, 'DDL')
  assert.equal(mixed.segments[2].statementCount, 1)
  assert.ok(mixed.riskSummary.includes('隐式提交'))

  // PostgreSQL dollar-quoted strings and CTE DML
  const pgSql = `
    CREATE FUNCTION demo() RETURNS text AS $$ BEGIN RETURN 'UPDATE x; DELETE y;'; END; $$ LANGUAGE plpgsql;
    WITH target AS (SELECT id FROM items LIMIT 5) UPDATE items SET active = false WHERE id IN (SELECT id FROM target);
  `
  const pgResult = analyzeMixedSqlScript(pgSql)
  assert.equal(pgResult.isMixed, true)
  assert.equal(pgResult.ddlCount, 1)
  assert.equal(pgResult.dmlCount, 1)
  assert.equal(pgResult.segments.length, 2)
})

test('parseSseChunk handles multi-chunk boundaries, multiline data, CRLF, comments, and ids', () => {
  // Chunk 1 ends mid-event
  const c1 = parseSseChunk(': heartbeat\n\nevent: ticket.progress\nid: evt-101\ndata: {"step":1,')
  assert.equal(c1.events.length, 0)
  assert.ok(c1.remainder.includes('event: ticket.progress'))

  // Chunk 2 completes event 1 and starts event 2 with multiline data + CRLF split right at \r
  const c2 = parseSseChunk(
    c1.remainder + '"pct":50}\n\nevent: ticket.log\r\ndata: line one\r\ndata: line two\r\n\r'
  )
  assert.equal(c2.events.length, 1)
  assert.deepEqual(c2.events[0], {
    event: 'ticket.progress',
    id: 'evt-101',
    data: '{"step":1,"pct":50}'
  })

  // Chunk 3 delivers final \n completing event 2 plus a default-event retry message
  const c3 = parseSseChunk(
    c2.remainder + '\nretry: 5000\ndata: simple payload\n\n'
  )
  assert.equal(c3.events.length, 2)
  assert.deepEqual(c3.events[0], {
    event: 'ticket.log',
    data: 'line one\nline two'
  })
  assert.deepEqual(c3.events[1], {
    event: 'message',
    retry: 5000,
    data: 'simple payload'
  })
  assert.equal(c3.remainder, '')
})
