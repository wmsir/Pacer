import { computed, ref, watch, type ComputedRef, type Ref } from 'vue';
import {
  getEffectivePacerInstanceId,
  getHybridProxyInfo,
  getPacerManagedInfo,
  isPacerManagedProfile,
  isServerProxiedProfile,
  isTauriRuntime,
  isThirdPartyGovernancePlugin,
  listColumns,
  listConnections,
  listExtensions,
  normalizeLocalDbType,
  openExternalUrl,
  pacerAuditCheck,
  pacerCloudBackupMeta,
  pacerCustomPluginInvoke,
  pacerGetClientPrefs,
  pacerGetNonProdPolicy,
  pacerGetSession,
  pacerPendingApprovals,
  pacerRecordChange,
  pacerSaveClientPrefs,
  pacerSubmitTicket,
  pacerSyncInstances,
  pacerTicketWorkbench,
  parsePacerError,
  setProfileProxyMode,
  type CloudBackupRestoreResultDto,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type ExtensionMeta,
  type LocalPluginManifest,
  type McpStatusDto,
  type NonProdGovernancePolicyDto,
  type PacerClientPrefsDto,
  type PacerSessionDto,
  type PacerSqlTicketDto,
  type PacerSyncResultDto,
  type TableMeta,
} from '../api/ipc';
import { buildSmartTicketDefaults, isNonProdEnv } from '../utils/pacerDefaults';
import { resolvePluginFieldsForConnection } from '../utils/governancePresets';
import type { PacerTicketDraftContext } from '../components/PacerTicketSubmitModal.vue';
import type { ConsoleLogEntry, ResultTabItem } from '../components/ResultGrid.vue';
import type { ConnectionHealthInfo } from '../components/DatabaseTree.vue';

export interface GovernanceWorkspaceTabLike {
  id: string;
  title: string;
  profileId: string;
  dbName: string;
  content: string;
  cursor: { selectedText: string };
}

export interface GovernanceWorkspaceContext {
  connections: Ref<ConnectionProfile[]>;
  localPlugins: Ref<LocalPluginManifest[]>;
  extensions: Ref<ExtensionMeta[]>;
  activeProjectId: Ref<string>;
  selectedProfileId: Ref<string>;
  selectedDbName: Ref<string>;
  activeTab: ComputedRef<GovernanceWorkspaceTabLike | null>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  resultTabs: Ref<ResultTabItem[]>;
  activeResultTabId: Ref<string>;
  rawDatabasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  connHealthByProfile: Record<string, ConnectionHealthInfo>;
  busy: Ref<boolean>;
  engineKeyOf: (profile: ConnectionProfile) => string;
  setStatus: (msg: string, isError?: boolean) => void;
  showToast: (
    msg: string,
    tone?: 'info' | 'warn' | 'error',
    duration?: number,
    action?: { label: string; onClick: () => void },
  ) => void;
  appendLog: (line: string, level?: ConsoleLogEntry['level'], profileName?: string) => void;
  pushProjectLog: (opts: {
    projectId?: string | null;
    profileId?: string;
    profileName: string;
    dbName?: string;
    level: ConsoleLogEntry['level'];
    summary: string;
    detail?: string;
    durationMs?: number;
  }) => void;
  openServiceTab: (tab: 'result' | 'output' | 'ddl' | 'history' | 'problems') => void;
  openConnectionModal: (profile: ConnectionProfile | null) => void;
  refreshProjectsAndConnections: () => Promise<void>;
  refreshActiveConnections: () => Promise<void>;
  handleTestProfile: (profile: ConnectionProfile) => Promise<void>;
  createNewConsoleTab: (initialSql?: string, profileId?: string, dbName?: string, customTitle?: string) => void;
}

export function useGovernanceWorkspace(ctx: GovernanceWorkspaceContext) {
  const pacerSession = ref<PacerSessionDto | null>(null);
  const pacerPendingCount = ref<number>(0);
  const pacerExecutingCount = ref<number>(0);
  const pacerServerModalOpen = ref(false);
  const pacerServerModalNotice = ref<string | null>(null);
  const pacerServerModalSection = ref<'overview' | 'drivers'>('overview');
  const localDriversModalOpen = ref(false);
  const localDriversInitialDbType = ref<string | null>(null);
  const localDriversVersion = ref(0);
  const mcpServerModalOpen = ref(false);
  const mcpStatus = ref<McpStatusDto | null>(null);
  const streamingImportWizardOpen = ref(false);
  const streamingImportContext = ref<{
    connectionId: string;
    connectionName: string;
    database: string;
    tableName: string;
    tableColumns: ColumnMeta[];
  }>({
    connectionId: '',
    connectionName: '',
    database: '',
    tableName: '',
    tableColumns: [],
  });
  const pacerServerPreset = ref<{
    serverUrl?: string;
    tenantId?: string;
    allowInsecureLanHttp?: boolean;
  } | null>(null);
  const pacerWorkflowOpen = ref(false);
  const pacerWorkflowFocusTicketId = ref<string | null>(null);
  const pacerWorkflowInitialScope = ref<'ALL' | 'MY_SUBMIT' | 'PENDING_ME'>('ALL');
  const pacerTicketModalOpen = ref(false);
  const pacerTicketDraft = ref<PacerTicketDraftContext | null>(null);
  const pacerPluginHubOpen = ref(false);
  const pacerPluginHubTab = ref<'plugins' | 'policy' | 'bindings'>('plugins');
  const pacerSyncing = ref(false);
  const pacerQuickAuditing = ref(false);
  const pacerOneClickSubmitting = ref(false);
  const pacerClientPrefs = ref<PacerClientPrefsDto>({
    pluginEnabled: true,
    activePluginId: null,
    directAuditMode: 'audit_and_record_non_prod',
    defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
    oneClickSkipModalNonProd: true,
    localInstanceBindings: {},
    savedServers: [],
  });
  const pacerNonProdPolicy = ref<NonProdGovernancePolicyDto>({
    autoApproveNonProdEnabled: false,
    recordClientChangesEnabled: true,
    recordOnlyMode: false,
    blockOnAuditError: true,
    autoApproveEnvs: ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL'],
    defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
  });
  let pacerPollTimer: number | null = null;

  const managedConnections = computed(() =>
    ctx.connections.value.filter((c) => isPacerManagedProfile(c)),
  );

  const activeCustomGovernancePlugin = computed(() => {
    const aid = pacerClientPrefs.value.activePluginId;
    if (!aid) return null;
    return (
      ctx.localPlugins.value.find((p) => p.id === aid && isThirdPartyGovernancePlugin(p)) ?? null
    );
  });

  const activeCustomPluginSession = ref<{
    connected: boolean;
    authType: string;
    username?: string | null;
  } | null>(null);

  async function refreshActiveCustomPluginSession() {
    const plg = activeCustomGovernancePlugin.value;
    if (!plg || !isTauriRuntime()) {
      activeCustomPluginSession.value = null;
      return;
    }
    try {
      const res = await pacerCustomPluginInvoke({ pluginId: plg.id, action: 'session' });
      activeCustomPluginSession.value = {
        connected: Boolean(res.connected),
        authType: String(res.authType ?? plg.governanceProvider?.authType ?? 'login-token'),
        username: res.username ? String(res.username) : null,
      };
    } catch {
      activeCustomPluginSession.value = {
        connected: (plg.governanceProvider?.authType || '').toLowerCase() === 'none',
        authType: String(plg.governanceProvider?.authType ?? 'login-token'),
        username: null,
      };
    }
  }

  watch(
    () => activeCustomGovernancePlugin.value?.id,
    () => {
      void refreshActiveCustomPluginSession();
    },
    { immediate: true },
  );

  const canUseGovernanceActions = computed(
    () =>
      pacerClientPrefs.value.pluginEnabled &&
      (Boolean(pacerSession.value?.connected) || Boolean(activeCustomGovernancePlugin.value)),
  );

  function stopPacerPoller() {
    if (pacerPollTimer !== null) {
      window.clearInterval(pacerPollTimer);
      pacerPollTimer = null;
    }
  }

  async function pollPacerWorkflowCounts(silent = true) {
    if (!isTauriRuntime() || !pacerSession.value?.connected) return;
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
    try {
      const wb = await pacerTicketWorkbench({ page: 1, size: 1, scope: 'ALL' });
      const prevPending = pacerPendingCount.value;
      const nextPending = wb.statusCounts?.pendingMe ?? 0;
      pacerPendingCount.value = nextPending;
      pacerExecutingCount.value = wb.statusCounts?.executing ?? 0;
      if (silent && nextPending > prevPending && prevPending >= 0) {
        ctx.showToast(`您有 ${nextPending} 条新的 Pacer 待审批 SQL 工单，可点击顶部「流程进度」查看`, 'info');
      }
    } catch (err) {
      const parsed = parsePacerError(err);
      if (parsed.kind === 'auth') {
        stopPacerPoller();
        if (pacerSession.value) {
          pacerSession.value = { ...pacerSession.value, connected: false, expired: true, user: null };
        }
        pacerPendingCount.value = 0;
        pacerExecutingCount.value = 0;
      } else {
        try {
          const list = await pacerPendingApprovals();
          pacerPendingCount.value = list.length;
        } catch {
          // Ignore transient network failures
        }
      }
    }
  }

  function startPacerPoller() {
    stopPacerPoller();
    if (!pacerSession.value?.connected) return;
    if (typeof document !== 'undefined' && document.hidden) return;
    void pollPacerWorkflowCounts(false);
    pacerPollTimer = window.setInterval(() => {
      if (typeof document !== 'undefined' && document.hidden) {
        stopPacerPoller();
        return;
      }
      void pollPacerWorkflowCounts(true);
    }, 30000);
  }

  function handlePacerVisibilityChange() {
    if (typeof document === 'undefined') return;
    if (document.hidden) {
      stopPacerPoller();
    } else if (
      pacerSession.value?.connected &&
      pacerClientPrefs.value.pluginEnabled &&
      pacerPollTimer === null
    ) {
      startPacerPoller();
    }
  }

  async function hydratePacerSession(verifyRemote = true) {
    if (!isTauriRuntime()) return;
    try {
      const prefs = await pacerGetClientPrefs().catch(() => null);
      if (prefs) pacerClientPrefs.value = prefs;
      const prevManaged = managedConnections.value.length;
      const sess = await pacerGetSession(verifyRemote);
      pacerSession.value = sess;
      if (sess.connected) {
        if (sess.managedCount !== prevManaged) {
          await ctx.refreshProjectsAndConnections();
        }
        const [extList, policy] = await Promise.all([
          listExtensions().catch(() => ctx.extensions.value),
          pacerGetNonProdPolicy().catch(() => null),
        ]);
        ctx.extensions.value = extList;
        if (policy) pacerNonProdPolicy.value = policy;
        if (pacerClientPrefs.value.pluginEnabled) {
          startPacerPoller();
        }
      } else {
        stopPacerPoller();
        pacerPendingCount.value = 0;
        pacerExecutingCount.value = 0;
      }
    } catch {
      // Keep desktop standalone mode cleanly usable if server unreachable
    }
  }

  function openPacerServerModal(
    notice?: string | null,
    preset?: { serverUrl?: string; tenantId?: string; allowInsecureLanHttp?: boolean } | null,
    section: 'overview' | 'drivers' = 'overview',
  ) {
    pacerServerModalNotice.value = notice ?? null;
    pacerServerPreset.value = preset ?? null;
    pacerServerModalSection.value = section;
    pacerServerModalOpen.value = true;
  }

  function findMatchingManagedInstanceId(profile: ConnectionProfile): number | null {
    const existing = getEffectivePacerInstanceId(profile);
    if (existing) return existing;
    const bound = pacerClientPrefs.value.localInstanceBindings?.[profile.id];
    if (bound && bound > 0) return bound;
    const targetEngine = ctx.engineKeyOf(profile);
    const targetHost = (profile.fingerprint.host ?? '').trim().toLowerCase();
    const targetPort = profile.fingerprint.port ?? null;
    const exact = managedConnections.value.find((m) => {
      const mh = (m.fingerprint.host ?? '').trim().toLowerCase();
      return (
        ctx.engineKeyOf(m) === targetEngine &&
        Boolean(targetHost) &&
        mh === targetHost &&
        (targetPort === null || m.fingerprint.port === targetPort)
      );
    });
    if (exact) return getPacerManagedInfo(exact)?.instanceId ?? null;
    const sameEngine = managedConnections.value.filter((m) => ctx.engineKeyOf(m) === targetEngine);
    if (sameEngine.length === 1) {
      return getPacerManagedInfo(sameEngine[0])?.instanceId ?? null;
    }
    return null;
  }

  async function handleToggleProfileProxyMode(
    profile: ConnectionProfile,
    useServerProxy: boolean,
  ) {
    if (isPacerManagedProfile(profile)) return;
    if (useServerProxy) {
      if (!pacerSession.value?.connected) {
        openPacerServerModal(
          '请先登录 Pacer 服务端，再将连接切换为「Pacer 服务端纳管代理」模式（免客户端驱动、支持服务端热换驱动）。',
        );
        return;
      }
      const instId = findMatchingManagedInstanceId(profile);
      if (!instId) {
        ctx.openConnectionModal(profile);
        ctx.showToast(
          `请为「${profile.name}」选择要绑定的 Pacer 服务端纳管实例并开启服务端代理`,
          'info',
        );
        return;
      }
      ctx.busy.value = true;
      try {
        const updated = await setProfileProxyMode(profile.id, true, instId);
        ctx.connections.value = await listConnections();
        const prefs = await pacerGetClientPrefs().catch(() => null);
        if (prefs) pacerClientPrefs.value = prefs;
        delete ctx.rawDatabasesByProfile[profile.id];
        for (const k of Object.keys(ctx.tablesByKey)) {
          if (k.startsWith(`${profile.id}:`)) delete ctx.tablesByKey[k];
        }
        await ctx.refreshActiveConnections();
        ctx.showToast(
          `已切换「${updated.name}」为 Pacer 服务端纳管代理（免驱动 · 支持服务端热换驱动）`,
          'info',
        );
        ctx.setStatus(`「${updated.name}」已启用 Pacer 服务端纳管代理通道`);
        void ctx.handleTestProfile(updated);
      } catch (err) {
        const parsed = parsePacerError(err);
        ctx.showToast(`切换服务端代理失败: ${parsed.message}`, 'error');
        ctx.setStatus(`切换服务端代理失败: ${parsed.message}`, true);
      } finally {
        ctx.busy.value = false;
      }
      return;
    }

    ctx.busy.value = true;
    try {
      const updated = await setProfileProxyMode(
        profile.id,
        false,
        getHybridProxyInfo(profile)?.pacerInstanceId ?? null,
      );
      ctx.connections.value = await listConnections();
      delete ctx.rawDatabasesByProfile[profile.id];
      for (const k of Object.keys(ctx.tablesByKey)) {
        if (k.startsWith(`${profile.id}:`)) delete ctx.tablesByKey[k];
      }
      await ctx.refreshActiveConnections();
      ctx.showToast(`已将「${updated.name}」切回本地直连模式`, 'info');
      ctx.setStatus(`「${updated.name}」已切换为本地直连模式`);
    } catch (err) {
      const msg = parsePacerError(err).message;
      ctx.showToast(`切回本地直连失败: ${msg}`, 'error');
      ctx.setStatus(`切回本地直连失败: ${msg}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleServerDriversUpdated() {
    await ctx.refreshActiveConnections();
    for (const c of ctx.connections.value) {
      if (isServerProxiedProfile(c) && ctx.connHealthByProfile[c.id]?.status === 'error') {
        delete ctx.connHealthByProfile[c.id];
      }
    }
    ctx.setStatus('服务端驱动已热更新，桌面端无需重装立即生效');
  }

  function openLocalDriversModal(dbType?: string | null) {
    localDriversInitialDbType.value = dbType ? normalizeLocalDbType(dbType) : null;
    localDriversModalOpen.value = true;
  }

  function openMcpServerModal() {
    mcpServerModalOpen.value = true;
  }

  async function openStreamingImportWizard() {
    const activeRes =
      ctx.resultTabs.value.find((tab) => tab.id === ctx.activeResultTabId.value) ??
      ctx.resultTabs.value[0] ??
      null;
    const connId =
      activeRes?.profileId || ctx.activeTab.value?.profileId || ctx.connections.value[0]?.id || '';
    const conn = ctx.connections.value.find((c) => c.id === connId);
    const dbName = activeRes?.dbName || ctx.activeTab.value?.dbName || 'main';
    const tblName = activeRes?.sourceTable || activeRes?.availableTables?.[0] || '';
    if (!connId || !conn) {
      ctx.showToast('请先选择或新建一个数据库连接后再打开流式导入向导', 'warn');
      return;
    }
    let cols: ColumnMeta[] = activeRes?.columnMeta ? [...activeRes.columnMeta] : [];
    if (cols.length === 0 && tblName) {
      try {
        cols = await listColumns(connId, dbName, tblName);
      } catch {
        cols = [];
      }
    }
    streamingImportContext.value = {
      connectionId: connId,
      connectionName: conn.name,
      database: dbName,
      tableName: tblName || 'imported_table',
      tableColumns: cols,
    };
    streamingImportWizardOpen.value = true;
  }

  function handleMcpStatusChanged(next: McpStatusDto) {
    mcpStatus.value = next;
  }

  async function handleLocalDriversUpdated() {
    localDriversVersion.value += 1;
    await ctx.refreshActiveConnections();
    for (const c of ctx.connections.value) {
      if (!isServerProxiedProfile(c) && ctx.connHealthByProfile[c.id]?.status === 'error') {
        delete ctx.connHealthByProfile[c.id];
      }
    }
    ctx.setStatus('本地驱动配置已更新，重新连接立即生效');
  }

  function openPacerPluginHub(tab: 'plugins' | 'policy' | 'bindings' = 'plugins') {
    pacerPluginHubTab.value = tab;
    pacerPluginHubOpen.value = true;
  }

  function openPacerWorkflow(
    initialScope: 'ALL' | 'MY_SUBMIT' | 'PENDING_ME' = 'ALL',
    ticketId: string | null = null,
  ) {
    if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
      openPacerServerModal('请先登录 Pacer 企业治理平台（或启用外部平台插件），登录后即可查看全部流程进度。');
      return;
    }
    pacerWorkflowInitialScope.value = initialScope;
    pacerWorkflowFocusTicketId.value = ticketId;
    pacerWorkflowOpen.value = true;
  }

  function openPacerTicketSubmit(draft?: Partial<PacerTicketDraftContext>) {
    if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
      openPacerServerModal('提交 SQL 审核工单前请先登录 Pacer 服务端或启用外部治理平台插件。');
      return;
    }
    const activeProf = ctx.activeProfile.value;
    const boundId = activeProf ? pacerClientPrefs.value.localInstanceBindings?.[activeProf.id] : undefined;
    const fallbackProfileId =
      draft?.profileId || (isPacerManagedProfile(activeProf) ? activeProf!.id : '');
    const fallbackSql =
      draft?.sqlText ??
      (ctx.activeTab.value?.cursor.selectedText.trim() || ctx.activeTab.value?.content.trim() || '');
    pacerTicketDraft.value = {
      profileId: fallbackProfileId,
      sourceProfile: draft?.sourceProfile ?? activeProf ?? null,
      instanceId: draft?.instanceId ?? boundId,
      dbName: draft?.dbName ?? ctx.activeTab.value?.dbName ?? ctx.selectedDbName.value ?? '',
      tabTitle: draft?.tabTitle ?? ctx.activeTab.value?.title ?? '',
      sqlText: fallbackSql,
      rollbackSqlText: draft?.rollbackSqlText,
      reason: draft?.reason,
      ticketType: draft?.ticketType,
      interceptNotice: draft?.interceptNotice,
      recordOnly: draft?.recordOnly,
    };
    pacerTicketModalOpen.value = true;
  }

  async function handleQuickServerAuditSql() {
    const tab = ctx.activeTab.value;
    const sql = (tab?.cursor.selectedText.trim() || tab?.content.trim() || '').trim();
    if (!sql) {
      ctx.showToast('当前编辑器为空，没有可校验的 SQL 语句', 'warn');
      return;
    }
    if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
      openPacerServerModal('请先登录 Pacer 治理平台（或启用外部平台插件）即可对任意本地/托管 SQL 执行服务端规范校验。');
      return;
    }
    const prof = ctx.activeProfile.value;
    const dbType = prof ? ctx.engineKeyOf(prof) : 'mysql';
    const envStr = prof?.env ?? 'DEV';

    pacerQuickAuditing.value = true;
    try {
      let data: Record<string, unknown>;
      if (activeCustomGovernancePlugin.value) {
        const gp = activeCustomGovernancePlugin.value.governanceProvider;
        if (activeCustomPluginSession.value && !activeCustomPluginSession.value.connected) {
          ctx.showToast(`请先在插件中心登录或配置「${activeCustomGovernancePlugin.value.name}」的访问凭据`, 'warn');
          openPacerPluginHub('plugins');
          return;
        }
        if (!gp?.auditPath?.trim()) {
          ctx.showToast(
            `当前第三方平台「${activeCustomGovernancePlugin.value.name}」未配置独立 SQL 校验接口，可直接点击「⚡ 一键提审」按配置提交`,
            'info',
          );
          return;
        }
        const resolvedFields = resolvePluginFieldsForConnection(gp, prof?.id ?? null);
        data = await pacerCustomPluginInvoke({
          pluginId: activeCustomGovernancePlugin.value.id,
          action: 'audit',
          payload: {
            ...resolvedFields,
            sql,
            sqlText: sql,
            dbType,
            env: envStr,
            dbName: tab?.dbName || ctx.selectedDbName.value || null,
            connectionName: prof?.name || '',
          },
        });
      } else {
        data = await pacerAuditCheck(sql, dbType, envStr);
      }
      const rawList = (data.violations ?? data.results ?? data.items ?? (Array.isArray(data) ? data : [])) as Array<
        Record<string, unknown>
      >;
      const violations = Array.isArray(rawList) ? rawList : [];
      const blocking = violations.filter((v) =>
        ['ERROR', 'CRITICAL', 'BLOCK'].includes(String(v.level ?? v.severity ?? '').toUpperCase()),
      );
      const warnings = violations.length - blocking.length;
      const summaryText =
        violations.length === 0
          ? `服务端 SQL 规范校验通过（${envStr} · 0 项违规）`
          : `服务端 SQL 校验发现 ${blocking.length} 项阻断级错误、${warnings} 项规范告警`;
      const detailLines = violations
        .map((v, i) => `${i + 1}. [${v.level ?? v.severity ?? 'WARN'}] ${v.ruleName ?? v.code ?? '规则'}: ${v.message ?? v.description ?? ''}`)
        .join('\n');

      ctx.pushProjectLog({
        projectId: prof?.projectId || ctx.activeProjectId.value,
        profileId: prof?.id,
        profileName: prof?.name || '服务端规范校验',
        dbName: tab?.dbName || undefined,
        level: blocking.length > 0 ? 'error' : warnings > 0 ? 'warn' : 'success',
        summary: summaryText,
        detail: detailLines || '全部 SQL 规范规则检查通过，可放心执行或一键提交审核。',
      });
      if (violations.length > 0) {
        ctx.openServiceTab('output');
      }
      ctx.showToast(summaryText, blocking.length > 0 ? 'error' : warnings > 0 ? 'warn' : 'info');
      ctx.setStatus(summaryText, blocking.length > 0);
    } catch (err) {
      const parsed = parsePacerError(err);
      if (parsed.kind === 'auth') {
        if (activeCustomGovernancePlugin.value) {
          ctx.showToast(parsed.message, 'warn');
          openPacerPluginHub('plugins');
        } else {
          openPacerServerModal(parsed.message);
        }
      } else {
        ctx.showToast(`服务端校验失败: ${parsed.message}`, 'error');
      }
    } finally {
      pacerQuickAuditing.value = false;
    }
  }

  async function handleOneClickSubmitAudit() {
    const tab = ctx.activeTab.value;
    const sql = (tab?.cursor.selectedText.trim() || tab?.content.trim() || '').trim();
    if (!sql) {
      ctx.showToast('当前编辑器为空，请先输入或选中要提交审核的 SQL', 'warn');
      return;
    }
    if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
      openPacerServerModal('登录后即可使用「⚡ 一键提审」，自动填充默认内容并同步流程进度。');
      return;
    }

    const prof = ctx.activeProfile.value;
    const dbName = tab?.dbName || ctx.selectedDbName.value || '';
    const envStr = String(prof?.env || 'DEV').toUpperCase();
    const tpl =
      activeCustomGovernancePlugin.value?.governanceProvider?.defaultReasonTemplate ||
      pacerClientPrefs.value.defaultReasonTemplate ||
      pacerNonProdPolicy.value.defaultReasonTemplate;
    const smart = buildSmartTicketDefaults({
      sql,
      profile: prof,
      env: envStr,
      dbName,
      tabTitle: tab?.title,
      reasonTemplate: tpl,
    });

    if (activeCustomGovernancePlugin.value) {
      const plg = activeCustomGovernancePlugin.value;
      const gp = plg.governanceProvider;
      if (activeCustomPluginSession.value && !activeCustomPluginSession.value.connected) {
        ctx.showToast(`请先登录或填入「${plg.name}」的访问凭据，然后再一键提交`, 'warn');
        openPacerPluginHub('plugins');
        return;
      }
      const resolvedFields = resolvePluginFieldsForConnection(gp, prof?.id ?? null);
      const plgEnvs = (gp?.autoApproveEnvs ?? ['DEV', 'SIT', 'UAT', 'TEST']).map((x) => x.toUpperCase());
      const canFastCustomSubmit =
        Boolean(gp?.submitPath?.trim()) &&
        pacerClientPrefs.value.oneClickSkipModalNonProd &&
        isNonProdEnv(envStr) &&
        (plgEnvs.length === 0 || plgEnvs.includes(envStr));

      if (canFastCustomSubmit && gp) {
        pacerOneClickSubmitting.value = true;
        try {
          if (gp.auditPath?.trim()) {
            const auditData = await pacerCustomPluginInvoke({
              pluginId: plg.id,
              action: 'audit',
              payload: {
                ...resolvedFields,
                sql,
                sqlText: sql,
                dbName: dbName || null,
                dbType: prof ? ctx.engineKeyOf(prof) : 'mysql',
                env: envStr,
                connectionName: prof?.name || '',
              },
            }).catch(() => null);
            const rawViol = auditData
              ? ((auditData.violations ?? auditData.results ?? auditData.items ?? []) as Array<Record<string, unknown>>)
              : [];
            const hasBlocking =
              Array.isArray(rawViol) &&
              rawViol.some((v) =>
                ['ERROR', 'CRITICAL', 'BLOCK'].includes(String(v.level ?? v.severity ?? '').toUpperCase()),
              );
            if (hasBlocking) {
              openPacerTicketSubmit({
                sqlText: sql,
                reason: smart.reason,
                rollbackSqlText: smart.rollbackSqlText,
                ticketType: smart.ticketType,
                interceptNotice: `「${plg.name}」SQL 预检发现阻断级规范问题，已自动填好默认参数，请核对后提交。`,
              });
              return;
            }
          }

          const useRecord = Boolean(gp.recordChangePath?.trim() && gp.autoRecordNonProdDirect);
          const submitRes = await pacerCustomPluginInvoke({
            pluginId: plg.id,
            action: useRecord ? 'record_change' : 'submit',
            payload: {
              ...resolvedFields,
              connectionName: prof?.name || '',
              dbName: dbName || null,
              dbType: prof ? ctx.engineKeyOf(prof) : 'mysql',
              env: envStr,
              ticketType: smart.ticketType,
              reason: smart.reason,
              sql,
              sqlText: sql,
              rollbackSql: smart.rollbackSqlText || null,
              rollbackSqlText: smart.rollbackSqlText || null,
              recordOnly: useRecord,
            },
          });
          const tid = submitRes.ticketId ? String(submitRes.ticketId) : null;
          const turl = submitRes.ticketUrl ? String(submitRes.ticketUrl) : null;
          const okMsg = `⚡ 已按配置一键提交至「${plg.name}」${tid ? ` (#${tid})` : ''}`;
          ctx.showToast(
            okMsg,
            'info',
            turl ? 7000 : 4500,
            turl ? { label: '打开外部工单 ↗', onClick: () => void openExternalUrl(turl) } : undefined,
          );
          ctx.setStatus(turl ? `${okMsg} · ${turl}` : okMsg);
          ctx.pushProjectLog({
            projectId: prof?.projectId || ctx.activeProjectId.value,
            profileId: prof?.id,
            profileName: plg.name,
            dbName: dbName || undefined,
            level: 'success',
            summary: okMsg,
            detail: turl ? `外部工单链接：${turl}` : `目标地址：${gp.serverUrl}${gp.submitPath}`,
          });
          return;
        } catch (err) {
          const parsed = parsePacerError(err);
          if (parsed.kind === 'auth') {
            ctx.showToast(parsed.message, 'warn');
            openPacerPluginHub('plugins');
            return;
          }
        } finally {
          pacerOneClickSubmitting.value = false;
        }
      }

      openPacerTicketSubmit({
        sqlText: sql,
        reason: smart.reason,
        rollbackSqlText: smart.rollbackSqlText,
        ticketType: smart.ticketType,
      });
      return;
    }

    const managedInfo = getPacerManagedInfo(prof);
    const boundInstId = prof ? pacerClientPrefs.value.localInstanceBindings?.[prof.id] : undefined;
    const targetInstanceId = getEffectivePacerInstanceId(prof) ?? boundInstId ?? null;
    const nonProdEnvs = (pacerNonProdPolicy.value.autoApproveEnvs ?? []).map((x) => x.toUpperCase());
    const canFastAutoRecord =
      !activeCustomGovernancePlugin.value &&
      Boolean(pacerSession.value?.connected) &&
      pacerClientPrefs.value.oneClickSkipModalNonProd &&
      isNonProdEnv(envStr) &&
      nonProdEnvs.includes(envStr) &&
      ((!managedInfo && pacerNonProdPolicy.value.recordClientChangesEnabled) ||
        (Boolean(targetInstanceId) && pacerNonProdPolicy.value.autoApproveNonProdEnabled));

    if (canFastAutoRecord) {
      pacerOneClickSubmitting.value = true;
      try {
        const auditData = await pacerAuditCheck(
          sql,
          prof ? ctx.engineKeyOf(prof) : 'mysql',
          envStr,
        ).catch(() => null);
        const rawViol = auditData
          ? ((auditData.violations ?? auditData.results ?? auditData.items ?? []) as Array<Record<string, unknown>>)
          : [];
        const hasBlocking =
          Array.isArray(rawViol) &&
          rawViol.some((v) =>
            ['ERROR', 'CRITICAL', 'BLOCK'].includes(String(v.level ?? v.severity ?? '').toUpperCase()),
          );
        if (hasBlocking && pacerNonProdPolicy.value.blockOnAuditError) {
          openPacerTicketSubmit({
            sqlText: sql,
            reason: smart.reason,
            rollbackSqlText: smart.rollbackSqlText,
            ticketType: smart.ticketType,
            interceptNotice: '服务端规则预检发现阻断级规范问题，已为您自动填好默认表单，请核对修改后再提交。',
          });
          return;
        }

        if (!managedInfo && (!targetInstanceId || pacerNonProdPolicy.value.recordOnlyMode)) {
          const ticket = await pacerRecordChange({
            instanceId: targetInstanceId,
            connectionName: prof?.name || '本地测试库',
            dbType: prof ? ctx.engineKeyOf(prof) : 'mysql',
            env: envStr,
            dbName: dbName || null,
            ticketType: smart.ticketType,
            reason: smart.reason,
            sqlText: sql,
            rollbackSqlText: smart.rollbackSqlText || null,
            executionStatus: 'EXECUTED',
            clientSource: 'Pacer Desktop (One-Click)',
          });
          ctx.showToast(
            `⚡ 非生产 [${envStr}] 一键提交成功：已默认审核通过并留存修改记录 (#${ticket.businessKey || ticket.id})`,
            'info',
          );
          ctx.setStatus(`非生产 [${envStr}] 默认审核通过并留痕 · #${ticket.businessKey || ticket.id}`);
          void pollPacerWorkflowCounts(false);
          return;
        }

        if (targetInstanceId) {
          const ticket = await pacerSubmitTicket({
            instanceId: targetInstanceId,
            dbName: dbName || null,
            ticketType: smart.ticketType,
            reason: smart.reason,
            sqlText: sql,
            rollbackSqlText: smart.rollbackSqlText || null,
            recordOnly: pacerNonProdPolicy.value.recordOnlyMode ? true : undefined,
          });
          ctx.showToast(
            `⚡ 非生产 [${envStr}] 一键提交成功 (#${ticket.businessKey || ticket.id})：${ticket.status === 'EXECUTED' ? '已默认通过并留存记录' : '已自动进入执行队列'}`,
            'info',
          );
          ctx.setStatus(`一键提交成功 · #${ticket.businessKey || ticket.id}`);
          void pollPacerWorkflowCounts(false);
          return;
        }
      } catch (err) {
        const parsed = parsePacerError(err);
        if (parsed.kind === 'auth') {
          openPacerServerModal(parsed.message);
          return;
        }
      } finally {
        pacerOneClickSubmitting.value = false;
      }
    }

    openPacerTicketSubmit({
      sqlText: sql,
      reason: smart.reason,
      rollbackSqlText: smart.rollbackSqlText,
      ticketType: smart.ticketType,
    });
  }

  function recordNonProdDirectChangeInBackground(
    profile: ConnectionProfile,
    dbName: string,
    sqlText: string,
    affectedRows: number,
    durationMs: number,
    failed: boolean,
  ) {
    if (
      !pacerClientPrefs.value.pluginEnabled ||
      pacerClientPrefs.value.directAuditMode === 'off' ||
      isPacerManagedProfile(profile) ||
      !isNonProdEnv(profile.env)
    ) {
      return;
    }
    const envStr = String(profile.env).toUpperCase();

    const customPlg = activeCustomGovernancePlugin.value;
    if (customPlg?.governanceProvider) {
      const gp = customPlg.governanceProvider;
      const allowedCustom = (gp.autoApproveEnvs ?? []).map((x) => x.toUpperCase());
      if (
        gp.autoRecordNonProdDirect &&
        gp.recordChangePath?.trim() &&
        (allowedCustom.length === 0 || allowedCustom.includes(envStr))
      ) {
        const smartCustom = buildSmartTicketDefaults({
          sql: sqlText,
          profile,
          env: envStr,
          dbName,
          reasonTemplate: gp.defaultReasonTemplate || pacerClientPrefs.value.defaultReasonTemplate,
        });
        void pacerCustomPluginInvoke({
          pluginId: customPlg.id,
          action: 'record_change',
          payload: {
            ...resolvePluginFieldsForConnection(gp, profile.id),
            connectionName: profile.name,
            dbType: ctx.engineKeyOf(profile),
            env: envStr,
            dbName: dbName || null,
            ticketType: smartCustom.ticketType,
            reason: smartCustom.reason,
            sql: sqlText,
            sqlText,
            rollbackSql: smartCustom.rollbackSqlText || null,
            rollbackSqlText: smartCustom.rollbackSqlText || null,
            affectedRows,
            durationMs,
            executionStatus: failed ? 'FAILED' : 'EXECUTED',
            recordOnly: true,
          },
        })
          .then((res) => {
            const tid = res.ticketId ? ` (#${String(res.ticketId)})` : '';
            ctx.pushProjectLog({
              projectId: profile.projectId || ctx.activeProjectId.value,
              profileId: profile.id,
              profileName: customPlg.name,
              dbName: dbName || undefined,
              level: 'info',
              summary: `已自动上报非生产 [${envStr}] 修改记录至「${customPlg.name}」${tid}`,
            });
          })
          .catch(() => {});
      }
      return;
    }

    if (!pacerSession.value?.connected || !pacerNonProdPolicy.value.recordClientChangesEnabled) {
      return;
    }
    const allowedEnvs = (pacerNonProdPolicy.value.autoApproveEnvs ?? []).map((x) => x.toUpperCase());
    if (allowedEnvs.length > 0 && !allowedEnvs.includes(envStr)) {
      return;
    }
    const smart = buildSmartTicketDefaults({
      sql: sqlText,
      profile,
      env: envStr,
      dbName,
      reasonTemplate: pacerClientPrefs.value.defaultReasonTemplate,
    });
    const boundInstId = pacerClientPrefs.value.localInstanceBindings?.[profile.id] ?? null;
    void pacerRecordChange({
      instanceId: boundInstId,
      connectionName: profile.name,
      dbType: ctx.engineKeyOf(profile),
      env: envStr,
      dbName: dbName || null,
      ticketType: smart.ticketType,
      reason: smart.reason,
      sqlText,
      rollbackSqlText: smart.rollbackSqlText || null,
      affectedRows,
      durationMs,
      executionStatus: failed ? 'FAILED' : 'EXECUTED',
      clientSource: 'Pacer Desktop (Local Direct)',
    })
      .then((ticket) => {
        ctx.pushProjectLog({
          projectId: profile.projectId || ctx.activeProjectId.value,
          profileId: profile.id,
          profileName: profile.name,
          dbName: dbName || undefined,
          level: 'info',
          summary: `已自动留存非生产 [${envStr}] 修改记录 (#${ticket.businessKey || ticket.id} · 默认审核通过)`,
        });
      })
      .catch(() => {});
  }

  async function handlePacerAuthenticated(payload: {
    session: PacerSessionDto;
    syncedCount: number;
    localMatchCount: number;
  }) {
    pacerSession.value = payload.session;
    pacerServerModalNotice.value = null;
    await ctx.refreshProjectsAndConnections();
    const [extList, prefs, policy] = await Promise.all([
      listExtensions().catch(() => ctx.extensions.value),
      pacerGetClientPrefs().catch(() => null),
      pacerGetNonProdPolicy().catch(() => null),
    ]);
    ctx.extensions.value = extList;
    if (prefs) pacerClientPrefs.value = prefs;
    if (policy) pacerNonProdPolicy.value = policy;
    if (pacerClientPrefs.value.pluginEnabled) {
      startPacerPoller();
    }
    const who = payload.session.user?.realName || payload.session.user?.username || '用户';
    const matchNote =
      payload.localMatchCount > 0
        ? `（检测到 ${payload.localMatchCount} 个本地直连可升级为托管连接）`
        : '';
    const cloudMeta = await pacerCloudBackupMeta().catch(() => null);
    const localDirectCount = ctx.connections.value.filter((c) => !isPacerManagedProfile(c)).length;

    if (cloudMeta?.exists && cloudMeta.connectionCount > 0 && localDirectCount === 0) {
      pacerServerModalNotice.value = `欢迎回来，${who}！检测到您的官方账号在云端备份了 ${cloudMeta.connectionCount} 个数据库连接（含 ${cloudMeta.credentialCount} 条凭据），点击下方「从云端同步到本机」即可立即使用。`;
      pacerServerModalOpen.value = true;
      ctx.showToast(
        `欢迎回来，${who}！检测到云端有 ${cloudMeta.connectionCount} 个连接备份，可一键恢复到本机`,
        'info',
      );
      ctx.setStatus(`已登录官方账号 · 检测到云端 ${cloudMeta.connectionCount} 个连接备份可一键恢复`);
      return;
    }

    const cloudHint =
      cloudMeta?.exists && cloudMeta.connectionCount > 0
        ? `；云端已有 ${cloudMeta.connectionCount} 个连接备份`
        : '';
    ctx.showToast(`欢迎回来，${who}！已同步 ${payload.syncedCount} 个托管数据源${matchNote}${cloudHint}`, 'info');
    ctx.setStatus(`已连接平台账号 · 同步 ${payload.syncedCount} 个托管数据源${cloudHint}`);
    pacerServerModalOpen.value = false;
  }

  async function handleCloudBackupRestored(payload: CloudBackupRestoreResultDto) {
    await ctx.refreshProjectsAndConnections();
    const r = payload.result;
    if (!ctx.selectedProfileId.value && ctx.connections.value.length > 0) {
      ctx.selectedProfileId.value = ctx.connections.value[0].id;
      if (ctx.activeTab.value && !ctx.activeTab.value.profileId) {
        ctx.activeTab.value.profileId = ctx.connections.value[0].id;
      }
    }
    const summary = `已从云端恢复 ${r.importedConnections + r.updatedConnections} 个数据库连接（新增 ${r.importedConnections}、更新 ${r.updatedConnections}，含 ${r.importedCredentials} 条凭据）`;
    ctx.showToast(summary, 'info');
    ctx.setStatus(summary);
    for (const w of r.warnings) {
      ctx.appendLog(w, 'warn');
    }
  }

  async function handleToggleAutoCloudBackup(enabled: boolean) {
    const nextPrefs: PacerClientPrefsDto = {
      ...pacerClientPrefs.value,
      autoCloudBackup: enabled,
    };
    pacerClientPrefs.value = nextPrefs;
    try {
      pacerClientPrefs.value = await pacerSaveClientPrefs(nextPrefs);
      ctx.showToast(
        enabled
          ? '已开启自动云同步：后续保存/修改本地连接将自动加密备份到官方账号云端'
          : '已关闭自动云同步（仍可随时手动点击备份或同步）',
        'info',
      );
    } catch (err) {
      ctx.showToast(`保存云同步设置失败: ${parsePacerError(err).message}`, 'error');
    }
  }

  async function handlePacerSyncInstances() {
    if (!pacerSession.value?.connected || pacerSyncing.value) return;
    pacerSyncing.value = true;
    try {
      const res = await pacerSyncInstances();
      await handlePacerSynced(res);
    } catch (err) {
      const parsed = parsePacerError(err);
      if (parsed.kind === 'auth') {
        openPacerServerModal(parsed.message);
      } else {
        ctx.showToast(`同步托管数据源失败: ${parsed.message}`, 'error');
      }
    } finally {
      pacerSyncing.value = false;
    }
  }

  async function handlePacerSynced(res: PacerSyncResultDto) {
    await ctx.refreshProjectsAndConnections();
    await hydratePacerSession(false);
    ctx.showToast(
      `已同步 ${res.syncedCount} 个 Pacer 托管数据源${res.removedCount > 0 ? `，清理 ${res.removedCount} 个已撤销授权实例` : ''}`,
      'info',
    );
    ctx.setStatus(`Pacer 托管数据源同步完成 (${res.syncedAt})`);
  }

  async function handlePacerLoggedOut(nextSession: PacerSessionDto) {
    stopPacerPoller();
    pacerSession.value = nextSession;
    pacerPendingCount.value = 0;
    pacerExecutingCount.value = 0;
    pacerWorkflowOpen.value = false;
    pacerTicketModalOpen.value = false;
    await ctx.refreshProjectsAndConnections();
    await ctx.refreshActiveConnections();
    ctx.extensions.value = await listExtensions().catch(() => ctx.extensions.value);
    ctx.showToast('已安全退出 Pacer 平台，本地令牌与托管数据源缓存已清除', 'info');
    ctx.setStatus('已退出 Pacer 平台（本地直连工作区不受影响）');
  }

  function handlePacerTicketSubmitted(ticket: PacerSqlTicketDto) {
    pacerTicketModalOpen.value = false;
    openPacerWorkflow('ALL', ticket.id);
    void pollPacerWorkflowCounts(false);
  }

  function handleCustomPluginTicketSubmitted(result: {
    pluginId: string;
    pluginName: string;
    ticketId?: string | null;
    ticketUrl?: string | null;
    message: string;
  }) {
    pacerTicketModalOpen.value = false;
    ctx.setStatus(result.ticketUrl ? `${result.message} · ${result.ticketUrl}` : result.message);
    if (result.ticketUrl) {
      const urlToOpen = result.ticketUrl;
      ctx.showToast(result.message, 'info', 7000, {
        label: '打开外部工单 ↗',
        onClick: () => void openExternalUrl(urlToOpen),
      });
    }
    ctx.pushProjectLog({
      projectId: ctx.activeProfile.value?.projectId || ctx.activeProjectId.value,
      profileId: ctx.activeProfile.value?.id,
      profileName: result.pluginName,
      dbName: ctx.activeTab.value?.dbName || undefined,
      level: 'success',
      summary: result.message,
      detail: result.ticketUrl ? `外部工单链接：${result.ticketUrl}` : undefined,
    });
    if (activeCustomGovernancePlugin.value?.governanceProvider?.listTicketsPath?.trim()) {
      openPacerWorkflow('ALL', result.ticketId ?? null);
    }
  }

  function handleOpenTicketSqlInEditor(payload: {
    instanceId?: number | null;
    dbName?: string | null;
    sqlText: string;
    title: string;
  }) {
    const matchedProfile = payload.instanceId
      ? managedConnections.value.find((c) => getPacerManagedInfo(c)?.instanceId === payload.instanceId)
      : null;
    if (matchedProfile) {
      ctx.selectedProfileId.value = matchedProfile.id;
      if (payload.dbName) ctx.selectedDbName.value = payload.dbName;
    }
    ctx.createNewConsoleTab(
      payload.sqlText,
      matchedProfile?.id,
      payload.dbName ?? undefined,
      payload.title,
    );
  }

  return {
    pacerSession,
    pacerPendingCount,
    pacerExecutingCount,
    pacerServerModalOpen,
    pacerServerModalNotice,
    pacerServerModalSection,
    localDriversModalOpen,
    localDriversInitialDbType,
    localDriversVersion,
    mcpServerModalOpen,
    mcpStatus,
    streamingImportWizardOpen,
    streamingImportContext,
    pacerServerPreset,
    pacerWorkflowOpen,
    pacerWorkflowFocusTicketId,
    pacerWorkflowInitialScope,
    pacerTicketModalOpen,
    pacerTicketDraft,
    pacerPluginHubOpen,
    pacerPluginHubTab,
    pacerSyncing,
    pacerQuickAuditing,
    pacerOneClickSubmitting,
    pacerClientPrefs,
    pacerNonProdPolicy,
    managedConnections,
    activeCustomGovernancePlugin,
    activeCustomPluginSession,
    canUseGovernanceActions,
    refreshActiveCustomPluginSession,
    stopPacerPoller,
    pollPacerWorkflowCounts,
    startPacerPoller,
    handlePacerVisibilityChange,
    hydratePacerSession,
    openPacerServerModal,
    findMatchingManagedInstanceId,
    handleToggleProfileProxyMode,
    handleServerDriversUpdated,
    openLocalDriversModal,
    openMcpServerModal,
    openStreamingImportWizard,
    handleMcpStatusChanged,
    handleLocalDriversUpdated,
    openPacerPluginHub,
    openPacerWorkflow,
    openPacerTicketSubmit,
    handleQuickServerAuditSql,
    handleOneClickSubmitAudit,
    recordNonProdDirectChangeInBackground,
    handlePacerAuthenticated,
    handleCloudBackupRestored,
    handleToggleAutoCloudBackup,
    handlePacerSyncInstances,
    handlePacerSynced,
    handlePacerLoggedOut,
    handlePacerTicketSubmitted,
    handleCustomPluginTicketSubmitted,
    handleOpenTicketSqlInEditor,
  };
}
