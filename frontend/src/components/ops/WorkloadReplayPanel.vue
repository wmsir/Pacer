<template>
  <div class="ops-subpanel">
    <div class="panel-header-row">
      <div>
        <strong>生产流量回放与影子压测 (10,000 条异步节拍 + EXPLAIN 退化检测)</strong>
        <div class="panel-sub">
          支持高达 10,000 条生产只读 SQL 负载捕获，按原始到达时间戳间隔以 1x / 2x / 5x 异步并发节拍回放，自动对比源目执行计划 (EXPLAIN) 识别全表扫描退化并输出 P50/P95/P99 耗时退化矩阵。
        </div>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" :loading="loading" @click="loadJobs">刷新任务</el-button>
        <el-button size="small" type="primary" @click="openCaptureDialog">+ 捕获流量并创建回放任务</el-button>
      </div>
    </div>

    <el-table :data="jobs" v-loading="loading" border stripe size="small" highlight-current-row @row-click="selectJob">
      <el-table-column prop="jobName" label="压测任务名称" min-width="170" />
      <el-table-column label="源库 → 影子目标库" min-width="200">
        <template #default="{ row }">
          <span>{{ getInstanceName(row.sourceInstanceId) }} → <b>{{ getInstanceName(row.targetInstanceId) }}</b></span>
          <div class="muted-sub">数据库：<code>{{ row.dbName }}</code></div>
        </template>
      </el-table-column>
      <el-table-column label="倍速 / 语句数" width="120" align="center">
        <template #default="{ row }">
          <el-tag size="small" type="primary" effect="plain">{{ row.speedMultiplier || 1 }}x</el-tag>
          <span class="muted-sub" style="margin-left: 6px;">{{ row.totalQueries ?? 0 }} 条</span>
        </template>
      </el-table-column>
      <el-table-column label="P95 对比 (源 vs 目标)" width="175" align="center">
        <template #default="{ row }">
          <span>{{ row.p95SourceMs ?? 0 }}ms → </span>
          <b :class="Number(row.p95TargetMs || 0) > Number(row.p95SourceMs || 0) * 1.2 ? 'text-danger' : 'text-success'">
            {{ row.p95TargetMs ?? 0 }}ms
          </b>
        </template>
      </el-table-column>
      <el-table-column label="报错 / 结果差异 / 全扫退化" width="205" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="Number(row.errorCount || 0) > 0 ? 'danger' : 'success'" effect="plain">
            错 {{ row.errorCount ?? 0 }}
          </el-tag>
          <el-tag size="small" :type="Number(row.resultDiffCount || 0) > 0 ? 'warning' : 'info'" effect="plain" style="margin-left: 4px;">
            差 {{ row.resultDiffCount ?? 0 }}
          </el-tag>
          <el-tag
            v-if="Number(row.fullScanRegressionCount || row.explainRegressionCount || 0) > 0"
            size="small"
            type="danger"
            effect="dark"
            style="margin-left: 4px;"
          >
            EXPLAIN 全扫退化 {{ row.fullScanRegressionCount || row.explainRegressionCount }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="statusTagType(row.status)" effect="dark">{{ row.status || 'CREATED' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="225" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" :loading="executingId === row.id" @click.stop="executeJob(row)">
            执行回放
          </el-button>
          <el-button link type="success" @click.stop="refreshJobStatus(row)">
            进度
          </el-button>
          <el-button link type="info" @click.stop="selectJob(row)">
            退化矩阵
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 回放退化矩阵与差异分析报告 -->
    <el-card v-if="activeJob" shadow="never">
      <template #header>
        <div class="panel-header-row" style="margin-bottom: 0;">
          <strong>P50 / P95 / P99 耗时退化矩阵 · {{ activeJob.jobName }}</strong>
          <el-tag size="small" :type="Number(activeJob.errorCount || 0) > 0 ? 'danger' : 'success'">
            倍速 {{ activeJob.speedMultiplier || 1 }}x · 总计 {{ activeJob.totalQueries ?? 0 }} 条只读 SQL
          </el-tag>
        </div>
      </template>

      <div class="kpi-strip" style="margin-bottom: 12px;">
        <div class="kpi-box">
          <span class="kpi-lbl">P50 延迟对比</span>
          <strong class="kpi-num" style="font-size: 16px;">{{ parsedReport.p50SourceMs }}ms → {{ parsedReport.p50TargetMs }}ms</strong>
        </div>
        <div class="kpi-box" :class="parsedReport.p95TargetMs > parsedReport.p95SourceMs * 1.2 ? 'is-danger' : 'is-success'">
          <span class="kpi-lbl">P95 延迟对比</span>
          <strong class="kpi-num" style="font-size: 16px;">{{ parsedReport.p95SourceMs }}ms → {{ parsedReport.p95TargetMs }}ms</strong>
        </div>
        <div class="kpi-box" :class="parsedReport.p99TargetMs > parsedReport.p99SourceMs * 1.2 ? 'is-danger' : 'is-success'">
          <span class="kpi-lbl">P99 延迟对比</span>
          <strong class="kpi-num" style="font-size: 16px;">{{ parsedReport.p99SourceMs }}ms → {{ parsedReport.p99TargetMs }}ms</strong>
        </div>
        <div class="kpi-box" :class="Number(activeJob.resultDiffCount || 0) > 0 ? 'is-warning' : 'is-success'">
          <span class="kpi-lbl">结果集校验差异</span>
          <strong class="kpi-num">{{ activeJob.resultDiffCount ?? 0 }} 条</strong>
        </div>
        <div class="kpi-box" :class="parsedReport.fullScanRegressions > 0 ? 'is-danger' : 'is-success'">
          <span class="kpi-lbl">EXPLAIN 全表扫描退化</span>
          <strong class="kpi-num">{{ parsedReport.fullScanRegressions }} 条</strong>
        </div>
      </div>

      <el-table v-if="parsedReport.items.length > 0" :data="parsedReport.items" size="small" border stripe max-height="260">
        <el-table-column type="index" label="#" width="48" align="center" />
        <el-table-column prop="sql" label="回放 SQL" min-width="250" show-overflow-tooltip>
          <template #default="{ row }"><code class="mono-inline">{{ row.sql }}</code></template>
        </el-table-column>
        <el-table-column prop="sourceMs" label="源耗时(ms)" width="96" align="right" />
        <el-table-column prop="targetMs" label="目标耗时(ms)" width="106" align="right" />
        <el-table-column label="退化倍率" width="95" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="Number(row.regressionRatio || 1) > 1.3 ? 'danger' : 'success'" effect="plain">
              {{ Number(row.regressionRatio || 1).toFixed(2) }}x
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="结果一致性" width="105" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.error ? 'danger' : (row.resultMatched === false ? 'warning' : 'success')">
              {{ row.error ? '执行报错' : (row.resultMatched === false ? '结果差异' : '一致') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="EXPLAIN 执行计划" width="155" align="center">
          <template #default="{ row }">
            <el-tag
              v-if="row.fullScanRegression || row.explainRegression"
              size="small"
              type="danger"
              effect="dark"
            >
              全表扫描退化 ({{ row.targetAccessType || 'ALL' }})
            </el-tag>
            <el-tag v-else size="small" type="success" effect="plain">
              {{ row.targetAccessType || '计划稳定' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="error" label="报错详情" min-width="170" show-overflow-tooltip />
      </el-table>
      <div v-else class="muted-sub">点击「执行回放」后将展示逐条 SQL 的耗时对比与结果摘要差异明细。</div>
    </el-card>

    <!-- 捕获流量创建回放任务弹窗 -->
    <el-dialog v-model="captureDialogVisible" title="捕获生产流量并创建影子回放任务" width="640px" append-to-body destroy-on-close>
      <el-form :model="captureForm" label-width="120px">
        <el-form-item label="任务名称" required>
          <el-input v-model="captureForm.jobName" placeholder="例如：升级 8.4 影子库 2x 压测回放" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="流量源实例" required>
              <el-select v-model="captureForm.sourceInstanceId" filterable style="width: 100%;">
                <el-option v-for="inst in instances" :key="`rs-${inst.id}`" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="影子目标实例" required>
              <el-select v-model="captureForm.targetInstanceId" filterable style="width: 100%;">
                <el-option v-for="inst in instances" :key="`rt-${inst.id}`" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-input v-model="captureForm.dbName" placeholder="如 shop_prod" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="回放倍速">
              <el-radio-group v-model="captureForm.speedMultiplier">
                <el-radio-button :value="1">1x 原速</el-radio-button>
                <el-radio-button :value="2">2x 加压</el-radio-button>
                <el-radio-button :value="5">5x 洪峰</el-radio-button>
              </el-radio-group>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="捕获上限条数">
              <el-input-number v-model="captureForm.captureLimit" :min="5" :max="10000" :step="100" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="异步时间戳节拍">
              <el-switch
                v-model="captureForm.timestampPacing"
                active-text="按到达间隔异步节拍"
                inactive-text="连续顺序回放"
              />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="EXPLAIN 对比">
          <el-switch
            v-model="captureForm.compareExplain"
            active-text="自动对比源目执行计划并标注 ALL / Seq Scan 退化"
          />
        </el-form-item>
        <el-form-item label="自定义只读 SQL">
          <el-input
            v-model="captureForm.customSqlLines"
            type="textarea"
            :rows="5"
            placeholder="留空则自动从查询审计日志捕获近期只读 SQL；也可每行输入一条 SELECT 语句进行定向压测"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="captureDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="capturing" @click="submitCapture">创建回放任务</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'

const props = defineProps<{
  instances: any[]
  instanceId?: number | string | ''
  dbName?: string
}>()

const loading = ref(false)
const capturing = ref(false)
const executingId = ref<number | string | null>(null)
const jobs = ref<any[]>([])
const activeJob = ref<any>(null)
const captureDialogVisible = ref(false)

const captureForm = reactive({
  jobName: '',
  sourceInstanceId: '' as number | string | '',
  targetInstanceId: '' as number | string | '',
  dbName: '',
  speedMultiplier: 1,
  captureLimit: 500,
  timestampPacing: true,
  compareExplain: true,
  customSqlLines: ''
})

const getInstanceName = (id: number | string | null | undefined) => {
  const hit = props.instances.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
}

const statusTagType = (s?: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' => {
  const u = String(s || '').toUpperCase()
  if (u === 'COMPLETED' || u === 'SUCCESS') return 'success'
  if (u === 'RUNNING') return 'primary'
  if (u === 'FAILED' || u === 'ERROR') return 'danger'
  return 'info'
}

const parsedReport = computed(() => {
  const job = activeJob.value
  const fallback = {
    p50SourceMs: 0,
    p50TargetMs: 0,
    p95SourceMs: Number(job?.p95SourceMs || 0),
    p95TargetMs: Number(job?.p95TargetMs || 0),
    p99SourceMs: 0,
    p99TargetMs: 0,
    fullScanRegressions: Number(job?.fullScanRegressionCount || job?.explainRegressionCount || 0),
    items: [] as any[]
  }
  if (!job?.reportJson) return fallback
  try {
    const obj = typeof job.reportJson === 'string' ? JSON.parse(job.reportJson) : job.reportJson
    const items = Array.isArray(obj.items) ? obj.items : Array.isArray(obj.queries) ? obj.queries : Array.isArray(obj.results) ? obj.results : []
    const itemRegressions = items.filter((it: any) => Boolean(it?.fullScanRegression || it?.explainRegression)).length
    return {
      p50SourceMs: Number(obj.p50SourceMs ?? obj.sourceP50Ms ?? 0),
      p50TargetMs: Number(obj.p50TargetMs ?? obj.targetP50Ms ?? 0),
      p95SourceMs: Number(obj.p95SourceMs ?? obj.sourceP95Ms ?? job.p95SourceMs ?? 0),
      p95TargetMs: Number(obj.p95TargetMs ?? obj.targetP95Ms ?? job.p95TargetMs ?? 0),
      p99SourceMs: Number(obj.p99SourceMs ?? obj.sourceP99Ms ?? 0),
      p99TargetMs: Number(obj.p99TargetMs ?? obj.targetP99Ms ?? 0),
      fullScanRegressions: Number(obj.fullScanRegressions ?? obj.explainRegressionCount ?? itemRegressions),
      items
    }
  } catch {
    return fallback
  }
})

const loadJobs = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/replay/jobs', {
      params: { sourceInstanceId: props.instanceId || undefined }
    })
    jobs.value = Array.isArray(res?.data) ? res.data : []
    if (jobs.value.length > 0 && !activeJob.value) {
      activeJob.value = jobs.value[0]
    }
  } catch {
    jobs.value = []
  } finally {
    loading.value = false
  }
}

const selectJob = (row: any) => {
  activeJob.value = row
}

const openCaptureDialog = () => {
  captureForm.jobName = ''
  captureForm.sourceInstanceId = props.instanceId || props.instances[0]?.id || ''
  captureForm.targetInstanceId = props.instances[1]?.id || props.instances[0]?.id || ''
  captureForm.dbName = props.dbName || ''
  captureForm.speedMultiplier = 2
  captureForm.captureLimit = 50
  captureForm.customSqlLines = ''
  captureDialogVisible.value = true
}

const submitCapture = async () => {
  if (!captureForm.jobName.trim() || !captureForm.sourceInstanceId || !captureForm.targetInstanceId || !captureForm.dbName.trim()) {
    ElMessage.warning('请完整填写任务名称、源/目标实例及数据库名')
    return
  }
  const queries = captureForm.customSqlLines
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean)
  capturing.value = true
  try {
    const res: any = await request.post('/v1/platform-parity/replay/capture', {
      jobName: captureForm.jobName.trim(),
      sourceInstanceId: captureForm.sourceInstanceId,
      targetInstanceId: captureForm.targetInstanceId,
      dbName: captureForm.dbName.trim(),
      speedMultiplier: captureForm.speedMultiplier,
      limit: captureForm.captureLimit,
      asyncMode: captureForm.timestampPacing,
      timestampPacing: captureForm.timestampPacing,
      compareExplain: captureForm.compareExplain,
      queries: queries.length > 0 ? queries : undefined
    })
    ElMessage.success('生产只读流量捕获完成')
    captureDialogVisible.value = false
    await loadJobs()
    if (res?.data) activeJob.value = res.data
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '流量捕获失败')
  } finally {
    capturing.value = false
  }
}

const refreshJobStatus = async (row: any) => {
  try {
    const res: any = await request.get(`/v1/platform-parity/replay/jobs/${encodeURIComponent(String(row.id))}/status`)
    if (res?.data) {
      activeJob.value = { ...row, ...res.data }
      ElMessage.success(`回放任务「${row.jobName}」当前状态：${res.data.status || row.status || 'RUNNING'}`)
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '查询回放进度失败')
  }
}

const executeJob = async (row: any) => {
  executingId.value = row.id
  try {
    const res: any = await request.post(`/v1/platform-parity/replay/jobs/${encodeURIComponent(String(row.id))}/execute`, {
      speedMultiplier: row.speedMultiplier || 1,
      asyncMode: captureForm.timestampPacing,
      timestampPacing: captureForm.timestampPacing,
      compareExplain: captureForm.compareExplain
    })
    if (res?.data) {
      activeJob.value = res.data
    }
    ElMessage.success(`影子压测回放任务「${row.jobName}」执行完成`)
    await loadJobs()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '回放执行失败')
  } finally {
    executingId.value = null
  }
}

watch(() => props.instanceId, () => {
  void loadJobs()
})

onMounted(() => {
  void loadJobs()
})

defineExpose({ refresh: loadJobs })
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
.kpi-box.is-success .kpi-num { color: var(--c-success); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.muted-sub { font-size: 11.5px; color: var(--c-text-3); margin-top: 2px; }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.text-danger { color: var(--c-danger); }
.text-success { color: var(--c-success); }
</style>
