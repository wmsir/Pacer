import { ref, computed, watch, nextTick, type Ref, type ComputedRef } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'
import { capSqlForStorage } from '../utils/sqlCompletionCache'

export interface LocalQueryHistoryItem {
  id: string
  timestamp: number
  instanceId: number | string
  instanceName: string
  dbName: string
  sql: string
  success: boolean
  totalRows: number
  durationMs: number
}

export interface ServerQueryHistoryItem {
  id: number | string
  instanceId?: number | string
  instanceName?: string
  dbName?: string
  username?: string
  realName?: string
  opType?: string
  sqlText?: string
  costMs?: number
  resultRows?: number
  status?: string
  errorMsg?: string
  createTime?: string | number
}

export interface SavedQueryItem {
  id: number
  title: string
  sqlText: string
  instanceId?: number | null
  dbName?: string | null
  updateTime?: string
}

const MAX_LOCAL_HISTORY = 30
const MAX_HISTORY_SQL_CHARS = 8 * 1024
const SERVER_HISTORY_ROLES = new Set(['ADMIN', 'SUPER_ADMIN', 'DBA', 'AUDITOR'])

export function useDataQueryHistoryAndSaved(deps: {
  userStore: any
  scopedLsKey: (suffix: string) => string
  readLs: (suffix: string) => string | null
  instances: Ref<any[]>
  availableDatabases: Ref<string[]>
  selectedInstanceId: Ref<number | string>
  selectedDbName: Ref<string>
  currentSelectedInstance: ComputedRef<any>
  currentTab: ComputedRef<any>
  createQueryTab: (sql: string, nameHint?: string) => string
  resetTabResultState: (tab?: any) => void
  loadDatabases: (instanceId: number | string, preferredDb?: string | null) => Promise<void>
  loadTablesForDb: (dbName: string) => Promise<void>
  focusEditor: () => void
}) {
  const loadLocalHistory = (): LocalQueryHistoryItem[] => {
    if (!deps.userStore.token) return []
    try {
      const raw = deps.readLs('dataQuery.history')
      if (!raw) return []
      const arr = JSON.parse(raw)
      if (!Array.isArray(arr)) return []
      return arr
        .filter((item: any) => item && typeof item.sql === 'string' && item.sql.trim())
        .slice(0, MAX_LOCAL_HISTORY)
        .map((item: any) => ({
          id: String(item.id || `hist_${item.timestamp || Date.now()}`),
          timestamp: Number(item.timestamp) || Date.now(),
          instanceId: item.instanceId ?? '',
          instanceName: String(item.instanceName || ''),
          dbName: String(item.dbName || ''),
          sql: capSqlForStorage(String(item.sql), MAX_HISTORY_SQL_CHARS),
          success: Boolean(item.success),
          totalRows: Number(item.totalRows) || 0,
          durationMs: Number(item.durationMs) || 0
        }))
    } catch {
      return []
    }
  }

  const historyDrawerVisible = ref(false)
  const historyActiveTab = ref<'local' | 'server' | 'mine' | 'saved'>('local')
  const localHistory = ref<LocalQueryHistoryItem[]>(loadLocalHistory())
  const localHistoryKeyword = ref('')

  const serverHistoryList = ref<ServerQueryHistoryItem[]>([])
  const serverHistoryLoading = ref(false)
  const serverHistoryLoaded = ref(false)
  const serverHistoryError = ref('')
  const serverHistoryKeyword = ref('')
  const serverHistoryOnlyMine = ref(true)

  const canViewServerHistory = computed(() => {
    if (deps.userStore.isAdmin) return true
    const rawRole = String(deps.userStore.userInfo?.role || deps.userStore.userRole || '').toUpperCase()
    const tokens = rawRole
      .split(/[\s,;]+/)
      .map((r) => r.replace(/^ROLE_/, '').trim())
      .filter(Boolean)
    if (tokens.some((r) => SERVER_HISTORY_ROLES.has(r))) return true
    if (Array.isArray(deps.userStore.userInfo?.roles)) {
      return deps.userStore.userInfo.roles.some((r: any) =>
        SERVER_HISTORY_ROLES.has(String(r || '').toUpperCase().replace(/^ROLE_/, '').trim())
      )
    }
    return false
  })

  watch(canViewServerHistory, (allowed) => {
    if (!allowed && historyActiveTab.value === 'server') {
      historyActiveTab.value = 'local'
    }
  })

  const saveLocalHistory = () => {
    if (!deps.userStore.token) return
    try {
      const trimmedList = localHistory.value.slice(0, MAX_LOCAL_HISTORY).map((item) => ({
        ...item,
        sql: capSqlForStorage(item.sql, MAX_HISTORY_SQL_CHARS)
      }))
      localStorage.setItem(deps.scopedLsKey('dataQuery.history'), JSON.stringify(trimmedList))
    } catch {}
  }

  const recordLocalHistory = (entry: { sql: string; success: boolean; totalRows: number; durationMs: number }) => {
    const trimmedSql = capSqlForStorage((entry.sql || '').trim(), MAX_HISTORY_SQL_CHARS)
    if (!trimmedSql) return
    const newItem: LocalQueryHistoryItem = {
      id: `hist_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
      timestamp: Date.now(),
      instanceId: deps.selectedInstanceId.value,
      instanceName: deps.currentSelectedInstance.value?.name || String(deps.selectedInstanceId.value || ''),
      dbName: deps.selectedDbName.value,
      sql: trimmedSql,
      success: entry.success,
      totalRows: entry.totalRows,
      durationMs: entry.durationMs
    }
    if (localHistory.value.length > 0 && localHistory.value[0].sql.trim() === trimmedSql) {
      localHistory.value.splice(0, 1, newItem)
    } else {
      localHistory.value.unshift(newItem)
      if (localHistory.value.length > MAX_LOCAL_HISTORY) {
        localHistory.value = localHistory.value.slice(0, MAX_LOCAL_HISTORY)
      }
    }
    saveLocalHistory()
  }

  const filteredLocalHistory = computed(() => {
    const kw = localHistoryKeyword.value.trim().toLowerCase()
    if (!kw) return localHistory.value
    return localHistory.value.filter(
      (item) =>
        item.sql.toLowerCase().includes(kw) ||
        item.dbName.toLowerCase().includes(kw) ||
        item.instanceName.toLowerCase().includes(kw)
    )
  })

  const deleteLocalHistoryItem = (id: string) => {
    const idx = localHistory.value.findIndex((item) => item.id === id)
    if (idx !== -1) {
      localHistory.value.splice(idx, 1)
      saveLocalHistory()
    }
  }

  const clearLocalHistory = async () => {
    if (localHistory.value.length === 0) return
    try {
      await ElMessageBox.confirm('确定清空全部本地 SQL 查询历史吗？此操作不可撤销。', '清空本地历史', {
        confirmButtonText: '确认清空',
        cancelButtonText: '取消',
        type: 'warning'
      })
      localHistory.value = []
      saveLocalHistory()
      ElMessage.success('已清空本地查询历史')
    } catch {}
  }

  let serverHistorySeq = 0
  const fetchServerHistory = async () => {
    if (!canViewServerHistory.value) return
    const seq = ++serverHistorySeq
    serverHistoryLoading.value = true
    serverHistoryError.value = ''
    try {
      const currentUsername = deps.userStore.userInfo?.username || ''
      const params: Record<string, any> = { page: 1, size: 30 }
      if (serverHistoryOnlyMine.value && currentUsername) params.username = currentUsername
      if (serverHistoryKeyword.value.trim()) params.keyword = serverHistoryKeyword.value.trim()
      const res: any = await request.get('/v1/audit/query-logs', { params, silentError: true } as any)
      if (seq !== serverHistorySeq) return
      serverHistoryList.value = Array.isArray(res?.data?.records) ? res.data.records : []
      serverHistoryLoaded.value = true
    } catch (err: any) {
      if (seq !== serverHistorySeq) return
      serverHistoryError.value =
        err?.response?.status === 403
          ? '当前账号无权查看服务端查询记录（需要 ADMIN / DBA / AUDITOR 角色）'
          : err?.response?.data?.message || '暂无法加载服务端查询记录，请稍后重试'
      serverHistoryList.value = []
    } finally {
      if (seq === serverHistorySeq) serverHistoryLoading.value = false
    }
  }

  const myHistoryList = ref<any[]>([])
  const myHistoryLoading = ref(false)
  const myHistoryLoaded = ref(false)
  const myHistoryKeyword = ref('')
  let myHistorySeq = 0
  const fetchMyHistory = async () => {
    const seq = ++myHistorySeq
    myHistoryLoading.value = true
    try {
      const params: Record<string, any> = { page: 1, size: 50 }
      if (myHistoryKeyword.value.trim()) params.keyword = myHistoryKeyword.value.trim()
      const res: any = await request.get('/v1/query/my-history', { params })
      if (seq !== myHistorySeq) return
      myHistoryList.value = Array.isArray(res?.data?.records) ? res.data.records : []
      myHistoryLoaded.value = true
    } catch {
      if (seq === myHistorySeq) myHistoryList.value = []
    } finally {
      if (seq === myHistorySeq) myHistoryLoading.value = false
    }
  }

  const savedQueries = ref<SavedQueryItem[]>([])
  const savedLoading = ref(false)
  const savedKeyword = ref('')
  const saveQueryDialogVisible = ref(false)
  const saveQueryTitle = ref('')
  const saveQuerySubmitting = ref(false)

  const filteredSavedQueries = computed(() => {
    const kw = savedKeyword.value.trim().toLowerCase()
    if (!kw) return savedQueries.value
    return savedQueries.value.filter(
      (q) => (q.title || '').toLowerCase().includes(kw) || (q.sqlText || '').toLowerCase().includes(kw)
    )
  })

  const fetchSavedQueries = async () => {
    savedLoading.value = true
    try {
      const res: any = await request.get('/v1/query/saved')
      savedQueries.value = Array.isArray(res?.data) ? res.data : []
    } catch {
      // handled by interceptor
    } finally {
      savedLoading.value = false
    }
  }

  const savedTargetLabel = (q: SavedQueryItem) => {
    if (!q.instanceId) return '未指定实例'
    const inst = deps.instances.value.find((i: any) => String(i.id) === String(q.instanceId))
    return `${inst?.name || `实例 #${q.instanceId}`} / ${q.dbName || '-'}`
  }

  const openSaveQueryDialog = () => {
    if (!deps.currentTab.value?.sql?.trim()) return
    saveQueryTitle.value = ''
    saveQueryDialogVisible.value = true
  }

  const submitSaveQuery = async () => {
    const sql = deps.currentTab.value?.sql?.trim()
    if (!sql || saveQuerySubmitting.value) return
    saveQuerySubmitting.value = true
    try {
      await request.post('/v1/query/saved', {
        title: saveQueryTitle.value.trim(),
        sqlText: sql,
        instanceId: deps.selectedInstanceId.value || null,
        dbName: deps.selectedDbName.value || null
      })
      saveQueryDialogVisible.value = false
      ElMessage.success('已收藏，可在「查询历史 → 我的收藏」里找到')
      void fetchSavedQueries()
    } catch {
      // handled by interceptor
    } finally {
      saveQuerySubmitting.value = false
    }
  }

  const applyHistorySql = (sql: string, target: 'current' | 'new') => {
    const clean = (sql || '').trim()
    if (!clean) return
    if (target === 'new') {
      const tabName = deps.createQueryTab(clean)
      ElMessage.success(`已在新窗口【${tabName}】载入 SQL`)
    } else if (deps.currentTab.value) {
      deps.currentTab.value.sql = clean
      ElMessage.success(`已载入到【${deps.currentTab.value.name}】`)
    }
    historyDrawerVisible.value = false
    nextTick(() => deps.focusEditor())
  }

  const applySavedQuery = async (q: SavedQueryItem, target: 'current' | 'new') => {
    if (q.instanceId && String(q.instanceId) !== String(deps.selectedInstanceId.value)) {
      const inst = deps.instances.value.find((i: any) => String(i.id) === String(q.instanceId))
      if (inst) {
        deps.selectedInstanceId.value = inst.id
        deps.resetTabResultState(deps.currentTab.value)
        await deps.loadDatabases(inst.id, q.dbName || null)
      } else {
        ElMessage.warning('收藏时所在的实例已不可用，SQL 仍会载入到当前实例')
      }
    } else if (q.dbName && q.dbName !== deps.selectedDbName.value && deps.availableDatabases.value.includes(q.dbName)) {
      deps.selectedDbName.value = q.dbName
      deps.resetTabResultState(deps.currentTab.value)
      await deps.loadTablesForDb(q.dbName)
    }
    applyHistorySql(q.sqlText, target)
  }

  const renameSavedQuery = async (q: SavedQueryItem) => {
    try {
      const { value } = await ElMessageBox.prompt('新的名称', '改名', {
        inputValue: q.title,
        inputValidator: (v: string) => (v && v.trim().length > 0 && v.trim().length <= 100) || '名称为 1～100 个字',
        confirmButtonText: '保存',
        cancelButtonText: '取消'
      })
      await request.put(`/v1/query/saved/${q.id}`, {
        title: value.trim(),
        sqlText: q.sqlText,
        instanceId: q.instanceId ?? null,
        dbName: q.dbName ?? null
      })
      ElMessage.success('已改名')
      void fetchSavedQueries()
    } catch {}
  }

  const deleteSavedQuery = async (q: SavedQueryItem) => {
    try {
      await ElMessageBox.confirm(`确定删除收藏「${q.title}」吗？`, '删除收藏', {
        confirmButtonText: '删除',
        cancelButtonText: '取消',
        type: 'warning'
      })
      await request.delete(`/v1/query/saved/${q.id}`)
      savedQueries.value = savedQueries.value.filter((item) => item.id !== q.id)
      ElMessage.success('已删除')
    } catch {}
  }

  const openHistoryDrawer = () => {
    historyDrawerVisible.value = true
    if (historyActiveTab.value === 'server' && canViewServerHistory.value) void fetchServerHistory()
    else if (historyActiveTab.value === 'mine') void fetchMyHistory()
    else if (historyActiveTab.value === 'saved') void fetchSavedQueries()
  }

  const handleHistoryTabChange = (tabName: string | number) => {
    if (tabName === 'server' && canViewServerHistory.value && !serverHistoryLoaded.value) void fetchServerHistory()
    else if (tabName === 'mine' && !myHistoryLoaded.value) void fetchMyHistory()
    else if (tabName === 'saved') void fetchSavedQueries()
  }

  const formatHistoryTime = (value?: string | number): string => {
    if (!value) return '-'
    const d = new Date(value)
    if (Number.isNaN(d.getTime())) return String(value)
    const pad = (n: number) => String(n).padStart(2, '0')
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  }

  return {
    historyDrawerVisible,
    historyActiveTab,
    localHistory,
    localHistoryKeyword,
    filteredLocalHistory,
    canViewServerHistory,
    serverHistoryList,
    serverHistoryLoading,
    serverHistoryError,
    serverHistoryKeyword,
    serverHistoryOnlyMine,
    myHistoryList,
    myHistoryLoading,
    myHistoryKeyword,
    savedQueries,
    savedLoading,
    savedKeyword,
    filteredSavedQueries,
    saveQueryDialogVisible,
    saveQueryTitle,
    saveQuerySubmitting,
    recordLocalHistory,
    deleteLocalHistoryItem,
    clearLocalHistory,
    fetchServerHistory,
    fetchMyHistory,
    fetchSavedQueries,
    savedTargetLabel,
    openSaveQueryDialog,
    submitSaveQuery,
    applyHistorySql,
    applySavedQuery,
    renameSavedQuery,
    deleteSavedQuery,
    openHistoryDrawer,
    handleHistoryTabChange,
    formatHistoryTime
  }
}
