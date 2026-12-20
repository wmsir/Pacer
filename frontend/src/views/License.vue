<template>
  <div class="license-container page-container">
    <div class="license-hero">
      <div>
        <div class="hero-title-row">
          <h2 class="hero-title">授权管理</h2>
          <el-tag :type="stateTagType" effect="dark" round size="small">{{ stateLabel }}</el-tag>
        </div>
        <p class="hero-sub">查看当前版本、配额用量与功能开关；导入授权码即可升级到专业版或企业版。</p>
      </div>
      <div class="hero-actions">
        <el-button :icon="Refresh" :loading="loading" @click="fetchStatus">刷新</el-button>
        <el-button type="warning" plain tag="a" href="https://fwpt.cn/pacer.html" target="_blank" rel="noopener noreferrer">
          了解版本与获取授权
        </el-button>
        <el-button v-if="isAdmin" type="success" plain @click="openOnlineActivate">在线激活 / 续费</el-button>
        <el-button v-if="isAdmin" type="primary" :icon="Upload" @click="openActivate">离线导入授权码</el-button>
      </div>
    </div>

    <el-alert
      v-if="status.message"
      :type="alertType"
      :closable="false"
      show-icon
      :title="status.message"
      class="state-alert"
    />
    <el-alert
      v-if="status.publicKeyPresent === false"
      type="info"
      :closable="false"
      show-icon
      title="当前构建未内置授权公钥，只能以社区版运行。"
      class="state-alert"
    />
    <el-alert
      v-if="status.expiringSoon && status.daysUntilExpiry !== null && status.daysUntilExpiry !== undefined && status.daysUntilExpiry >= 0"
      type="warning"
      :closable="false"
      show-icon
      :title="`授权到期提醒：当前授权距离到期仅剩 ${status.daysUntilExpiry} 天（到期日 ${status.expiresAt}），请提前在线续费或导入新授权码以免中断高级功能。`"
      class="state-alert"
    />
    <el-alert
      v-if="status.edition === 'COMMUNITY'"
      type="warning"
      :closable="false"
      show-icon
      title="社区版仅限非商业使用。企业内部生产等任何商业使用，都需要导入专业版或企业版授权码。"
      class="state-alert"
    />

    <div class="license-grid" v-loading="loading">
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">授权信息</span>
            <span v-if="status.licenseId" class="muted">授权编号：{{ status.licenseId }}</span>
          </div>
        </template>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="版本">{{ status.editionName || '社区版' }}</el-descriptions-item>
          <el-descriptions-item label="授权来源">{{ sourceLabel }}</el-descriptions-item>
          <el-descriptions-item label="被授权方">{{ status.licensee || '—' }}</el-descriptions-item>
          <el-descriptions-item label="签发日期">{{ status.issuedAt || '—' }}</el-descriptions-item>
          <el-descriptions-item label="到期日期">{{ status.expiresAt || (status.licenseId ? '永久' : '—') }}</el-descriptions-item>
          <el-descriptions-item label="绑定本安装">{{ status.boundToInstallation ? '是' : '否' }}</el-descriptions-item>
          <el-descriptions-item label="安装 ID" :span="2">
            <div class="code-row">
              <code>{{ status.installationId || '—' }}</code>
              <el-button size="small" link type="primary" @click="copyInstallationId">复制</el-button>
            </div>
            <div class="muted small">购买或续费时请把安装 ID 发给销售，用于签发绑定本安装的授权码。</div>
          </el-descriptions-item>
          <el-descriptions-item label="宿主机硬件指纹 (防复制绑定)" :span="2">
            <div class="code-row">
              <code>{{ status.hardwareFingerprint || '—' }}</code>
            </div>
            <div class="muted small">系统自动校验宿主机硬件指纹与防回拨保护，防止授权文件被复制到其他机器或篡改时间续期。</div>
          </el-descriptions-item>
        </el-descriptions>

        <div class="usage-block">
          <div class="usage-row">
            <span>数据库实例</span>
            <span class="muted">{{ usageText(status.instanceCount, status.maxInstances) }}</span>
          </div>
          <el-progress
            v-if="status.maxInstances > 0"
            :percentage="percent(status.instanceCount, status.maxInstances)"
            :status="percent(status.instanceCount, status.maxInstances) >= 100 ? 'exception' : undefined"
          />
          <div class="usage-row">
            <span>启用用户</span>
            <span class="muted">{{ usageText(status.userCount, status.maxUsers) }}</span>
          </div>
          <el-progress
            v-if="status.maxUsers > 0"
            :percentage="percent(status.userCount, status.maxUsers)"
            :status="percent(status.userCount, status.maxUsers) >= 100 ? 'exception' : undefined"
          />
        </div>

        <div v-if="isAdmin && status.source === 'file'" class="danger-zone">
          <el-button type="danger" plain size="small" @click="handleDeactivate">移除授权码</el-button>
          <span class="muted small">移除后回到社区版，已有数据不会丢失。</span>
        </div>
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">功能</span>
            <span class="muted">{{ enabledCount }} / {{ (status.features || []).length }} 已启用</span>
          </div>
        </template>
        <div class="feature-list">
          <div v-for="f in status.features || []" :key="f.code" class="feature-item">
            <el-icon :class="f.enabled ? 'on' : 'off'">
              <CircleCheckFilled v-if="f.enabled" />
              <Lock v-else />
            </el-icon>
            <span class="feat-name">{{ f.name }}</span>
            <el-tag v-if="!f.enabled" size="small" type="info" effect="plain">需升级</el-tag>
          </div>
        </div>
      </el-card>
    </div>

    <el-card shadow="never" class="edition-compare-card">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">版本能力对比（社区版 vs 专业版 / 企业版）</span>
          <el-button type="primary" link tag="a" href="https://fwpt.cn/pacer.html" target="_blank" rel="noopener noreferrer">
            前往官网申请升级 →
          </el-button>
        </div>
      </template>
      <div class="edition-grid">
        <div class="edition-col" :class="{ active: status.edition === 'COMMUNITY' }">
          <div class="edition-head">
            <span class="edition-name">社区版</span>
            <el-tag size="small" type="info" effect="plain">个人非商业免费</el-tag>
          </div>
          <ul class="edition-list">
            <li>核心 SQL 编辑器、静态安全审核与基础查询</li>
            <li>限定数量数据库实例与协作席位</li>
            <li>标准工单提交与基础操作日志</li>
            <li>仅限个人学习与非商业场景使用</li>
          </ul>
        </div>
        <div class="edition-col highlight" :class="{ active: status.edition !== 'COMMUNITY' }">
          <div class="edition-head">
            <span class="edition-name">专业版 / 企业版</span>
            <el-tag size="small" type="success" effect="dark">企业生产推荐</el-tag>
          </div>
          <ul class="edition-list">
            <li>支持多级审批流转、微批安全流控与变更自动回滚</li>
            <li>扩展或无上限实例与团队席位配额</li>
            <li>支持脱敏策略、高危阻断、合规审计报表与专属服务支持</li>
            <li>完整企业内部生产与商业使用授权</li>
          </ul>
          <div class="edition-cta">
            <el-button type="primary" size="small" tag="a" href="https://fwpt.cn/pacer.html" target="_blank" rel="noopener noreferrer">
              获取正式授权 / 咨询升级
            </el-button>
          </div>
        </div>
      </div>
    </el-card>

    <el-dialog v-model="activateVisible" title="导入授权码" width="560px" destroy-on-close>
      <el-input
        v-model="licenseKey"
        type="textarea"
        :rows="6"
        placeholder="粘贴以 PACER1. 开头的授权码"
      />
      <div class="muted small" style="margin-top: 8px;">
        授权码在服务器本地校验，不会上传到任何外部服务。
      </div>
      <template #footer>
        <el-button @click="activateVisible = false">取消</el-button>
        <el-button type="primary" :loading="activating" :disabled="!licenseKey.trim()" @click="handleActivate">
          激活
        </el-button>
      </template>
    </el-dialog>

    <!-- F11: 在线激活 / 续费兑换弹窗 -->
    <el-dialog v-model="onlineActivateVisible" title="授权在线激活 / 续费兑换" width="540px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="在线激活码 / 续费兑换码" required>
          <el-input v-model="onlineForm.activationCode" placeholder="输入厂商签发的在线激活码（自动绑定当前设备配额）" />
        </el-form-item>
        <el-form-item label="在线授权服务器地址（选填，留空则使用系统默认官方授权服务）">
          <el-input v-model="onlineForm.serverUrl" placeholder="留空将自动连接默认授权服务地址" />
        </el-form-item>
      </el-form>
      <div class="muted small">
        提交时将携带本机安装 ID（<code>{{ status.installationId }}</code>）与硬件指纹（<code>{{ status.hardwareFingerprint }}</code>），获取签名授权后自动生效。
      </div>
      <template #footer>
        <el-button @click="onlineActivateVisible = false">取消</el-button>
        <el-button type="primary" :loading="onlineActivating" :disabled="!onlineForm.activationCode.trim()" @click="handleOnlineActivate">
          立即在线激活
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheckFilled, Lock, Refresh, Upload } from '@element-plus/icons-vue'
import request from '../utils/request'
import { useUserStore } from '../store/user'

interface FeatureState {
  code: string
  name: string
  enabled: boolean
}

interface LicenseStatus {
  state: string
  valid: boolean
  edition: string
  editionName: string
  message: string
  installationId: string
  hardwareFingerprint?: string
  daysUntilExpiry?: number | null
  expiringSoon?: boolean
  publicKeyPresent: boolean
  source: string
  graceDays: number
  licenseId?: string
  licensee?: string
  issuedAt?: string
  expiresAt?: string
  boundToInstallation?: boolean
  maxInstances: number
  maxUsers: number
  instanceCount: number
  userCount: number
  features: FeatureState[]
}

const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin)
const onlineActivateVisible = ref(false)
const onlineActivating = ref(false)
const onlineForm = ref({ activationCode: '', serverUrl: '' })

const openOnlineActivate = () => {
  onlineForm.value = { activationCode: '', serverUrl: '' }
  onlineActivateVisible.value = true
}

const handleOnlineActivate = async () => {
  onlineActivating.value = true
  try {
    const res: any = await request.post('/v1/license/activate-online', onlineForm.value)
    if (res.data) {
      status.value = res.data
    }
    onlineActivateVisible.value = false
    ElMessage.success('在线激活成功，新授权已立即生效')
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '在线激活失败')
    }
  } finally {
    onlineActivating.value = false
  }
}

const loading = ref(false)
const activating = ref(false)
const activateVisible = ref(false)
const licenseKey = ref('')
const status = ref<LicenseStatus>({
  state: 'COMMUNITY',
  valid: true,
  edition: 'COMMUNITY',
  editionName: '社区版',
  message: '',
  installationId: '',
  publicKeyPresent: true,
  source: '',
  graceDays: 14,
  maxInstances: 0,
  maxUsers: 0,
  instanceCount: 0,
  userCount: 0,
  features: []
})

const STATE_LABELS: Record<string, string> = {
  COMMUNITY: '社区版',
  ACTIVE: '授权有效',
  GRACE: '已过期（宽限期内）',
  EXPIRED: '授权已过期',
  INVALID: '授权码无效'
}

const stateLabel = computed(() => STATE_LABELS[status.value.state] || status.value.state)
const stateTagType = computed(() => {
  switch (status.value.state) {
    case 'ACTIVE':
      return 'success'
    case 'GRACE':
      return 'warning'
    case 'EXPIRED':
    case 'INVALID':
      return 'danger'
    default:
      return 'info'
  }
})
const alertType = computed(() => {
  switch (status.value.state) {
    case 'ACTIVE':
      return 'success'
    case 'GRACE':
      return 'warning'
    case 'EXPIRED':
    case 'INVALID':
      return 'error'
    default:
      return 'info'
  }
})
const sourceLabel = computed(() => {
  switch (status.value.source) {
    case 'env':
      return '系统环境配置'
    case 'file':
      return '控制台导入'
    default:
      return '未导入'
  }
})
const enabledCount = computed(() => (status.value.features || []).filter(f => f.enabled).length)

const usageText = (used: number, max: number) => {
  if (max === -1 || max === undefined || max === null) return `${used ?? 0} / 不限`
  return `${used ?? 0} / ${max}`
}
const percent = (used: number, max: number) => {
  if (!max || max <= 0) return 0
  return Math.min(100, Math.round(((used || 0) / max) * 100))
}

const fetchStatus = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/license/status')
    if (res?.data) status.value = res.data
  } finally {
    loading.value = false
  }
}

const copyInstallationId = async () => {
  if (!status.value.installationId) return
  try {
    await navigator.clipboard.writeText(status.value.installationId)
    ElMessage.success('安装 ID 已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选中复制')
  }
}

const openActivate = () => {
  licenseKey.value = ''
  activateVisible.value = true
}

const handleActivate = async () => {
  activating.value = true
  try {
    const res: any = await request.post('/v1/license/activate', { licenseKey: licenseKey.value.trim() })
    if (res?.data) status.value = res.data
    activateVisible.value = false
    ElMessage.success('授权码已激活')
  } finally {
    activating.value = false
  }
}

const handleDeactivate = async () => {
  try {
    await ElMessageBox.confirm('移除后系统回到社区版，超出社区版配额的实例和用户仍保留，但不能再新增。确定移除吗？', '移除授权码', {
      type: 'warning',
      confirmButtonText: '移除',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  const res: any = await request.delete('/v1/license')
  if (res?.data) status.value = res.data
  ElMessage.success('授权码已移除')
}

onMounted(fetchStatus)
</script>

<style scoped>
.license-hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 16px;
}
.hero-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.hero-title {
  margin: 0;
  font-size: 20px;
  color: var(--c-text);
}
.hero-sub {
  margin: 6px 0 0;
  color: var(--c-text-3, #64748b);
  font-size: 13px;
}
.hero-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}
.state-alert {
  margin-bottom: 12px;
}
.license-grid {
  display: grid;
  grid-template-columns: 3fr 2fr;
  gap: 16px;
}
@media (max-width: 960px) {
  .license-grid {
    grid-template-columns: 1fr;
  }
}
.card-hdr {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.card-hdr-title {
  font-weight: 600;
}
.muted {
  color: var(--c-text-3, #64748b);
  font-size: 13px;
}
.small {
  font-size: 12px;
  margin-top: 4px;
}
.code-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.code-row code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.usage-block {
  margin-top: 16px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.usage-row {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
}
.danger-zone {
  margin-top: 16px;
  display: flex;
  align-items: center;
  gap: 10px;
}
.feature-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.feature-item {
  display: flex;
  align-items: center;
  gap: 8px;
}
.feature-item .on {
  color: var(--el-color-success);
}
.feature-item .off {
  color: var(--c-text-4, #94a3b8);
}
.feat-name {
  flex: 1;
}
.edition-compare-card {
  margin-top: 16px;
}
.edition-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}
@media (max-width: 768px) {
  .edition-grid {
    grid-template-columns: 1fr;
  }
}
.edition-col {
  border: 1px solid var(--el-border-color-light, #e2e8f0);
  border-radius: 10px;
  padding: 16px;
  background: var(--el-fill-color-blank, #fff);
}
.edition-col.highlight {
  border-color: var(--el-color-primary-light-5, #93c5fd);
}
.edition-col.active {
  box-shadow: 0 0 0 1px var(--el-color-primary, #2563eb) inset;
}
.edition-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}
.edition-name {
  font-weight: 600;
  font-size: 15px;
  color: var(--c-text);
}
.edition-list {
  margin: 0;
  padding-left: 18px;
  color: var(--c-text-2, #475569);
  font-size: 13px;
  line-height: 1.8;
}
.edition-cta {
  margin-top: 14px;
}
</style>
