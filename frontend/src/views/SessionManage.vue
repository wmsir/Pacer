<template>
  <div class="session-manage-container page-container">
    <!-- 顶部操作栏 -->
    <div class="header-action">
      <div class="title-area">
        <h2 class="page-title">会话管理与锁等待阻塞诊断</h2>
        <div class="page-subtitle">监控目标数据库当前活动连接、慢查询、锁等待阻塞树与死锁环路复盘，支持一键安全查杀源头阻塞会话</div>
      </div>
      <div class="action-area">
        <el-radio-group v-model="viewMode" size="small" style="margin-right: 12px;" @change="handleViewModeChange">
          <el-radio-button value="list">平铺会话列表</el-radio-button>
          <el-radio-button value="blocking">锁等待阻塞树与死锁复盘</el-radio-button>
        </el-radio-group>

        <el-select
          v-model="selectedInstanceId"
          placeholder="请选择目标数据库实例"
          style="width: 260px; margin-right: 12px;"
          @change="refreshCurrentView"
        >
          <el-option
            v-for="item in instanceList"
            :key="item.id"
            :label="`${item.name} (${item.dbType || 'mysql'})`"
            :value="item.id"
          />
        </el-select>

        <el-switch
          v-model="autoRefresh"
          active-text="自动刷新 (5s)"
          style="margin-right: 12px;"
          @change="handleAutoRefreshChange"
        />

        <el-button :icon="Refresh" :loading="loading || blockingLoading" @click="refreshCurrentView">刷新</el-button>
      </div>
    </div>

    <!-- ==================== 视图 A：平铺会话列表 ==================== -->
    <template v-if="viewMode === 'list'">
      <!-- 统计指标概览 -->
      <el-row :gutter="16" class="metrics-row" v-if="selectedInstanceId">
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">当前活跃连接数</span>
            <span class="m-value">{{ sessions.length }} <small>个</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">正在执行查询 (Query)</span>
            <span class="m-value highlight">{{ queryCount }} <small>个</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">慢执行会话 (≥5s)</span>
            <span class="m-value danger">{{ slowSessionCount }} <small>个</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">空闲等待会话 (Sleep)</span>
            <span class="m-value">{{ sleepCount }} <small>个</small></span>
          </div>
        </el-col>
      </el-row>

      <!-- 会话列表表格 -->
      <div class="table-wrapper">
        <el-table :data="pagedSessions" border stripe style="width: 100%" v-loading="loading">
          <el-table-column prop="id" label="Process ID" width="110" align="center">
            <template #default="scope">
              <span style="font-family: monospace; font-weight: 600;">#{{ scope.row.id }}</span>
            </template>
          </el-table-column>

          <el-table-column prop="user" label="连接用户" width="160" show-overflow-tooltip>
            <template #default="scope">
              <div style="display: flex; align-items: center; gap: 4px;">
                <span style="font-weight: 500;">{{ scope.row.user }}</span>
                <el-tag v-if="isSystemUser(scope.row.user)" size="small" type="warning" effect="plain" style="font-size: 11px; padding: 0 4px;">云/系统</el-tag>
              </div>
            </template>
          </el-table-column>

          <el-table-column prop="host" label="客户端主机 (Host:Port)" width="180" show-overflow-tooltip>
            <template #default="scope">
              <span style="font-family: monospace; font-size: 12px;">{{ scope.row.host }}</span>
            </template>
          </el-table-column>

          <el-table-column prop="db" label="数据库 (DB)" width="140" show-overflow-tooltip>
            <template #default="scope">
              <el-tag size="small" type="info" effect="plain">{{ scope.row.db || '-' }}</el-tag>
            </template>
          </el-table-column>

          <el-table-column prop="command" label="命令 (Command)" width="120" align="center">
            <template #default="scope">
              <el-tag size="small" :type="scope.row.command === 'Query' ? 'danger' : 'info'">
                {{ scope.row.command }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column prop="time" label="耗时 (Time)" width="110" align="center" sortable>
            <template #default="scope">
              <span :style="{ fontWeight: '600', color: scope.row.time >= 5 ? '#F56C6C' : 'var(--c-text)' }">
                {{ scope.row.time }}s
              </span>
            </template>
          </el-table-column>

          <el-table-column prop="state" label="状态 (State)" width="140" show-overflow-tooltip />

          <el-table-column prop="info" label="正在执行的 SQL 语句 (Info)" min-width="260" show-overflow-tooltip>
            <template #default="scope">
              <span v-if="scope.row.info" style="font-family: monospace; font-size: 12px; color: var(--c-accent);">
                {{ scope.row.info }}
              </span>
              <span v-else style="color: var(--c-text-4); font-size: 12px;">(空闲)</span>
            </template>
          </el-table-column>

          <el-table-column label="操作" width="130" fixed="right" align="center">
            <template #default="scope">
              <el-button
                size="small"
                type="danger"
                plain
                :icon="CloseBold"
                @click="handleKillSession(scope.row)"
              >
                Kill 进程
              </el-button>
            </template>
          </el-table-column>
        </el-table>

        <!-- 分页控制栏 -->
        <div class="pagination-bar" style="display: flex; justify-content: flex-end; margin-top: 16px;">
          <el-pagination
            v-model:current-page="currentPage"
            v-model:page-size="pageSize"
            :page-sizes="[10, 20, 50, 100]"
            :total="sessions.length"
            layout="total, sizes, prev, pager, next, jumper"
            background
          />
        </div>
      </div>
    </template>

    <!-- ==================== 视图 B：锁等待阻塞树与死锁复盘 ==================== -->
    <template v-else>
      <el-row :gutter="16" class="metrics-row">
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">Root Blocker 源头持锁数</span>
            <span class="m-value danger">{{ rootBlockerCount }} <small>个</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">级联被阻塞会话总数</span>
            <span class="m-value highlight">{{ totalBlockedCount }} <small>个</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">最大锁等待链路深度</span>
            <span class="m-value">{{ maxBlockingDepth }} <small>层</small></span>
          </div>
        </el-col>
        <el-col :span="6">
          <div class="metric-card">
            <span class="m-label">捕获最近死锁环路</span>
            <span class="m-value" :class="{ danger: deadlockCycles.length > 0 }">
              {{ deadlockCycles.length }} <small>起</small>
            </span>
          </div>
        </el-col>
      </el-row>

      <el-card shadow="never" class="blocking-card" v-loading="blockingLoading">
        <template #header>
          <div class="blocking-card-head">
            <div>
              <strong>锁等待阻塞血缘拓扑树 (Lock Blocking Tree)</strong>
              <span class="blocking-sub">按阻塞链自动归纳根节点与级联阻塞计数，优先定位并查杀红色 Root Blocker 源头持锁会话</span>
            </div>
            <el-tag v-if="blockingProbeHint" size="small" type="info" effect="plain">{{ blockingProbeHint }}</el-tag>
          </div>
        </template>

        <div v-if="blockingNodes.length > 0" class="blocking-tree-list">
          <div
            v-for="node in blockingNodes"
            :key="`${node.sessionId}-${node.depth}`"
            class="blocking-node-row"
            :class="{ 'is-root-blocker': node.isRootBlocker }"
            :style="{ marginLeft: `${Math.min(node.depth, 6) * 26}px` }"
          >
            <div class="blocking-node-top">
              <span v-if="node.depth > 0" class="tree-branch-glyph">└─</span>
              <el-tag v-if="node.isRootBlocker" size="small" type="danger" effect="dark">
                ROOT BLOCKER 源头持锁
              </el-tag>
              <el-tag v-else size="small" type="warning" effect="plain">
                等待中 (层级 {{ node.depth }})
              </el-tag>
              <strong class="mono-id">#{{ node.sessionId }}</strong>
              <el-tag
                v-if="node.downstreamBlockedCount > 0"
                size="small"
                type="danger"
                effect="plain"
              >
                级联阻塞 {{ node.downstreamBlockedCount }} 个下游会话
              </el-tag>
              <span class="node-meta-txt">
                用户：<b>{{ node.user || '-' }}</b> · 库：<b>{{ node.db || '-' }}</b> · 等待：<b>{{ node.waitSeconds ?? 0 }}s</b>
              </span>
              <span v-if="node.blockingSessionId" class="node-meta-txt">
                等待持锁会话：<code>#{{ node.blockingSessionId }}</code>
              </span>
              <el-button
                size="small"
                :type="node.isRootBlocker ? 'danger' : 'warning'"
                plain
                style="margin-left: auto;"
                @click="handleKillBlockingNode(node)"
              >
                {{ node.isRootBlocker ? '安全查杀源头会话' : '终止此会话' }}
              </el-button>
            </div>
            <div class="blocking-node-body">
              <el-tag v-if="node.lockMode || node.waitEvent" size="small" type="info" effect="plain">
                {{ node.lockMode || node.waitEvent }}
              </el-tag>
              <code class="blocking-sql">{{ node.sqlText || '(未捕获 SQL 或事务空闲持锁)' }}</code>
            </div>
          </div>
        </div>
        <el-empty v-else description="当前实例健康：未检测到活跃锁等待阻塞链" :image-size="68" />
      </el-card>

      <!-- 最近死锁环路详情卡片 -->
      <el-card shadow="never" class="deadlock-card" style="margin-top: 16px;" v-loading="blockingLoading">
        <template #header>
          <div class="blocking-card-head">
            <strong>最近死锁事务环路复盘 (Deadlock Cycle Analysis)</strong>
            <el-tag size="small" :type="deadlockCycles.length > 0 ? 'danger' : 'success'">
              {{ deadlockCycles.length > 0 ? `检测到 ${deadlockCycles.length} 起死锁记录` : '近期无死锁记录' }}
            </el-tag>
          </div>
        </template>

        <div v-if="deadlockCycles.length > 0" class="deadlock-list">
          <div v-for="(cycle, idx) in deadlockCycles" :key="idx" class="deadlock-item-card">
            <div class="deadlock-item-head">
              <div>
                <strong>死锁事件 #{{ idx + 1 }}</strong>
                <span class="node-meta-txt" style="margin-left: 10px;">发生时间：{{ cycle.timestamp || '-' }}</span>
              </div>
              <el-tag v-if="cycle.victimSessionId || cycle.victimTrxId" size="small" type="danger" effect="dark">
                回滚牺牲事务：{{ cycle.victimTrxId || `#${cycle.victimSessionId}` }}
              </el-tag>
            </div>
            <p v-if="cycle.summary" class="deadlock-summary">{{ cycle.summary }}</p>
            <div class="deadlock-cycle-diagram" v-if="cycle.transactions && cycle.transactions.length > 0">
              <div v-for="(tx, tIdx) in cycle.transactions" :key="tIdx" class="deadlock-tx-box">
                <div class="deadlock-tx-head">
                  <el-tag size="small" type="primary" effect="plain">事务 {{ tx.trxId || Number(tIdx) + 1 }}</el-tag>
                  <span v-if="tx.sessionId" class="mono-id">会话 #{{ tx.sessionId }}</span>
                </div>
                <div class="deadlock-lock-line" v-if="tx.holdsLock">
                  <span class="lock-lbl">持有锁：</span><code>{{ tx.holdsLock }}</code>
                </div>
                <div class="deadlock-lock-line" v-if="tx.waitsForLock">
                  <span class="lock-lbl warn">等待锁：</span><code>{{ tx.waitsForLock }}</code>
                </div>
                <pre class="deadlock-sql">{{ tx.sqlText || '(无 SQL 文本)' }}</pre>
              </div>
            </div>
          </div>
        </div>
        <el-empty v-else description="当前实例暂未捕获到最近死锁环路信息" :image-size="60" />
      </el-card>
    </template>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, CloseBold } from '@element-plus/icons-vue'
import request from '../utils/request'

interface SessionItem {
  id: number
  user: string
  host: string
  db: string
  command: string
  time: number
  state: string
  info: string
}

interface BlockingNodeItem {
  sessionId: number | string
  blockingSessionId?: number | string | null
  depth: number
  isRootBlocker: boolean
  downstreamBlockedCount: number
  user?: string
  host?: string
  db?: string
  waitSeconds?: number
  lockMode?: string
  waitEvent?: string
  sqlText?: string
}

const viewMode = ref<'list' | 'blocking'>('list')
const loading = ref(false)
const blockingLoading = ref(false)
const autoRefresh = ref(false)
const timer = ref<any>(null)
const selectedInstanceId = ref<number | null>(null)
const instanceList = ref<any[]>([])
const sessions = ref<SessionItem[]>([])
const blockingTreeRaw = ref<any>(null)

const currentPage = ref(1)
const pageSize = ref(10)

const pagedSessions = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value
  return sessions.value.slice(start, start + pageSize.value)
})

const queryCount = computed(() => sessions.value.filter((s) => s.command === 'Query').length)
const slowSessionCount = computed(() => sessions.value.filter((s) => s.time >= 5 && s.command === 'Query').length)
const sleepCount = computed(() => sessions.value.filter((s) => s.command === 'Sleep').length)

const blockingNodes = computed<BlockingNodeItem[]>(() => {
  const raw = blockingTreeRaw.value
  if (!raw) return []
  const list = Array.isArray(raw.nodes)
    ? raw.nodes
    : Array.isArray(raw.blockingTree)
      ? raw.blockingTree
      : Array.isArray(raw.tree)
        ? raw.tree
        : []
  return list.map((n: any) => ({
    sessionId: n.sessionId ?? n.id ?? n.pid ?? '',
    blockingSessionId: n.blockingSessionId ?? n.blockerId ?? n.parentSessionId ?? null,
    depth: Number(n.depth ?? (n.isRootBlocker ? 0 : 1)),
    isRootBlocker: Boolean(n.isRootBlocker ?? n.rootBlocker),
    downstreamBlockedCount: Number(n.downstreamBlockedCount ?? n.blockedCount ?? 0),
    user: n.user || n.username || '',
    host: n.host || '',
    db: n.db || n.dbName || '',
    waitSeconds: Number(n.waitSeconds ?? n.waitTimeSec ?? n.time ?? 0),
    lockMode: n.lockMode || n.lockType || '',
    waitEvent: n.waitEvent || n.state || '',
    sqlText: n.sqlText || n.query || n.info || ''
  }))
})

const deadlockCycles = computed<any[]>(() => {
  const raw = blockingTreeRaw.value
  if (!raw) return []
  if (Array.isArray(raw.deadlocks)) return raw.deadlocks
  if (Array.isArray(raw.deadlockCycles)) return raw.deadlockCycles
  if (raw.latestDeadlock && typeof raw.latestDeadlock === 'object') return [raw.latestDeadlock]
  return []
})

const blockingProbeHint = computed(() => blockingTreeRaw.value?.probeStatus || blockingTreeRaw.value?.message || '')

const rootBlockerCount = computed(() => blockingNodes.value.filter((n) => n.isRootBlocker).length)
const totalBlockedCount = computed(() => blockingNodes.value.filter((n) => !n.isRootBlocker).length)
const maxBlockingDepth = computed(() =>
  blockingNodes.value.reduce((acc, n) => Math.max(acc, n.depth), 0)
)

const isSystemUser = (user: string) => {
  if (!user) return false
  const u = user.toLowerCase()
  return u === 'aliyun_root' || u === 'system user' || u === 'event_scheduler' || u.startsWith('rds_')
}

const fetchInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instanceList.value = Array.isArray(res.data) ? res.data : []
    if (instanceList.value.length > 0 && !selectedInstanceId.value) {
      selectedInstanceId.value = instanceList.value[0].id
      refreshCurrentView()
    }
  } catch {
    ElMessage.error('获取实例列表失败')
  }
}

const fetchSessions = async (silent = false) => {
  if (!selectedInstanceId.value) return
  if (!silent) loading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${selectedInstanceId.value}/sessions`)
    sessions.value = Array.isArray(res.data) ? res.data : []
  } catch {
    if (!silent) ElMessage.error('获取活动会话列表失败')
  } finally {
    loading.value = false
  }
}

const fetchBlockingTree = async (silent = false) => {
  if (!selectedInstanceId.value) return
  if (!silent) blockingLoading.value = true
  try {
    const res: any = await request.get('/v1/power-ops/blocking-tree', {
      params: { instanceId: selectedInstanceId.value }
    })
    blockingTreeRaw.value = res?.data || null
  } catch {
    if (!silent) blockingTreeRaw.value = null
  } finally {
    blockingLoading.value = false
  }
}

const refreshCurrentView = (silent = false) => {
  if (viewMode.value === 'blocking') {
    void fetchBlockingTree(Boolean(silent))
  } else {
    void fetchSessions(Boolean(silent))
  }
}

const handleViewModeChange = () => {
  refreshCurrentView(false)
}

const handleAutoRefreshChange = (val: boolean) => {
  if (timer.value) {
    clearInterval(timer.value)
    timer.value = null
  }
  if (val) {
    timer.value = setInterval(() => {
      refreshCurrentView(true)
    }, 5000)
  }
}

const handleKillSession = async (row: SessionItem) => {
  try {
    await ElMessageBox.confirm(
      `确认强制终止会话 #${row.id}（用户: ${row.user}，执行命令: ${row.command}，耗时: ${row.time}s）吗？`,
      '终止会话确认',
      {
        type: 'warning',
        confirmButtonText: '确定 Kill',
        cancelButtonText: '取消',
        confirmButtonClass: 'el-button--danger'
      }
    )

    await request.post(`/v1/instance/${selectedInstanceId.value}/sessions/${row.id}/kill`)
    ElMessage.success(`会话 #${row.id} 已成功终止`)
    fetchSessions()
  } catch (err: any) {
    if (err !== 'cancel') {
      ElMessage.error(err.response?.data?.message || err.message || '终止会话失败')
    }
  }
}

const handleKillBlockingNode = async (node: BlockingNodeItem) => {
  const downstreamTip =
    node.downstreamBlockedCount > 0
      ? `该源头会话正在阻塞下游 ${node.downstreamBlockedCount} 个会话，查杀后将立即释放锁资源。`
      : '确认终止该会话吗？'
  try {
    await ElMessageBox.confirm(
      `${downstreamTip}\n会话 #${node.sessionId}（用户：${node.user || '-'}，库：${node.db || '-'}）`,
      node.isRootBlocker ? '安全查杀 Root Blocker 源头会话' : '终止等待会话确认',
      {
        type: 'warning',
        confirmButtonText: '确认查杀',
        cancelButtonText: '取消',
        confirmButtonClass: 'el-button--danger'
      }
    )
    await request.post(`/v1/instance/${selectedInstanceId.value}/sessions/${encodeURIComponent(String(node.sessionId))}/kill`)
    ElMessage.success(`已安全查杀会话 #${node.sessionId}`)
    void fetchBlockingTree()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '查杀会话失败')
    }
  }
}

onMounted(() => {
  fetchInstances()
})

onUnmounted(() => {
  if (timer.value) {
    clearInterval(timer.value)
  }
})
</script>

<style scoped>
.header-action {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
  flex-wrap: wrap;
  gap: 12px;
}

.page-subtitle {
  font-size: 13px;
  color: var(--c-text-3);
  margin-top: 4px;
}

.action-area {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.metrics-row {
  margin-bottom: 20px;
}

.metric-card {
  background: var(--c-surface);
  padding: 14px 18px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
}

.metric-card .m-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.metric-card .m-value {
  font-size: 22px;
  font-weight: 700;
  color: var(--c-text);
  margin-top: 6px;
}

.metric-card .m-value.highlight {
  color: var(--c-accent);
}

.metric-card .m-value.danger {
  color: var(--c-danger);
}

.metric-card .m-value small {
  font-size: 13px;
  font-weight: normal;
  color: var(--c-text-3);
}

.table-wrapper {
  background: var(--c-surface);
  border-radius: 8px;
  overflow-x: auto;
}

.blocking-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.blocking-sub {
  margin-left: 10px;
  font-size: 12px;
  color: var(--c-text-3);
  font-weight: normal;
}

.blocking-tree-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.blocking-node-row {
  border: 1px solid var(--c-border);
  border-left: 4px solid #f59e0b;
  border-radius: 8px;
  padding: 10px 14px;
  background: var(--c-muted-bg);
}

.blocking-node-row.is-root-blocker {
  border-left-color: #ef4444;
  background: rgba(239, 68, 68, 0.06);
  border-color: rgba(239, 68, 68, 0.35);
}

.blocking-node-top {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.tree-branch-glyph {
  font-family: monospace;
  color: var(--c-text-3);
}

.mono-id {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 13px;
}

.node-meta-txt {
  font-size: 12px;
  color: var(--c-text-2);
}

.blocking-node-body {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}

.blocking-sql {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  color: var(--c-accent);
  word-break: break-all;
}

.deadlock-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.deadlock-item-card {
  border: 1px solid rgba(239, 68, 68, 0.3);
  border-radius: 8px;
  padding: 12px 14px;
  background: var(--c-muted-bg);
}

.deadlock-item-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}

.deadlock-summary {
  margin: 0 0 10px;
  font-size: 12.5px;
  color: var(--c-text-2);
}

.deadlock-cycle-diagram {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 10px;
}

.deadlock-tx-box {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 10px;
  background: var(--c-surface);
}

.deadlock-tx-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.deadlock-lock-line {
  font-size: 12px;
  margin-bottom: 4px;
  color: var(--c-text-2);
  word-break: break-all;
}

.lock-lbl {
  font-weight: 600;
  color: var(--c-success);
}

.lock-lbl.warn {
  color: var(--c-danger);
}

.deadlock-sql {
  margin: 6px 0 0;
  padding: 8px;
  border-radius: 4px;
  background: #0f172a;
  color: #e2e8f0;
  font-size: 11.5px;
  overflow-x: auto;
  white-space: pre-wrap;
}
</style>
