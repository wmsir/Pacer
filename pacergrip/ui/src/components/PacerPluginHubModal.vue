<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  getPacerManagedInfo,
  isPacerManagedProfile,
  pacerCustomPluginInvoke,
  pacerSaveClientPrefs,
  pacerUpdateNonProdPolicy,
  parsePacerError,
  saveGovernancePlugin,
  toggleLocalPlugin,
  type ConnectionProfile,
  type DirectConfig,
  type LocalPluginManifest,
  type NonProdGovernancePolicyDto,
  type PacerClientPrefsDto,
  type PacerSessionDto,
  type SavedGovernanceServer,
} from '../api/ipc';
import { buildSmartTicketDefaults, getEnvPillClass } from '../utils/pacerDefaults';

const props = defineProps<{
  visible: boolean;
  initialTab?: 'plugins' | 'policy' | 'bindings';
  session: PacerSessionDto | null;
  clientPrefs: PacerClientPrefsDto;
  nonProdPolicy: NonProdGovernancePolicyDto;
  localPlugins: LocalPluginManifest[];
  connections: ConnectionProfile[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'prefs-updated', prefs: PacerClientPrefsDto): void;
  (e: 'policy-updated', policy: NonProdGovernancePolicyDto): void;
  (e: 'plugins-updated', plugins: LocalPluginManifest[]): void;
  (e: 'open-server-login', preset?: { serverUrl?: string; tenantId?: string; allowInsecureLanHttp?: boolean }): void;
  (e: 'open-workflow'): void;
  (e: 'open-plugin-file', path: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const activeTab = ref<'plugins' | 'policy' | 'bindings'>('plugins');

const draftPrefs = reactive<PacerClientPrefsDto>({
  pluginEnabled: true,
  activePluginId: null,
  directAuditMode: 'audit_and_record_non_prod',
  defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
  oneClickSkipModalNonProd: true,
  localInstanceBindings: {},
  savedServers: [],
});

const draftPolicy = reactive<NonProdGovernancePolicyDto>({
  autoApproveNonProdEnabled: false,
  recordClientChangesEnabled: true,
  recordOnlyMode: false,
  blockOnAuditError: true,
  autoApproveEnvs: ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL'],
  defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
});

const savingPrefs = ref(false);
const savingPolicy = ref(false);
const togglingPluginId = ref<string | null>(null);

// Custom external governance plugin creator wizard
const showNewPluginForm = ref(false);
const creatingPlugin = ref(false);
const newPlugin = reactive({
  id: '',
  name: '',
  description: '',
  kind: 'http-webhook' as 'pacer' | 'http-webhook',
  serverUrl: '',
  tenantId: '1',
  allowInsecureLanHttp: false,
  loginPath: '/api/v1/auth/login',
  auditPath: '/api/v1/audit-rules/check',
  submitPath: '/api/v1/ticket/submit',
  recordChangePath: '/api/v1/ticket/record-change',
  listTicketsPath: '/api/v1/ticket/workbench',
  authHeaderName: 'Authorization',
  authScheme: 'Bearer',
  tokenJsonPath: 'data.token',
  defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
  autoApproveEnvsText: 'DEV,SIT,UAT,TEST',
});

// Inline login for custom http-webhook plugins
const customLoginPluginId = ref<string | null>(null);
const customLoginUser = ref('');
const customLoginPass = ref('');
const customLoginBusy = ref(false);
const customPluginConnected = reactive<Record<string, boolean>>({});

const canEditServerPolicy = computed(() =>
  Boolean(props.session?.connected && (props.session.user?.isAdmin || props.session.user?.isDba)),
);

const directConnections = computed(() =>
  props.connections.filter((c) => !isPacerManagedProfile(c)),
);

const managedConnections = computed(() =>
  props.connections.filter((c) => isPacerManagedProfile(c)),
);

const governancePlugins = computed(() =>
  props.localPlugins.filter((p) => Boolean(p.governanceProvider)),
);

const regularPlugins = computed(() =>
  props.localPlugins.filter((p) => !p.governanceProvider),
);

const reasonPreview = computed(() =>
  buildSmartTicketDefaults({
    sql: 'UPDATE orders SET status = 2 WHERE id = 10086;',
    env: 'SIT',
    dbName: 'trade_db',
    reasonTemplate: draftPrefs.defaultReasonTemplate,
  }).reason,
);

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    syncFromProps();
    void refreshCustomPluginSessions();
  },
  { immediate: true },
);

watch(
  () => [props.clientPrefs, props.nonProdPolicy],
  () => {
    if (props.visible) syncFromProps();
  },
  { deep: true },
);

function syncFromProps() {
  draftPrefs.pluginEnabled = props.clientPrefs.pluginEnabled;
  draftPrefs.activePluginId = props.clientPrefs.activePluginId ?? null;
  draftPrefs.directAuditMode = props.clientPrefs.directAuditMode || 'audit_and_record_non_prod';
  draftPrefs.defaultReasonTemplate =
    props.clientPrefs.defaultReasonTemplate || '[{env}][{op}] 变更 {tables}（{count} 条语句）';
  draftPrefs.oneClickSkipModalNonProd = props.clientPrefs.oneClickSkipModalNonProd !== false;
  draftPrefs.localInstanceBindings = { ...(props.clientPrefs.localInstanceBindings ?? {}) };
  draftPrefs.savedServers = [...(props.clientPrefs.savedServers ?? [])];

  draftPolicy.autoApproveNonProdEnabled = Boolean(props.nonProdPolicy.autoApproveNonProdEnabled);
  draftPolicy.recordClientChangesEnabled = props.nonProdPolicy.recordClientChangesEnabled !== false;
  draftPolicy.recordOnlyMode = Boolean(props.nonProdPolicy.recordOnlyMode);
  draftPolicy.blockOnAuditError = props.nonProdPolicy.blockOnAuditError !== false;
  draftPolicy.autoApproveEnvs = [...(props.nonProdPolicy.autoApproveEnvs ?? ['DEV', 'SIT', 'UAT', 'TEST'])];
  draftPolicy.defaultReasonTemplate =
    props.nonProdPolicy.defaultReasonTemplate || '[{env}][{op}] 变更 {tables}（{count} 条语句）';
}

async function refreshCustomPluginSessions() {
  for (const plg of governancePlugins.value) {
    if (plg.governanceProvider?.kind === 'http-webhook' && plg.enabled) {
      try {
        const res = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'session' });
        customPluginConnected[plg.id] = Boolean(res.connected);
      } catch {
        customPluginConnected[plg.id] = false;
      }
    }
  }
}

async function persistClientPrefs(toastMsg?: string) {
  savingPrefs.value = true;
  try {
    const cleanBindings: Record<string, number> = {};
    for (const [k, v] of Object.entries(draftPrefs.localInstanceBindings)) {
      const n = Number(v);
      if (Number.isFinite(n) && n > 0) cleanBindings[k] = n;
    }
    const saved = await pacerSaveClientPrefs({
      pluginEnabled: draftPrefs.pluginEnabled,
      activePluginId: draftPrefs.activePluginId || null,
      directAuditMode: draftPrefs.directAuditMode,
      defaultReasonTemplate: draftPrefs.defaultReasonTemplate.trim() || '[{env}][{op}] 变更 {tables}（{count} 条语句）',
      oneClickSkipModalNonProd: draftPrefs.oneClickSkipModalNonProd,
      localInstanceBindings: cleanBindings,
      savedServers: draftPrefs.savedServers,
    });
    emit('prefs-updated', saved);
    if (toastMsg) emit('notify', toastMsg, 'info');
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    savingPrefs.value = false;
  }
}

function toggleNonProdEnv(env: string, checked: boolean) {
  const set = new Set(draftPolicy.autoApproveEnvs);
  if (checked) set.add(env);
  else set.delete(env);
  draftPolicy.autoApproveEnvs = Array.from(set);
}

async function handleSaveServerPolicy() {
  savingPolicy.value = true;
  try {
    const updated = await pacerUpdateNonProdPolicy({
      autoApproveNonProdEnabled: draftPolicy.autoApproveNonProdEnabled,
      recordClientChangesEnabled: draftPolicy.recordClientChangesEnabled,
      recordOnlyMode: draftPolicy.recordOnlyMode,
      blockOnAuditError: draftPolicy.blockOnAuditError,
      autoApproveEnvs: draftPolicy.autoApproveEnvs,
      defaultReasonTemplate: draftPolicy.defaultReasonTemplate,
    });
    emit('policy-updated', updated);
    emit('notify', '服务端非生产免审留痕策略已保存并全局生效', 'info');
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    savingPolicy.value = false;
  }
}

async function handleTogglePlugin(plg: LocalPluginManifest) {
  togglingPluginId.value = plg.id;
  try {
    const nextList = await toggleLocalPlugin(plg.id, !plg.enabled);
    emit('plugins-updated', nextList);
    emit('notify', `插件「${plg.name}」已${!plg.enabled ? '启用' : '停用'}`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  } finally {
    togglingPluginId.value = null;
  }
}

async function handleCreateGovernancePlugin() {
  if (!newPlugin.name.trim() || !newPlugin.serverUrl.trim()) {
    emit('notify', '请填写插件名称与目标平台服务器地址', 'warn');
    return;
  }
  creatingPlugin.value = true;
  try {
    const envs = newPlugin.autoApproveEnvsText
      .split(/[\s,，]+/)
      .map((s) => s.trim().toUpperCase())
      .filter((s) => ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL'].includes(s));

    const manifest = {
      id: newPlugin.id.trim() || newPlugin.name.trim(),
      name: newPlugin.name.trim(),
      version: '1.0.0',
      author: 'Workspace Plugin',
      description:
        newPlugin.description.trim() ||
        `${newPlugin.kind === 'pacer' ? 'Pacer 服务端节点接入插件' : '自定义外部治理平台 HTTP 接入插件'} (${newPlugin.serverUrl.trim()})`,
      enabled: true,
      snippets: [],
      sqlRules: [],
      governanceProvider: {
        kind: newPlugin.kind,
        displayName: newPlugin.name.trim(),
        serverUrl: newPlugin.serverUrl.trim(),
        tenantId: newPlugin.tenantId.trim() || '1',
        allowInsecureLanHttp: newPlugin.allowInsecureLanHttp,
        loginPath: newPlugin.loginPath.trim() || null,
        auditPath: newPlugin.auditPath.trim() || null,
        submitPath: newPlugin.submitPath.trim() || null,
        recordChangePath: newPlugin.recordChangePath.trim() || null,
        listTicketsPath: newPlugin.listTicketsPath.trim() || null,
        authHeaderName: newPlugin.authHeaderName.trim() || 'Authorization',
        authScheme: newPlugin.authScheme.trim(),
        tokenJsonPath: newPlugin.tokenJsonPath.trim() || 'data.token',
        defaultReasonTemplate: newPlugin.defaultReasonTemplate.trim() || null,
        autoApproveEnvs: envs.length > 0 ? envs : ['DEV', 'SIT', 'UAT', 'TEST'],
        autoRecordNonProdDirect: true,
      },
    };
    const nextList = await saveGovernancePlugin(manifest);
    emit('plugins-updated', nextList);
    showNewPluginForm.value = false;
    newPlugin.id = '';
    newPlugin.name = '';
    newPlugin.description = '';
    newPlugin.serverUrl = '';
    emit('notify', '外部治理平台插件已生成并热加载，可立即启用登录！', 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  } finally {
    creatingPlugin.value = false;
  }
}

async function handleCustomPluginLogin(plg: LocalPluginManifest) {
  if (!customLoginUser.value.trim() || !customLoginPass.value) {
    emit('notify', '请输入账号和密码', 'warn');
    return;
  }
  customLoginBusy.value = true;
  try {
    await pacerCustomPluginInvoke({
      pluginId: plg.id,
      action: 'login',
      payload: {
        username: customLoginUser.value.trim(),
        account: customLoginUser.value.trim(),
        password: customLoginPass.value,
      },
    });
    customPluginConnected[plg.id] = true;
    customLoginPluginId.value = null;
    customLoginPass.value = '';
    draftPrefs.activePluginId = plg.id;
    await persistClientPrefs(`已成功登录外部治理插件「${plg.name}」并切换为当前审核通道`);
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    customLoginBusy.value = false;
  }
}

async function handleCustomPluginLogout(plg: LocalPluginManifest) {
  try {
    await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'logout' });
    customPluginConnected[plg.id] = false;
    if (draftPrefs.activePluginId === plg.id) {
      draftPrefs.activePluginId = null;
      await persistClientPrefs();
    }
    emit('notify', `已退出外部治理插件「${plg.name}」`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  }
}

function selectSavedServer(srv: SavedGovernanceServer) {
  emit('close');
  emit('open-server-login', {
    serverUrl: srv.serverUrl,
    tenantId: srv.tenantId,
    allowInsecureLanHttp: srv.allowInsecureLanHttp,
  });
}

function removeSavedServer(id: string) {
  draftPrefs.savedServers = draftPrefs.savedServers.filter((s) => s.id !== id);
  void persistClientPrefs('已移除历史服务器书签');
}

function directSummary(profile: ConnectionProfile): string {
  const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
  if (cfg.host) return `${cfg.host}${cfg.port ? `:${cfg.port}` : ''}${cfg.database ? `/${cfg.database}` : ''}`;
  return cfg.jdbcUrl || '-';
}

function setLocalBinding(profileId: string, val: string) {
  const n = Number(val);
  if (Number.isFinite(n) && n > 0) {
    draftPrefs.localInstanceBindings[profileId] = n;
  } else {
    delete draftPrefs.localInstanceBindings[profileId];
  }
  void persistClientPrefs('本地连接与服务端实例关联已保存');
}

function autoMatchBindings() {
  let matched = 0;
  for (const loc of directConnections.value) {
    if (draftPrefs.localInstanceBindings[loc.id]) continue;
    const locHost = (loc.fingerprint?.host || '').toLowerCase();
    const locPort = loc.fingerprint?.port;
    const locName = loc.name.trim().toLowerCase();
    const found = managedConnections.value.find((m) => {
      const mHost = (m.fingerprint?.host || '').toLowerCase();
      if (locHost && mHost && locHost === mHost && (!locPort || !m.fingerprint?.port || locPort === m.fingerprint.port)) {
        return true;
      }
      return m.name.trim().toLowerCase() === locName;
    });
    const info = getPacerManagedInfo(found);
    if (info) {
      draftPrefs.localInstanceBindings[loc.id] = info.instanceId;
      matched += 1;
    }
  }
  if (matched > 0) {
    void persistClientPrefs(`已自动关联 ${matched} 个本地直连与服务端托管实例`);
  } else {
    emit('notify', '未发现新的指纹或同名匹配，可在下方下拉框手动指定关联实例', 'info');
  }
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card hub-modal">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 8px; font-weight: 600">
          <span>治理平台插件中心与一体化策略</span>
          <span class="pill" :class="draftPrefs.pluginEnabled ? 'pill-dev' : 'pill-neutral'">
            {{ draftPrefs.pluginEnabled ? '一体化插件已启用' : '纯独立客户端模式' }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <!-- Top Segmented Tabs -->
      <div class="hub-tabbar">
        <button class="hub-tab" :class="{ active: activeTab === 'plugins' }" @click="activeTab = 'plugins'">
          治理平台插件 ({{ governancePlugins.length + 1 }})
        </button>
        <button class="hub-tab" :class="{ active: activeTab === 'policy' }" @click="activeTab = 'policy'">
          非生产免审留痕（SIT/UAT）与一键提单
        </button>
        <button class="hub-tab" :class="{ active: activeTab === 'bindings' }" @click="activeTab = 'bindings'">
          本地连接 ↔ 服务端关联 ({{ Object.keys(draftPrefs.localInstanceBindings).length }}/{{ directConnections.length }})
        </button>
      </div>

      <div class="modal-body hub-body">
        <!-- ==================== TAB 1: Plugins ==================== -->
        <template v-if="activeTab === 'plugins'">
          <!-- Master Standalone / Integrated Toggle -->
          <div class="hub-card hub-master-card">
            <div style="min-width: 0">
              <div style="font-weight: 600; font-size: 13px">客户端运行模式：原生连接工具 + 可插拔治理平台</div>
              <div style="font-size: 11.5px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">
                Pacer 本质上是轻量极速的原生数据库连接工具，可完全脱离服务端独立使用；开启治理插件后，可将 Pacer 或企业自研审批系统的登录、SQL 校验、一键提单与流程进度无缝融入编辑器。
              </div>
            </div>
            <label class="hub-switch-wrap">
              <input
                v-model="draftPrefs.pluginEnabled"
                type="checkbox"
                @change="persistClientPrefs(draftPrefs.pluginEnabled ? '已启用治理平台插件集成' : '已切换为纯独立客户端模式')"
              />
              <span>{{ draftPrefs.pluginEnabled ? '插件集成：开' : '纯独立模式' }}</span>
            </label>
          </div>

          <!-- Built-in Pacer Governance Plugin -->
          <div class="hub-card" :class="{ 'is-active-plugin': !draftPrefs.activePluginId && draftPrefs.pluginEnabled }">
            <div class="hub-card-head">
              <div style="display: flex; align-items: center; gap: 7px; flex-wrap: wrap">
                <strong>稳骥 Pacer 官方治理插件</strong>
                <span class="pill pill-dev">官方内置</span>
                <span v-if="!draftPrefs.activePluginId && draftPrefs.pluginEnabled" class="pill" style="background: var(--accent-soft); color: var(--accent)">
                  当前默认通道
                </span>
                <span v-if="session?.connected" class="pill pill-dev">
                  已登录 · {{ session.user?.realName || session.user?.username }}
                </span>
              </div>
              <div style="display: flex; gap: 6px">
                <button
                  v-if="draftPrefs.activePluginId"
                  class="btn btn-sm"
                  @click="draftPrefs.activePluginId = null; persistClientPrefs('已切换回官方 Pacer 治理插件')"
                >
                  设为默认通道
                </button>
                <button class="btn btn-sm btn-primary" @click="emit('close'); emit('open-server-login')">
                  {{ session?.connected ? '切换账号 / 服务端' : '登录连接服务端' }}
                </button>
                <button v-if="session?.connected" class="btn btn-sm" @click="emit('close'); emit('open-workflow')">
                  流程进度
                </button>
              </div>
            </div>
            <div class="hub-card-desc">
              支持账号/2FA/短信/LDAP/扫码登录、零密码托管数据源代理、敏感列自动脱敏、本地直连 SQL 规范校验、一键提单与非生产（DEV/SIT/UAT/TEST）免审留痕。
            </div>

            <!-- Saved Server Bookmarks -->
            <div v-if="draftPrefs.savedServers.length > 0" class="hub-servers-strip">
              <span style="font-size: 11px; color: var(--text-muted)">历史服务器快切：</span>
              <div
                v-for="srv in draftPrefs.savedServers"
                :key="srv.id"
                class="hub-server-chip"
                :title="`${srv.serverUrl} (租户 ${srv.tenantId})`"
              >
                <button class="hub-chip-main" @click="selectSavedServer(srv)">
                  {{ srv.name }} · {{ srv.serverUrl.replace(/^https?:\/\//, '') }}
                </button>
                <button class="hub-chip-del" title="移除书签" @click="removeSavedServer(srv.id)">×</button>
              </div>
            </div>
          </div>

          <!-- Custom Governance Platform Plugins Header + Wizard -->
          <div class="hub-section-bar">
            <strong>已安装的外部系统接入插件（热加载 JSON Manifest）</strong>
            <button class="btn btn-sm btn-primary" @click="showNewPluginForm = !showNewPluginForm">
              {{ showNewPluginForm ? '收起新建表单' : '+ 新增指定系统接入插件' }}
            </button>
          </div>

          <div v-if="showNewPluginForm" class="hub-card hub-wizard">
            <div style="font-weight: 600; font-size: 12.5px; margin-bottom: 4px">
              通过插件接入指定服务器 / 外部审批系统（无需重新编译，自动写入 <code>plugins/&lt;id&gt;/pacer-plugin.json</code>）
            </div>
            <div class="hub-form-grid-2">
              <div>
                <label class="form-label">平台展示名称 <span style="color: var(--prod)">*</span></label>
                <input v-model="newPlugin.name" class="field" placeholder="如：公司研发变更平台 / 测试环境 Pacer" />
              </div>
              <div>
                <label class="form-label">接入协议类型</label>
                <select v-model="newPlugin.kind" class="field">
                  <option value="pacer">Pacer 服务端节点（完整登录/托管/审批流）</option>
                  <option value="http-webhook">自定义外部 HTTP 平台（通用 REST 登录/审核/提单）</option>
                </select>
              </div>
              <div>
                <label class="form-label">服务器地址 <span style="color: var(--prod)">*</span></label>
                <input v-model="newPlugin.serverUrl" class="field" style="font-family: var(--font-mono)" placeholder="https://ops.company.com" />
              </div>
              <div>
                <label class="form-label">插件标识 ID（留空自动生成）</label>
                <input v-model="newPlugin.id" class="field" style="font-family: var(--font-mono)" placeholder="acme-db-review" />
              </div>
            </div>

            <template v-if="newPlugin.kind === 'http-webhook'">
              <div class="hub-form-grid-3">
                <div>
                  <label class="form-label">登录接口路径</label>
                  <input v-model="newPlugin.loginPath" class="field mono-sm" />
                </div>
                <div>
                  <label class="form-label">SQL 校验接口路径</label>
                  <input v-model="newPlugin.auditPath" class="field mono-sm" />
                </div>
                <div>
                  <label class="form-label">提单审核接口路径</label>
                  <input v-model="newPlugin.submitPath" class="field mono-sm" />
                </div>
                <div>
                  <label class="form-label">非生产留痕接口路径</label>
                  <input v-model="newPlugin.recordChangePath" class="field mono-sm" />
                </div>
                <div>
                  <label class="form-label">工单进度查询路径</label>
                  <input v-model="newPlugin.listTicketsPath" class="field mono-sm" />
                </div>
                <div>
                  <label class="form-label">登录响应 Token 字段路径</label>
                  <input v-model="newPlugin.tokenJsonPath" class="field mono-sm" placeholder="data.token" />
                </div>
              </div>
            </template>

            <div class="hub-form-grid-2">
              <div>
                <label class="form-label">允许免审留痕的非生产环境</label>
                <input v-model="newPlugin.autoApproveEnvsText" class="field mono-sm" placeholder="DEV,SIT,UAT,TEST" />
              </div>
              <div>
                <label class="form-label">默认变更说明模板</label>
                <input v-model="newPlugin.defaultReasonTemplate" class="field" />
              </div>
            </div>

            <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; color: var(--text-secondary)">
              <input v-model="newPlugin.allowInsecureLanHttp" type="checkbox" />
              允许私有内网 IP 使用 HTTP（仅限 RFC1918 内网，公网强制 HTTPS）
            </label>

            <div style="display: flex; justify-content: flex-end; gap: 6px">
              <button class="btn btn-sm" @click="showNewPluginForm = false">取消</button>
              <button class="btn btn-sm btn-primary" :disabled="creatingPlugin" @click="handleCreateGovernancePlugin">
                {{ creatingPlugin ? '生成中...' : '生成并热加载插件' }}
              </button>
            </div>
          </div>

          <!-- Installed Governance Plugins -->
          <div v-if="governancePlugins.length === 0" class="hub-empty-tip">
            暂无自定义外部治理平台插件。点击上方「+ 新增指定系统接入插件」，可将公司内部其他发布系统或额外 Pacer 环境快速集成进客户端。
          </div>

          <div
            v-for="plg in governancePlugins"
            :key="plg.id"
            class="hub-card"
            :class="{ 'is-active-plugin': draftPrefs.activePluginId === plg.id && draftPrefs.pluginEnabled }"
          >
            <div class="hub-card-head">
              <div style="display: flex; align-items: center; gap: 7px; flex-wrap: wrap">
                <strong>{{ plg.name }}</strong>
                <span class="pill pill-neutral">
                  {{ plg.governanceProvider?.kind === 'pacer' ? 'Pacer 节点插件' : '外部 HTTP 平台' }}
                </span>
                <span v-if="customPluginConnected[plg.id]" class="pill pill-dev">已登录</span>
                <span v-if="draftPrefs.activePluginId === plg.id" class="pill" style="background: var(--accent-soft); color: var(--accent)">
                  当前活动通道
                </span>
              </div>
              <div style="display: flex; align-items: center; gap: 6px">
                <template v-if="plg.enabled && plg.governanceProvider?.kind === 'pacer'">
                  <button
                    class="btn btn-sm btn-primary"
                    @click="
                      emit('close');
                      emit('open-server-login', {
                        serverUrl: plg.governanceProvider.serverUrl,
                        tenantId: plg.governanceProvider.tenantId || '1',
                        allowInsecureLanHttp: Boolean(plg.governanceProvider.allowInsecureLanHttp),
                      });
                    "
                  >
                    连接此节点
                  </button>
                </template>
                <template v-else-if="plg.enabled && plg.governanceProvider?.kind === 'http-webhook'">
                  <button
                    v-if="!customPluginConnected[plg.id]"
                    class="btn btn-sm btn-primary"
                    @click="customLoginPluginId = customLoginPluginId === plg.id ? null : plg.id"
                  >
                    登录外部平台
                  </button>
                  <template v-else>
                    <button
                      v-if="draftPrefs.activePluginId !== plg.id"
                      class="btn btn-sm btn-primary"
                      @click="draftPrefs.activePluginId = plg.id; persistClientPrefs(`已切换审核通道至「${plg.name}」`)"
                    >
                      设为活动通道
                    </button>
                    <button class="btn btn-sm" @click="handleCustomPluginLogout(plg)">退出登录</button>
                  </template>
                </template>
                <button class="btn btn-sm" @click="emit('open-plugin-file', plg.manifestPath)">编辑 JSON</button>
                <button class="btn btn-sm" :disabled="togglingPluginId === plg.id" @click="handleTogglePlugin(plg)">
                  {{ plg.enabled ? '停用' : '启用' }}
                </button>
              </div>
            </div>
            <div class="hub-card-desc">
              {{ plg.description }} · 地址：<code>{{ plg.governanceProvider?.serverUrl }}</code>
            </div>

            <!-- Inline External Platform Login Form -->
            <div v-if="customLoginPluginId === plg.id" class="hub-inline-login">
              <input v-model="customLoginUser" class="field" style="flex: 1" placeholder="外部平台账号" />
              <input v-model="customLoginPass" type="password" class="field" style="flex: 1" placeholder="密码" @keyup.enter="handleCustomPluginLogin(plg)" />
              <button class="btn btn-sm btn-primary" :disabled="customLoginBusy" @click="handleCustomPluginLogin(plg)">
                {{ customLoginBusy ? '登录中...' : '登录并保存加密令牌' }}
              </button>
            </div>
          </div>

          <!-- Regular SQL Rule/Snippet Local Plugins -->
          <div v-if="regularPlugins.length > 0" style="margin-top: 4px">
            <div class="hub-section-bar">
              <strong>本地规范与模板扩展插件 ({{ regularPlugins.length }})</strong>
            </div>
            <div v-for="plg in regularPlugins" :key="plg.id" class="hub-card" style="margin-top: 6px">
              <div class="hub-card-head">
                <div>
                  <strong>{{ plg.name }}</strong>
                  <span class="pill pill-neutral" style="margin-left: 6px">v{{ plg.version || '1.0' }}</span>
                </div>
                <div style="display: flex; gap: 6px">
                  <button class="btn btn-sm" @click="emit('open-plugin-file', plg.manifestPath)">编辑 JSON</button>
                  <button class="btn btn-sm" :disabled="togglingPluginId === plg.id" @click="handleTogglePlugin(plg)">
                    {{ plg.enabled ? '停用' : '启用' }}
                  </button>
                </div>
              </div>
              <div class="hub-card-desc">
                {{ plg.description }}（SQL 模板 {{ plg.snippets.length }} 条 · 拦截规则 {{ plg.sqlRules.length }} 条）
              </div>
            </div>
          </div>
        </template>

        <!-- ==================== TAB 2: Non-Prod Auto-Approve & Defaults ==================== -->
        <template v-else-if="activeTab === 'policy'">
          <!-- Section A: Server Non-Prod Auto-Approve Policy -->
          <div class="hub-card">
            <div class="hub-card-head">
              <div>
                <strong>服务端策略：非生产环境（DEV / SIT / UAT / TEST）默认审核通过与留痕</strong>
                <div style="font-size: 11px; color: var(--text-muted); margin-top: 2px">
                  {{
                    session?.connected
                      ? canEditServerPolicy
                        ? '您具备管理员 / DBA 权限，可直接修改并全局生效。生产（PROD）由服务端硬锁定，永不允许免审。'
                        : '当前展示服务端下发的策略（仅管理员 / DBA 可修改）。'
                      : '登录 Pacer 服务端后可同步与配置服务端免审留痕策略。'
                  }}
                </div>
              </div>
              <span class="pill pill-prod">PROD 强制人工审批</span>
            </div>

            <div class="hub-env-checks">
              <span style="font-size: 11.5px; color: var(--text-secondary)">生效的非生产环境：</span>
              <label v-for="envName in ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL']" :key="envName" class="hub-env-chip">
                <input
                  type="checkbox"
                  :disabled="!canEditServerPolicy"
                  :checked="draftPolicy.autoApproveEnvs.includes(envName)"
                  @change="toggleNonProdEnv(envName, ($event.target as HTMLInputElement).checked)"
                />
                <span>{{ envName }}</span>
              </label>
            </div>

            <div class="hub-policy-toggles">
              <label class="hub-check-row">
                <input v-model="draftPolicy.autoApproveNonProdEnabled" type="checkbox" :disabled="!canEditServerPolicy" />
                <span><strong>全局非生产环境默认审核通过</strong>：所选非生产环境（如 SIT / UAT）提交审核时无需人工等待，默认通过</span>
              </label>
              <label class="hub-check-row">
                <input v-model="draftPolicy.recordOnlyMode" type="checkbox" :disabled="!canEditServerPolicy" />
                <span><strong>免审通过后仅留存修改记录</strong>：标记为「已执行 · 默认审核通过（留痕）」，不重复在服务端执行 SQL</span>
              </label>
              <label class="hub-check-row">
                <input v-model="draftPolicy.recordClientChangesEnabled" type="checkbox" :disabled="!canEditServerPolicy" />
                <span><strong>允许本地客户端直连非生产库上报修改记录</strong>：本地工具直接修改 SIT/UAT 库后自动归档审计链</span>
              </label>
              <label class="hub-check-row">
                <input v-model="draftPolicy.blockOnAuditError" type="checkbox" :disabled="!canEditServerPolicy" />
                <span><strong>命中阻断级 SQL 规范错误时仍拦截</strong>（如 DROP DATABASE / 无 WHERE 删全表）</span>
              </label>
            </div>

            <div v-if="canEditServerPolicy" style="display: flex; justify-content: flex-end; margin-top: 4px">
              <button class="btn btn-sm btn-primary" :disabled="savingPolicy" @click="handleSaveServerPolicy">
                {{ savingPolicy ? '保存中...' : '保存服务端非生产免审策略' }}
              </button>
            </div>
          </div>

          <!-- Section B: Local Client Execution & One-Click Submit Defaults -->
          <div class="hub-card">
            <div class="hub-card-head">
              <strong>本机客户端联动方式与「一键提审」默认填充设置</strong>
            </div>

            <div class="hub-radio-list">
              <label class="hub-radio-item" :class="{ active: draftPrefs.directAuditMode === 'off' }">
                <input v-model="draftPrefs.directAuditMode" type="radio" value="off" />
                <div>
                  <div style="font-weight: 600">纯独立直连执行（不自动上报）</div>
                  <div class="hub-radio-sub">本地直连数据源执行 SQL 时不自动发往服务端；你仍可随时点击工具栏「校验 SQL」或「⚡ 一键提审」。</div>
                </div>
              </label>
              <label class="hub-radio-item" :class="{ active: draftPrefs.directAuditMode === 'audit_and_record_non_prod' }">
                <input v-model="draftPrefs.directAuditMode" type="radio" value="audit_and_record_non_prod" />
                <div>
                  <div style="font-weight: 600">非生产测试库（DEV / SIT / UAT / TEST）自动留存修改记录（推荐）</div>
                  <div class="hub-radio-sub">本地直连在 SIT / UAT / DEV / TEST 执行写 SQL 后，自动在后台向服务端留存一条「默认审核通过 · 变更留痕」档案，零打扰开发调试。</div>
                </div>
              </label>
              <label class="hub-radio-item" :class="{ active: draftPrefs.directAuditMode === 'enforce_prod_ticket' }">
                <input v-model="draftPrefs.directAuditMode" type="radio" value="enforce_prod_ticket" />
                <div>
                  <div style="font-weight: 600">全治理模式（非生产自动留痕 + 本地生产库写操作转一键工单）</div>
                  <div class="hub-radio-sub">在非生产库自动留痕的基础上，对已关联服务端实例的本地 PROD 连接自动拦截写操作并弹出预填好默认内容的审核工单。</div>
                </div>
              </label>
            </div>

            <label class="hub-check-row" style="margin-top: 6px">
              <input v-model="draftPrefs.oneClickSkipModalNonProd" type="checkbox" />
              <span><strong>非生产环境一键直通提交</strong>：在 DEV / SIT / UAT / TEST 点击「⚡ 一键提审」时，携带自动生成的默认内容直接提交/留痕（跳过确认弹窗）</span>
            </label>

            <div style="margin-top: 6px">
              <label class="form-label">一键提单默认变更说明模板（支持变量：<code>{env}</code> <code>{op}</code> <code>{tables}</code> <code>{count}</code> <code>{db}</code>）</label>
              <input v-model="draftPrefs.defaultReasonTemplate" class="field" />
              <div style="font-size: 11px; color: var(--text-muted); margin-top: 4px">
                自动填充预览：<strong style="color: var(--text-primary)">{{ reasonPreview }}</strong>
              </div>
            </div>

            <div style="display: flex; justify-content: flex-end; margin-top: 6px">
              <button class="btn btn-sm btn-primary" :disabled="savingPrefs" @click="persistClientPrefs('客户端联动与一键提单默认配置已保存')">
                {{ savingPrefs ? '保存中...' : '保存客户端配置' }}
              </button>
            </div>
          </div>
        </template>

        <!-- ==================== TAB 3: Local Direct <-> Server Bindings ==================== -->
        <template v-else>
          <div class="hub-section-bar">
            <div>
              <strong>将本地直连数据源关联到服务端实例</strong>
              <div style="font-size: 11.5px; color: var(--text-secondary); margin-top: 2px">
                关联后，即使你使用本地直连连接写 SQL，点击「⚡ 一键提审」也会自动选中对应服务端实例并执行 Dry-Run 影响行数预检与审批流预览。
              </div>
            </div>
            <button
              class="btn btn-sm btn-primary"
              :disabled="managedConnections.length === 0 || directConnections.length === 0"
              @click="autoMatchBindings"
            >
              自动指纹匹配关联
            </button>
          </div>

          <div v-if="directConnections.length === 0" class="hub-empty-tip">
            当前工作区暂无本地直连数据源（全部为平台托管连接）。
          </div>

          <div v-else class="hub-bind-table-wrap">
            <table class="designer-table">
              <thead>
                <tr>
                  <th>本地直连数据源</th>
                  <th style="width: 84px">环境</th>
                  <th>连接目标</th>
                  <th style="width: 240px">关联到服务端审核实例</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="loc in directConnections" :key="loc.id">
                  <td><strong>{{ loc.name }}</strong></td>
                  <td>
                    <span class="pill" :class="getEnvPillClass(loc.env)">{{ loc.env }}</span>
                  </td>
                  <td style="font-family: var(--font-mono); font-size: 11px; color: var(--text-secondary)">
                    {{ directSummary(loc) }}
                  </td>
                  <td>
                    <select
                      class="field"
                      style="height: 27px; font-size: 11.5px"
                      :value="draftPrefs.localInstanceBindings[loc.id] ?? ''"
                      @change="setLocalBinding(loc.id, ($event.target as HTMLSelectElement).value)"
                    >
                      <option value="">不绑定（非生产仍可直接校验与留痕）</option>
                      <option
                        v-for="m in managedConnections"
                        :key="m.id"
                        :value="getPacerManagedInfo(m)?.instanceId ?? ''"
                      >
                        {{ m.name }} [{{ m.env }}]
                      </option>
                    </select>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.hub-modal {
  width: min(880px, 95vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}
.hub-tabbar {
  display: flex;
  gap: 6px;
  padding: 8px 16px 0;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
}
.hub-tab {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 7px 12px;
  font-size: 12px;
  cursor: pointer;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
}
.hub-tab.active {
  color: var(--accent);
  border-bottom-color: var(--accent);
  font-weight: 600;
}
.hub-body {
  display: flex;
  flex-direction: column;
  gap: 11px;
  overflow-y: auto;
  padding: 14px 16px 16px;
}
.hub-card {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.hub-card.is-active-plugin {
  border-color: var(--accent);
  background: var(--bg-elevated);
}
.hub-master-card {
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  background: var(--bg-elevated);
}
.hub-switch-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  padding: 6px 11px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.hub-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.hub-card-desc {
  font-size: 11.5px;
  color: var(--text-secondary);
  line-height: 1.5;
}
.hub-servers-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding-top: 6px;
  border-top: 1px solid var(--border-subtle);
}
.hub-server-chip {
  display: inline-flex;
  align-items: center;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  overflow: hidden;
  font-size: 11px;
}
.hub-chip-main {
  border: none;
  background: transparent;
  color: var(--text-primary);
  padding: 3px 8px;
  cursor: pointer;
  font-size: 11px;
}
.hub-chip-main:hover {
  color: var(--accent);
}
.hub-chip-del {
  border: none;
  border-left: 1px solid var(--border-subtle);
  background: transparent;
  color: var(--text-muted);
  padding: 3px 6px;
  cursor: pointer;
}
.hub-chip-del:hover {
  color: var(--prod);
}
.hub-section-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12.5px;
}
.hub-wizard {
  background: var(--bg-elevated);
  border-color: var(--accent);
}
.hub-form-grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 9px;
}
.hub-form-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}
.mono-sm {
  font-family: var(--font-mono);
  font-size: 11.5px;
}
.hub-inline-login {
  display: flex;
  gap: 8px;
  align-items: center;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.hub-empty-tip {
  padding: 18px 14px;
  border-radius: 9px;
  border: 1px dashed var(--border);
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
}
.hub-env-checks {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.hub-env-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
}
.hub-policy-toggles {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding-top: 4px;
}
.hub-check-row {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 12px;
  line-height: 1.45;
  cursor: pointer;
}
.hub-radio-list {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.hub-radio-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 11px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  font-size: 12px;
  cursor: pointer;
}
.hub-radio-item.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.hub-radio-sub {
  font-size: 11px;
  color: var(--text-secondary);
  margin-top: 2px;
}
.hub-bind-table-wrap {
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: auto;
  max-height: 360px;
}
</style>
