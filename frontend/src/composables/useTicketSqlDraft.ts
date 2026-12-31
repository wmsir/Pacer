import { computed, onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { useAutoDraft } from './useAutoDraft'
import { capSqlForStorage, getScopedSqlStorageKey } from '../utils/sqlCompletionCache'

export interface TicketSqlDraftPayload {
  resourceGroup?: string
  instanceId?: string | number
  dbName?: string
  type?: string
  sqlSubtype?: 'AUTO' | 'DML_CHANGE' | 'DDL_CHANGE'
  reason?: string
  sqlText?: string
  rollbackSqlText?: string
  sqlInputMode?: 'TEXT' | 'FILE'
  rollbackInputMode?: 'TEXT' | 'FILE'
  savedAt?: number
}

export interface TicketDraftSourceState {
  resourceGroup: string
  instanceId: string | number
  dbName: string
  type: string
  sqlSubtype: 'AUTO' | 'DML_CHANGE' | 'DDL_CHANGE'
  reason: string
  sqlText: string
  rollbackSqlText: string
}

export interface UseTicketSqlDraftOptions {
  form: Ref<TicketDraftSourceState>
  sqlInputMode: Ref<'TEXT' | 'FILE'>
  rollbackInputMode: Ref<'TEXT' | 'FILE'>
  getUserScope: () => string | number | null | undefined
  getToken: () => string | null | undefined
  debounceMs?: number
}

export function hasTicketDraftContent(draft: TicketSqlDraftPayload | null | undefined): boolean {
  return Boolean(
    draft &&
      ((draft.sqlText || '').trim() ||
        (draft.rollbackSqlText || '').trim() ||
        (draft.reason || '').trim())
  )
}

export function buildTicketDraftSnapshot(
  state: TicketDraftSourceState,
  sqlInputMode: 'TEXT' | 'FILE',
  rollbackInputMode: 'TEXT' | 'FILE',
  nowMs = Date.now()
): TicketSqlDraftPayload {
  return {
    resourceGroup: state.resourceGroup,
    instanceId: state.instanceId,
    dbName: state.dbName,
    type: state.type,
    sqlSubtype: state.sqlSubtype,
    reason: capSqlForStorage(state.reason || '', 4096),
    sqlText: capSqlForStorage(state.sqlText || ''),
    rollbackSqlText: capSqlForStorage(state.rollbackSqlText || ''),
    sqlInputMode,
    rollbackInputMode,
    savedAt: nowMs
  }
}

export function formatDraftSavedAt(ts?: number | null): string {
  return ts ? new Date(ts).toLocaleString() : '最近一次编辑'
}

/**
 * 工单 SQL 草稿自动保存、防抖落盘与跨刷新恢复 Composable
 * 按租户与用户作用域隔离存储，保障页面刷新、令牌续期或误关页签后零丢稿。
 */
export function useTicketSqlDraft(options: UseTicketSqlDraftOptions) {
  const debounceMs = options.debounceMs ?? 800
  const ticketSubmitted = ref(false)
  const draftReady = ref(false)
  let draftSaveTimer: ReturnType<typeof setTimeout> | null = null

  const getDraftKey = () => getScopedSqlStorageKey('createTicket.draft', options.getUserScope())

  const autoDraft = useAutoDraft<TicketSqlDraftPayload>({
    name: 'createTicket',
    getUserScope: options.getUserScope,
    debounceMs: Math.max(300, debounceMs - 100),
    hasContent: hasTicketDraftContent
  })

  const pendingDraftSavedAtLabel = computed(() =>
    formatDraftSavedAt(autoDraft.pendingDraft.value?.savedAt)
  )

  const clearDraft = () => {
    if (draftSaveTimer) {
      clearTimeout(draftSaveTimer)
      draftSaveTimer = null
    }
    autoDraft.clearDraft(getDraftKey())
    try {
      localStorage.removeItem(getDraftKey())
      localStorage.removeItem('pacer.createTicket.draft')
    } catch {
      // ignore storage quota/privacy mode errors
    }
  }

  const saveDraftNow = () => {
    if (!options.getToken()) return
    const snapshot = buildTicketDraftSnapshot(
      options.form.value,
      options.sqlInputMode.value,
      options.rollbackInputMode.value
    )
    autoDraft.saveNow(snapshot, getDraftKey())
    try {
      if (hasTicketDraftContent(snapshot)) {
        localStorage.setItem(getDraftKey(), JSON.stringify(snapshot))
      } else {
        localStorage.removeItem(getDraftKey())
      }
    } catch {
      // ignore storage errors
    }
  }

  const isFormEmptyForDraft = () =>
    !(options.form.value.sqlText || '').trim() &&
    !(options.form.value.rollbackSqlText || '').trim() &&
    !(options.form.value.reason || '').trim()

  const tryRestoreDraft = () => {
    if (!options.getToken() || !isFormEmptyForDraft()) return null
    return autoDraft.checkPendingDraft(getDraftKey())
  }

  const consumePendingDraft = (): TicketSqlDraftPayload | null => autoDraft.consumeDraft()

  const dismissDraftBanner = (alsoClearStorage = true) => {
    autoDraft.dismissBanner(alsoClearStorage, getDraftKey())
  }

  const hasUnsavedSql = () =>
    !ticketSubmitted.value && Boolean((options.form.value.sqlText || '').trim())

  const handleBeforeUnload = (e: BeforeUnloadEvent) => {
    if (!hasUnsavedSql()) return
    saveDraftNow()
    e.preventDefault()
    e.returnValue = ''
  }

  watch(
    () => [
      options.form.value.resourceGroup,
      options.form.value.instanceId,
      options.form.value.dbName,
      options.form.value.type,
      options.form.value.sqlSubtype,
      options.form.value.reason,
      options.form.value.sqlText,
      options.form.value.rollbackSqlText,
      options.sqlInputMode.value,
      options.rollbackInputMode.value
    ],
    () => {
      if (!draftReady.value || ticketSubmitted.value || !options.getToken()) return
      if (draftSaveTimer) clearTimeout(draftSaveTimer)
      draftSaveTimer = setTimeout(saveDraftNow, debounceMs)
    }
  )

  watch(
    () => options.getToken(),
    (nextToken) => {
      if (!nextToken && draftSaveTimer) {
        clearTimeout(draftSaveTimer)
        draftSaveTimer = null
      }
    }
  )

  onBeforeUnmount(() => {
    if (draftSaveTimer) {
      clearTimeout(draftSaveTimer)
      draftSaveTimer = null
      if (!ticketSubmitted.value && options.getToken()) {
        saveDraftNow()
      }
    }
  })

  return {
    showRecoveryBanner: autoDraft.showRecoveryBanner,
    pendingDraft: autoDraft.pendingDraft,
    pendingDraftSavedAtLabel,
    ticketSubmitted,
    draftReady,
    getDraftKey,
    saveDraftNow,
    clearDraft,
    tryRestoreDraft,
    consumePendingDraft,
    dismissDraftBanner,
    hasUnsavedSql,
    handleBeforeUnload
  }
}
