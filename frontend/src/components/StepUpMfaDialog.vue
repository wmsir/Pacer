<template>
  <el-dialog
    :model-value="modelValue"
    title="高危操作二次身份核验 (Step-Up MFA)"
    width="490px"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-loading="loadingStatus" class="stepup-body">
      <div class="stepup-target-card">
        <div class="stepup-row">
          <span class="stepup-label">待授权高危操作</span>
          <strong class="stepup-action">{{ actionLabel }}</strong>
        </div>
        <div class="stepup-row">
          <span class="stepup-label">操作标识</span>
          <code class="stepup-code">{{ actionCode }}</code>
        </div>
        <div v-if="targetRef" class="stepup-row">
          <span class="stepup-label">目标对象</span>
          <code class="stepup-code">{{ targetRef }}</code>
        </div>
        <div class="stepup-row">
          <span class="stepup-label">核验有效时长</span>
          <span class="stepup-meta">{{ statusInfo.ttlSeconds }} 秒内免重复弹窗</span>
        </div>
      </div>

      <!-- 核验方式切换：已绑定 Passkey 且浏览器支持时提供双模式选择 -->
      <div v-if="passkeyAvailable" class="method-switch-bar">
        <el-radio-group v-model="activeChannel" size="default" class="method-radio-group">
          <el-radio-button value="PASSKEY">硬件密钥 / 生物识别 (Passkey)</el-radio-button>
          <el-radio-button value="TOTP">6 位动态口令 (TOTP / 密码回退)</el-radio-button>
        </el-radio-group>
      </div>

      <!-- 模式 A：Passkey / 硬件安全密钥 / 生物识别 -->
      <div v-if="activeChannel === 'PASSKEY' && passkeyAvailable" class="passkey-verify-panel">
        <div class="passkey-icon-ring" aria-hidden="true">
          <el-icon :size="26"><Key /></el-icon>
        </div>
        <div class="passkey-panel-title">硬件安全密钥 / 生物识别快捷核验</div>
        <p class="passkey-panel-desc">
          已检测到当前账号绑定 <b>{{ passkeyCount }}</b> 枚安全密钥。点击下方按钮唤醒系统指纹、面容或 USB 安全密钥完成零口令二次授权。
        </p>
        <el-button
          type="primary"
          size="large"
          :loading="verifying"
          @click="handlePasskeyVerify"
        >
          使用安全密钥 / 生物识别核验
        </el-button>
        <div v-if="passkeyError" class="passkey-error-box">
          <el-alert :title="passkeyError" type="warning" :closable="false" show-icon />
          <el-button link type="primary" size="small" @click="activeChannel = 'TOTP'">
            改用 6 位动态口令 / 密码核验 →
          </el-button>
        </div>
      </div>

      <!-- 模式 B：6 位动态口令 (TOTP) 或登录密码回退 -->
      <template v-else>
        <el-alert
          v-if="!statusInfo.totpEnabled && !statusInfo.allowPasswordFallback"
          type="error"
          :closable="false"
          show-icon
          title="当前账号尚未绑定动态口令，且安全策略已关闭密码回退核验，请先在个人安全设置中绑定双因素验证器或安全密钥。"
        />

        <div v-else class="stepup-form-wrap">
          <el-form label-position="top" @submit.prevent="handleVerify">
            <el-form-item
              v-if="verifyMethod === 'TOTP'"
              label="请输入认证器显示的 6 位动态口令（或应急恢复码）"
              required
            >
              <el-input
                v-model="totpCode"
                placeholder="请输入 6 位动态口令"
                maxlength="32"
                autocomplete="one-time-code"
                size="large"
                class="totp-input"
                @keyup.enter="handleVerify"
              />
            </el-form-item>

            <el-form-item
              v-else
              label="当前账号尚未绑定动态口令，请输入登录密码完成二次核验"
              required
            >
              <el-input
                v-model="passwordFallback"
                type="password"
                show-password
                placeholder="请输入当前账号登录密码"
                autocomplete="current-password"
                size="large"
                @keyup.enter="handleVerify"
              />
            </el-form-item>
          </el-form>
        </div>

        <div v-if="webAuthnSupported && passkeyCount === 0 && !loadingStatus" class="passkey-bind-hint">
          提示：您可在「个人中心 / 安全合规中心」绑定指纹或硬件安全密钥 (Passkey)，后续高危核验一键完成。
        </div>
      </template>
    </div>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button
        v-if="activeChannel === 'PASSKEY' && passkeyAvailable"
        type="primary"
        :loading="verifying"
        @click="handlePasskeyVerify"
      >
        唤醒安全密钥核验
      </el-button>
      <el-button
        v-else
        type="primary"
        :loading="verifying"
        :disabled="!canSubmit"
        @click="handleVerify"
      >
        完成核验并继续执行
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Key } from '@element-plus/icons-vue'
import request from '../utils/request'
import {
  isWebAuthnSupported,
  listMyPasskeys,
  verifyPasskeyForStepUp
} from '../utils/webauthnPasskey'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    actionCode: string
    actionLabel: string
    targetRef?: string
  }>(),
  {
    targetRef: ''
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'verified', token: string): void
}>()

const loadingStatus = ref(false)
const verifying = ref(false)
const activeChannel = ref<'PASSKEY' | 'TOTP'>('TOTP')
const verifyMethod = ref<'TOTP' | 'PASSWORD'>('TOTP')
const totpCode = ref('')
const passwordFallback = ref('')

const webAuthnSupported = ref(isWebAuthnSupported())
const passkeyCount = ref(0)
const passkeyError = ref('')

const passkeyAvailable = computed(() => webAuthnSupported.value && passkeyCount.value > 0)

const statusInfo = reactive({
  totpEnabled: true,
  allowPasswordFallback: true,
  ttlSeconds: 300
})

const canSubmit = computed(() => {
  if (!statusInfo.totpEnabled && !statusInfo.allowPasswordFallback) return false
  if (verifyMethod.value === 'TOTP') {
    return totpCode.value.trim().length >= 6
  }
  return passwordFallback.value.trim().length > 0
})

const loadStepUpStatus = async () => {
  loadingStatus.value = true
  passkeyError.value = ''
  webAuthnSupported.value = isWebAuthnSupported()

  const statusTask = request
    .get('/v1/compliance/step-up/status', { silentError: true } as any)
    .then((res: any) => {
      const data = res?.data || {}
      statusInfo.totpEnabled = Boolean(data.totpEnabled ?? data.userTotpEnabled ?? data.has2fa ?? true)
      statusInfo.allowPasswordFallback = Boolean(data.allowPasswordFallback ?? true)
      statusInfo.ttlSeconds = Number(data.ttlSeconds ?? data.stepUpTtlSeconds ?? 300)
      verifyMethod.value = statusInfo.totpEnabled ? 'TOTP' : 'PASSWORD'
    })
    .catch(() => {
      statusInfo.totpEnabled = true
      statusInfo.allowPasswordFallback = true
      statusInfo.ttlSeconds = 300
      verifyMethod.value = 'TOTP'
    })

  const passkeyTask = webAuthnSupported.value
    ? listMyPasskeys({ httpClient: request })
        .then(res => {
          passkeyCount.value = Array.isArray(res.credentials) ? res.credentials.length : 0
        })
        .catch(() => {
          passkeyCount.value = 0
        })
    : Promise.resolve().then(() => {
        passkeyCount.value = 0
      })

  try {
    await Promise.all([statusTask, passkeyTask])
    activeChannel.value = passkeyAvailable.value ? 'PASSKEY' : 'TOTP'
  } finally {
    loadingStatus.value = false
  }
}

const handlePasskeyVerify = async () => {
  if (!passkeyAvailable.value || verifying.value) return
  verifying.value = true
  passkeyError.value = ''
  try {
    const result = await verifyPasskeyForStepUp(props.actionCode, props.targetRef, {
      httpClient: request
    })
    ElMessage.success('安全密钥 / 生物识别二次身份核验通过')
    emit('verified', result.stepUpToken)
    emit('update:modelValue', false)
  } catch (err: any) {
    passkeyError.value = err?.message || '安全密钥验证未完成，请重试或改用动态口令'
  } finally {
    verifying.value = false
  }
}

const handleVerify = async () => {
  if (!canSubmit.value || verifying.value) return
  verifying.value = true
  try {
    const res: any = await request.post('/v1/compliance/step-up/verify', {
      actionCode: props.actionCode,
      targetRef: props.targetRef || undefined,
      totpCode: verifyMethod.value === 'TOTP' ? totpCode.value.trim() : undefined,
      passwordFallback: verifyMethod.value === 'PASSWORD' ? passwordFallback.value : undefined
    })
    const data = res?.data || {}
    const token = String(data.stepUpToken || data.token || '')
    if (!token) {
      throw new Error('二次核验服务未返回有效授权令牌')
    }
    ElMessage.success('高危操作二次身份核验通过')
    totpCode.value = ''
    passwordFallback.value = ''
    emit('verified', token)
    emit('update:modelValue', false)
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '二次身份核验失败，请重试')
    }
  } finally {
    verifying.value = false
  }
}

watch(
  () => props.modelValue,
  visible => {
    if (visible) {
      totpCode.value = ''
      passwordFallback.value = ''
      passkeyError.value = ''
      void loadStepUpStatus()
    }
  }
)
</script>

<style scoped>
.stepup-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.stepup-target-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.stepup-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.stepup-label {
  color: var(--c-text-3);
}

.stepup-action {
  color: var(--c-text);
  font-weight: 650;
}

.stepup-code {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-accent);
}

.stepup-meta {
  font-size: 12.5px;
  color: var(--c-text-2);
}

.method-switch-bar {
  display: flex;
  justify-content: center;
}

.method-radio-group {
  width: 100%;
  display: flex;
}

.method-radio-group :deep(.el-radio-button) {
  flex: 1;
}

.method-radio-group :deep(.el-radio-button__inner) {
  width: 100%;
}

.passkey-verify-panel {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 10px;
  padding: 18px 16px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-surface);
}

.passkey-icon-ring {
  width: 52px;
  height: 52px;
  border-radius: 50%;
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  color: var(--c-accent);
  display: flex;
  align-items: center;
  justify-content: center;
}

.passkey-panel-title {
  font-size: 14.5px;
  font-weight: 700;
  color: var(--c-text);
}

.passkey-panel-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--c-text-2);
}

.passkey-error-box {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  margin-top: 4px;
}

.passkey-bind-hint {
  font-size: 12px;
  color: var(--c-text-3);
  line-height: 1.5;
}

.totp-input :deep(input) {
  font-family: var(--fwpt-font-mono);
  font-size: 20px;
  letter-spacing: 6px;
  text-align: center;
}
</style>
