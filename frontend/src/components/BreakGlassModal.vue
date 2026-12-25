<template>
  <el-dialog
    :model-value="modelValue"
    title="应急破窗通道（双人复核 · 24h 强制事后补审）"
    width="min(860px, 94vw)"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-tabs v-model="activeTab" @tab-change="handleTabChange">
      <!-- Tab 1: 发起应急破窗申请 -->
      <el-tab-pane label="发起应急破窗申请" name="request">
        <el-alert
          type="warning"
          :closable="false"
          show-icon
          style="margin-bottom: 16px;"
          title="高危应急通道约束：必须指定另一位独立复核人完成双人激活；激活后系统将即时全渠道安全广播，且必须在 24 小时内由非申请人完成事后补审归档。"
        />

        <el-form :model="requestForm" label-width="124px" class="bg-form">
          <el-form-item label="目标实例" required>
            <el-input
              v-if="instanceId && instanceName"
              :model-value="`${instanceName} (#${instanceId})`"
              disabled
            />
            <el-select
              v-else
              v-model="requestForm.instanceId"
              filterable
              placeholder="请选择需要破窗抢修的数据库实例"
              style="width: 100%;"
            >
              <el-option
                v-for="inst in instanceOptions"
                :key="inst.id"
                :label="`${inst.name}${inst.env ? ` (${inst.env})` : ''} · #${inst.id}`"
                :value="inst.id"
              />
            </el-select>
          </el-form-item>

          <el-form-item label="目标数据库">
            <el-input
              v-model="requestForm.dbName"
              placeholder="可选：具体库名（留空代表该实例下紧急抢修）"
            />
          </el-form-item>

          <el-form-item label="故障单号" required>
            <el-input
              v-model="requestForm.incidentNo"
              placeholder="例如：INC-20260401-P0-01"
              maxlength="120"
            />
          </el-form-item>

          <el-form-item label="封网抢修原因" required>
            <el-input
              v-model="requestForm.reason"
              type="textarea"
              :rows="3"
              placeholder="请写明故障影响面、紧急绕过封网窗口的必要性及止血方案"
            />
          </el-form-item>

          <el-form-item label="第二复核人账号" required>
            <el-input
              v-model="requestForm.coApproverUsername"
              placeholder="请输入复核人登录账号（严禁填写申请人本人）"
            />
          </el-form-item>

          <el-form-item label="破窗有效时长" required>
            <el-radio-group v-model="requestForm.durationMinutes">
              <el-radio-button :value="15">15 分钟</el-radio-button>
              <el-radio-button :value="30">30 分钟</el-radio-button>
              <el-radio-button :value="60">60 分钟</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <el-form-item label="申请人动态口令">
            <el-input
              v-model="requestForm.applicantTotpCode"
              placeholder="若账号已开启双因素动态口令，请输入 6 位验证码"
              maxlength="6"
              inputmode="numeric"
              autocomplete="one-time-code"
              style="width: 280px;"
            />
          </el-form-item>

          <el-form-item>
            <el-button
              type="danger"
              :loading="submittingRequest"
              @click="handleCreateRequest"
            >
              提交破窗申请并生成一次性复核码
            </el-button>
          </el-form-item>
        </el-form>

        <!-- 一次性复核确认码展示区 -->
        <div v-if="createdResult" class="confirm-code-card" role="status">
          <div class="code-card-head">
            <strong>破窗申请 #{{ createdResult.id }} 已创建，请将下方一次性复核码通过安全渠道发送给复核人 {{ createdResult.coApproverUsername }}：</strong>
          </div>
          <div class="code-display-row">
            <code class="confirm-code-value">{{ createdResult.confirmCode }}</code>
            <el-button size="small" type="primary" plain :icon="CopyDocument" @click="copyConfirmCode">
              复制确认码
            </el-button>
            <el-button size="small" link type="primary" @click="switchToRecordsTab">
              前往审批确认台账 →
            </el-button>
          </div>
          <p class="code-card-tip">
            出于安全合规要求，该一次性确认码仅在此页面展示一次，请勿公开张贴在群聊中。
          </p>
        </div>
      </el-tab-pane>

      <!-- Tab 2: 破窗审批确认与 24h 事后补审台账 -->
      <el-tab-pane label="审批确认与 24h 事后补审台账" name="records">
        <div class="records-toolbar">
          <el-radio-group v-model="statusFilter" size="small" @change="loadRecords">
            <el-radio-button value="">全部</el-radio-button>
            <el-radio-button value="PENDING_CONFIRM">待复核确认</el-radio-button>
            <el-radio-button value="ACTIVE">生效中</el-radio-button>
            <el-radio-button value="EXPIRED">已结束</el-radio-button>
          </el-radio-group>
          <el-button size="small" :icon="Refresh" :loading="loadingRecords" @click="loadRecords">
            刷新台账
          </el-button>
        </div>

        <el-table :data="records" v-loading="loadingRecords" size="small" border stripe>
          <el-table-column label="故障单号 / 目标" min-width="180">
            <template #default="{ row }">
              <div class="cell-primary mono-text">{{ row.incidentNo || `#${row.id}` }}</div>
              <div class="cell-sub">{{ row.instanceName || `实例 #${row.instanceId}` }} / {{ row.dbName || '*' }}</div>
            </template>
          </el-table-column>

          <el-table-column label="双人主体" min-width="150">
            <template #default="{ row }">
              <div class="cell-primary">申请：{{ row.applicantName || row.applicantUsername }}</div>
              <div class="cell-sub">复核：{{ row.coApproverName || row.coApproverUsername }}</div>
            </template>
          </el-table-column>

          <el-table-column label="破窗状态" width="115" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="statusTagType(row.status)" effect="dark">
                {{ formatStatus(row.status) }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column label="有效期截止" width="150">
            <template #default="{ row }">
              <span class="mono-text">{{ formatTime(row.expiresAt) || '-' }}</span>
            </template>
          </el-table-column>

          <el-table-column label="24h 事后补审" width="145" align="center">
            <template #default="{ row }">
              <el-tag
                size="small"
                :type="postReviewTagType(row)"
                :effect="isPostReviewOverdue(row) ? 'dark' : 'light'"
              >
                {{ formatPostReviewStatus(row) }}
              </el-tag>
              <div v-if="row.postReviewDueAt && row.postReviewStatus !== 'COMPLETED'" class="cell-sub mono-text">
                截止 {{ formatTime(row.postReviewDueAt) }}
              </div>
            </template>
          </el-table-column>

          <el-table-column label="操作" width="155" fixed="right" align="center">
            <template #default="{ row }">
              <el-button
                v-if="row.status === 'PENDING_CONFIRM'"
                size="small"
                type="danger"
                link
                @click="openConfirmModal(row)"
              >
                双人复核激活
              </el-button>
              <el-button
                v-if="row.status !== 'PENDING_CONFIRM' && row.postReviewStatus !== 'COMPLETED'"
                size="small"
                type="primary"
                link
                @click="openPostReviewModal(row)"
              >
                提交事后补审
              </el-button>
              <span
                v-if="row.postReviewStatus === 'COMPLETED'"
                class="reviewed-done-label"
              >
                已归档
              </span>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <!-- 复核人激活弹窗 -->
    <el-dialog
      v-model="confirmDialogVisible"
      title="第二复核人激活应急破窗"
      width="460px"
      append-to-body
      destroy-on-close
    >
      <p class="sub-dialog-lead">
        故障单 <b>{{ activeRecord?.incidentNo }}</b> · 申请人 <b>{{ activeRecord?.applicantUsername }}</b>。请输入申请人提供的 6 位一次性复核确认码以激活破窗窗口。
      </p>
      <el-form :model="confirmForm" label-width="110px">
        <el-form-item label="一次性确认码" required>
          <el-input
            v-model="confirmForm.confirmCode"
            placeholder="请输入 6 位一次性确认码"
            maxlength="12"
            inputmode="numeric"
          />
        </el-form-item>
        <el-form-item label="复核人动态口令">
          <el-input
            v-model="confirmForm.coApproverTotpCode"
            placeholder="若已开启双因素口令，请输入 6 位动态码"
            maxlength="6"
            inputmode="numeric"
            autocomplete="one-time-code"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="confirmDialogVisible = false">取消</el-button>
        <el-button
          type="danger"
          :loading="submittingConfirm"
          :disabled="!confirmForm.confirmCode.trim()"
          @click="handleConfirmSubmit"
        >
          确认激活破窗窗口
        </el-button>
      </template>
    </el-dialog>

    <!-- 24h 事后补审表单弹窗 -->
    <el-dialog
      v-model="postReviewDialogVisible"
      title="24 小时强制事后补审归档"
      width="520px"
      append-to-body
      destroy-on-close
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 14px;"
        title="合规要求：事后补审必须由非原申请人的独立复核人或安全审计人员完成，并永久写入不可篡改审计链。"
      />
      <el-form :model="postReviewForm" label-width="104px">
        <el-form-item label="故障根因分析" required>
          <el-input
            v-model="postReviewForm.rootCause"
            type="textarea"
            :rows="3"
            placeholder="请记录故障触发原因及应急 SQL 处置动作"
          />
        </el-form-item>
        <el-form-item label="补审复核结论" required>
          <el-input
            v-model="postReviewForm.reviewNotes"
            type="textarea"
            :rows="3"
            placeholder="请确认实际执行语句与故障单一致，无越权读取或未授权变更"
          />
        </el-form-item>
        <el-form-item label="合规复核结果">
          <el-switch
            v-model="postReviewForm.verifiedOk"
            active-text="核查通过，操作合规"
            inactive-text="存在偏差，需追责整改"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="postReviewDialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="submittingPostReview"
          :disabled="!postReviewForm.rootCause.trim() || !postReviewForm.reviewNotes.trim()"
          @click="handlePostReviewSubmit"
        >
          提交补审并归档审计链
        </el-button>
      </template>
    </el-dialog>
  </el-dialog>
</template>

<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    instanceId?: number | null
    instanceName?: string
    dbName?: string
  }>(),
  {
    instanceId: null,
    instanceName: '',
    dbName: ''
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'activated', record: any): void
}>()

const activeTab = ref<'request' | 'records'>('request')
const instanceOptions = ref<any[]>([])

const requestForm = reactive({
  instanceId: null as number | null,
  dbName: '',
  incidentNo: '',
  reason: '',
  coApproverUsername: '',
  durationMinutes: 30,
  applicantTotpCode: ''
})

const submittingRequest = ref(false)
const createdResult = ref<{
  id: number | string
  confirmCode: string
  coApproverUsername: string
} | null>(null)

const statusFilter = ref('')
const loadingRecords = ref(false)
const records = ref<any[]>([])

const activeRecord = ref<any>(null)
const confirmDialogVisible = ref(false)
const submittingConfirm = ref(false)
const confirmForm = reactive({
  confirmCode: '',
  coApproverTotpCode: ''
})

const postReviewDialogVisible = ref(false)
const submittingPostReview = ref(false)
const postReviewForm = reactive({
  rootCause: '',
  reviewNotes: '',
  verifiedOk: true
})

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list', { silentError: true } as any)
    instanceOptions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instanceOptions.value = []
  }
}

const loadRecords = async () => {
  loadingRecords.value = true
  try {
    const res: any = await request.get('/v1/break-glass/records', {
      params: statusFilter.value ? { status: statusFilter.value } : undefined,
      silentError: true
    } as any)
    records.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    records.value = []
  } finally {
    loadingRecords.value = false
  }
}

const handleTabChange = (tab: string | number) => {
  if (tab === 'records') {
    void loadRecords()
  }
}

const switchToRecordsTab = () => {
  activeTab.value = 'records'
  void loadRecords()
}

const handleCreateRequest = async () => {
  const targetInstanceId = props.instanceId ?? requestForm.instanceId
  if (!targetInstanceId) {
    ElMessage.warning('请选择目标数据库实例')
    return
  }
  if (!requestForm.incidentNo.trim() || !requestForm.reason.trim() || !requestForm.coApproverUsername.trim()) {
    ElMessage.warning('请完整填写故障单号、抢修原因和第二复核人账号')
    return
  }
  submittingRequest.value = true
  try {
    const res: any = await request.post('/v1/break-glass/request', {
      instanceId: targetInstanceId,
      dbName: requestForm.dbName.trim() || undefined,
      incidentNo: requestForm.incidentNo.trim(),
      reason: requestForm.reason.trim(),
      coApproverUsername: requestForm.coApproverUsername.trim(),
      durationMinutes: requestForm.durationMinutes,
      applicantTotpCode: requestForm.applicantTotpCode.trim() || undefined
    })
    const data = res?.data || {}
    const record = data.record || data
    const confirmCode = data.confirmCode || data.confirmationCode || record.confirmCode || ''
    createdResult.value = {
      id: record.id ?? data.id ?? '',
      confirmCode: String(confirmCode || '已通过带外渠道发送'),
      coApproverUsername: requestForm.coApproverUsername.trim()
    }
    ElMessage.success('应急破窗申请已发起，请通知第二复核人确认激活')
    void loadRecords()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '提交应急破窗申请失败')
    }
  } finally {
    submittingRequest.value = false
  }
}

const copyConfirmCode = async () => {
  const code = createdResult.value?.confirmCode
  if (!code) return
  try {
    await navigator.clipboard.writeText(code)
    ElMessage.success('已复制一次性复核确认码')
  } catch {
    ElMessage.warning('浏览器限制自动剪贴板写入，请手动选中复制')
  }
}

const openConfirmModal = (row: any) => {
  activeRecord.value = row
  confirmForm.confirmCode = ''
  confirmForm.coApproverTotpCode = ''
  confirmDialogVisible.value = true
}

const handleConfirmSubmit = async () => {
  if (!activeRecord.value?.id || !confirmForm.confirmCode.trim()) return
  submittingConfirm.value = true
  try {
    const res: any = await request.post(`/v1/break-glass/${activeRecord.value.id}/confirm`, {
      confirmCode: confirmForm.confirmCode.trim(),
      coApproverTotpCode: confirmForm.coApproverTotpCode.trim() || undefined
    })
    const activatedRecord = res?.data || activeRecord.value
    ElMessage.success('应急破窗已双人复核激活，全渠道安全广播已发送')
    confirmDialogVisible.value = false
    emit('activated', activatedRecord)
    await loadRecords()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '复核激活失败，请检查确认码或复核人身份')
    }
  } finally {
    submittingConfirm.value = false
  }
}

const openPostReviewModal = (row: any) => {
  activeRecord.value = row
  postReviewForm.rootCause = row.rootCause || ''
  postReviewForm.reviewNotes = row.postReviewNotes || ''
  postReviewForm.verifiedOk = true
  postReviewDialogVisible.value = true
}

const handlePostReviewSubmit = async () => {
  if (!activeRecord.value?.id) return
  submittingPostReview.value = true
  try {
    await request.post(`/v1/break-glass/${activeRecord.value.id}/post-review`, {
      rootCause: postReviewForm.rootCause.trim(),
      reviewNotes: postReviewForm.reviewNotes.trim(),
      verifiedOk: postReviewForm.verifiedOk
    })
    ElMessage.success('24 小时事后补审已归档')
    postReviewDialogVisible.value = false
    await loadRecords()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '提交事后补审失败')
    }
  } finally {
    submittingPostReview.value = false
  }
}

const formatTime = (val?: string) => {
  if (!val) return ''
  return String(val).replace('T', ' ').slice(0, 16)
}

const statusTagType = (status: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'ACTIVE') return 'danger'
  if (s === 'PENDING_CONFIRM') return 'warning'
  return 'info'
}

const formatStatus = (status: string) => {
  const map: Record<string, string> = {
    PENDING_CONFIRM: '待复核',
    ACTIVE: '破窗生效中',
    EXPIRED: '已到期',
    REVOKED: '已撤销'
  }
  return map[String(status || '').toUpperCase()] || status || '-'
}

const isPostReviewOverdue = (row: any): boolean => {
  const st = String(row?.postReviewStatus || '').toUpperCase()
  if (st === 'OVERDUE') return true
  if (st === 'COMPLETED') return false
  if (row?.postReviewDueAt) {
    const ts = Date.parse(String(row.postReviewDueAt))
    if (!Number.isNaN(ts) && ts < Date.now()) return true
  }
  return false
}

const postReviewTagType = (row: any) => {
  if (String(row?.postReviewStatus || '').toUpperCase() === 'COMPLETED') return 'success'
  if (isPostReviewOverdue(row)) return 'danger'
  return 'warning'
}

const formatPostReviewStatus = (row: any) => {
  if (String(row?.postReviewStatus || '').toUpperCase() === 'COMPLETED') return '补审已完成'
  if (isPostReviewOverdue(row)) return '补审已逾期'
  return '待 24h 补审'
}

watch(
  () => props.modelValue,
  visible => {
    if (visible) {
      createdResult.value = null
      requestForm.instanceId = props.instanceId ?? null
      requestForm.dbName = props.dbName || ''
      if (!props.instanceId) {
        void loadInstances()
      }
      if (activeTab.value === 'records') {
        void loadRecords()
      }
    }
  }
)
</script>

<style scoped>
.bg-form {
  max-width: 680px;
}

.confirm-code-card {
  margin-top: 14px;
  padding: 14px 16px;
  border-radius: var(--radius-md);
  border: 1px solid var(--c-danger-border);
  background: var(--c-danger-soft);
}

.code-card-head {
  font-size: 13px;
  color: var(--c-danger-strong);
  margin-bottom: 10px;
}

.code-display-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.confirm-code-value {
  font-family: var(--fwpt-font-mono);
  font-size: 22px;
  font-weight: 700;
  letter-spacing: 4px;
  padding: 6px 14px;
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  color: var(--c-danger);
  border: 1px solid var(--c-danger-border);
}

.code-card-tip {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--c-danger-strong);
}

.records-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.cell-primary {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-text);
}

.cell-sub {
  font-size: 11.5px;
  color: var(--c-text-3);
  margin-top: 2px;
}

.mono-text {
  font-family: var(--fwpt-font-mono);
}

.reviewed-done-label {
  font-size: 12px;
  color: var(--c-success);
  font-weight: 500;
}

.sub-dialog-lead {
  margin: 0 0 14px;
  font-size: 13px;
  color: var(--c-text-2);
  line-height: 1.55;
}
</style>
