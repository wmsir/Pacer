import { computed, ref, type ComputedRef, type Ref } from 'vue';
import {
  duckdbQueryLocalFile,
  isTauriRuntime,
  pickDirectoryToMount,
  saveConsoleScratch,
  type ColumnMeta,
  type CompetitorImportResultDto,
  type ConnectionProfile,
  type DatabaseMeta,
  type RoutineMeta,
  type TableMeta,
  type WorkspaceFileEntry,
  type WorkspaceInfoDto,
  type WorkspaceProject,
} from '../api/ipc';
import type { DataSyncReconcilerTab } from '../components/DataSyncReconcilerModal.vue';
import type { DataGripPowerModalMode } from '../components/DataGripPowerModals.vue';
import type { CompetitorOmniTab } from '../components/CompetitorOmniModal.vue';
import type { MppLakeStreamTab } from '../components/MppLakeStreamModal.vue';
import type { VectorGraphTab } from '../components/VectorAndGraphStudio.vue';
import type { ActiveModalKind } from '../components/Modals.vue';
import type { CommercialModalKind } from '../components/CommercialToolsModals.vue';
import {
  openDetachedToolWindow,
  type BottomDockToolKind,
  type DockedStudioKind,
  type DockedWorkspaceTab,
} from './useWorkspaceTabRouter';
import {
  addAttachedExternalDir,
  removeAttachedExternalDir,
  saveLocalScratches,
  suggestNextScratchName,
  type AttachedExternalDirItem,
  type ScratchFileMeta,
  type SearchEverywhereFileItem,
  type SearchEverywhereSymbolItem,
} from '../utils/datagripWorkbenchTools';
import { buildTablePageQuerySql } from '../utils/commercialTools';
import { isViewTableType } from '../utils/sqlTools';
import { buildDirectFileQuerySql } from '../utils/omniStudioTools';

export interface OmniWorkspaceTabLike {
  id: string;
  title: string;
  path: string | null;
  content: string;
  profileId: string;
  dbName: string;
  cursor: { selectedText: string };
}

export interface UseOmniStudioWorkspaceDeps {
  connections: Ref<ConnectionProfile[]>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  activeProject: ComputedRef<WorkspaceProject | undefined>;
  activeProjectId: Ref<string>;
  activeTab: ComputedRef<OmniWorkspaceTabLike | null>;
  selectedDbName: Ref<string>;
  inspectedTable: Ref<{ profileId: string; dbName: string; tableName: string } | null>;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  routinesByKey: Record<string, RoutineMeta[]>;
  workspaceEntries: Ref<WorkspaceFileEntry[]>;
  mountedDir: Ref<string>;
  recentFiles: Ref<string[]>;
  localScratches: Ref<ScratchFileMeta[]>;
  attachedExternalDirs: Ref<AttachedExternalDirItem[]>;
  workspaceInfo: Ref<WorkspaceInfoDto | null>;
  bottomVisible: Ref<boolean>;
  activeServiceTab: Ref<'result' | 'output' | 'ddl' | 'history' | 'problems'>;
  commandPaletteVisible: Ref<boolean>;
  sqlFormatterProfileVisible: Ref<boolean>;
  virtualFkModalVisible: Ref<boolean>;
  wholeDbDiffVisible: Ref<boolean>;
  wholeDbDiffInitialSourceProfileId: Ref<string>;
  wholeDbDiffInitialSourceDb: Ref<string>;
  erDiagramVisible: Ref<boolean>;
  erDiagramProfile: Ref<ConnectionProfile | null>;
  erDiagramDbName: Ref<string>;
  vectorGraphFloatingVisible: Ref<boolean>;
  vectorGraphInitialProfileId: Ref<string>;
  vectorGraphInitialDbName: Ref<string>;
  vectorGraphInitialSql: Ref<string>;
  vectorGraphInitialTab: Ref<VectorGraphTab>;
  cloudTunnelModalOpen: Ref<boolean>;
  activeModal: Ref<ActiveModalKind>;
  lastSqlErrorMessage: Ref<string | null>;
  editorRef: Ref<{ getSelectedText?: () => string } | null>;
  workspaceTabs: ReturnType<typeof import('./useWorkspaceTabRouter').useWorkspaceTabRouter>;
  ultimateWorkspace: ReturnType<typeof import('./useUltimateParityWorkspace').useUltimateParityWorkspace>;
  engineKeyOf: (prof: ConnectionProfile) => string;
  extractFileName: (p: string) => string;
  setStatus: (msg: string, isError?: boolean) => void;
  setBottomVisible: (vis: boolean) => void;
  setEditorCollapsed: (collapsed: boolean) => void;
  loadDirectory: (dir: string) => Promise<boolean>;
  loadTablesForDb: (prof: ConnectionProfile, db: string) => Promise<void>;
  ensureTableColumnsLoaded?: (prof: ConnectionProfile, db: string, table: string) => Promise<void>;
  refreshProjectsAndConnections: () => Promise<void>;
  openLocalFileByPath: (path: string) => Promise<void>;
  createNewConsoleTab: (sql?: string, profileId?: string, dbName?: string, title?: string) => void;
  openConnectionModal: (prefill: ConnectionProfile | null) => void;
  openDataSourcesDialog: (toggle?: boolean) => void;
  openPacerServerModal: (notice?: string | null, preset?: any, sec?: 'overview' | 'drivers') => void;
  openPacerTicketSubmit: (draft?: any) => void;
  openMcpServerModal: () => void;
  openLocalDriversModal: (dbType?: string | null) => void;
  openShortcutsModal: (tab: 'keymap' | 'templates') => void;
  handleViewDdl: (prof: ConnectionProfile, dbName: string, tableName: string) => Promise<void>;
  executeStatementsBatch: (
    stmts: string[],
    label: string,
    prof: ConnectionProfile,
    dbName: string,
    tableHint?: string,
  ) => Promise<void>;
  runStatementsWithGuard: (
    stmts: string[],
    label: string,
    prof: ConnectionProfile,
    dbName: string,
    forceConfirm?: boolean,
  ) => Promise<void>;
  handleOpenVirtualResultTab: (payload: {
    title: string;
    columns: string[];
    rows: Record<string, unknown>[];
    format: string;
  }) => void;
  runActiveEditor: (runAll: boolean) => Promise<void>;
  handleGenerateExplainPlan: (mode: any, target: any) => void;
  formatActiveSql: () => Promise<void>;
  openVisualQueryBuilder: () => void;
  openBiDashboardModal: () => void;
  openRoutineProfilerModal: (tab: any) => void;
  openAiSqlAssistant: (mode: any) => void;
  openLocalHistoryForActiveTab: () => void;
  toggleSplitEditor: () => void;
  handleDetachTabToWindow: (tab: any) => Promise<void>;
  openFindInDbModal: () => void;
  handleOpenObjectSearch: () => void;
  openWholeDbDiffModal: () => void;
  handleOpenSchemaDiff: () => void;
  handleOpenCommercialTool: (kind: CommercialModalKind, p?: ConnectionProfile, d?: string, t?: string) => void;
  handleOpenErDiagram: () => Promise<void>;
  openCreateTableFromToolbar: () => void;
  openMockDataModal: () => void;
  openBackupRestoreModal: (p?: ConnectionProfile, d?: string, tab?: any) => void;
  openStreamingImportWizard: () => void;
  openAutomationTasksModal: () => void;
  openDataGripPowerModal: (mode: DataGripPowerModalMode) => void;
  toggleEditorVimMode: () => void;
  toggleEditorInlayHints: () => void;
  toggleSplitEditorDirection: () => void;
  openCompetitorOmniModal: (tab: CompetitorOmniTab) => void;
  openInlineAiDiffRewrite: () => void;
  handleManualFreezeInactiveTabs: () => void;
  openUserPrivilegeModal: () => void;
  handleOpenServerMonitor: () => void;
  openMultiEngineStudio: (mode: 'mongodb' | 'duckdb' | 'elasticsearch') => void;
  handleToggleFullscreen: () => Promise<void>;
  handleToggleMaximizeEditor: () => void;
  applyTheme: (next: 'light' | 'dark' | 'eyecare') => void;
}

export function useOmniStudioWorkspace(deps: UseOmniStudioWorkspaceDeps) {
  // ==================== v0.10.28 Omni Flagship Top-Level Modal State ====================
  const competitorMigrationVisible = ref(false);

  const visualModifyTableVisible = ref(false);
  const visualModifyProfile = ref<ConnectionProfile | null>(null);
  const visualModifyDbName = ref('');
  const visualModifyTableName = ref('');
  const visualModifyTableComment = ref<string | null>(null);

  const dataDictionaryVisible = ref(false);
  const dataDictionaryProfileId = ref('');
  const dataDictionaryDbName = ref('');
  const dataDictionaryTableFilter = ref('');

  const dataSyncReconcilerVisible = ref(false);
  const dataSyncReconcilerTab = ref<DataSyncReconcilerTab>('sync');
  const dataSyncProfileId = ref('');
  const dataSyncDbName = ref('');
  const dataSyncTableName = ref('');
  const dataSyncSql = ref('');

  function openCompetitorMigrationModal() {
    competitorMigrationVisible.value = true;
  }

  async function openVisualModifyTableModal(
    profile?: ConnectionProfile | null,
    dbName?: string,
    tableName?: string,
  ) {
    const prof = profile ?? deps.activeProfile.value;
    const db =
      dbName ||
      deps.inspectedTable.value?.dbName ||
      deps.activeTab.value?.dbName ||
      deps.selectedDbName.value ||
      '';
    const tblList = prof && db ? (deps.tablesByKey[`${prof.id}:${db}`] ?? []) : [];
    const tbl =
      tableName ||
      deps.inspectedTable.value?.tableName ||
      tblList[0]?.name ||
      '';

    if (!prof || !tbl) {
      deps.setStatus('请先在左侧数据库树选中一张数据表，再按 Ctrl+F6 打开可视化表结构修改器', true);
      return;
    }

    if (deps.ensureTableColumnsLoaded && db) {
      await deps.ensureTableColumnsLoaded(prof, db, tbl).catch(() => {});
    }
    const meta = tblList.find((t) => t.name === tbl);
    visualModifyProfile.value = prof;
    visualModifyDbName.value = db;
    visualModifyTableName.value = tbl;
    visualModifyTableComment.value = meta?.comment ?? null;
    visualModifyTableVisible.value = true;
  }

  function openInteractiveDataDictionaryModal(
    profile?: ConnectionProfile | null,
    dbName?: string,
    tableFilter?: string,
  ) {
    const prof = profile ?? deps.activeProfile.value ?? deps.connections.value[0] ?? null;
    const pid = prof?.id ?? '';
    const db =
      dbName ||
      deps.activeTab.value?.dbName ||
      deps.selectedDbName.value ||
      (pid ? deps.databasesByProfile[pid]?.[0]?.name : '') ||
      '';
    dataDictionaryProfileId.value = pid;
    dataDictionaryDbName.value = db;
    dataDictionaryTableFilter.value = tableFilter ?? '';
    dataDictionaryVisible.value = true;
  }

  function openDataSyncReconcilerModal(
    tab: DataSyncReconcilerTab = 'sync',
    opts?: { profileId?: string; dbName?: string; tableName?: string; sql?: string },
  ) {
    const edTab = deps.activeTab.value;
    const pid = opts?.profileId ?? edTab?.profileId ?? deps.activeProfile.value?.id ?? '';
    const db = opts?.dbName ?? edTab?.dbName ?? deps.selectedDbName.value ?? '';
    const sel = deps.editorRef.value?.getSelectedText?.()?.trim() || '';
    dataSyncReconcilerTab.value = tab;
    dataSyncProfileId.value = pid;
    dataSyncDbName.value = db;
    dataSyncTableName.value = opts?.tableName ?? deps.inspectedTable.value?.tableName ?? '';
    dataSyncSql.value = opts?.sql ?? (sel || edTab?.content?.trim() || '');
    dataSyncReconcilerVisible.value = true;
  }

  async function handleDirectQueryDataFile(filePath: string) {
    const built = buildDirectFileQuerySql(filePath, 200);
    deps.createNewConsoleTab(built.sql, deps.activeProfile.value?.id, deps.selectedDbName.value, `直查: ${deps.extractFileName(filePath)}`);
    if (isTauriRuntime()) {
      try {
        const res = await duckdbQueryLocalFile(filePath, built.sql, 200);
        if (res.columns.length > 0) {
          deps.handleOpenVirtualResultTab({
            title: `文件直查 · ${deps.extractFileName(filePath)}`,
            columns: res.columns,
            rows: res.rows,
            format: built.format.toUpperCase(),
          });
          deps.setStatus(`已完成本地数据文件直查「${deps.extractFileName(filePath)}」（${res.rows.length} 行）`);
          return;
        }
      } catch {
        // Fallback to generated SQL tab ready for execution
      }
    }
    deps.setStatus(`已生成本地数据文件直查 SQL（${built.format.toUpperCase()}）`);
  }

  const omniModalRegistryProps = computed(() => ({
    competitorMigrationVisible: competitorMigrationVisible.value,
    visualModifyVisible: visualModifyTableVisible.value,
    visualModifyProfile: visualModifyProfile.value,
    visualModifyDbName: visualModifyDbName.value,
    visualModifyTableName: visualModifyTableName.value,
    visualModifyTableComment: visualModifyTableComment.value,
    dataDictionaryVisible: dataDictionaryVisible.value,
    dataDictionaryProfileId: dataDictionaryProfileId.value,
    dataDictionaryDbName: dataDictionaryDbName.value,
    dataDictionaryTableFilter: dataDictionaryTableFilter.value,
    dataSyncVisible: dataSyncReconcilerVisible.value,
    dataSyncTab: dataSyncReconcilerTab.value,
    dataSyncProfileId: dataSyncProfileId.value,
    dataSyncDbName: dataSyncDbName.value,
    dataSyncTableName: dataSyncTableName.value,
    dataSyncSql: dataSyncSql.value,
    closeCompetitorMigration: () => {
      competitorMigrationVisible.value = false;
    },
    onCompetitorImported: (_res: CompetitorImportResultDto) => {
      void deps.refreshProjectsAndConnections();
    },
    closeVisualModify: () => {
      visualModifyTableVisible.value = false;
    },
    onExecuteVisualAlter: async (payload: {
      statements: string[];
      fullSql: string;
      profileId: string;
      dbName: string;
      tableName: string;
    }) => {
      visualModifyTableVisible.value = false;
      const prof = deps.connections.value.find((c) => c.id === payload.profileId);
      if (!prof) return;
      await deps.runStatementsWithGuard(
        payload.statements,
        `修改表结构 ${payload.tableName}`,
        prof,
        payload.dbName,
        true,
      );
      if (payload.dbName) {
        await deps.loadTablesForDb(prof, payload.dbName);
      }
    },
    onSubmitVisualAlterTicket: (payload: {
      sql: string;
      profileId: string;
      dbName: string;
      reason: string;
    }) => {
      visualModifyTableVisible.value = false;
      deps.openPacerTicketSubmit({
        profileId: payload.profileId,
        dbName: payload.dbName,
        sqlText: payload.sql,
        reason: payload.reason,
      });
    },
    closeDataDictionary: () => {
      dataDictionaryVisible.value = false;
    },
    closeDataSync: () => {
      dataSyncReconcilerVisible.value = false;
    },
  }));

  // ==================== Docked Studio & Next-Gen Workspace Routing ====================
  function handleToggleStudioDockMode() {
    const next = deps.workspaceTabs.togglePresentationMode();
    deps.setStatus(
      next === 'docked'
        ? '已切换为「中央内联停靠标签」模式：ER 图、笔记本、向量/图库、湖仓、结构对比与 Git 均非阻塞内联打开'
        : '已切换为「居中悬浮弹窗」模式：工具工作台将以独立弹窗打开',
    );
  }

  function openSqlNotebookFromWorkspace(forceFloating = false) {
    const edTab = deps.activeTab.value;
    const selectedText = deps.editorRef.value?.getSelectedText?.()?.trim() || '';
    const profileId = edTab?.profileId ?? deps.activeProfile.value?.id ?? '';
    const dbName = edTab?.dbName ?? deps.selectedDbName.value ?? '';
    const sql = selectedText || edTab?.content?.trim() || '';
    if (!forceFloating && deps.workspaceTabs.presentationMode.value === 'docked') {
      deps.workspaceTabs.openStudioTab({ kind: 'sql-notebook', profileId, dbName, sql });
      deps.setEditorCollapsed(false);
      return;
    }
    deps.ultimateWorkspace.openSqlNotebook({ profileId, dbName, sql });
  }

  function openWorkspaceGitFromWorkspace(forceFloating = false) {
    const rootDir =
      deps.activeProject.value?.rootDir ||
      deps.mountedDir.value ||
      deps.workspaceInfo.value?.workspaceDir ||
      '';
    const activeFilePath = deps.activeTab.value?.path ?? null;
    if (!forceFloating && deps.workspaceTabs.presentationMode.value === 'docked') {
      deps.workspaceTabs.openStudioTab({
        kind: 'workspace-git',
        workspacePath: rootDir,
        activeFilePath,
      });
      deps.setEditorCollapsed(false);
      return;
    }
    deps.ultimateWorkspace.openWorkspaceGit({ workspacePath: rootDir, activeFilePath });
  }

  function openMppLakeStreamFromWorkspace(tab: MppLakeStreamTab = 'mpp', forceFloating = false) {
    const edTab = deps.activeTab.value;
    const profileId = edTab?.profileId ?? deps.activeProfile.value?.id ?? '';
    const dbName = edTab?.dbName ?? deps.selectedDbName.value ?? '';
    if (!forceFloating && deps.workspaceTabs.presentationMode.value === 'docked') {
      deps.workspaceTabs.openStudioTab({ kind: 'mpp-lake-stream', profileId, dbName, mppTab: tab });
      deps.setEditorCollapsed(false);
      return;
    }
    deps.ultimateWorkspace.openMppLakeStream(tab, { profileId, dbName });
  }

  function openVectorGraphStudioFromWorkspace(tab: VectorGraphTab = 'vector', forceFloating = false) {
    const edTab = deps.activeTab.value;
    const selectedText = deps.editorRef.value?.getSelectedText?.()?.trim() || '';
    const profileId = edTab?.profileId ?? deps.activeProfile.value?.id ?? '';
    const dbName = edTab?.dbName ?? deps.selectedDbName.value ?? '';
    const sql = selectedText || edTab?.content?.trim() || '';
    if (!forceFloating && deps.workspaceTabs.presentationMode.value === 'docked') {
      deps.workspaceTabs.openStudioTab({
        kind: 'vector-graph-studio',
        profileId,
        dbName,
        sql,
        vectorTab: tab,
      });
      deps.setEditorCollapsed(false);
      return;
    }
    deps.vectorGraphInitialProfileId.value = profileId;
    deps.vectorGraphInitialDbName.value = dbName;
    deps.vectorGraphInitialSql.value = sql;
    deps.vectorGraphInitialTab.value = tab;
    deps.vectorGraphFloatingVisible.value = true;
  }

  function openCloudTunnelModal() {
    deps.cloudTunnelModalOpen.value = true;
  }

  function handleApplyTunnelToConnection(payload: {
    host: string;
    port: number;
    label: string;
    tunnelId: string;
    kind: 'k8s_port_forward' | 'ssh_proxy_jump';
  }) {
    deps.cloudTunnelModalOpen.value = false;
    const prefill: ConnectionProfile = {
      id: '',
      name: `${payload.label || '私网隧道'} (127.0.0.1:${payload.port})`,
      projectId: deps.activeProjectId.value,
      dbType: 'postgreSql',
      env: 'DEV',
      tags: [payload.kind === 'k8s_port_forward' ? 'k8s-tunnel' : 'ssh-jump'],
      resourceGroups: [],
      capabilities: {
        canQuery: true,
        canDml: true,
        canDdl: true,
        canExport: true,
        canDryRun: true,
        hasMasking: false,
        canRollback: true,
        canRelease: false,
      },
      mode: {
        kind: 'direct',
        config: {
          dbType: 'postgreSql',
          host: payload.host || '127.0.0.1',
          port: payload.port,
          database: 'postgres',
          jdbcUrl: `jdbc:postgresql://${payload.host || '127.0.0.1'}:${payload.port}/postgres`,
          readOnly: false,
        },
      },
      fingerprint: {
        dbType: 'postgreSql',
        host: payload.host || '127.0.0.1',
        port: payload.port,
        database: 'postgres',
      },
    };
    deps.openConnectionModal(prefill);
    deps.setStatus(`已将私网隧道 ${payload.host}:${payload.port} 填入新建连接配置`);
  }

  function handlePopoutStudioTabToFloating(tab: DockedWorkspaceTab) {
    deps.workspaceTabs.closeStudioTab(tab.id);
    if (tab.kind === 'sql-notebook') {
      deps.ultimateWorkspace.openSqlNotebook({ profileId: tab.profileId, dbName: tab.dbName, sql: tab.sql });
    } else if (tab.kind === 'workspace-git') {
      deps.ultimateWorkspace.openWorkspaceGit({
        workspacePath:
          tab.workspacePath ||
          deps.activeProject.value?.rootDir ||
          deps.mountedDir.value ||
          deps.workspaceInfo.value?.workspaceDir ||
          '',
        activeFilePath: tab.activeFilePath ?? deps.activeTab.value?.path ?? null,
      });
    } else if (tab.kind === 'mpp-lake-stream') {
      deps.ultimateWorkspace.openMppLakeStream(tab.mppTab || 'mpp', {
        profileId: tab.profileId,
        dbName: tab.dbName,
      });
    } else if (tab.kind === 'vector-graph-studio') {
      openVectorGraphStudioFromWorkspace(tab.vectorTab || 'vector', true);
    } else if (tab.kind === 'schema-diff') {
      deps.wholeDbDiffInitialSourceProfileId.value = tab.profileId;
      deps.wholeDbDiffInitialSourceDb.value = tab.dbName;
      deps.wholeDbDiffVisible.value = true;
    } else if (tab.kind === 'er-diagram') {
      const prof = deps.connections.value.find((c) => c.id === tab.profileId) ?? deps.activeProfile.value;
      if (prof) {
        deps.erDiagramProfile.value = prof;
        deps.erDiagramDbName.value = tab.dbName;
        deps.erDiagramVisible.value = true;
      }
    }
  }

  function handleSelectBottomDockTool(tool: BottomDockToolKind) {
    if (tool === 'results') {
      if (
        deps.bottomVisible.value &&
        deps.workspaceTabs.bottomDockTool.value === 'results' &&
        deps.activeServiceTab.value === 'result'
      ) {
        deps.setBottomVisible(false);
        return;
      }
      deps.workspaceTabs.bottomDockTool.value = 'results';
      deps.workspaceTabs.bottomDockCollapsed.value = false;
      deps.activeServiceTab.value = 'result';
      deps.setBottomVisible(true);
      return;
    }
    if (tool === 'output') {
      if (
        deps.bottomVisible.value &&
        deps.workspaceTabs.bottomDockTool.value === 'output' &&
        deps.activeServiceTab.value === 'output'
      ) {
        deps.setBottomVisible(false);
        return;
      }
      deps.workspaceTabs.bottomDockTool.value = 'output';
      deps.workspaceTabs.bottomDockCollapsed.value = false;
      deps.activeServiceTab.value = 'output';
      deps.setBottomVisible(true);
      return;
    }
    if (deps.bottomVisible.value && deps.workspaceTabs.bottomDockTool.value === tool) {
      deps.setBottomVisible(false);
      return;
    }
    deps.workspaceTabs.bottomDockTool.value = tool;
    deps.workspaceTabs.bottomDockCollapsed.value = false;
    deps.setBottomVisible(true);
  }

  function handlePromoteBottomToolToCenter(kind: DockedStudioKind) {
    if (kind === 'workspace-git') {
      openWorkspaceGitFromWorkspace();
    } else if (kind === 'vector-graph-studio') {
      openVectorGraphStudioFromWorkspace('lineage');
    }
  }

  async function handleTearOffStudioTab(tab: DockedWorkspaceTab) {
    try {
      const ok = await openDetachedToolWindow(tab);
      deps.setStatus(ok ? `已在独立副屏窗口打开「${tab.title}」` : '未能打开独立副屏窗口', !ok);
    } catch (err) {
      deps.setStatus(`打开独立副屏窗口失败: ${String(err)}`, true);
    }
  }

  // ==================== Scratches, Attached External Dirs & Search Everywhere ====================
  async function handleCreateScratchFile(payload?: { fileName?: string; initialContent?: string }) {
    const name =
      payload?.fileName?.trim() || suggestNextScratchName(deps.localScratches.value.map((s) => s.name));
    const content = payload?.initialContent ?? `-- 临时草稿 ${name}（不污染项目 Git 目录）\n`;
    let savedPath: string | undefined;
    if (isTauriRuntime()) {
      try {
        const p = await saveConsoleScratch(name, content);
        if (p) savedPath = p;
      } catch {
        // fallback
      }
    }
    const meta: ScratchFileMeta = {
      id: `scratch-${Date.now()}`,
      name,
      path: savedPath,
      updatedAt: new Date().toISOString(),
    };
    deps.localScratches.value = [meta, ...deps.localScratches.value.filter((s) => s.name !== name)].slice(
      0,
      50,
    );
    saveLocalScratches(deps.localScratches.value);
    if (savedPath) {
      await deps.openLocalFileByPath(savedPath);
    } else {
      deps.createNewConsoleTab(content);
    }
    deps.setStatus(`已新建临时草稿「${name}」`);
  }

  async function handleOpenScratchFile(scratch: ScratchFileMeta) {
    if (scratch.path) {
      await deps.openLocalFileByPath(scratch.path);
    } else {
      deps.createNewConsoleTab(`-- 临时草稿 ${scratch.name}\n`);
    }
  }

  function handleDeleteScratchFile(id: string) {
    deps.localScratches.value = deps.localScratches.value.filter((s) => s.id !== id);
    saveLocalScratches(deps.localScratches.value);
    deps.setStatus('已移除临时草稿记录');
  }

  async function handleAttachExternalDir(dirPath?: string) {
    let target = dirPath?.trim() || '';
    if (!target && isTauriRuntime()) {
      try {
        target = (await pickDirectoryToMount()) || '';
      } catch {
        return;
      }
    }
    if (!target) return;
    deps.attachedExternalDirs.value = addAttachedExternalDir(target);
    await deps.loadDirectory(target);
    deps.setStatus(`已挂载外部脚本目录: ${target}`);
  }

  function handleDetachExternalDir(dirPath: string) {
    deps.attachedExternalDirs.value = removeAttachedExternalDir(dirPath);
    deps.setStatus(`已取消挂载外部目录: ${dirPath}`);
  }

  async function handleOpenAttachedDir(dirPath: string) {
    if (!dirPath) return;
    deps.mountedDir.value = dirPath;
    await deps.loadDirectory(dirPath);
    deps.setStatus(`已切换到外部脚本目录: ${dirPath}`);
  }

  const searchEverywhereSymbols = computed<SearchEverywhereSymbolItem[]>(() => {
    const out: SearchEverywhereSymbolItem[] = [];
    const profileNameMap = new Map(deps.connections.value.map((c) => [c.id, c.name]));
    for (const [key, list] of Object.entries(deps.tablesByKey)) {
      const idx = key.indexOf(':');
      if (idx < 0) continue;
      const profileId = key.slice(0, idx);
      const dbName = key.slice(idx + 1);
      const profileName = profileNameMap.get(profileId);
      for (const tb of list) {
        out.push({
          id: `tb:${profileId}:${dbName}:${tb.name}`,
          kind: isViewTableType(tb.tableType) ? 'view' : 'table',
          name: tb.name,
          profileId,
          profileName,
          dbName,
          tableName: tb.name,
          comment: tb.comment ?? null,
        });
      }
    }
    for (const [key, cols] of Object.entries(deps.columnsByKey)) {
      const parts = key.split(':');
      if (parts.length < 3) continue;
      const [profileId, dbName, ...rest] = parts;
      const tableName = rest.join(':');
      const profileName = profileNameMap.get(profileId);
      for (const col of cols) {
        out.push({
          id: `col:${profileId}:${dbName}:${tableName}:${col.name}`,
          kind: 'column',
          name: col.name,
          profileId,
          profileName,
          dbName,
          tableName,
          dataType: col.dataType,
          comment: col.comment ?? null,
        });
      }
    }
    for (const [key, routines] of Object.entries(deps.routinesByKey)) {
      const idx = key.indexOf(':');
      if (idx < 0) continue;
      const profileId = key.slice(0, idx);
      const dbName = key.slice(idx + 1);
      const profileName = profileNameMap.get(profileId);
      for (const rt of routines) {
        out.push({
          id: `rt:${profileId}:${dbName}:${rt.name}`,
          kind: 'routine',
          name: rt.name,
          profileId,
          profileName,
          dbName,
          badge: rt.kind,
        });
      }
    }
    return out;
  });

  const searchEverywhereFiles = computed<SearchEverywhereFileItem[]>(() => {
    const seen = new Set<string>();
    const out: SearchEverywhereFileItem[] = [];
    const pushFile = (path: string, name: string, dirLabel?: string, isScratch?: boolean) => {
      if (!path || seen.has(path)) return;
      seen.add(path);
      const dot = name.lastIndexOf('.');
      out.push({
        id: path,
        path,
        name,
        dirLabel,
        isScratch,
        extension: dot > 0 ? name.slice(dot + 1).toLowerCase() : null,
      });
    };
    for (const s of deps.localScratches.value) {
      if (s.path) pushFile(s.path, s.name, '临时草稿', true);
    }
    for (const ent of deps.workspaceEntries.value) {
      if (!ent.isDir) pushFile(ent.path, ent.name, deps.mountedDir.value || '工作区');
    }
    for (const p of deps.recentFiles.value) {
      pushFile(p, deps.extractFileName(p), '最近打开');
    }
    return out;
  });

  async function handleSelectSearchEverywhereSymbol(payload: {
    item: SearchEverywhereSymbolItem;
    intent: 'open-data' | 'view-ddl';
  }) {
    deps.commandPaletteVisible.value = false;
    const prof = deps.connections.value.find((c) => c.id === payload.item.profileId);
    if (!prof) return;
    const targetTable = payload.item.tableName || payload.item.name;
    if (payload.intent === 'view-ddl') {
      await deps.handleViewDdl(prof, payload.item.dbName, targetTable);
    } else {
      const sql = `${buildTablePageQuerySql({
        dbName: payload.item.dbName,
        tableName: targetTable,
        engineKey: deps.engineKeyOf(prof),
        limit: 100,
        offset: 0,
      })};`;
      await deps.executeStatementsBatch([sql], targetTable, prof, payload.item.dbName, targetTable);
    }
  }

  async function handleSelectSearchEverywhereFile(item: SearchEverywhereFileItem) {
    deps.commandPaletteVisible.value = false;
    await deps.openLocalFileByPath(item.path);
  }

  // ==================== Command Palette Action Dispatcher ====================
  function handleExecuteCommandPaletteAction(actionId: string) {
    deps.commandPaletteVisible.value = false;
    switch (actionId) {
      case 'competitor-migration':
        openCompetitorMigrationModal();
        break;
      case 'visual-modify-table':
        void openVisualModifyTableModal();
        break;
      case 'interactive-data-dict':
        openInteractiveDataDictionaryModal();
        break;
      case 'cross-db-data-sync':
        openDataSyncReconcilerModal('sync');
        break;
      case 'logical-shard-query':
        openDataSyncReconcilerModal('shard');
        break;
      case 'sql-unit-test-sarif':
        openDataSyncReconcilerModal('unittest');
        break;
      case 'new-console':
        deps.createNewConsoleTab('');
        break;
      case 'run-current':
        void deps.runActiveEditor(false);
        break;
      case 'run-all':
        void deps.runActiveEditor(true);
        break;
      case 'explain-plan':
        deps.handleGenerateExplainPlan('standard', 'new-console');
        break;
      case 'format-sql':
        void deps.formatActiveSql();
        break;
      case 'sql-formatter-profile':
        deps.sqlFormatterProfileVisible.value = true;
        break;
      case 'visual-query-builder':
        deps.openVisualQueryBuilder();
        break;
      case 'bi-dashboard':
        deps.openBiDashboardModal();
        break;
      case 'sql-profiler':
        deps.openRoutineProfilerModal('profiler');
        break;
      case 'index-advisor':
        deps.openRoutineProfilerModal('index');
        break;
      case 'routine-designer':
        deps.openRoutineProfilerModal('routine');
        break;
      case 'olap-cluster':
        deps.openRoutineProfilerModal('olap');
        break;
      case 'virtual-fk-dict':
        deps.virtualFkModalVisible.value = true;
        break;
      case 'ai-sql-assist':
        deps.openAiSqlAssistant(deps.lastSqlErrorMessage.value ? 'fix_error' : 'text_to_sql');
        break;
      case 'local-history':
        deps.openLocalHistoryForActiveTab();
        break;
      case 'split-editor':
        deps.toggleSplitEditor();
        break;
      case 'detach-window':
        if (deps.activeTab.value) void deps.handleDetachTabToWindow(deps.activeTab.value);
        break;
      case 'find-in-db':
        deps.openFindInDbModal();
        break;
      case 'object-search':
        deps.handleOpenObjectSearch();
        break;
      case 'whole-db-diff':
        deps.openWholeDbDiffModal();
        break;
      case 'table-schema-diff':
        deps.handleOpenSchemaDiff();
        break;
      case 'data-diff':
        deps.handleOpenCommercialTool('data-diff');
        break;
      case 'data-transfer':
        deps.handleOpenCommercialTool('data-transfer');
        break;
      case 'data-dict':
        openInteractiveDataDictionaryModal();
        break;
      case 'er-diagram':
        void deps.handleOpenErDiagram();
        break;
      case 'create-table':
        deps.openCreateTableFromToolbar();
        break;
      case 'mock-data':
        deps.openMockDataModal();
        break;
      case 'backup-wizard':
        deps.openBackupRestoreModal(undefined, undefined, 'backup');
        break;
      case 'restore-wizard':
        deps.openBackupRestoreModal(undefined, undefined, 'restore');
        break;
      case 'streaming-import':
        deps.openStreamingImportWizard();
        break;
      case 'automation-tasks':
        deps.openAutomationTasksModal();
        break;
      case 'visual-explain-dag':
        deps.openDataGripPowerModal('explain');
        break;
      case 'find-db-usages':
        deps.openDataGripPowerModal('usages-rename');
        break;
      case 'sql-generator-ddl':
        deps.openDataGripPowerModal('sql-generator');
        break;
      case 'session-stream-mgr':
        deps.openDataGripPowerModal('sessions-stream');
        break;
      case 'clipboard-virtual-grid':
        deps.openDataGripPowerModal('clipboard-grid');
        break;
      case 'toggle-vim-mode':
        deps.toggleEditorVimMode();
        break;
      case 'toggle-inlay-hints':
        deps.toggleEditorInlayHints();
        break;
      case 'toggle-split-direction':
        deps.toggleSplitEditorDirection();
        break;
      case 'new-scratch-sql':
        void handleCreateScratchFile();
        break;
      case 'data-profiling-omni':
        deps.openCompetitorOmniModal('profiling');
        break;
      case 'federated-sql-omni':
        deps.openCompetitorOmniModal('federated');
        break;
      case 'migration-assess-omni':
        deps.openCompetitorOmniModal('migration');
        break;
      case 'serverless-lakehouse-omni':
        deps.openCompetitorOmniModal('lakehouse');
        break;
      case 'sql-notebook':
        openSqlNotebookFromWorkspace();
        break;
      case 'workspace-git':
        openWorkspaceGitFromWorkspace();
        break;
      case 'mpp-lake-stream-doris':
        openMppLakeStreamFromWorkspace('mpp');
        break;
      case 'mpp-lake-stream-cloud':
        openMppLakeStreamFromWorkspace('cloud');
        break;
      case 'mpp-lake-stream-es':
        openMppLakeStreamFromWorkspace('es');
        break;
      case 'mpp-lake-stream-stream':
        openMppLakeStreamFromWorkspace('stream');
        break;
      case 'routine-pl-debugger':
        deps.openRoutineProfilerModal('debugger');
        break;
      case 'parallel-chunked-backup':
        deps.openBackupRestoreModal(undefined, undefined, 'parallel_backup');
        break;
      case 'vector-graph-studio':
        openVectorGraphStudioFromWorkspace('vector');
        break;
      case 'column-lineage-studio':
        openVectorGraphStudioFromWorkspace('lineage');
        break;
      case 'cloud-tunnel-manager':
        openCloudTunnelModal();
        break;
      case 'inline-ai-diff-rewrite':
        deps.openInlineAiDiffRewrite();
        break;
      case 'streaming-volume-backup':
        deps.openBackupRestoreModal(undefined, undefined, 'streaming_backup');
        break;
      case 'toggle-studio-dock-mode':
        handleToggleStudioDockMode();
        break;
      case 'freeze-inactive-tabs':
        deps.handleManualFreezeInactiveTabs();
        break;
      case 'user-privileges':
        deps.openUserPrivilegeModal();
        break;
      case 'server-monitor':
        deps.handleOpenServerMonitor();
        break;
      case 'mongo-studio':
        deps.openMultiEngineStudio('mongodb');
        break;
      case 'duckdb-studio':
        deps.openMultiEngineStudio('duckdb');
        break;
      case 'es-studio':
        deps.openMultiEngineStudio('elasticsearch');
        break;
      case 'new-connection':
        deps.openConnectionModal(null);
        break;
      case 'data-sources':
        deps.openDataSourcesDialog(false);
        break;
      case 'import-export-conn':
        deps.activeModal.value = 'import';
        break;
      case 'cloud-backup':
        deps.openPacerServerModal(null, null, 'overview');
        break;
      case 'mcp-server':
        deps.openMcpServerModal();
        break;
      case 'local-drivers':
        deps.openLocalDriversModal(null);
        break;
      case 'keymap-config':
        deps.openShortcutsModal('keymap');
        break;
      case 'toggle-fullscreen':
        void deps.handleToggleFullscreen();
        break;
      case 'maximize-editor':
        deps.handleToggleMaximizeEditor();
        break;
      case 'theme-light':
        deps.applyTheme('light');
        break;
      case 'theme-dark':
        deps.applyTheme('dark');
        break;
      case 'theme-eyecare':
        deps.applyTheme('eyecare');
        break;
      default:
        break;
    }
  }

  return {
    competitorMigrationVisible,
    visualModifyTableVisible,
    dataDictionaryVisible,
    dataSyncReconcilerVisible,
    omniModalRegistryProps,
    openCompetitorMigrationModal,
    openVisualModifyTableModal,
    openInteractiveDataDictionaryModal,
    openDataSyncReconcilerModal,
    handleDirectQueryDataFile,
    handleToggleStudioDockMode,
    openSqlNotebookFromWorkspace,
    openWorkspaceGitFromWorkspace,
    openMppLakeStreamFromWorkspace,
    openVectorGraphStudioFromWorkspace,
    openCloudTunnelModal,
    handleApplyTunnelToConnection,
    handlePopoutStudioTabToFloating,
    handleSelectBottomDockTool,
    handlePromoteBottomToolToCenter,
    handleTearOffStudioTab,
    handleCreateScratchFile,
    handleOpenScratchFile,
    handleDeleteScratchFile,
    handleAttachExternalDir,
    handleDetachExternalDir,
    handleOpenAttachedDir,
    searchEverywhereSymbols,
    searchEverywhereFiles,
    handleSelectSearchEverywhereSymbol,
    handleSelectSearchEverywhereFile,
    handleExecuteCommandPaletteAction,
  };
}
