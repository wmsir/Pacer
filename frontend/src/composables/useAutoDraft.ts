import { ref, onBeforeUnmount } from 'vue'
import { getScopedSqlStorageKey, capSqlForStorage } from '../utils/sqlCompletionCache'

export interface AutoDraftEnvelope<T> {
  version: 1
  savedAt: number
  data: T
}

export interface UseAutoDraftOptions<T> {
  /** 草稿逻辑名，如 createTicket.draft / dataQuery.draft */
  name: string
  /** 当前用户作用域标识（按租户+用户隔离） */
  getUserScope: () => string | number | null | undefined
  /** 防抖写入毫秒数 */
  debounceMs?: number
  /** 判断草稿是否具备值得恢复的有效内容 */
  hasContent: (data: T | null | undefined) => boolean
  /** 序列化前裁剪超大字段，防止存储配额溢出 */
  sanitize?: (data: T) => T
}

const DRAFT_MAX_BYTES = 48 * 1024

export function buildDraftStorageKey(name: string, userScope?: string | number | null): string {
  return getScopedSqlStorageKey(`autoDraft.${name}`, userScope)
}

export function readScopedDraft<T>(
  name: string,
  userScope?: string | number | null,
  legacyKey?: string
): AutoDraftEnvelope<T> | null {
  const key = buildDraftStorageKey(name, userScope)
  const candidates: Array<() => string | null> = [
    () => sessionStorage.getItem(key),
    () => localStorage.getItem(key),
    ...(legacyKey ? [() => localStorage.getItem(legacyKey)] : [])
  ]
  for (const getter of candidates) {
    try {
      const raw = getter()
      if (!raw) continue
      const parsed = JSON.parse(raw)
      if (parsed && parsed.version === 1 && parsed.data !== undefined) {
        return parsed as AutoDraftEnvelope<T>
      }
      // 兼容旧版直接存储对象的草稿结构
      if (parsed && typeof parsed === 'object') {
        return {
          version: 1,
          savedAt: typeof parsed.savedAt === 'number' ? parsed.savedAt : Date.now(),
          data: parsed as T
        }
      }
    } catch {
      // 忽略损坏草稿
    }
  }
  return null
}

export function writeScopedDraft<T>(
  name: string,
  userScope: string | number | null | undefined,
  data: T
): boolean {
  const key = buildDraftStorageKey(name, userScope)
  const envelope: AutoDraftEnvelope<T> = {
    version: 1,
    savedAt: Date.now(),
    data
  }
  try {
    const serialized = JSON.stringify(envelope)
    if (new TextEncoder().encode(serialized).byteLength > DRAFT_MAX_BYTES) {
      return false
    }
    try { sessionStorage.setItem(key, serialized) } catch {}
    try { localStorage.setItem(key, serialized) } catch {}
    return true
  } catch {
    return false
  }
}

export function removeScopedDraft(
  name: string,
  userScope?: string | number | null,
  legacyKey?: string
): void {
  const key = buildDraftStorageKey(name, userScope)
  try { sessionStorage.removeItem(key) } catch {}
  try { localStorage.removeItem(key) } catch {}
  if (legacyKey) {
    try { localStorage.removeItem(legacyKey) } catch {}
  }
}

export function capDraftString(raw: string | undefined | null, maxChars = 32 * 1024): string {
  return capSqlForStorage(raw || '', maxChars)
}

/**
 * 通用防抖草稿自动保存与顶部恢复提示条 Composable（P1）
 * 适用于新建工单与数据查询控制台，保障 Token 续期、页面发版重载或浏览器意外刷新后零丢稿。
 */
export function useAutoDraft<T>(options: UseAutoDraftOptions<T>) {
  const debounceMs = options.debounceMs ?? 600
  const pendingDraft = ref<AutoDraftEnvelope<T> | null>(null)
  const showRecoveryBanner = ref(false)
  const lastSavedAt = ref<number | null>(null)
  let saveTimer: ReturnType<typeof setTimeout> | null = null

  const checkPendingDraft = (legacyKey?: string): AutoDraftEnvelope<T> | null => {
    const loaded = readScopedDraft<T>(options.name, options.getUserScope(), legacyKey)
    if (loaded && options.hasContent(loaded.data)) {
      pendingDraft.value = loaded
      showRecoveryBanner.value = true
      return loaded
    }
    pendingDraft.value = null
    showRecoveryBanner.value = false
    return null
  }

  const saveNow = (data: T, legacyKey?: string) => {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
    const clean = options.sanitize ? options.sanitize(data) : data
    if (!options.hasContent(clean)) {
      removeScopedDraft(options.name, options.getUserScope(), legacyKey)
      lastSavedAt.value = null
      return
    }
    if (writeScopedDraft(options.name, options.getUserScope(), clean)) {
      lastSavedAt.value = Date.now()
    }
  }

  const scheduleSave = (data: T, legacyKey?: string) => {
    if (saveTimer) clearTimeout(saveTimer)
    saveTimer = setTimeout(() => {
      saveTimer = null
      saveNow(data, legacyKey)
    }, debounceMs)
  }

  const consumeDraft = (): T | null => {
    const data = pendingDraft.value ? (pendingDraft.value.data as T) : null
    showRecoveryBanner.value = false
    pendingDraft.value = null
    return data
  }

  const dismissBanner = (alsoClearStorage = false, legacyKey?: string) => {
    showRecoveryBanner.value = false
    pendingDraft.value = null
    if (alsoClearStorage) {
      removeScopedDraft(options.name, options.getUserScope(), legacyKey)
    }
  }

  const clearDraft = (legacyKey?: string) => {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
    showRecoveryBanner.value = false
    pendingDraft.value = null
    lastSavedAt.value = null
    removeScopedDraft(options.name, options.getUserScope(), legacyKey)
  }

  onBeforeUnmount(() => {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
  })

  return {
    pendingDraft,
    showRecoveryBanner,
    lastSavedAt,
    checkPendingDraft,
    saveNow,
    scheduleSave,
    consumeDraft,
    dismissBanner,
    clearDraft
  }
}
