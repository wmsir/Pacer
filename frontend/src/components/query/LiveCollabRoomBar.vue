<template>
  <div class="collab-room-bar">
    <!-- 紧凑状态横条 -->
    <div class="collab-strip">
      <div class="collab-strip-left">
        <el-tag size="small" :type="activeRoom ? 'success' : 'info'" effect="dark">
          {{ activeRoom ? `实时协作室 · ${activeRoom.roomCode}` : '多人实时协作排查' }}
        </el-tag>
        <template v-if="activeRoom">
          <strong class="room-title-inline">{{ activeRoom.title }}</strong>
          <div class="cursor-badges">
            <el-tag
              v-for="peer in peerCursors"
              :key="peer.username"
              size="small"
              :type="peer.username === currentUsername ? 'primary' : 'warning'"
              effect="light"
            >
              {{ peer.username }} · L{{ peer.line }}:C{{ peer.column }}
            </el-tag>
          </div>
        </template>
        <span v-else class="muted-sub">支持团队共享 SQL 编辑、队友光标位置徽标、行内批注与共享查询快照</span>
      </div>

      <div class="collab-strip-right">
        <template v-if="activeRoom">
          <el-button size="small" type="primary" plain :loading="syncing" @click="syncRoomState">
            同步当前 SQL 与光标
          </el-button>
          <el-button size="small" type="success" plain :loading="executingShared" @click="executeSharedSql">
            共享执行并广播快照
          </el-button>
          <el-button size="small" plain @click="panelExpanded = !panelExpanded">
            {{ panelExpanded ? '收起协作详情' : `批注(${annotations.length}) / 快照` }}
          </el-button>
          <el-button size="small" link type="danger" @click="leaveRoom">退出房间</el-button>
        </template>
        <template v-else>
          <el-button size="small" type="primary" plain @click="openPanelAndLoadRooms">
            创建 / 加入协作排查室
          </el-button>
        </template>
      </div>
    </div>

    <!-- 展开后的房间管理 / 批注 / 共享快照面板 -->
    <div v-if="panelExpanded" class="collab-expanded-panel">
      <template v-if="!activeRoom">
        <div class="collab-join-grid">
          <!-- 创建协作室 -->
          <div class="collab-box">
            <div class="box-title">创建多人协作排查室</div>
            <div class="box-row">
              <el-input v-model="createTitle" size="small" placeholder="输入排查主题，如：订单慢查询联合排障" />
              <el-button size="small" type="primary" :loading="creating" @click="createRoom">创建房间</el-button>
            </div>
          </div>

          <!-- 按房间码加入 -->
          <div class="collab-box">
            <div class="box-title">凭房间码加入</div>
            <div class="box-row">
              <el-input v-model="joinCodeInput" size="small" placeholder="输入房间码（如 RM-8A2F）" />
              <el-button size="small" type="success" :loading="loadingRooms" @click="joinByCode">加入</el-button>
            </div>
          </div>
        </div>

        <div class="active-rooms-list" v-loading="loadingRooms">
          <div class="rooms-list-head">
            <span>当前实例活跃协作室 ({{ rooms.length }})</span>
            <el-button size="small" link @click="loadRooms">刷新</el-button>
          </div>
          <div v-if="rooms.length > 0" class="room-cards">
            <div v-for="rm in rooms" :key="rm.roomCode || rm.id" class="room-card">
              <div>
                <b>{{ rm.title }}</b>
                <div class="muted-sub">房间码：<code>{{ rm.roomCode }}</code> · 主持人：{{ rm.hostUsername }} · 库：{{ rm.dbName }}</div>
              </div>
              <el-button size="small" type="primary" plain @click="enterRoom(rm)">进入协作</el-button>
            </div>
          </div>
          <div v-else class="muted-sub">暂无活跃协作室，可在上方新建房间并分享房间码给队友。</div>
        </div>
      </template>

      <template v-else>
        <el-row :gutter="12">
          <!-- 左侧：行内协作批注 -->
          <el-col :xs="24" :md="12">
            <div class="collab-box">
              <div class="box-title">SQL 行内批注 ({{ annotations.length }})</div>
              <div class="box-row" style="margin-bottom: 8px;">
                <el-input-number v-model="newNoteLine" :min="1" :max="9999" size="small" style="width: 90px;" />
                <el-input v-model="newNoteText" size="small" placeholder="填写该行 SQL 的排查意见或索引批注..." @keydown.enter.prevent="addAnnotation" />
                <el-button size="small" type="primary" @click="addAnnotation">添加批注</el-button>
              </div>
              <div class="notes-list">
                <div v-for="(note, idx) in annotations" :key="`nt-${idx}`" class="note-item">
                  <el-tag size="small" type="info" effect="plain">L{{ note.line }}</el-tag>
                  <b>{{ note.author }}</b>
                  <span>{{ note.text }}</span>
                </div>
                <div v-if="annotations.length === 0" class="muted-sub">暂无行内批注，可在上方添加并自动同步给队友。</div>
              </div>
            </div>
          </el-col>

          <!-- 右侧：共享 SQL 与共享结果快照 -->
          <el-col :xs="24" :md="12">
            <div class="collab-box">
              <div class="rooms-list-head">
                <span class="box-title" style="margin-bottom: 0;">共享 SQL 与结果快照</span>
                <div>
                  <el-button size="small" link type="primary" @click="pullSharedSqlToEditor">拉取共享 SQL</el-button>
                  <el-button size="small" link @click="copyRoomCode">复制房间码</el-button>
                </div>
              </div>
              <pre class="mini-sql-box">{{ activeRoom.sharedSql || currentSql || '-- 尚未同步 SQL' }}</pre>
              <div v-if="sharedSnapshotSummary" class="snapshot-summary">
                <span>最近共享结果：<b>{{ sharedSnapshotSummary.totalRows }}</b> 行 · 耗时 <b>{{ sharedSnapshotSummary.durationMs }}ms</b></span>
                <el-button size="small" type="success" link @click="applySnapshotToGrid">载入结果网格</el-button>
              </div>
            </div>
          </el-col>
        </el-row>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'

interface PeerCursor {
  username: string
  line: number
  column: number
  updatedAt?: string
}

interface RoomAnnotation {
  line: number
  author: string
  text: string
  createdAt?: string
}

const props = withDefaults(
  defineProps<{
    instanceId?: string | number | ''
    dbName?: string
    currentSql?: string
    cursorLine?: number
    cursorColumn?: number
    currentUsername?: string
  }>(),
  {
    instanceId: '',
    dbName: '',
    currentSql: '',
    cursorLine: 1,
    cursorColumn: 1,
    currentUsername: 'me'
  }
)

const emit = defineEmits<{
  (e: 'apply-shared-sql', sql: string): void
  (e: 'apply-shared-result', payload: { sql: string; result: any }): void
}>()

const panelExpanded = ref(false)
const loadingRooms = ref(false)
const creating = ref(false)
const syncing = ref(false)
const executingShared = ref(false)

const rooms = ref<any[]>([])
const activeRoom = ref<any>(null)
const createTitle = ref('')
const joinCodeInput = ref('')
const newNoteLine = ref(1)
const newNoteText = ref('')
let pollTimer: ReturnType<typeof setInterval> | null = null

const parseJsonSafe = <T>(raw: unknown, fallback: T): T => {
  if (!raw) return fallback
  if (typeof raw !== 'string') return raw as T
  try {
    return JSON.parse(raw) as T
  } catch {
    return fallback
  }
}

const peerCursors = computed<PeerCursor[]>(() => {
  const raw = activeRoom.value?.cursorMap ?? activeRoom.value?.cursorMapJson
  const map = parseJsonSafe<Record<string, any>>(raw, {})
  const list: PeerCursor[] = []
  for (const [user, pos] of Object.entries(map)) {
    if (!pos || typeof pos !== 'object') continue
    list.push({
      username: user,
      line: Number(pos.line ?? pos.lineNumber ?? 1),
      column: Number(pos.column ?? 1),
      updatedAt: pos.updatedAt
    })
  }
  if (list.length === 0 && activeRoom.value) {
    list.push({
      username: props.currentUsername || 'me',
      line: props.cursorLine || 1,
      column: props.cursorColumn || 1
    })
  }
  return list
})

const annotations = computed<RoomAnnotation[]>(() => {
  const raw = activeRoom.value?.annotations ?? activeRoom.value?.annotationsJson
  const arr = parseJsonSafe<any[]>(raw, [])
  return Array.isArray(arr) ? arr : []
})

const sharedSnapshot = computed<any>(() => {
  const raw = activeRoom.value?.lastResultSnapshot ?? activeRoom.value?.lastResultSnapshotJson
  return parseJsonSafe<any>(raw, null)
})

const sharedSnapshotSummary = computed(() => {
  const snap = sharedSnapshot.value
  if (!snap || typeof snap !== 'object') return null
  const rows = Array.isArray(snap.rows) ? snap.rows : []
  return {
    totalRows: Number(snap.totalRows ?? rows.length),
    durationMs: Number(snap.durationMs ?? 0)
  }
})

const stopRoomPolling = () => {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

const startRoomPolling = () => {
  stopRoomPolling()
  pollTimer = setInterval(() => {
    if (activeRoom.value?.roomCode) {
      void refreshActiveRoomSilent()
    }
  }, 5000)
}

const loadRooms = async () => {
  loadingRooms.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/collab-rooms', {
      params: { instanceId: props.instanceId || undefined }
    })
    rooms.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    rooms.value = []
  } finally {
    loadingRooms.value = false
  }
}

const refreshActiveRoomSilent = async () => {
  if (!activeRoom.value?.roomCode) return
  try {
    const res: any = await request.get(
      `/v1/nextgen-gov/collab-rooms/${encodeURIComponent(String(activeRoom.value.roomCode))}`,
      { silentError: true } as any
    )
    if (res?.data && res.data.roomCode) {
      activeRoom.value = res.data
    }
  } catch {
    // ignore transient poll failure
  }
}

const openPanelAndLoadRooms = () => {
  panelExpanded.value = !panelExpanded.value
  if (panelExpanded.value) {
    void loadRooms()
  }
}

const enterRoom = (rm: any) => {
  activeRoom.value = rm
  panelExpanded.value = true
  startRoomPolling()
  if (rm.sharedSql && rm.sharedSql.trim()) {
    emit('apply-shared-sql', rm.sharedSql)
  }
  ElMessage.success(`已加入多人协作排查室【${rm.title || rm.roomCode}】`)
}

const createRoom = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先在上方选择目标实例与数据库')
    return
  }
  creating.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/collab-rooms', {
      title: createTitle.value.trim() || `${props.dbName} 联合排查室`,
      instanceId: props.instanceId,
      dbName: props.dbName,
      sharedSql: props.currentSql || ''
    })
    if (res?.data) {
      createTitle.value = ''
      enterRoom(res.data)
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '创建协作排查室失败')
  } finally {
    creating.value = false
  }
}

const joinByCode = async () => {
  const code = joinCodeInput.value.trim()
  if (!code) {
    ElMessage.warning('请输入房间码')
    return
  }
  loadingRooms.value = true
  try {
    const res: any = await request.get(`/v1/nextgen-gov/collab-rooms/${encodeURIComponent(code)}`)
    if (res?.data) {
      enterRoom(res.data)
      joinCodeInput.value = ''
      return
    }
  } catch {
    // fallback to list search
  } finally {
    loadingRooms.value = false
  }
  await loadRooms()
  const hit = rooms.value.find((r) => String(r.roomCode || '').toLowerCase() === code.toLowerCase())
  if (hit) {
    enterRoom(hit)
    joinCodeInput.value = ''
  } else {
    ElMessage.warning(`未找到房间码为「${code}」的活跃协作室`)
  }
}

const syncRoomState = async (overrideAnnotations?: RoomAnnotation[]) => {
  if (!activeRoom.value?.roomCode) return
  syncing.value = true
  try {
    const cursorMap = parseJsonSafe<Record<string, any>>(
      activeRoom.value.cursorMap ?? activeRoom.value.cursorMapJson,
      {}
    )
    cursorMap[props.currentUsername || 'me'] = {
      line: props.cursorLine || 1,
      column: props.cursorColumn || 1,
      updatedAt: new Date().toISOString()
    }
    const nextNotes = overrideAnnotations ?? annotations.value
    const res: any = await request.post(
      `/v1/nextgen-gov/collab-rooms/${encodeURIComponent(String(activeRoom.value.roomCode))}/sync-state`,
      {
        sharedSql: props.currentSql || activeRoom.value.sharedSql || '',
        cursorLine: props.cursorLine || 1,
        cursorColumn: props.cursorColumn || 1,
        cursorMapJson: JSON.stringify(cursorMap),
        annotationsJson: JSON.stringify(nextNotes),
        annotations: nextNotes
      }
    )
    if (res?.data) {
      activeRoom.value = res.data
    }
    ElMessage.success('已同步共享 SQL、光标位置与协作批注')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '同步协作状态失败')
  } finally {
    syncing.value = false
  }
}

const addAnnotation = async () => {
  if (!newNoteText.value.trim() || !activeRoom.value) return
  const next = [
    ...annotations.value,
    {
      line: newNoteLine.value || props.cursorLine || 1,
      author: props.currentUsername || 'me',
      text: newNoteText.value.trim(),
      createdAt: new Date().toISOString()
    }
  ]
  newNoteText.value = ''
  await syncRoomState(next)
}

const executeSharedSql = async () => {
  if (!activeRoom.value?.roomCode) return
  const sqlToRun = (props.currentSql || activeRoom.value.sharedSql || '').trim()
  if (!sqlToRun) {
    ElMessage.warning('请先编写待共享执行的只读 SQL')
    return
  }
  executingShared.value = true
  try {
    const res: any = await request.post(
      `/v1/nextgen-gov/collab-rooms/${encodeURIComponent(String(activeRoom.value.roomCode))}/execute-shared`,
      { sql: sqlToRun }
    )
    const d = res?.data || {}
    if (d.room) activeRoom.value = d.room
    const resultObj = d.result || d
    emit('apply-shared-result', { sql: sqlToRun, result: resultObj })
    ElMessage.success('共享只读 SQL 执行完成并已广播结果快照')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '共享执行失败')
  } finally {
    executingShared.value = false
  }
}

const pullSharedSqlToEditor = () => {
  if (activeRoom.value?.sharedSql) {
    emit('apply-shared-sql', activeRoom.value.sharedSql)
    ElMessage.success('已将房间最新共享 SQL 同步到当前编辑器')
  }
}

const applySnapshotToGrid = () => {
  if (sharedSnapshot.value) {
    emit('apply-shared-result', {
      sql: activeRoom.value?.sharedSql || props.currentSql || '',
      result: sharedSnapshot.value
    })
    ElMessage.success('已将协作室结果快照载入数据网格')
  }
}

const copyRoomCode = async () => {
  if (!activeRoom.value?.roomCode) return
  try {
    await navigator.clipboard.writeText(String(activeRoom.value.roomCode))
    ElMessage.success(`已复制房间码 ${activeRoom.value.roomCode}`)
  } catch {
    ElMessage.warning('复制失败，请手动复制房间码')
  }
}

const leaveRoom = () => {
  stopRoomPolling()
  activeRoom.value = null
  panelExpanded.value = false
  ElMessage.info('已退出多人协作排查室')
}

onBeforeUnmount(() => {
  stopRoomPolling()
})
</script>

<style scoped>
.collab-room-bar {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-surface);
  margin-bottom: 10px;
  overflow: hidden;
}
.collab-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 7px 12px;
  background: var(--c-muted-bg);
}
.collab-strip-left,
.collab-strip-right,
.cursor-badges {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.room-title-inline {
  font-size: 13px;
  color: var(--c-text);
}
.collab-expanded-panel {
  padding: 12px;
  border-top: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.collab-join-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 10px;
}
.collab-box {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 10px;
  background: var(--c-muted-bg);
}
.box-title {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--c-text);
  margin-bottom: 8px;
}
.box-row {
  display: flex;
  gap: 6px;
  align-items: center;
}
.active-rooms-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rooms-list-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12.5px;
  font-weight: 600;
  margin-bottom: 4px;
}
.room-cards {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.room-card {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-surface);
}
.notes-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 145px;
  overflow-y: auto;
}
.note-item {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  padding: 4px 6px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
}
.mini-sql-box {
  margin: 0;
  padding: 8px;
  border-radius: 6px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
  max-height: 110px;
  overflow: auto;
  white-space: pre-wrap;
}
.snapshot-summary {
  margin-top: 6px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  color: var(--c-text-2);
}
.muted-sub {
  font-size: 12px;
  color: var(--c-text-3);
}
</style>
