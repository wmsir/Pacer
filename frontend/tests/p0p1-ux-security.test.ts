import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  writeScopedDraft,
  readScopedDraft,
  removeScopedDraft,
  capDraftString
} from '../src/composables/useAutoDraft.ts'
import { normalizeSql } from '../src/utils/sqlNormalize.ts'

function createMemoryStorage(): Storage {
  const map = new Map<string, string>()
  return {
    get length() { return map.size },
    clear() { map.clear() },
    getItem(k: string) { return map.has(k) ? map.get(k)! : null },
    key(i: number) { return Array.from(map.keys())[i] ?? null },
    removeItem(k: string) { map.delete(k) },
    setItem(k: string, v: string) { map.set(k, String(v)) }
  }
}

test('branding and request client enforce P0/P1 security defaults', () => {
  const brandingSrc = readFileSync(resolve(process.cwd(), 'src/utils/branding.ts'), 'utf8')
  assert.match(brandingSrc, /allowSelfDeleteAccount:\s*false/)
  assert.match(brandingSrc, /airGappedMode:\s*false/)
  assert.match(brandingSrc, /localWorkbenchRequireAuth:\s*false/)
  assert.match(brandingSrc, /loadFailed:\s*false/)

  const layoutSrc = readFileSync(resolve(process.cwd(), 'src/views/Layout.vue'), 'utf8')
  assert.match(layoutSrc, /!brandingState\.airGappedMode && brandingState\.website/)

  const routerSrc = readFileSync(resolve(process.cwd(), 'src/router/index.ts'), 'utf8')
  assert.match(routerSrc, /brandingState\.localWorkbenchRequireAuth \|\| brandingState\.loadFailed/)

  const userStoreSrc = readFileSync(resolve(process.cwd(), 'src/store/user.ts'), 'utf8')
  assert.match(userStoreSrc, /pacer\.localWorkbench\.tabs\.v1/)
  assert.match(userStoreSrc, /pacer\.localWorkbench\.tabs\.enc\.v1/)

  const localWbSrc = readFileSync(resolve(process.cwd(), 'src/views/LocalSqlWorkbench.vue'), 'utf8')
  assert.match(localWbSrc, /AES-GCM/)
  assert.match(localWbSrc, /ENCRYPTED_SESSION_STORAGE_KEY/)

  const requestSrc = readFileSync(resolve(process.cwd(), 'src/utils/request.ts'), 'utf8')
  assert.match(requestSrc, /withCredentials:\s*true/)
  assert.match(requestSrc, /X-Pacer-CSRF/)
  assert.match(requestSrc, /X-Pacer-Client/)
  assert.match(requestSrc, /refreshAccessTokenSingleFlight/)
  assert.doesNotMatch(requestSrc, /localStorage\.getItem\(['"]tenantId['"]\)/)
})

test('useAutoDraft persists, isolates per user, and enforces size cap (P1)', () => {
  ;(globalThis as any).localStorage = createMemoryStorage()
  ;(globalThis as any).sessionStorage = createMemoryStorage()

  const payload = { sqlText: 'SELECT id FROM orders LIMIT 10;', reason: 'fix-001' }
  assert.equal(writeScopedDraft('createTicket', 'user_1', payload), true)

  const loaded = readScopedDraft<typeof payload>('createTicket', 'user_1')
  assert.ok(loaded)
  assert.equal(loaded.data.sqlText, payload.sqlText)
  assert.equal(loaded.data.reason, payload.reason)

  // User isolation: user_2 must not see user_1's draft
  assert.equal(readScopedDraft<typeof payload>('createTicket', 'user_2'), null)

  // Clear removes from both sessionStorage and localStorage
  removeScopedDraft('createTicket', 'user_1')
  assert.equal(readScopedDraft<typeof payload>('createTicket', 'user_1'), null)

  // Oversized payload > 48KB is safely rejected instead of throwing QuotaExceededError
  const huge = { sqlText: 'A'.repeat(60 * 1024) }
  assert.equal(writeScopedDraft('createTicket', 'user_1', huge), false)
  assert.equal(capDraftString('X'.repeat(50000), 1024).length, 1024)
})

test('normalizeSql formats query keywords cleanly for Ctrl+Shift+F shortcut (P1)', () => {
  const formatted = normalizeSql("select id, name from users where status = 'select'")
  assert.equal(formatted, "SELECT id, name FROM users WHERE status = 'select';")
})
