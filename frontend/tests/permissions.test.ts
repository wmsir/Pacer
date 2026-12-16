import test from 'node:test'
import assert from 'node:assert/strict'
import { SYSTEM_PERMISSION_TREE, getAllTabKeys, getPermissionSummary } from '../src/utils/permissions.ts'

test('SYSTEM_PERMISSION_TREE includes all Waves 3-6 governance routes', () => {
  const keys = getAllTabKeys()
  assert.ok(SYSTEM_PERMISSION_TREE.length >= 6)
  for (const required of [
    '/dashboard',
    '/ticket-list',
    '/ticket-create',
    '/batch-release',
    '/sql-audit-rules',
    '/data-query',
    '/query-access',
    '/data-export',
    '/slow-query',
    '/schema-compare',
    '/workflow-designer',
    '/time-windows',
    '/settings'
  ]) {
    assert.ok(keys.includes(required), `Missing route permission key: ${required}`)
  }
})

test('getPermissionSummary handles wildcard, subset, and empty inputs', () => {
  const all = getPermissionSummary('["*"]')
  assert.equal(all.isAll, true)
  assert.equal(all.totalCount, getAllTabKeys().length)

  const partial = getPermissionSummary('["/dashboard","/ticket-list","/slow-query"]')
  assert.equal(partial.isAll, false)
  assert.equal(partial.totalCount, 3)

  const empty = getPermissionSummary('[]')
  assert.equal(empty.isAll, false)
  assert.equal(empty.totalCount, 0)
})
