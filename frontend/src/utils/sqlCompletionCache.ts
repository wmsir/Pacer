import { jwtDecode } from 'jwt-decode'

export interface WebTableMeta {
  tableName: string
  tableComment?: string
}

export interface WebColumnMeta {
  columnName: string
  columnType?: string
  dataType?: string
  columnComment?: string
  isNullable?: string
  columnKey?: string
}

export const MAX_CACHED_INSTANCES_DBS = 20
export const MAX_CACHED_TABLES = 100
export const MAX_STORED_SQL_CHARS = 32 * 1024
export const COMPLETION_CACHE_TTL_MS = 5 * 60 * 1000

export interface TimedCacheEntry<V> {
  data: V
  expiresAt: number
}

export const tableListCache = new Map<string, TimedCacheEntry<WebTableMeta[]>>()
export const tableInFlight = new Map<string, Promise<WebTableMeta[]>>()
export const columnListCache = new Map<string, TimedCacheEntry<WebColumnMeta[]>>()
export const columnInFlight = new Map<string, Promise<WebColumnMeta[]>>()

export function getCurrentTenantId(): string {
  try {
    return (localStorage.getItem('tenantId') || 'public').trim() || 'public'
  } catch {
    return 'public'
  }
}

export function lruGet<V>(cache: Map<string, V>, key: string): V | undefined {
  const val = cache.get(key)
  if (val !== undefined) {
    cache.delete(key)
    cache.set(key, val)
  }
  return val
}

export function lruSet<V>(cache: Map<string, V>, key: string, value: V, maxEntries: number): void {
  if (cache.has(key)) {
    cache.delete(key)
  } else if (cache.size >= maxEntries) {
    const oldestKey = cache.keys().next().value
    if (oldestKey !== undefined) {
      cache.delete(oldestKey)
    }
  }
  cache.set(key, value)
}

export function lruGetTimed<V>(cache: Map<string, TimedCacheEntry<V>>, key: string): V | undefined {
  const entry = cache.get(key)
  if (!entry) return undefined
  if (Date.now() >= entry.expiresAt) {
    cache.delete(key)
    return undefined
  }
  cache.delete(key)
  cache.set(key, entry)
  return entry.data
}

export function lruSetTimed<V>(
  cache: Map<string, TimedCacheEntry<V>>,
  key: string,
  value: V,
  maxEntries: number,
  ttlMs = COMPLETION_CACHE_TTL_MS
): void {
  lruSet(cache, key, { data: value, expiresAt: Date.now() + ttlMs }, maxEntries)
}

export function clearSqlCompletionCache(): void {
  tableListCache.clear()
  tableInFlight.clear()
  columnListCache.clear()
  columnInFlight.clear()
}

// ==================== Scoped Local SQL Storage (F3) ====================

const SCOPED_SQL_STORAGE_PREFIX = 'pacer.sqlCache.'

const LEGACY_SQL_STORAGE_KEYS = [
  'pacer.dataQuery.tabs',
  'pacer.dataQuery.activeTabId',
  'pacer.dataQuery.lastInstanceId',
  'pacer.dataQuery.lastDbName',
  'pacer.dataQuery.history',
  'pacer.createTicket.draft',
]

export function resolveCurrentUserScopeId(explicitUserId?: string | number | null): string {
  if (explicitUserId !== undefined && explicitUserId !== null && String(explicitUserId).trim()) {
    return String(explicitUserId).trim()
  }
  try {
    const token = localStorage.getItem('wmdb_token') || ''
    if (token) {
      const decoded: any = jwtDecode(token)
      const id = decoded?.userId ?? decoded?.id ?? decoded?.username ?? decoded?.sub
      if (id !== undefined && id !== null && String(id).trim()) {
        return String(id).trim()
      }
    }
  } catch {
    // ignore invalid token
  }
  return 'anon'
}

export function getScopedSqlStorageKey(suffix: string, explicitUserId?: string | number | null): string {
  const tenantId = getCurrentTenantId()
  const userId = resolveCurrentUserScopeId(explicitUserId)
  return `${SCOPED_SQL_STORAGE_PREFIX}${tenantId}:${userId}:${suffix}`
}

export function capSqlForStorage(sql: string, maxChars = MAX_STORED_SQL_CHARS): string {
  if (!sql) return ''
  return sql.length > maxChars ? sql.slice(0, maxChars) : sql
}

export function clearScopedSqlStorage(): void {
  try {
    const keysToRemove: string[] = [...LEGACY_SQL_STORAGE_KEYS]
    for (let i = 0; i < localStorage.length; i += 1) {
      const k = localStorage.key(i)
      if (k && k.startsWith(SCOPED_SQL_STORAGE_PREFIX)) {
        keysToRemove.push(k)
      }
    }
    for (const k of keysToRemove) {
      localStorage.removeItem(k)
    }
  } catch {
    // ignore storage errors
  }
}
