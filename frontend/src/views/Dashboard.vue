<template>
  <div class="dashboard-container">
    <!-- 1. 问候与常用操作 -->
    <div class="welcome-hero-banner">
      <div class="welcome-left">
        <h1 class="welcome-heading">{{ greeting }}，{{ userStore.userInfo?.realName || userStore.userInfo?.username || userStore.realName || '你好' }}</h1>
        <p class="welcome-subtext">
          <template v-if="stats.pendingTickets">有 <b>{{ stats.pendingTickets }}</b> 张工单在等待审批或处理。</template>
          <template v-else-if="stats.pendingTickets === 0">当前没有等待审批的工单。</template>
          <template v-else>正在加载工作台统计数据...</template>
        </p>
      </div>

      <div class="welcome-actions">
        <el-button type="primary" :icon="Plus" @click="router.push('/ticket-create')">{{ $t('dashboard.newTicket') }}</el-button>
        <el-button :icon="Search" @click="router.push('/data-query')">{{ $t('dashboard.dataQuery') }}</el-button>
        <el-button :icon="MagicStick" @click="router.push('/ai-sql-review')">{{ $t('dashboard.aiReview') }}</el-button>
        <el-tooltip :content="$t('dashboard.refresh')" placement="bottom">
          <el-button :icon="Refresh" :loading="loading" circle :aria-label="$t('dashboard.refresh')" @click="loadStats" />
        </el-tooltip>
      </div>
    </div>

    <!-- 1.5 首次使用快速上手引导清单（U5：自动检测 4 步进度，完成后自动收起） -->
    <OnboardingChecklistCard
      :total-instances="monitorStats.totalInstances ?? stats.instancesCount ?? 0"
      :total-tickets="stats.totalTickets ?? 0"
    />

    <!-- 2. 核心指标：全部为真实数据库统计 -->
    <div class="metric-strip">
      <button
        v-for="m in metricItems"
        :key="m.label"
        type="button"
        class="metric-cell"
        @click="router.push(m.to)"
      >
        <span class="metric-title">{{ m.label }}</span>
        <span class="metric-number" :class="m.tone">{{ m.value ?? '—' }}</span>
        <span class="metric-sub">{{ m.sub }}</span>
      </button>
    </div>

    <!-- 3. 平台运行态与纳管实例概览（全部基于当前进程与真实数据库统计） -->
    <div class="clean-section-card">
      <div class="section-card-header">
        <div class="section-title-wrap">
          <div class="section-icon-dot bg-blue-dot"></div>
          <h3 class="section-heading">平台运行态与纳管实例概览</h3>
          <span class="section-subtext" v-if="monitorStats.hostName">
            服务节点：{{ monitorStats.hostName }} · 已持续运行 {{ monitorStats.uptime || '—' }}
          </span>
        </div>
        <div class="section-extra" style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap;">
          <el-tag size="small" type="success" effect="light" class="status-pill-tag">
            ● 服务运行正常
          </el-tag>
          <el-tag
            v-if="monitorStats.readOnlyReplicaInstances > 0"
            size="small"
            type="primary"
            effect="plain"
            class="status-pill-tag"
          >
            已配置只读从库：{{ monitorStats.readOnlyReplicaInstances }} 个实例
          </el-tag>
        </div>
      </div>

      <div class="monitor-tiles-grid">
        <div class="monitor-tile">
          <div class="tile-top">
            <span class="tile-label">在线纳管实例</span>
            <span class="tile-tag tag-success">实时统计</span>
          </div>
          <div class="tile-value font-mono">
            {{ monitorStats.activeInstances ?? '—' }}
            <span class="tile-sub-val">/ {{ monitorStats.totalInstances ?? '—' }} 个</span>
          </div>
          <div class="tile-desc">
            生产 {{ monitorStats.prodInstances ?? 0 }} · 非生产 {{ monitorStats.nonProdInstances ?? 0 }}
            <template v-if="monitorStats.disabledInstances"> · 停用 {{ monitorStats.disabledInstances }}</template>
          </div>
        </div>

        <div class="monitor-tile">
          <div class="tile-top">
            <span class="tile-label">累计执行 SQL 审计</span>
            <span class="tile-tag tag-primary">审计存证</span>
          </div>
          <div class="tile-value font-mono">{{ monitorStats.executedSqlCount ?? '—' }}</div>
          <div class="tile-desc">
            失败记录 {{ monitorStats.failedSqlCount ?? 0 }} 条
            <template v-if="stats.executionSuccessRate !== null && stats.executionSuccessRate !== undefined">
              · 工单成功率 {{ stats.executionSuccessRate }}%
            </template>
          </div>
        </div>

        <div class="monitor-tile">
          <div class="tile-top">
            <span class="tile-label">近 24 小时在线查询</span>
            <span class="tile-tag tag-info">只读审计</span>
          </div>
          <div class="tile-value font-mono">{{ monitorStats.queryCount24h ?? '—' }}</div>
          <div class="tile-desc">来源：query_audit_log 真实记录</div>
        </div>

        <div class="monitor-tile">
          <div class="tile-top">
            <span class="tile-label">后端 JVM 堆内存</span>
            <span class="tile-tag tag-info">{{ monitorStats.availableProcessors ?? '—' }} 核</span>
          </div>
          <div class="tile-value font-mono">
            {{ monitorStats.jvmMemoryUsage !== null && monitorStats.jvmMemoryUsage !== undefined ? `${monitorStats.jvmMemoryUsage}%` : '—' }}
          </div>
          <el-progress
            v-if="monitorStats.jvmMemoryUsage !== null && monitorStats.jvmMemoryUsage !== undefined"
            :percentage="monitorStats.jvmMemoryUsage"
            :stroke-width="6"
            :show-text="false"
            :color="monitorStats.jvmMemoryUsage > 85 ? '#ef4444' : '#3b82f6'"
            class="tile-progress"
          />
          <div class="tile-desc">
            已用 {{ monitorStats.jvmUsedMb ?? 0 }} MB / 最大 {{ monitorStats.jvmMaxMb ?? 0 }} MB
          </div>
        </div>
      </div>

      <div v-if="dbTypeEntries.length > 0" class="dbtype-strip">
        <span class="dbtype-strip-label">纳管引擎分布：</span>
        <el-tag
          v-for="[engine, cnt] in dbTypeEntries"
          :key="engine"
          size="small"
          effect="plain"
          type="info"
        >
          {{ engine.toUpperCase() }} × {{ cnt }}
        </el-tag>
      </div>
    </div>

    <!-- 4. 工单流转分析与生命周期统计图表 -->
    <el-row :gutter="16" class="charts-row">
      <el-col :xs="24" :sm="24" :md="24" :lg="12" class="col-item">
        <div class="chart-card-box">
          <div class="chart-box-header">
            <div class="chart-box-title">
              <span class="chart-dot dot-blue"></span>
              <span>工单生命周期全状态分布</span>
            </div>
            <el-tag size="small" effect="plain" type="info">共 {{ stats.totalTickets ?? 0 }} 笔</el-tag>
          </div>
          <div ref="ticketChartRef" class="chart-container"></div>
        </div>
      </el-col>

      <el-col :xs="24" :sm="24" :md="24" :lg="12" class="col-item">
        <div class="chart-card-box">
          <div class="chart-box-header">
            <div class="chart-box-title">
              <span class="chart-dot dot-emerald"></span>
              <span>近 7 天变更工单提交趋势</span>
            </div>
            <el-tag size="small" effect="plain" type="success">按天真实统计</el-tag>
          </div>
          <div ref="workloadChartRef" class="chart-container"></div>
        </div>
      </el-col>
    </el-row>

    <!-- 5. 常用功能快捷入口 -->
    <div class="quick-workflow-panel">
      <div class="workflow-panel-title">
        <el-icon><Operation /></el-icon>
        <span>核心管理与协同功能直达</span>
      </div>
      <div class="workflow-shortcuts-grid">
        <div class="shortcut-pill" @click="router.push('/ticket-list')">
          <div class="sc-icon bg-amber-soft"><Tickets /></div>
          <div class="sc-text">
            <div class="sc-name">工单流转列表</div>
            <div class="sc-desc">查看审批与加急催办</div>
          </div>
        </div>

        <div class="shortcut-pill" @click="router.push('/data-query')">
          <div class="sc-icon bg-sky-soft"><Search /></div>
          <div class="sc-text">
            <div class="sc-name">数据查询工作台</div>
            <div class="sc-desc">动态脱敏与只读查询</div>
          </div>
        </div>

        <div class="shortcut-pill" @click="router.push('/resource-group-list')">
          <div class="sc-icon bg-teal-soft"><Suitcase /></div>
          <div class="sc-text">
            <div class="sc-name">业务资源组</div>
            <div class="sc-desc">资产隔离与流程路由</div>
          </div>
        </div>

        <div class="shortcut-pill" @click="router.push('/ai-sql-review')">
          <div class="sc-icon bg-purple-soft"><MagicStick /></div>
          <div class="sc-text">
            <div class="sc-name">AI 智能预检</div>
            <div class="sc-desc">SQL 风险评估与优化建议</div>
          </div>
        </div>

        <div class="shortcut-pill" @click="router.push('/notification-config')">
          <div class="sc-icon bg-rose-soft"><Bell /></div>
          <div class="sc-text">
            <div class="sc-name">消息通知配置</div>
            <div class="sc-desc">企微/飞书/钉钉通知</div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '../store/user'
import request from '../utils/request'
import { ElMessage } from 'element-plus'
import * as echarts from 'echarts'
import {
  Plus,
  Search,
  Refresh,
  Tickets,
  Suitcase,
  MagicStick,
  Operation,
  Bell
} from '@element-plus/icons-vue'
import OnboardingChecklistCard from '../components/OnboardingChecklistCard.vue'

const router = useRouter()
const userStore = useUserStore()
const loading = ref(false)

const stats = ref<any>({
  healthScore: null,
  executionSuccessRate: null,
  totalSqls: null,
  riskSqls: 0,
  totalTickets: null,
  pendingTickets: null,
  executedTickets: null,
  failedTickets: 0,
  rejectedTickets: 0,
  myTicketsCount: 0,
  instancesCount: null,
  usersCount: null,
  resourceGroupsCount: null,
  statusDistribution: {},
  trendDates: [],
  trendCounts: []
})

const monitorStats = ref<any>({
  hostName: '',
  status: 'ONLINE',
  uptime: '',
  availableProcessors: null,
  jvmMemoryUsage: null,
  jvmUsedMb: 0,
  jvmMaxMb: 0,
  totalInstances: null,
  activeInstances: null,
  disabledInstances: 0,
  prodInstances: 0,
  nonProdInstances: 0,
  readOnlyReplicaInstances: 0,
  dbTypeBreakdown: {},
  executedSqlCount: null,
  failedSqlCount: 0,
  queryCount24h: null
})

const dbTypeEntries = computed(() => {
  const map = monitorStats.value?.dbTypeBreakdown || {}
  return Object.entries(map) as [string, number][]
})

const greeting = computed(() => {
  const h = new Date().getHours()
  if (h < 6) return '夜深了'
  if (h < 11) return '早上好'
  if (h < 13) return '中午好'
  if (h < 18) return '下午好'
  return '晚上好'
})

const metricItems = computed(() => [
  { label: '数据库实例', value: stats.value.instancesCount, sub: '查看实例', to: '/instance-list', tone: '' },
  { label: '业务资源组', value: stats.value.resourceGroupsCount, sub: '查看资源组', to: '/resource-group-list', tone: '' },
  { label: '工单总数', value: stats.value.totalTickets, sub: `我发起 ${stats.value.myTicketsCount ?? 0}`, to: '/ticket-list', tone: '' },
  { label: '待审批', value: stats.value.pendingTickets, sub: stats.value.pendingTickets ? '前往处理' : '暂无待审', to: '/ticket-list?status=AUDITING', tone: stats.value.pendingTickets ? 'is-warning' : '' },
  { label: '已执行', value: stats.value.executedTickets, sub: stats.value.failedTickets ? `失败 ${stats.value.failedTickets} 笔` : '执行完成', to: '/ticket-list', tone: '' },
  { label: '平台用户', value: stats.value.usersCount, sub: '查看用户', to: '/user-list', tone: '' }
])

const ticketChartRef = ref<HTMLElement | null>(null)
const workloadChartRef = ref<HTMLElement | null>(null)
let ticketChartInstance: echarts.ECharts | null = null
let workloadChartInstance: echarts.ECharts | null = null
let resizeObserver: ResizeObserver | null = null

const initCharts = () => {
  if (ticketChartRef.value) {
    if (!ticketChartInstance) {
      ticketChartInstance = echarts.init(ticketChartRef.value)
    }

    const dist = stats.value.statusDistribution || {}
    const pieData = Object.keys(dist)
      .map(k => ({ name: k, value: dist[k] }))
      .filter(d => d.value > 0)

    const isEmpty = pieData.length === 0
    if (isEmpty) {
      pieData.push({ name: '暂无工单', value: 0 })
    }

    ticketChartInstance.setOption({
      tooltip: {
        trigger: 'item',
        formatter: isEmpty ? '暂无工单数据' : '{b}: <b>{c}</b> 笔 ({d}%)',
        backgroundColor: 'rgba(255, 255, 255, 0.98)',
        borderColor: '#e2e8f0',
        borderWidth: 1,
        textStyle: { color: '#0f172a', fontSize: 13 },
        extraCssText: 'box-shadow: 0 10px 25px -5px rgba(0, 0, 0, 0.08); border-radius: 8px;'
      },
      legend: {
        bottom: '2%',
        left: 'center',
        icon: 'circle',
        itemWidth: 10,
        itemHeight: 10,
        textStyle: { color: '#64748b', fontSize: 12 }
      },
      color: ['#3b82f6', '#10b981', '#f59e0b', '#8b5cf6', '#ef4444', '#06b6d4', '#64748b'],
      series: [
        {
          name: '工单状态分布',
          type: 'pie',
          radius: ['48%', '72%'],
          center: ['50%', '42%'],
          avoidLabelOverlap: false,
          itemStyle: {
            borderRadius: 6,
            borderColor: '#ffffff',
            borderWidth: 3
          },
          label: { show: false, position: 'center' },
          emphasis: {
            label: { show: true, fontSize: 16, fontWeight: 'bold', color: '#0f172a' }
          },
          labelLine: { show: false },
          data: pieData
        }
      ]
    })
    ticketChartInstance.resize()
  }

  if (workloadChartRef.value) {
    if (!workloadChartInstance) {
      workloadChartInstance = echarts.init(workloadChartRef.value)
    }

    const dates: string[] = Array.isArray(stats.value.trendDates) ? stats.value.trendDates : []
    const counts: number[] = Array.isArray(stats.value.trendCounts) ? stats.value.trendCounts : []

    workloadChartInstance.setOption({
      tooltip: {
        trigger: 'axis',
        formatter: '{b} <br/>工单提交数: <b>{c}</b> 笔',
        backgroundColor: 'rgba(255, 255, 255, 0.98)',
        borderColor: '#e2e8f0',
        borderWidth: 1,
        textStyle: { color: '#0f172a', fontSize: 13 },
        extraCssText: 'box-shadow: 0 10px 25px -5px rgba(0, 0, 0, 0.08); border-radius: 8px;'
      },
      grid: {
        left: '3%',
        right: '4%',
        bottom: '8%',
        top: '14%',
        containLabel: true
      },
      xAxis: {
        type: 'category',
        data: dates,
        boundaryGap: false,
        axisLine: { lineStyle: { color: '#e2e8f0' } },
        axisLabel: { color: '#64748b', fontSize: 12 }
      },
      yAxis: {
        type: 'value',
        minInterval: 1,
        axisLine: { show: false },
        axisTick: { show: false },
        splitLine: { lineStyle: { color: '#f1f5f9' } },
        axisLabel: { color: '#64748b', fontSize: 12 }
      },
      series: [
        {
          name: '工单提交数',
          data: counts,
          type: 'line',
          smooth: true,
          symbol: 'circle',
          symbolSize: 6,
          itemStyle: {
            color: '#2563eb',
            borderColor: '#ffffff',
            borderWidth: 2
          },
          lineStyle: {
            color: '#2563eb',
            width: 3
          },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(37, 99, 235, 0.25)' },
              { offset: 1, color: 'rgba(37, 99, 235, 0.01)' }
            ])
          }
        }
      ]
    })
    workloadChartInstance.resize()
  }
}

const handleResize = () => {
  ticketChartInstance?.resize()
  workloadChartInstance?.resize()
}

const loadStats = async () => {
  loading.value = true
  try {
    const [statsRes, monitorRes]: any = await Promise.all([
      request.get('/v1/dashboard/stats'),
      request.get('/v1/dashboard/monitor')
    ])
    if (statsRes && statsRes.data) {
      stats.value = statsRes.data
    }
    if (monitorRes && monitorRes.data) {
      monitorStats.value = monitorRes.data
    }

    nextTick(() => {
      initCharts()
    })
  } catch (error) {
    ElMessage.error('加载大盘数据失败')
  } finally {
    loading.value = false
  }
}

let monitorTimer: number | null = null

const fetchMonitorData = async () => {
  if (typeof document !== 'undefined' && document.hidden) {
    monitorTimer = window.setTimeout(fetchMonitorData, 30000)
    return
  }
  try {
    const res: any = await request.get('/v1/dashboard/monitor')
    if (res && res.data) {
      monitorStats.value = res.data
    }
  } catch (e) {
    // ignore background refresh error
  } finally {
    monitorTimer = window.setTimeout(fetchMonitorData, 30000)
  }
}

onMounted(() => {
  loadStats()
  monitorTimer = window.setTimeout(fetchMonitorData, 30000)
  window.addEventListener('resize', handleResize)

  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      handleResize()
    })
    if (ticketChartRef.value?.parentElement) resizeObserver.observe(ticketChartRef.value.parentElement)
    if (workloadChartRef.value?.parentElement) resizeObserver.observe(workloadChartRef.value.parentElement)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  if (monitorTimer) {
    clearTimeout(monitorTimer)
    monitorTimer = null
  }
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
  ticketChartInstance?.dispose()
  workloadChartInstance?.dispose()
})
</script>

<style scoped>
.dashboard-container {
  padding: 0 0 32px 0;
}

/* ---- 问候与常用操作 ---- */
.welcome-hero-banner {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
  flex-wrap: wrap;
  gap: 16px;
  padding: 4px 0 20px;
}
.welcome-left { flex: 1; min-width: 260px; }
.welcome-heading {
  margin: 0;
  font-size: 22px;
  font-weight: 650;
  color: var(--c-text);
  letter-spacing: -0.02em;
}
.welcome-subtext {
  margin: 6px 0 0;
  font-size: 13.5px;
  color: var(--c-text-3);
}
.welcome-subtext b { color: var(--c-text); font-weight: 600; }
.welcome-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}
.welcome-actions .el-button + .el-button { margin-left: 0; }

/* ---- 指标条 ---- */
.metric-strip {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
  margin-bottom: 16px;
  overflow: hidden;
}
.metric-cell {
  box-shadow: 1px 1px 0 0 var(--c-border);
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  padding: 16px 18px;
  background: var(--c-surface);
  border: none;
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.metric-cell:hover { background: var(--c-muted-bg); }
.metric-cell:focus-visible { outline: 2px solid var(--c-accent); outline-offset: -2px; }
.metric-title { font-size: 12.5px; color: var(--c-text-3); }
.metric-number {
  font-size: 26px;
  font-weight: 650;
  line-height: 1.15;
  color: var(--c-text);
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}
.metric-number.is-warning { color: var(--c-warning-strong, var(--c-warning)); }
.metric-sub { font-size: 12px; color: var(--c-text-4); }
.metric-cell:hover .metric-sub { color: var(--c-accent); }

@media (max-width: 1200px) {
  .metric-strip { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .metric-strip { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}

/* ---- 平台运行态与实例概览 ---- */
.clean-section-card {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 14px;
  padding: 18px 20px 20px;
  margin-bottom: 16px;
  box-shadow: var(--shadow-sm);
}

.section-card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 14px;
  flex-wrap: wrap;
  gap: 8px;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.section-icon-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
}

.bg-blue-dot { background: var(--c-accent); box-shadow: var(--shadow-sm); }

.section-heading {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--c-text);
}

.section-subtext {
  font-size: 12px;
  color: var(--c-text-4);
  margin-left: 6px;
}

.status-pill-tag {
  border-radius: 20px;
  font-weight: 500;
}

.monitor-tiles-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 12px;
}

.monitor-tile {
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 10px;
  padding: 12px 14px;
  transition: all 0.2s ease;
}

.monitor-tile:hover {
  background: var(--c-surface);
  border-color: var(--c-border-strong);
  box-shadow: var(--shadow-sm);
}

.tile-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
}

.tile-label {
  font-size: 11.5px;
  color: var(--c-text-3);
  font-weight: 500;
}

.tile-tag {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  font-weight: 500;
}

.tag-success { background: var(--c-success-soft); color: var(--c-success); }
.tag-primary { background: var(--c-accent-soft); color: var(--c-accent); }
.tag-info { background: var(--c-subtle); color: var(--c-text-2); }

.tile-value {
  font-size: 18px;
  font-weight: 700;
  color: var(--c-text);
  line-height: 1.2;
  margin-bottom: 6px;
}

.tile-sub-val {
  font-size: 12px;
  color: var(--c-text-4);
  font-weight: normal;
}

.tile-progress {
  margin: 6px 0;
}

.tile-desc {
  font-size: 11px;
  color: var(--c-text-4);
  margin-top: 4px;
}

.dbtype-strip {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--c-border);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.dbtype-strip-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.font-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

/* ---- 图表卡片 ---- */
.charts-row {
  margin-bottom: 16px;
}

.chart-card-box {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 14px;
  padding: 16px 18px;
  box-shadow: var(--shadow-sm);
}

.chart-box-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 10px;
}

.chart-box-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
}

.chart-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
}

.dot-blue { background: var(--c-accent); }
.dot-emerald { background: var(--c-success); }

.chart-container {
  height: 280px;
  width: 100%;
}

/* ---- 常用功能快捷入口 ---- */
.quick-workflow-panel {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 14px;
  padding: 18px 20px;
  box-shadow: var(--shadow-sm);
}

.workflow-panel-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--c-text);
  margin-bottom: 12px;
}

.workflow-shortcuts-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 10px;
}

.shortcut-pill {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 10px;
  cursor: pointer;
  transition: all 0.2s ease;
}

.shortcut-pill:hover {
  background: var(--c-accent-soft);
  border-color: var(--c-accent);
  transform: translateY(-2px);
  box-shadow: var(--shadow-sm);
}

.sc-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 16px;
  flex-shrink: 0;
}

.bg-amber-soft { background: var(--c-warning-soft); color: var(--c-warning); }
.bg-sky-soft { background: var(--c-accent-soft); color: var(--c-accent); }
.bg-teal-soft { background: var(--c-success-soft); color: var(--c-success); }
.bg-purple-soft { background: var(--c-accent-soft); color: var(--c-accent); }
.bg-rose-soft { background: var(--c-danger-soft); color: var(--c-danger); }

.sc-text {
  flex: 1;
  overflow: hidden;
}

.sc-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.sc-desc {
  font-size: 11.5px;
  color: var(--c-text-3);
  margin-top: 2px;
}
</style>
