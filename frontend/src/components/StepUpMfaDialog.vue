<template>
  <el-dialog
    :model-value="modelValue"
    title="高危操作二次身份核验 (Step-Up MFA)"
    width="460px"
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

      <el-alert
        v-if="!statusInfo.totpEnabled && !statusInfo.allowPasswordFallback"
        type="error"
        :closable="false"
        show-icon
        title="当前账号尚未绑定动态口令，且安全策略已关闭密码回退核验，请先在个人安全设置中绑定双因素验证器。"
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
    </div>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button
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
import request from '../utils/request'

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
const verifyMethod = ref<'TOTP' | 'PASSWORD'>('TOTP')
const totpCode = ref('')
const passwordFallback = ref('')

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
  try {
    const res: any = await request.get('/v1/compliance/step-up/status', {
      silentError: true
    } as any)
    const data = res?.data || {}
    statusInfo.totpEnabled = Boolean(data.totpEnabled ?? data.userTotpEnabled ?? data.has2fa ?? true)
    statusInfo.allowPasswordFallback = Boolean(data.allowPasswordFallback ?? true)
    statusInfo.ttlSeconds = Number(data.ttlSeconds ?? data.stepUpTtlSeconds ?? 300)
    verifyMethod.value = statusInfo.totpEnabled ? 'TOTP' : 'PASSWORD'
  } catch {
    statusInfo.totpEnabled = true
    statusInfo.allowPasswordFallback = true
    statusInfo.ttlSeconds = 300
    verifyMethod.value = 'TOTP'
  } finally {
    loadingStatus.value = false
  }
}

const handleVerify = async () => {
  if (!canSubmit.value) return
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

.method-switch {
  margin-bottom: 12px;
}

.totp-input :deep(input) {
  font-family: var(--fwpt-font-mono);
  font-size: 20px;
  letter-spacing: 6px;
  text-align: center;
}
</style>
