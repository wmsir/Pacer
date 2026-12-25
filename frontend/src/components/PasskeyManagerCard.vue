<template>
  <el-card shadow="never" class="passkey-manager-card" v-loading="loading">
    <template #header>
      <div class="pk-card-header">
        <div class="pk-header-left">
          <el-icon class="pk-header-icon"><Key /></el-icon>
          <span class="pk-header-title">硬件安全密钥与生物识别 (Passkey)</span>
          <el-tag size="small" :type="credentials.length > 0 ? 'success' : 'info'" effect="plain">
            已绑定 {{ credentials.length }} 枚
          </el-tag>
        </div>
        <div class="pk-header-actions">
          <el-button size="small" :icon="Refresh" @click="loadCredentials">刷新</el-button>
          <el-button
            v-if="webAuthnSupported"
            type="primary"
            size="small"
            :icon="Plus"
            @click="openBindDialog"
          >
            绑定新安全密钥 / 指纹
          </el-button>
        </div>
      </div>
    </template>

    <el-alert
      v-if="!webAuthnSupported"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 12px;"
      title="当前浏览器环境暂不支持安全密钥 / 生物识别，请使用支持无密码凭据的现代浏览器并通过 HTTPS 访问；您仍可使用 6 位动态口令完成高危二次核验。"
    />
    <p v-else class="pk-intro">
      绑定本机指纹 / 面容（如触控 ID、Windows Hello）或 FIDO2 硬件安全密钥后，在执行生产实例变更、密钥轮换、高危结构变更等操作时可直接免输入动态口令一键完成二次核验。
      <span v-if="!platformSupported" class="pk-platform-note">
        （当前设备未检测到本机生物识别模块，仍可插入 USB / NFC 硬件安全密钥绑定）
      </span>
    </p>

    <el-table
      :data="credentials"
      size="small"
      border
      stripe
      empty-text="尚未绑定安全密钥 / 生物识别设备"
    >
      <el-table-column label="设备名称" min-width="170" show-overflow-tooltip>
        <template #default="{ row }">
          <div class="pk-device-cell">
            <el-icon class="pk-device-icon"><Key /></el-icon>
            <span class="pk-device-name">{{ row.deviceName || row.name || '安全密钥 / 生物识别' }}</span>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="认证方式" min-width="140">
        <template #default="{ row }">
          <div class="pk-tags-wrap">
            <el-tag
              v-for="t in parseTransports(row.transports)"
              :key="t"
              size="small"
              type="info"
              effect="plain"
            >
              {{ formatTransportLabel(t) }}
            </el-tag>
            <el-tag v-if="row.algorithm" size="small" type="primary" effect="plain">
              {{ row.algorithm }}
            </el-tag>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="签名计数" width="90" align="center">
        <template #default="{ row }">
          <span class="mono-text">{{ row.signCount ?? 0 }}</span>
        </template>
      </el-table-column>

      <el-table-column label="绑定时间" width="155">
        <template #default="{ row }">
          <span class="mono-text">{{ formatDateTime(row.createdAt) }}</span>
        </template>
      </el-table-column>

      <el-table-column label="最近使用" width="155">
        <template #default="{ row }">
          <span class="mono-text">{{ row.lastUsedAt ? formatDateTime(row.lastUsedAt) : '尚未使用' }}</span>
        </template>
      </el-table-column>

      <el-table-column label="操作" width="92" align="center" fixed="right">
        <template #default="{ row }">
          <el-button
            size="small"
            link
            type="danger"
            :icon="Delete"
            :loading="deletingId === String(row.id)"
            @click="handleDelete(row)"
          >
            解绑
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog
      v-model="bindDialogVisible"
      title="绑定新安全密钥 / 生物识别 (Passkey)"
      width="440px"
      append-to-body
      destroy-on-close
    >
      <el-form label-position="top" @submit.prevent="handleRegister">
        <el-form-item label="设备备注名称（便于后续识别与管理）" required>
          <el-input
            v-model="deviceNameInput"
            maxlength="64"
            show-word-limit
            placeholder="例如：办公笔记本指纹 / 备用 USB 安全密钥"
            @keyup.enter="handleRegister"
          />
        </el-form-item>
      </el-form>
      <div class="pk-bind-tip">
        点击下方按钮后，浏览器将弹出系统指纹、面容或安全密钥触摸确认框，按系统提示完成验证即可绑定。
      </div>
      <template #footer>
        <el-button @click="bindDialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="registering"
          :disabled="!deviceNameInput.trim()"
          @click="handleRegister"
        >
          立即唤醒设备绑定
        </el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Key, Plus, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import {
  checkPasskeyPlatformCapability,
  deleteMyPasskey,
  isWebAuthnSupported,
  listMyPasskeys,
  registerBrowserPasskey,
  syncAcceptedPasskeyCredentials,
  type PasskeyCredentialSummary
} from '../utils/webauthnPasskey'

const emit = defineEmits<{
  (e: 'changed', count: number): void
}>()

const loading = ref(false)
const registering = ref(false)
const deletingId = ref('')
const bindDialogVisible = ref(false)
const deviceNameInput = ref('')

const webAuthnSupported = ref(isWebAuthnSupported())
const platformSupported = ref(true)
const credentials = ref<PasskeyCredentialSummary[]>([])

const formatDateTime = (val?: string | number | null): string => {
  if (!val) return '-'
  const d = new Date(val)
  if (Number.isNaN(d.getTime())) return String(val)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

const parseTransports = (raw?: string | string[]): string[] => {
  if (!raw) return ['internal']
  if (Array.isArray(raw)) return raw.filter(Boolean)
  const parts = String(raw)
    .split(/[,，\s]+/)
    .map(s => s.trim())
    .filter(Boolean)
  return parts.length > 0 ? parts : ['internal']
}

const formatTransportLabel = (transport: string): string => {
  const map: Record<string, string> = {
    internal: '本机生物识别',
    usb: 'USB 密钥',
    nfc: 'NFC',
    ble: '蓝牙',
    hybrid: '跨设备扫码'
  }
  return map[transport.toLowerCase()] || transport
}

const loadCredentials = async () => {
  loading.value = true
  try {
    const res = await listMyPasskeys({ httpClient: request })
    credentials.value = res.credentials
    emit('changed', credentials.value.length)
    await syncAcceptedPasskeyCredentials(
      res.rpId,
      res.userId,
      credentials.value.map(c => c.credentialId).filter(Boolean)
    )
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载已绑定安全密钥失败')
    }
  } finally {
    loading.value = false
  }
}

const openBindDialog = () => {
  deviceNameInput.value = '当前设备安全密钥 / 生物识别'
  bindDialogVisible.value = true
}

const handleRegister = async () => {
  const name = deviceNameInput.value.trim()
  if (!name || registering.value) return
  registering.value = true
  try {
    await registerBrowserPasskey(name, { httpClient: request })
    ElMessage.success('安全密钥 / 生物识别绑定成功')
    bindDialogVisible.value = false
    await loadCredentials()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '绑定安全密钥失败，请重试')
    }
  } finally {
    registering.value = false
  }
}

const handleDelete = async (row: PasskeyCredentialSummary) => {
  const label = row.deviceName || row.name || row.credentialId
  try {
    await ElMessageBox.confirm(
      `确定解绑安全密钥「${label}」吗？解绑后该设备将无法继续用于高危操作二次核验。`,
      '解绑安全密钥确认',
      {
        confirmButtonText: '确认解绑',
        cancelButtonText: '取消',
        type: 'warning'
      }
    )
  } catch {
    return
  }

  deletingId.value = String(row.id)
  try {
    await deleteMyPasskey(row.id, { httpClient: request })
    ElMessage.success('已成功解绑该安全密钥')
    await loadCredentials()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '解绑安全密钥失败')
    }
  } finally {
    deletingId.value = ''
  }
}

onMounted(async () => {
  webAuthnSupported.value = isWebAuthnSupported()
  if (webAuthnSupported.value) {
    platformSupported.value = await checkPasskeyPlatformCapability()
  }
  await loadCredentials()
})
</script>

<style scoped>
.passkey-manager-card {
  border-radius: 8px;
}

.pk-card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.pk-header-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pk-header-icon {
  color: var(--c-accent);
  font-size: 16px;
}

.pk-header-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
}

.pk-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pk-intro {
  margin: 0 0 12px 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--c-text-2);
}

.pk-platform-note {
  color: var(--c-text-3);
}

.pk-device-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pk-device-icon {
  color: var(--c-accent);
  flex-shrink: 0;
}

.pk-device-name {
  font-weight: 600;
  color: var(--c-text);
}

.pk-tags-wrap {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.pk-bind-tip {
  font-size: 12px;
  line-height: 1.6;
  color: var(--c-text-3);
  background: var(--c-muted-bg);
  padding: 10px 12px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
}

.mono-text {
  font-family: var(--fwpt-font-mono, ui-monospace, SFMono-Regular, Consolas, monospace);
  font-size: 12px;
}
</style>
