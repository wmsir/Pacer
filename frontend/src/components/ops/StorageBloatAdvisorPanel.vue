<template>
  <div class="ops-subpanel" v-loading="loading">
    <div class="panel-header-row">
      <div>
        <strong>表空间存储热力图、膨胀分析与冗余索引瘦身顾问</strong>
        <div class="panel-sub">
          实时探测表数据/索引容量、碎片率与死元组膨胀度，构建 90 天容量增长预测模型，识别零命中索引与左前缀冗余索引并一键生成瘦身变更工单。
        </div>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" type="primary" :loading="loading" @click="loadStorageBloat">
          立即采集空间与索引画像
        </el-button>
        <el-button
          v-if="selectedRecommendations.length > 0"
          size="small"
          type="success"
          :loading="creatingTicket"
          @click="createSlimTicket(selectedRecommendations)"
        >
          一键生成瘦身工单 ({{ selectedRecommendations.length }})
        </el-button>
      </div>
    </div>

    <!-- 关键容量 KPI -->
    <div class="kpi-strip">
      <div class="kpi-box">
        <span class="kpi-lbl">纳管总存储体积</span>
        <strong class="kpi-num">{{ formatSizeMb(summary.totalSizeMb) }}</strong>
      </div>
      <div class="kpi-box is-warning">
        <span class="kpi-lbl">可回收碎片 / 膨胀空间</span>
        <strong class="kpi-num">{{ formatSizeMb(summary.reclaimableMb) }}</strong>
      </div>
      <div class="kpi-box">
        <span class="kpi-lbl">90 天预测容量</span>
        <strong class="kpi-num">{{ formatSizeMb(summary.projected90dMb) }}</strong>
      </div>
      <div class="kpi-box is-danger">
        <span class="kpi-lbl">零命中 / 冗余索引数</span>
        <strong class="kpi-num">{{ unusedOrRedundantIndexes.length }} 个</strong>
      </div>
    </div>

    <!-- 上半区：Treemap 热力图 + 90 天容量增长趋势 -->
    <el-row :gutter="14">
      <el-col :xs="24" :lg="15">
        <el-card shadow="never" class="inner-card">
          <template #header>
            <div class="panel-header-row" style="margin-bottom: 0;">
              <strong>表空间容量与膨胀热力图 (Treemap)</strong>
              <div class="heat-legend">
                <span class="legend-chip"><i style="background:#059669" />正常 &lt;4%</span>
                <span class="legend-chip"><i style="background:#0284c7" />轻度 4~10%</span>
                <span class="legend-chip"><i style="background:#d97706" />中度 10~20%</span>
                <span class="legend-chip"><i style="background:#ea580c" />高膨胀 20~35%</span>
                <span class="legend-chip"><i style="background:#dc2626" />严重 ≥35%</span>
              </div>
            </div>
          </template>
          <div v-if="treemapRects.length > 0" class="treemap-stage">
            <svg viewBox="0 0 760 310" width="100%" height="310" role="img" aria-label="表空间存储热力图">
              <g
                v-for="rect in treemapRects"
                :key="rect.id"
                class="tm-cell"
                @click="selectTreemapCell(rect)"
              >
                <rect
                  :x="rect.x + 1.5"
                  :y="rect.y + 1.5"
                  :width="Math.max(0, rect.w - 3)"
                  :height="Math.max(0, rect.h - 3)"
                  rx="5"
                  :fill="rect.fillColor"
                  :stroke="selectedTable?.id === rect.id ? '#0f172a' : '#ffffff'"
                  :stroke-width="selectedTable?.id === rect.id ? 2.5 : 1.5"
                  fill-opacity="0.88"
                >
                  <title>{{ rect.label }} · {{ formatSizeMb(rect.sizeMb) }} · 膨胀率 {{ rect.bloatPct }}%</title>
                </rect>
                <text
                  v-if="rect.w >= 68 && rect.h >= 34"
                  :x="rect.x + 8"
                  :y="rect.y + 19"
                  fill="#ffffff"
                  font-size="11.5"
                  font-weight="700"
                >
                  {{ truncateText(rect.label, Math.floor((rect.w - 14) / 7)) }}
                </text>
                <text
                  v-if="rect.w >= 68 && rect.h >= 50"
                  :x="rect.x + 8"
                  :y="rect.y + 35"
                  fill="rgba(255,255,255,0.92)"
                  font-size="10.5"
                >
                  {{ formatSizeMb(rect.sizeMb) }} · 膨胀 {{ rect.bloatPct }}%
                </text>
              </g>
            </svg>
            <div v-if="selectedTable" class="selected-tm-bar">
              <span>
                已选中表：<b>{{ selectedTable.label }}</b> · 体积 <b>{{ formatSizeMb(selectedTable.sizeMb) }}</b> · 碎片/膨胀率 <b>{{ selectedTable.bloatPct }}%</b>
              </span>
              <el-button
                size="small"
                type="warning"
                plain
                :loading="creatingTicket"
                @click="createSingleTableOptimizeTicket(selectedTable)"
              >
                一键生成表空间重组工单
              </el-button>
            </div>
          </div>
          <el-empty v-else description="点击「立即采集空间与索引画像」加载表空间热力图" :image-size="60" />
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="9">
        <el-card shadow="never" class="inner-card">
          <template #header>
            <strong>90 天表空间容量增长预测</strong>
          </template>
          <div v-if="forecastPoints.length > 0" class="forecast-stage">
            <svg viewBox="0 0 380 230" width="100%" height="230" role="img" aria-label="90天容量增长预测曲线">
              <line x1="42" y1="192" x2="364" y2="192" stroke="#cbd5e1" stroke-width="1" />
              <line x1="42" y1="24" x2="42" y2="192" stroke="#cbd5e1" stroke-width="1" />
              <path :d="forecastAreaPath" fill="rgba(37, 99, 235, 0.14)" />
              <path :d="forecastLinePath" fill="none" stroke="#2563eb" stroke-width="2.4" />
              <g v-for="(pt, idx) in forecastSvgPoints" :key="`fp-${idx}`">
                <circle :cx="pt.x" :cy="pt.y" r="4" fill="#2563eb">
                  <title>{{ pt.label }}: {{ formatSizeMb(pt.sizeMb) }}</title>
                </circle>
                <text :x="pt.x" y="210" text-anchor="middle" font-size="10" fill="#64748b">{{ pt.label }}</text>
                <text :x="pt.x" :y="pt.y - 9" text-anchor="middle" font-size="10" font-weight="600" fill="#1e3a8a">
                  {{ formatSizeMb(pt.sizeMb) }}
                </text>
              </g>
            </svg>
            <div class="forecast-meta">
              <span>日均净增长估算：<b>{{ formatSizeMb(summary.dailyGrowthMb) }}/天</b></span>
              <span>90 天增量：<b>+{{ formatSizeMb(Math.max(0, summary.projected90dMb - summary.totalSizeMb)) }}</b></span>
            </div>
          </div>
          <el-empty v-else description="暂无容量预测序列" :image-size="56" />
        </el-card>
      </el-col>
    </el-row>

    <!-- 下半区：零命中索引与左前缀冗余索引瘦身清单 -->
    <el-card shadow="never">
      <template #header>
        <div class="panel-header-row" style="margin-bottom: 0;">
          <strong>零命中索引 &amp; 左前缀冗余索引一键瘦身清单 ({{ unusedOrRedundantIndexes.length }})</strong>
          <span class="panel-sub" style="margin: 0;">勾选建议项后可一键生成受审批保护的 DDL 瘦身工单</span>
        </div>
      </template>
      <el-table
        :data="unusedOrRedundantIndexes"
        border
        stripe
        size="small"
        max-height="280"
        @selection-change="handleSelectionChange"
      >
        <el-table-column type="selection" width="46" />
        <el-table-column prop="dbName" label="数据库" width="120" show-overflow-tooltip />
        <el-table-column prop="tableName" label="表名" width="150" show-overflow-tooltip />
        <el-table-column prop="indexName" label="索引名" min-width="160">
          <template #default="{ row }"><code class="mono-inline">{{ row.indexName }}</code></template>
        </el-table-column>
        <el-table-column label="问题类型" width="125" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.issueType === 'REDUNDANT_PREFIX' ? 'warning' : 'danger'" effect="plain">
              {{ row.issueType === 'REDUNDANT_PREFIX' ? '左前缀冗余' : '零命中冷索引' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="诊断说明" min-width="210" show-overflow-tooltip />
        <el-table-column label="建议瘦身 SQL" min-width="240" show-overflow-tooltip>
          <template #default="{ row }"><code class="mono-inline">{{ row.recommendedSql }}</code></template>
        </el-table-column>
        <el-table-column label="操作" width="125" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" :loading="creatingTicket" @click="createSlimTicket([row])">
              一键提单瘦身
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import { computeSquarifiedTreemap, type TreemapInputItem, type TreemapRect } from '../../utils/ultimateParityHelpers'
import { setTicketPrefill } from '../../utils/ticketPrefill'

const props = defineProps<{
  instanceId?: number | string | ''
  dbName?: string
}>()

const router = useRouter()
const loading = ref(false)
const creatingTicket = ref(false)
const rawReport = ref<any>(null)
const selectedTable = ref<TreemapRect | null>(null)
const selectedRecommendations = ref<any[]>([])

const tableEntries = computed<TreemapInputItem[]>(() => {
  const r = rawReport.value
  if (!r) return []
  const list = Array.isArray(r.tables) ? r.tables : Array.isArray(r.treemap) ? r.treemap : []
  return list.map((t: any, idx: number) => {
    const dataMb = Number(t.dataMb ?? (Number(t.dataLength || 0) / 1048576))
    const idxMb = Number(t.indexMb ?? (Number(t.indexLength || 0) / 1048576))
    const totalMb = Number(t.totalSizeMb ?? t.sizeMb ?? (dataMb + idxMb))
    const bloatPct = Number(t.bloatPct ?? t.fragmentationPct ?? 0)
    return {
      id: `${t.dbName || props.dbName || 'db'}.${t.tableName || t.name || idx}`,
      label: t.tableName || t.name || `table_${idx}`,
      dbName: t.dbName || props.dbName || '',
      sizeMb: Math.max(0.01, Math.round(totalMb * 100) / 100),
      bloatPct: Math.round(bloatPct * 10) / 10,
      rowsCount: Number(t.tableRows ?? t.rows ?? 0),
      meta: t
    }
  })
})

const treemapRects = computed(() => computeSquarifiedTreemap(tableEntries.value, 760, 310))

const unusedOrRedundantIndexes = computed<any[]>(() => {
  const r = rawReport.value
  if (!r) return []
  const unused = Array.isArray(r.unusedIndexes) ? r.unusedIndexes : []
  const redundant = Array.isArray(r.redundantIndexes) ? r.redundantIndexes : []
  const combined = Array.isArray(r.indexRecommendations) ? r.indexRecommendations : [
    ...unused.map((u: any) => ({ ...u, issueType: u.issueType || 'ZERO_HIT' })),
    ...redundant.map((d: any) => ({ ...d, issueType: d.issueType || 'REDUNDANT_PREFIX' }))
  ]
  return combined.map((it: any) => ({
    dbName: it.dbName || props.dbName || '',
    tableName: it.tableName || '',
    indexName: it.indexName || '',
    issueType: it.issueType || 'ZERO_HIT',
    reason: it.reason || (it.issueType === 'REDUNDANT_PREFIX' ? `被更宽复合索引 ${it.coveredBy || ''} 覆盖` : '统计周期内索引命中次数为 0'),
    recommendedSql: it.recommendedSql || it.dropSql || `ALTER TABLE \`${it.tableName}\` DROP INDEX \`${it.indexName}\`;`
  }))
})

const summary = computed(() => {
  const r = rawReport.value || {}
  const totalSizeMb = Number(
    r.totalSizeMb ?? tableEntries.value.reduce((acc, t) => acc + t.sizeMb, 0)
  )
  const reclaimableMb = Number(
    r.reclaimableMb ?? tableEntries.value.reduce((acc, t) => acc + (t.sizeMb * t.bloatPct) / 100, 0)
  )
  const dailyGrowthMb = Number(r.dailyGrowthMb ?? Math.max(0.5, totalSizeMb * 0.004))
  const projected90dMb = Number(r.projected90dMb ?? r.growthProjection90dMb ?? (totalSizeMb + dailyGrowthMb * 90))
  return {
    totalSizeMb: Math.round(totalSizeMb * 100) / 100,
    reclaimableMb: Math.round(reclaimableMb * 100) / 100,
    dailyGrowthMb: Math.round(dailyGrowthMb * 100) / 100,
    projected90dMb: Math.round(projected90dMb * 100) / 100
  }
})

const forecastPoints = computed<Array<{ label: string; sizeMb: number }>>(() => {
  const r = rawReport.value
  if (Array.isArray(r?.growthForecast) && r.growthForecast.length > 0) {
    return r.growthForecast.map((p: any) => ({
      label: String(p.label || `T+${p.day}d`),
      sizeMb: Number(p.sizeMb ?? p.projectedMb ?? 0)
    }))
  }
  if (tableEntries.value.length === 0) return []
  const base = summary.value.totalSizeMb
  const growth = summary.value.dailyGrowthMb
  return [
    { label: '当前', sizeMb: base },
    { label: '+30天', sizeMb: Math.round((base + growth * 30) * 10) / 10 },
    { label: '+60天', sizeMb: Math.round((base + growth * 60) * 10) / 10 },
    { label: '+90天', sizeMb: Math.round((base + growth * 90) * 10) / 10 }
  ]
})

const forecastSvgPoints = computed(() => {
  const pts = forecastPoints.value
  if (pts.length === 0) return []
  const maxV = Math.max(...pts.map((p) => p.sizeMb), 1)
  const minV = Math.min(...pts.map((p) => p.sizeMb), 0)
  const span = Math.max(1, maxV - minV * 0.85)
  const stepX = pts.length > 1 ? 284 / (pts.length - 1) : 0
  return pts.map((p, i) => {
    const x = 62 + i * stepX
    const y = 186 - ((p.sizeMb - minV * 0.85) / span) * 144
    return { ...p, x: Math.round(x), y: Math.round(Math.max(30, Math.min(186, y))) }
  })
})

const forecastLinePath = computed(() =>
  forecastSvgPoints.value.map((p, i) => `${i === 0 ? 'M' : 'L'} ${p.x} ${p.y}`).join(' ')
)
const forecastAreaPath = computed(() => {
  const pts = forecastSvgPoints.value
  if (pts.length < 2) return ''
  return `${forecastLinePath.value} L ${pts[pts.length - 1].x} 192 L ${pts[0].x} 192 Z`
})

const formatSizeMb = (mb: number) => {
  if (!Number.isFinite(mb)) return '0 MB'
  if (mb >= 1024) return `${(mb / 1024).toFixed(2)} GB`
  return `${mb.toFixed(1)} MB`
}

const truncateText = (s: string, max: number) => (max <= 3 || s.length <= max ? s : `${s.slice(0, max - 1)}…`)

const selectTreemapCell = (rect: TreemapRect) => {
  selectedTable.value = rect
}

const handleSelectionChange = (rows: any[]) => {
  selectedRecommendations.value = rows
}

const loadStorageBloat = async () => {
  if (!props.instanceId) return
  loading.value = true
  try {
    const res: any = await request.get(`/v1/power-ops/storage-bloat/${encodeURIComponent(String(props.instanceId))}`, {
      params: { dbName: props.dbName || undefined }
    })
    rawReport.value = res?.data || null
    selectedTable.value = null
  } catch {
    rawReport.value = null
  } finally {
    loading.value = false
  }
}

const createSlimTicket = async (items: any[]) => {
  if (!props.instanceId || items.length === 0) return
  const sqlList = items.map((i) => i.recommendedSql).filter(Boolean)
  creatingTicket.value = true
  try {
    const res: any = await request.post('/v1/power-ops/storage-bloat/create-slim-ticket', {
      instanceId: props.instanceId,
      dbName: props.dbName || items[0]?.dbName || '',
      actions: items,
      sqlStatements: sqlList,
      reason: `表空间与冗余索引一键瘦身治理（共 ${items.length} 项）`
    })
    const tid = res?.data?.ticketId || res?.data?.id
    if (tid) {
      ElMessage.success(`已创建索引瘦身审批工单 #${tid}`)
      router.push(`/ticket/${tid}`)
      return
    }
    setTicketPrefill({
      instanceId: props.instanceId,
      dbName: props.dbName || items[0]?.dbName || '',
      sqlText: sqlList.join('\n'),
      type: 'DDL_CHANGE',
      reason: `表空间与冗余索引瘦身（${items.length} 项）`
    })
    router.push({ path: '/ticket-create', query: { prefill: '1' } })
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '生成瘦身工单失败')
  } finally {
    creatingTicket.value = false
  }
}

const createSingleTableOptimizeTicket = async (rect: TreemapRect) => {
  await createSlimTicket([
    {
      dbName: rect.dbName || props.dbName || '',
      tableName: rect.label,
      actionType: 'OPTIMIZE_TABLE',
      recommendedSql: `OPTIMIZE TABLE \`${rect.label}\`;`
    }
  ])
}

watch(() => [props.instanceId, props.dbName], () => {
  if (props.instanceId) void loadStorageBloat()
})

onMounted(() => {
  if (props.instanceId) void loadStorageBloat()
})

defineExpose({ refresh: loadStorageBloat })
</script>

<style scoped>
.ops-subpanel { display: flex; flex-direction: column; gap: 12px; }
.panel-header-row { display: flex; justify-content: space-between; align-items: flex-start; flex-wrap: wrap; gap: 10px; }
.panel-sub { margin-top: 4px; font-size: 12.5px; color: var(--c-text-3); }
.panel-btn-group { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.kpi-strip { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
.kpi-box { background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 8px; padding: 10px 14px; display: flex; flex-direction: column; gap: 4px; }
.kpi-lbl { font-size: 12px; color: var(--c-text-3); }
.kpi-num { font-size: 20px; font-weight: 700; color: var(--c-text); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.inner-card { height: 100%; }
.heat-legend { display: flex; gap: 10px; flex-wrap: wrap; font-size: 11.5px; color: var(--c-text-3); }
.legend-chip { display: inline-flex; align-items: center; gap: 4px; }
.legend-chip i { display: inline-block; width: 10px; height: 10px; border-radius: 2px; }
.treemap-stage { display: flex; flex-direction: column; gap: 8px; }
.tm-cell { cursor: pointer; }
.selected-tm-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; padding: 8px 12px; background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 6px; font-size: 12.5px; }
.forecast-meta { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 8px; margin-top: 8px; font-size: 12px; color: var(--c-text-2); }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
</style>
