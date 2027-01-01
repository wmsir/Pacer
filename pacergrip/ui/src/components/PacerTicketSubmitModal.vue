<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  getDirectConfig,
  getPacerManagedInfo,
  isPacerManagedProfile,
  isThirdPartyGovernancePlugin,
  pacerAuditCheck,
  pacerCustomPluginInvoke,
  pacerDryRun,
  pacerPreviewWorkflow,
  pacerRecordChange,
  pacerSubmitTicket,
  pacerTicketAction,
  parsePacerError,
  saveGovernancePlugin,
  type ConnectionProfile,
  type DatabaseMeta,
  type DirectConfig,
  type LocalPluginManifest,
  type NonProdGovernancePolicyDto,
  type PacerClientPrefsDto,
  type PacerDryRunResultDto,
  type PacerSqlTicketDto,
} from '../api/ipc';
import {
  buildSmartTicketDefaults,
  getEnvPillClass,
  isNonProdEnv,
} from '../utils/pacerDefaults';
import {
  getExtraFieldSpecsForProvider,
  getPresetBadgeLabel,
  resolvePluginFieldsForConnection,
} from '../utils/governancePresets';

export interface PacerTicketReviewCommentHint {
  id?: string | number;
  lineNumber?: number;
  endLineNumber?: number;
  authorName?: string;
  content: string;
  status?: string;
}

export interface PacerTicketDraftContext {
  profileId?: string;
  sourceProfile?: ConnectionProfile | null;
  instanceId?: number;
  dbName?: string;
  tabTitle?: string;
  sqlText: string;
  rollbackSqlText?: string;
  reason?: string;
  ticketType?: 'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE' | 'DATA_EXPORT';
  interceptNotice?: string;
  recordOnly?: boolean;
  resubmitTicketId?: string;
  reviewComments?: PacerTicketReviewCommentHint[];
  maxExportRows?: number;
}

const LOCAL_RECORD_SENTINEL = '__LOCAL_NON_PROD_RECORD__';

const props = defineProps<{
  visible: boolean;
  draft: PacerTicketDraftContext | null;
  managedConnections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  clientPrefs?: PacerClientPrefsDto | null;
  nonProdPolicy?: NonProdGovernancePolicyDto | null;
  activeCustomPlugin?: LocalPluginManifest | null;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'submitted', ticket: PacerSqlTicketDto): void;
  (
    e: 'custom-submitted',
    result: {
      pluginId: string;
      pluginName: string;
      ticketId?: string | null;
      ticketUrl?: string | null;
      message: string;
    },
  ): void;
  (e: 'open-plugin-hub'): void;
  (e: 'plugins-updated', plugins: LocalPluginManifest[]): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const selectedProfileId = ref('');
const dbName = ref('');
const ticketType = ref<'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE' | 'DATA_EXPORT'>('DML_CHANGE');
const reason = ref('');
const sqlText = ref('');
const rollbackSqlText = ref('');
const expectedRows = ref<number | undefined>(undefined);
const showRollback = ref(false);
const recordOnly = ref(false);
const syncToFavoriteSql = ref(false);

const checking = ref(false);
const submitting = ref(false);
const errorMsg = ref('');

interface AuditViolationView {
  level: string;
  ruleName: string;
  message: string;
}

const auditViolations = ref<AuditViolationView[]>([]);
const auditChecked = ref(false);
const dryRunResult = ref<PacerDryRunResultDto | null>(null);
const workflowPreview = ref<Record<string, unknown> | null>(null);

// Third-party platform dynamic extra fields, remote discovery, binding memory & live payload preview
const customExtraFields = reactive<Record<string, unknown>>({});
const remoteInstances = ref<Array<{ id: string; name: string; dbType?: string }>>([]);
const remoteGroups = ref<Array<{ id: string; name: string }>>([]);
const loadingRemoteMeta = ref(false);
const rememberConnectionBinding = ref(true);
const customRequestPreview = ref<Record<string, unknown> | null>(null);
const loadingRequestPreview = ref(false);

const isCustomWebhookActive = computed(() =>
  isThirdPartyGovernancePlugin(props.activeCustomPlugin),
);

const customExtraSpecs = computed(() =>
  isCustomWebhookActive.value
    ? getExtraFieldSpecsForProvider(props.activeCustomPlugin?.governanceProvider)
    : [],
);

const customPlatformLabel = computed(() =>
  getPresetBadgeLabel(props.activeCustomPlugin?.governanceProvider),
);

const hasCustomAuditEndpoint = computed(() =>
  Boolean(props.activeCustomPlugin?.governanceProvider?.auditPath?.trim()),
);

const isLocalRecordTarget = computed(() => selectedProfileId.value === LOCAL_RECORD_SENTINEL);

const selectedProfile = computed(() => {
  if (isLocalRecordTarget.value) return props.draft?.sourceProfile ?? null;
  return props.managedConnections.find((p) => p.id === selectedProfileId.value) ?? null;
});

const effectiveEnv = computed(() => {
  const e = selectedProfile.value?.env ?? props.draft?.sourceProfile?.env ?? 'UNKNOWN';
  return String(e).toUpperCase();
});

const isTargetNonProd = computed(() => isNonProdEnv(effectiveEnv.value));

const isServerAutoApproveForTarget = computed(() => {
  if (!isTargetNonProd.value) return false;
  if (workflowPreview.value?.autoExecute === true) return true;
  const pol = props.nonProdPolicy;
  if (!pol) return false;
  const envs = (pol.autoApproveEnvs ?? []).map((x) => x.toUpperCase());
  const envMatched = envs.includes(effectiveEnv.value);
  if (!envMatched) return false;
  if (isLocalRecordTarget.value) return pol.recordClientChangesEnabled !== false;
  return Boolean(pol.autoApproveNonProdEnabled);
});

const selectedInstanceId = computed(() => {
  if (isLocalRecordTarget.value) return null;
  const info = getPacerManagedInfo(selectedProfile.value);
  return info?.instanceId ?? props.draft?.instanceId ?? null;
});

const availableDbs = computed(() => {
  const pid =
    isLocalRecordTarget.value || isCustomWebhookActive.value
      ? props.draft?.sourceProfile?.id || ''
      : selectedProfileId.value;
  if (!pid) return [];
  return props.databasesByProfile[pid] ?? [];
});

const blockingViolations = computed(() =>
  auditViolations.value.filter((v) => {
    const l = v.level.toUpperCase();
    return l === 'ERROR' || l === 'CRITICAL' || l === 'BLOCK';
  }),
);

const previewStages = computed(() => {
  const wp = workflowPreview.value;
  if (!wp) return [] as Array<{ name: string; role: string }>;
  const raw = (wp.stages ?? wp.nodes ?? wp.approvalNodes ?? []) as Array<Record<string, unknown>>;
  if (!Array.isArray(raw)) return [];
  return raw.map((s, idx) => ({
    name: String(s.nodeName ?? s.stageName ?? s.name ?? `审批节点 #${idx + 1}`),
    role: String(s.approverRole ?? s.role ?? s.assigneeRole ?? ''),
  }));
});

function engineString(profile: ConnectionProfile | null): string | null {
  if (!profile) return null;
  if (typeof profile.dbType === 'string') return profile.dbType;
  return Object.values(profile.dbType)[0] ?? null;
}

function applyAutoFilledDefaults(forceReason = false) {
  const tpl =
    props.activeCustomPlugin?.governanceProvider?.defaultReasonTemplate ||
    props.clientPrefs?.defaultReasonTemplate ||
    props.nonProdPolicy?.defaultReasonTemplate ||
    null;
  const smart = buildSmartTicketDefaults({
    sql: sqlText.value,
    profile: selectedProfile.value,
    env: effectiveEnv.value,
    dbName: dbName.value,
    tabTitle: props.draft?.tabTitle ?? null,
    reasonTemplate: tpl,
  });
  ticketType.value = props.draft?.ticketType || smart.ticketType;
  if (forceReason || !reason.value.trim()) {
    reason.value = smart.reason;
  }
  if (!rollbackSqlText.value.trim() && smart.rollbackSqlText) {
    rollbackSqlText.value = smart.rollbackSqlText;
    showRollback.value = true;
  }
}

function resetCustomExtraFields() {
  for (const k of Object.keys(customExtraFields)) {
    delete customExtraFields[k];
  }
  customRequestPreview.value = null;
  const gp = props.activeCustomPlugin?.governanceProvider;
  if (!gp) return;
  const merged = resolvePluginFieldsForConnection(gp, props.draft?.sourceProfile?.id ?? null);
  for (const [k, v] of Object.entries(merged)) {
    customExtraFields[k] = v;
  }
  // Auto-align Archery syntaxType with detected ticketType (DDL=1, DML=2)
  if (gp.preset === 'archery') {
    customExtraFields.syntaxType = ticketType.value === 'DDL_CHANGE' ? 1 : 2;
  }
}

async function handleToggleRequestPreview() {
  if (!isCustomWebhookActive.value || !props.activeCustomPlugin) return;
  if (customRequestPreview.value) {
    customRequestPreview.value = null;
    return;
  }
  loadingRequestPreview.value = true;
  try {
    const useRecord =
      isTargetNonProd.value &&
      recordOnly.value &&
      Boolean(props.activeCustomPlugin.governanceProvider?.recordChangePath?.trim());
    customRequestPreview.value = await pacerCustomPluginInvoke({
      pluginId: props.activeCustomPlugin.id,
      action: 'preview',
      payload: {
        ...customExtraFields,
        previewAction: useRecord ? 'record_change' : 'submit',
        instanceId: customExtraFields.instanceId ?? selectedInstanceId.value,
        connectionName: selectedProfile.value?.name || props.draft?.sourceProfile?.name || '',
        dbName: dbName.value.trim() || null,
        dbType: engineString(selectedProfile.value ?? props.draft?.sourceProfile ?? null) || 'mysql',
        env: effectiveEnv.value,
        ticketType: ticketType.value,
        reason: reason.value.trim(),
        sql: sqlText.value.trim(),
        sqlText: sqlText.value.trim(),
        rollbackSql: rollbackSqlText.value.trim() || null,
        rollbackSqlText: rollbackSqlText.value.trim() || null,
        expectedRows: expectedRows.value ?? null,
        recordOnly: useRecord,
      },
    });
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    loadingRequestPreview.value = false;
  }
}

async function loadThirdPartyRemoteMeta() {
  if (!isCustomWebhookActive.value || !props.activeCustomPlugin) return;
  const gp = props.activeCustomPlugin.governanceProvider;
  if (!gp?.instancesPath && !gp?.groupsPath) return;

  loadingRemoteMeta.value = true;
  remoteInstances.value = [];
  remoteGroups.value = [];
  try {
    const tasks: Array<Promise<void>> = [];
    if (gp.instancesPath) {
      tasks.push(
        pacerCustomPluginInvoke({
          pluginId: props.activeCustomPlugin.id,
          action: 'list_instances',
          payload: { ...customExtraFields },
        })
          .then((res) => {
            const list = Array.isArray(res.instances)
              ? (res.instances as Array<{ id: string; name: string; dbType?: string }>)
              : [];
            remoteInstances.value = list;
            // Smart match active local connection name/host if no default instance selected yet
            if (list.length > 0 && !customExtraFields.instanceId && !customExtraFields.instanceName) {
              const srcName = (props.draft?.sourceProfile?.name || '').toLowerCase();
              const matched = list.find((x) => x.name.toLowerCase() === srcName) ?? list[0];
              const numId = Number(matched.id);
              if (Number.isFinite(numId)) customExtraFields.instanceId = numId;
              customExtraFields.instanceName = matched.name;
            }
          })
          .catch(() => {
            // Keep configured defaults usable if remote discovery fails
          }),
      );
    }
    if (gp.groupsPath) {
      tasks.push(
        pacerCustomPluginInvoke({
          pluginId: props.activeCustomPlugin.id,
          action: 'list_groups',
          payload: { ...customExtraFields },
        })
          .then((res) => {
            const list = Array.isArray(res.groups)
              ? (res.groups as Array<{ id: string; name: string }>)
              : [];
            remoteGroups.value = list;
            if (list.length > 0 && !customExtraFields.groupId) {
              const first = list[0];
              const numId = Number(first.id);
              if (Number.isFinite(numId)) customExtraFields.groupId = numId;
              customExtraFields.groupName = first.name;
            }
          })
          .catch(() => {
            // Keep configured defaults usable
          }),
      );
    }
    await Promise.all(tasks);
  } finally {
    loadingRemoteMeta.value = false;
  }
}

function handlePickRemoteInstance(val: string) {
  const found = remoteInstances.value.find((x) => x.id === val);
  if (!found) return;
  const numId = Number(found.id);
  if (Number.isFinite(numId)) customExtraFields.instanceId = numId;
  customExtraFields.instanceName = found.name;
}

function handlePickRemoteGroup(val: string) {
  const found = remoteGroups.value.find((x) => x.id === val);
  if (!found) return;
  const numId = Number(found.id);
  if (Number.isFinite(numId)) customExtraFields.groupId = numId;
  customExtraFields.groupName = found.name;
}

watch(
  () => [props.visible, props.draft] as const,
  ([vis, d]) => {
    if (!vis) return;
    errorMsg.value = '';
    auditChecked.value = false;
    auditViolations.value = [];
    dryRunResult.value = null;
    workflowPreview.value = null;

    let targetProfileId = '';
    if (d?.profileId && props.managedConnections.some((p) => p.id === d.profileId)) {
      targetProfileId = d.profileId;
    } else if (d?.instanceId) {
      const match = props.managedConnections.find(
        (p) => getPacerManagedInfo(p)?.instanceId === d.instanceId,
      );
      if (match) targetProfileId = match.id;
    } else if (d?.sourceProfile && !isPacerManagedProfile(d.sourceProfile)) {
      // Check persisted local connection -> server instance binding first!
      const boundId = props.clientPrefs?.localInstanceBindings?.[d.sourceProfile.id];
      if (boundId) {
        const match = props.managedConnections.find(
          (p) => getPacerManagedInfo(p)?.instanceId === boundId,
        );
        if (match) targetProfileId = match.id;
      }
      // If still unbound and on a non-prod local connection, default straight to non-prod change-record mode!
      if (!targetProfileId && isNonProdEnv(d.sourceProfile.env)) {
        targetProfileId = LOCAL_RECORD_SENTINEL;
      }
    }
    if (!targetProfileId && props.managedConnections.length > 0) {
      targetProfileId = props.managedConnections[0].id;
    } else if (!targetProfileId && d?.sourceProfile && isNonProdEnv(d.sourceProfile.env)) {
      targetProfileId = LOCAL_RECORD_SENTINEL;
    }

    selectedProfileId.value = targetProfileId;
    const directDbFallback =
      d?.sourceProfile && !isPacerManagedProfile(d.sourceProfile)
        ? getDirectConfig(d.sourceProfile).database || ''
        : '';
    dbName.value = d?.dbName || directDbFallback || '';
    sqlText.value = d?.sqlText || '';
    rollbackSqlText.value = d?.rollbackSqlText || '';
    showRollback.value = Boolean(d?.rollbackSqlText?.trim());
    reason.value = d?.reason || '';
    expectedRows.value = d?.maxExportRows ?? undefined;
    recordOnly.value = Boolean(
      !isCustomWebhookActive.value &&
        (d?.recordOnly ||
          targetProfileId === LOCAL_RECORD_SENTINEL ||
          (isNonProdEnv(selectedProfile.value?.env ?? d?.sourceProfile?.env) &&
            props.nonProdPolicy?.recordOnlyMode)),
    );

    applyAutoFilledDefaults(false);
    resetCustomExtraFields();
    if (isCustomWebhookActive.value) {
      void loadThirdPartyRemoteMeta();
    }

    if (
      sqlText.value.trim() &&
      (isCustomWebhookActive.value
        ? hasCustomAuditEndpoint.value
        : Boolean(selectedInstanceId.value || isLocalRecordTarget.value))
    ) {
      void runPreflightChecks();
    }
  },
  { immediate: true },
);

watch(ticketType, (next) => {
  if (isCustomWebhookActive.value && props.activeCustomPlugin?.governanceProvider?.preset === 'archery') {
    customExtraFields.syntaxType = next === 'DDL_CHANGE' ? 1 : 2;
  }
});

async function runPreflightChecks() {
  const sql = sqlText.value.trim();
  if (!sql) {
    errorMsg.value = '请输入需要变更的 SQL 脚本';
    return;
  }

  checking.value = true;
  errorMsg.value = '';
  try {
    if (isCustomWebhookActive.value && props.activeCustomPlugin) {
      if (!hasCustomAuditEndpoint.value) {
        auditChecked.value = true;
        auditViolations.value = [];
        return;
      }
      const auditData = await pacerCustomPluginInvoke({
        pluginId: props.activeCustomPlugin.id,
        action: 'audit',
        payload: {
          ...customExtraFields,
          sql,
          sqlText: sql,
          dbName: dbName.value.trim() || null,
          dbType: engineString(selectedProfile.value ?? props.draft?.sourceProfile ?? null) || 'mysql',
          env: effectiveEnv.value,
          connectionName: selectedProfile.value?.name || props.draft?.sourceProfile?.name || '',
        },
      });
      auditChecked.value = true;
      const rawList = (auditData.violations ??
        auditData.results ??
        auditData.items ??
        (Array.isArray(auditData.data) ? auditData.data : [])) as Array<Record<string, unknown>>;
      auditViolations.value = Array.isArray(rawList)
        ? rawList.map((v) => ({
            level: String(v.level ?? v.severity ?? 'WARN'),
            ruleName: String(v.ruleName ?? v.ruleCode ?? v.code ?? '平台规范'),
            message: String(v.message ?? v.description ?? ''),
          }))
        : [];
      return;
    }

    const instId = selectedInstanceId.value;
    const tasks: Array<Promise<unknown>> = [
      pacerAuditCheck(sql, engineString(selectedProfile.value), effectiveEnv.value),
    ];
    if (instId) {
      tasks.push(pacerDryRun(instId, dbName.value.trim() || null, sql));
      tasks.push(
        pacerPreviewWorkflow(instId, {
          ticketType: ticketType.value,
          expectedRows: expectedRows.value ?? null,
          sqlSnippet: sql.slice(0, 600),
        }),
      );
    }

    const [auditRes, dryRes, wfRes] = await Promise.allSettled(tasks);

    if (auditRes && auditRes.status === 'fulfilled') {
      auditChecked.value = true;
      const data = (auditRes.value ?? {}) as Record<string, unknown>;
      const rawList = (data.violations ?? data.results ?? data.items ?? (Array.isArray(data) ? data : [])) as Array<
        Record<string, unknown>
      >;
      auditViolations.value = Array.isArray(rawList)
        ? rawList.map((v) => ({
            level: String(v.level ?? v.severity ?? 'WARN'),
            ruleName: String(v.ruleName ?? v.ruleCode ?? v.code ?? '审核规则'),
            message: String(v.message ?? v.description ?? v.suggestion ?? ''),
          }))
        : [];
    }

    if (dryRes && dryRes.status === 'fulfilled') {
      const dr = dryRes.value as PacerDryRunResultDto;
      dryRunResult.value = dr;
      if (expectedRows.value === undefined && Number.isFinite(dr.totalActualRows) && dr.totalActualRows >= 0) {
        expectedRows.value = dr.totalActualRows;
      }
    }

    if (wfRes && wfRes.status === 'fulfilled') {
      workflowPreview.value = wfRes.value as Record<string, unknown>;
      if (workflowPreview.value?.recordOnly === true) {
        recordOnly.value = true;
      }
    }
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    checking.value = false;
  }
}

const canSubmit = computed(() => {
  if (submitting.value || !sqlText.value.trim()) return false;
  if (isCustomWebhookActive.value) return true;
  if (isLocalRecordTarget.value) return isTargetNonProd.value;
  return Boolean(selectedInstanceId.value);
});

function saveSubmittedSqlToFavorites(sql: string, titleHint: string) {
  try {
    const raw = localStorage.getItem('pacergrip.snippets');
    const existing = raw ? (JSON.parse(raw) as Array<{ id: string; title: string; category: string; sql: string }>) : [];
    const entry = {
      id: `custom-ticket-${Date.now()}`,
      title: titleHint.slice(0, 36) || '工单收藏 SQL',
      category: ticketType.value === 'DATA_EXPORT' ? '异步导出' : '工单收藏',
      sql,
    };
    const merged = [entry, ...existing.filter((x) => x.sql.trim() !== sql.trim())].slice(0, 100);
    localStorage.setItem('pacergrip.snippets', JSON.stringify(merged));
    localStorage.setItem('pacer.cloudFavoriteSqls.v1', JSON.stringify(merged));
  } catch {
    // Non-fatal storage error
  }
}

async function handleSubmit() {
  const sql = sqlText.value.trim();
  if (!sql) {
    errorMsg.value = '变更 SQL 不能为空';
    return;
  }
  if (!reason.value.trim()) {
    applyAutoFilledDefaults(true);
  }
  const rsn = reason.value.trim();

  submitting.value = true;
  errorMsg.value = '';
  try {
    if (syncToFavoriteSql.value) {
      saveSubmittedSqlToFavorites(sql, rsn);
    }

    // Path 0: In-place PR Resubmit when resubmitTicketId is supplied
    if (props.draft?.resubmitTicketId && !isCustomWebhookActive.value) {
      await pacerTicketAction({
        ticketId: props.draft.resubmitTicketId,
        action: 'resubmit',
        sqlText: sql,
        rollbackSqlText: rollbackSqlText.value.trim() || undefined,
        reason: rsn,
        expectedRows: expectedRows.value ?? undefined,
      });
      emit('notify', `工单 #${props.draft.resubmitTicketId} 已原地修订并重新提交审批`, 'info');
      emit('submitted', {
        id: props.draft.resubmitTicketId,
        businessKey: props.draft.resubmitTicketId,
        instanceId: selectedInstanceId.value,
        status: 'AUDITING',
        reason: rsn,
        dbName: dbName.value.trim() || null,
      });
      return;
    }
    // Path 1: Third-Party Declarative Governance Plugin (Archery / Yearning / SQLE / Bytebase / Custom HTTP)
    if (isCustomWebhookActive.value && props.activeCustomPlugin) {
      const useRecord =
        isTargetNonProd.value &&
        recordOnly.value &&
        Boolean(props.activeCustomPlugin.governanceProvider?.recordChangePath?.trim());
      const res = await pacerCustomPluginInvoke({
        pluginId: props.activeCustomPlugin.id,
        action: useRecord ? 'record_change' : 'submit',
        payload: {
          ...customExtraFields,
          instanceId: customExtraFields.instanceId ?? selectedInstanceId.value,
          connectionName: selectedProfile.value?.name || props.draft?.sourceProfile?.name || '',
          dbName: dbName.value.trim() || null,
          dbType: engineString(selectedProfile.value ?? props.draft?.sourceProfile ?? null) || 'mysql',
          env: effectiveEnv.value,
          ticketType: ticketType.value,
          reason: rsn,
          sql,
          sqlText: sql,
          rollbackSql: rollbackSqlText.value.trim() || null,
          rollbackSqlText: rollbackSqlText.value.trim() || null,
          expectedRows: expectedRows.value ?? null,
          recordOnly: useRecord,
        },
      });
      const ticketId = res.ticketId ? String(res.ticketId) : null;
      const ticketUrl = res.ticketUrl ? String(res.ticketUrl) : null;
      const fallbackMsg = useRecord
        ? `已向「${props.activeCustomPlugin.name}」上报非生产修改记录${ticketId ? ` (#${ticketId})` : ''}`
        : `已按配置提交至「${props.activeCustomPlugin.name}」${ticketId ? ` (工单 #${ticketId})` : ''}`;
      const msg = res.message ? `${String(res.message)}${ticketId ? ` (#${ticketId})` : ''}` : fallbackMsg;
      // Persist per-local-connection target binding when checked so future 1-click submits route accurately!
      const srcProf = props.draft?.sourceProfile;
      if (
        rememberConnectionBinding.value &&
        srcProf &&
        !isPacerManagedProfile(srcProf) &&
        props.activeCustomPlugin.governanceProvider
      ) {
        const patch: Record<string, unknown> = {};
        if (customExtraFields.instanceId !== undefined && customExtraFields.instanceId !== '') {
          patch.instanceId = customExtraFields.instanceId;
        }
        if (customExtraFields.instanceName !== undefined && customExtraFields.instanceName !== '') {
          patch.instanceName = customExtraFields.instanceName;
        }
        if (customExtraFields.groupId !== undefined && customExtraFields.groupId !== '') {
          patch.groupId = customExtraFields.groupId;
        }
        if (customExtraFields.groupName !== undefined && customExtraFields.groupName !== '') {
          patch.groupName = customExtraFields.groupName;
        }
        if (customExtraFields.projectName !== undefined && customExtraFields.projectName !== '') {
          patch.projectName = customExtraFields.projectName;
        }
        if (Object.keys(patch).length > 0) {
          void saveGovernancePlugin({
            ...props.activeCustomPlugin,
            governanceProvider: {
              ...props.activeCustomPlugin.governanceProvider,
              connectionBindings: {
                ...(props.activeCustomPlugin.governanceProvider.connectionBindings ?? {}),
                [srcProf.id]: patch,
              },
            },
          })
            .then((nextList) => emit('plugins-updated', nextList))
            .catch(() => {
              // Never block ticket submission result on binding persistence
            });
        }
      }
      emit('notify', msg, 'info');
      emit('custom-submitted', {
        pluginId: props.activeCustomPlugin.id,
        pluginName: props.activeCustomPlugin.name,
        ticketId,
        ticketUrl,
        message: msg,
      });
      return;
    }

    // Path 2: Non-Production Local Change Record (Auto-Approved Record-Only!)
    if (isLocalRecordTarget.value || (isTargetNonProd.value && recordOnly.value && !selectedInstanceId.value)) {
      const ticket = await pacerRecordChange({
        instanceId: selectedInstanceId.value,
        connectionName: props.draft?.sourceProfile?.name || selectedProfile.value?.name || '本地测试库',
        dbType: engineString(selectedProfile.value) || 'mysql',
        env: effectiveEnv.value,
        dbName: dbName.value.trim() || null,
        ticketType: ticketType.value,
        reason: rsn,
        sqlText: sql,
        rollbackSqlText: rollbackSqlText.value.trim() || null,
        affectedRows: expectedRows.value ?? null,
        executionStatus: 'EXECUTED',
        clientSource: 'Pacer Desktop',
      });
      emit('notify', `非生产环境 [${effectiveEnv.value}] 默认审核通过，已留存修改记录 (#${ticket.businessKey || ticket.id})`, 'info');
      emit('submitted', ticket);
      return;
    }

    // Path 3: Standard Pacer Ticket Submit (with optional recordOnly flag for non-prod)
    const instId = selectedInstanceId.value;
    if (!instId) {
      errorMsg.value = '请选择目标托管实例（非生产测试库也可选择「非生产免审留痕」）';
      return;
    }
    const ticket = await pacerSubmitTicket({
      instanceId: instId,
      dbName: dbName.value.trim() || null,
      ticketType: ticketType.value,
      reason: rsn,
      sqlText: sql,
      expectedRows: expectedRows.value ?? null,
      rollbackSqlText: rollbackSqlText.value.trim() || null,
      recordOnly: isTargetNonProd.value && recordOnly.value ? true : undefined,
    });
    const autoText =
      ticket.status === 'EXECUTED'
        ? `非生产环境 [${effectiveEnv.value}] 已默认审核通过并留存修改记录 (#${ticket.businessKey || ticket.id})`
        : ticket.status === 'APPROVED'
          ? `测试环境已自动审核通过并进入执行队列 (#${ticket.businessKey || ticket.id})`
          : `工单已提交 (#${ticket.businessKey || ticket.id})，正在打开流程进度视图`;
    emit('notify', autoText, 'info');
    emit('submitted', ticket);
  } catch (err) {
    errorMsg.value = parsePacerError(err).message;
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card pacer-ticket-modal">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 8px; font-weight: 600">
          <span>
            {{
              isCustomWebhookActive
                ? `提交审核 · ${activeCustomPlugin?.name}`
                : isLocalRecordTarget || (isTargetNonProd && recordOnly)
                  ? '非生产免审留痕 · 一键上报修改记录'
                  : '一键提交 SQL 审核工单'
            }}
          </span>
          <span class="pill" :class="getEnvPillClass(effectiveEnv)">
            {{ effectiveEnv }}
          </span>
          <span v-if="isServerAutoApproveForTarget" class="pill pill-dev">
            非生产默认审核通过
          </span>
        </div>
        <div style="display: flex; align-items: center; gap: 6px">
          <button class="btn btn-sm" @click="emit('open-plugin-hub')">插件与免审策略</button>
          <button class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <div class="modal-body pacer-ticket-body">
        <div v-if="draft?.interceptNotice" class="pacer-banner tone-info">
          <strong>治理安全拦截：</strong>{{ draft.interceptNotice }}
        </div>
        <div v-if="isServerAutoApproveForTarget" class="pacer-banner tone-success">
          <strong>非生产环境免审直通：</strong>当前目标为 <strong>{{ effectiveEnv }}</strong> 非生产环境，服务端已配置默认审核通过策略，提交并通过基础校验后无需人工等待，自动放行并完整留存修改记录。
        </div>
        <div v-if="errorMsg" class="pacer-banner tone-error">
          {{ errorMsg }}
        </div>

        <!-- Target Selector Row -->
        <div v-if="isCustomWebhookActive" class="pacer-banner tone-info" style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
          <div>
            <strong>当前第三方提交通道：{{ activeCustomPlugin?.name }}</strong>
            <span class="pill pill-neutral" style="margin-left: 6px">{{ customPlatformLabel }}</span>
            <span style="margin-left: 8px; font-family: var(--font-mono); font-size: 11px">
              {{ activeCustomPlugin?.governanceProvider?.serverUrl }}{{ activeCustomPlugin?.governanceProvider?.submitPath }}
            </span>
          </div>
          <button class="btn btn-sm" @click="emit('open-plugin-hub')">切换平台 / 修改默认配置</button>
        </div>

        <div class="pacer-ticket-grid-3">
          <div v-if="!isCustomWebhookActive">
            <label class="form-label">目标审核实例 / 通道</label>
            <select v-model="selectedProfileId" class="field">
              <option v-if="draft?.sourceProfile && isNonProdEnv(draft.sourceProfile.env)" :value="LOCAL_RECORD_SENTINEL">
                [本地直连留痕] {{ draft.sourceProfile.name }} ({{ draft.sourceProfile.env }} · 默认通过)
              </option>
              <option v-for="p in managedConnections" :key="p.id" :value="p.id">
                {{ p.name }} [{{ p.env }}]
              </option>
              <option v-if="managedConnections.length === 0 && (!draft?.sourceProfile || !isNonProdEnv(draft.sourceProfile.env))" value="">
                暂无可用托管实例（请先同步或在插件中心绑定）
              </option>
            </select>
          </div>
          <div v-else>
            <label class="form-label">
              目标平台实例
              <span v-if="loadingRemoteMeta" style="color: var(--text-muted)">(拉取中...)</span>
            </label>
            <select
              v-if="remoteInstances.length > 0"
              class="field"
              :value="String(customExtraFields.instanceId ?? customExtraFields.instanceName ?? '')"
              @change="handlePickRemoteInstance(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="inst in remoteInstances" :key="inst.id" :value="inst.id">
                {{ inst.name }} (#{{ inst.id }} · {{ inst.dbType || 'db' }})
              </option>
            </select>
            <input
              v-else
              class="field"
              :value="String(customExtraFields.instanceName ?? customExtraFields.instanceId ?? draft?.sourceProfile?.name ?? '')"
              placeholder="沿用插件默认实例配置"
              @input="
                (() => {
                  const v = ($event.target as HTMLInputElement).value;
                  const n = Number(v);
                  if (v.trim() !== '' && Number.isFinite(n) && activeCustomPlugin?.governanceProvider?.preset === 'archery') {
                    customExtraFields.instanceId = n;
                  } else {
                    customExtraFields.instanceName = v;
                  }
                })()
              "
            />
          </div>
          <div>
            <label class="form-label">目标数据库 / Schema</label>
            <input
              v-model="dbName"
              class="field"
              list="pacer-ticket-db-list"
              placeholder="例如 order_db"
            />
            <datalist id="pacer-ticket-db-list">
              <option v-for="d in availableDbs" :key="d.name" :value="d.name" />
            </datalist>
          </div>
          <div>
            <label class="form-label">工单类型</label>
            <select v-model="ticketType" class="field">
              <option value="DML_CHANGE">DML 数据变更</option>
              <option value="DDL_CHANGE">DDL 结构变更</option>
              <option value="SQL_AUDIT">SQL 审核发布</option>
              <option value="DATA_EXPORT">加密异步数据导出</option>
            </select>
          </div>
        </div>

        <div v-if="ticketType === 'DATA_EXPORT'" class="pacer-banner tone-info">
          <strong>加密异步导出模式：</strong>提交审批通过后由企业端异步执行只读导出，自动应用敏感列动态脱敏并生成 AES-256 加密 ZIP 归档。
        </div>

        <div v-if="draft?.reviewComments && draft.reviewComments.length > 0" class="pacer-preflight-card">
          <div class="pacer-preflight-head">
            <strong>审批人 PR 行级 SQL 批注参考 ({{ draft.reviewComments.length }})</strong>
            <span class="pill pill-test">原地修改后可直接重提审批</span>
          </div>
          <div class="pacer-violation-list">
            <div v-for="(rc, idx) in draft.reviewComments" :key="String(rc.id ?? idx)" class="pacer-violation-row">
              <span class="pill pill-test">L{{ rc.lineNumber ?? 1 }}</span>
              <strong>{{ rc.authorName || '审批人' }}</strong>
              <span style="color: var(--text-secondary)">{{ rc.content }}</span>
            </div>
          </div>
        </div>

        <!-- Third-Party Platform Specific Parameters (Auto-Pre-Filled From Plugin Config) -->
        <div v-if="isCustomWebhookActive && (customExtraSpecs.length > 0 || remoteGroups.length > 0)" class="pacer-preflight-card">
          <div class="pacer-preflight-head">
            <strong>{{ activeCustomPlugin?.name }} 提交参数（已按插件默认配置自动填充）</strong>
            <span style="font-size: 11px; color: var(--text-muted)">可直接一键提交，或按本次需求微调</span>
          </div>
          <div class="pacer-ticket-grid-3">
            <div v-if="remoteGroups.length > 0">
              <label class="form-label">远端资源组 (group_id)</label>
              <select
                class="field"
                :value="String(customExtraFields.groupId ?? '')"
                @change="handlePickRemoteGroup(($event.target as HTMLSelectElement).value)"
              >
                <option v-for="g in remoteGroups" :key="g.id" :value="g.id">
                  {{ g.name }} (#{{ g.id }})
                </option>
              </select>
            </div>
            <template v-for="spec in customExtraSpecs" :key="spec.key">
              <div
                v-if="
                  !(spec.key === 'instanceId' && remoteInstances.length > 0) &&
                  !(spec.key === 'instanceName' && remoteInstances.length > 0) &&
                  !(spec.key === 'groupId' && remoteGroups.length > 0) &&
                  !(spec.key === 'groupName' && remoteGroups.length > 0)
                "
              >
                <label class="form-label">{{ spec.label }}</label>
                <label v-if="spec.type === 'boolean'" class="pacer-record-only-check" style="padding: 5px 9px">
                  <input
                    type="checkbox"
                    :checked="Boolean(customExtraFields[spec.key])"
                    @change="customExtraFields[spec.key] = ($event.target as HTMLInputElement).checked"
                  />
                  <span>{{ Boolean(customExtraFields[spec.key]) ? '开启' : '关闭' }}</span>
                </label>
                <select
                  v-else-if="spec.type === 'select'"
                  class="field"
                  :value="customExtraFields[spec.key] ?? ''"
                  @change="
                    (() => {
                      const raw = ($event.target as HTMLSelectElement).value;
                      const num = Number(raw);
                      customExtraFields[spec.key] =
                        typeof spec.options?.[0]?.value === 'number' && Number.isFinite(num) ? num : raw;
                    })()
                  "
                >
                  <option v-for="opt in spec.options" :key="String(opt.value)" :value="opt.value">
                    {{ opt.label }}
                  </option>
                </select>
                <input
                  v-else-if="spec.type === 'number'"
                  type="number"
                  class="field"
                  :placeholder="spec.placeholder"
                  :value="customExtraFields[spec.key] ?? ''"
                  @input="
                    (() => {
                      const raw = ($event.target as HTMLInputElement).value;
                      const num = Number(raw);
                      customExtraFields[spec.key] = raw.trim() !== '' && Number.isFinite(num) ? num : raw;
                    })()
                  "
                />
                <input
                  v-else
                  type="text"
                  class="field"
                  :placeholder="spec.placeholder"
                  :value="String(customExtraFields[spec.key] ?? '')"
                  @input="customExtraFields[spec.key] = ($event.target as HTMLInputElement).value"
                />
              </div>
            </template>
          </div>
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; padding-top: 4px; border-top: 1px solid var(--border-subtle)">
            <label
              v-if="draft?.sourceProfile && !isPacerManagedProfile(draft.sourceProfile)"
              style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px; color: var(--text-secondary); cursor: pointer"
            >
              <input v-model="rememberConnectionBinding" type="checkbox" />
              <span>记住本地连接「{{ draft.sourceProfile.name }}」与此平台目标实例的绑定（下次一键直达）</span>
            </label>
            <button
              type="button"
              class="cell-inline-btn"
              :disabled="loadingRequestPreview"
              @click="handleToggleRequestPreview"
            >
              {{ customRequestPreview ? '收起实际请求报文' : loadingRequestPreview ? '渲染预览中...' : '预览实际提交报文 (JSON/Form)' }}
            </button>
          </div>
          <pre
            v-if="customRequestPreview"
            style="margin: 0; max-height: 150px; overflow: auto; padding: 8px 10px; border-radius: 6px; background: var(--bg-editor); border: 1px solid var(--border); font-family: var(--font-mono); font-size: 11px; white-space: pre-wrap; word-break: break-all"
          >{{ `${customRequestPreview.method} ${customRequestPreview.url}\n` + JSON.stringify({ headers: customRequestPreview.headers, body: customRequestPreview.body }, null, 2) }}</pre>
        </div>

        <!-- Reason + Expected Rows -->
        <div class="pacer-ticket-grid-reason">
          <div style="flex: 1">
            <div class="pacer-label-row">
              <label class="form-label" style="margin: 0">变更原因 / 默认自动生成 <span style="color: var(--prod)">*</span></label>
              <button class="cell-inline-btn" @click="applyAutoFilledDefaults(true)">按 SQL 重填默认说明</button>
            </div>
            <input
              v-model="reason"
              class="field"
              placeholder="已根据 SQL 自动填充默认说明，可直接使用或微调..."
            />
          </div>
          <div style="width: 140px">
            <label class="form-label">预计影响行数</label>
            <input
              v-model.number="expectedRows"
              type="number"
              min="0"
              class="field"
              placeholder="预检自动填充"
            />
          </div>
        </div>

        <!-- Non-Prod Record-Only Toggle -->
        <label
          v-if="
            isTargetNonProd &&
            (!isCustomWebhookActive || Boolean(activeCustomPlugin?.governanceProvider?.recordChangePath?.trim()))
          "
          class="pacer-record-only-check"
        >
          <input v-model="recordOnly" type="checkbox" :disabled="isLocalRecordTarget" />
          <span>
            <strong>仅留存修改记录（默认审核通过，不重复在服务端执行 SQL）</strong>
            — 适合 SIT / UAT / DEV / TEST 本地直接调试修改后归档留痕
          </span>
        </label>

        <!-- SQL Textarea -->
        <div>
          <div class="pacer-label-row">
            <label class="form-label" style="margin: 0">变更 SQL 脚本 <span style="color: var(--prod)">*</span></label>
            <div style="display: flex; gap: 8px; align-items: center">
              <button class="cell-inline-btn" @click="showRollback = !showRollback">
                {{ showRollback ? '收起回滚 SQL' : '+ 附加回滚 SQL' }}
              </button>
              <button
                v-if="!isCustomWebhookActive || hasCustomAuditEndpoint"
                class="btn btn-sm"
                :disabled="checking"
                @click="runPreflightChecks"
              >
                {{
                  checking
                    ? '安全预检中...'
                    : isCustomWebhookActive
                      ? `${activeCustomPlugin?.name} 预检`
                      : '合规审查 + 预执行 + 审批流预览'
                }}
              </button>
            </div>
          </div>
          <textarea
            v-model="sqlText"
            class="field pacer-sql-area"
            rows="6"
            placeholder="输入待审批执行的 DML / DDL SQL 语句..."
          />
        </div>

        <div v-if="showRollback">
          <label class="form-label">回滚方案 SQL（已尝试自动生成建议，可按需调整）</label>
          <textarea
            v-model="rollbackSqlText"
            class="field pacer-sql-area"
            rows="3"
            placeholder="输入回滚 SQL 以便异常时一键恢复..."
          />
        </div>

        <!-- Preflight Results Panel -->
        <div v-if="checking || auditChecked || dryRunResult || workflowPreview" class="pacer-preflight-card">
          <div class="pacer-preflight-head">
            <strong>提交前安全预检报告</strong>
            <span v-if="checking" class="pill pill-test">正在执行规则审计与预演...</span>
            <span v-else-if="blockingViolations.length > 0" class="pill pill-prod">
              发现 {{ blockingViolations.length }} 项阻断级违规
            </span>
            <span v-else-if="dryRunResult?.passed" class="pill pill-dev">
              预检通过 · 预计影响 {{ dryRunResult.totalActualRows }} 行
            </span>
            <span v-else class="pill pill-dev">规则校验已通过</span>
          </div>

          <!-- Workflow Routing Preview -->
          <div v-if="workflowPreview" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <span>匹配审批流程：<strong>{{ workflowPreview.templateName || workflowPreview.workflowTemplateName || '默认审批流' }}</strong></span>
              <span v-if="workflowPreview.autoExecute" class="pill pill-dev">
                {{ workflowPreview.recordOnly ? '非生产免审 · 仅留存修改记录' : '测试环境自动审核通过' }}
              </span>
              <span v-else-if="workflowPreview.matchedRule || workflowPreview.routingReason" class="pill pill-neutral">
                {{ workflowPreview.matchedRule || workflowPreview.routingReason }}
              </span>
            </div>
            <div v-if="previewStages.length > 0" class="pacer-mini-stepper">
              <template v-for="(st, i) in previewStages" :key="i">
                <span v-if="i > 0" class="pacer-mini-arrow">→</span>
                <span class="pacer-mini-step" :class="{ done: i === 0 || workflowPreview.autoExecute }">
                  {{ st.name }}<template v-if="st.role"> ({{ st.role }})</template>
                </span>
              </template>
            </div>
          </div>

          <!-- Audit Violations -->
          <div v-if="auditViolations.length > 0" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <strong>SQL 规则审计 ({{ auditViolations.length }})</strong>
            </div>
            <div class="pacer-violation-list">
              <div
                v-for="(v, idx) in auditViolations"
                :key="idx"
                class="pacer-violation-row"
              >
                <span
                  class="pill"
                  :class="v.level.toUpperCase() === 'ERROR' || v.level.toUpperCase() === 'CRITICAL' ? 'pill-prod' : 'pill-test'"
                >
                  {{ v.level }}
                </span>
                <strong>{{ v.ruleName }}</strong>
                <span style="color: var(--text-secondary)">{{ v.message }}</span>
              </div>
            </div>
          </div>

          <!-- Dry-Run Summary -->
          <div v-if="dryRunResult" class="pacer-preview-block">
            <div class="pacer-preview-sub">
              <strong>Dry-Run 影响行数预演</strong>
              <span style="font-size: 11.5px; color: var(--text-secondary)">
                {{ dryRunResult.summaryMessage || `共 ${dryRunResult.totalStatements} 条语句，预估影响 ${dryRunResult.totalActualRows} 行` }}
              </span>
            </div>
            <div v-if="dryRunResult.items.length > 0" class="pacer-dryrun-table-wrap">
              <table class="designer-table">
                <thead>
                  <tr>
                    <th style="width: 38px">#</th>
                    <th style="width: 78px">类型</th>
                    <th>语句摘要</th>
                    <th style="width: 82px; text-align: right">预估影响</th>
                    <th style="width: 74px">结果</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="it in dryRunResult.items" :key="it.index">
                    <td>{{ it.index }}</td>
                    <td>{{ it.statementType || (it.dml ? 'DML' : 'SQL') }}</td>
                    <td style="font-family: var(--font-mono); font-size: 11px; max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap" :title="it.sqlSnippet || ''">
                      {{ it.sqlSnippet || '-' }}
                    </td>
                    <td style="text-align: right; font-variant-numeric: tabular-nums">
                      {{ it.actualRows ?? it.expectedRows ?? '-' }}
                    </td>
                    <td>
                      <span class="pill" :class="it.status === 'FAILED' || it.status === 'ERROR' ? 'pill-prod' : 'pill-dev'">
                        {{ it.status || 'PASS' }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
      </div>

      <div class="modal-footer">
        <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 11.5px; color: var(--text-secondary); cursor: pointer; margin-right: 10px">
          <input v-model="syncToFavoriteSql" type="checkbox" />
          <span>同时同步至收藏 SQL</span>
        </label>
        <span style="margin-right: auto; font-size: 11.5px; color: var(--text-muted)">
          {{
            isCustomWebhookActive
              ? activeCustomPlugin?.governanceProvider?.listTicketsPath?.trim()
                ? `将按「${activeCustomPlugin?.name}」配置提交，提交后可在流程进度中心查看或跳转原平台`
                : `将按「${activeCustomPlugin?.name}」配置一键提交并输出外部工单链接`
              : isLocalRecordTarget || (isTargetNonProd && recordOnly)
                ? '提交后将立即自动审核通过并归档为修改留痕记录'
                : '已自动填充默认内容，提交后可在「流程进度中心」实时追踪状态'
          }}
        </span>
        <button class="btn" @click="emit('close')">取消</button>
        <button
          class="btn btn-primary"
          :disabled="!canSubmit"
          @click="handleSubmit"
        >
          {{
            submitting
              ? '提交中...'
              : isCustomWebhookActive
                ? `⚡ 按配置提交至 ${activeCustomPlugin?.name}`
                : isLocalRecordTarget || (isTargetNonProd && recordOnly)
                  ? '一键默认通过并留存记录'
                  : '⚡ 确认一键提交审核'
          }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pacer-ticket-modal {
  width: min(840px, 95vw);
  max-height: 90vh;
  display: flex;
  flex-direction: column;
}
.pacer-ticket-body {
  display: flex;
  flex-direction: column;
  gap: 11px;
  overflow-y: auto;
  padding: 14px 16px;
}
.pacer-banner {
  padding: 9px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
  border: 1px solid var(--border);
}
.pacer-banner.tone-info {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.25);
}
.pacer-banner.tone-success {
  background: var(--dev-bg);
  color: var(--dev);
  border-color: rgba(36, 158, 72, 0.28);
}
.pacer-banner.tone-error {
  background: var(--prod-bg);
  color: var(--prod);
  border-color: rgba(255, 59, 48, 0.25);
}
.pacer-ticket-grid-3 {
  display: grid;
  grid-template-columns: 1.45fr 1fr 0.9fr;
  gap: 10px;
}
.pacer-ticket-grid-reason {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}
.pacer-record-only-check {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 8px 11px;
  border-radius: 8px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  font-size: 12px;
  cursor: pointer;
}
.pacer-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 5px;
}
.pacer-sql-area {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
  resize: vertical;
  min-height: 82px;
}
.pacer-preflight-card {
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  padding: 11px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pacer-preflight-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
}
.pacer-preview-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.pacer-preview-sub {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  flex-wrap: wrap;
}
.pacer-mini-stepper {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 11.5px;
}
.pacer-mini-step {
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  color: var(--text-primary);
}
.pacer-mini-step.done {
  background: var(--dev-bg);
  color: var(--dev);
  border-color: transparent;
}
.pacer-mini-arrow {
  color: var(--text-muted);
}
.pacer-violation-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.pacer-violation-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  flex-wrap: wrap;
}
.pacer-dryrun-table-wrap {
  max-height: 160px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-editor);
}
</style>
