<template>
  <div class="slow-query-page">
    <div class="page-header">
      <div>
        <h2>慢查询分析与索引优化建议</h2>
        <p class="subtitle">
          自动采集 MySQL performance_schema / PostgreSQL pg_stat_statements 或平台查询日志慢指纹，汇总排行并提供智能索引推荐顾问与一键转工单能力。
        </p>
      </div>
      <div class="header-actions">
        <el-button type="success" plain :icon="MagicStick" @click="openCustomIndexAdvisor">
          智能索引推荐顾问 (Index Advisor)
        </el-button>
      </div>
    </div>

    <el-card shadow="never" style="margin-bottom: 16px">
      <el-form :inline="true" :model="query" class="filter-bar">
        <el-form-item label="目标实例">
          <el-select v-model="query.instanceId" placeholder="请选择实例" filterable style="width: 240px">
            <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="数据库">
          <el-input v-model="query.dbName" placeholder="留空表示全实例" style="width: 160px" clearable />
        </el-form-item>
        <el-form-item label="最小平均耗时(ms)">
          <el-input-number v-model="query.minAvgMs" :min="0" :max="60000" :step="50" style="width: 140px" />
        </el-form-item>
        <el-form-item label="Top N">
          <el-input-number v-model="query.limit" :min="5" :max="100" style="width: 110px" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="loading" @click="runAnalysis">开始采集分析</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-alert v-if="report?.notice" :title="report.notice" type="info" show-icon style="margin-bottom: 14px" />

    <el-row v-if="report" :gutter="14" style="margin-bottom: 16px">
      <el-col :span="6">
        <el-card shadow="never">
          <div class="metric-label">数据来源</div>
          <div class="metric-val">{{ sourceLabel(report.source) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="metric-label">慢查询指纹数</div>
          <div class="metric-val">{{ report.digestCount || 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="metric-label">累计调用 / 总耗时</div>
          <div class="metric-val">{{ report.totalCalls || 0 }} 次 / {{ report.totalTimeMs || 0 }} ms</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="metric-label">疑似全表扫描指纹</div>
          <div class="metric-val danger">{{ report.fullScanCount || 0 }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never">
      <el-table :data="report?.items || []" v-loading="loading" stripe>
        <el-table-column prop="schemaName" label="数据库" width="130" />
        <el-table-column label="SQL 指纹" min-width="320">
          <template #default="{ row }">
            <code class="sql-code">{{ row.digestText }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="execCount" label="调用次数" width="95" sortable />
        <el-table-column prop="avgMs" label="平均(ms)" width="100" sortable />
        <el-table-column prop="maxMs" label="峰值(ms)" width="100" sortable />
        <el-table-column prop="totalMs" label="总耗时(ms)" width="110" sortable />
        <el-table-column label="全表扫描" width="95">
          <template #default="{ row }">
            <el-tag v-if="row.fullScan" type="danger" size="small">是</el-tag>
            <el-tag v-else type="success" size="small">否</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="225" fixed="right">
          <template #default="{ row }">
            <el-button link type="success" @click="openSmartIndexAdvisor(row)">智能索引顾问</el-button>
            <el-button link type="primary" @click="openAdvisor(row)">AI 索引建议</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 原有规则与 AI 诊断弹窗 -->
    <el-dialog v-model="advisorVisible" title="慢查询诊断与索引优化建议" width="760px">
      <div v-loading="advising">
        <div class="section-title">目标 SQL：</div>
        <pre class="sql-preview">{{ advisorSql }}</pre>

        <div class="section-title" style="margin-top: 14px">规则引擎快速诊断：</div>
        <ul class="tips-list">
          <li v-for="(tip, i) in advisorResult?.heuristicAdvice || []" :key="i">{{ tip }}</li>
        </ul>

        <div v-if="advisorResult?.aiAdvice" style="margin-top: 14px">
          <div class="section-title">AI 深度调优与索引 DDL 建议：</div>
          <pre class="ai-box">{{ advisorResult.aiAdvice }}</pre>
        </div>
      </div>
    </el-dialog>

    <!-- 智能索引推荐顾问 (Index Advisor) 侧边抽屉 -->
    <el-drawer
      v-model="indexAdvisorVisible"
      title="智能索引推荐顾问 (Index Advisor)"
      size="min(820px, 92vw)"
      append-to-body
    >
      <div class="index-advisor-body">
        <div class="ia-form-box">
          <div class="ia-context-row">
            <el-select v-model="iaTargetInstanceId" placeholder="目标实例" filterable size="small" style="width: 240px;">
              <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
            </el-select>
            <el-input v-model="iaTargetDbName" placeholder="目标数据库名" size="small" style="width: 180px;" clearable />
            <el-button
              type="primary"
              size="small"
              :icon="MagicStick"
              :loading="indexAdvising"
              @click="runSmartIndexAdvisor"
            >
              分析并生成索引方案
            </el-button>
          </div>
          <el-input
            v-model="iaSqlText"
            type="textarea"
            :rows="4"
            placeholder="请输入待分析的慢查询 SELECT / UPDATE / DELETE SQL 语句..."
            style="margin-top: 10px; font-family: monospace;"
          />
        </div>

        <div v-loading="indexAdvising" class="ia-results-wrap">
          <div v-if="iaReport" class="ia-meta-strip">
            <el-tag size="small" :type="iaReport.metadataSource === 'LIVE_SCHEMA' ? 'success' : 'info'" effect="plain">
              {{ iaReport.metadataSource === 'LIVE_SCHEMA' ? '分析模式：实时库索引与基数元数据' : '分析模式：SQL 语法树启发式静态分析' }}
            </el-tag>
            <span v-if="Array.isArray(iaReport.tables) && iaReport.tables.length > 0" class="ia-tables-summary">
              涉及表：<code>{{ iaReport.tables.join(', ') }}</code>
            </span>
          </div>

          <el-alert
            v-if="iaReport?.summary"
            :title="iaReport.summary"
            type="info"
            show-icon
            :closable="false"
            style="margin-bottom: 12px;"
          />

          <!-- SQL 反模式与索引诊断提醒 -->
          <div v-if="normalizedAdvisorWarnings.length > 0" class="ia-warnings-section">
            <el-alert
              v-for="(warn, wIdx) in normalizedAdvisorWarnings"
              :key="`warn-${wIdx}`"
              :title="warn"
              type="info"
              show-icon
              :closable="false"
              style="margin-bottom: 8px;"
            />
          </div>

          <!-- 冗余索引告警区 -->
          <div v-if="normalizedRedundantAlerts.length > 0" class="ia-redundant-section">
            <div class="section-title">冗余 / 前缀重叠索引告警 ({{ normalizedRedundantAlerts.length }})</div>
            <el-alert
              v-for="(alert, idx) in normalizedRedundantAlerts"
              :key="`red-${idx}`"
              type="warning"
              show-icon
              :closable="false"
              style="margin-bottom: 8px;"
            >
              <template #title>
                <b>{{ alert.tableName ? `${alert.tableName}.` : '' }}{{ alert.indexName }}</b>
                <span v-if="alert.coveredBy"> 已被 <code>{{ alert.coveredBy }}</code> 左侧前缀覆盖</span>
              </template>
              <template #default>
                <div class="ia-redundant-detail">
                  <span>{{ alert.reason }}</span>
                  <el-button
                    v-if="alert.dropDdl"
                    size="small"
                    link
                    type="danger"
                    @click="handoffToTicket(alert.dropDdl, `清理冗余索引 ${alert.indexName}`)"
                  >
                    转交清理工单 →
                  </el-button>
                </div>
              </template>
            </el-alert>
          </div>

          <!-- 推荐索引卡片列表 -->
          <div v-if="normalizedRecommendations.length > 0" class="ia-cards-list">
            <div class="section-title">推荐索引方案 ({{ normalizedRecommendations.length }})</div>
            <div
              v-for="(rec, idx) in normalizedRecommendations"
              :key="`rec-${idx}`"
              class="ia-rec-card"
            >
              <div class="ia-rec-head">
                <div class="ia-rec-title-group">
                  <span class="ia-stars" :title="`推荐优先级 ${rec.stars} / 3 星`">
                    {{ renderStars(rec.stars) }}
                  </span>
                  <el-tag size="small" :type="rec.stars >= 3 ? 'danger' : (rec.stars === 2 ? 'warning' : 'info')" effect="dark">
                    {{ rec.stars >= 3 ? '强烈推荐' : (rec.stars === 2 ? '建议建立' : '可选优化') }}
                  </el-tag>
                  <span v-if="rec.tableName" class="ia-table-name">{{ rec.tableName }}</span>
                </div>
                <div class="ia-reduction-badge">
                  预估扫描行数下降 <b>{{ rec.estimatedReductionPct }}%</b>
                </div>
              </div>

              <!-- 预估收益进度条 -->
              <div class="ia-progress-row">
                <el-progress
                  :percentage="Math.min(100, Math.max(5, rec.estimatedReductionPct))"
                  :status="rec.estimatedReductionPct >= 60 ? 'success' : undefined"
                  :stroke-width="8"
                  :show-text="false"
                  style="flex: 1;"
                />
                <span class="ia-progress-text">-{{ rec.estimatedReductionPct }}% 行扫描</span>
              </div>

              <!-- 最左前缀列序与选择性依据 -->
              <div v-if="rec.columns.length > 0" class="ia-cols-row">
                <span class="ia-cols-lbl">联合索引最左前缀顺序：</span>
                <template v-for="(col, cIdx) in rec.columns" :key="`${idx}-${col}`">
                  <el-tag size="small" type="primary" effect="plain" class="ia-col-pill">
                    {{ cIdx + 1 }}. {{ col }}<template v-if="rec.cardinalityMap[col]"> (基数 {{ rec.cardinalityMap[col].toLocaleString() }})</template>
                  </el-tag>
                  <span v-if="cIdx < rec.columns.length - 1" class="ia-col-arrow">→</span>
                </template>
              </div>

              <div class="ia-rationale">
                <b>最左前缀与选择性分析：</b>{{ rec.reason }}
              </div>

              <!-- CREATE INDEX DDL 区块 -->
              <div class="ia-ddl-box">
                <pre class="sql-preview ia-ddl-pre">{{ rec.ddl }}</pre>
                <div class="ia-ddl-actions">
                  <el-button size="small" :icon="CopyDocument" @click="copyDdl(rec.ddl)">
                    复制 DDL
                  </el-button>
                  <el-button
                    size="small"
                    type="primary"
                    :icon="Promotion"
                    @click="handoffToTicket(rec.ddl, `慢查询索引优化：为 ${rec.tableName || '目标表'} 新增推荐索引`)"
                  >
                    转交索引变更工单
                  </el-button>
                </div>
              </div>
            </div>
          </div>

          <el-empty
            v-else-if="iaReport && !indexAdvising"
            description="当前 SQL 暂未识别到需要新增的高收益索引，或现有索引已充分覆盖"
            :image-size="68"
          />
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { CopyDocument, MagicStick, Promotion } from '@element-plus/icons-vue'
import request from '../utils/request'
import { setTicketPrefill } from '../utils/ticketPrefill'

interface NormalizedIndexRecommendation {
  tableName: string
  indexName: string
  columns: string[]
  cardinalityMap: Record<string, number>
  stars: number
  estimatedReductionPct: number
  ddl: string
  reason: string
}

interface NormalizedRedundantAlert {
  tableName: string
  indexName: string
  coveredBy: string
  reason: string
  dropDdl: string
}

const router = useRouter()
const loading = ref(false)
const advising = ref(false)
const instances = ref<any[]>([])
const report = ref<any>(null)
const advisorVisible = ref(false)
const advisorSql = ref('')
const advisorResult = ref<any>(null)

const indexAdvisorVisible = ref(false)
const indexAdvising = ref(false)
const iaTargetInstanceId = ref<number | undefined>(undefined)
const iaTargetDbName = ref('')
const iaSqlText = ref('')
const iaReport = ref<any>(null)

const query = reactive<{
  instanceId?: number
  dbName: string
  minAvgMs: number
  limit: number
}>({
  instanceId: undefined,
  dbName: '',
  minAvgMs: 0,
  limit: 30
})

const normalizedRecommendations = computed<NormalizedIndexRecommendation[]>(() => {
  const rawList =
    iaReport.value?.recommendations ||
    iaReport.value?.suggestions ||
    iaReport.value?.indexes ||
    []
  if (!Array.isArray(rawList)) return []
  return rawList.map((item: any) => {
    const rawStars = Number(item.stars ?? item.priority ?? 2)
    const stars = Math.min(3, Math.max(1, Number.isFinite(rawStars) ? Math.round(rawStars) : 2))
    const rawPct = Number(item.estimatedReductionPct ?? item.scanReductionPct ?? item.reductionPct ?? 50)
    const estimatedReductionPct = Math.min(99, Math.max(1, Number.isFinite(rawPct) ? Math.round(rawPct) : 50))
    const cols = Array.isArray(item.columns)
      ? item.columns.map(String)
      : typeof item.columns === 'string'
        ? item.columns.split(',').map((s: string) => s.trim()).filter(Boolean)
        : []
    const rawCardMap = item.cardinalityMap && typeof item.cardinalityMap === 'object' ? item.cardinalityMap : {}
    const cardinalityMap: Record<string, number> = {}
    for (const [k, v] of Object.entries(rawCardMap)) {
      const n = Number(v)
      if (Number.isFinite(n) && n > 0) cardinalityMap[k] = n
    }
    return {
      tableName: String(item.tableName || item.table || ''),
      indexName: String(item.indexName || ''),
      columns: cols,
      cardinalityMap,
      stars,
      estimatedReductionPct,
      ddl: String(item.ddl || item.createIndexSql || item.sql || ''),
      reason: String(item.reason || item.rationale || '基于 WHERE 等值过滤列前置、范围与排序列后置的最左前缀原则推导。')
    }
  }).filter((r: NormalizedIndexRecommendation) => Boolean(r.ddl))
})

const normalizedAdvisorWarnings = computed<string[]>(() => {
  const raw = iaReport.value?.warnings
  if (!Array.isArray(raw)) return []
  return raw.filter((item: unknown): item is string => typeof item === 'string' && item.trim().length > 0)
})

const normalizedRedundantAlerts = computed<NormalizedRedundantAlert[]>(() => {
  const rawList =
    iaReport.value?.redundantIndexes ||
    iaReport.value?.redundantAlerts ||
    []
  if (!Array.isArray(rawList)) return []
  return rawList.map((item: any) => {
    if (typeof item === 'string') {
      return {
        tableName: '',
        indexName: '冗余索引提示',
        coveredBy: '',
        reason: item,
        dropDdl: ''
      }
    }
    return {
      tableName: String(item.tableName || item.table || ''),
      indexName: String(item.redundantIndex || item.indexName || item.name || '冗余索引'),
      coveredBy: String(item.coveredByIndex || item.coveredBy || item.coveringIndex || ''),
      reason: String(item.reason || item.message || '该索引字段序列已被另一复合索引的最左前缀完全覆盖，建议评估清理以减少写入维护开销。'),
      dropDdl: String(item.dropDdl || '')
    }
  })
})

const renderStars = (count: number): string => {
  const clamped = Math.min(3, Math.max(1, count))
  return '★'.repeat(clamped) + '☆'.repeat(3 - clamped)
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
    if (instances.value.length > 0 && !query.instanceId) {
      query.instanceId = instances.value[0].id
    }
  } catch {
    instances.value = []
  }
}

const runAnalysis = async () => {
  if (!query.instanceId) {
    ElMessage.warning('请先选择目标数据库实例')
    return
  }
  loading.value = true
  try {
    const res: any = await request.get('/v1/slow-query/analyze', {
      params: {
        instanceId: query.instanceId,
        dbName: query.dbName || undefined,
        limit: query.limit,
        minAvgMs: query.minAvgMs
      }
    })
    report.value = res?.data
  } catch (e: any) {
    ElMessage.error(e?.message || '采集慢查询数据失败')
  } finally {
    loading.value = false
  }
}

const openAdvisor = async (row: any) => {
  advisorSql.value = row.sampleSql || row.digestText || ''
  advisorResult.value = null
  advisorVisible.value = true
  advising.value = true
  try {
    const res: any = await request.post('/v1/slow-query/advise', {
      instanceId: query.instanceId,
      dbName: row.schemaName || query.dbName,
      sqlText: advisorSql.value,
      metrics: {
        execCount: row.execCount,
        avgMs: row.avgMs,
        maxMs: row.maxMs,
        rowsExamined: row.rowsExamined,
        fullScan: row.fullScan
      }
    })
    advisorResult.value = res?.data
  } catch (e: any) {
    ElMessage.error(e?.message || '获取优化建议失败')
  } finally {
    advising.value = false
  }
}

const openCustomIndexAdvisor = () => {
  iaTargetInstanceId.value = query.instanceId || instances.value[0]?.id
  iaTargetDbName.value = query.dbName || ''
  iaReport.value = null
  indexAdvisorVisible.value = true
}

const openSmartIndexAdvisor = async (row: any) => {
  iaTargetInstanceId.value = query.instanceId
  iaTargetDbName.value = row.schemaName || query.dbName || ''
  iaSqlText.value = row.sampleSql || row.digestText || ''
  iaReport.value = null
  indexAdvisorVisible.value = true
  await runSmartIndexAdvisor()
}

const runSmartIndexAdvisor = async () => {
  if (!iaTargetInstanceId.value) {
    ElMessage.warning('请先选择目标数据库实例')
    return
  }
  if (!iaSqlText.value.trim()) {
    ElMessage.warning('请输入需要诊断推荐索引的 SQL 语句')
    return
  }
  indexAdvising.value = true
  try {
    const res: any = await request.post('/v1/slow-query/index-advisor', {
      instanceId: iaTargetInstanceId.value,
      dbName: iaTargetDbName.value.trim() || undefined,
      sqlText: iaSqlText.value.trim()
    })
    iaReport.value = res?.data || {}
  } catch (e: any) {
    if (!e?.__toastShown) {
      ElMessage.error(e?.message || '获取智能索引推荐失败')
    }
  } finally {
    indexAdvising.value = false
  }
}

const copyDdl = async (ddl: string) => {
  if (!ddl) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(ddl)
      ElMessage.success('索引 DDL 已复制到剪贴板')
      return
    }
  } catch {
    // fallback below
  }
  const ta = document.createElement('textarea')
  ta.value = ddl
  ta.setAttribute('readonly', '')
  ta.style.cssText = 'position:fixed;top:-9999px;opacity:0'
  document.body.appendChild(ta)
  ta.select()
  document.execCommand('copy')
  ta.remove()
  ElMessage.success('索引 DDL 已复制到剪贴板')
}

const handoffToTicket = (ddl: string, reason: string) => {
  const instId = iaTargetInstanceId.value || query.instanceId
  if (!instId) {
    ElMessage.warning('请先选择目标实例后再转交变更工单')
    return
  }
  const dbName = iaTargetDbName.value.trim() || query.dbName.trim() || ''
  setTicketPrefill({
    instanceId: instId,
    dbName,
    sqlText: ddl.endsWith(';') ? ddl : `${ddl};`,
    reason,
    type: 'DDL_CHANGE'
  })
  indexAdvisorVisible.value = false
  router.push({
    path: '/ticket-create',
    query: {
      prefill: '1',
      instanceId: String(instId),
      ...(dbName ? { dbName } : {})
    }
  })
}

const sourceLabel = (src: string) => {
  if (src === 'PERFORMANCE_SCHEMA') return 'MySQL performance_schema'
  if (src === 'PG_STAT_STATEMENTS') return 'PostgreSQL pg_stat_statements'
  return 'Pacer 平台查询审计日志'
}

onMounted(loadInstances)
</script>

<style scoped>
.slow-query-page { padding: 4px; }
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}
.page-header h2 { margin: 0 0 6px; font-size: 20px; }
.subtitle { margin: 0; color: var(--c-text-3, #64748b); font-size: 13px; }
.metric-label { font-size: 12px; color: var(--c-text-3, #64748b); margin-bottom: 6px; }
.metric-val { font-size: 18px; font-weight: 600; color: var(--c-text, #0f172a); }
.metric-val.danger { color: #dc2626; }
.sql-code { font-family: monospace; font-size: 12px; word-break: break-all; }
.section-title { font-weight: 600; margin-bottom: 8px; color: var(--c-text); }
.sql-preview { background: #0f172a; color: #e2e8f0; padding: 10px 12px; border-radius: 6px; font-size: 12px; overflow-x: auto; white-space: pre-wrap; margin: 0; }
.tips-list { margin: 0; padding-left: 20px; line-height: 1.7; color: var(--c-text-2, #334155); }
.ai-box { background: var(--c-muted-bg, #f8fafc); border: 1px solid var(--c-border, #e2e8f0); padding: 12px; border-radius: 6px; white-space: pre-wrap; font-size: 13px; line-height: 1.6; }

.index-advisor-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.ia-form-box {
  padding: 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.ia-context-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.ia-results-wrap {
  min-height: 140px;
}

.ia-meta-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 10px;
}

.ia-tables-summary {
  font-size: 12px;
  color: var(--c-text-3);
}

.ia-warnings-section {
  margin-bottom: 10px;
}

.ia-redundant-section {
  margin-bottom: 14px;
}

.ia-redundant-detail {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 4px;
  font-size: 12.5px;
}

.ia-cards-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.ia-rec-card {
  padding: 14px 16px;
  border-radius: 10px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  box-shadow: var(--shadow-sm);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.ia-rec-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.ia-rec-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ia-stars {
  color: #f59e0b;
  font-size: 16px;
  letter-spacing: 2px;
}

.ia-table-name {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-weight: 700;
  font-size: 13px;
  color: var(--c-text);
}

.ia-reduction-badge {
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 12px;
  background: var(--c-success-soft);
  color: var(--c-success);
  border: 1px solid var(--c-success-border);
}

.ia-progress-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.ia-progress-text {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-success);
  min-width: 82px;
  text-align: right;
}

.ia-cols-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
}

.ia-cols-lbl {
  color: var(--c-text-3);
  font-weight: 600;
}

.ia-col-pill {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-weight: 600;
}

.ia-col-arrow {
  color: var(--c-text-4);
}

.ia-rationale {
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--c-text-2);
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--c-muted-bg);
}

.ia-ddl-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ia-ddl-pre {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.ia-ddl-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
