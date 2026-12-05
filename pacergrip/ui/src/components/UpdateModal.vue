<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { UpdateCheckResultDto } from '../api/ipc';

const DEFAULT_SERVER_URL = 'https://fwpt.cn/pacer/api';

const props = defineProps<{
  visible: boolean;
  checking: boolean;
  currentVersion: string;
  result: UpdateCheckResultDto | null;
  autoCheckEnabled: boolean;
  serverUrl: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'recheck'): void;
  (e: 'open-download', url: string): void;
  (e: 'ignore-version', version: string): void;
  (e: 'update-settings', payload: { autoCheck: boolean; serverUrl: string }): void;
}>();

const draftAutoCheck = ref(props.autoCheckEnabled);
const draftServerUrl = ref(props.serverUrl || DEFAULT_SERVER_URL);

watch(
  () => [props.visible, props.autoCheckEnabled, props.serverUrl] as const,
  ([vis, auto, srv]) => {
    if (vis) {
      draftAutoCheck.value = auto;
      draftServerUrl.value = srv || DEFAULT_SERVER_URL;
    }
  },
  { immediate: true },
);

const statusTone = computed(() => {
  if (props.checking) return 'checking';
  if (!props.result) return 'idle';
  if (props.result.forceUpdate) return 'danger';
  if (props.result.hasUpdate) return 'update';
  if (props.result.source === 'offline') return 'offline';
  return 'latest';
});

const statusLabel = computed(() => {
  if (props.checking) return '正在联网检测最新版本...';
  if (!props.result) return '尚未检测';
  if (props.result.forceUpdate) return '发现重要安全/兼容更新（建议立即升级）';
  if (props.result.hasUpdate) return `发现新版本 v${props.result.latestVersion}`;
  if (props.result.source === 'offline') return '离线或网络受限，未能连接更新服务器';
  return '当前已是最新版本';
});

const sourceLabel = computed(() => {
  const src = props.result?.source;
  if (src === 'server') return 'Pacer 服务器接口';
  if (src === 'github-fallback') return 'GitHub Releases 回退源';
  if (src === 'offline') return '离线 / 连接失败';
  return '-';
});

const formattedCheckedAt = computed(() => {
  const raw = props.result?.checkedAt;
  if (!raw) return '-';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return raw;
  return d.toLocaleString('zh-CN', { hour12: false });
});

function saveSettings(andRecheck = false) {
  emit('update-settings', {
    autoCheck: draftAutoCheck.value,
    serverUrl: draftServerUrl.value.trim() || DEFAULT_SERVER_URL,
  });
  if (andRecheck) {
    emit('recheck');
  }
}

function restoreDefaultServer() {
  draftServerUrl.value = DEFAULT_SERVER_URL;
  saveSettings(false);
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card update-modal" style="width: 580px; max-width: 94vw">
      <div class="modal-header">
        <div style="display: flex; align-items: center; gap: 8px">
          <span style="font-size: 15px">🔄</span>
          <span>检查更新与服务器状态上报</span>
        </div>
        <button class="icon-btn" title="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="modal-body update-modal-body">
        <div class="update-version-row">
          <div class="update-ver-box">
            <div class="update-ver-label">当前桌面端版本</div>
            <div class="update-ver-num">v{{ result?.currentVersion || currentVersion }}</div>
          </div>
          <div class="update-ver-arrow">→</div>
          <div class="update-ver-box" :class="{ highlight: result?.hasUpdate }">
            <div class="update-ver-label">最新可用版本</div>
            <div class="update-ver-num">
              <span v-if="checking">检测中...</span>
              <span v-else>v{{ result?.latestVersion || result?.currentVersion || currentVersion }}</span>
            </div>
          </div>
        </div>

        <div class="update-banner" :class="`tone-${statusTone}`">
          <span class="update-banner-dot" />
          <span style="font-weight: 600">{{ statusLabel }}</span>
        </div>

        <div v-if="result?.releaseNotes" class="update-notes-panel">
          <div class="update-section-title">版本更新说明</div>
          <pre class="update-notes-pre">{{ result.releaseNotes }}</pre>
        </div>

        <div class="update-telemetry-card">
          <div class="update-section-title">启动检测与服务器 IP 上报</div>

          <label class="update-checkbox-row">
            <input
              v-model="draftAutoCheck"
              type="checkbox"
              @change="saveSettings(false)"
            />
            <span>应用启动时自动检查最新版本，并将客户端版本与出口 IP 上报至服务器</span>
          </label>

          <div class="update-server-row">
            <label class="update-field-label" for="pacer-update-server-input">版本检测服务器地址</label>
            <div style="display: flex; gap: 6px; width: 100%">
              <input
                id="pacer-update-server-input"
                v-model="draftServerUrl"
                type="text"
                class="field-input"
                style="flex: 1"
                placeholder="https://fwpt.cn/pacer/api"
                @keyup.enter="saveSettings(true)"
              />
              <button class="btn" type="button" @click="saveSettings(false)">保存</button>
              <button class="btn" type="button" @click="restoreDefaultServer">默认</button>
            </div>
          </div>

          <div class="update-info-grid">
            <div class="update-info-item">
              <span class="info-k">检测来源</span>
              <span class="info-v">{{ sourceLabel }}</span>
            </div>
            <div class="update-info-item">
              <span class="info-k">服务器上报</span>
              <span class="info-v" :class="result?.serverReported ? 'ok-text' : 'muted-text'">
                {{ result?.serverReported ? '已记录启动与 IP' : '未上报（仅本地/回退）' }}
              </span>
            </div>
            <div class="update-info-item">
              <span class="info-k">服务端识别公网/出口 IP</span>
              <span class="info-v mono">{{ result?.reportedIp || '-' }}</span>
            </div>
            <div class="update-info-item">
              <span class="info-k">本机内网 IP</span>
              <span class="info-v mono">{{ result?.localIp || '-' }}</span>
            </div>
            <div class="update-info-item">
              <span class="info-k">客户端设备标识</span>
              <span class="info-v mono">{{ result?.installId ? `${result.installId.slice(0, 18)}...` : '-' }}</span>
            </div>
            <div class="update-info-item">
              <span class="info-k">最近检测时间</span>
              <span class="info-v">{{ formattedCheckedAt }}</span>
            </div>
          </div>

          <div v-if="result?.error" class="update-error-hint">
            {{ result.error }}
          </div>
        </div>
      </div>

      <div class="modal-footer">
        <button class="btn" type="button" :disabled="checking" @click="emit('recheck')">
          {{ checking ? '正在检测...' : '立即重新检测' }}
        </button>
        <button
          v-if="result?.hasUpdate && !result?.forceUpdate"
          class="btn"
          type="button"
          @click="emit('ignore-version', result.latestVersion)"
        >
          忽略此版本
        </button>
        <button
          v-if="result?.downloadUrl"
          class="btn btn-primary"
          type="button"
          @click="emit('open-download', result.downloadUrl)"
        >
          {{ result?.hasUpdate ? `前往下载 v${result.latestVersion}` : '查看发布页面' }}
        </button>
        <button class="btn" type="button" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.update-modal-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px 16px;
}

.update-version-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.update-ver-box {
  flex: 1;
  background: var(--bg-panel-alt, rgba(255, 255, 255, 0.03));
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 10px 12px;
}

.update-ver-box.highlight {
  border-color: var(--accent);
  background: rgba(53, 116, 240, 0.08);
}

.update-ver-label {
  font-size: 11px;
  color: var(--text-secondary);
  margin-bottom: 4px;
}

.update-ver-num {
  font-size: 16px;
  font-weight: 700;
  color: var(--text-primary);
  font-family: var(--font-mono, monospace);
}

.update-ver-arrow {
  color: var(--text-secondary);
  font-size: 16px;
  font-weight: 600;
}

.update-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 12.5px;
  border: 1px solid var(--border);
}

.update-banner-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--text-secondary);
  flex-shrink: 0;
}

.update-banner.tone-latest {
  border-color: rgba(66, 184, 131, 0.45);
  background: rgba(66, 184, 131, 0.1);
}
.update-banner.tone-latest .update-banner-dot {
  background: #42b883;
}

.update-banner.tone-update {
  border-color: rgba(53, 116, 240, 0.55);
  background: rgba(53, 116, 240, 0.12);
}
.update-banner.tone-update .update-banner-dot {
  background: #3574f0;
}

.update-banner.tone-danger {
  border-color: rgba(229, 72, 77, 0.6);
  background: rgba(229, 72, 77, 0.12);
}
.update-banner.tone-danger .update-banner-dot {
  background: #e5484d;
}

.update-banner.tone-offline {
  border-color: rgba(245, 166, 35, 0.45);
  background: rgba(245, 166, 35, 0.1);
}
.update-banner.tone-offline .update-banner-dot {
  background: #f5a623;
}

.update-notes-panel {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--bg-panel-alt, rgba(0, 0, 0, 0.15));
}

.update-section-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 6px;
}

.update-notes-pre {
  margin: 0;
  max-height: 120px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-primary);
  font-family: inherit;
}

.update-telemetry-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 10px 12px;
}

.update-checkbox-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
  color: var(--text-primary);
  cursor: pointer;
}

.update-server-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.update-field-label {
  font-size: 11px;
  color: var(--text-secondary);
}

.update-info-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px 12px;
  padding-top: 4px;
  border-top: 1px dashed var(--border);
}

.update-info-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.info-k {
  font-size: 10.5px;
  color: var(--text-secondary);
}

.info-v {
  font-size: 11.5px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.info-v.mono {
  font-family: var(--font-mono, monospace);
}

.ok-text {
  color: #42b883;
}

.muted-text {
  color: var(--text-secondary);
}

.update-error-hint {
  font-size: 11px;
  color: var(--text-secondary);
  background: rgba(245, 166, 35, 0.08);
  border: 1px solid rgba(245, 166, 35, 0.3);
  border-radius: 4px;
  padding: 5px 8px;
  word-break: break-word;
}
</style>
