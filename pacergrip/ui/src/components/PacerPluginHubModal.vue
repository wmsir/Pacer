<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  deleteLocalPlugin,
  getPacerManagedInfo,
  isPacerManagedProfile,
  isThirdPartyGovernancePlugin,
  pacerCustomPluginInvoke,
  pacerSaveClientPrefs,
  pacerUpdateNonProdPolicy,
  parsePacerError,
  saveGovernancePlugin,
  toggleLocalPlugin,
  type ConnectionProfile,
  type DirectConfig,
  type GovernanceAuthType,
  type GovernanceResponseMapping,
  type LocalPluginManifest,
  type NonProdGovernancePolicyDto,
  type PacerClientPrefsDto,
  type PacerSessionDto,
  type SavedGovernanceServer,
} from '../api/ipc';
import { buildSmartTicketDefaults, getEnvPillClass } from '../utils/pacerDefaults';
import {
  findGovernancePreset,
  getAuthTypeLabel,
  getExtraFieldSpecsForProvider,
  getPresetBadgeLabel,
  GOVERNANCE_PRESETS,
  type GovernancePresetId,
} from '../utils/governancePresets';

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
  (e: 'custom-session-changed'): void;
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

// Third-party governance plugin visual creator / editor wizard
const showPluginForm = ref(false);
const editingPluginId = ref<string | null>(null);
const creatingPlugin = ref(false);
const showAdvancedJson = ref(false);
const selectedPresetId = ref<GovernancePresetId>('archery');

const pluginForm = reactive({
  id: '',
  name: '',
  description: '',
  kind: 'http-webhook' as 'pacer' | 'http-webhook',
  preset: 'archery' as GovernancePresetId,
  serverUrl: '',
  webConsoleUrl: '',
  tenantId: '',
  allowInsecureLanHttp: false,
  authType: 'login-token' as GovernanceAuthType,
  authHeaderName: 'Authorization',
  authScheme: 'Bearer',
  tokenJsonPath: 'access',
  refreshTokenJsonPath: 'refresh',
  loginPath: '/api/auth/token/',
  loginMethod: 'POST',
  refreshPath: '/api/auth/token/refresh/',
  instancesPath: '/api/v1/instance/?limit=200',
  groupsPath: '/api/v1/group/?limit=200',
  auditPath: '/api/v1/workflow/sqlcheck/',
  auditMethod: 'POST',
  submitPath: '/api/v1/workflow/',
  submitMethod: 'POST',
  submitContentType: 'json' as 'json' | 'form',
  recordChangePath: '',
  listTicketsPath: '/api/v1/workflow/?limit=50',
  listTicketsMethod: 'GET',
  ticketDetailPath: '/api/v1/workflow/{{ticketId}}/',
  defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
  autoApproveEnvsText: 'DEV,SIT,UAT,TEST',
  autoRecordNonProdDirect: false,
  // Dynamic default fields bound to preset extra controls
  defaultFields: {} as Record<string, unknown>,
  preservedConnectionBindings: {} as Record<string, Record<string, unknown>>,
  // Advanced declarative JSON templates & mappings
  loginBodyTemplateText: '',
  refreshBodyTemplateText: '',
  auditBodyTemplateText: '',
  submitBodyTemplateText: '',
  extraHeadersText: '{}',
  ticketIdPath: 'workflow_id',
  ticketUrlTemplate: '{{serverUrl}}/detail/{{ticketId}}/',
  listItemsPath: 'results',
  auditViolationsPath: 'rows',
  successCodePath: '',
  successCodeValuesText: '',
  responseMappingExtra: {} as GovernanceResponseMapping,
});

// Import JSON panel, delete confirmation, live request preview & Tab 3 third-party binding selector
const showImportPanel = ref(false);
const importJsonText = ref('');
const importingPlugin = ref(false);
const confirmDeletePluginId = ref<string | null>(null);
const deletingPluginId = ref<string | null>(null);
const previewByPlugin = reactive<Record<string, Record<string, unknown> | null>>({});
const previewingPluginId = ref<string | null>(null);
const bindingTargetPluginId = ref<string>('__PACER__');
const loadingBindingMeta = ref(false);

// Inline login / credential entry + probe state for third-party plugins
interface CustomPluginSessionInfo {
  connected: boolean;
  authType: string;
  username?: string | null;
}

const customLoginPluginId = ref<string | null>(null);
const customLoginUser = ref('');
const customLoginPass = ref('');
const customLoginToken = ref('');
const customLoginBusy = ref(false);
const probingPluginId = ref<string | null>(null);
const probeBannerByPlugin = reactive<Record<string, { ok: boolean; text: string }>>({});
const customPluginSession = reactive<Record<string, CustomPluginSessionInfo>>({});
const remoteInstancesByPlugin = reactive<
  Record<string, Array<{ id: string; name: string; dbType?: string; host?: string | null; port?: string | null }>>
>({});
const remoteGroupsByPlugin = reactive<Record<string, Array<{ id: string; name: string }>>>({});

const thirdPartyPlugins = computed(() =>
  governancePlugins.value.filter((p) => isThirdPartyGovernancePlugin(p)),
);

const selectedBindingPlugin = computed(() => {
  if (bindingTargetPluginId.value === '__PACER__') return null;
  return thirdPartyPlugins.value.find((p) => p.id === bindingTargetPluginId.value) ?? null;
});

const selectedPresetDef = computed(
  () => findGovernancePreset(selectedPresetId.value) ?? GOVERNANCE_PRESETS[0],
);

const activeFormExtraSpecs = computed(() => {
  const preset = findGovernancePreset(pluginForm.preset);
  return preset?.extraFieldSpecs ?? [];
});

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

function prettyJson(val: unknown): string {
  if (!val || (typeof val === 'object' && Object.keys(val as Record<string, unknown>).length === 0)) {
    return '';
  }
  try {
    return JSON.stringify(val, null, 2);
  } catch {
    return '';
  }
}

function applyPresetToForm(presetId: GovernancePresetId, preserveIdentity = false) {
  const preset = findGovernancePreset(presetId);
  if (!preset) return;
  selectedPresetId.value = presetId;
  pluginForm.preset = presetId;
  pluginForm.kind = preset.kind;
  if (!preserveIdentity) {
    pluginForm.id = preset.defaultId;
    pluginForm.name = preset.defaultDisplayName;
    pluginForm.description = preset.shortDesc;
    pluginForm.serverUrl = '';
  }
  pluginForm.webConsoleUrl = '';
  pluginForm.tenantId = preset.kind === 'pacer' ? '1' : '';
  pluginForm.authType = preset.authType;
  pluginForm.authHeaderName = preset.authHeaderName;
  pluginForm.authScheme = preset.authScheme;
  pluginForm.tokenJsonPath = preset.tokenJsonPath;
  pluginForm.refreshTokenJsonPath = preset.refreshTokenJsonPath ?? '';
  pluginForm.loginPath = preset.loginPath;
  pluginForm.loginMethod = preset.loginMethod || 'POST';
  pluginForm.refreshPath = preset.refreshPath || '';
  pluginForm.instancesPath = preset.instancesPath || '';
  pluginForm.groupsPath = preset.groupsPath || '';
  pluginForm.auditPath = preset.auditPath;
  pluginForm.auditMethod = preset.auditMethod || 'POST';
  pluginForm.submitPath = preset.submitPath;
  pluginForm.submitMethod = preset.submitMethod || 'POST';
  pluginForm.submitContentType = preset.submitContentType || 'json';
  pluginForm.recordChangePath = preset.recordChangePath || '';
  pluginForm.listTicketsPath = preset.listTicketsPath;
  pluginForm.listTicketsMethod = preset.listTicketsMethod || 'GET';
  pluginForm.ticketDetailPath = preset.ticketDetailPath || '';
  pluginForm.defaultFields = { ...preset.defaultFields };
  if (!preserveIdentity) {
    pluginForm.preservedConnectionBindings = {};
  }
  pluginForm.loginBodyTemplateText = prettyJson(preset.loginBodyTemplate);
  pluginForm.refreshBodyTemplateText = prettyJson(preset.refreshBodyTemplate);
  pluginForm.auditBodyTemplateText = prettyJson(preset.auditBodyTemplate);
  pluginForm.submitBodyTemplateText = prettyJson(preset.submitBodyTemplate);
  pluginForm.extraHeadersText = '{}';
  pluginForm.ticketIdPath = preset.responseMapping.ticketIdPath || '';
  pluginForm.ticketUrlTemplate = preset.responseMapping.ticketUrlTemplate || '';
  pluginForm.listItemsPath = preset.responseMapping.listItemsPath || '';
  pluginForm.auditViolationsPath = preset.responseMapping.auditViolationsPath || '';
  pluginForm.successCodePath = preset.responseMapping.successCodePath || '';
  pluginForm.successCodeValuesText = (preset.responseMapping.successCodeValues ?? []).join(',');
  pluginForm.responseMappingExtra = { ...preset.responseMapping };
}

function openCreatePluginWizard(presetId: GovernancePresetId = 'archery') {
  editingPluginId.value = null;
  showAdvancedJson.value = false;
  applyPresetToForm(presetId, false);
  showPluginForm.value = true;
}

function openEditPluginWizard(plg: LocalPluginManifest) {
  const gp = plg.governanceProvider;
  if (!gp) return;
  editingPluginId.value = plg.id;
  showAdvancedJson.value = false;
  const presetId = (
    gp.preset && findGovernancePreset(gp.preset)
      ? gp.preset
      : gp.kind === 'pacer'
        ? 'pacer'
        : 'custom-http'
  ) as GovernancePresetId;
  selectedPresetId.value = presetId;
  pluginForm.id = plg.id;
  pluginForm.name = plg.name;
  pluginForm.description = plg.description;
  pluginForm.kind = gp.kind === 'pacer' ? 'pacer' : 'http-webhook';
  pluginForm.preset = presetId;
  pluginForm.serverUrl = gp.serverUrl || '';
  pluginForm.webConsoleUrl = gp.webConsoleUrl || '';
  pluginForm.tenantId = gp.tenantId || '';
  pluginForm.allowInsecureLanHttp = Boolean(gp.allowInsecureLanHttp);
  pluginForm.authType = ((gp.authType || 'login-token') as GovernanceAuthType);
  pluginForm.authHeaderName = gp.authHeaderName || 'Authorization';
  pluginForm.authScheme = gp.authScheme ?? 'Bearer';
  pluginForm.tokenJsonPath = gp.tokenJsonPath || 'data.token';
  pluginForm.refreshTokenJsonPath = gp.refreshTokenJsonPath || '';
  pluginForm.loginPath = gp.loginPath || '';
  pluginForm.loginMethod = gp.loginMethod || 'POST';
  pluginForm.refreshPath = gp.refreshPath || '';
  pluginForm.instancesPath = gp.instancesPath || '';
  pluginForm.groupsPath = gp.groupsPath || '';
  pluginForm.auditPath = gp.auditPath || '';
  pluginForm.auditMethod = gp.auditMethod || 'POST';
  pluginForm.submitPath = gp.submitPath || '';
  pluginForm.submitMethod = gp.submitMethod || 'POST';
  pluginForm.submitContentType = gp.submitContentType === 'form' ? 'form' : 'json';
  pluginForm.recordChangePath = gp.recordChangePath || '';
  pluginForm.listTicketsPath = gp.listTicketsPath || '';
  pluginForm.listTicketsMethod = gp.listTicketsMethod || 'GET';
  pluginForm.ticketDetailPath = gp.ticketDetailPath || '';
  pluginForm.defaultReasonTemplate =
    gp.defaultReasonTemplate || '[{env}][{op}] 变更 {tables}（{count} 条语句）';
  pluginForm.autoApproveEnvsText = (gp.autoApproveEnvs ?? ['DEV', 'SIT', 'UAT', 'TEST']).join(',');
  pluginForm.autoRecordNonProdDirect = Boolean(gp.autoRecordNonProdDirect);
  pluginForm.defaultFields = { ...(gp.defaultFields ?? {}) };
  pluginForm.preservedConnectionBindings = { ...(gp.connectionBindings ?? {}) };
  pluginForm.loginBodyTemplateText = prettyJson(gp.loginBodyTemplate);
  pluginForm.refreshBodyTemplateText = prettyJson(gp.refreshBodyTemplate);
  pluginForm.auditBodyTemplateText = prettyJson(gp.auditBodyTemplate);
  pluginForm.submitBodyTemplateText = prettyJson(gp.submitBodyTemplate);
  pluginForm.extraHeadersText = prettyJson(gp.extraHeaders) || '{}';
  const rm = gp.responseMapping ?? {};
  pluginForm.ticketIdPath = rm.ticketIdPath || '';
  pluginForm.ticketUrlTemplate = rm.ticketUrlTemplate || '';
  pluginForm.listItemsPath = rm.listItemsPath || '';
  pluginForm.auditViolationsPath = rm.auditViolationsPath || '';
  pluginForm.successCodePath = rm.successCodePath || '';
  pluginForm.successCodeValuesText = (rm.successCodeValues ?? []).join(',');
  pluginForm.responseMappingExtra = { ...rm };
  showPluginForm.value = true;
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    syncFromProps();
    if (
      props.clientPrefs.activePluginId &&
      thirdPartyPlugins.value.some((p) => p.id === props.clientPrefs.activePluginId)
    ) {
      bindingTargetPluginId.value = props.clientPrefs.activePluginId;
    } else if (!props.session?.connected && thirdPartyPlugins.value.length > 0) {
      bindingTargetPluginId.value = thirdPartyPlugins.value[0].id;
    } else {
      bindingTargetPluginId.value = '__PACER__';
    }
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
    if (isThirdPartyGovernancePlugin(plg)) {
      try {
        const res = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'session' });
        customPluginSession[plg.id] = {
          connected: Boolean(res.connected),
          authType: String(res.authType ?? plg.governanceProvider?.authType ?? 'login-token'),
          username: res.username ? String(res.username) : null,
        };
      } catch {
        customPluginSession[plg.id] = {
          connected: false,
          authType: String(plg.governanceProvider?.authType ?? 'login-token'),
          username: null,
        };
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
      defaultReasonTemplate:
        draftPrefs.defaultReasonTemplate.trim() || '[{env}][{op}] 变更 {tables}（{count} 条语句）',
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
    if (plg.enabled && draftPrefs.activePluginId === plg.id) {
      draftPrefs.activePluginId = null;
      await persistClientPrefs();
    }
    emit('notify', `插件「${plg.name}」已${!plg.enabled ? '启用' : '停用'}`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  } finally {
    togglingPluginId.value = null;
  }
}

function parseOptionalJsonObject(text: string, fieldLabel: string): Record<string, unknown> | null {
  const trimmed = text.trim();
  if (!trimmed) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch (err) {
    throw new Error(`${fieldLabel} JSON 格式无效：${String(err)}`);
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error(`${fieldLabel} 必须是 JSON 对象（{ ... }）`);
  }
  return parsed as Record<string, unknown>;
}

async function handleSaveGovernancePlugin() {
  if (!pluginForm.name.trim() || !pluginForm.serverUrl.trim()) {
    emit('notify', '请填写平台名称与目标服务器地址', 'warn');
    return;
  }
  creatingPlugin.value = true;
  try {
    const envs = pluginForm.autoApproveEnvsText
      .split(/[\s,，]+/)
      .map((s) => s.trim().toUpperCase())
      .filter((s) => ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL'].includes(s));

    let loginBodyTemplate: Record<string, unknown> | null = null;
    let refreshBodyTemplate: Record<string, unknown> | null = null;
    let auditBodyTemplate: Record<string, unknown> | null = null;
    let submitBodyTemplate: Record<string, unknown> | null = null;
    let extraHeaders: Record<string, string> = {};

    if (pluginForm.kind === 'http-webhook') {
      loginBodyTemplate = parseOptionalJsonObject(pluginForm.loginBodyTemplateText, '登录请求体模板');
      refreshBodyTemplate = parseOptionalJsonObject(pluginForm.refreshBodyTemplateText, '刷新令牌请求体模板');
      auditBodyTemplate = parseOptionalJsonObject(pluginForm.auditBodyTemplateText, 'SQL 校验请求体模板');
      submitBodyTemplate = parseOptionalJsonObject(pluginForm.submitBodyTemplateText, '提单提交请求体模板');
      const rawHeaders = parseOptionalJsonObject(pluginForm.extraHeadersText, '附加 HTTP 请求头');
      if (rawHeaders) {
        for (const [k, v] of Object.entries(rawHeaders)) {
          if (k.trim() && v !== undefined && v !== null) {
            extraHeaders[k.trim()] = String(v);
          }
        }
      }
    }

    const successVals = pluginForm.successCodeValuesText
      .split(/[\s,，]+/)
      .map((s) => s.trim())
      .filter(Boolean);

    const responseMapping: GovernanceResponseMapping = {
      ...pluginForm.responseMappingExtra,
      ticketIdPath: pluginForm.ticketIdPath.trim() || null,
      ticketUrlTemplate: pluginForm.ticketUrlTemplate.trim() || null,
      listItemsPath: pluginForm.listItemsPath.trim() || null,
      auditViolationsPath: pluginForm.auditViolationsPath.trim() || null,
      successCodePath: pluginForm.successCodePath.trim() || null,
      successCodeValues: successVals,
    };

    // Normalize numeric defaultFields cleanly so Archery groupId/instanceId stay numbers
    const cleanDefaultFields: Record<string, unknown> = {};
    const specMap = new Map(activeFormExtraSpecs.value.map((s) => [s.key, s]));
    for (const [k, v] of Object.entries(pluginForm.defaultFields)) {
      const spec = specMap.get(k);
      if (spec?.type === 'number' || (spec?.type === 'select' && typeof spec.options?.[0]?.value === 'number')) {
        const n = Number(v);
        if (v !== '' && v !== null && v !== undefined && Number.isFinite(n)) {
          cleanDefaultFields[k] = n;
        }
      } else if (spec?.type === 'boolean') {
        cleanDefaultFields[k] = Boolean(v);
      } else if (v !== undefined && v !== null) {
        cleanDefaultFields[k] = v;
      }
    }

    const manifest = {
      id: (editingPluginId.value || pluginForm.id.trim() || pluginForm.name.trim()),
      name: pluginForm.name.trim(),
      version: '1.0.0',
      author: 'Workspace Plugin',
      description:
        pluginForm.description.trim() ||
        `${getPresetBadgeLabel({ kind: pluginForm.kind, preset: pluginForm.preset, displayName: pluginForm.name, serverUrl: pluginForm.serverUrl })} (${pluginForm.serverUrl.trim()})`,
      enabled: true,
      snippets: [],
      sqlRules: [],
      governanceProvider: {
        kind: pluginForm.kind,
        preset: pluginForm.preset,
        displayName: pluginForm.name.trim(),
        serverUrl: pluginForm.serverUrl.trim(),
        webConsoleUrl: pluginForm.webConsoleUrl.trim() || null,
        tenantId: pluginForm.tenantId.trim() || null,
        allowInsecureLanHttp: pluginForm.allowInsecureLanHttp,
        authType: pluginForm.authType,
        loginPath: pluginForm.loginPath.trim() || null,
        loginMethod: pluginForm.loginMethod.trim() || 'POST',
        refreshPath: pluginForm.refreshPath.trim() || null,
        instancesPath: pluginForm.instancesPath.trim() || null,
        groupsPath: pluginForm.groupsPath.trim() || null,
        auditPath: pluginForm.auditPath.trim() || null,
        auditMethod: pluginForm.auditMethod.trim() || 'POST',
        submitPath: pluginForm.submitPath.trim() || null,
        submitMethod: pluginForm.submitMethod.trim() || 'POST',
        submitContentType: pluginForm.submitContentType,
        recordChangePath: pluginForm.recordChangePath.trim() || null,
        listTicketsPath: pluginForm.listTicketsPath.trim() || null,
        listTicketsMethod: pluginForm.listTicketsMethod.trim() || 'GET',
        ticketDetailPath: pluginForm.ticketDetailPath.trim() || null,
        authHeaderName: pluginForm.authHeaderName.trim() || 'Authorization',
        authScheme: pluginForm.authScheme.trim(),
        tokenJsonPath: pluginForm.tokenJsonPath.trim() || 'data.token',
        refreshTokenJsonPath: pluginForm.refreshTokenJsonPath.trim() || null,
        extraHeaders,
        loginBodyTemplate,
        refreshBodyTemplate,
        auditBodyTemplate,
        submitBodyTemplate,
        defaultFields: cleanDefaultFields,
        connectionBindings: pluginForm.preservedConnectionBindings,
        responseMapping: pluginForm.kind === 'http-webhook' ? responseMapping : null,
        defaultReasonTemplate: pluginForm.defaultReasonTemplate.trim() || null,
        autoApproveEnvs: envs.length > 0 ? envs : ['DEV', 'SIT', 'UAT', 'TEST'],
        autoRecordNonProdDirect: pluginForm.autoRecordNonProdDirect,
      },
    };
    const nextList = await saveGovernancePlugin(manifest);
    emit('plugins-updated', nextList);
    const savedItem = nextList.find((p) => p.name === manifest.name && p.governanceProvider?.serverUrl === manifest.governanceProvider.serverUrl);
    showPluginForm.value = false;
    editingPluginId.value = null;
    await refreshCustomPluginSessions();
    emit('custom-session-changed');
    if (savedItem && pluginForm.kind === 'http-webhook' && pluginForm.authType === 'none') {
      draftPrefs.activePluginId = savedItem.id;
      await persistClientPrefs(`已保存第三方审核插件「${savedItem.name}」并切换为当前审核通道（无需登录即可提交）`);
    } else {
      emit('notify', `第三方治理插件「${manifest.name}」已保存并热加载，可立即登录或测试连通！`, 'info');
    }
  } catch (err) {
    emit('notify', String(err), 'error');
  } finally {
    creatingPlugin.value = false;
  }
}

function toggleInlineLogin(plg: LocalPluginManifest) {
  if (customLoginPluginId.value === plg.id) {
    customLoginPluginId.value = null;
    return;
  }
  customLoginPluginId.value = plg.id;
  customLoginUser.value = customPluginSession[plg.id]?.username || '';
  customLoginPass.value = '';
  customLoginToken.value = '';
}

async function handleCustomPluginLogin(plg: LocalPluginManifest) {
  const authType = (plg.governanceProvider?.authType || 'login-token').toLowerCase();
  if (authType === 'static-token' || authType === 'api-key') {
    if (!customLoginToken.value.trim()) {
      emit('notify', '请填写有效的访问令牌 / API Key', 'warn');
      return;
    }
  } else if (authType === 'login-token' || authType === 'basic') {
    if (!customLoginUser.value.trim() || !customLoginPass.value) {
      emit('notify', '请输入账号和密码', 'warn');
      return;
    }
  }

  customLoginBusy.value = true;
  try {
    const payload: Record<string, unknown> =
      authType === 'static-token' || authType === 'api-key'
        ? {
            token: customLoginToken.value.trim(),
            apiKey: customLoginToken.value.trim(),
            username: customLoginUser.value.trim() || undefined,
          }
        : {
            username: customLoginUser.value.trim(),
            account: customLoginUser.value.trim(),
            email: customLoginUser.value.trim(),
            password: customLoginPass.value,
          };

    await pacerCustomPluginInvoke({
      pluginId: plg.id,
      action: 'login',
      payload,
    });
    customPluginSession[plg.id] = {
      connected: true,
      authType,
      username: customLoginUser.value.trim() || null,
    };
    customLoginPluginId.value = null;
    customLoginPass.value = '';
    customLoginToken.value = '';
    draftPrefs.activePluginId = plg.id;
    await persistClientPrefs(`已连接第三方平台「${plg.name}」并设为当前默认提审通道`);
    emit('custom-session-changed');
    // Proactively discover remote instances & groups (e.g. Archery / SQLE)
    void probeAndDiscoverPlugin(plg, true);
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    customLoginBusy.value = false;
  }
}

async function probeAndDiscoverPlugin(plg: LocalPluginManifest, silent = false) {
  probingPluginId.value = plg.id;
  try {
    const probeRes = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'probe' });
    const parts: string[] = [String(probeRes.message || '连通成功')];

    if (plg.governanceProvider?.instancesPath) {
      try {
        const instRes = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'list_instances' });
        const list = Array.isArray(instRes.instances)
          ? (instRes.instances as Array<{ id: string; name: string; dbType?: string }>)
          : [];
        remoteInstancesByPlugin[plg.id] = list;
        if (list.length > 0 && !parts[0].includes('实例')) {
          parts.push(`实例 ${list.length} 个`);
        }
      } catch {
        // Non-fatal if endpoint differs on custom server
      }
    }
    if (plg.governanceProvider?.groupsPath) {
      try {
        const grpRes = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'list_groups' });
        const list = Array.isArray(grpRes.groups)
          ? (grpRes.groups as Array<{ id: string; name: string }>)
          : [];
        remoteGroupsByPlugin[plg.id] = list;
        if (list.length > 0) {
          parts.push(`资源组 ${list.length} 个`);
        }
      } catch {
        // Non-fatal
      }
    }
    probeBannerByPlugin[plg.id] = { ok: true, text: parts.join(' · ') };
    if (!silent) {
      emit('notify', `${plg.name}：${parts.join(' · ')}`, 'info');
    }
  } catch (err) {
    const msg = parsePacerError(err).message;
    probeBannerByPlugin[plg.id] = { ok: false, text: msg };
    if (!silent) {
      emit('notify', `${plg.name} 连通测试失败：${msg}`, 'error');
    }
  } finally {
    probingPluginId.value = null;
  }
}

async function applyDiscoveredDefault(
  plg: LocalPluginManifest,
  patch: Record<string, unknown>,
  label: string,
) {
  if (!plg.governanceProvider) return;
  const updatedManifest = {
    ...plg,
    governanceProvider: {
      ...plg.governanceProvider,
      defaultFields: {
        ...(plg.governanceProvider.defaultFields ?? {}),
        ...patch,
      },
    },
  };
  try {
    const nextList = await saveGovernancePlugin(updatedManifest);
    emit('plugins-updated', nextList);
    emit('notify', `已将「${plg.name}」默认提交参数更新为：${label}`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  }
}

async function handleCustomPluginLogout(plg: LocalPluginManifest) {
  try {
    await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'logout' });
    const authType = (plg.governanceProvider?.authType || 'login-token').toLowerCase();
    customPluginSession[plg.id] = {
      connected: authType === 'none',
      authType,
      username: null,
    };
    if (draftPrefs.activePluginId === plg.id) {
      draftPrefs.activePluginId = null;
      await persistClientPrefs();
    }
    emit('custom-session-changed');
    emit('notify', `已清除第三方平台「${plg.name}」本地加密凭据`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  }
}

function isPluginReady(plg: LocalPluginManifest): boolean {
  if (!plg.enabled || !plg.governanceProvider) return false;
  if ((plg.governanceProvider.authType || '').toLowerCase() === 'none') return true;
  return Boolean(customPluginSession[plg.id]?.connected);
}

async function handleDeletePlugin(plg: LocalPluginManifest) {
  deletingPluginId.value = plg.id;
  try {
    const nextList = await deleteLocalPlugin(plg.id);
    emit('plugins-updated', nextList);
    confirmDeletePluginId.value = null;
    delete customPluginSession[plg.id];
    delete probeBannerByPlugin[plg.id];
    delete previewByPlugin[plg.id];
    if (draftPrefs.activePluginId === plg.id) {
      draftPrefs.activePluginId = null;
      await persistClientPrefs();
    }
    emit('custom-session-changed');
    emit('notify', `已删除插件「${plg.name}」并彻底清除本机加密凭据`, 'info');
  } catch (err) {
    emit('notify', String(err), 'error');
  } finally {
    deletingPluginId.value = null;
  }
}

async function handleExportPluginJson(plg: LocalPluginManifest) {
  const sanitized = {
    id: plg.id,
    name: plg.name,
    version: plg.version || '1.0.0',
    author: plg.author || 'Team Config',
    description: plg.description,
    enabled: true,
    snippets: plg.snippets ?? [],
    sqlRules: plg.sqlRules ?? [],
    governanceProvider: plg.governanceProvider
      ? {
          ...plg.governanceProvider,
          connectionBindings: {},
        }
      : null,
  };
  try {
    await navigator.clipboard.writeText(JSON.stringify(sanitized, null, 2));
    emit('notify', `已复制「${plg.name}」脱敏配置 JSON（不含任何账号密码与令牌），可直接分享给团队成员导入`, 'info');
  } catch (err) {
    emit('notify', `复制失败: ${String(err)}`, 'error');
  }
}

async function handleImportPluginJson() {
  const raw = importJsonText.value.trim();
  if (!raw) {
    emit('notify', '请粘贴团队分享的 pacer-plugin.json 配置内容', 'warn');
    return;
  }
  importingPlugin.value = true;
  try {
    const parsed = JSON.parse(raw) as Partial<LocalPluginManifest>;
    if (!parsed || typeof parsed !== 'object' || !parsed.name || !parsed.governanceProvider?.serverUrl) {
      throw new Error('JSON 缺少必须字段（name 与 governanceProvider.serverUrl）');
    }
    const nextList = await saveGovernancePlugin({
      id: String(parsed.id || parsed.name),
      name: String(parsed.name),
      version: String(parsed.version || '1.0.0'),
      author: parsed.author ? String(parsed.author) : 'Imported Config',
      description: String(parsed.description || ''),
      enabled: parsed.enabled !== false,
      snippets: Array.isArray(parsed.snippets) ? parsed.snippets : [],
      sqlRules: Array.isArray(parsed.sqlRules) ? parsed.sqlRules : [],
      governanceProvider: parsed.governanceProvider,
    });
    emit('plugins-updated', nextList);
    importJsonText.value = '';
    showImportPanel.value = false;
    await refreshCustomPluginSessions();
    emit('custom-session-changed');
    emit('notify', `已成功导入第三方平台配置「${parsed.name}」，登录或填入令牌后即可使用！`, 'info');
  } catch (err) {
    emit('notify', `导入配置失败：${String(err)}`, 'error');
  } finally {
    importingPlugin.value = false;
  }
}

async function handleTogglePluginPreview(plg: LocalPluginManifest) {
  if (previewByPlugin[plg.id]) {
    previewByPlugin[plg.id] = null;
    return;
  }
  previewingPluginId.value = plg.id;
  try {
    const res = await pacerCustomPluginInvoke({
      pluginId: plg.id,
      action: 'preview',
      payload: {
        previewAction: 'submit',
        dbName: 'order_db',
        dbType: 'mysql',
        env: 'SIT',
        ticketType: 'DML_CHANGE',
        reason: '[SIT][UPDATE] 变更 orders（1 条语句）',
        sql: 'UPDATE orders SET status = 2 WHERE id = 10086;',
        sqlText: 'UPDATE orders SET status = 2 WHERE id = 10086;',
        connectionName: 'sit-order-mysql',
      },
    });
    previewByPlugin[plg.id] = res;
  } catch (err) {
    emit('notify', parsePacerError(err).message, 'error');
  } finally {
    previewingPluginId.value = null;
  }
}

async function loadThirdPartyBindingOptions(plg: LocalPluginManifest, autoMatch = false) {
  if (!plg.governanceProvider) return;
  loadingBindingMeta.value = true;
  try {
    const tasks: Array<Promise<void>> = [];
    if (plg.governanceProvider.instancesPath) {
      tasks.push(
        pacerCustomPluginInvoke({ pluginId: plg.id, action: 'list_instances' })
          .then((res) => {
            remoteInstancesByPlugin[plg.id] = Array.isArray(res.instances)
              ? (res.instances as Array<{
                  id: string;
                  name: string;
                  dbType?: string;
                  host?: string | null;
                  port?: string | null;
                }>)
              : [];
          })
          .catch((err) => {
            emit('notify', `拉取远端实例失败：${parsePacerError(err).message}`, 'warn');
          }),
      );
    }
    if (plg.governanceProvider.groupsPath) {
      tasks.push(
        pacerCustomPluginInvoke({ pluginId: plg.id, action: 'list_groups' })
          .then((res) => {
            remoteGroupsByPlugin[plg.id] = Array.isArray(res.groups)
              ? (res.groups as Array<{ id: string; name: string }>)
              : [];
          })
          .catch(() => {
            // Optional groups endpoint
          }),
      );
    }
    await Promise.all(tasks);

    if (autoMatch) {
      const remoteList = remoteInstancesByPlugin[plg.id] ?? [];
      if (remoteList.length === 0) {
        emit('notify', '未拉取到远端实例列表，请确认平台已登录且配置了 instancesPath', 'warn');
        return;
      }
      const nextBindings: Record<string, Record<string, unknown>> = {
        ...(plg.governanceProvider.connectionBindings ?? {}),
      };
      let matched = 0;
      for (const loc of directConnections.value) {
        if (nextBindings[loc.id]?.instanceId || nextBindings[loc.id]?.instanceName) continue;
        const locHost = (loc.fingerprint?.host || '').toLowerCase();
        const locPort = loc.fingerprint?.port ? String(loc.fingerprint.port) : '';
        const locName = loc.name.trim().toLowerCase();
        const found = remoteList.find((r) => {
          const rHost = (r.host || '').toLowerCase();
          const rPort = r.port ? String(r.port) : '';
          if (locHost && rHost && locHost === rHost && (!locPort || !rPort || locPort === rPort)) {
            return true;
          }
          return r.name.trim().toLowerCase() === locName;
        });
        if (found) {
          const numId = Number(found.id);
          nextBindings[loc.id] = {
            ...(nextBindings[loc.id] ?? {}),
            ...(Number.isFinite(numId) ? { instanceId: numId } : {}),
            instanceName: found.name,
          };
          matched += 1;
        }
      }
      if (matched > 0) {
        const nextList = await saveGovernancePlugin({
          ...plg,
          governanceProvider: {
            ...plg.governanceProvider,
            connectionBindings: nextBindings,
          },
        });
        emit('plugins-updated', nextList);
        emit('notify', `已自动为 ${matched} 个本地连接匹配「${plg.name}」远端实例`, 'info');
      } else {
        emit('notify', `已拉取 ${remoteList.length} 个远端实例，可在下方逐个选择绑定`, 'info');
      }
    }
  } finally {
    loadingBindingMeta.value = false;
  }
}

async function updateThirdPartyConnectionBinding(
  plg: LocalPluginManifest,
  profileId: string,
  patch: Record<string, unknown> | null,
) {
  if (!plg.governanceProvider) return;
  const nextBindings: Record<string, Record<string, unknown>> = {
    ...(plg.governanceProvider.connectionBindings ?? {}),
  };
  if (patch === null) {
    delete nextBindings[profileId];
  } else {
    nextBindings[profileId] = {
      ...(nextBindings[profileId] ?? {}),
      ...patch,
    };
  }
  try {
    const nextList = await saveGovernancePlugin({
      ...plg,
      governanceProvider: {
        ...plg.governanceProvider,
        connectionBindings: nextBindings,
      },
    });
    emit('plugins-updated', nextList);
    emit('notify', `已保存本地连接与「${plg.name}」的定向实例映射`, 'info');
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

function formatDefaultSummary(plg: LocalPluginManifest): string {
  const fields = plg.governanceProvider?.defaultFields ?? {};
  const specs = getExtraFieldSpecsForProvider(plg.governanceProvider);
  const parts: string[] = [];
  for (const [k, v] of Object.entries(fields)) {
    if (v === '' || v === null || v === undefined) continue;
    const label = specs.find((s) => s.key === k)?.key ?? k;
    parts.push(`${label}=${String(v)}`);
    if (parts.length >= 4) break;
  }
  return parts.join(' · ');
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card hub-modal">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 8px; font-weight: 600">
          <span>治理平台插件中心（Pacer / Archery / 第三方审核系统）</span>
          <span class="pill" :class="draftPrefs.pluginEnabled ? 'pill-dev' : 'pill-neutral'">
            {{ draftPrefs.pluginEnabled ? '一体化插件已启用' : '纯独立客户端模式' }}
          </span>
        </div>
        <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
      </div>

      <!-- Top Segmented Tabs -->
      <div class="hub-tabbar">
        <button class="hub-tab" :class="{ active: activeTab === 'plugins' }" @click="activeTab = 'plugins'">
          审核平台插件 ({{ governancePlugins.length + 1 }})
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
              <div style="font-weight: 600; font-size: 13px">客户端运行模式：原生连接工具 + 可插拔审核系统</div>
              <div style="font-size: 11.5px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">
                本机直连工具可独立使用，也可通过配置化插件接入 <strong>Pacer 官方平台</strong>、<strong>Archery</strong>、<strong>Yearning</strong>、<strong>SQLE</strong>、<strong>Bytebase</strong> 或任意企业自研 HTTP 审核系统，按配置一键完成校验与提审。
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
                <strong>稳骥 Pacer 官方治理平台</strong>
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
              支持账号/2FA/短信/LDAP/扫码登录、零密码托管数据源代理、敏感列自动脱敏、本地直连 SQL 校验、一键提单与非生产（DEV/SIT/UAT/TEST）免审留痕。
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

          <!-- Third-Party SQL Review Systems Section Header -->
          <div class="hub-section-bar">
            <strong>第三方审核系统接入插件（Archery / Yearning / SQLE / Bytebase / 自定义 HTTP）</strong>
            <div style="display: flex; gap: 6px; flex-wrap: wrap">
              <button
                class="btn btn-sm"
                @click="showImportPanel = !showImportPanel"
              >
                {{ showImportPanel ? '收起导入' : '导入配置 JSON' }}
              </button>
              <button
                v-if="!showPluginForm"
                class="btn btn-sm"
                @click="openCreatePluginWizard('archery')"
              >
                + 快速接入 Archery
              </button>
              <button
                class="btn btn-sm btn-primary"
                @click="showPluginForm ? (showPluginForm = false, editingPluginId = null) : openCreatePluginWizard('archery')"
              >
                {{ showPluginForm ? '收起配置表单' : '+ 新增第三方审核平台' }}
              </button>
            </div>
          </div>

          <!-- Team Shared JSON Config Import Box -->
          <div v-if="showImportPanel" class="hub-card hub-wizard">
            <div style="font-weight: 600; font-size: 12px">
              导入团队分享的第三方审核平台配置（<code>pacer-plugin.json</code>）
            </div>
            <textarea
              v-model="importJsonText"
              class="field mono-sm"
              rows="5"
              placeholder='粘贴团队成员通过「导出」分享的脱敏插件 JSON 配置...'
            />
            <div style="display: flex; justify-content: flex-end; gap: 6px">
              <button class="btn btn-sm" @click="showImportPanel = false">取消</button>
              <button class="btn btn-sm btn-primary" :disabled="importingPlugin" @click="handleImportPluginJson">
                {{ importingPlugin ? '导入中...' : '立即导入并热加载' }}
              </button>
            </div>
          </div>

          <!-- Visual Preset & Declarative Configuration Wizard -->
          <div v-if="showPluginForm" class="hub-card hub-wizard">
            <div class="hub-card-head">
              <strong style="font-size: 12.5px">
                {{ editingPluginId ? `编辑第三方平台配置（${pluginForm.id}）` : '选择审核系统预设模板，按配置即可完成登录、校验与提交' }}
              </strong>
              <span style="font-size: 11px; color: var(--text-muted)">
                自动热写入 <code>plugins/&lt;id&gt;/pacer-plugin.json</code>
              </span>
            </div>

            <!-- Preset Picker Grid -->
            <div class="hub-preset-grid">
              <button
                v-for="preset in GOVERNANCE_PRESETS"
                :key="preset.id"
                type="button"
                class="hub-preset-card"
                :class="{ active: selectedPresetId === preset.id }"
                @click="applyPresetToForm(preset.id, Boolean(editingPluginId))"
              >
                <div class="hub-preset-top">
                  <strong>{{ preset.name }}</strong>
                  <span class="pill pill-neutral" style="font-size: 10px; padding: 0 5px">{{ preset.badge }}</span>
                </div>
                <div class="hub-preset-desc">{{ preset.shortDesc }}</div>
              </button>
            </div>

            <div class="hub-preset-guide">
              <strong>配置说明：</strong>{{ selectedPresetDef.guideHint }}
            </div>

            <!-- Basic Connection & Auth Fields -->
            <div class="hub-form-grid-2">
              <div>
                <label class="form-label">平台展示名称 <span style="color: var(--prod)">*</span></label>
                <input v-model="pluginForm.name" class="field" placeholder="如：生产 Archery / 公司 SQL 审核台" />
              </div>
              <div>
                <label class="form-label">服务器地址 (Base URL) <span style="color: var(--prod)">*</span></label>
                <input
                  v-model="pluginForm.serverUrl"
                  class="field mono-sm"
                  :placeholder="selectedPresetDef.placeholderUrl"
                />
              </div>
              <div>
                <label class="form-label">插件标识 ID</label>
                <input
                  v-model="pluginForm.id"
                  class="field mono-sm"
                  :disabled="Boolean(editingPluginId)"
                  placeholder="留空按名称自动生成"
                />
              </div>
              <div v-if="pluginForm.kind === 'http-webhook'">
                <label class="form-label">认证方式</label>
                <select v-model="pluginForm.authType" class="field">
                  <option value="login-token">账号密码登录换取 Token (JWT / Session Token)</option>
                  <option value="static-token">固定访问令牌 (Personal Access Token / Bearer)</option>
                  <option value="api-key">自定义请求头 API Key (如 X-API-Key)</option>
                  <option value="basic">HTTP Basic Auth (账号 + 密码)</option>
                  <option value="none">无需认证 (内网可信网关 / Webhook 直连提交)</option>
                </select>
              </div>
              <div v-else>
                <label class="form-label">默认租户 ID</label>
                <input v-model="pluginForm.tenantId" class="field mono-sm" placeholder="1" />
              </div>
            </div>

            <!-- Preset-specific Default Submission Fields (e.g. Archery instanceId, groupId, isBackup...) -->
            <div v-if="pluginForm.kind === 'http-webhook' && activeFormExtraSpecs.length > 0" class="hub-subbox">
              <div style="font-weight: 600; font-size: 12px; margin-bottom: 6px">
                默认提交参数配置（点击「⚡ 一键提审」时将自动携带这些默认值，无需每次手填）
              </div>
              <div class="hub-form-grid-3">
                <div v-for="spec in activeFormExtraSpecs" :key="spec.key">
                  <label class="form-label">{{ spec.label }}</label>
                  <label v-if="spec.type === 'boolean'" class="hub-check-row" style="padding-top: 4px">
                    <input
                      type="checkbox"
                      :checked="Boolean(pluginForm.defaultFields[spec.key])"
                      @change="pluginForm.defaultFields[spec.key] = ($event.target as HTMLInputElement).checked"
                    />
                    <span>{{ Boolean(pluginForm.defaultFields[spec.key]) ? '开启' : '关闭' }}</span>
                  </label>
                  <select
                    v-else-if="spec.type === 'select'"
                    class="field"
                    :value="pluginForm.defaultFields[spec.key] ?? ''"
                    @change="pluginForm.defaultFields[spec.key] = ($event.target as HTMLSelectElement).value"
                  >
                    <option v-for="opt in spec.options" :key="String(opt.value)" :value="opt.value">
                      {{ opt.label }}
                    </option>
                  </select>
                  <input
                    v-else-if="spec.type === 'number'"
                    type="number"
                    class="field mono-sm"
                    :placeholder="spec.placeholder"
                    :value="pluginForm.defaultFields[spec.key] ?? ''"
                    @input="pluginForm.defaultFields[spec.key] = ($event.target as HTMLInputElement).value"
                  />
                  <input
                    v-else
                    type="text"
                    class="field mono-sm"
                    :placeholder="spec.placeholder"
                    :value="String(pluginForm.defaultFields[spec.key] ?? '')"
                    @input="pluginForm.defaultFields[spec.key] = ($event.target as HTMLInputElement).value"
                  />
                </div>
              </div>
            </div>

            <!-- Endpoint & Auth Header Configuration -->
            <template v-if="pluginForm.kind === 'http-webhook'">
              <div class="hub-form-grid-3">
                <div v-if="pluginForm.authType === 'login-token'">
                  <label class="form-label">登录接口路径</label>
                  <input v-model="pluginForm.loginPath" class="field mono-sm" placeholder="/api/auth/token/" />
                </div>
                <div v-if="pluginForm.authType === 'login-token'">
                  <label class="form-label">响应 Token 字段路径</label>
                  <input v-model="pluginForm.tokenJsonPath" class="field mono-sm" placeholder="access 或 data.token" />
                </div>
                <div v-if="pluginForm.authType !== 'none' && pluginForm.authType !== 'basic'">
                  <label class="form-label">鉴权请求头 / 前缀</label>
                  <div style="display: flex; gap: 4px">
                    <input v-model="pluginForm.authHeaderName" class="field mono-sm" style="flex: 1.2" placeholder="Authorization" />
                    <input v-model="pluginForm.authScheme" class="field mono-sm" style="flex: 0.8" placeholder="Bearer(可空)" />
                  </div>
                </div>
                <div>
                  <label class="form-label">SQL 校验接口路径（可选）</label>
                  <input v-model="pluginForm.auditPath" class="field mono-sm" placeholder="/api/v1/workflow/sqlcheck/" />
                </div>
                <div>
                  <label class="form-label">工单提交接口路径 <span style="color: var(--prod)">*</span></label>
                  <input v-model="pluginForm.submitPath" class="field mono-sm" placeholder="/api/v1/workflow/" />
                </div>
                <div>
                  <label class="form-label">工单进度查询路径（可选）</label>
                  <input v-model="pluginForm.listTicketsPath" class="field mono-sm" placeholder="/api/v1/workflow/?limit=50" />
                </div>
                <div>
                  <label class="form-label">远端实例列表路径（可选）</label>
                  <input v-model="pluginForm.instancesPath" class="field mono-sm" placeholder="/api/v1/instance/?limit=200" />
                </div>
                <div>
                  <label class="form-label">远端资源组路径（可选）</label>
                  <input v-model="pluginForm.groupsPath" class="field mono-sm" placeholder="/api/v1/group/?limit=200" />
                </div>
                <div>
                  <label class="form-label">提交编码格式 / HTTP 方法</label>
                  <div style="display: flex; gap: 4px">
                    <select v-model="pluginForm.submitContentType" class="field" style="flex: 1">
                      <option value="json">JSON</option>
                      <option value="form">Form 表单</option>
                    </select>
                    <select v-model="pluginForm.submitMethod" class="field" style="flex: 0.8">
                      <option value="POST">POST</option>
                      <option value="PUT">PUT</option>
                    </select>
                  </div>
                </div>
              </div>

              <!-- Collapsible Advanced Declarative Payload Templates & Response Mapping -->
              <div>
                <button
                  type="button"
                  class="cell-inline-btn"
                  @click="showAdvancedJson = !showAdvancedJson"
                >
                  {{ showAdvancedJson ? '▾ 收起高级声明式配置（请求体 JSON 模板 / 响应字段映射 / 附加 Header）' : '▸ 展开高级声明式配置（自定义请求体 JSON 模板 / 响应字段映射 / 外部详情跳转链接）' }}
                </button>
              </div>

              <div v-if="showAdvancedJson" class="hub-subbox" style="display: flex; flex-direction: column; gap: 8px">
                <div style="font-size: 11px; color: var(--text-secondary); line-height: 1.5">
                  模板变量：<code>&#123;&#123;sql&#125;&#125;</code>、<code>&#123;&#123;reason&#125;&#125;</code>、<code>&#123;&#123;dbName&#125;&#125;</code>、<code>&#123;&#123;env&#125;&#125;</code>、<code>&#123;&#123;username&#125;&#125;</code>、<code>&#123;&#123;ticketType&#125;&#125;</code>、<code>&#123;&#123;rollbackSql&#125;&#125;</code>，以及类型强转 <code>&#123;&#123;$int:instanceId&#125;&#125;</code>、<code>&#123;&#123;$bool:isBackup|true&#125;&#125;</code>、<code>&#123;&#123;$opt:demandUrl&#125;&#125;</code>。
                </div>
                <div class="hub-form-grid-2">
                  <div>
                    <label class="form-label">提单请求体 JSON 模板 (submitBodyTemplate)</label>
                    <textarea v-model="pluginForm.submitBodyTemplateText" class="field mono-sm" rows="7" />
                  </div>
                  <div style="display: flex; flex-direction: column; gap: 8px">
                    <div>
                      <label class="form-label">SQL 校验请求体模板 (auditBodyTemplate)</label>
                      <textarea v-model="pluginForm.auditBodyTemplateText" class="field mono-sm" rows="3" />
                    </div>
                    <div>
                      <label class="form-label">附加 HTTP 请求头 JSON (extraHeaders)</label>
                      <textarea v-model="pluginForm.extraHeadersText" class="field mono-sm" rows="2" placeholder='{"X-Source": "Pacer"}' />
                    </div>
                  </div>
                </div>
                <div class="hub-form-grid-2">
                  <div>
                    <label class="form-label">响应工单 ID 路径 (ticketIdPath)</label>
                    <input v-model="pluginForm.ticketIdPath" class="field mono-sm" placeholder="workflow_id 或 data.id" />
                  </div>
                  <div>
                    <label class="form-label">外部平台详情页 URL 模板 (ticketUrlTemplate)</label>
                    <input v-model="pluginForm.ticketUrlTemplate" class="field mono-sm" placeholder="{{serverUrl}}/detail/{{ticketId}}/" />
                  </div>
                  <div>
                    <label class="form-label">工单列表数组路径 (listItemsPath)</label>
                    <input v-model="pluginForm.listItemsPath" class="field mono-sm" placeholder="results 或 data.records" />
                  </div>
                  <div>
                    <label class="form-label">校验结果数组路径 (auditViolationsPath)</label>
                    <input v-model="pluginForm.auditViolationsPath" class="field mono-sm" placeholder="rows 或 data.violations" />
                  </div>
                  <div>
                    <label class="form-label">工单详情接口路径 (ticketDetailPath，可选)</label>
                    <input v-model="pluginForm.ticketDetailPath" class="field mono-sm" placeholder="/api/v1/workflow/{{ticketId}}/" />
                  </div>
                  <div>
                    <label class="form-label">Token 自动刷新路径 (refreshPath，可选)</label>
                    <input v-model="pluginForm.refreshPath" class="field mono-sm" placeholder="/api/auth/token/refresh/" />
                  </div>
                  <div>
                    <label class="form-label">HTTP 200 业务成功码字段 (successCodePath)</label>
                    <input v-model="pluginForm.successCodePath" class="field mono-sm" placeholder="如 code（留空仅校验 HTTP 2xx）" />
                  </div>
                  <div>
                    <label class="form-label">允许的成功码值（逗号分隔）</label>
                    <input v-model="pluginForm.successCodeValuesText" class="field mono-sm" placeholder="如 0 或 200,1200" />
                  </div>
                </div>
              </div>
            </template>

            <div class="hub-form-grid-2">
              <div>
                <label class="form-label">默认变更说明模板</label>
                <input v-model="pluginForm.defaultReasonTemplate" class="field" />
              </div>
              <div>
                <label class="form-label">允许免审/留痕的非生产环境</label>
                <input v-model="pluginForm.autoApproveEnvsText" class="field mono-sm" placeholder="DEV,SIT,UAT,TEST" />
              </div>
            </div>

            <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; color: var(--text-secondary)">
              <input v-model="pluginForm.allowInsecureLanHttp" type="checkbox" />
              允许私有内网 IP 使用 HTTP（例如内网 Archery <code>http://192.168.x.x:9123</code>；公网强制 HTTPS）
            </label>

            <div style="display: flex; justify-content: flex-end; gap: 6px">
              <button class="btn btn-sm" @click="showPluginForm = false; editingPluginId = null">取消</button>
              <button class="btn btn-sm btn-primary" :disabled="creatingPlugin" @click="handleSaveGovernancePlugin">
                {{ creatingPlugin ? '保存中...' : editingPluginId ? '保存修改并热重载' : '生成并热加载插件' }}
              </button>
            </div>
          </div>

          <!-- Installed Third-Party Governance Plugins -->
          <div v-if="governancePlugins.length === 0 && !showPluginForm" class="hub-empty-tip">
            暂无第三方审核平台插件。点击上方「+ 快速接入 Archery」或「+ 新增第三方审核平台」，即可按配置对接 Archery、Yearning、SQLE、Bytebase 或企业自研 HTTP 审核系统。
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
                  {{ getPresetBadgeLabel(plg.governanceProvider) }}
                </span>
                <span v-if="plg.governanceProvider?.kind !== 'pacer'" class="pill pill-neutral" style="font-size: 10.5px">
                  {{ getAuthTypeLabel(plg.governanceProvider?.authType) }}
                </span>
                <span v-if="isPluginReady(plg) && plg.governanceProvider?.kind !== 'pacer'" class="pill pill-dev">
                  {{
                    (plg.governanceProvider?.authType || '').toLowerCase() === 'none'
                      ? '免登就绪'
                      : customPluginSession[plg.id]?.username
                        ? `已认证 · ${customPluginSession[plg.id]?.username}`
                        : '已认证'
                  }}
                </span>
                <span v-if="draftPrefs.activePluginId === plg.id" class="pill" style="background: var(--accent-soft); color: var(--accent)">
                  当前活动提审通道
                </span>
              </div>
              <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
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
                <template v-else-if="isThirdPartyGovernancePlugin(plg)">
                  <button
                    v-if="(plg.governanceProvider?.authType || 'login-token').toLowerCase() !== 'none'"
                    class="btn btn-sm"
                    :class="{ 'btn-primary': !isPluginReady(plg) }"
                    @click="toggleInlineLogin(plg)"
                  >
                    {{
                      isPluginReady(plg)
                        ? '更新凭据'
                        : ['static-token', 'api-key'].includes((plg.governanceProvider?.authType || '').toLowerCase())
                          ? '填入令牌'
                          : '登录平台'
                    }}
                  </button>
                  <button
                    v-if="isPluginReady(plg)"
                    class="btn btn-sm"
                    :disabled="probingPluginId === plg.id"
                    @click="probeAndDiscoverPlugin(plg)"
                  >
                    {{ probingPluginId === plg.id ? '检测中...' : '测试连通' }}
                  </button>
                  <button
                    v-if="isPluginReady(plg) && draftPrefs.activePluginId !== plg.id"
                    class="btn btn-sm btn-primary"
                    @click="draftPrefs.activePluginId = plg.id; persistClientPrefs(`已将默认审核提交通道切换至「${plg.name}」`)"
                  >
                    设为活动通道
                  </button>
                  <button
                    v-if="isPluginReady(plg) && draftPrefs.activePluginId === plg.id"
                    class="btn btn-sm"
                    @click="emit('close'); emit('open-workflow')"
                  >
                    查看工单
                  </button>
                  <button
                    v-if="isPluginReady(plg) && (plg.governanceProvider?.authType || 'login-token').toLowerCase() !== 'none'"
                    class="btn btn-sm"
                    @click="handleCustomPluginLogout(plg)"
                  >
                    清除凭据
                  </button>
                  <button
                    class="btn btn-sm"
                    :disabled="previewingPluginId === plg.id"
                    title="不发送真实请求，预览按当前配置实际渲染的 HTTP URL、Header 与 JSON/Form 报文"
                    @click="handleTogglePluginPreview(plg)"
                  >
                    {{ previewByPlugin[plg.id] ? '收起报文' : previewingPluginId === plg.id ? '生成中...' : '预览报文' }}
                  </button>
                </template>
                <button class="btn btn-sm" @click="openEditPluginWizard(plg)">配置</button>
                <button class="btn btn-sm" title="复制不含密码令牌的脱敏 JSON 分享给团队" @click="handleExportPluginJson(plg)">导出</button>
                <button class="btn btn-sm" @click="emit('open-plugin-file', plg.manifestPath)">JSON</button>
                <button class="btn btn-sm" :disabled="togglingPluginId === plg.id" @click="handleTogglePlugin(plg)">
                  {{ plg.enabled ? '停用' : '启用' }}
                </button>
                <button
                  v-if="confirmDeletePluginId !== plg.id"
                  class="btn btn-sm"
                  style="color: var(--prod)"
                  @click="confirmDeletePluginId = plg.id"
                >
                  删除
                </button>
                <button
                  v-else
                  class="btn btn-sm"
                  style="background: var(--prod); color: #fff; border-color: var(--prod)"
                  :disabled="deletingPluginId === plg.id"
                  @click="handleDeletePlugin(plg)"
                >
                  {{ deletingPluginId === plg.id ? '删除中...' : '确认删除' }}
                </button>
              </div>
            </div>

            <div class="hub-card-desc">
              地址：<code>{{ plg.governanceProvider?.serverUrl }}</code>
              <template v-if="plg.governanceProvider?.submitPath">
                · 提交接口：<code>{{ plg.governanceProvider.submitPath }}</code>
              </template>
              <template v-if="formatDefaultSummary(plg)">
                · 默认参数：<code>{{ formatDefaultSummary(plg) }}</code>
              </template>
            </div>

            <!-- Probe / Remote Discovery Status Banner + Quick Default Selectors -->
            <div
              v-if="probeBannerByPlugin[plg.id]"
              class="hub-probe-bar"
              :class="probeBannerByPlugin[plg.id].ok ? 'ok' : 'err'"
            >
              <span>{{ probeBannerByPlugin[plg.id].text }}</span>
            </div>

            <!-- Live Rendered Request Payload Preview (Zero Network Call) -->
            <div v-if="previewByPlugin[plg.id]" class="hub-preview-box">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px">
                <strong>
                  模拟提单请求报文预览（{{ previewByPlugin[plg.id]?.method }} {{ previewByPlugin[plg.id]?.url }}）
                </strong>
                <span style="font-size: 10.5px; color: var(--text-muted)">敏感令牌已自动脱敏 · 未发起真实请求</span>
              </div>
              <pre class="hub-preview-pre">{{ JSON.stringify({ headers: previewByPlugin[plg.id]?.headers, body: previewByPlugin[plg.id]?.body }, null, 2) }}</pre>
            </div>

            <div
              v-if="(remoteInstancesByPlugin[plg.id]?.length ?? 0) > 0 || (remoteGroupsByPlugin[plg.id]?.length ?? 0) > 0"
              class="hub-discovered-strip"
            >
              <div v-if="(remoteInstancesByPlugin[plg.id]?.length ?? 0) > 0" class="hub-discovered-item">
                <span>快捷设为默认远端实例：</span>
                <select
                  class="field"
                  style="height: 25px; font-size: 11px; width: 220px"
                  :value="String(plg.governanceProvider?.defaultFields?.instanceId ?? plg.governanceProvider?.defaultFields?.instanceName ?? '')"
                  @change="
                    (() => {
                      const val = ($event.target as HTMLSelectElement).value;
                      const found = remoteInstancesByPlugin[plg.id].find((x) => x.id === val);
                      if (!found) return;
                      const numId = Number(found.id);
                      applyDiscoveredDefault(
                        plg,
                        Number.isFinite(numId) ? { instanceId: numId, instanceName: found.name } : { instanceName: found.name },
                        `实例 ${found.name}`,
                      );
                    })()
                  "
                >
                  <option value="">选择远端实例...</option>
                  <option v-for="inst in remoteInstancesByPlugin[plg.id]" :key="inst.id" :value="inst.id">
                    {{ inst.name }} (#{{ inst.id }} · {{ inst.dbType || 'db' }})
                  </option>
                </select>
              </div>
              <div v-if="(remoteGroupsByPlugin[plg.id]?.length ?? 0) > 0" class="hub-discovered-item">
                <span>快捷设为默认资源组：</span>
                <select
                  class="field"
                  style="height: 25px; font-size: 11px; width: 190px"
                  :value="String(plg.governanceProvider?.defaultFields?.groupId ?? '')"
                  @change="
                    (() => {
                      const val = ($event.target as HTMLSelectElement).value;
                      const found = remoteGroupsByPlugin[plg.id].find((x) => x.id === val);
                      if (!found) return;
                      const numId = Number(found.id);
                      applyDiscoveredDefault(
                        plg,
                        Number.isFinite(numId) ? { groupId: numId, groupName: found.name } : { groupName: found.name },
                        `资源组 ${found.name}`,
                      );
                    })()
                  "
                >
                  <option value="">选择资源组...</option>
                  <option v-for="grp in remoteGroupsByPlugin[plg.id]" :key="grp.id" :value="grp.id">
                    {{ grp.name }} (#{{ grp.id }})
                  </option>
                </select>
              </div>
            </div>

            <!-- Inline External Platform Auth / Token Form -->
            <div v-if="customLoginPluginId === plg.id" class="hub-inline-login">
              <template
                v-if="['static-token', 'api-key'].includes((plg.governanceProvider?.authType || '').toLowerCase())"
              >
                <input
                  v-model="customLoginToken"
                  type="password"
                  class="field mono-sm"
                  style="flex: 2"
                  placeholder="粘贴访问令牌 / Personal Access Token / API Key"
                  @keyup.enter="handleCustomPluginLogin(plg)"
                />
                <input
                  v-model="customLoginUser"
                  class="field"
                  style="flex: 1"
                  placeholder="默认提交人账号（可选）"
                  @keyup.enter="handleCustomPluginLogin(plg)"
                />
                <button class="btn btn-sm btn-primary" :disabled="customLoginBusy" @click="handleCustomPluginLogin(plg)">
                  {{ customLoginBusy ? '保存中...' : '加密保存令牌并启用' }}
                </button>
              </template>
              <template v-else>
                <input v-model="customLoginUser" class="field" style="flex: 1" placeholder="外部平台账号 / 邮箱" />
                <input
                  v-model="customLoginPass"
                  type="password"
                  class="field"
                  style="flex: 1"
                  placeholder="密码"
                  @keyup.enter="handleCustomPluginLogin(plg)"
                />
                <button class="btn btn-sm btn-primary" :disabled="customLoginBusy" @click="handleCustomPluginLogin(plg)">
                  {{ customLoginBusy ? '认证中...' : '登录并加密保存会话' }}
                </button>
              </template>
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

        <!-- ==================== TAB 3: Local Direct <-> Server / Third-Party Bindings ==================== -->
        <template v-else>
          <div class="hub-section-bar">
            <div>
              <strong>将本地直连数据源关联到审核平台实例</strong>
              <div style="font-size: 11.5px; color: var(--text-secondary); margin-top: 2px">
                绑定后，在不同本地库之间切换并点击「⚡ 一键提审」或「校验 SQL」时，自动精准路由至对应的 Pacer 托管实例或 Archery / SQLE 远端目标实例。
              </div>
            </div>
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <select
                v-if="thirdPartyPlugins.length > 0"
                v-model="bindingTargetPluginId"
                class="field"
                style="height: 28px; font-size: 11.5px; width: 190px"
              >
                <option value="__PACER__">稳骥 Pacer 托管实例</option>
                <option v-for="tp in thirdPartyPlugins" :key="tp.id" :value="tp.id">
                  第三方：{{ tp.name }}
                </option>
              </select>
              <button
                v-if="!selectedBindingPlugin"
                class="btn btn-sm btn-primary"
                :disabled="managedConnections.length === 0 || directConnections.length === 0"
                @click="autoMatchBindings"
              >
                自动指纹匹配关联
              </button>
              <button
                v-else
                class="btn btn-sm btn-primary"
                :disabled="loadingBindingMeta || directConnections.length === 0"
                @click="loadThirdPartyBindingOptions(selectedBindingPlugin, true)"
              >
                {{ loadingBindingMeta ? '拉取匹配中...' : '拉取并自动匹配远端实例' }}
              </button>
            </div>
          </div>

          <div v-if="directConnections.length === 0" class="hub-empty-tip">
            当前工作区暂无本地直连数据源（全部为平台托管连接）。
          </div>

          <!-- Pacer Native Bindings Table -->
          <div v-else-if="!selectedBindingPlugin" class="hub-bind-table-wrap">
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

          <!-- Third-Party Per-Connection Target Bindings Table (Archery / SQLE / Yearning / Custom) -->
          <div v-else class="hub-bind-table-wrap">
            <table class="designer-table">
              <thead>
                <tr>
                  <th>本地直连数据源</th>
                  <th style="width: 72px">环境</th>
                  <th style="width: 240px">目标平台实例（{{ selectedBindingPlugin.name }}）</th>
                  <th v-if="(remoteGroupsByPlugin[selectedBindingPlugin.id]?.length ?? 0) > 0" style="width: 170px">
                    资源组 (group)
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="loc in directConnections" :key="loc.id">
                  <td>
                    <strong>{{ loc.name }}</strong>
                    <div style="font-family: var(--font-mono); font-size: 10.5px; color: var(--text-muted)">
                      {{ directSummary(loc) }}
                    </div>
                  </td>
                  <td>
                    <span class="pill" :class="getEnvPillClass(loc.env)">{{ loc.env }}</span>
                  </td>
                  <td>
                    <select
                      v-if="(remoteInstancesByPlugin[selectedBindingPlugin.id]?.length ?? 0) > 0"
                      class="field"
                      style="height: 27px; font-size: 11.5px"
                      :value="
                        String(
                          selectedBindingPlugin.governanceProvider?.connectionBindings?.[loc.id]?.instanceId ??
                            selectedBindingPlugin.governanceProvider?.connectionBindings?.[loc.id]?.instanceName ??
                            '',
                        )
                      "
                      @change="
                        (() => {
                          const val = ($event.target as HTMLSelectElement).value;
                          if (!val) {
                            updateThirdPartyConnectionBinding(selectedBindingPlugin!, loc.id, null);
                            return;
                          }
                          const found = remoteInstancesByPlugin[selectedBindingPlugin!.id].find((x) => x.id === val);
                          if (!found) return;
                          const n = Number(found.id);
                          updateThirdPartyConnectionBinding(selectedBindingPlugin!, loc.id, {
                            ...(Number.isFinite(n) ? { instanceId: n } : {}),
                            instanceName: found.name,
                          });
                        })()
                      "
                    >
                      <option value="">沿用插件全局默认值</option>
                      <option
                        v-for="inst in remoteInstancesByPlugin[selectedBindingPlugin.id]"
                        :key="inst.id"
                        :value="inst.id"
                      >
                        {{ inst.name }} (#{{ inst.id }} · {{ inst.dbType || 'db' }})
                      </option>
                    </select>
                    <input
                      v-else
                      class="field mono-sm"
                      style="height: 27px; font-size: 11.5px"
                      placeholder="输入目标实例 ID 或名称（留空沿用默认）"
                      :value="
                        String(
                          selectedBindingPlugin.governanceProvider?.connectionBindings?.[loc.id]?.instanceId ??
                            selectedBindingPlugin.governanceProvider?.connectionBindings?.[loc.id]?.instanceName ??
                            '',
                        )
                      "
                      @change="
                        (() => {
                          const val = ($event.target as HTMLInputElement).value.trim();
                          if (!val) {
                            updateThirdPartyConnectionBinding(selectedBindingPlugin!, loc.id, null);
                            return;
                          }
                          const n = Number(val);
                          updateThirdPartyConnectionBinding(
                            selectedBindingPlugin!,
                            loc.id,
                            Number.isFinite(n) && selectedBindingPlugin!.governanceProvider?.preset === 'archery'
                              ? { instanceId: n }
                              : { instanceName: val },
                          );
                        })()
                      "
                    />
                  </td>
                  <td v-if="(remoteGroupsByPlugin[selectedBindingPlugin.id]?.length ?? 0) > 0">
                    <select
                      class="field"
                      style="height: 27px; font-size: 11.5px"
                      :value="String(selectedBindingPlugin.governanceProvider?.connectionBindings?.[loc.id]?.groupId ?? '')"
                      @change="
                        (() => {
                          const val = ($event.target as HTMLSelectElement).value;
                          const found = remoteGroupsByPlugin[selectedBindingPlugin!.id].find((x) => x.id === val);
                          if (!found) return;
                          const n = Number(found.id);
                          updateThirdPartyConnectionBinding(selectedBindingPlugin!, loc.id, {
                            ...(Number.isFinite(n) ? { groupId: n } : {}),
                            groupName: found.name,
                          });
                        })()
                      "
                    >
                      <option value="">沿用默认组</option>
                      <option
                        v-for="g in remoteGroupsByPlugin[selectedBindingPlugin.id]"
                        :key="g.id"
                        :value="g.id"
                      >
                        {{ g.name }} (#{{ g.id }})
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
  width: min(920px, 96vw);
  max-height: 90vh;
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
  flex-wrap: wrap;
}
.hub-wizard {
  background: var(--bg-elevated);
  border-color: var(--accent);
}
.hub-preset-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 7px;
}
.hub-preset-card {
  text-align: left;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  color: var(--text-primary);
}
.hub-preset-card:hover {
  border-color: var(--accent);
}
.hub-preset-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}
.hub-preset-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  font-size: 12px;
}
.hub-preset-desc {
  font-size: 10.8px;
  color: var(--text-secondary);
  line-height: 1.4;
}
.hub-preset-guide {
  padding: 7px 10px;
  border-radius: 7px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
  font-size: 11.2px;
  color: var(--text-secondary);
  line-height: 1.45;
}
.hub-subbox {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}
.hub-probe-bar {
  padding: 6px 10px;
  border-radius: 7px;
  font-size: 11.5px;
}
.hub-probe-bar.ok {
  background: rgba(34, 197, 94, 0.1);
  color: #15803d;
  border: 1px solid rgba(34, 197, 94, 0.28);
}
.hub-probe-bar.err {
  background: rgba(239, 68, 68, 0.08);
  color: var(--prod);
  border: 1px solid rgba(239, 68, 68, 0.25);
}
.hub-preview-box {
  padding: 8px 10px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border);
  font-size: 11px;
}
.hub-preview-pre {
  margin: 0;
  max-height: 170px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 1.45;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-all;
}
.hub-discovered-strip {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 4px;
  font-size: 11.2px;
  color: var(--text-secondary);
}
.hub-discovered-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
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
