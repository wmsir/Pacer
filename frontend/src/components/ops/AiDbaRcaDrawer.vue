<template>
  <el-drawer
    :model-value="modelValue"
    title="AI DBA 自主只读工具链根因诊断 (RCA Agent)"
    size="min(760px, 94vw)"
    append-to-body
    @update:model-value="handleVisibleChange"
  >
    <div class="rca-wrap">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="诊断引擎仅调用只读元信息工具（慢日志指纹、锁等待阻塞树、表结构索引与执行计划），自动对字面量脱敏后再输出根因结论与可执行索引建议。"
        style="margin-bottom: 12px;"
      />

      <el-form label-position="top" size="small">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标实例">
              <el-select
                v-if="instances.length > 0"
                v-model="form.instanceId"
                filterable
                style="width: 100%;"
                placeholder="选择诊断实例"
              >
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
              <el-input v-else :model-value="String(form.instanceId || '-')" disabled />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库">
              <el-input v-model="form.dbName" placeholder="如 orders_prod" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="故障现象 / 排查问题">
          <el-input
            v-model="form.question"
            placeholder="例如：订单详情页查询响应突然飙升至 5 秒，排查是否存在锁阻塞或全表扫描"
          />
        </el-form-item>

        <el-form-item label="疑似问题 SQL（选填，留空将自动采集近期 Top 慢查询与活跃锁阻塞）">
          <el-input
            v-model="form.sql"
            type="textarea"
            :rows="4"
            placeholder="SELECT * FROM orders WHERE buyer_phone = '138****0000' ORDER BY created_at DESC LIMIT 50;"
          />
        </el-form-item>

        <div class="rca-actions">
          <el-button type="primary" :loading="diagnosing" @click="runDiagnose">
            启动自主只读根因诊断
          </el-button>
          <el-button plain @click="fillDemoQuestion">载入典型慢查询排查模板</el-button>
        </div>
      </el-form>

      <!-- 诊断结果展示 -->
      <div v-if="report" class="rca-result">
        <!-- 安全校验清单 -->
        <div v-if="safetyChecks.length > 0" class="section-card">
          <div class="sec-head">
            <strong>安全与合规校验 ({{ safetyChecks.length }})</strong>
          </div>
          <div class="safety-chips">
            <el-tag
              v-for="(chk, idx) in safetyChecks"
              :key="`sc-${idx}`"
              size="small"
              :type="chk.passed === false ? 'danger' : 'success'"
              effect="light"
            >
              {{ chk.passed === false ? '✕' : '✓' }} {{ chk.name || chk.label || chk.rule || chk }}
            </el-tag>
          </div>
        </div>

        <!-- 证据采集链路 -->
        <div v-if="evidenceChain.length > 0" class="section-card">
          <div class="sec-head">
            <strong>只读工具证据链 ({{ evidenceChain.length }} 步)</strong>
          </div>
          <el-timeline>
            <el-timeline-item
              v-for="(ev, idx) in evidenceChain"
              :key="`ev-${idx}`"
              :type="ev.status === 'WARN' || ev.status === 'ALERT' ? 'warning' : 'primary'"
              :timestamp="ev.tool || ev.step || `证据 #${idx + 1}`"
              placement="top"
            >
              <div class="ev-card">
                <div class="ev-title">{{ ev.title || ev.summary || ev.tool }}</div>
                <div v-if="ev.detail || ev.finding" class="ev-detail">{{ ev.detail || ev.finding }}</div>
              </div>
            </el-timeline-item>
          </el-timeline>
        </div>

        <!-- 根因结论 -->
        <div class="section-card">
          <div class="sec-head">
            <strong>根因定位结论 ({{ rootCauses.length }})</strong>
          </div>
          <div v-if="report.summary || report.conclusion" class="conclusion-banner">
            {{ report.summary || report.conclusion }}
          </div>
          <div v-for="(rc, idx) in rootCauses" :key="`rc-${idx}`" class="rc-item">
            <div class="rc-head">
              <el-tag size="small" :type="severityType(rc.severity)" effect="dark">{{ rc.severity || 'HIGH' }}</el-tag>
              <b>{{ rc.title || rc.cause || rc.category }}</b>
              <span v-if="rc.confidence" class="muted-sub" style="margin-left: auto;">置信度 {{ rc.confidence }}%</span>
            </div>
            <p class="rc-desc">{{ rc.detail || rc.description || rc.explanation }}</p>
          </div>
        </div>

        <!-- 推荐索引 -->
        <div v-if="recommendedIndexes.length > 0" class="section-card">
          <div class="sec-head">
            <strong>推荐索引与一键提单 ({{ recommendedIndexes.length }})</strong>
          </div>
          <div v-for="(idxRec, i) in recommendedIndexes" :key="`idx-${i}`" class="idx-rec-box">
            <pre class="mini-code">{{ typeof idxRec === 'string' ? idxRec : (idxRec.ddl || idxRec.sql || idxRec.statement) }}</pre>
            <div class="idx-rec-actions">
              <span class="muted-sub">{{ typeof idxRec === 'object' ? (idxRec.reason || idxRec.benefit || '降低全表扫描与排序开销') : '' }}</span>
              <div>
                <el-button size="small" link type="primary" @click="copySql(typeof idxRec === 'string' ? idxRec : (idxRec.ddl || idxRec.sql))">
                  复制 DDL
                </el-button>
                <el-button size="small" link type="success" @click="sendDdlToTicket(typeof idxRec === 'string' ? idxRec : (idxRec.ddl || idxRec.sql))">
                  带入变更工单
                </el-button>
              </div>
            </div>
          </div>
        </div>

        <!-- 改写后推荐 SQL -->
        <div v-if="report.rewrittenSql" class="section-card">
          <div class="sec-head">
            <strong>等价性能优化改写 SQL</strong>
            <el-button size="small" plain @click="copySql(report.rewrittenSql)">复制改写 SQL</el-button>
          </div>
          <pre class="mini-code">{{ report.rewrittenSql }}</pre>
        </div>
      </div>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import { setTicketPrefill } from '../../utils/ticketPrefill'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    instances?: any[]
    instanceId?: number | string | ''
    dbName?: string
    initialSql?: string
    initialQuestion?: string
  }>(),
  {
    instances: () => [],
    instanceId: '',
    dbName: '',
    initialSql: '',
    initialQuestion: ''
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', visible: boolean): void
}>()

const router = useRouter()
const diagnosing = ref(false)
const report = ref<any>(null)

const form = reactive({
  instanceId: props.instanceId || '' as number | string | '',
  dbName: props.dbName || '',
  sql: props.initialSql || '',
  question: props.initialQuestion || ''
})

watch(
  () => [props.modelValue, props.instanceId, props.dbName, props.initialSql, props.initialQuestion],
  () => {
    if (props.modelValue) {
      if (props.instanceId) form.instanceId = props.instanceId
      if (props.dbName) form.dbName = props.dbName
      if (props.initialSql && !form.sql) form.sql = props.initialSql
      if (props.initialQuestion && !form.question) form.question = props.initialQuestion
    }
  }
)

const handleVisibleChange = (val: boolean) => {
  emit('update:modelValue', val)
}

const evidenceChain = computed<any[]>(() =>
  Array.isArray(report.value?.evidenceChain) ? report.value.evidenceChain : []
)
const rootCauses = computed<any[]>(() =>
  Array.isArray(report.value?.rootCauses) ? report.value.rootCauses : []
)
const recommendedIndexes = computed<any[]>(() =>
  Array.isArray(report.value?.recommendedIndexes) ? report.value.recommendedIndexes : []
)
const safetyChecks = computed<any[]>(() =>
  Array.isArray(report.value?.safetyChecks) ? report.value.safetyChecks : []
)

const severityType = (sev?: string): 'danger' | 'warning' | 'primary' | 'info' => {
  const s = String(sev || '').toUpperCase()
  if (s === 'CRITICAL' || s === 'HIGH') return 'danger'
  if (s === 'MEDIUM' || s === 'WARN') return 'warning'
  return 'primary'
}

const fillDemoQuestion = () => {
  form.question = '排查当前库最慢查询与锁等待阻塞根因，给出安全索引优化建议'
}

const runDiagnose = async () => {
  if (!form.instanceId) {
    ElMessage.warning('请先选择要诊断的数据库实例')
    return
  }
  diagnosing.value = true
  try {
    const res: any = await request.post('/v1/ai/agent/diagnose', {
      instanceId: form.instanceId,
      dbName: form.dbName.trim() || undefined,
      sql: form.sql.trim() || undefined,
      question: form.question.trim() || '请对当前实例与 SQL 执行只读根因诊断并给出索引建议'
    })
    report.value = res?.data || null
    ElMessage.success('AI DBA 只读工具链根因诊断已完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '根因诊断执行失败')
  } finally {
    diagnosing.value = false
  }
}

const copySql = async (sql?: string) => {
  if (!sql) return
  try {
    await navigator.clipboard.writeText(sql)
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

const sendDdlToTicket = (ddl?: string) => {
  if (!ddl || !form.instanceId) return
  setTicketPrefill({
    instanceId: form.instanceId,
    dbName: form.dbName,
    sqlText: ddl,
    type: 'DDL_CHANGE',
    reason: 'AI DBA 根因诊断推荐索引优化'
  })
  emit('update:modelValue', false)
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}
</script>

<style scoped>
.rca-wrap { display: flex; flex-direction: column; gap: 12px; }
.rca-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.rca-result { display: flex; flex-direction: column; gap: 12px; margin-top: 6px; }
.section-card { border: 1px solid var(--c-border); border-radius: 8px; padding: 12px 14px; background: var(--c-surface); }
.sec-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; font-size: 13.5px; }
.safety-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.ev-card { background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 6px; padding: 8px 10px; }
.ev-title { font-weight: 600; font-size: 13px; color: var(--c-text); }
.ev-detail { margin-top: 4px; font-size: 12px; color: var(--c-text-2); white-space: pre-wrap; }
.conclusion-banner { padding: 10px 12px; border-radius: 6px; background: rgba(37, 99, 235, 0.08); border: 1px solid rgba(37, 99, 235, 0.25); font-size: 13px; line-height: 1.6; margin-bottom: 10px; }
.rc-item { padding: 8px 10px; border: 1px solid var(--c-border); border-radius: 6px; margin-bottom: 8px; background: var(--c-muted-bg); }
.rc-head { display: flex; align-items: center; gap: 8px; }
.rc-desc { margin: 6px 0 0; font-size: 12.5px; color: var(--c-text-2); line-height: 1.55; }
.idx-rec-box { border: 1px solid var(--c-border); border-radius: 6px; padding: 8px 10px; margin-bottom: 8px; }
.idx-rec-actions { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 6px; }
.mini-code { margin: 0; padding: 8px 10px; border-radius: 6px; background: #0f172a; color: #e2e8f0; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; white-space: pre-wrap; overflow-x: auto; }
.muted-sub { font-size: 11.5px; color: var(--c-text-3); }
</style>
