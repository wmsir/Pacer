import test from 'node:test'
import assert from 'node:assert/strict'
import analyzeSqlStatements from '../src/utils/sqlRiskAnalyzer.ts'
import { normalizeSql } from '../src/utils/sqlNormalize.ts'

test('analyzeSqlStatements flags DELETE/UPDATE without WHERE as HIGH risk', () => {
  const res = analyzeSqlStatements('DELETE FROM users;')
  assert.equal(res.stmtCount, 1)
  assert.equal(res.dmlCount, 1)
  assert.ok(res.risks.some((r) => r.level === 'HIGH'), 'Expected HIGH risk for DELETE without WHERE')
})

test('analyzeSqlStatements ignores keywords inside string literals and comments', () => {
  const sql = `
-- 1
/* DROP TABLE fake_comment; */
UPDATE orders SET note = 'DELETE FROM fake_literal' WHERE id = 1001;
`
  const res = analyzeSqlStatements(sql)
  assert.equal(res.stmtCount, 1)
  assert.equal(res.risks.filter((r) => r.level === 'HIGH').length, 0)
})

test('normalizeSql uppercases SQL keywords while preserving string literals', () => {
  const out = normalizeSql("select id, name from users where status = 'select from'")
  assert.ok(out.startsWith('SELECT id, name FROM users WHERE status ='))
  assert.ok(out.includes("'select from'"))
  assert.ok(out.endsWith(';'))
})
