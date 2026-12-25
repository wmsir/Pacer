<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import {
  openExternalUrl,
  pacerBindServerDriver,
  pacerCloudBackupDelete,
  pacerCloudBackupMeta,
  pacerCloudBackupRestore,
  pacerCloudBackupUpload,
  pacerDeleteServerDriver,
  pacerGetMdmPolicy,
  pacerListServerDrivers,
  pacerLogin,
  pacerLogout,
  pacerProbeServer,
  pacerQrGenerate,
  pacerQrPoll,
  pacerReloadServerDrivers,
  pacerSendSmsCode,
  pacerSyncAuditToServer,
  pacerSyncInstances,
  pacerTestServerDriver,
  pacerUploadServerDriver,
  parsePacerError,
  pickJdbcDriverJar,
  vaultLockNow,
  type ClientBackupMetaDto,
  type CloudBackupRestoreResultDto,
  type DesktopMdmPolicy,
  type PacerLoginOutput,
  type PacerQrLoginDto,
  type PacerServerProbeDto,
  type PacerSessionDto,
  type PacerSyncResultDto,
  type SavedGovernanceServer,
  type ServerDriverEngineDto,
  type ServerDriverOverviewDto,
  type ServerDriverTestResultDto,
} from '../api/ipc';

const DEFAULT_PACER_URL = 'https://fwpt.cn/pacer';

const props = defineProps<{
  visible: boolean;
  session: PacerSessionDto | null;
  pendingCount: number;
  initialNotice?: string | null;
  initialSection?: 'overview' | 'drivers';
  presetServer?: { serverUrl?: string; tenantId?: string; allowInsecureLanHttp?: boolean } | null;
  savedServers?: SavedGovernanceServer[];
  autoCloudBackup?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'authenticated', payload: { session: PacerSessionDto; syncedCount: number; localMatchCount: number }): void;
  (e: 'synced', payload: PacerSyncResultDto): void;
  (e: 'logged-out', session: PacerSessionDto): void;
  (e: 'drivers-updated'): void;
  (e: 'cloud-restored', payload: CloudBackupRestoreResultDto): void;
  (e: 'toggle-auto-cloud-backup', enabled: boolean): void;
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

// ==================== Connected View: Cloud Connection & Credential Backup State ====================
const cloudMeta = ref<ClientBackupMetaDto | null>(null);
const cloudLoading = ref(false);
const cloudUploading = ref(false);
const cloudRestoring = ref(false);
const cloudDeleting = ref(false);
const cloudPassphrase = ref('');
const cloudIncludePasswords = ref(true);
const cloudNotice = ref('');
const cloudError = ref('');
const confirmCloudReplace = ref(false);
const confirmCloudDelete = ref(false);

// ==================== Connected View: Enterprise MDM Policy, Vault Lock & Audit Chain Sync ====================
const mdmPolicy = ref<DesktopMdmPolicy | null>(null);
const mdmLoading = ref(false);
const lockingVault = ref(false);
const syncingAudit = ref(false);
const mdmNotice = ref('');
const mdmError = ref('');

async function loadMdmPolicy(silent = true) {
  if (!isConnected.value) return;
  mdmLoading.value = true;
  if (!silent) {
    mdmError.value = '';
  }
  try {
    mdmPolicy.value = await pacerGetMdmPolicy(true);
    if (!silent) {
      mdmNotice.value = '已刷新企业安全管控策略 (MDM)';
    }
  } catch (err) {
    if (!silent) {
      mdmError.value = parsePacerError(err).message;
    }
  } finally {
    mdmLoading.value = false;
  }
}

async function handleLockVaultNow() {
  lockingVault.value = true;
  mdmError.value = '';
  mdmNotice.value = '';
  try {
    const res = await vaultLockNow();
    const msg = `凭据保险库已立即锁定（清擦 ${res.clearedPasswords} 条内存凭据，释放 ${res.evictedConnections} 个直连会话）`;
    mdmNotice.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    mdmError.value = parsePacerError(err).message;
  } finally {
    lockingVault.value = false;
  }
}

async function handleSyncAuditChain() {
  syncingAudit.value = true;
  mdmError.value = '';
  mdmNotice.value = '';
  try {
    const res = await pacerSyncAuditToServer(200);
    const msg =
      res.message ||
      (res.syncedCount > 0
        ? `已同步 ${res.syncedCount} 条本地脱敏审计记录至服务端防篡改审计链`
        : '暂无新增本地审计记录需要同步');
    mdmNotice.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    mdmError.value = parsePacerError(err).message;
  } finally {
    syncingAudit.value = false;
  }
}

async function loadCloudBackupMeta(silent = true) {
  if (!isConnected.value) return;
  cloudLoading.value = true;
  if (!silent) {
    cloudError.value = '';
  }
  try {
    cloudMeta.value = await pacerCloudBackupMeta();
  } catch (err) {
    if (!silent) {
      cloudError.value = parsePacerError(err).message;
    }
  } finally {
    cloudLoading.value = false;
  }
}

async function handleCloudBackupUpload() {
  const pass = cloudPassphrase.value.trim();
  if (cloudIncludePasswords.value && !pass) {
    cloudError.value = '含账号密码的云端备份必须填写同步加密口令，以保障本地端到端零知识加密。';
    return;
  }
  cloudUploading.value = true;
  cloudError.value = '';
  cloudNotice.value = '';
  confirmCloudReplace.value = false;
  confirmCloudDelete.value = false;
  try {
    const meta = await pacerCloudBackupUpload(
      pass || null,
      cloudIncludePasswords.value,
    );
    cloudMeta.value = meta;
    const encTip = meta.hasSyncPassphrase ? '端到端口令加密' : '仅连接元数据';
    const msg = `已备份 ${meta.connectionCount} 个连接与 ${meta.credentialCount} 条凭据到远程云端（${encTip}，版本 #${meta.revision}）`;
    cloudNotice.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    const raw = parsePacerError(err).message;
    cloudError.value = raw.includes('PASSPHRASE_REQUIRED')
      ? '含账号密码的云端备份必须设置同步加密口令，请在上方输入口令后再点击备份。'
      : raw;
  } finally {
    cloudUploading.value = false;
  }
}

async function handleCloudBackupRestore(mode: 'merge' | 'replace') {
  if (mode === 'replace' && !confirmCloudReplace.value) {
    confirmCloudReplace.value = true;
    return;
  }
  confirmCloudReplace.value = false;
  cloudRestoring.value = true;
  cloudError.value = '';
  cloudNotice.value = '';
  try {
    const res = await pacerCloudBackupRestore(cloudPassphrase.value.trim() || null, mode);
    cloudMeta.value = res.meta;
    const r = res.result;
    const msg = `同步完成：新增 ${r.importedConnections} 个、更新 ${r.updatedConnections} 个连接，已恢复 ${r.importedCredentials} 条账号密码，现可直接连接使用`;
    cloudNotice.value = r.warnings.length > 0 ? `${msg}（${r.warnings[0]}）` : msg;
    emit('cloud-restored', res);
  } catch (err) {
    const raw = parsePacerError(err).message;
    cloudError.value = raw.includes('PASSPHRASE_REQUIRED')
      ? '该云端备份设置了端到端加密口令，请在上方输入口令后再点击同步。'
      : raw;
  } finally {
    cloudRestoring.value = false;
  }
}

async function handleCloudBackupDelete() {
  if (!confirmCloudDelete.value) {
    confirmCloudDelete.value = true;
    return;
  }
  confirmCloudDelete.value = false;
  cloudDeleting.value = true;
  cloudError.value = '';
  cloudNotice.value = '';
  try {
    await pacerCloudBackupDelete();
    cloudMeta.value = {
      exists: false,
      formatVersion: 1,
      projectCount: 0,
      connectionCount: 0,
      credentialCount: 0,
      hasSyncPassphrase: false,
      revision: 0,
    };
    const msg = '已清空当前账号在云端的连接配置备份';
    cloudNotice.value = msg;
    emit('notify', msg, 'info');
  } catch (err) {
    cloudError.value = parsePacerError(err).message;
  } finally {
    cloudDeleting.value = false;
  }
}

// ==================== Connected View: Server Driver Hot-Swap State ====================
const connectedTab = ref<'overview' | 'drivers'>('overview');
const driverOverview = ref<ServerDriverOverviewDto | null>(null);
const driversLoading = ref(false);
const driversError = ref('');
const driversNotice = ref('');
const reloadingDrivers = ref(false);
const uploadingDriver = ref(false);
const pendingUploadPath = ref('');
const pendingUploadDbType = ref('');
const pendingUploadDriverClass = ref('');
const bindingDbType = ref<string | null>(null);
const deletingJarName = ref<string | null>(null);
const confirmDeleteJar = ref<string | null>(null);
const testingDbType = ref<string | null>(null);
const driverTestByType = ref<Record<string, ServerDriverTestResultDto>>({});

const activeDriverEngineCount = computed(
  () => (driverOverview.value?.engines ?? []).filter((e) => e.status === 'ACTIVE').length,
);
const hotLoadedEngineCount = computed(
  () => (driverOverview.value?.engines ?? []).filter((e) => e.source === 'EXTERNAL_HOT').length,
);

function formatJarSize(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return '—';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function driverStatusText(eng: ServerDriverEngineDto): string {
  if (eng.source === 'EXTERNAL_HOT') return '热加载外置';
  if (eng.status === 'ACTIVE') return '内置就绪';
  return '待上传';
}

function driverStatusClass(eng: ServerDriverEngineDto): string {
  if (eng.source === 'EXTERNAL_HOT') return 'driver-pill-hot';
  if (eng.status === 'ACTIVE') return 'driver-pill-builtin';
  return 'driver-pill-missing';
}

function baseFileName(path: string): string {
  const parts = path.split(/[/\\]/);
  return parts[parts.length - 1] || path;
}

async function loadServerDrivers(silent = false) {
  if (!isConnected.value) return;
  driversLoading.value = true;
  if (!silent) {
    driversError.value = '';
  }
  try {
    driverOverview.value = await pacerListServerDrivers();
  } catch (err) {
    const parsed = parsePacerError(err);
    if (!silent) {
      if (parsed.raw.includes('404') || parsed.code === 'A0404') {
        driversError.value = '当前连接的 Pacer 服务端版本暂未开启在线驱动热更新接口，升级服务端后即可支持免重启热换驱动。';
      } else {
        driversError.value = parsed.message;
      }
    }
  } finally {
    driversLoading.value = false;
  }
}

async function handleReloadServerDrivers() {
  reloadingDrivers.value = true;
  driversError.value = '';
  driversNotice.value = '';
  try {
    const res = await pacerReloadServerDrivers();
    driverOverview.value = res.overview;
    const msg = `服务端驱动已热更新，桌面端无需重装立即生效（重载 ${res.reloadedCount} 个外置包，刷新 ${res.evictedPools} 个连接池）`;
    driversNotice.value = msg;
    emit('drivers-updated');
    emit('notify', msg, 'info');
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  } finally {
    reloadingDrivers.value = false;
  }
}

async function handlePickDriverJarForUpload(presetDbType = '') {
  driversError.value = '';
  try {
    const picked = await pickJdbcDriverJar();
    if (!picked) return;
    pendingUploadPath.value = picked;
    pendingUploadDbType.value = presetDbType;
    pendingUploadDriverClass.value = '';
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  }
}

function cancelPendingUpload() {
  pendingUploadPath.value = '';
  pendingUploadDbType.value = '';
  pendingUploadDriverClass.value = '';
}

async function handleConfirmUploadDriver() {
  if (!pendingUploadPath.value) return;
  uploadingDriver.value = true;
  driversError.value = '';
  driversNotice.value = '';
  try {
    const res = await pacerUploadServerDriver(pendingUploadPath.value, {
      dbType: pendingUploadDbType.value.trim() || null,
      driverClassName: pendingUploadDriverClass.value.trim() || null,
    });
    driverOverview.value = res.overview;
    const jarName = res.uploadedJar?.fileName || baseFileName(pendingUploadPath.value);
    cancelPendingUpload();
    const poolTip = res.evictedPools > 0 ? `，已平滑刷新 ${res.evictedPools} 个连接池` : '';
    const msg = `驱动「${jarName}」已热更新，桌面端无需重装立即生效${poolTip}`;
    driversNotice.value = msg;
    emit('drivers-updated');
    emit('notify', msg, 'info');
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  } finally {
    uploadingDriver.value = false;
  }
}

async function handleBindEngineDriver(dbType: string, jarFileName: string) {
  bindingDbType.value = dbType;
  driversError.value = '';
  driversNotice.value = '';
  try {
    driverOverview.value = await pacerBindServerDriver(dbType, jarFileName || null, null);
    const msg = jarFileName
      ? `已将 ${dbType.toUpperCase()} 切换为外置驱动「${jarFileName}」，服务端驱动已热更新，桌面端无需重装立即生效`
      : `已将 ${dbType.toUpperCase()} 恢复为服务端内置驱动，桌面端无需重装立即生效`;
    driversNotice.value = msg;
    emit('drivers-updated');
    emit('notify', msg, 'info');
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  } finally {
    bindingDbType.value = null;
  }
}

async function handleDeleteExternalJar(fileName: string) {
  deletingJarName.value = fileName;
  driversError.value = '';
  driversNotice.value = '';
  try {
    driverOverview.value = await pacerDeleteServerDriver(fileName);
    confirmDeleteJar.value = null;
    const msg = `已移除外置驱动包「${fileName}」并同步刷新服务端连接池`;
    driversNotice.value = msg;
    emit('drivers-updated');
    emit('notify', msg, 'info');
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  } finally {
    deletingJarName.value = null;
  }
}

async function handleTestServerDriver(dbType: string) {
  testingDbType.value = dbType;
  driversError.value = '';
  try {
    const res = await pacerTestServerDriver({ dbType });
    driverTestByType.value = { ...driverTestByType.value, [dbType]: res };
    if (res.success) {
      emit(
        'notify',
        `${dbType.toUpperCase()} 驱动探测通过（${res.driverVersion ? `v${res.driverVersion} · ` : ''}${res.latencyMs}ms）`,
        'info',
      );
    } else {
      emit('notify', `${dbType.toUpperCase()} 驱动探测失败：${res.message || '请检查驱动包'}`, 'warn');
    }
  } catch (err) {
    driversError.value = parsePacerError(err).message;
  } finally {
    testingDbType.value = null;
  }
}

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
      driversError.value = '';
      driversNotice.value = '';
      confirmDeleteJar.value = null;
      requires2fa.value = false;
      totpCode.value = '';
      twoFaHint.value = '';
      connectedTab.value = props.initialSection === 'drivers' ? 'drivers' : 'overview';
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
      } else if (isConnected.value) {
        cloudError.value = '';
        cloudNotice.value = '';
        confirmCloudReplace.value = false;
        confirmCloudDelete.value = false;
        mdmError.value = '';
        mdmNotice.value = '';
        void loadMdmPolicy(true);
        void loadCloudBackupMeta(true);
        void loadServerDrivers(connectedTab.value !== 'drivers');
      }
    } else {
      stopQrPoll();
    }
  },
  { immediate: true },
);

watch(connectedTab, (tab) => {
  if (tab === 'drivers' && props.visible && isConnected.value) {
    void loadServerDrivers(false);
  }
});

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
    <div class="modal-card pacer-srv-modal" :class="{ 'is-wide': isConnected && connectedTab === 'drivers' }">
      <div class="modal-header">
        <div class="pacer-srv-title">
          <span class="pacer-srv-dot" :class="isConnected ? 'online' : 'offline'" />
          <span>{{ isConnected ? 'FWPT 官方账号 / Pacer 平台 · 已连接' : '登录 FWPT 官方账号 / Pacer 平台' }}</span>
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

          <div class="apple-segmented pacer-connected-tabs">
            <button
              class="apple-seg-btn"
              :class="{ active: connectedTab === 'overview' }"
              @click="connectedTab = 'overview'"
            >
              账号与托管同步
            </button>
            <button
              class="apple-seg-btn"
              :class="{ active: connectedTab === 'drivers' }"
              @click="connectedTab = 'drivers'"
            >
              服务端驱动与热更新
              <span v-if="driverOverview" class="pacer-tab-count">
                {{ activeDriverEngineCount }}/{{ driverOverview.engines.length }}
              </span>
            </button>
          </div>

          <!-- Sub-tab 1: Account & Sync Overview -->
          <template v-if="connectedTab === 'overview'">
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
              <div
                class="pacer-kpi-box clickable"
                @click="connectedTab = 'drivers'"
              >
                <div class="pacer-kpi-label">服务端驱动就绪</div>
                <div class="pacer-kpi-val">
                  {{ driverOverview ? `${activeDriverEngineCount}/${driverOverview.engines.length}` : '查看' }}
                </div>
                <div class="pacer-kpi-sub">
                  {{ hotLoadedEngineCount > 0 ? `${hotLoadedEngineCount} 个热加载外置驱动` : '支持热换驱动免重装 →' }}
                </div>
              </div>
            </div>

            <div v-if="session.lastSyncAt" class="pacer-sync-meta">
              最近同步时间：{{ session.lastSyncAt }} · 资源组：{{ session.user.resourceGroups.slice(0, 3).join('、') || '默认授权范围' }}
            </div>

            <div
              v-if="lastSyncResult && lastSyncResult.localMatches.length > 0"
              class="pacer-notice-banner tone-info"
            >
              发现 {{ lastSyncResult.localMatches.length }} 个本地直连配置与 Pacer 托管实例指向同一数据库，建议切换为「Pacer 服务端纳管代理」或直接使用「Pacer 托管数据源」，免装本地驱动且服务端热换驱动即时生效。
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
              <button class="btn" @click="connectedTab = 'drivers'">
                服务端驱动状态
              </button>
              <button class="btn" @click="emit('close'); emit('open-plugin-hub')">
                插件与免审策略
              </button>
              <button class="btn" @click="handleOpenWebConsole">
                打开 Web 控制台
              </button>
            </div>

            <!-- Enterprise MDM Policy, Vault Lock & Audit Chain Sync -->
            <div class="pacer-cloud-card pacer-mdm-card">
              <div class="pacer-cloud-head">
                <div>
                  <strong>企业安全管控与凭据保护 (MDM)</strong>
                  <div class="pacer-cloud-sub">
                    实时同步企业终端策略，支持一键清擦内存凭据保险库及将本地脱敏审计记录上链至服务端。
                  </div>
                </div>
                <span
                  class="pill"
                  :class="mdmPolicy?.enterpriseManagedActive ? 'pill-test' : 'pill-neutral'"
                  style="flex-shrink: 0"
                >
                  {{ mdmPolicy?.enterpriseManagedActive ? '企业集中管控' : '单机自由模式' }}
                </span>
              </div>

              <div v-if="mdmPolicy" class="pacer-mdm-pills">
                <span
                  class="pill"
                  :class="mdmPolicy.enforceManagedGateway ? 'pill-prod' : 'pill-neutral'"
                >
                  {{ mdmPolicy.enforceManagedGateway ? '强制受管网关代理' : '允许托管与本地模式' }}
                </span>
                <span
                  class="pill"
                  :class="mdmPolicy.allowDirectConnections ? 'pill-dev' : 'pill-prod'"
                >
                  {{ mdmPolicy.allowDirectConnections ? '允许本地直连' : '禁止新建本地直连' }}
                </span>
                <span
                  class="pill"
                  :class="mdmPolicy.allowLocalUnwatermarkedExport ? 'pill-dev' : 'pill-test'"
                >
                  {{ mdmPolicy.allowLocalUnwatermarkedExport ? '允许本地导出' : '禁止无水印导出' }}
                </span>
                <span v-if="!mdmPolicy.allowDbeaverImport" class="pill pill-test">
                  禁止导入第三方连接
                </span>
                <span v-if="!mdmPolicy.allowConnectionExport" class="pill pill-test">
                  禁止导出连接包
                </span>
                <span class="pill pill-neutral">
                  {{
                    mdmPolicy.vaultLockTimeoutSec > 0
                      ? `空闲 ${mdmPolicy.vaultLockTimeoutSec}s 自动锁定`
                      : '未启用自动锁屏'
                  }}
                </span>
                <span
                  class="pill"
                  :class="mdmPolicy.syncDesktopAuditToServer ? 'pill-dev' : 'pill-neutral'"
                >
                  {{ mdmPolicy.syncDesktopAuditToServer ? '审计链同步已开启' : '审计链同步已关闭' }}
                </span>
              </div>

              <div v-if="mdmError" class="pacer-notice-banner tone-error" style="margin: 0">
                {{ mdmError }}
              </div>
              <div v-if="mdmNotice" class="pacer-notice-banner tone-info" style="margin: 0">
                {{ mdmNotice }}
              </div>

              <div class="pacer-cloud-actions">
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="lockingVault"
                  @click="handleLockVaultNow"
                >
                  {{ lockingVault ? '锁定中...' : '锁定保险库' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="syncingAudit"
                  @click="handleSyncAuditChain"
                >
                  {{ syncingAudit ? '同步审计中...' : '同步审计链' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="mdmLoading"
                  @click="loadMdmPolicy(false)"
                >
                  刷新策略
                </button>
              </div>
            </div>

            <!-- Cloud Connection & Credential Encrypted Backup (Cross-PC Direct Sync) -->
            <div class="pacer-cloud-card">
              <div class="pacer-cloud-head">
                <div>
                  <strong>云端连接配置与密码备份（换电脑直接同步使用）</strong>
                  <div class="pacer-cloud-sub">
                    将本机所有项目分组、数据库连接、用户名与密码安全加密同步到官方账号云端；更换电脑登录同一账号后一键还原即可直接连接。
                  </div>
                </div>
                <span
                  class="pill"
                  :class="cloudMeta?.exists ? 'pill-dev' : 'pill-neutral'"
                  style="flex-shrink: 0"
                >
                  {{
                    cloudLoading
                      ? '查询中...'
                      : cloudMeta?.exists
                        ? `已备份 · v${cloudMeta.revision}`
                        : '尚未备份'
                  }}
                </span>
              </div>

              <div v-if="cloudMeta?.exists" class="pacer-cloud-meta">
                <span>项目 {{ cloudMeta.projectCount }} · 连接 {{ cloudMeta.connectionCount }} · 凭据 {{ cloudMeta.credentialCount }}</span>
                <span v-if="cloudMeta.deviceName">来源设备：{{ cloudMeta.deviceName }}</span>
                <span v-if="cloudMeta.updatedAt">更新时间：{{ cloudMeta.updatedAt }}</span>
                <span class="pill" :class="cloudMeta.hasSyncPassphrase ? 'pill-test' : 'pill-neutral'">
                  {{ cloudMeta.hasSyncPassphrase ? '端到端口令加密' : '官方账号云端加密' }}
                </span>
              </div>

              <div v-if="cloudError" class="pacer-notice-banner tone-error" style="margin: 0">
                {{ cloudError }}
              </div>
              <div v-if="cloudNotice" class="pacer-notice-banner tone-info" style="margin: 0">
                {{ cloudNotice }}
              </div>

              <div class="pacer-cloud-options">
                <label class="pacer-cloud-check">
                  <input v-model="cloudIncludePasswords" type="checkbox" />
                  <span>同步用户名与密码凭据（含跳板机/证书口令）</span>
                </label>
                <label class="pacer-cloud-check">
                  <input
                    type="checkbox"
                    :checked="Boolean(autoCloudBackup)"
                    @change="emit('toggle-auto-cloud-backup', ($event.target as HTMLInputElement).checked)"
                  />
                  <span>保存连接时自动备份到云端</span>
                </label>
              </div>

              <div class="pacer-cloud-pass-row">
                <input
                  v-model="cloudPassphrase"
                  type="password"
                  autocomplete="off"
                  class="field"
                  style="flex: 1; font-size: 12px"
                  :placeholder="
                    cloudMeta?.hasSyncPassphrase
                      ? '云端备份已启用端到端加密口令，请输入口令用于同步或更新备份...'
                      : cloudIncludePasswords
                        ? '必填：设置同步加密口令（含密码凭据将在本机端到端加密后再上传）'
                        : '可选：设置端到端同步加密口令'
                  "
                />
              </div>

              <div class="pacer-cloud-actions">
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="cloudUploading || cloudRestoring"
                  @click="handleCloudBackupUpload"
                >
                  {{ cloudUploading ? '正在加密上传...' : '立即备份到云端' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="cloudRestoring || cloudUploading || !cloudMeta?.exists"
                  @click="handleCloudBackupRestore('merge')"
                >
                  {{ cloudRestoring ? '正在同步...' : '从云端同步到本机' }}
                </button>
                <button
                  v-if="cloudMeta?.exists"
                  type="button"
                  class="btn btn-sm"
                  :disabled="cloudRestoring || cloudUploading"
                  @click="handleCloudBackupRestore('replace')"
                >
                  {{ confirmCloudReplace ? '再次点击确认覆盖本机连接' : '覆盖还原' }}
                </button>
                <button
                  v-if="cloudMeta?.exists"
                  type="button"
                  class="btn btn-sm"
                  style="color: var(--prod)"
                  :disabled="cloudDeleting || cloudUploading || cloudRestoring"
                  @click="handleCloudBackupDelete"
                >
                  {{ confirmCloudDelete ? '再次点击确认清空云端' : '清空云端备份' }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="cloudLoading"
                  @click="loadCloudBackupMeta(false)"
                >
                  刷新状态
                </button>
              </div>
            </div>
          </template>

          <!-- Sub-tab 2: Server Driver Matrix & Hot-Swap Management -->
          <div v-else class="pacer-drivers-panel">
            <div class="pacer-drivers-toolbar">
              <div class="pacer-drivers-summary">
                <div class="pacer-drivers-summary-top">
                  <strong>服务端实时驱动状态矩阵</strong>
                  <span
                    v-if="driverOverview?.hotSwapSupported"
                    class="driver-pill driver-pill-hot"
                  >
                    热换驱动就绪
                  </span>
                  <span v-if="driverOverview" class="pacer-drivers-meta-text">
                    就绪 {{ activeDriverEngineCount }} / {{ driverOverview.engines.length }}
                    <template v-if="hotLoadedEngineCount > 0">
                      · 外置热加载 {{ hotLoadedEngineCount }}
                    </template>
                  </span>
                </div>
                <div v-if="driverOverview" class="pacer-drivers-dir-line">
                  <span>驱动目录：<code>{{ driverOverview.driversDir || '默认目录' }}</code></span>
                  <span v-if="driverOverview.lastReloadAt">· 上次重载：{{ driverOverview.lastReloadAt }}</span>
                </div>
              </div>
              <div class="pacer-drivers-toolbar-btns">
                <button
                  class="btn btn-sm"
                  :disabled="driversLoading"
                  @click="loadServerDrivers(false)"
                >
                  {{ driversLoading ? '刷新中...' : '刷新状态' }}
                </button>
                <template v-if="driverOverview?.canManage">
                  <button
                    class="btn btn-sm"
                    :disabled="reloadingDrivers || driversLoading"
                    @click="handleReloadServerDrivers"
                  >
                    {{ reloadingDrivers ? '重载中...' : '热重载目录' }}
                  </button>
                  <button
                    class="btn btn-sm btn-primary"
                    :disabled="uploadingDriver"
                    @click="handlePickDriverJarForUpload('')"
                  >
                    上传驱动 (.jar)
                  </button>
                </template>
              </div>
            </div>

            <div v-if="driversError" class="pacer-notice-banner tone-error">
              {{ driversError }}
            </div>
            <div v-if="driversNotice" class="pacer-notice-banner tone-info">
              {{ driversNotice }}
            </div>

            <div
              v-if="driverOverview && !driverOverview.canManage"
              class="pacer-notice-banner tone-info"
            >
              通过 Pacer 服务端纳管连接即可使用以上全部数据库，数据库升级时由服务端热换驱动，桌面端免升级。
            </div>

            <!-- Inline Upload Confirmation Strip (Admin/DBA) -->
            <div v-if="pendingUploadPath && driverOverview?.canManage" class="pacer-upload-strip">
              <div class="pacer-upload-strip-head">
                <div>
                  <strong>待上传驱动包：</strong>
                  <code class="pacer-jar-code">{{ baseFileName(pendingUploadPath) }}</code>
                </div>
                <button class="cell-inline-btn" @click="cancelPendingUpload">取消</button>
              </div>
              <div class="pacer-upload-strip-fields">
                <select v-model="pendingUploadDbType" class="field" style="width: 170px">
                  <option value="">自动识别目标数据库</option>
                  <option
                    v-for="eng in driverOverview.engines.filter((e) => e.hotSwappable)"
                    :key="eng.dbType"
                    :value="eng.dbType"
                  >
                    {{ eng.displayName }} ({{ eng.dbType }})
                  </option>
                </select>
                <input
                  v-model="pendingUploadDriverClass"
                  class="field"
                  style="flex: 1; font-family: var(--font-mono); font-size: 11.5px"
                  placeholder="可选：手动指定驱动类名（留空自动扫描识别）"
                />
                <button
                  class="btn btn-primary btn-sm"
                  :disabled="uploadingDriver"
                  @click="handleConfirmUploadDriver"
                >
                  {{ uploadingDriver ? '热加载上传中...' : '上传并热更新' }}
                </button>
              </div>
            </div>

            <!-- Engines Matrix -->
            <div v-if="driversLoading && !driverOverview" class="pacer-drivers-empty">
              正在读取服务端实时驱动状态...
            </div>
            <div v-else-if="driverOverview" class="pacer-driver-table-wrap">
              <table class="pacer-driver-table">
                <thead>
                  <tr>
                    <th>数据库引擎</th>
                    <th>驱动状态</th>
                    <th>版本与驱动包</th>
                    <th v-if="driverOverview.canManage" style="text-align: right">热更新操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="eng in driverOverview.engines" :key="eng.dbType">
                    <td>
                      <div class="pacer-eng-name">{{ eng.displayName || eng.dbType }}</div>
                      <div class="pacer-eng-sub">
                        <span>{{ eng.dbType }}</span>
                        <span v-if="eng.category">· {{ eng.category }}</span>
                      </div>
                    </td>
                    <td>
                      <span class="driver-pill" :class="driverStatusClass(eng)">
                        {{ driverStatusText(eng) }}
                      </span>
                    </td>
                    <td>
                      <div class="pacer-ver-line">
                        <span>{{ eng.driverVersion ? `v${eng.driverVersion}` : (eng.status === 'ACTIVE' ? '已就绪' : '未加载') }}</span>
                        <code v-if="eng.jarFileName" class="pacer-jar-code">{{ eng.jarFileName }}</code>
                      </div>
                      <div v-if="driverTestByType[eng.dbType]" class="pacer-test-inline" :class="driverTestByType[eng.dbType].success ? 'ok' : 'fail'">
                        {{ driverTestByType[eng.dbType].success ? '探测正常' : '探测失败' }}
                        ({{ driverTestByType[eng.dbType].latencyMs }}ms)
                        <template v-if="driverTestByType[eng.dbType].message">
                          · {{ driverTestByType[eng.dbType].message }}
                        </template>
                      </div>
                      <div v-else-if="eng.notes" class="pacer-eng-sub" :title="eng.notes">
                        {{ eng.notes }}
                      </div>
                    </td>
                    <td v-if="driverOverview.canManage" class="pacer-driver-ops">
                      <button
                        v-if="eng.hotSwappable"
                        class="btn btn-sm"
                        :disabled="uploadingDriver"
                        @click="handlePickDriverJarForUpload(eng.dbType)"
                      >
                        {{ eng.status === 'ACTIVE' ? '热换' : '上传' }}
                      </button>
                      <select
                        v-if="eng.hotSwappable && (driverOverview.externalJars.length > 0 || eng.source === 'EXTERNAL_HOT')"
                        class="field pacer-bind-select"
                        :value="eng.source === 'EXTERNAL_HOT' ? (eng.jarFileName || '') : ''"
                        :disabled="bindingDbType === eng.dbType"
                        title="切换外置驱动包或恢复服务端内置驱动"
                        @change="handleBindEngineDriver(eng.dbType, ($event.target as HTMLSelectElement).value)"
                      >
                        <option value="">内置驱动</option>
                        <option
                          v-for="jar in driverOverview.externalJars"
                          :key="jar.fileName"
                          :value="jar.fileName"
                        >
                          {{ jar.fileName }}
                        </option>
                      </select>
                      <button
                        class="btn btn-sm"
                        :disabled="testingDbType === eng.dbType"
                        @click="handleTestServerDriver(eng.dbType)"
                      >
                        {{ testingDbType === eng.dbType ? '测试中...' : '测试' }}
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Uploaded External JAR Packages -->
            <div
              v-if="driverOverview && driverOverview.externalJars.length > 0"
              class="pacer-ext-jars-box"
            >
              <div class="pacer-ext-jars-title">
                已上传外置驱动包 ({{ driverOverview.externalJars.length }})
              </div>
              <div class="pacer-ext-jars-list">
                <div
                  v-for="jar in driverOverview.externalJars"
                  :key="jar.fileName"
                  class="pacer-ext-jar-row"
                >
                  <div class="pacer-ext-jar-info">
                    <div class="pacer-ext-jar-name-line">
                      <code class="pacer-jar-code">{{ jar.fileName }}</code>
                      <span class="pacer-eng-sub">{{ formatJarSize(jar.sizeBytes) }}</span>
                      <span v-if="jar.sha256" class="pacer-eng-sub" :title="jar.sha256">
                        SHA {{ jar.sha256.slice(0, 10) }}
                      </span>
                    </div>
                    <div class="pacer-eng-sub">
                      <span v-if="jar.boundDbTypes.length > 0">
                        已绑定：{{ jar.boundDbTypes.join(', ') }}
                      </span>
                      <span v-else>未绑定引擎</span>
                      <span v-if="jar.detectedDrivers.length > 0">
                        · 识别驱动：{{ jar.detectedDrivers.map((d) => `${d.className}${d.version ? ` (${d.version})` : ''}`).join(' / ') }}
                      </span>
                    </div>
                  </div>
                  <div v-if="driverOverview.canManage" class="pacer-ext-jar-actions">
                    <template v-if="confirmDeleteJar === jar.fileName">
                      <button
                        class="btn btn-sm pacer-logout-btn"
                        :disabled="deletingJarName === jar.fileName"
                        @click="handleDeleteExternalJar(jar.fileName)"
                      >
                        {{ deletingJarName === jar.fileName ? '删除中...' : '确认删除' }}
                      </button>
                      <button class="btn btn-sm" @click="confirmDeleteJar = null">取消</button>
                    </template>
                    <button
                      v-else
                      class="btn btn-sm"
                      @click="confirmDeleteJar = jar.fileName"
                    >
                      删除
                    </button>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <div class="pacer-security-footnote">
            <span>安全说明：访问令牌仅加密存于系统凭据保险库，生产数据库账号密码永不下发客户端，所有写操作自动转交审批工单。</span>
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
  transition: width 0.16s ease;
}
.pacer-srv-modal.is-wide {
  width: min(780px, 95vw);
}
.pacer-connected-tabs {
  width: 100%;
}
.pacer-tab-count {
  margin-left: 5px;
  font-size: 10.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.pacer-drivers-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-drivers-toolbar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.pacer-drivers-summary {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.pacer-drivers-summary-top {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  font-size: 13px;
}
.pacer-drivers-meta-text {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.pacer-drivers-dir-line {
  font-size: 11px;
  color: var(--text-muted);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.pacer-drivers-dir-line code,
.pacer-jar-code {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.pacer-drivers-toolbar-btns {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.pacer-upload-strip {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--accent-soft);
  border: 1px solid rgba(0, 122, 255, 0.24);
}
.pacer-upload-strip-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.pacer-upload-strip-fields {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.pacer-drivers-empty {
  padding: 28px 16px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
  border-radius: 10px;
  border: 1px dashed var(--border);
}
.pacer-driver-table-wrap {
  border: 1px solid var(--border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--bg-elevated);
}
.pacer-driver-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.pacer-driver-table th {
  text-align: left;
  font-weight: 600;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-chrome);
  padding: 8px 10px;
  border-bottom: 1px solid var(--border);
}
.pacer-driver-table td {
  padding: 8px 10px;
  border-bottom: 1px solid var(--border-subtle);
  vertical-align: middle;
}
.pacer-driver-table tbody tr:last-child td {
  border-bottom: none;
}
.pacer-eng-name {
  font-weight: 500;
  color: var(--text-primary);
}
.pacer-eng-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 1px;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pacer-ver-line {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
}
.driver-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 500;
  white-space: nowrap;
}
.driver-pill-hot {
  background: var(--accent-soft);
  color: var(--accent);
}
.driver-pill-builtin {
  background: var(--dev-bg);
  color: var(--dev);
}
.driver-pill-missing {
  background: var(--test-bg);
  color: var(--test);
}
.pacer-driver-ops {
  text-align: right;
  white-space: nowrap;
}
.pacer-driver-ops > * + * {
  margin-left: 5px;
}
.pacer-bind-select {
  width: auto;
  max-width: 136px;
  height: 25px;
  padding: 0 6px;
  font-size: 11px;
  display: inline-block;
  vertical-align: middle;
}
.pacer-test-inline {
  margin-top: 3px;
  font-size: 11px;
  line-height: 1.35;
}
.pacer-test-inline.ok {
  color: var(--dev);
}
.pacer-test-inline.fail {
  color: var(--prod);
}
.pacer-ext-jars-box {
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-chrome);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pacer-ext-jars-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}
.pacer-ext-jars-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pacer-ext-jar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 7px 9px;
  border-radius: 8px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
}
.pacer-ext-jar-info {
  min-width: 0;
  flex: 1;
}
.pacer-ext-jar-name-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.pacer-ext-jar-actions {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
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
.pacer-cloud-card {
  margin-top: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.pacer-cloud-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  font-size: 12.5px;
}
.pacer-cloud-sub {
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--text-secondary);
  line-height: 1.45;
}
.pacer-cloud-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: var(--text-secondary);
  padding: 6px 9px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
}
.pacer-cloud-options {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
}
.pacer-cloud-check {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-primary);
  cursor: pointer;
}
.pacer-cloud-pass-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.pacer-cloud-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.pacer-mdm-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
