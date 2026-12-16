<template>
  <div class="slow-query-page">
    <div class="page-header">
      <div>
        <h2>慢查询分析与索引优化建议</h2>
        <p class="subtitle">自动采集 MySQL performance_schema / PostgreSQL pg_stat_statements 或平台查询日志慢指纹，汇总排行并一键生成索引建议。</p>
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
        <el-table-column label="操作" width="135" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openAdvisor(row)">AI 索引建议</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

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
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../utils/request'

const loading = ref(false)
const advising = ref(false)
const instances = ref<any[]>([])
const report = ref<any>(null)
const advisorVisible = ref(false)
const advisorSql = ref('')
const advisorResult = ref<any>(null)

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

const sourceLabel = (src: string) => {
  if (src === 'PERFORMANCE_SCHEMA') return 'MySQL performance_schema'
  if (src === 'PG_STAT_STATEMENTS') return 'PostgreSQL pg_stat_statements'
  return 'Pacer 平台查询审计日志'
}

onMounted(loadInstances)
</script>

<style scoped>
.slow-query-page { padding: 4px; }
.page-header h2 { margin: 0 0 6px; font-size: 20px; }
.subtitle { margin: 0 0 14px; color: #64748b; font-size: 13px; }
.metric-label { font-size: 12px; color: #64748b; margin-bottom: 6px; }
.metric-val { font-size: 18px; font-weight: 600; color: #0f172a; }
.metric-val.danger { color: #dc2626; }
.sql-code { font-family: monospace; font-size: 12px; word-break: break-all; }
.section-title { font-weight: 600; margin-bottom: 6px; }
.sql-preview { background: #0f172a; color: #e2e8f0; padding: 10px 12px; border-radius: 6px; font-size: 12px; overflow-x: auto; white-space: pre-wrap; }
.tips-list { margin: 0; padding-left: 20px; line-height: 1.7; color: #334155; }
.ai-box { background: #f8fafc; border: 1px solid #e2e8f0; padding: 12px; border-radius: 6px; white-space: pre-wrap; font-size: 13px; line-height: 1.6; }
</style>
