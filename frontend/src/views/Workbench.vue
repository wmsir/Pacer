<template>
  <main class="workbench-page page-container" aria-labelledby="workbench-heading">
    <!-- 顶部角色问候与快捷动作栏 -->
    <header class="wb-hero">
      <div class="wb-hero-left">
        <div class="wb-greeting-row">
          <h1 id="workbench-heading" class="wb-title">你好，{{ userDisplayName }}</h1>
          <el-tag size="small" effect="plain" type="primary">{{ roleViewBadge }}</el-tag>
        </div>
        <p class="wb-subtitle">
          当前可访问 <b>{{ summary.accessibleInstanceCount }}</b> 个数据库实例 · 按 Ctrl+K / ⌘K 可随时跨工单、实例、库表与收藏全局跳转
        </p>
      </div>
      <div class="wb-hero-actions">
        <el-button
          v-if="userStore.hasPermission('/ticket-create')"
          type="primary"
          :icon="EditPen"
          @click="router.push('/ticket-create')"
        >
          新建变更工单
        </el-button>
        <el-button
          v-if="userStore.hasPermission('/data-query')"
          :icon="Search"
          @click="router.push('/data-query')"
        >
          数据查询台
        </el-button>
        <el-button
          v-if="userStore.isAdmin || userStore.hasPermission('/dashboard')"
          plain
          :icon="Odometer"
          @click="router.push('/dashboard')"
        >
          全局运维大盘
        </el-button>
        <el-button :icon="Refresh" :loading="loading" @click="loadSummary">刷新</el-button>
      </div>
    </header>

    <!-- 关键指标概览卡片 -->
    <section class="wb-kpi-grid" aria-label="个人工作台核心指标">
      <article class="wb-kpi-card" @click="router.push('/ticket-list')">
        <span class="kpi-label">我的在途工单</span>
        <strong class="kpi-value">{{ summary.myActiveTickets.length }}</strong>
        <span class="kpi-foot">点击查看全部工单进度</span>
      </article>
      <article
        v-if="summary.isApprover"
        class="wb-kpi-card"
        :class="{ 'is-highlight': summary.pendingApprovals.length > 0 }"
      >
        <span class="kpi-label">待我审批工单</span>
        <strong class="kpi-value">{{ summary.pendingApprovals.length }}</strong>
        <span class="kpi-foot">
          高危 {{ summary.pendingRiskCounts.HIGH || 0 }} · 中危 {{ summary.pendingRiskCounts.MEDIUM || 0 }} · 低危 {{ summary.pendingRiskCounts.LOW || 0 }}
        </span>
      </article>
      <article class="wb-kpi-card" @click="router.push('/query-access')">
        <span class="kpi-label">生效中库表权限</span>
        <strong class="kpi-value">{{ summary.expiringGrants.length }}</strong>
        <span class="kpi-foot">
          {{ expiringSoonCount > 0 ? `${expiringSoonCount} 项将在 24 小时内到期` : '全部权限均在有效期内' }}
        </span>
      </article>
      <article class="wb-kpi-card" @click="router.push('/data-query')">
        <span class="kpi-label">我的收藏 SQL</span>
        <strong class="kpi-value">{{ summary.savedQueries.length }}</strong>
        <span class="kpi-foot">支持一键带库载入查询控制台</span>
      </article>
    </section>

    <!-- 审批人 / 技术主管 / DBA 视角：按风险分级聚合的待审工作台 + 低风险批量审批 -->
    <section
      v-if="summary.isApprover"
      class="wb-section-card"
      aria-labelledby="wb-pending-heading"
    >
      <div class="wb-card-header">
        <div class="wb-card-title-wrap">
          <h2 id="wb-pending-heading" class="wb-card-title">批量待审工作台</h2>
          <div class="risk-filter-pills" role="tablist" aria-label="按风险等级筛选待审工单">
            <button
              v-for="tab in riskTabs"
              :key="tab.value"
              type="button"
              role="tab"
              :aria-selected="selectedRiskFilter === tab.value"
              class="risk-pill-btn"
              :class="{ active: selectedRiskFilter === tab.value, [`risk-${tab.value.toLowerCase()}`]: true }"
              @click="selectedRiskFilter = tab.value"
            >
              {{ tab.label }} ({{ tab.count }})
            </button>
          </div>
        </div>
        <div class="wb-batch-actions" v-if="summary.pendingApprovals.length > 0">
          <el-input
            v-model="batchComment"
            size="small"
            placeholder="批量审批意见（可选）"
            style="width: 200px;"
            clearable
          />
          <el-button
            type="success"
            size="small"
            :disabled="selectedBatchIds.length === 0"
            :loading="batchApproving"
            @click="handleBatchApprove"
          >
            批量通过已选低风险 ({{ selectedBatchIds.length }})
          </el-button>
        </div>
      </div>

      <el-alert
        v-if="summary.pendingApprovals.length > 0"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px;"
        title="安全合规策略：仅低风险且非结构变更（DDL）的同构工单支持勾选批量通过；中高风险工单请点击单号进入详情页逐行核验。"
      />

      <el-table
        v-if="filteredPendingApprovals.length > 0"
        :data="filteredPendingApprovals"
        size="small"
        border
        stripe
        row-key="id"
        @selection-change="handlePendingSelectionChange"
      >
        <el-table-column
          type="selection"
          width="46"
          :selectable="(row: any) => Boolean(row.batchApprovable)"
        />
        <el-table-column label="工单编号" min-width="140">
          <template #default="{ row }">
            <button type="button" class="wb-link-btn" @click="router.push(`/ticket/${row.id}`)">
              #{{ row.id }} {{ row.businessKey || '' }}
            </button>
          </template>
        </el-table-column>
        <el-table-column label="风险等级" width="110" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="riskTagType(row.riskBucket)">
              {{ riskLabel(row.riskBucket) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="目标实例 / 库" min-width="180">
          <template #default="{ row }">
            <span class="mono-text">{{ row.instanceName || '-' }} / {{ row.dbName || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="变更说明" prop="reason" min-width="220" show-overflow-tooltip />
        <el-table-column label="申请人" prop="applicantName" width="110" />
        <el-table-column label="当前节点" prop="currentNodeName" width="130" />
        <el-table-column label="操作" width="100" align="center" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="router.push(`/ticket/${row.id}`)">
              去审批
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="当前筛选条件下暂无待您审批的工单" :image-size="64" />
    </section>

    <!-- 研发主工作区：双列网格（在途工单 + 即将过期库表权限 / 最近查询库表 + 收藏 SQL） -->
    <div class="wb-two-col-grid">
      <!-- 我的在途工单进度 -->
      <section class="wb-section-card" aria-labelledby="wb-tickets-heading">
        <div class="wb-card-header">
          <h2 id="wb-tickets-heading" class="wb-card-title">我的在途工单</h2>
          <el-button link type="primary" size="small" @click="router.push('/ticket-list')">查看全部</el-button>
        </div>
        <div v-if="summary.myActiveTickets.length > 0" class="wb-list">
          <button
            v-for="t in summary.myActiveTickets"
            :key="t.id"
            type="button"
            class="wb-list-item"
            @click="router.push(`/ticket/${t.id}`)"
          >
            <div class="wb-item-main">
              <span class="wb-item-title">#{{ t.id }} {{ t.reason || t.businessKey || 'SQL 变更工单' }}</span>
              <span class="wb-item-sub mono-text">{{ t.dbName || '默认库' }} · {{ t.type || 'SQL_AUDIT' }}</span>
            </div>
            <el-tag size="small" :type="statusTagType(t.status)">{{ formatTicketStatus(t.status) }}</el-tag>
          </button>
        </div>
        <el-empty v-else description="暂无在途变更工单" :image-size="56" />
      </section>

      <!-- 即将过期的库表查询权限（附一键续期） -->
      <section class="wb-section-card" aria-labelledby="wb-grants-heading">
        <div class="wb-card-header">
          <h2 id="wb-grants-heading" class="wb-card-title">有效及即将过期的查询权限</h2>
          <el-button link type="primary" size="small" @click="router.push('/query-access')">权限管理</el-button>
        </div>
        <div v-if="summary.expiringGrants.length > 0" class="wb-list">
          <div v-for="g in summary.expiringGrants" :key="g.id" class="wb-grant-row">
            <div class="wb-item-main">
              <div class="wb-item-title">
                <span>{{ g.instanceName }} / </span>
                <span class="mono-text">{{ g.dbName }}</span>
                <el-tag
                  size="small"
                  :type="g.expiringSoon ? 'danger' : 'success'"
                  effect="light"
                  style="margin-left: 6px;"
                >
                  剩余 {{ g.remainingHours }} 小时
                </el-tag>
              </div>
              <div class="wb-item-sub mono-text">
                授权表：{{ Array.isArray(g.tables) && g.tables.length ? g.tables.join(', ') : '*' }}
              </div>
            </div>
            <el-button
              size="small"
              :type="g.expiringSoon ? 'warning' : 'primary'"
              plain
              :loading="renewingGrantId === g.id"
              @click="handleRenewGrant(g)"
            >
              一键续期 24h
            </el-button>
          </div>
        </div>
        <el-empty v-else description="暂无限时库表查询权限，可在数据查询台按需即用即申" :image-size="56" />
      </section>

      <!-- 最近使用的查询库表 -->
      <section class="wb-section-card" aria-labelledby="wb-recent-heading">
        <div class="wb-card-header">
          <h2 id="wb-recent-heading" class="wb-card-title">最近使用的查询库表</h2>
          <el-button link type="primary" size="small" @click="router.push('/data-query')">打开查询台</el-button>
        </div>
        <div v-if="summary.recentTables.length > 0" class="wb-chip-list">
          <button
            v-for="tbl in summary.recentTables"
            :key="`${tbl.instanceId}-${tbl.dbName}-${tbl.tableName}`"
            type="button"
            class="wb-table-chip"
            @click="openTableInQuery(tbl)"
          >
            <span class="chip-table mono-text">{{ tbl.tableName }}</span>
            <span class="chip-meta">{{ tbl.instanceName }} / {{ tbl.dbName || '-' }}</span>
          </button>
        </div>
        <el-empty v-else description="暂无最近查询记录" :image-size="56" />
      </section>

      <!-- 我的收藏 SQL -->
      <section class="wb-section-card" aria-labelledby="wb-saved-heading">
        <div class="wb-card-header">
          <h2 id="wb-saved-heading" class="wb-card-title">我的收藏 SQL</h2>
          <el-button link type="primary" size="small" @click="router.push('/data-query')">去管理</el-button>
        </div>
        <div v-if="summary.savedQueries.length > 0" class="wb-list">
          <button
            v-for="sq in summary.savedQueries"
            :key="sq.id"
            type="button"
            class="wb-list-item"
            @click="openSavedSqlInQuery(sq)"
          >
            <div class="wb-item-main">
              <span class="wb-item-title">{{ sq.title }}</span>
              <span class="wb-item-sub mono-text">{{ (sq.sqlText || '').replace(/\s+/g, ' ').slice(0, 88) }}</span>
            </div>
            <el-tag size="small" type="info" effect="plain">{{ sq.dbName || '载入查询' }}</el-tag>
          </button>
        </div>
        <el-empty v-else description="在数据查询台点击「收藏」即可保存常用检索脚本" :image-size="56" />
      </section>
    </div>
  </main>
</template>

<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { EditPen, Search, Odometer, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import { useUserStore } from '../store/user'

const router = useRouter()
const userStore = useUserStore()

const loading = ref(false)
const batchApproving = ref(false)
const renewingGrantId = ref<number | null>(null)
const selectedRiskFilter = ref<'ALL' | 'HIGH' | 'MEDIUM' | 'LOW'>('ALL')
const selectedBatchIds = ref<string[]>([])
const batchComment = ref('')

const summary = ref<{
  viewMode: string
  isAdmin: boolean
  isDba: boolean
  isApprover: boolean
  accessibleInstanceCount: number
  myActiveTickets: any[]
  pendingApprovals: any[]
  pendingRiskCounts: Record<string, number>
  expiringGrants: any[]
  recentTables: any[]
  savedQueries: any[]
}>({
  viewMode: 'DEVELOPER',
  isAdmin: false,
  isDba: false,
  isApprover: false,
  accessibleInstanceCount: 0,
  myActiveTickets: [],
  pendingApprovals: [],
  pendingRiskCounts: { HIGH: 0, MEDIUM: 0, LOW: 0 },
  expiringGrants: [],
  recentTables: [],
  savedQueries: []
})

const userDisplayName = computed(() => userStore.realName || userStore.userInfo?.username || '同事')

const roleViewBadge = computed(() => {
  if (summary.value.viewMode === 'DBA_ADMIN') return 'DBA / 运维管控视角'
  if (summary.value.viewMode === 'APPROVER') return '主管 / 审批工作台'
  return '研发个人工作台'
})

const expiringSoonCount = computed(() =>
  summary.value.expiringGrants.filter(g => g.expiringSoon).length
)

const riskTabs = computed(() => [
  { value: 'ALL' as const, label: '全部', count: summary.value.pendingApprovals.length },
  { value: 'LOW' as const, label: '低风险', count: summary.value.pendingRiskCounts.LOW || 0 },
  { value: 'MEDIUM' as const, label: '中风险', count: summary.value.pendingRiskCounts.MEDIUM || 0 },
  { value: 'HIGH' as const, label: '高风险', count: summary.value.pendingRiskCounts.HIGH || 0 }
])

const filteredPendingApprovals = computed(() => {
  if (selectedRiskFilter.value === 'ALL') return summary.value.pendingApprovals
  return summary.value.pendingApprovals.filter(item => item.riskBucket === selectedRiskFilter.value)
})

const loadSummary = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/workbench/summary')
    if (res?.data) {
      summary.value = {
        ...summary.value,
        ...res.data,
        myActiveTickets: Array.isArray(res.data.myActiveTickets) ? res.data.myActiveTickets : [],
        pendingApprovals: Array.isArray(res.data.pendingApprovals) ? res.data.pendingApprovals : [],
        pendingRiskCounts: res.data.pendingRiskCounts || { HIGH: 0, MEDIUM: 0, LOW: 0 },
        expiringGrants: Array.isArray(res.data.expiringGrants) ? res.data.expiringGrants : [],
        recentTables: Array.isArray(res.data.recentTables) ? res.data.recentTables : [],
        savedQueries: Array.isArray(res.data.savedQueries) ? res.data.savedQueries : []
      }
      selectedBatchIds.value = []
    }
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载个人工作台失败')
    }
  } finally {
    loading.value = false
  }
}

const handlePendingSelectionChange = (rows: any[]) => {
  selectedBatchIds.value = rows.filter(r => r?.batchApprovable).map(r => String(r.id))
}

const handleBatchApprove = async () => {
  if (selectedBatchIds.value.length === 0) return
  try {
    await ElMessageBox.confirm(
      `确认批量审批通过已勾选的 ${selectedBatchIds.value.length} 条低风险工单吗？审批通过后将按默认执行策略继续流转。`,
      '确认批量审批',
      { type: 'warning', confirmButtonText: '确认批量通过', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  batchApproving.value = true
  try {
    const res: any = await request.post('/v1/workbench/batch-approve', {
      ticketIds: selectedBatchIds.value,
      comment: batchComment.value.trim() || '低风险工作台批量审批通过'
    })
    const okCount = Number(res?.data?.approvedCount || 0)
    const skipCount = Number(res?.data?.skippedCount || 0)
    if (skipCount > 0) {
      ElMessage.warning(`批量审批完成：通过 ${okCount} 条，跳过 ${skipCount} 条`)
    } else {
      ElMessage.success(`已成功批量审批通过 ${okCount} 条低风险工单`)
    }
    batchComment.value = ''
    await loadSummary()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '批量审批失败')
    }
  } finally {
    batchApproving.value = false
  }
}

const handleRenewGrant = async (grant: any) => {
  if (!grant?.instanceId || !grant?.dbName) return
  renewingGrantId.value = grant.id
  try {
    await request.post('/v1/query-access', {
      instanceId: grant.instanceId,
      dbName: grant.dbName,
      tables: Array.isArray(grant.tables) && grant.tables.length > 0 ? grant.tables : ['*'],
      expireHours: 24,
      reason: `工作台一键续期（原授权 #${grant.id} 即将到期）`
    })
    ElMessage.success(`已提交 ${grant.instanceName}/${grant.dbName} 的 24 小时查询权限续期申请`)
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '提交续期申请失败')
    }
  } finally {
    renewingGrantId.value = null
  }
}

const openTableInQuery = (tbl: any) => {
  router.push({
    path: '/data-query',
    query: {
      instanceId: String(tbl.instanceId),
      db: tbl.dbName || '',
      table: tbl.tableName || ''
    }
  })
}

const openSavedSqlInQuery = (sq: any) => {
  router.push({
    path: '/data-query',
    query: {
      ...(sq.instanceId ? { instanceId: String(sq.instanceId) } : {}),
      ...(sq.dbName ? { db: sq.dbName } : {}),
      savedId: String(sq.id)
    }
  })
}

const riskTagType = (bucket: string) => {
  if (bucket === 'HIGH') return 'danger'
  if (bucket === 'MEDIUM') return 'warning'
  return 'success'
}

const riskLabel = (bucket: string) => {
  if (bucket === 'HIGH') return '高风险'
  if (bucket === 'MEDIUM') return '中风险'
  return '低风险'
}

const statusTagType = (status: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'EXECUTED' || s === 'APPROVED') return 'success'
  if (s === 'FAILED' || s === 'REJECTED') return 'danger'
  if (s === 'EXECUTING' || s === 'AUDITING' || s === 'PENDING_APPROVAL') return 'warning'
  return 'info'
}

const formatTicketStatus = (status: string) => {
  const map: Record<string, string> = {
    AUDITING: '审批中',
    PENDING_APPROVAL: '待审批',
    APPROVED: '待执行',
    SCHEDULED: '定时待执行',
    WAITING_EXECUTION: '等待执行',
    EXECUTING: '执行中',
    EXECUTED: '已完成',
    FAILED: '执行失败',
    REJECTED: '已驳回',
    TERMINATED: '已终止'
  }
  return map[String(status || '').toUpperCase()] || status || '处理中'
}

onMounted(() => {
  void loadSummary()
})
</script>

<style scoped>
.workbench-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.wb-hero {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 18px 20px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
}

.wb-greeting-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.wb-title {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
}

.wb-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--c-text-3);
}

.wb-hero-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.wb-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 12px;
}

.wb-kpi-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 16px 18px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
  cursor: pointer;
  transition: border-color 0.2s, transform 0.15s;
}

.wb-kpi-card:hover {
  border-color: var(--c-accent);
  transform: translateY(-1px);
}

.wb-kpi-card.is-highlight {
  border-color: var(--el-color-warning);
}

.kpi-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.kpi-value {
  font-size: 26px;
  font-weight: 700;
  color: var(--c-text);
  line-height: 1.1;
}

.kpi-foot {
  font-size: 12px;
  color: var(--c-text-2);
}

.wb-section-card {
  padding: 16px 18px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
}

.wb-card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.wb-card-title-wrap {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.wb-card-title {
  margin: 0;
  font-size: 15px;
  font-weight: 700;
  color: var(--c-text);
}

.risk-filter-pills {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.risk-pill-btn {
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  border-radius: 999px;
  padding: 4px 10px;
  font-size: 12px;
  cursor: pointer;
  min-block-size: 26px;
}

.risk-pill-btn.active {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
  color: var(--c-accent);
  font-weight: 600;
}

.risk-pill-btn:focus-visible,
.wb-list-item:focus-visible,
.wb-table-chip:focus-visible,
.wb-link-btn:focus-visible {
  outline: 2px solid var(--c-accent);
  outline-offset: 2px;
}

.wb-batch-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.wb-two-col-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(380px, 1fr));
  gap: 14px;
}

.wb-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wb-list-item,
.wb-grant-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  width: 100%;
  text-align: left;
  padding: 10px 12px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 8px;
}

.wb-list-item {
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}

.wb-list-item:hover {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
}

.wb-item-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.wb-item-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wb-item-sub {
  font-size: 12px;
  color: var(--c-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wb-chip-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.wb-table-chip {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}

.wb-table-chip:hover {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
}

.chip-table {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.chip-meta {
  font-size: 11px;
  color: var(--c-text-3);
}

.wb-link-btn {
  border: none;
  background: transparent;
  color: var(--el-color-primary);
  font-weight: 600;
  cursor: pointer;
  padding: 2px 4px;
}

.wb-link-btn:hover {
  text-decoration: underline;
}

.mono-text {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
</style>
