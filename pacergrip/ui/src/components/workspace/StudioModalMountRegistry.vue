<script setup lang="ts">
import type {
  CloudBackupRestoreResultDto,
  ColumnMeta,
  ConnectionDraft,
  ConnectionProfile,
  DatabaseMeta,
  ForeignKeyMeta,
  IndexMeta,
  LocalPluginManifest,
  McpStatusDto,
  NonProdGovernancePolicyDto,
  OhosPlatformInfo,
  PacerClientPrefsDto,
  PacerSessionDto,
  PacerSqlTicketDto,
  PacerSyncResultDto,
  ProjectDraft,
  RoutineMeta,
  TableMeta,
  UpdateCheckResultDto,
  WorkspaceInfoDto,
  WorkspaceProject,
} from '../../api/ipc';
import Modals, {
  type ActiveModalKind,
  type DangerModalContext,
  type EncodingModalContext,
  type ParamModalContext,
  type SearchEverywhereItem,
} from '../Modals.vue';
import TableToolsModals, {
  type ActiveToolModalKind,
  type DbToolContext,
  type TableToolContext,
} from '../TableToolsModals.vue';
import AdvancedToolsModals, {
  type AdvancedModalKind,
  type RedisEditorInitialData,
} from '../AdvancedToolsModals.vue';
import ServerMonitorModal from '../ServerMonitorModal.vue';
import ErDiagramModal from '../ErDiagramModal.vue';
import CommercialToolsModals, { type CommercialModalKind } from '../CommercialToolsModals.vue';
import SqlToDocModal, {
  type SqlDocCandidate,
  type SqlToDocContext,
  type SqlToDocSubmitPayload,
} from '../SqlToDocModal.vue';
import UpdateModal from '../UpdateModal.vue';
import PacerServerModal from '../PacerServerModal.vue';
import LocalDriversModal from '../LocalDriversModal.vue';
import McpServerModal from '../McpServerModal.vue';
import ImportWizard from '../ImportWizard.vue';
import PermissionApprovalModal from '../PermissionApprovalModal.vue';
import PacerTicketSubmitModal, {
  type PacerTicketDraftContext,
} from '../PacerTicketSubmitModal.vue';
import PacerWorkflowCenter from '../PacerWorkflowCenter.vue';
import PacerPluginHubModal from '../PacerPluginHubModal.vue';
import CloudTunnelModal from '../CloudTunnelModal.vue';
import VectorAndGraphStudio, { type VectorGraphTab } from '../VectorAndGraphStudio.vue';
import CompetitorMigrationModal from '../CompetitorMigrationModal.vue';
import VisualModifyTableModal from '../VisualModifyTableModal.vue';
import DataDictionaryModal from '../DataDictionaryModal.vue';
import DataSyncReconcilerModal, {
  type DataSyncReconcilerTab,
} from '../DataSyncReconcilerModal.vue';
import ZenithPolicyAndRlsModal, {
  type ZenithPolicyRlsTab,
} from '../ZenithPolicyAndRlsModal.vue';
import ConnectionFolderAndDiagModal, {
  type ConnectionFolderDiagTab,
} from '../ConnectionFolderAndDiagModal.vue';
import type { CompetitorImportResultDto } from '../../api/ipc';
import type { ConnectionHealthInfo } from '../DatabaseTree.vue';
import type { GridMutationPreviewPayload } from '../ResultGrid.vue';

export interface StudioModalRegistryProps {
  activeModal: ActiveModalKind;
  projects: WorkspaceProject[];
  activeProjectId: string;
  editingProject: WorkspaceProject | null;
  editingProfile: ConnectionProfile | null;
  rawDatabasesByProfile: Record<string, DatabaseMeta[]>;
  gridSqlContext: GridMutationPreviewPayload | null;
  encodingModalContext: EncodingModalContext | null;
  dangerContext: DangerModalContext | null;
  paramContext: ParamModalContext | null;
  passwordProfile: ConnectionProfile | null;
  unsavedContext: { title: string; path: string | null } | null;
  searchItems: SearchEverywhereItem[];
  exportedJson: string;
  shortcutsInitialTab: 'keymap' | 'templates';
  maxRowsLimit: number | null;
  activeEngineKey: string;
  connections: ConnectionProfile[];
  pacerSession: PacerSessionDto | null;
  localDriversVersion: number;
  connHealthByProfile: Record<string, ConnectionHealthInfo>;
  busy: boolean;
  activeToolModal: ActiveToolModalKind;
  toolTableContext: TableToolContext | null;
  toolDbContext: DbToolContext | null;
  advancedModalKind: AdvancedModalKind;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  indexesByKey: Record<string, IndexMeta[]>;
  foreignKeysByKey: Record<string, ForeignKeyMeta[]>;
  routinesByKey: Record<string, RoutineMeta[]>;
  advancedInitialProfileId: string;
  advancedInitialDbName: string;
  advancedInitialTableName: string;
  redisEditorInit: RedisEditorInitialData | null;
  serverMonitorVisible: boolean;
  serverMonitorProfile: ConnectionProfile | null;
  erDiagramVisible: boolean;
  erDiagramProfile: ConnectionProfile | null;
  erDiagramDbName: string;
  commercialModalKind: CommercialModalKind;
  commercialProfileId: string;
  commercialDbName: string;
  commercialTableName: string;
  sqlToDocVisible: boolean;
  sqlToDocContext: SqlToDocContext | null;
  openDocCandidates: SqlDocCandidate[];
  workspaceDocCandidates: SqlDocCandidate[];
  recentArchiveDocs: string[];
  sqlToDocSaving: boolean;
  sqlToDocError: string | null;
  sqlToDocNeedsReauth: boolean;
  redisExpireModal: {
    visible: boolean;
    profile: ConnectionProfile | null;
    dbName: string;
    prefix: string;
    ttlSec: number;
  };
  updateModalOpen: boolean;
  checkingUpdate: boolean;
  workspaceInfo: WorkspaceInfoDto | null;
  updateCheckResult: UpdateCheckResultDto | null;
  autoCheckUpdate: boolean;
  updateServerUrl: string;
  pacerServerModalOpen: boolean;
  pacerPendingCount: number;
  pacerServerModalNotice: string | null;
  pacerServerModalSection: 'overview' | 'drivers';
  pacerServerPreset: {
    serverUrl?: string;
    tenantId?: string;
    allowInsecureLanHttp?: boolean;
  } | null;
  pacerClientPrefs: PacerClientPrefsDto;
  pacerNonProdPolicy: NonProdGovernancePolicyDto;
  localDriversModalOpen: boolean;
  localDriversInitialDbType: string | null;
  mcpServerModalOpen: boolean;
  streamingImportWizardOpen: boolean;
  streamingImportContext: {
    connectionId: string;
    connectionName: string;
    database: string;
    tableName: string;
    tableColumns: ColumnMeta[];
  };
  pacerTicketModalOpen: boolean;
  pacerTicketDraft: PacerTicketDraftContext | null;
  managedConnections: ConnectionProfile[];
  activeCustomGovernancePlugin: LocalPluginManifest | null;
  pacerWorkflowOpen: boolean;
  pacerWorkflowFocusTicketId: string | null;
  pacerWorkflowInitialScope: 'ALL' | 'MY_SUBMIT' | 'PENDING_ME';
  pacerPluginHubOpen: boolean;
  pacerPluginHubTab: 'plugins' | 'policy' | 'bindings';
  localPlugins: LocalPluginManifest[];
  ohosPrivacyModalOpen: boolean;
  ohosLegalTab: 'summary' | 'privacy' | 'terms';
  isOhosEnv: boolean;
  ohosPlatformInfo: OhosPlatformInfo | null;
  locale: string;
  cloudTunnelModalOpen: boolean;
  vectorGraphFloatingVisible: boolean;
  vectorGraphInitialProfileId: string;
  vectorGraphInitialDbName: string;
  vectorGraphInitialSql: string;
  vectorGraphInitialTab: VectorGraphTab;
  omniModals?: {
    competitorMigrationVisible: boolean;
    visualModifyVisible: boolean;
    visualModifyProfile: ConnectionProfile | null;
    visualModifyDbName: string;
    visualModifyTableName: string;
    visualModifyTableComment?: string | null;
    dataDictionaryVisible: boolean;
    dataDictionaryProfileId: string;
    dataDictionaryDbName: string;
    dataDictionaryTableFilter?: string;
    dataSyncVisible: boolean;
    dataSyncTab: DataSyncReconcilerTab;
    dataSyncProfileId: string;
    dataSyncDbName: string;
    dataSyncTableName?: string;
    dataSyncSql?: string;
    closeCompetitorMigration: () => void;
    onCompetitorImported: (res: CompetitorImportResultDto) => void;
    closeVisualModify: () => void;
    onExecuteVisualAlter: (payload: {
      statements: string[];
      fullSql: string;
      profileId: string;
      dbName: string;
      tableName: string;
    }) => void;
    onSubmitVisualAlterTicket: (payload: {
      sql: string;
      profileId: string;
      dbName: string;
      reason: string;
    }) => void;
    closeDataDictionary: () => void;
    closeDataSync: () => void;
  };
  zenithModals?: {
    policyRlsVisible: boolean;
    policyRlsTab: ZenithPolicyRlsTab;
    policyRlsProfileId: string;
    policyRlsDbName: string;
    policyRlsSql?: string;
    policyRlsTableName?: string;
    folderDiagVisible: boolean;
    folderDiagTab: ConnectionFolderDiagTab;
    closePolicyRls: () => void;
    closeFolderDiag: () => void;
    onFoldersUpdated: () => void;
  };
  handlers: {
    closeMainModal: () => void;
    openPacerServerModal: (notice?: string | null, preset?: any, sec?: 'overview' | 'drivers') => void;
    openLocalDriversModal: (dbType?: string | null) => void;
    handleSaveProject: (draft: ProjectDraft) => void;
    handleDeleteProject: (projectId: string) => void;
    handleExecuteGridSql: (payload: GridMutationPreviewPayload, editedSql: string) => void;
    handleSaveConnection: (draft: ConnectionDraft, password: string | null, closeAfter: boolean) => void;
    selectEditProfile: (prof: ConnectionProfile | null) => void;
    handleDuplicateProfileInModal: (prof: ConnectionProfile) => void;
    handleDeleteProfileInModal: (prof: ConnectionProfile) => void;
    handleImportDbeaverPath: (path: string, includePasswords: boolean) => void;
    handleImportDbeaverText: (text: string) => void;
    handleExportDbeaverJson: () => void;
    handleExportDbeaverDbp: (includePasswords?: boolean) => void;
    handleExportDbeaverFolder: (includePasswords?: boolean) => void;
    handleExportConnectionsXlsx: (includePasswords?: boolean) => void;
    handleExportPacerBundle: (includePasswords?: boolean, passphrase?: string) => void;
    handleImportPacerBundle: (path: string, passphrase?: string, mergeMode?: 'merge' | 'replace') => void;
    handleModalTestResult: (profileId: string, ok: boolean, message: string, latencyMs?: number) => void;
    handleReloadEncoding: (encoding: string) => void;
    handleConvertEncoding: (encoding: string, hasBom: boolean, lineEnding: 'CRLF' | 'LF') => void;
    confirmDangerExecution: () => void;
    handleConfirmParams: (boundStatements: string[]) => void;
    handleRunParamsRaw: (rawStatements: string[]) => void;
    handleSubmitPassword: (profileId: string, password: string) => void;
    handleSelectSearchItem: (item: SearchEverywhereItem) => void;
    confirmUnsavedSaveClose: () => void;
    confirmUnsavedDiscardClose: () => void;
    setStatus: (msg: string, isError?: boolean) => void;
    showToast: (msg: string, tone?: 'info' | 'warn' | 'error') => void;
    closeToolModal: () => void;
    handleRunToolStatements: (stmts: string[], label: string, pid: string, db: string, refreshDb?: boolean, refreshProfile?: boolean) => void;
    handleSendToolSqlToEditor: (sql: string, pid?: string, db?: string) => void;
    closeAdvancedModal: () => void;
    handleJumpQueryFromTool: (pid: string, db: string, tbl: string) => void;
    handleJumpStructureFromTool: (pid: string, db: string, tbl: string) => void;
    handleSendAdvancedSqlToEditor: (sql: string, pid?: string, db?: string) => void;
    handleRunAdvancedStatements: (stmts: string[], label: string, pid: string, db: string, refreshDb?: boolean) => void;
    closeServerMonitor: () => void;
    handleKillServerSession: (sql: string, label: string, prof: ConnectionProfile) => void;
    closeErDiagram: () => void;
    handleQueryTop100: (prof: ConnectionProfile, db: string, tbl: string) => void;
    handleRunWholeDbOrErdStatements: (stmts: string[], label: string, pid: string, db: string, refreshDb?: boolean) => void;
    closeCommercialModal: () => void;
    handleSendCommercialSqlToEditor: (sql: string, pid?: string, db?: string) => void;
    handleRunCommercialStatements: (stmts: string[], label: string, pid: string, db: string, refreshDb?: boolean) => void;
    closeSqlToDoc: () => void;
    handleConfirmArchiveSqlToDoc: (payload: SqlToDocSubmitPayload) => void;
    clearSqlToDocError: () => void;
    closeRedisExpireModal: () => void;
    confirmRedisPrefixExpire: () => void;
    closeUpdateModal: () => void;
    recheckAppUpdate: () => void;
    handleOpenDownloadUrl: (url: string) => void;
    handleIgnoreUpdateVersion: (ver: string) => void;
    handleUpdateSettings: (payload: { autoCheck: boolean; serverUrl: string }) => void;
    closePacerServerModal: () => void;
    handlePacerAuthenticated: (payload: { session: PacerSessionDto; syncedCount: number; localMatchCount: number }) => void;
    handlePacerSynced: (res: PacerSyncResultDto) => void;
    handlePacerLoggedOut: (nextSession: PacerSessionDto) => void;
    handleServerDriversUpdated: () => void;
    handleCloudBackupRestored: (payload: CloudBackupRestoreResultDto) => void;
    handleToggleAutoCloudBackup: (enabled: boolean) => void;
    openPacerWorkflow: (scope?: 'ALL' | 'MY_SUBMIT' | 'PENDING_ME') => void;
    openPacerPluginHub: (tab?: 'plugins' | 'policy' | 'bindings') => void;
    closeLocalDriversModal: () => void;
    handleLocalDriversUpdated: () => void;
    closeMcpServerModal: () => void;
    handleMcpStatusChanged: (next: McpStatusDto) => void;
    closeStreamingImportWizard: () => void;
    closePacerTicketModal: () => void;
    handlePacerTicketSubmitted: (ticket: PacerSqlTicketDto) => void;
    handleCustomPluginTicketSubmitted: (result: any) => void;
    updateLocalPlugins: (list: LocalPluginManifest[]) => void;
    closePacerWorkflow: () => void;
    openPacerTicketSubmit: (draft?: Partial<PacerTicketDraftContext>) => void;
    handleOpenTicketSqlInEditor: (payload: any) => void;
    handlePacerSyncInstances: () => void;
    updatePacerPendingCount: (cnt: number) => void;
    closePacerPluginHub: () => void;
    updateClientPrefs: (next: PacerClientPrefsDto) => void;
    updateNonProdPolicy: (next: NonProdGovernancePolicyDto) => void;
    refreshActiveCustomPluginSession: () => void;
    openPluginFile: (path: string) => void;
    closeOhosPrivacyModal: () => void;
    setOhosLegalTab: (tab: 'summary' | 'privacy' | 'terms') => void;
    handleOhosWithdrawPrivacy: () => void;
    closeCloudTunnelModal: () => void;
    handleApplyTunnelToConnection: (payload: {
      host: string;
      port: number;
      label: string;
      tunnelId: string;
      kind: 'k8s_port_forward' | 'ssh_proxy_jump';
    }) => void;
    closeVectorGraphFloating: () => void;
    handleOpenVirtualResultTab: (payload: {
      title: string;
      columns: string[];
      rows: Record<string, unknown>[];
      format: string;
    }) => void;
  };
}

const props = defineProps<StudioModalRegistryProps>();
</script>

<template>
  <Modals
    :active-modal="activeModal"
    :projects="projects"
    :active-project-id="activeProjectId"
    :editing-project="editingProject"
    :editing-profile="editingProfile"
    :editing-profile-databases="editingProfile ? (rawDatabasesByProfile[editingProfile.id] ?? []) : []"
    :grid-sql-context="gridSqlContext"
    :encoding-context="encodingModalContext"
    :danger-context="dangerContext"
    :param-context="paramContext"
    :password-profile="passwordProfile"
    :unsaved-context="unsavedContext"
    :search-items="searchItems"
    :exported-json="exportedJson"
    :shortcuts-initial-tab="shortcutsInitialTab"
    :max-rows-limit="maxRowsLimit"
    :engine-key="activeEngineKey"
    :connections="connections"
    :pacer-session="pacerSession"
    :local-drivers-version="localDriversVersion"
    :conn-health-by-profile="connHealthByProfile"
    :busy="busy"
    @close="handlers.closeMainModal"
    @open-pacer-server="(sec) => handlers.openPacerServerModal(null, null, sec || 'overview')"
    @open-local-drivers="(db) => handlers.openLocalDriversModal(db)"
    @save-project="handlers.handleSaveProject"
    @delete-project="handlers.handleDeleteProject"
    @execute-grid-sql="handlers.handleExecuteGridSql"
    @save-connection="handlers.handleSaveConnection"
    @select-edit-profile="handlers.selectEditProfile"
    @new-edit-profile="handlers.selectEditProfile(null)"
    @duplicate-edit-profile="handlers.handleDuplicateProfileInModal"
    @delete-edit-profile="handlers.handleDeleteProfileInModal"
    @import-dbeaver-path="handlers.handleImportDbeaverPath"
    @import-dbeaver-text="handlers.handleImportDbeaverText"
    @export-dbeaver-json="handlers.handleExportDbeaverJson"
    @export-dbeaver-dbp="handlers.handleExportDbeaverDbp"
    @export-dbeaver-folder="handlers.handleExportDbeaverFolder"
    @export-connections-xlsx="handlers.handleExportConnectionsXlsx"
    @export-pacer-bundle="handlers.handleExportPacerBundle"
    @import-pacer-bundle="handlers.handleImportPacerBundle"
    @test-profile-result="handlers.handleModalTestResult"
    @reload-encoding="handlers.handleReloadEncoding"
    @convert-encoding="handlers.handleConvertEncoding"
    @confirm-danger="handlers.confirmDangerExecution"
    @confirm-params="handlers.handleConfirmParams"
    @run-params-raw="handlers.handleRunParamsRaw"
    @submit-password="handlers.handleSubmitPassword"
    @select-search-item="handlers.handleSelectSearchItem"
    @unsaved-save-close="handlers.confirmUnsavedSaveClose"
    @unsaved-discard-close="handlers.confirmUnsavedDiscardClose"
    @notify="handlers.setStatus($event)"
  />

  <TableToolsModals
    :active-tool-modal="activeToolModal"
    :table-context="toolTableContext"
    :db-context="toolDbContext"
    :busy="busy"
    @close="handlers.closeToolModal"
    @run-statements="handlers.handleRunToolStatements"
    @send-sql-to-editor="handlers.handleSendToolSqlToEditor"
    @notify="handlers.setStatus($event)"
  />

  <AdvancedToolsModals
    :modal-kind="advancedModalKind"
    :connections="connections"
    :databases-by-profile="databasesByProfile"
    :tables-by-key="tablesByKey"
    :columns-by-key="columnsByKey"
    :indexes-by-key="indexesByKey"
    :initial-profile-id="advancedInitialProfileId"
    :initial-db-name="advancedInitialDbName"
    :initial-table-name="advancedInitialTableName"
    :redis-init-data="redisEditorInit"
    :busy="busy"
    @close="handlers.closeAdvancedModal"
    @jump-query="handlers.handleJumpQueryFromTool"
    @jump-structure="handlers.handleJumpStructureFromTool"
    @send-sql-to-editor="handlers.handleSendAdvancedSqlToEditor"
    @run-statements="handlers.handleRunAdvancedStatements"
    @notify="handlers.setStatus($event)"
  />

  <ServerMonitorModal
    :visible="serverMonitorVisible"
    :profile="serverMonitorProfile"
    :busy="busy"
    @close="handlers.closeServerMonitor"
    @kill-session="handlers.handleKillServerSession"
    @notify="handlers.setStatus($event)"
  />

  <ErDiagramModal
    :visible="erDiagramVisible"
    :profile="erDiagramProfile"
    :db-name="erDiagramDbName"
    :tables="erDiagramProfile && erDiagramDbName ? (tablesByKey[`${erDiagramProfile.id}:${erDiagramDbName}`] ?? []) : []"
    :columns-by-key="columnsByKey"
    :foreign-keys-by-key="foreignKeysByKey"
    @close="handlers.closeErDiagram"
    @query-table="
      (prof, db, tbl) => {
        handlers.closeErDiagram();
        handlers.handleQueryTop100(prof, db, tbl);
      }
    "
    @send-sql-to-editor="
      (sql, pid, db) => {
        handlers.closeErDiagram();
        handlers.handleSendToolSqlToEditor(sql, pid, db);
      }
    "
    @run-statements="handlers.handleRunWholeDbOrErdStatements"
    @notify="handlers.setStatus($event)"
  />

  <CommercialToolsModals
    :modal-kind="commercialModalKind"
    :connections="connections"
    :databases-by-profile="databasesByProfile"
    :tables-by-key="tablesByKey"
    :columns-by-key="columnsByKey"
    :indexes-by-key="indexesByKey"
    :foreign-keys-by-key="foreignKeysByKey"
    :routines-by-key="routinesByKey"
    :initial-profile-id="commercialProfileId"
    :initial-db-name="commercialDbName"
    :initial-table-name="commercialTableName"
    :busy="busy"
    @close="handlers.closeCommercialModal"
    @send-sql-to-editor="handlers.handleSendCommercialSqlToEditor"
    @run-statements="handlers.handleRunCommercialStatements"
    @notify="handlers.setStatus($event)"
  />

  <SqlToDocModal
    :visible="sqlToDocVisible"
    :context="sqlToDocContext"
    :open-doc-paths="openDocCandidates"
    :workspace-doc-paths="workspaceDocCandidates"
    :recent-doc-paths="recentArchiveDocs"
    :saving="sqlToDocSaving"
    :error-message="sqlToDocError"
    :needs-reauthorize="sqlToDocNeedsReauth"
    @close="handlers.closeSqlToDoc"
    @confirm="handlers.handleConfirmArchiveSqlToDoc"
    @clear-error="handlers.clearSqlToDocError"
  />

  <CloudTunnelModal
    :visible="cloudTunnelModalOpen"
    @close="handlers.closeCloudTunnelModal"
    @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    @apply-tunnel-to-connection="handlers.handleApplyTunnelToConnection"
  />

  <VectorAndGraphStudio
    :visible="vectorGraphFloatingVisible"
    :connections="connections"
    :databases-by-profile="databasesByProfile"
    :initial-profile-id="vectorGraphInitialProfileId"
    :initial-db-name="vectorGraphInitialDbName"
    :initial-sql="vectorGraphInitialSql"
    :initial-tab="vectorGraphInitialTab"
    @close="handlers.closeVectorGraphFloating"
    @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    @open-sql-in-console="
      (p) => {
        handlers.closeVectorGraphFloating();
        handlers.handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || '');
      }
    "
    @open-virtual-result-tab="
      (p) => {
        handlers.closeVectorGraphFloating();
        handlers.handleOpenVirtualResultTab(p);
      }
    "
  />

  <!-- Redis Prefix Batch TTL Modal -->
  <div v-if="redisExpireModal.visible" class="modal-backdrop" @click.self="handlers.closeRedisExpireModal">
    <div class="modal-card" style="width: 400px">
      <div class="modal-header">
        <span>批量设置前缀 TTL 过期时间</span>
        <button type="button" class="icon-btn" @click="handlers.closeRedisExpireModal">✕</button>
      </div>
      <div class="modal-body">
        <div style="font-size: 12px; margin-bottom: 8px">
          目标前缀: <strong style="font-family: var(--font-mono)">{{ redisExpireModal.prefix || '*' }}*</strong>
        </div>
        <label class="form-label">过期时间 (TTL 秒)</label>
        <input v-model.number="redisExpireModal.ttlSec" type="number" min="1" class="field" />
      </div>
      <div class="modal-footer">
        <button type="button" class="btn" @click="handlers.closeRedisExpireModal">取消</button>
        <button type="button" class="btn btn-primary" @click="handlers.confirmRedisPrefixExpire">应用 EXPIRE</button>
      </div>
    </div>
  </div>

  <UpdateModal
    :visible="updateModalOpen"
    :checking="checkingUpdate"
    :current-version="workspaceInfo?.appVersion || '0.10.27'"
    :result="updateCheckResult"
    :auto-check-enabled="autoCheckUpdate"
    :server-url="updateServerUrl"
    @close="handlers.closeUpdateModal"
    @recheck="handlers.recheckAppUpdate"
    @open-download="handlers.handleOpenDownloadUrl"
    @ignore-version="handlers.handleIgnoreUpdateVersion"
    @update-settings="handlers.handleUpdateSettings"
  />

  <PacerServerModal
    :visible="pacerServerModalOpen"
    :session="pacerSession"
    :pending-count="pacerPendingCount"
    :initial-notice="pacerServerModalNotice"
    :initial-section="pacerServerModalSection"
    :preset-server="pacerServerPreset"
    :saved-servers="pacerClientPrefs.savedServers"
    :auto-cloud-backup="Boolean(pacerClientPrefs.autoCloudBackup)"
    @close="handlers.closePacerServerModal"
    @authenticated="handlers.handlePacerAuthenticated"
    @synced="handlers.handlePacerSynced"
    @logged-out="handlers.handlePacerLoggedOut"
    @drivers-updated="handlers.handleServerDriversUpdated"
    @cloud-restored="handlers.handleCloudBackupRestored"
    @toggle-auto-cloud-backup="handlers.handleToggleAutoCloudBackup"
    @open-workflow="handlers.openPacerWorkflow(pacerPendingCount > 0 ? 'PENDING_ME' : 'ALL')"
    @open-plugin-hub="handlers.openPacerPluginHub('plugins')"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <LocalDriversModal
    :visible="localDriversModalOpen"
    :initial-db-type="localDriversInitialDbType"
    @close="handlers.closeLocalDriversModal"
    @updated="handlers.handleLocalDriversUpdated"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <McpServerModal
    :visible="mcpServerModalOpen"
    :connections="connections"
    @close="handlers.closeMcpServerModal"
    @status-changed="handlers.handleMcpStatusChanged"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <ImportWizard
    :visible="streamingImportWizardOpen"
    :connection-id="streamingImportContext.connectionId"
    :connection-name="streamingImportContext.connectionName"
    :database="streamingImportContext.database"
    :table-name="streamingImportContext.tableName"
    :table-columns="streamingImportContext.tableColumns"
    @close="handlers.closeStreamingImportWizard"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <PermissionApprovalModal
    :pacer-connected="Boolean(pacerSession?.connected)"
    @ticket-forwarded="
      (res) =>
        handlers.showToast(
          `已将生产变更转交审批工单：${res.businessKey || '#' + res.ticketId}`,
          'info',
        )
    "
  />

  <PacerTicketSubmitModal
    :visible="pacerTicketModalOpen"
    :draft="pacerTicketDraft"
    :managed-connections="managedConnections"
    :databases-by-profile="databasesByProfile"
    :client-prefs="pacerClientPrefs"
    :non-prod-policy="pacerNonProdPolicy"
    :active-custom-plugin="activeCustomGovernancePlugin"
    @close="handlers.closePacerTicketModal"
    @submitted="handlers.handlePacerTicketSubmitted"
    @custom-submitted="handlers.handleCustomPluginTicketSubmitted"
    @plugins-updated="handlers.updateLocalPlugins"
    @open-plugin-hub="handlers.openPacerPluginHub('plugins')"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <PacerWorkflowCenter
    :visible="pacerWorkflowOpen"
    :session="pacerSession"
    :managed-connections="managedConnections"
    :active-custom-plugin="activeCustomGovernancePlugin"
    :initial-ticket-id="pacerWorkflowFocusTicketId"
    :initial-scope="pacerWorkflowInitialScope"
    @close="handlers.closePacerWorkflow"
    @open-new-ticket="(payload) => handlers.openPacerTicketSubmit(payload)"
    @open-sql-in-editor="handlers.handleOpenTicketSqlInEditor"
    @open-server-modal="handlers.openPacerServerModal()"
    @open-plugin-hub="handlers.openPacerPluginHub(activeCustomGovernancePlugin ? 'plugins' : 'policy')"
    @sync-instances="handlers.handlePacerSyncInstances"
    @pending-count-updated="handlers.updatePacerPendingCount"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <PacerPluginHubModal
    :visible="pacerPluginHubOpen"
    :initial-tab="pacerPluginHubTab"
    :session="pacerSession"
    :client-prefs="pacerClientPrefs"
    :non-prod-policy="pacerNonProdPolicy"
    :local-plugins="localPlugins"
    :connections="connections"
    @close="handlers.closePacerPluginHub"
    @prefs-updated="handlers.updateClientPrefs"
    @policy-updated="handlers.updateNonProdPolicy"
    @plugins-updated="handlers.updateLocalPlugins"
    @custom-session-changed="handlers.refreshActiveCustomPluginSession"
    @open-server-login="(preset) => handlers.openPacerServerModal(null, preset)"
    @open-workflow="handlers.openPacerWorkflow('ALL')"
    @open-plugin-file="handlers.openPluginFile"
    @notify="(msg, lvl) => handlers.showToast(msg, lvl || 'info')"
  />

  <!-- In-App Privacy Policy, Terms & Compliance Modal (All Desktop OSes + HarmonyOS) -->
  <div
    v-if="ohosPrivacyModalOpen"
    class="modal-backdrop"
    @click.self="handlers.closeOhosPrivacyModal"
  >
    <div class="modal-card" style="width: min(640px, 94vw); max-height: 86vh">
      <div class="modal-header">
        <span>{{ isOhosEnv ? '隐私政策、用户协议与鸿蒙合规声明' : '隐私政策与用户协议' }}</span>
        <button type="button" class="icon-btn" @click="handlers.closeOhosPrivacyModal">×</button>
      </div>
      <div class="modal-body" style="display: flex; flex-direction: column; gap: 10px">
        <div style="display: flex; gap: 6px; flex-wrap: wrap">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': ohosLegalTab === 'summary' }"
            @click="handlers.setOhosLegalTab('summary')"
          >
            合规摘要
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': ohosLegalTab === 'privacy' }"
            @click="handlers.setOhosLegalTab('privacy')"
          >
            《隐私政策》全文
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': ohosLegalTab === 'terms' }"
            @click="handlers.setOhosLegalTab('terms')"
          >
            《用户协议》全文
          </button>
        </div>
        <div
          data-i18n-skip
          style="
            max-height: 360px;
            overflow: auto;
            padding: 12px;
            border: 1px solid var(--border);
            border-radius: 6px;
            background: var(--bg-editor);
            font-size: 12.5px;
            line-height: 1.7;
            white-space: pre-wrap;
          "
        >
          <template v-if="locale === 'zh-CN'">
            <template v-if="ohosLegalTab === 'summary'">
              <strong>{{ isOhosEnv ? 'Pacer 鸿蒙原生数据库客户端（包名：cn.fwpt.pacer）' : '稳骥 Pacer 桌面数据库工作台（cn.fwpt.pacer）' }}</strong>
              {{ '\n' }}运营主体：fwpt.cn（陕ICP备2026025219号-1）
              <template v-if="isOhosEnv">{{ '\n' }}设备形态：{{ ohosPlatformInfo?.deviceType || 'HarmonyOS' }} · 本地直连数据库引擎</template>

              {{ '\n\n' }}1. 纯本地直连与凭据加密：您的数据库连接配置、SQL 脚本、查询结果与本地凭据均仅保存在本机受保护数据目录中，直连目标数据库（SQLite / MySQL / TiDB / PostgreSQL / Redis / SQL Server / ClickHouse），不经任何第三方中转服务器。
              {{ '\n' }}2. 最小必要权限：仅在您主动连接数据库、打开/导出本地文件或检查版本更新时发起必要系统操作，不采集与数据库管理无关的个人隐私信息。
              {{ '\n' }}3. 零广告、零追踪 SDK：未集成任何商业广告或用户行为追踪 SDK。<template v-if="isOhosEnv">您可随时点击下方「撤回隐私同意」清空本地缓存并返回首次启动授权页。</template>
            </template>
            <template v-else-if="ohosLegalTab === 'privacy'">
              稳骥 Pacer 客户端隐私政策（生效日期：2026 年 12 月 10 日）

              一、运营主体
              本应用（包名：cn.fwpt.pacer）由 fwpt.cn（网站备案号：陕ICP备2026025219号-1）研发与运营。

              二、本地数据处理与最小必要联网
              1. 数据库连接与 SQL 数据：全部连接档案、查询历史与 SQL 脚本仅保存在您本机数据目录内；本地 SQLite 演示库与本地脚本编辑全程零联网；仅当您主动测试连接或执行远程数据库查询时，应用通过内置本地直连引擎直接与您指定的目标数据库通信。
              2. 文件选择与导出：仅在您主动触发打开或导出 .sql / .md / .dbp / .xlsx / .csv / .json 文件时调用系统文件选择器，仅访问您单次明确授权的文件。
              3. 版本检查（可选）：若您开启自动检查更新或手动点击检查更新，应用仅发送当前版本号、操作系统与架构信息以检测新版本，不上传任何数据库凭据、SQL 或业务表数据。

              三、权限与第三方 SDK 声明
              仅使用运行所需的网络通信与文件读写能力。不申请敏感个人权限，零第三方广告与追踪 SDK。

              四、联系与权利保障
              您可随时查看或导出本地工作空间数据，或删除本地连接配置与缓存。<template v-if="isOhosEnv">在鸿蒙设备上，您亦可随时点击下方「撤回隐私同意」清除本地缓存并退回首次启动授权页。</template>联系邮箱：admin@fwpt.cn。
            </template>
            <template v-else>
              稳骥 Pacer 用户服务协议（更新日期：2026 年 12 月 10 日）

              1. 授权范围：本软件采用 PolyForm Noncommercial License 1.0.0（个人非商业学习/自用免费）；商业与企业内部生产使用需向版权方（fwpt.cn / admin@fwpt.cn）获取商业授权。
              2. 安全使用义务：用户应妥善保管数据库账号密码与私钥，仅对拥有合法授权的数据库实例进行查询和变更，在生产环境执行写操作前务必结合风险提示进行人工复核与数据备份。
              3. 免责声明：因目标数据库故障、网络中断或用户误操作引发的业务影响，运营方在合理范围内提供技术协助但不承担间接损失责任。
            </template>
          </template>

          <template v-else-if="locale === 'zh-TW'">
            <template v-if="ohosLegalTab === 'summary'">
              <strong>{{ isOhosEnv ? 'Pacer 鴻蒙原生資料庫用戶端（套件名稱：cn.fwpt.pacer）' : '穩驥 Pacer 桌面資料庫工作台（cn.fwpt.pacer）' }}</strong>
              {{ '\n' }}營運主體：fwpt.cn（陝ICP備2026025219號-1）
              <template v-if="isOhosEnv">{{ '\n' }}裝置形態：{{ ohosPlatformInfo?.deviceType || 'HarmonyOS' }} · 本機直連資料庫引擎</template>

              {{ '\n\n' }}1. 純本機直連與憑證加密：您的資料庫連線設定、SQL 指令碼、查詢結果與本機憑證均僅儲存於本機受保護資料目錄中，直連目標資料庫（SQLite / MySQL / TiDB / PostgreSQL / Redis / SQL Server / ClickHouse），不經任何第三方中轉伺服器。
              {{ '\n' }}2. 最小必要權限：僅在您主動連線資料庫、開啟/匯出本機檔案或檢查版本更新時執行必要系統操作，不蒐集與資料庫管理無關的個人隱私資訊。
              {{ '\n' }}3. 零廣告、零追蹤 SDK：未整合任何商業廣告或使用者行為追蹤 SDK。<template v-if="isOhosEnv">您可隨時點擊下方「撤回隱私權同意」清空本機快取並返回首次啟動授權頁。</template>
            </template>
            <template v-else-if="ohosLegalTab === 'privacy'">
              穩驥 Pacer 用戶端隱私權政策（生效日期：2026 年 12 月 10 日）

              一、營運主體
              本應用（套件名稱：cn.fwpt.pacer）由 fwpt.cn（網站備案號：陝ICP備2026025219號-1）研發與營運。

              二、本機資料處理與最小必要連網
              1. 資料庫連線與 SQL 資料：全部連線檔案、查詢歷史與 SQL 指令碼僅儲存於您本機資料目錄內；本機 SQLite 示範庫與本機指令碼編輯全程零連網；僅當您主動測試連線或執行遠端資料庫查詢時，應用透過內建本機直連引擎直接與您指定的目標資料庫通訊。
              2. 檔案選擇與匯出：僅在您主動觸發開啟或匯出 .sql / .md / .dbp / .xlsx / .csv / .json 檔案時呼叫系統檔案選擇器，僅存取您單次明確授權的檔案。
              3. 版本檢查（可選）：若您開啟自動檢查更新或手動點擊檢查更新，應用僅傳送目前版本號、作業系統與架構資訊以檢測新版本，不上傳任何資料庫憑證、SQL 或業務資料表內容。

              三、權限與第三方 SDK 聲明
              僅使用執行所需的網路通訊與檔案讀寫能力。不申請敏感個人權限，零第三方廣告與追蹤 SDK。

              四、聯絡與權利保障
              您可隨時檢視或匯出本機工作空間資料，或刪除本機連線設定與快取。<template v-if="isOhosEnv">於鴻蒙裝置上，您亦可隨時點擊下方「撤回隱私權同意」清除本機快取並返回首次啟動授權頁。</template>聯絡信箱：admin@fwpt.cn。
            </template>
            <template v-else>
              穩驥 Pacer 使用者服務條款（更新日期：2026 年 12 月 10 日）

              1. 授權範圍：本軟體採用 PolyForm Noncommercial License 1.0.0（個人非商業學習/自用免費）；商業與企業內部生產使用須向版權方（fwpt.cn / admin@fwpt.cn）取得商業授權。
              2. 安全使用義務：使用者應妥善保管資料庫帳號密碼與私鑰，僅對擁有合法授權的資料庫執行個體進行查詢和變更，在正式環境執行寫入操作前務必結合風險提示進行人工複核與資料備份。
              3. 免責聲明：因目標資料庫故障、網路中斷或使用者誤操作引發的業務影響，營運方在合理範圍內提供技術協助但不承擔間接損失責任。
            </template>
          </template>

          <template v-else>
            <template v-if="ohosLegalTab === 'summary'">
              <strong>{{ isOhosEnv ? 'Pacer HarmonyOS Database Client (cn.fwpt.pacer)' : 'Pacer Desktop Database Workbench (cn.fwpt.pacer)' }}</strong>
              {{ '\n' }}Operator: fwpt.cn (ICP Filing: 陕ICP备2026025219号-1)
              <template v-if="isOhosEnv">{{ '\n' }}Device: {{ ohosPlatformInfo?.deviceType || 'HarmonyOS' }} · Local Direct Database Engine</template>

              {{ '\n\n' }}1. Local-First Direct Connections &amp; Credential Protection: All connection profiles, SQL scripts, query results, and local credentials are stored solely in your local protected application directory. Connections go directly to your target databases (SQLite / MySQL / TiDB / PostgreSQL / Redis / SQL Server / ClickHouse) with no third-party relay servers.
              {{ '\n' }}2. Minimal Necessary Permissions: Network and file access are invoked strictly when you connect to a database, open/export files, or check for software updates. No unrelated personal data is collected.
              {{ '\n' }}3. Zero Ads &amp; Zero Tracking SDKs: No advertising or behavioral tracking SDKs are bundled.<template v-if="isOhosEnv"> You may withdraw consent at any time using the button below to clear local cache and return to the initial consent screen.</template>
            </template>
            <template v-else-if="ohosLegalTab === 'privacy'">
              Pacer Client Privacy Policy (Effective Date: December 10, 2026)

              1. Operator
              This application (identifier: cn.fwpt.pacer) is developed and operated by fwpt.cn (ICP Filing: 陕ICP备2026025219号-1).

              2. Local Processing &amp; Minimal Network Activity
              (1) Database Connections &amp; SQL Data: All connection profiles, query histories, and SQL scripts remain inside your local data directory. Local SQLite databases and script editing work 100% offline. Network traffic occurs only when you actively test or query a remote database you configured.
              (2) File Selection &amp; Export: Opening or exporting .sql / .md / .dbp / .xlsx / .csv / .json files invokes the OS file picker and accesses only the specific files you explicitly choose.
              (3) Optional Update Checks: When automatic or manual update checks run, only the app version, OS, and architecture are checked against fwpt.cn. No database credentials, SQL statements, or table data are ever uploaded.

              3. Permissions &amp; Third-Party SDKs
              Only standard network and user-authorized file I/O are used. No sensitive personal permissions, advertising SDKs, or behavioral trackers are included.

              4. Your Rights &amp; Contact
              You may inspect, export, or delete your local workspace data and connection settings at any time.<template v-if="isOhosEnv"> On HarmonyOS, you may also click "Withdraw Privacy Consent" below to clear local cache and return to the first-launch consent prompt.</template> Contact: admin@fwpt.cn.
            </template>
            <template v-else>
              Pacer Terms of Service (Last Updated: December 10, 2026)

              1. License Scope: This software is dual-licensed under the PolyForm Noncommercial License 1.0.0 (free for personal noncommercial study and evaluation). Commercial or internal business production use requires a commercial license from fwpt.cn (admin@fwpt.cn).
              2. Safe Usage Obligations: You are responsible for protecting your database credentials and private keys, accessing only authorized database instances, and maintaining backups and human review before running write or schema changes in production.
              3. Disclaimer: While reasonable technical assistance is provided, the operator is not liable for indirect business losses caused by target database failures, network outages, or user misconfiguration.
            </template>
          </template>
        </div>
      </div>
      <div class="modal-footer" style="justify-content: space-between">
        <button
          v-if="isOhosEnv"
          type="button"
          class="btn"
          style="color: var(--stop-red); border-color: var(--stop-red)"
          @click="handlers.handleOhosWithdrawPrivacy"
        >
          撤回隐私同意
        </button>
        <span v-else />
        <button type="button" class="btn btn-primary" @click="handlers.closeOhosPrivacyModal">我知道了</button>
      </div>
    </div>
  </div>

  <!-- v0.10.28 Omni Flagship Top-Level Modals (100% Static Synchronous Imports) -->
  <template v-if="omniModals">
    <CompetitorMigrationModal
      :visible="omniModals.competitorMigrationVisible"
      :projects="projects"
      :active-project-id="activeProjectId"
      @close="omniModals.closeCompetitorMigration"
      @imported="omniModals.onCompetitorImported"
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />

    <VisualModifyTableModal
      :visible="omniModals.visualModifyVisible"
      :profile="omniModals.visualModifyProfile"
      :db-name="omniModals.visualModifyDbName"
      :table-name="omniModals.visualModifyTableName"
      :table-comment="omniModals.visualModifyTableComment"
      :columns="
        omniModals.visualModifyProfile && omniModals.visualModifyDbName && omniModals.visualModifyTableName
          ? (columnsByKey[`${omniModals.visualModifyProfile.id}:${omniModals.visualModifyDbName}:${omniModals.visualModifyTableName}`] ?? [])
          : []
      "
      :indexes="
        omniModals.visualModifyProfile && omniModals.visualModifyDbName && omniModals.visualModifyTableName
          ? (indexesByKey[`${omniModals.visualModifyProfile.id}:${omniModals.visualModifyDbName}:${omniModals.visualModifyTableName}`] ?? [])
          : []
      "
      :foreign-keys="
        omniModals.visualModifyProfile && omniModals.visualModifyDbName && omniModals.visualModifyTableName
          ? (foreignKeysByKey[`${omniModals.visualModifyProfile.id}:${omniModals.visualModifyDbName}:${omniModals.visualModifyTableName}`] ?? [])
          : []
      "
      :available-tables="
        omniModals.visualModifyProfile && omniModals.visualModifyDbName
          ? (tablesByKey[`${omniModals.visualModifyProfile.id}:${omniModals.visualModifyDbName}`] ?? []).map((tb) => tb.name)
          : []
      "
      :busy="busy"
      @close="omniModals.closeVisualModify"
      @send-to-editor="
        (p) => {
          omniModals?.closeVisualModify();
          handlers.handleSendToolSqlToEditor(p.sql, p.profileId, p.dbName);
        }
      "
      @execute-alter="omniModals.onExecuteVisualAlter"
      @submit-ticket="omniModals.onSubmitVisualAlterTicket"
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />

    <DataDictionaryModal
      :visible="omniModals.dataDictionaryVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :indexes-by-key="indexesByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :initial-profile-id="omniModals.dataDictionaryProfileId"
      :initial-db-name="omniModals.dataDictionaryDbName"
      :initial-table-filter="omniModals.dataDictionaryTableFilter"
      @close="omniModals.closeDataDictionary"
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />

    <DataSyncReconcilerModal
      :visible="omniModals.dataSyncVisible"
      :initial-tab="omniModals.dataSyncTab"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :initial-profile-id="omniModals.dataSyncProfileId"
      :initial-db-name="omniModals.dataSyncDbName"
      :initial-table-name="omniModals.dataSyncTableName"
      :initial-sql="omniModals.dataSyncSql"
      @close="omniModals.closeDataSync"
      @send-sql-to-editor="
        (p) => {
          omniModals?.closeDataSync();
          handlers.handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || '');
        }
      "
      @open-virtual-result-tab="
        (p) => {
          omniModals?.closeDataSync();
          handlers.handleOpenVirtualResultTab(p);
        }
      "
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />
  </template>

  <!-- v0.10.29 Zenith Excellence Top-Level Modals (100% Static Synchronous Imports) -->
  <template v-if="zenithModals">
    <ZenithPolicyAndRlsModal
      :visible="zenithModals.policyRlsVisible"
      :initial-tab="zenithModals.policyRlsTab"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="zenithModals.policyRlsProfileId"
      :initial-db-name="zenithModals.policyRlsDbName"
      :initial-sql="zenithModals.policyRlsSql"
      :initial-table-name="zenithModals.policyRlsTableName"
      @close="zenithModals.closePolicyRls"
      @send-sql-to-editor="
        (p) => {
          zenithModals?.closePolicyRls();
          handlers.handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || '');
        }
      "
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />

    <ConnectionFolderAndDiagModal
      :visible="zenithModals.folderDiagVisible"
      :initial-tab="zenithModals.folderDiagTab"
      :connections="connections"
      @close="zenithModals.closeFolderDiag"
      @folders-updated="zenithModals.onFoldersUpdated"
      @notify="(msg, isErr) => handlers.setStatus(msg, Boolean(isErr))"
    />
  </template>
</template>
