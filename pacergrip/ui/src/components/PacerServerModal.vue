<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import {
  openExternalUrl,
  pacerLogin,
  pacerLogout,
  pacerProbeServer,
  pacerQrGenerate,
  pacerQrPoll,
  pacerSendSmsCode,
  pacerSyncInstances,
  parsePacerError,
  type PacerLoginOutput,
  type PacerQrLoginDto,
  type PacerServerProbeDto,
  type PacerSessionDto,
  type PacerSyncResultDto,
  type SavedGovernanceServer,
} from '../api/ipc';

const DEFAULT_PACER_URL = 'https://fwpt.cn/pacer';

const props = defineProps<{
  visible: boolean;
  session: PacerSessionDto | null;
  pendingCount: number;
  initialNotice?: string | null;
  presetServer?: { serverUrl?: string; tenantId?: string; allowInsecureLanHttp?: boolean } | null;
  savedServers?: SavedGovernanceServer[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'authenticated', payload: { session: PacerSessionDto; syncedCount: number; localMatchCount: number }): void;
  (e: 'synced', payload: PacerSyncResultDto): void;
  (e: 'logged-out', session: PacerSessionDto): void;
  (e: 'open-workflow'): void;
  (e: 'open-plugin-hub'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const serverUrl = ref(DEFAULT_PACER_URL);
const tenantId = ref('1');
const allowInsecureLanHttp = ref(false);
const showAdvanced = ref(false);

const probeInfo = ref<PacerServerProbeDto | null>(null);
const probing = ref(false);

type LoginTab = 'password' | 'phone' | 'ldap' | 'qr';
const loginTab = ref<LoginTab>('password');

const account = ref('');
const password = ref('');
const phone = ref('');
const smsCode = ref('');
const smsCooldown = ref(0);
const sendingSms = ref(false);
let smsTimer: number | null = null;

const requires2fa = ref(false);
const totpCode = ref('');
const twoFaHint = ref('');

const qrChannel = ref<'wechat' | 'dingtalk' | 'feishu'>('wechat');
const qrData = ref<PacerQrLoginDto | null>(null);
const qrStatusText = ref('');
const qrLoading = ref(false);
let qrPollTimer: number | null = null;

const submitting = ref(false);
const syncing = ref(false);
const loggingOut = ref(false);
const errorMsg = ref('');
const lastSyncResult = ref<PacerSyncResultDto | null>(null);

const isHttpUrl = computed(() => serverUrl.value.trim().toLowerCase().startsWith('http://'));
const isLocalhostUrl = computed(() => {
  const u = serverUrl.value.trim().toLowerCase();
  return (
    u.startsWith('http://localhost') ||
    u.startsWith('http://127.0.0.1') ||
    u.startsWith('http://[::1]')
  );
});
const needsLanHttpOptIn = computed(() => isHttpUrl.value && !isLocalhostUrl.value);

const isConnected = computed(() => Boolean(props.session?.connected && props.session?.user));

const userRoleLabels = computed(() => {
  const u = props.session?.user;
  if (!u) return [];
  const tags: Array<{ text: string; tone: string }> = [];
  if (u.isAdmin) tags.push({ text: '系统管理员', tone: 'prod' });
  if (u.isDba) tags.push({ text: 'DBA', tone: 'test' });
  if (u.isDevLead) tags.push({ text: '开发组长', tone: 'accent' });
  if (u.isAuditor) tags.push({ text: '安全审计', tone: 'dev' });
  if (tags.length === 0 && u.role) tags.push({ text: u.role, tone: 'neutral' });
  return tags;
});

function stopQrPoll() {
  if (qrPollTimer !== null) {
    window.clearInterval(qrPollTimer);
    qrPollTimer = null;
  }
}

function stopSmsTimer() {
  if (smsTimer !== null) {
    window.clearInterval(smsTimer);
    smsTimer = null;
  }
}

onBeforeUnmount(() => {
  stopQrPoll();
  stopSmsTimer();
});

watch(
  () => props.visible,
  (vis) => {
    if (vis) {
      errorMsg.value = '';
      requires2fa.value = false;
      totpCode.value = '';
      twoFaHint.value = '';
      if (props.presetServer?.serverUrl) {
        serverUrl.value = props.presetServer.serverUrl;
        tenantId.value = props.presetServer.tenantId || '1';
        allowInsecureLanHttp.value = Boolean(props.presetServer.allowInsecureLanHttp);
      } else if (props.session?.serverUrl) {
        serverUrl.value = props.session.serverUrl;
        if (props.session.tenantId) tenantId.value = props.session.tenantId;
        allowInsecureLanHttp.value = Boolean(props.session.allowInsecureLanHttp);
      } else {
        const saved = localStorage.getItem('pacer.serverUrl');
        if (saved) serverUrl.value = saved;
        allowInsecureLanHttp.value = false;
      }
      if (!isConnected.value && serverUrl.value.trim()) {
        void handleProbeServer(true);
      }
    } else {
      stopQrPoll();
    }
  },
  { immediate: true },
);

watch(loginTab, (tab) => {
  errorMsg.value = '';
  requires2fa.value = false;
  totpCode.value = '';
  if (tab === 'qr' && props.visible && !isConnected.value) {
    void generateQrCode();
  } else {
    stopQrPoll();
  }
});

async function handleProbeServer(silent = false) {
  const url = serverUrl.value.trim();
  if (!url) {
    if (!silent) errorMsg.value = '请输入 Pacer 服务端地址，例如 https://pacer.company.com';
    return;
  }
  probing.value = true;
  if (!silent) errorMsg.value = '';
  try {
    const info = await pacerProbeServer(url, allowInsecureLanHttp.value);
    probeInfo.value = info;
    serverUrl.value = info.normalizedUrl;
    localStorage.setItem('pacer.serverUrl', info.normalizedUrl);
    if (!silent) {
      emit('notify', info.message, 'info');
    }
  } catch (err) {
    probeInfo.value = null;
    if (!silent) {
      errorMsg.value = parsePacerError(err).message;
    }
  } finally {
    probing.value = false;
  }
}

async function handleSendSms() {
  const ph = phone.value.trim();
  if (!ph) {
    errorMsg.value = '请先输入手机号码';
    return;
  }
  sendingSms.value = true;
  errorMsg.value = '';
  try {
    await pacerSendSmsCode(serverUrl.value.trim(), ph, {
      allowInsecureLanHttp: allowInsecureLanHttp.value,
      tenantId: tenantId.value.trim() || '1',
    });
    smsCooldown.value = 60;
    stopSmsTimer();
    smsTimer = window.setInterval(() => {
      smsCooldown.value = Math.max(0, smsCooldown.value - 1);
      if (smsCooldown.value === 0) stopSmsTimer();
    }, 1000);
    emit('notify', '短信验证码已发送，请注意查收', 'info');
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    sendingSms.value = false;
  }
}

function applyLoginSuccess(out: PacerLoginOutput) {
  if (!out.session) return;
  localStorage.setItem('pacer.serverUrl', out.session.serverUrl || serverUrl.value.trim());
  password.value = '';
  totpCode.value = '';
  smsCode.value = '';
  requires2fa.value = false;
  stopQrPoll();
  emit('authenticated', {
    session: out.session,
    syncedCount: out.syncedCount,
    localMatchCount: out.localMatchCount,
  });
}

async function handleSubmitLogin() {
  errorMsg.value = '';
  const url = serverUrl.value.trim();
  if (!url) {
    errorMsg.value = '请先填写 Pacer 服务端地址';
    return;
  }
  if (needsLanHttpOptIn.value && !allowInsecureLanHttp.value) {
    errorMsg.value = '检测到非本机 HTTP 地址，请改用 HTTPS 或勾选下方「允许私有内网 HTTP」选项。';
    return;
  }
  if (requires2fa.value && !totpCode.value.trim()) {
    errorMsg.value = '请输入 6 位双因素认证 (2FA) 动态验证码';
    return;
  }

  submitting.value = true;
  try {
    const out = await pacerLogin({
      serverUrl: url,
      tenantId: tenantId.value.trim() || '1',
      allowInsecureLanHttp: allowInsecureLanHttp.value,
      loginMode: loginTab.value === 'ldap' ? 'ldap' : loginTab.value === 'phone' ? 'phone' : 'password',
      account: loginTab.value === 'phone' ? undefined : account.value.trim(),
      password: loginTab.value === 'phone' ? undefined : password.value,
      phone: loginTab.value === 'phone' ? phone.value.trim() : undefined,
      code: loginTab.value === 'phone' ? smsCode.value.trim() : undefined,
      totpCode: totpCode.value.trim() || undefined,
    });
    if (out.requires2fa) {
      requires2fa.value = true;
      twoFaHint.value = out.message || '该账号已开启双因素认证 (2FA)，请输入验证器中的 6 位动态码';
      return;
    }
    applyLoginSuccess(out);
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    submitting.value = false;
  }
}

async function generateQrCode() {
  stopQrPoll();
  qrData.value = null;
  qrStatusText.value = '正在获取二维码...';
  qrLoading.value = true;
  errorMsg.value = '';
  try {
    const dto = await pacerQrGenerate(serverUrl.value.trim(), qrChannel.value, {
      allowInsecureLanHttp: allowInsecureLanHttp.value,
      tenantId: tenantId.value.trim() || '1',
    });
    qrData.value = dto;
    qrStatusText.value = dto.statusMsg || '请使用移动端扫码并确认登录';
    startQrPolling(dto.qrKey);
  } catch (err) {
    qrStatusText.value = '';
    errorMsg.value = parsePacerError(err).message;
  } finally {
    qrLoading.value = false;
  }
}

function startQrPolling(qrKey: string) {
  stopQrPoll();
  qrPollTimer = window.setInterval(async () => {
    if (!props.visible || loginTab.value !== 'qr') {
      stopQrPoll();
      return;
    }
    try {
      const res = await pacerQrPoll(serverUrl.value.trim(), qrKey, {
        allowInsecureLanHttp: allowInsecureLanHttp.value,
        tenantId: tenantId.value.trim() || '1',
      });
      const st = (res.status || '').toUpperCase();
      if (st === 'CONFIRMED' && res.login) {
        stopQrPoll();
        qrStatusText.value = '扫码认证成功，正在同步托管数据源...';
        applyLoginSuccess(res.login);
      } else if (st === 'SCANNED') {
        qrStatusText.value = res.statusMsg || '已扫描，请在手机端点击确认登录';
      } else if (st === 'EXPIRED' || st === 'CANCELLED') {
        stopQrPoll();
        qrStatusText.value = st === 'EXPIRED' ? '二维码已过期，请点击刷新' : '已取消扫码登录';
      }
    } catch {
      // Keep polling briefly across transient network jitter
    }
  }, 2000);
}

async function handleSyncNow() {
  syncing.value = true;
  errorMsg.value = '';
  try {
    const res = await pacerSyncInstances();
    lastSyncResult.value = res;
    emit('synced', res);
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    syncing.value = false;
  }
}

async function handleLogout() {
  loggingOut.value = true;
  errorMsg.value = '';
  try {
    const nextSession = await pacerLogout();
    lastSyncResult.value = null;
    emit('logged-out', nextSession);
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    loggingOut.value = false;
  }
}

function handleOpenWebConsole() {
  const base = (props.session?.serverUrl || serverUrl.value || DEFAULT_PACER_URL).trim();
  if (base) {
    void openExternalUrl(base);
  }
}

const isQrImageData = computed(() => {
  const u = qrData.value?.qrUrl || '';
  return u.startsWith('data:image/') || /\.(png|jpg|jpeg|svg|webp)(\?|$)/i.test(u);
});
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card pacer-srv-modal">
      <div class="modal-header">
        <div class="pacer-srv-title">
          <span class="pacer-srv-dot" :class="isConnected ? 'online' : 'offline'" />
          <span>{{ isConnected ? 'Pacer 企业治理平台 · 已连接' : '登录 Pacer 企业治理平台' }}</span>
          <span v-if="probeInfo?.productName || session?.productName" class="pill pill-neutral">
            {{ session?.productName || probeInfo?.productName }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <div class="modal-body pacer-srv-body">
        <div v-if="initialNotice && !isConnected" class="pacer-notice-banner tone-warn">
          {{ initialNotice }}
        </div>
        <div v-if="session?.expired && !isConnected" class="pacer-notice-banner tone-warn">
          当前登录会话已过期，请重新验证身份以恢复托管数据源与流程进度同步。
        </div>
        <div v-if="errorMsg" class="pacer-notice-banner tone-error">
          {{ errorMsg }}
        </div>

        <!-- ==================== Connected Account Dashboard ==================== -->
        <template v-if="isConnected && session?.user">
          <div class="pacer-account-hero">
            <div class="pacer-avatar">
              {{ (session.user.realName || session.user.username || 'U').slice(0, 1).toUpperCase() }}
            </div>
            <div class="pacer-account-meta">
              <div class="pacer-account-name-row">
                <strong>{{ session.user.realName || session.user.username }}</strong>
                <span class="pacer-account-handle">@{{ session.user.username }}</span>
                <span
                  v-for="tag in userRoleLabels"
                  :key="tag.text"
                  class="pill"
                  :class="`pill-${tag.tone === 'accent' ? 'dev' : tag.tone}`"
                >
                  {{ tag.text }}
                </span>
              </div>
              <div class="pacer-account-sub">
                <span class="pill" :class="session.isHttps ? 'pill-dev' : 'pill-test'">
                  {{ session.isHttps ? 'HTTPS 加密链路' : '内网 HTTP 链路' }}
                </span>
                <span class="pacer-mono-url">{{ session.serverUrl }}</span>
                <span v-if="session.tenantId && session.tenantId !== '1'" class="pill pill-neutral">
                  租户 {{ session.tenantId }}
                </span>
              </div>
            </div>
          </div>

          <div class="pacer-kpi-strip">
            <div class="pacer-kpi-box">
              <div class="pacer-kpi-label">托管数据源</div>
              <div class="pacer-kpi-val">{{ session.managedCount }}</div>
              <div class="pacer-kpi-sub">零密码代理直连</div>
            </div>
            <div
              class="pacer-kpi-box clickable"
              :class="{ highlight: pendingCount > 0 }"
              @click="emit('close'); emit('open-workflow')"
            >
              <div class="pacer-kpi-label">待我审批</div>
              <div class="pacer-kpi-val">{{ pendingCount }}</div>
              <div class="pacer-kpi-sub">点击打开流程中心 →</div>
            </div>
            <div class="pacer-kpi-box">
              <div class="pacer-kpi-label">资源组权限</div>
              <div class="pacer-kpi-val">{{ session.user.resourceGroups.length || '全量' }}</div>
              <div class="pacer-kpi-sub" :title="session.user.resourceGroups.join('、')">
                {{ session.user.resourceGroups.slice(0, 2).join('、') || '默认授权范围' }}
              </div>
            </div>
          </div>

          <div v-if="session.lastSyncAt" class="pacer-sync-meta">
            最近同步时间：{{ session.lastSyncAt }}
          </div>

          <div
            v-if="lastSyncResult && lastSyncResult.localMatches.length > 0"
            class="pacer-notice-banner tone-info"
          >
            发现 {{ lastSyncResult.localMatches.length }} 个本地直连配置与 Pacer 托管实例指向同一数据库，建议优先使用「Pacer 托管数据源」分组以享受免密查询、字段脱敏和工单审批。
          </div>

          <div class="pacer-connected-actions">
            <button
              class="btn btn-primary"
              @click="emit('close'); emit('open-workflow')"
            >
              打开流程进度与审批中心
              <span v-if="pendingCount > 0" class="pacer-badge-inline">{{ pendingCount }}</span>
            </button>
            <button class="btn" :disabled="syncing" @click="handleSyncNow">
              {{ syncing ? '正在同步...' : '立即同步托管数据源' }}
            </button>
            <button class="btn" @click="emit('close'); emit('open-plugin-hub')">
              插件与免审策略
            </button>
            <button class="btn" @click="handleOpenWebConsole">
              打开 Web 控制台
            </button>
          </div>

          <div class="pacer-security-footnote">
            <span>安全说明：访问令牌仅加密存于系统钥匙串 / DPAPI 保险库，生产数据库账号密码永不下发客户端，所有写操作自动转交审批工单。</span>
            <button class="btn btn-sm pacer-logout-btn" :disabled="loggingOut" @click="handleLogout">
              {{ loggingOut ? '退出中...' : '安全退出登录' }}
            </button>
          </div>
        </template>

        <!-- ==================== Guided Login Form ==================== -->
        <template v-else>
          <!-- Step 1: Server Endpoint -->
          <div class="pacer-form-section">
            <div class="pacer-section-head">
              <label class="form-label" style="margin: 0">Pacer 服务器地址</label>
              <button class="cell-inline-btn" @click="showAdvanced = !showAdvanced">
                {{ showAdvanced ? '收起高级选项' : '多租户 / 高级' }}
              </button>
            </div>
            <div class="pacer-url-row">
              <input
                v-model="serverUrl"
                class="field"
                style="flex: 1; font-family: var(--font-mono)"
                placeholder="https://pacer.your-company.com"
                @keyup.enter="handleProbeServer(false)"
              />
              <button class="btn" :disabled="probing" @click="handleProbeServer(false)">
                {{ probing ? '探测中...' : '检测连通性' }}
              </button>
            </div>

            <div v-if="savedServers && savedServers.length > 0" style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <span style="font-size: 11px; color: var(--text-muted)">历史服务器：</span>
              <button
                v-for="srv in savedServers"
                :key="srv.id"
                type="button"
                class="cell-inline-btn"
                @click="
                  serverUrl = srv.serverUrl;
                  tenantId = srv.tenantId || '1';
                  allowInsecureLanHttp = Boolean(srv.allowInsecureLanHttp);
                  handleProbeServer(false);
                "
              >
                {{ srv.name }}
              </button>
            </div>

            <div v-if="probeInfo" class="pacer-probe-pill-row">
              <span class="pill" :class="probeInfo.isHttps ? 'pill-dev' : 'pill-test'">
                {{ probeInfo.isHttps ? 'HTTPS 已验证' : 'HTTP 内网' }}
              </span>
              <span style="font-size: 11.5px; color: var(--text-secondary)">
                {{ probeInfo.productName }}{{ probeInfo.companyName ? ` · ${probeInfo.companyName}` : '' }}
              </span>
            </div>

            <label v-if="needsLanHttpOptIn" class="pacer-lan-check">
              <input v-model="allowInsecureLanHttp" type="checkbox" />
              <span>允许通过私有内网 HTTP 连接（仅限 10.x / 172.16-31.x / 192.168.x 局域网，公网仍强制 HTTPS）</span>
            </label>

            <div v-if="showAdvanced" class="pacer-adv-row">
              <label class="form-label" style="margin: 0; white-space: nowrap">租户 ID (X-Tenant-Id)</label>
              <input v-model="tenantId" class="field" style="width: 140px" placeholder="1" />
              <span style="font-size: 11px; color: var(--text-muted)">默认 1，多租户部署时由管理员提供</span>
            </div>
          </div>

          <!-- Step 2: Login Mode Selector -->
          <div class="apple-segmented pacer-login-tabs">
            <button
              class="apple-seg-btn"
              :class="{ active: loginTab === 'password' }"
              @click="loginTab = 'password'"
            >
              账号密码
            </button>
            <button
              class="apple-seg-btn"
              :class="{ active: loginTab === 'phone' }"
              @click="loginTab = 'phone'"
            >
              手机验证码
            </button>
            <button
              v-if="probeInfo?.ldapEnabled || loginTab === 'ldap'"
              class="apple-seg-btn"
              :class="{ active: loginTab === 'ldap' }"
              @click="loginTab = 'ldap'"
            >
              企业域 LDAP
            </button>
            <button
              class="apple-seg-btn"
              :class="{ active: loginTab === 'qr' }"
              @click="loginTab = 'qr'"
            >
              扫码登录
            </button>
          </div>

          <!-- Password / LDAP Form -->
          <form
            v-if="loginTab === 'password' || loginTab === 'ldap'"
            class="pacer-form-grid"
            @submit.prevent="handleSubmitLogin"
          >
            <div>
              <label class="form-label">
                {{ loginTab === 'ldap' ? '企业域账号 (AD / LDAP)' : '账号（用户名 / 手机号 / 邮箱）' }}
              </label>
              <input
                v-model="account"
                class="field"
                autocomplete="username"
                :placeholder="loginTab === 'ldap' ? '输入域用户名' : '例如 zhangsan 或 138xxxx8888'"
              />
            </div>
            <div>
              <label class="form-label">{{ loginTab === 'ldap' ? '域密码' : '密码' }}</label>
              <input
                v-model="password"
                type="password"
                class="field"
                autocomplete="current-password"
                placeholder="输入登录密码"
              />
            </div>
            <div v-if="requires2fa" class="pacer-2fa-box">
              <div class="pacer-2fa-title">双因素身份验证 (2FA)</div>
              <div class="pacer-2fa-desc">{{ twoFaHint }}</div>
              <input
                v-model="totpCode"
                class="field"
                maxlength="6"
                inputmode="numeric"
                style="font-family: var(--font-mono); letter-spacing: 0.25em; font-size: 15px; text-align: center"
                placeholder="000000"
              />
            </div>
            <div class="pacer-submit-row">
              <button type="submit" class="btn btn-primary" style="flex: 1; height: 34px" :disabled="submitting">
                {{ submitting ? '正在安全认证并同步数据源...' : requires2fa ? '验证 2FA 并登录' : '安全登录并同步数据源' }}
              </button>
            </div>
          </form>

          <!-- Phone SMS Form -->
          <form
            v-else-if="loginTab === 'phone'"
            class="pacer-form-grid"
            @submit.prevent="handleSubmitLogin"
          >
            <div>
              <label class="form-label">手机号码</label>
              <input
                v-model="phone"
                class="field"
                placeholder="输入绑定的手机号"
              />
            </div>
            <div>
              <label class="form-label">短信验证码</label>
              <div class="pacer-url-row">
                <input
                  v-model="smsCode"
                  class="field"
                  style="flex: 1; font-family: var(--font-mono)"
                  placeholder="6 位验证码"
                />
                <button
                  type="button"
                  class="btn"
                  :disabled="sendingSms || smsCooldown > 0"
                  @click="handleSendSms"
                >
                  {{ smsCooldown > 0 ? `${smsCooldown}s 后重发` : sendingSms ? '发送中...' : '获取验证码' }}
                </button>
              </div>
            </div>
            <div v-if="requires2fa" class="pacer-2fa-box">
              <div class="pacer-2fa-title">双因素身份验证 (2FA)</div>
              <div class="pacer-2fa-desc">{{ twoFaHint }}</div>
              <input
                v-model="totpCode"
                class="field"
                maxlength="6"
                inputmode="numeric"
                style="font-family: var(--font-mono); letter-spacing: 0.25em; text-align: center"
                placeholder="000000"
              />
            </div>
            <div class="pacer-submit-row">
              <button type="submit" class="btn btn-primary" style="flex: 1; height: 34px" :disabled="submitting">
                {{ submitting ? '正在登录...' : '验证并登录' }}
              </button>
            </div>
          </form>

          <!-- QR Login -->
          <div v-else class="pacer-qr-panel">
            <div class="pacer-qr-channels">
              <button
                class="btn btn-sm"
                :class="{ 'btn-primary': qrChannel === 'wechat' }"
                @click="qrChannel = 'wechat'; generateQrCode()"
              >
                微信 / 企微
              </button>
              <button
                class="btn btn-sm"
                :class="{ 'btn-primary': qrChannel === 'dingtalk' }"
                @click="qrChannel = 'dingtalk'; generateQrCode()"
              >
                钉钉
              </button>
              <button
                class="btn btn-sm"
                :class="{ 'btn-primary': qrChannel === 'feishu' }"
                @click="qrChannel = 'feishu'; generateQrCode()"
              >
                飞书
              </button>
              <button class="btn btn-sm" :disabled="qrLoading" @click="generateQrCode">
                刷新二维码
              </button>
            </div>

            <div class="pacer-qr-box">
              <div v-if="qrLoading" style="color: var(--text-muted); font-size: 12px">正在生成安全登录二维码...</div>
              <template v-else-if="qrData">
                <img
                  v-if="isQrImageData && qrData.qrUrl"
                  :src="qrData.qrUrl"
                  alt="扫码登录二维码"
                  class="pacer-qr-img"
                />
                <div v-else class="pacer-qr-fallback">
                  <div style="font-size: 12px; color: var(--text-secondary); margin-bottom: 8px">
                    当前通道通过浏览器认证链接完成扫码授权：
                  </div>
                  <button
                    v-if="qrData.qrUrl || qrData.qrContent"
                    class="btn btn-primary btn-sm"
                    @click="openExternalUrl(qrData.qrUrl || qrData.qrContent || '')"
                  >
                    在系统浏览器中打开扫码页
                  </button>
                </div>
                <div class="pacer-qr-status">{{ qrStatusText }}</div>
              </template>
              <div v-else style="color: var(--text-muted); font-size: 12px">点击「刷新二维码」获取扫码会话</div>
            </div>
          </div>

          <div class="pacer-security-footnote">
            <span>需要对接第三方审核系统（<strong>Archery</strong> / Yearning / SQLE / Bytebase / 自研 HTTP）？可直接在插件中心按配置一键接入。</span>
            <button class="btn btn-sm" style="flex-shrink: 0" @click="emit('close'); emit('open-plugin-hub')">
              接入 Archery / 第三方平台 →
            </button>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pacer-srv-modal {
  width: min(560px, 94vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}
.pacer-srv-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
}
.pacer-srv-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.pacer-srv-dot.online {
  background: var(--dev);
  box-shadow: 0 0 0 3px var(--dev-bg);
}
.pacer-srv-dot.offline {
  background: var(--text-muted);
}
.pacer-srv-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  padding: 14px 16px 16px;
}
.pacer-notice-banner {
  padding: 9px 11px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
  border: 1px solid var(--border);
}
.pacer-notice-banner.tone-error {
  background: var(--prod-bg);
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.25);
}
.pacer-notice-banner.tone-warn {
  background: var(--test-bg);
  color: var(--test);
  border-color: rgba(255, 159, 10, 0.28);
}
.pacer-notice-banner.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.24);
}
.pacer-account-hero {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.pacer-avatar {
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: var(--accent);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  font-size: 17px;
  flex-shrink: 0;
}
.pacer-account-meta {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.pacer-account-name-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 14px;
}
.pacer-account-handle {
  font-size: 12px;
  color: var(--text-muted);
  font-family: var(--font-mono);
}
.pacer-account-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.pacer-mono-url {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-kpi-strip {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 10px;
}
.pacer-kpi-box {
  padding: 11px 12px;
  border-radius: 10px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.pacer-kpi-box.clickable {
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}
.pacer-kpi-box.clickable:hover {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.pacer-kpi-box.highlight {
  border-color: rgba(255, 159, 10, 0.45);
  background: var(--test-bg);
}
.pacer-kpi-label {
  font-size: 11px;
  color: var(--text-secondary);
}
.pacer-kpi-val {
  font-size: 20px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.pacer-kpi-sub {
  font-size: 11px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-sync-meta {
  font-size: 11.5px;
  color: var(--text-muted);
}
.pacer-connected-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.pacer-badge-inline {
  margin-left: 5px;
  padding: 0 6px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.25);
  font-size: 11px;
  font-weight: 600;
}
.pacer-form-section {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 11px 12px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.pacer-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.pacer-url-row {
  display: flex;
  gap: 8px;
  align-items: center;
}
.pacer-probe-pill-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.pacer-lan-check {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  font-size: 11.5px;
  color: var(--test);
  cursor: pointer;
}
.pacer-adv-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--border-subtle);
}
.pacer-login-tabs {
  width: 100%;
}
.pacer-form-grid {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-2fa-box {
  padding: 10px 12px;
  border-radius: 9px;
  background: var(--accent-soft);
  border: 1px solid rgba(0, 122, 255, 0.26);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pacer-2fa-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--accent);
}
.pacer-2fa-desc {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.pacer-submit-row {
  display: flex;
  margin-top: 2px;
}
.pacer-qr-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-qr-channels {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.pacer-qr-box {
  min-height: 185px;
  border-radius: 10px;
  border: 1px dashed var(--border-strong);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 16px;
}
.pacer-qr-img {
  width: 168px;
  height: 168px;
  border-radius: 8px;
  background: #fff;
  padding: 6px;
  border: 1px solid var(--border);
}
.pacer-qr-fallback {
  text-align: center;
}
.pacer-qr-status {
  font-size: 12px;
  color: var(--text-secondary);
}
.pacer-security-footnote {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.45;
}
.pacer-logout-btn {
  flex-shrink: 0;
  color: var(--prod);
}
</style>
