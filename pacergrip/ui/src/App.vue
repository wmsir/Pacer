<script setup lang="ts">
import {
  computed,
  markRaw,
  nextTick,
  onBeforeUnmount,
  onMounted,
  reactive,
  ref,
  shallowReactive,
  shallowRef,
  watch,
} from 'vue';
import { initLocaleFromHost, SUPPORTED_LOCALES, useI18n } from './i18n';
import {
  analyzeSql,
  assignConnectionProject,
  bindProjectRootDir,
  cancelQuery,
  checkAppUpdate,
  closeConsoleSession,
  commitTransaction,
  consumeOhosPendingOpenFile,
  createDemoMarkdownFile,
  createDemoSqliteConnection,
  createSamplePlugin,
  createWorkspaceDir,
  createWorkspaceFile,
  deleteConnection,
  deleteHistoryEntry,
  deleteProject,
  deleteWorkspaceEntry,
  disconnectConnection,
  duplicateWorkspaceFile,
  ensureProjectScriptsDir,
  executeSql,
  explainSql,
  exportConnectionsXlsx,
  exportDbeaverDbp,
  exportDbeaverFolder,
  exportDbeaverJson,
  exportPacerBundle,
  exportQueryToFile,
  exportSqlDump,
  extractStatementAtCursor,
  formatSql,
  getEffectivePacerInstanceId,
  getHybridProxyInfo,
  getLocalDriverBadgeInfo,
  getOhosPlatformInfo,
  getPacerManagedInfo,
  getPreviewDefaultScriptsRoot,
  getTableDdl,
  getTransactionStatus,
  getWorkspaceInfo,
  importDbeaverPath,
  importDbeaverText,
  importPacerBundle,
  installOhosClipboardBridge,
  isHybridServerProxyProfile,
  isOhosRuntime,
  isPacerManagedProfile,
  isServerProxiedProfile,
  isTauriRuntime,
  isThirdPartyGovernancePlugin,
  listActiveConnections,
  listColumns,
  listConnections,
  listDatabases,
  listExtensions,
  listForeignKeys,
  listIndexes,
  listLocalPlugins,
  listProjects,
  listQueryHistory,
  listRoutines,
  listTables,
  listWorkspaceFiles,
  loadSchemaCacheSnapshot,
  mcpGetStatus,
  normalizeLocalDbType,
  openDetachedEditorWindow,
  openExternalUrl,
  openTextFile,
  pacerAuditCheck,
  pacerCloudBackupMeta,
  pacerCloudBackupUpload,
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
  pickDirectoryToMount,
  pickExportFolderPath,
  pickQueryExportPath,
  pickSaveDbeaverDbpPath,
  pickSaveFilePath,
  pickSavePacerBundlePath,
  pickSaveSqlDumpPath,
  pickSaveXlsxPath,
  pickSqlScriptFile,
  pickTextFileToOpen,
  renameWorkspaceEntry,
  revealInExplorer,
  revokeOhosPrivacyConsent,
  rollbackTransaction,
  runSqlFileStream,
  saveConnection,
  saveConsoleScratch,
  saveProject,
  saveSchemaCacheSnapshot,
  saveTextFile,
  setOhosCanConsumeBack,
  setProfileProxyMode,
  setSessionSearchPath,
  setTransactionMode,
  subscribeHostEvent,
  syncOhosWindowTheme,
  testConnection,
  toggleHistoryPin,
  toggleWindowFullscreen,
  type CloudBackupRestoreResultDto,
  type ColumnMeta,
  type ConnectionDraft,
  type ConnectionProfile,
  type DatabaseMeta,
  type DbObjectUsageHitDto,
  type DirectConfig,
  type ExtensionMeta,
  type ForeignKeyMeta,
  type IndexMeta,
  type LocalPluginManifest,
  type MarkdownSqlBlock,
  type McpStatusDto,
  type SchemaCacheSnapshotDto,
  type NonProdGovernancePolicyDto,
  type OpenedFileDto,
  type PacerClientPrefsDto,
  type PacerSessionDto,
  type PacerSqlTicketDto,
  type PacerSyncResultDto,
  type ProjectDraft,
  type QueryHistoryEntry,
  type RoutineMeta,
  type ScriptAnalysis,
  type TableMeta,
  type TransactionStatus,
  type UpdateCheckResultDto,
  type WorkspaceFileEntry,
  type WorkspaceInfoDto,
  type WorkspaceProject,
} from './api/ipc';
import {
  BUILTIN_SNIPPETS,
  buildDropTableSql,
  buildDropViewSql,
  buildExplainPlanSql,
  buildRedisCountCommand,
  buildRedisInspectCommand,
  buildTruncateTableSql,
  compileFilterMatcher,
  convertSelectionToSqlIn,
  countLines,
  escapeSqlAsCodeString,
  estimateUtf8Bytes,
  extractDmlTargetTable,
  extractMarkdownSqlBlocksLocal,
  extractRedisCommandAtLine,
  extractSingleTableTarget,
  extractSqlParameters,
  formatBytes,
  formatSqlLiteral,
  formatViewMutationError,
  generateMockInsertSql,
  getEngineDisplayName,
  getExplainModesForEngine,
  isRedisEngineKey,
  isViewTableType,
  isWriteOrDdlStatement,
  minifySqlText,
  parseMarkdownSegments,
  quoteIdentifier,
  quoteRedisArg,
  splitRedisCommands,
  transformSqlTextCase,
  type ExplainPlanMode,
  type RedisEditableType,
  type SqlSnippet,
} from './utils/sqlTools';
import {
  buildTableCountQuerySql,
  buildTablePageQuerySql,
} from './utils/commercialTools';
import {
  FILE_MANAGER_LABEL,
  IS_MAC,
  formatComboDisplay,
  matchesCombo,
  useKeymap,
} from './utils/keymap';
import { useLiveTemplates, type SqlLiveTemplate } from './utils/liveTemplates';
import {
  parseSqlErrorDiagnostic,
  splitSqlStatementsWithRanges,
  type SqlErrorDiagnostic,
} from './utils/sqlIntel';
import CodeEditor, { type EditorCursorTelemetry } from './components/CodeEditor.vue';
import DatabaseTree, {
  type ConnectionHealthInfo,
  type FavoriteTableEntry,
} from './components/DatabaseTree.vue';
import FileExplorer from './components/FileExplorer.vue';
import IdeIcon from './components/IdeIcon.vue';
import ActionMenu, { type ActionMenuEntry } from './components/ActionMenu.vue';
import ResultGrid, {
  type ConsoleLogEntry,
  type GridMutationPreviewPayload,
  type ResultTabItem,
} from './components/ResultGrid.vue';
import type {
  ActiveModalKind,
  DangerModalContext,
  EncodingModalContext,
  ParamModalContext,
  SearchEverywhereItem,
} from './components/Modals.vue';
import type {
  ActiveToolModalKind,
  DbToolContext,
  TableToolContext,
} from './components/TableToolsModals.vue';
import type {
  AdvancedModalKind,
  RedisEditorInitialData,
} from './components/AdvancedToolsModals.vue';
import type { CommercialModalKind } from './components/CommercialToolsModals.vue';
import type {
  SqlDocCandidate,
  SqlToDocContext,
  SqlToDocSubmitPayload,
} from './components/SqlToDocModal.vue';
import type { VectorGraphTab } from './components/VectorAndGraphStudio.vue';
import DockedWorkspaceHost from './components/workspace/DockedWorkspaceHost.vue';
import BottomDockedToolStrip from './components/workspace/BottomDockedToolStrip.vue';
import StudioModalMountRegistry from './components/workspace/StudioModalMountRegistry.vue';
import SplitEditorPane from './components/editor/SplitEditorPane.vue';
import InlineAiSqlDiffBar from './components/editor/InlineAiSqlDiffBar.vue';
import {
  openDetachedToolWindow,
  useWorkspaceTabRouter,
  type BottomDockToolKind,
  type DockedStudioKind,
  type DockedWorkspaceTab,
} from './composables/useWorkspaceTabRouter';
import { useConnectionTreeActions } from './composables/useConnectionTreeActions';
import { useGovernanceWorkspace } from './composables/useGovernanceWorkspace';
import { useWorkspaceFileActions } from './composables/useWorkspaceFileActions';
import RightInspectorPanel from './components/workspace/RightInspectorPanel.vue';
import SqlSnippetsPanel from './components/workspace/SqlSnippetsPanel.vue';
import { useSqlArchiveAndHistory } from './composables/useSqlArchiveAndHistory';
import { useGlobalKeymapDispatcher } from './composables/useGlobalKeymapDispatcher';
import { useEditorSessionPersistence } from './composables/useEditorSessionPersistence';
import RedisWorkspace from './components/RedisWorkspace.vue';
import MongoWorkspace from './components/MongoWorkspace.vue';
import SqlParamPromptModal from './components/SqlParamPromptModal.vue';
import LocalHistoryModal, { recordLocalHistorySnapshot } from './components/LocalHistoryModal.vue';
import AiSqlAssistantDrawer, { type AiAssistMode } from './components/AiSqlAssistantDrawer.vue';
import WholeDbSchemaDiffModal from './components/WholeDbSchemaDiffModal.vue';
import FindInDatabaseModal from './components/FindInDatabaseModal.vue';
import UserPrivilegeModal from './components/UserPrivilegeModal.vue';
import MockDataModal from './components/MockDataModal.vue';
import BackupRestoreModal from './components/BackupRestoreModal.vue';
import AutomationTasksModal from './components/AutomationTasksModal.vue';
import CommandPaletteModal, { type CommandPaletteAction } from './components/CommandPaletteModal.vue';
import VisualQueryBuilderModal from './components/VisualQueryBuilderModal.vue';
import BiDashboardModal from './components/BiDashboardModal.vue';
import RoutineDesignerProfilerModal from './components/RoutineDesignerProfilerModal.vue';
import VirtualFkDictModal from './components/VirtualFkDictModal.vue';
import SqlFormatterProfileModal from './components/SqlFormatterProfileModal.vue';
import DataGripPowerModals, { type DataGripPowerModalMode } from './components/DataGripPowerModals.vue';
import CompetitorOmniModal, { type CompetitorOmniTab } from './components/CompetitorOmniModal.vue';
import SqlNotebookModal from './components/SqlNotebookModal.vue';
import WorkspaceGitModal from './components/WorkspaceGitModal.vue';
import MppLakeStreamModal, { type MppLakeStreamTab } from './components/MppLakeStreamModal.vue';
import {
  buildAppCommandPaletteActions,
  buildAppSearchEverywhereBaseActions,
  buildStripeMoreMenuEntries,
  buildSubbarMoreMenuEntries,
  buildTabMoreMenuEntries,
  useUltimateParityWorkspace,
} from './composables/useUltimateParityWorkspace';
import {
  addAttachedExternalDir,
  loadAttachedExternalDirs,
  loadClipboardHistory,
  loadLocalScratches,
  pushClipboardHistoryEntry,
  removeAttachedExternalDir,
  saveLocalScratches,
  suggestNextScratchName,
  type AttachedExternalDirItem,
  type ClipboardHistoryEntry,
  type ScratchFileMeta,
  type SearchEverywhereFileItem,
  type SearchEverywhereSymbolItem,
} from './utils/datagripWorkbenchTools';
import type { VimMode } from './utils/datagripEditorIntel';
import {
  formatSqlWithProfile,
  loadSqlFormatterProfile,
  type SqlFormatterProfile,
} from './utils/smartJoinAndFormatter';
import { parseSqlParameters } from './utils/sqlParams';
import {
  detectDocFormat,
  extractFileName,
  formatNowTimestamp,
  formatSqlDocEntry,
  isFileNotFoundError,
  isUnauthorizedFileError,
  mergeDocContent,
} from './utils/sqlDocArchive';
import {
  classifyFileAccessError,
  isDemoHandbookPath,
  normalizeSlashPath,
  replaceRecentFilePath,
  sameFsPath,
} from './utils/workspacePathRecovery';
import {
  getPathBaseName,
  getPathParentDir,
  inferScriptFileKind,
  isPathEqualOrDescendant,
  normalizeFsPath,
  pathsEqual,
  remapPathAfterRename,
} from './utils/projectScripts';

interface EditorTab {
  id: string;
  title: string;
  path: string | null;
  fileKind: string;
  content: string;
  savedContent: string;
  encoding: string;
  hasBom: boolean;
  lineEnding: 'CRLF' | 'LF';
  byteSize: number;
  readOnly: boolean;
  profileId: string;
  dbName: string;
  mdViewMode: 'source' | 'split' | 'preview';
  cursor: EditorCursorTelemetry;
  pinned?: boolean;
  tabColor?: string | null;
}

const { t, locale, setLocale, toggleLocale, getLocaleNativeName } = useI18n();
const keymap = useKeymap();

// Theme (Apple Light default, Apple Dark, Soft Sage Eye-Care)
export type AppTheme = 'dark' | 'light' | 'eyecare';

function loadInitialTheme(): AppTheme {
  const saved = localStorage.getItem('pacergrip.theme');
  if (saved === 'dark' || saved === 'light' || saved === 'eyecare') return saved;
  return 'light';
}

const theme = ref<AppTheme>(loadInitialTheme());

function applyTheme(next: AppTheme) {
  theme.value = next;
  document.documentElement.setAttribute('data-theme', next);
  localStorage.setItem('pacergrip.theme', next);
  syncOhosWindowTheme(next);
}

// HarmonyOS & Responsive PC / Tablet / Phone State
const isOhosEnv = isOhosRuntime();
const ohosPlatformInfo = getOhosPlatformInfo();
const viewportWidth = ref<number>(typeof window !== 'undefined' ? window.innerWidth : 1380);
const isPhoneViewport = computed(() => viewportWidth.value < 768);
const isTabletViewport = computed(() => viewportWidth.value >= 768 && viewportWidth.value < 960);
const isCompactDesktop = computed(() => viewportWidth.value < 1180);
const mobilePane = ref<'database' | 'editor' | 'results' | 'files'>('editor');

watch(isTabletViewport, (tablet) => {
  if (tablet) {
    leftTool.value = null;
    rightTool.value = null;
  }
});

watch(isCompactDesktop, (compact) => {
  if (compact && leftTool.value !== null && rightTool.value !== null) {
    rightTool.value = null;
  }
});
const ohosPrivacyModalOpen = ref(false);
const ohosLegalTab = ref<'summary' | 'privacy' | 'terms'>('summary');

let windowResizeRafId: number | null = null;
function handleWindowResize() {
  if (typeof window === 'undefined' || windowResizeRafId !== null) return;
  windowResizeRafId = window.requestAnimationFrame(() => {
    windowResizeRafId = null;
    viewportWidth.value = window.innerWidth;
  });
}

function selectMobilePane(pane: 'database' | 'editor' | 'results' | 'files') {
  mobilePane.value = pane;
  if (pane === 'database') {
    leftTool.value = 'database';
    rightTool.value = null;
  } else if (pane === 'files') {
    if (filesDockSide.value === 'left') {
      leftTool.value = 'files';
      rightTool.value = null;
    } else {
      rightTool.value = 'files';
      leftTool.value = null;
    }
  } else if (pane === 'results') {
    leftTool.value = null;
    rightTool.value = null;
    setBottomVisible(true);
    editorCollapsed.value = false;
  } else {
    leftTool.value = null;
    rightTool.value = null;
    editorCollapsed.value = false;
  }
}

function handleOhosWithdrawPrivacy() {
  try {
    localStorage.clear();
  } catch {
    // Ignore storage error
  }
  ohosPrivacyModalOpen.value = false;
  revokeOhosPrivacyConsent();
}

function handleOhosBackPress(): boolean {
  if (ohosPrivacyModalOpen.value) {
    ohosPrivacyModalOpen.value = false;
    return true;
  }
  if (openMenu.value !== null) {
    openMenu.value = null;
    return true;
  }
  if (tabCtxMenu.visible) {
    tabCtxMenu.visible = false;
    return true;
  }
  if (pacerPluginHubOpen.value) {
    pacerPluginHubOpen.value = false;
    return true;
  }
  if (pacerTicketModalOpen.value) {
    pacerTicketModalOpen.value = false;
    return true;
  }
  if (pacerWorkflowOpen.value) {
    pacerWorkflowOpen.value = false;
    return true;
  }
  if (mcpServerModalOpen.value) {
    mcpServerModalOpen.value = false;
    return true;
  }
  if (localDriversModalOpen.value) {
    localDriversModalOpen.value = false;
    return true;
  }
  if (pacerServerModalOpen.value) {
    pacerServerModalOpen.value = false;
    return true;
  }
  if (updateModalOpen.value) {
    updateModalOpen.value = false;
    return true;
  }
  if (redisExpireModal.visible) {
    redisExpireModal.visible = false;
    return true;
  }
  if (commercialModalKind.value !== 'none') {
    commercialModalKind.value = 'none';
    return true;
  }
  if (erDiagramVisible.value) {
    erDiagramVisible.value = false;
    return true;
  }
  if (serverMonitorVisible.value) {
    serverMonitorVisible.value = false;
    return true;
  }
  if (advancedModalKind.value !== 'none') {
    advancedModalKind.value = 'none';
    return true;
  }
  if (activeToolModal.value !== 'none') {
    activeToolModal.value = 'none';
    return true;
  }
  if (activeModal.value !== 'none') {
    pendingCloseTabId.value = null;
    pendingParamExec.value = null;
    unsavedContext.value = null;
    activeModal.value = 'none';
    return true;
  }
  if (isPhoneViewport.value && mobilePane.value !== 'editor') {
    selectMobilePane('editor');
    return true;
  }
  if (isTabletViewport.value && (leftTool.value !== null || rightTool.value !== null)) {
    leftTool.value = null;
    rightTool.value = null;
    return true;
  }
  return false;
}

async function handleIncomingOhosFile(explicitPath?: string | null) {
  const target = (explicitPath || consumeOhosPendingOpenFile() || '').trim();
  if (!target) return;
  try {
    await openLocalFileByPath(target);
    if (isPhoneViewport.value) {
      selectMobilePane('editor');
    }
  } catch (err) {
    setStatus(`打开鸿蒙传入文件失败: ${String(err)}`, true);
  }
}

function onOhosWindowOpenFileEvent(ev: Event) {
  const detail = (ev as CustomEvent<{ path?: string }>).detail;
  void handleIncomingOhosFile(detail?.path ?? null);
}

function cycleTheme() {
  const order: AppTheme[] = ['dark', 'light', 'eyecare'];
  const next = order[(order.indexOf(theme.value) + 1) % order.length];
  applyTheme(next);
}

// Layout & Panels (DataGrip-Style 3-Column Workspace: Databases Left, Editor Center, Project Scripts Right)
const filesDockSide = ref<'left' | 'right'>(
  localStorage.getItem('pacer.filesDockSide') === 'left' ? 'left' : 'right',
);
const leftTool = ref<'database' | 'files' | 'snippets' | null>('database');
const rightTool = ref<'files' | 'structure' | 'extensions' | null>(
  filesDockSide.value === 'right' && (typeof window === 'undefined' || window.innerWidth >= 1180)
    ? 'files'
    : null,
);
const lastLeftTool = ref<'database' | 'files' | 'snippets'>('database');
const lastRightTool = ref<'files' | 'structure' | 'extensions'>(
  filesDockSide.value === 'right' ? 'files' : 'structure',
);

function toggleLeftSidebar() {
  if (leftTool.value !== null) {
    lastLeftTool.value = leftTool.value;
    leftTool.value = null;
  } else {
    leftTool.value =
      lastLeftTool.value === 'files' && filesDockSide.value !== 'left'
        ? 'database'
        : lastLeftTool.value;
  }
}

function toggleRightInspector() {
  if (rightTool.value !== null) {
    lastRightTool.value = rightTool.value;
    rightTool.value = null;
  } else {
    rightTool.value =
      lastRightTool.value === 'files' && filesDockSide.value !== 'right'
        ? 'structure'
        : lastRightTool.value;
  }
}
const bottomVisible = ref<boolean>(localStorage.getItem('pacer.bottomVisible') !== '0');
const editorCollapsed = ref<boolean>(localStorage.getItem('pacer.editorCollapsed') === '1');
const leftWidth = ref<number>(Number(localStorage.getItem('pacergrip.leftWidth')) || 252);
const rightWidth = ref<number>(Number(localStorage.getItem('pacergrip.rightWidth')) || 268);
const bottomHeight = ref<number>(Number(localStorage.getItem('pacergrip.bottomHeight')) || 270);
const openMenu = ref<
  | 'project'
  | 'file'
  | 'edit'
  | 'database'
  | 'tools'
  | 'help'
  | 'theme'
  | 'workspace-tools'
  | 'explain-plan'
  | 'subbar-more'
  | null
>(null);
const mainMenuBarVisible = ref(false);
const subbarMoreBtnRef = ref<HTMLButtonElement | null>(null);
const stripeMoreOpen = ref(false);
const stripeMoreBtnRef = ref<HTMLButtonElement | null>(null);
const tabMoreOpen = ref(false);
const tabMoreBtnRef = ref<HTMLButtonElement | null>(null);

function projectMonogram(name?: string | null): string {
  const clean = (name || 'P').trim();
  if (!clean) return 'P';
  const asciiParts = clean.split(/[\s_\-.]+/).filter(Boolean);
  if (asciiParts.length >= 2 && /^[A-Za-z0-9]/.test(asciiParts[0]) && /^[A-Za-z0-9]/.test(asciiParts[1])) {
    return `${asciiParts[0][0]}${asciiParts[1][0]}`.toUpperCase();
  }
  if (/^[A-Za-z0-9]+/.test(clean)) {
    return clean.slice(0, 2).toUpperCase();
  }
  return Array.from(clean)[0] || 'P';
}

function restoreDefaultIdeLayout() {
  filesDockSide.value = 'right';
  localStorage.setItem('pacer.filesDockSide', 'right');
  leftTool.value = 'database';
  rightTool.value = viewportWidth.value >= 1180 ? 'files' : null;
  leftWidth.value = 252;
  rightWidth.value = 268;
  bottomHeight.value = 260;
  setBottomVisible(true);
  setEditorCollapsed(false);
  setStatus('已恢复 OpenIDEA 默认三栏工作台布局');
}

function buildWorkspaceMenusCtx() {
  const tab = activeTab.value;
  return {
    t,
    getShortcut: (actionId: string) => keymap.getDisplay(actionId as any),
    leftTool: leftTool.value,
    rightTool: rightTool.value,
    filesDockSide: filesDockSide.value,
    bottomVisible: bottomVisible.value,
    activeServiceTab: activeServiceTab.value,
    mcpRunning: Boolean(mcpStatus.value?.running),
    hasActiveTab: Boolean(tab),
    hasSplitTab: Boolean(splitTab.value),
    splitEditorDirection: splitEditorDirection.value,
    editorCollapsed: editorCollapsed.value,
    canLocateCurrentFile: Boolean(tab && (tab.path || consoleScratchPaths[tab.id])),
    astOverallKind: astAnalysis.value?.overallKind ?? null,
    astWarnCount: astAnalysis.value
      ? astAnalysis.value.statements.reduce((a, s) => a + s.warnings.length, 0)
      : 0,
    canUseGovernance: canUseGovernanceActions.value,
    isMarkdownTab: isMarkdownTab.value,
    busy: busy.value,
    pacerQuickAuditing: pacerQuickAuditing.value,
    callbacks: {
      toggleLeftTool: (tool: 'database' | 'snippets') => {
        leftTool.value = leftTool.value === tool ? null : tool;
      },
      toggleRightTool: (tool: 'structure' | 'extensions') => {
        rightTool.value = rightTool.value === tool ? null : tool;
      },
      toggleFilesPanel: () => toggleFilesPanel(),
      openServiceTab: (st: 'result' | 'output' | 'history' | 'problems') => openServiceTab(st),
      openMcpServerModal: () => openMcpServerModal(),
      openLocalDriversModal: () => openLocalDriversModal(null),
      restoreDefaultIdeLayout: () => restoreDefaultIdeLayout(),
      createNewConsoleTab: () => createNewConsoleTab(''),
      openFileFromDialog: () => void openFileFromDialog(),
      saveActiveTab: () => void saveActiveTab(false),
      toggleSplitEditor: () => toggleSplitEditor(),
      detachActiveTab: () => {
        if (activeTab.value) void handleDetachTabToWindow(activeTab.value);
      },
      openLocalHistory: () => openLocalHistoryForActiveTab(),
      openDemoMarkdown: () => void openDemoMarkdownHandbook(),
      toggleEditorMinimize: () => toggleEditorMinimize(),
      closeActiveTab: () => {
        if (activeTab.value) closeEditorTab(activeTab.value.id);
      },
      archiveEditorSql: () => handleArchiveEditorSql(),
      toggleSplitDirection: () => toggleSplitEditorDirection(),
      openDataGripPowerModal: (mode: 'explain' | 'usages-rename' | 'sql-generator' | 'sessions-stream' | 'clipboard-grid') =>
        openDataGripPowerModal(mode),
      openCompetitorOmniModal: (omniTab: 'profiling' | 'federated' | 'migration' | 'lakehouse') =>
        openCompetitorOmniModal(omniTab),
      openAiSqlAssistant: () => openAiSqlAssistant('text_to_sql'),
      openVisualQueryBuilder: () => openVisualQueryBuilder(),
      openRoutineProfilerModal: (rtab: 'profiler' | 'debugger') => openRoutineProfilerModal(rtab),
      openSqlFormatterProfile: () => {
        sqlFormatterProfileVisible.value = true;
      },
      locateCurrentFile: () => {
        const cur = activeTab.value;
        if (cur) void locateFileInTreeByPath(cur.path || consoleScratchPaths[cur.id]);
      },
      quickServerAudit: () => void handleQuickServerAuditSql(),
      openPacerTicketSubmit: () => openPacerTicketSubmit(),
      openSqlNotebook: () => openSqlNotebookFromWorkspace(),
      openWorkspaceGit: () => openWorkspaceGitFromWorkspace(),
      openMppLakeStream: (mtab: MppLakeStreamTab) => openMppLakeStreamFromWorkspace(mtab),
      openVectorGraphStudio: (vtab?: VectorGraphTab) => openVectorGraphStudioFromWorkspace(vtab || 'vector'),
      openCloudTunnelModal: () => openCloudTunnelModal(),
      openInlineAiDiff: () => openInlineAiDiffRewrite(),
      toggleStudioDockMode: () => handleToggleStudioDockMode(),
      freezeInactiveTabsNow: () => handleManualFreezeInactiveTabs(),
    },
  };
}

const stripeMoreMenuItems = computed<ActionMenuEntry[]>(() =>
  buildStripeMoreMenuEntries(buildWorkspaceMenusCtx()),
);

const tabMoreMenuItems = computed<ActionMenuEntry[]>(() =>
  buildTabMoreMenuEntries(buildWorkspaceMenusCtx()),
);

const subbarMoreMenuItems = computed<ActionMenuEntry[]>(() =>
  buildSubbarMoreMenuEntries(buildWorkspaceMenusCtx()),
);
const showDemoManual = ref<boolean>(localStorage.getItem('pacer.hideDemoManual') !== '1');
const editorFontSize = ref<number>(
  Math.max(11, Math.min(22, Number(localStorage.getItem('pacer.editorFontSize')) || 13)),
);
const editorWordWrap = ref<boolean>(localStorage.getItem('pacer.editorWordWrap') === '1');
const editorInsertHints = ref<boolean>(localStorage.getItem('pacer.editorInsertHints') !== '0');
const stopScriptOnError = ref<boolean>(localStorage.getItem('pacer.stopScriptOnError') !== '0');

function toggleStopScriptOnError() {
  stopScriptOnError.value = !stopScriptOnError.value;
  localStorage.setItem('pacer.stopScriptOnError', stopScriptOnError.value ? '1' : '0');
  setStatus(
    stopScriptOnError.value
      ? '已开启「遇错停止」：执行多条语句时遇到失败将立即停止后续语句'
      : '已关闭「遇错停止」：执行多条语句时遇到失败仍会继续执行后续语句',
  );
}

function setEditorFontSize(next: number) {
  const clamped = Math.max(11, Math.min(22, next));
  editorFontSize.value = clamped;
  localStorage.setItem('pacer.editorFontSize', String(clamped));
}

function toggleEditorWordWrap() {
  editorWordWrap.value = !editorWordWrap.value;
  localStorage.setItem('pacer.editorWordWrap', editorWordWrap.value ? '1' : '0');
  setStatus(editorWordWrap.value ? '已开启编辑器自动换行' : '已关闭编辑器自动换行');
}

function toggleEditorInsertHints() {
  editorInsertHints.value = !editorInsertHints.value;
  localStorage.setItem('pacer.editorInsertHints', editorInsertHints.value ? '1' : '0');
  setStatus(
    editorInsertHints.value
      ? '已开启 INSERT 值前字段名内联提示'
      : '已关闭 INSERT 值前字段名内联提示（双击仍会高亮并提示对应字段）',
  );
}

function jumpToActiveInsertPair() {
  const pair = activeTab.value?.cursor.insertPair;
  if (!pair || !editorRef.value) return;
  if (pair.activeSide === 'value' && pair.columnFrom !== null && pair.columnTo !== null) {
    editorRef.value.jumpToRange(pair.columnFrom, pair.columnTo);
  } else if (pair.activeSide === 'column' && pair.valueFrom !== null && pair.valueTo !== null) {
    editorRef.value.jumpToRange(pair.valueFrom, pair.valueTo);
  } else {
    editorRef.value.focus();
  }
}

function setShowDemoManual(visible: boolean) {
  showDemoManual.value = visible;
  localStorage.setItem('pacer.hideDemoManual', visible ? '0' : '1');
}

function toggleFilesDockSide() {
  const next: 'left' | 'right' = filesDockSide.value === 'right' ? 'left' : 'right';
  filesDockSide.value = next;
  localStorage.setItem('pacer.filesDockSide', next);
  if (next === 'left') {
    if (rightTool.value === 'files') rightTool.value = 'structure';
    leftTool.value = 'files';
  } else {
    if (leftTool.value === 'files') leftTool.value = 'database';
    rightTool.value = 'files';
  }
  setStatus(`「本地文件与脚本」面板已切换至${next === 'right' ? '右侧' : '左侧'}`);
}

function openFilesPanel() {
  if (filesDockSide.value === 'left') {
    leftTool.value = 'files';
  } else {
    rightTool.value = 'files';
  }
}

function setBottomVisible(visible: boolean) {
  bottomVisible.value = visible;
  localStorage.setItem('pacer.bottomVisible', visible ? '1' : '0');
}

function setEditorCollapsed(collapsed: boolean) {
  editorCollapsed.value = collapsed;
  localStorage.setItem('pacer.editorCollapsed', collapsed ? '1' : '0');
}

function openServiceTab(tab: 'result' | 'output' | 'ddl' | 'history' | 'problems') {
  activeServiceTab.value = tab;
  setBottomVisible(true);
  if (isPhoneViewport.value) {
    mobilePane.value = 'results';
  }
}

function handleClickServicesStripeButton() {
  if (!bottomVisible.value) {
    openServiceTab('result');
    return;
  }
  if (activeServiceTab.value !== 'result' && activeServiceTab.value !== 'output') {
    activeServiceTab.value = 'result';
    return;
  }
  setBottomVisible(false);
}

function handleSelectServiceTab(tab: 'result' | 'output' | 'ddl' | 'history' | 'problems') {
  if (!bottomVisible.value) {
    activeServiceTab.value = tab;
    setBottomVisible(true);
  } else if (activeServiceTab.value === tab) {
    setBottomVisible(false);
  } else {
    activeServiceTab.value = tab;
  }
}

function toggleBottomMinimize() {
  setBottomVisible(!bottomVisible.value);
}

function toggleBottomMaximize() {
  if (!bottomVisible.value) {
    setBottomVisible(true);
    setEditorCollapsed(true);
  } else {
    setEditorCollapsed(!editorCollapsed.value);
  }
}

function toggleEditorMinimize() {
  setEditorCollapsed(!editorCollapsed.value);
}

function minimizeFilesPanel() {
  if (filesDockSide.value === 'left') {
    leftTool.value = null;
  } else {
    rightTool.value = null;
  }
}

function toggleFilesPanel() {
  if (filesDockSide.value === 'left') {
    leftTool.value = leftTool.value === 'files' ? null : 'files';
  } else {
    rightTool.value = rightTool.value === 'files' ? null : 'files';
  }
}

// Resize Dragging (RAF-throttled for 60fps smooth split resizing)
const draggingPane = ref<'left' | 'right' | 'bottom' | null>(null);
let dragStartPos = 0;
let dragStartSize = 0;
let resizeDragRafId: number | null = null;
let pendingResizePos = 0;

function startResize(pane: 'left' | 'right' | 'bottom', e: MouseEvent) {
  e.preventDefault();
  draggingPane.value = pane;
  dragStartPos = pane === 'bottom' ? e.clientY : e.clientX;
  pendingResizePos = dragStartPos;
  dragStartSize =
    pane === 'left' ? leftWidth.value : pane === 'right' ? rightWidth.value : bottomHeight.value;
  window.addEventListener('mousemove', onResizeMove);
  window.addEventListener('mouseup', stopResize);
}

function flushResizeMove() {
  resizeDragRafId = null;
  if (!draggingPane.value) return;
  if (draggingPane.value === 'left') {
    leftWidth.value = Math.max(200, Math.min(480, dragStartSize + (pendingResizePos - dragStartPos)));
  } else if (draggingPane.value === 'right') {
    rightWidth.value = Math.max(210, Math.min(460, dragStartSize - (pendingResizePos - dragStartPos)));
  } else if (draggingPane.value === 'bottom') {
    const maxBottomH =
      typeof window !== 'undefined' ? Math.max(540, Math.round(window.innerHeight * 0.72)) : 540;
    bottomHeight.value = Math.max(130, Math.min(maxBottomH, dragStartSize - (pendingResizePos - dragStartPos)));
  }
}

function onResizeMove(e: MouseEvent) {
  if (!draggingPane.value) return;
  pendingResizePos = draggingPane.value === 'bottom' ? e.clientY : e.clientX;
  if (resizeDragRafId === null) {
    resizeDragRafId = window.requestAnimationFrame(flushResizeMove);
  }
}

function stopResize() {
  if (resizeDragRafId !== null) {
    window.cancelAnimationFrame(resizeDragRafId);
    flushResizeMove();
  }
  if (draggingPane.value === 'left') {
    localStorage.setItem('pacergrip.leftWidth', String(leftWidth.value));
  } else if (draggingPane.value === 'right') {
    localStorage.setItem('pacergrip.rightWidth', String(rightWidth.value));
  } else if (draggingPane.value === 'bottom') {
    localStorage.setItem('pacergrip.bottomHeight', String(bottomHeight.value));
  }
  draggingPane.value = null;
  window.removeEventListener('mousemove', onResizeMove);
  window.removeEventListener('mouseup', stopResize);
}

// Projects & Database State
const projects = ref<WorkspaceProject[]>([
  {
    id: 'default-project',
    name: '默认项目',
    description: '默认多数据源工作区项目',
    color: '#3574F0',
    rootDir: null,
    createdAt: '',
  },
]);
const activeProjectId = ref<string>(
  localStorage.getItem('pacer.activeProjectId') || 'default-project',
);
const expandedProjects = reactive<Record<string, boolean>>(
  loadJsonStorage<Record<string, boolean>>('pacer.expandedProjects', { 'default-project': true }),
);

const activeProject = computed(
  () => projects.value.find((p) => p.id === activeProjectId.value) ?? projects.value[0],
);

const projectConnections = computed(() => {
  const isFirst = projects.value[0]?.id === activeProjectId.value;
  return connections.value.filter(
    (c) => c.projectId === activeProjectId.value || (isFirst && !c.projectId),
  );
});

const FILE_DB_BINDINGS_KEY = 'pacer.fileDbBindings.v1';

interface FileDbBinding {
  projectId?: string;
  profileId: string;
  dbName: string;
  updatedAt: number;
}

function normalizeBindingPath(path: string): string {
  const norm = path.replace(/\\/g, '/').trim();
  return IS_MAC ? norm : norm.toLowerCase();
}

function loadFileDbBindings(): Record<string, FileDbBinding> {
  try {
    const raw = localStorage.getItem(FILE_DB_BINDINGS_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, FileDbBinding>) : {};
  } catch {
    return {};
  }
}

const fileDbBindings: Record<string, FileDbBinding> = loadFileDbBindings();

function getFileDbBinding(path?: string | null): FileDbBinding | null {
  if (!path) return null;
  const key = normalizeBindingPath(path);
  return fileDbBindings[key] ?? null;
}

function saveFileDbBinding(
  path: string | null | undefined,
  profileId: string,
  dbName: string,
  projectId?: string,
) {
  if (!path || !profileId) return;
  const key = normalizeBindingPath(path);
  fileDbBindings[key] = {
    projectId,
    profileId,
    dbName: dbName || '',
    updatedAt: Date.now(),
  };
  const keys = Object.keys(fileDbBindings);
  if (keys.length > 300) {
    keys
      .sort((a, b) => (fileDbBindings[a]?.updatedAt ?? 0) - (fileDbBindings[b]?.updatedAt ?? 0))
      .slice(0, keys.length - 300)
      .forEach((oldKey) => {
        delete fileDbBindings[oldKey];
      });
  }
  try {
    localStorage.setItem(FILE_DB_BINDINGS_KEY, JSON.stringify(fileDbBindings));
  } catch {
    // non-fatal
  }
}

const connections = ref<ConnectionProfile[]>([]);
const rawDatabasesByProfile = shallowReactive<Record<string, DatabaseMeta[]>>({});
const databasesByProfile = shallowReactive<Record<string, DatabaseMeta[]>>({});
const tablesByKey = shallowReactive<Record<string, TableMeta[]>>({});
const columnsByKey = shallowReactive<Record<string, ColumnMeta[]>>({});
const indexesByKey = shallowReactive<Record<string, IndexMeta[]>>({});
const foreignKeysByKey = shallowReactive<Record<string, ForeignKeyMeta[]>>({});
const routinesByKey = shallowReactive<Record<string, RoutineMeta[]>>({});
const MAX_META_CACHE_KEYS = 400;

function setBoundedCacheEntry<T>(cache: Record<string, T>, key: string, value: T) {
  if (Object.prototype.hasOwnProperty.call(cache, key)) {
    delete cache[key];
  } else {
    const keys = Object.keys(cache);
    if (keys.length >= MAX_META_CACHE_KEYS) {
      const overflow = keys.length - MAX_META_CACHE_KEYS + 1;
      for (let i = 0; i < overflow; i++) {
        delete cache[keys[i]];
      }
    }
  }
  cache[key] = (Array.isArray(value) ? markRaw(value) : value) as T;
}
const txStatusByProfile = reactive<Record<string, TransactionStatus>>({});
const expandedProfiles = reactive<Record<string, boolean>>({});
const expandedDatabases = reactive<Record<string, boolean>>({});
const expandedTables = reactive<Record<string, boolean>>({});
const extensions = ref<ExtensionMeta[]>([]);

// ==================== Pacer Enterprise Governance Platform Integration (Extracted Composable) ====================
const connHealthByProfile = reactive<Record<string, ConnectionHealthInfo>>({});
const {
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
} = useGovernanceWorkspace({
  connections,
  localPlugins: computed({
    get: () => localPlugins.value,
    set: (v) => { localPlugins.value = v; },
  }) as any,
  extensions,
  activeProjectId,
  selectedProfileId: computed({
    get: () => selectedProfileId.value,
    set: (v) => { selectedProfileId.value = v; },
  }) as any,
  selectedDbName: computed({
    get: () => selectedDbName.value,
    set: (v) => { selectedDbName.value = v; },
  }) as any,
  activeTab: computed(() => activeTab.value),
  activeProfile: computed(() => activeProfile.value),
  resultTabs: computed({
    get: () => resultTabs.value,
    set: (v) => { resultTabs.value = v; },
  }) as any,
  activeResultTabId: computed({
    get: () => activeResultTabId.value,
    set: (v) => { activeResultTabId.value = v; },
  }) as any,
  rawDatabasesByProfile,
  tablesByKey,
  connHealthByProfile,
  busy: computed({
    get: () => busy.value,
    set: (v) => { busy.value = v; },
  }) as any,
  engineKeyOf: (p) => engineKeyOf(p),
  setStatus: (m, e) => setStatus(m, e),
  showToast: (m, tone, d, act) => showToast(m, tone, d, act),
  appendLog: (l, lvl, pn) => appendLog(l, lvl, pn),
  pushProjectLog: (opts) => pushProjectLog(opts),
  openServiceTab: (st) => openServiceTab(st),
  openConnectionModal: (p) => openConnectionModal(p),
  refreshProjectsAndConnections: () => refreshProjectsAndConnections(),
  refreshActiveConnections: () => refreshActiveConnections(),
  handleTestProfile: (p) => handleTestProfile(p),
  createNewConsoleTab: (sql, pid, db, title) => createNewConsoleTab(sql, pid, db, title),
});

// Right Panel: Inspected Table Structure
const inspectedTable = ref<{ profileId: string; dbName: string; tableName: string } | null>(null);

const inspectedColumns = computed(() => {
  if (!inspectedTable.value) return [];
  const k = `${inspectedTable.value.profileId}:${inspectedTable.value.dbName}:${inspectedTable.value.tableName}`;
  return columnsByKey[k] ?? [];
});

const inspectedIndexes = computed(() => {
  if (!inspectedTable.value) return [];
  const k = `${inspectedTable.value.profileId}:${inspectedTable.value.dbName}:${inspectedTable.value.tableName}`;
  return indexesByKey[k] ?? [];
});

const inspectedForeignKeys = computed(() => {
  if (!inspectedTable.value) return [];
  const k = `${inspectedTable.value.profileId}:${inspectedTable.value.dbName}:${inspectedTable.value.tableName}`;
  return foreignKeysByKey[k] ?? [];
});

const inspectedIsView = computed(() => {
  if (!inspectedTable.value) return false;
  return isCachedView(
    inspectedTable.value.profileId,
    inspectedTable.value.dbName,
    inspectedTable.value.tableName,
  );
});

const mdPreviewPaneRef = ref<HTMLDivElement | null>(null);
const highlightedMdBlockIdx = ref<number | null>(null);
let mdHighlightTimer: number | null = null;

// Files Explorer (Recursive Tree) & Snippets State
const mountedDir = ref<string>(localStorage.getItem('pacergrip.mountedDir') || '');
const rootDirExpanded = ref<boolean>(true);
const workspaceEntries = ref<WorkspaceFileEntry[]>([]);
const fileTreeChildren = reactive<Record<string, WorkspaceFileEntry[]>>({});
const expandedFileDirs = reactive<Record<string, boolean>>({});
const fileExplorerRef = ref<InstanceType<typeof FileExplorer> | null>(null);
const recentFiles = ref<string[]>(loadJsonStorage<string[]>('pacergrip.recentFiles', []));
const recentArchiveDocs = ref<string[]>(loadJsonStorage<string[]>('pacergrip.sqlArchiveTargets', []));
const sqlToDocVisible = ref(false);
const sqlToDocContext = ref<SqlToDocContext | null>(null);
const sqlToDocSaving = ref(false);
const sqlToDocError = ref<string | null>(null);
const sqlToDocNeedsReauth = ref(false);
const showRecentFiles = ref<boolean>(localStorage.getItem('pacer.showRecentFiles') !== '0');
const customSnippets = ref<SqlSnippet[]>(loadJsonStorage<SqlSnippet[]>('pacergrip.snippets', []));
const workspaceInfo = ref<WorkspaceInfoDto | null>(null);
const localPlugins = ref<LocalPluginManifest[]>([]);
const consoleScratchPaths = reactive<Record<string, string>>({});
const lastSavedScratchContent: Record<string, string> = {};
const snippetFilter = ref('');
const snippetCategoryFilter = ref<string>('ALL');
const showSnippetEditorForm = ref(false);
const editingSnippetId = ref<string | null>(null);
const snippetDraftTitle = ref('');
const snippetDraftCategory = ref('自定义');
const snippetDraftSql = ref('');
const activeConnectedIds = ref<string[]>([]);
const queryTimeoutSec = ref<number>(Number(localStorage.getItem('pacer.queryTimeoutSec')) || 0);
const redisExpireModal = reactive<{
  visible: boolean;
  profile: ConnectionProfile | null;
  dbName: string;
  prefix: string;
  ttlSec: number;
}>({
  visible: false,
  profile: null,
  dbName: '',
  prefix: '',
  ttlSec: 3600,
});
const closedTabsStack = ref<EditorTab[]>([]);

function setQueryTimeoutSec(sec: number) {
  const clean = Math.max(0, Number.isFinite(sec) ? Math.floor(sec) : 0);
  queryTimeoutSec.value = clean;
  localStorage.setItem('pacer.queryTimeoutSec', String(clean));
}

function loadJsonStorage<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

const rawMergedSnippets = computed<SqlSnippet[]>(() => {
  const pluginSnippets: SqlSnippet[] = [];
  for (const plg of localPlugins.value) {
    if (!plg.enabled) continue;
    for (let i = 0; i < plg.snippets.length; i++) {
      const s = plg.snippets[i];
      pluginSnippets.push({
        id: `plugin-${plg.id}-${i}`,
        title: s.title,
        category: s.category || plg.name,
        sql: s.sql,
      });
    }
  }
  return [...customSnippets.value, ...pluginSnippets, ...BUILTIN_SNIPPETS];
});

const snippetCategories = computed(() => {
  const set = new Set<string>();
  for (const s of rawMergedSnippets.value) {
    if (s.category) set.add(s.category);
  }
  return ['ALL', ...Array.from(set)];
});

const allSnippets = computed(() => {
  const q = snippetFilter.value.trim().toLowerCase();
  const cat = snippetCategoryFilter.value;
  return rawMergedSnippets.value.filter((s) => {
    if (cat !== 'ALL' && s.category !== cat) return false;
    if (!q) return true;
    return (
      s.title.toLowerCase().includes(q) ||
      s.category.toLowerCase().includes(q) ||
      s.sql.toLowerCase().includes(q)
    );
  });
});

// Editor Tabs State
const defaultConsoleSql = `-- Pacer · 原生 SQL 控制台
-- 快捷键：${formatComboDisplay('Ctrl+Enter')} 执行当前语句或选中 SQL ｜ ${formatComboDisplay('Ctrl+Shift+Enter')} 执行全部 ｜ ${formatComboDisplay('Ctrl+O')} 打开 .md/.sql 文件
-- 提示：支持多项目多数据源管理、结果集直接双击修改生成 SQL，以及 Markdown 选中 SQL 直接执行

SELECT
  c.full_name AS 客户名称,
  c.country AS 国家地区,
  c.tier AS 客户等级,
  COUNT(o.id) AS 订单数,
  ROUND(COALESCE(SUM(o.total_amount), 0), 2) AS 订单总额
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id
GROUP BY c.id, c.full_name, c.country, c.tier
ORDER BY 订单总额 DESC;
`;

function createEmptyCursor(content: string): EditorCursorTelemetry {
  return {
    line: 1,
    col: 1,
    lineCount: countLines(content),
    charCount: content.length,
    cursorOffset: 0,
    selectedText: '',
    selectedChars: 0,
    selectedLines: 0,
  };
}

const tabs = ref<EditorTab[]>([
  {
    id: 'console-1',
    title: 'console_1.sql',
    path: null,
    fileKind: 'sql',
    content: defaultConsoleSql,
    savedContent: defaultConsoleSql,
    encoding: 'UTF-8',
    hasBom: false,
    lineEnding: 'LF',
    byteSize: estimateUtf8Bytes(defaultConsoleSql),
    readOnly: false,
    profileId: '',
    dbName: '',
    mdViewMode: 'source',
    cursor: createEmptyCursor(defaultConsoleSql),
  },
]);
const activeTabId = ref<string>('console-1');
const selectedProfileId = ref<string>('');
const selectedDbName = ref<string>('');
const editorRef = ref<InstanceType<typeof CodeEditor> | null>(null);

const activeTab = computed<EditorTab | null>(
  () => tabs.value.find((tab) => tab.id === activeTabId.value) ?? tabs.value[0] ?? null,
);

function cleanDisplayPath(raw: string | null | undefined): string {
  if (!raw) return '';
  let s = raw.replace(/\\/g, '/');
  if (s.startsWith('//?/UNC/')) {
    s = `//${s.slice('//?/UNC/'.length)}`;
  } else if (s.startsWith('//?/')) {
    s = s.slice('//?/'.length);
  }
  return s;
}

function formatSubbarPathLabel(tab: EditorTab): string {
  const opened = cleanDisplayPath(tab.path);
  if (opened) {
    const parts = opened.split('/').filter(Boolean);
    return parts.length > 3 ? `…/${parts.slice(-2).join('/')}` : opened;
  }
  const scratch = cleanDisplayPath(consoleScratchPaths[tab.id]);
  if (scratch) {
    const fileName = scratch.split('/').filter(Boolean).pop() || tab.title;
    return `临时脚本 · ${fileName}`;
  }
  return `临时控制台（${keymap.getDisplay('saveFile')} 保存）`;
}

function formatSubbarPathTitle(tab: EditorTab): string {
  return (
    cleanDisplayPath(tab.path) ||
    cleanDisplayPath(consoleScratchPaths[tab.id]) ||
    `临时查询控制台（按 ${keymap.getDisplay('saveFile')} 可保存为 .sql / .md）`
  );
}

function resolveValidProfileId(preferredId?: string | null): string {
  if (preferredId && connections.value.some((c) => c.id === preferredId)) {
    return preferredId;
  }
  if (selectedProfileId.value && connections.value.some((c) => c.id === selectedProfileId.value)) {
    return selectedProfileId.value;
  }
  return projectConnections.value[0]?.id || connections.value[0]?.id || '';
}

const activeProfile = computed(() => {
  const candidates = [activeTab.value?.profileId, selectedProfileId.value];
  for (const pid of candidates) {
    if (!pid) continue;
    const found = connections.value.find((c) => c.id === pid);
    if (found) return found;
  }
  return null;
});

const activeDatabases = computed(() => {
  const pid = activeProfile.value?.id;
  return pid ? databasesByProfile[pid] ?? [] : [];
});

const activeEngineKey = computed(() => {
  const prof = activeProfile.value;
  if (!prof) return 'sqlite';
  return typeof prof.dbType === 'string' ? prof.dbType : Object.values(prof.dbType)[0] ?? 'sqlite';
});

const activeSchemaMap = computed<Record<string, string[]>>(() => {
  const tab = activeTab.value;
  const profileId = activeProfile.value?.id || '';
  const dbName = tab?.dbName || selectedDbName.value;
  if (!profileId || !dbName) return {};
  const tKey = `${profileId}:${dbName}`;
  const tables = tablesByKey[tKey] ?? [];
  const map: Record<string, string[]> = {};
  for (const tbl of tables) {
    const cKey = `${profileId}:${dbName}:${tbl.name}`;
    const cols = columnsByKey[cKey] ?? [];
    map[tbl.name] = cols.map((c) => c.name);
  }
  return map;
});

const activeTableCommentMap = computed<Record<string, string>>(() => {
  const tab = activeTab.value;
  const profileId = activeProfile.value?.id || '';
  const dbName = tab?.dbName || selectedDbName.value;
  if (!profileId || !dbName) return {};
  const map: Record<string, string> = {};
  for (const tbl of tablesByKey[`${profileId}:${dbName}`] ?? []) {
    if (tbl.comment) map[tbl.name] = tbl.comment;
  }
  return map;
});

const activeColumnMetaMap = computed<Record<string, ColumnMeta[]>>(() => {
  const tab = activeTab.value;
  const profileId = activeProfile.value?.id || '';
  const dbName = tab?.dbName || selectedDbName.value;
  if (!profileId || !dbName) return {};
  const tKey = `${profileId}:${dbName}`;
  const tables = tablesByKey[tKey] ?? [];
  const map: Record<string, ColumnMeta[]> = {};
  for (const tbl of tables) {
    const cKey = `${profileId}:${dbName}:${tbl.name}`;
    const cols = columnsByKey[cKey];
    if (cols && cols.length > 0) {
      map[tbl.name] = cols;
    }
  }
  return map;
});

const activeForeignKeyMap = computed<Record<string, ForeignKeyMeta[]>>(() => {
  const tab = activeTab.value;
  const profileId = activeProfile.value?.id || '';
  const dbName = tab?.dbName || selectedDbName.value;
  if (!profileId || !dbName) return {};
  const tKey = `${profileId}:${dbName}`;
  const tables = tablesByKey[tKey] ?? [];
  const map: Record<string, ForeignKeyMeta[]> = {};
  for (const tbl of tables) {
    const fKey = `${profileId}:${dbName}:${tbl.name}`;
    const fks = foreignKeysByKey[fKey];
    if (fks && fks.length > 0) {
      map[tbl.name] = fks;
    }
  }
  return map;
});

const activeSchemaDdlContext = computed<string>(() => {
  const tab = activeTab.value;
  const profileId = activeProfile.value?.id || '';
  const dbName = tab?.dbName || selectedDbName.value;
  if (!profileId || !dbName) return '';
  const tables = (tablesByKey[`${profileId}:${dbName}`] ?? []).slice(0, 40);
  if (tables.length === 0) return '';
  const lines: string[] = [`-- Schema: ${dbName} (${getEngineDisplayName(activeEngineKey.value)})`];
  for (const tbl of tables) {
    const cols = columnsByKey[`${profileId}:${dbName}:${tbl.name}`] ?? [];
    if (cols.length > 0) {
      const colDefs = cols
        .slice(0, 32)
        .map(
          (c) =>
            `  ${c.name} ${c.dataType}${c.isPrimaryKey ? ' PRIMARY KEY' : ''}${c.nullable ? '' : ' NOT NULL'}${c.comment ? ` -- ${c.comment}` : ''}`,
        )
        .join(',\n');
      lines.push(`CREATE TABLE ${tbl.name} (\n${colDefs}\n);`);
    } else {
      lines.push(`-- TABLE ${tbl.name}${tbl.comment ? ` (${tbl.comment})` : ''}`);
    }
  }
  return lines.join('\n');
});

const isMarkdownTab = computed(() => activeTab.value?.fileKind === 'markdown');
const debouncedMdContent = ref('');
let mdDebounceTimer: number | null = null;
watch(
  () => [activeTab.value?.id, activeTab.value?.fileKind, activeTab.value?.content] as const,
  ([id, kind, content], prev) => {
    if (mdDebounceTimer !== null) {
      window.clearTimeout(mdDebounceTimer);
      mdDebounceTimer = null;
    }
    if (kind !== 'markdown' || typeof content !== 'string') {
      debouncedMdContent.value = '';
      return;
    }
    const prevId = prev?.[0];
    if (id !== prevId || content.length <= 2000) {
      debouncedMdContent.value = content;
      return;
    }
    mdDebounceTimer = window.setTimeout(() => {
      mdDebounceTimer = null;
      debouncedMdContent.value = activeTab.value?.id === id ? (activeTab.value?.content ?? '') : '';
    }, 180);
  },
  { immediate: true },
);

const activeMdBlocks = computed<MarkdownSqlBlock[]>(() => {
  if (!isMarkdownTab.value || !debouncedMdContent.value) return [];
  return extractMarkdownSqlBlocksLocal(debouncedMdContent.value);
});

const activeMdSegments = computed(() => {
  if (!isMarkdownTab.value || !debouncedMdContent.value) return [];
  return parseMarkdownSegments(debouncedMdContent.value);
});

const activeDialectLabel = computed(() => {
  if (!activeTab.value) return 'SQL';
  if (activeTab.value.fileKind === 'markdown') return 'Markdown + SQL';
  if (activeTab.value.fileKind === 'json') return 'JSON';
  if (activeTab.value.fileKind === 'xml') return 'XML';
  if (isRedisEngineKey(activeEngineKey.value)) return 'Redis 命令';
  return `SQL (${getEngineDisplayName(activeEngineKey.value)})`;
});

const activeExplainMeta = computed(() => getExplainModesForEngine(activeEngineKey.value));
const activeExplainAnalyzeOption = computed(
  () => activeExplainMeta.value.options.find((o) => o.mode === 'analyze') ?? null,
);

const MAX_ROWS_STORAGE_KEY = 'pacer.maxRowsLimit.v1';

function loadInitialMaxRowsLimit(): number | null {
  try {
    const raw = localStorage.getItem(MAX_ROWS_STORAGE_KEY);
    if (raw === null) return 100;
    if (raw === '0') return null;
    const parsed = Number(raw);
    if (Number.isFinite(parsed) && parsed > 0) return Math.trunc(parsed);
  } catch {
    // non-fatal
  }
  return 100;
}

function setMaxRowsLimit(rawVal: string) {
  const next = rawVal === '0' ? null : Math.max(1, Math.trunc(Number(rawVal) || 100));
  maxRowsLimit.value = next;
  try {
    localStorage.setItem(MAX_ROWS_STORAGE_KEY, next === null ? '0' : String(next));
  } catch {
    // non-fatal
  }
}

// Services / Results / AST / History State
const maxRowsLimit = ref<number | null>(loadInitialMaxRowsLimit());
const activeServiceTab = ref<'result' | 'output' | 'ddl' | 'history' | 'problems'>('result');
const resultTabs = ref<ResultTabItem[]>([]);
const activeResultTabId = ref<string>('');
const resultGridRef = ref<InstanceType<typeof ResultGrid> | null>(null);
const consoleLogs = shallowRef<ConsoleLogEntry[]>([]);
const ddlText = ref<string>('');
const ddlTitle = ref<string>('');
const historyEntries = shallowRef<QueryHistoryEntry[]>([]);
const astAnalysis = ref<ScriptAnalysis | null>(null);
const busy = ref(false);
const queryExecuting = ref(false);
const activeQueryId = ref<string | null>(null);
const queryElapsedMs = ref(0);
let queryTimerHandle: number | null = null;
const splitTabId = ref<string | null>(null);
const splitEditorRef = ref<InstanceType<typeof CodeEditor> | null>(null);
const splitTab = computed<EditorTab | null>(
  () => tabs.value.find((t) => t.id === splitTabId.value) ?? null,
);
const commercialModalKind = ref<CommercialModalKind>('none');
const commercialProfileId = ref('');
const commercialDbName = ref('');
const commercialTableName = ref('');
const activeTxStatus = computed<TransactionStatus>(() => {
  const pid = activeProfile.value?.id;
  if (!pid) return { supported: false, manualMode: false, inTransaction: false, pendingStatements: 0 };
  const sid = getEffectiveSessionId(activeTab.value?.id);
  const key = getTxStatusKey(pid, sid);
  return (
    txStatusBySession[key] ??
    txStatusByProfile[pid] ?? {
      supported: false,
      manualMode: false,
      inTransaction: false,
      pendingStatements: 0,
    }
  );
});
const statusMessage = ref('就绪 · 支持多项目多数据源管理、DBeaver 导入、结果集直接修改与 Markdown 选中执行 SQL');
const statusIsError = ref(false);
const toastNotice = ref<{
  message: string;
  tone: 'info' | 'warn' | 'error';
  action?: { label: string; onClick: () => void };
} | null>(null);
let toastTimer: number | null = null;

// Modals State
const activeModal = ref<ActiveModalKind>('none');
const shortcutsInitialTab = ref<'keymap' | 'templates'>('keymap');
const autoCheckUpdate = ref<boolean>(localStorage.getItem('pacer.autoCheckUpdate.v1') !== '0');
const updateServerUrl = ref<string>(
  localStorage.getItem('pacer.updateServerUrl.v1') || 'https://fwpt.cn/pacer/api',
);
const ignoredUpdateVersion = ref<string>(
  localStorage.getItem('pacer.ignoredUpdateVersion.v1') || '',
);
const updateCheckResult = ref<UpdateCheckResultDto | null>(null);
const checkingUpdate = ref(false);
const updateModalOpen = ref(false);
let startupUpdateTimer: number | null = null;

async function runAppUpdateCheck(trigger: 'startup' | 'manual' = 'manual', openOnNew = false) {
  if (!isTauriRuntime() || checkingUpdate.value) return;
  checkingUpdate.value = true;
  try {
    const res = await checkAppUpdate({
      serverUrl: updateServerUrl.value,
      locale: locale.value,
      trigger,
    });
    if (!res) return;
    updateCheckResult.value = res;
    const ipSummary = res.reportedIp
      ? `出口 IP=${res.reportedIp}${res.localIp ? ` / 内网 IP=${res.localIp}` : ''}`
      : res.localIp
        ? `内网 IP=${res.localIp}`
        : 'IP 未上报';
    pushProjectLog({
      profileName: '系统版本检测',
      level: res.source === 'offline' ? 'warn' : 'info',
      summary: res.hasUpdate
        ? `发现 Pacer 新版本 v${res.latestVersion}（当前 v${res.currentVersion}）`
        : `版本检测完成: 当前 v${res.currentVersion} / 最新 v${res.latestVersion}`,
      detail: `来源=${res.source} · 上报=${res.serverReported ? '已记录' : '未记录'} · ${ipSummary}${res.error ? ` · ${res.error}` : ''}`,
    });

    if (res.hasUpdate && (trigger === 'manual' || res.latestVersion !== ignoredUpdateVersion.value || res.forceUpdate)) {
      if (res.forceUpdate) {
        updateModalOpen.value = true;
      } else if (openOnNew) {
        updateModalOpen.value = true;
      } else if (trigger === 'startup') {
        showToast(`发现 Pacer 新版本 v${res.latestVersion}，点击右下角版本号查看并更新`, 'info', 6000);
      }
    } else if (trigger === 'manual') {
      if (res.source === 'offline') {
        showToast('未能连接更新服务器，请检查网络或服务器地址配置', 'warn', 4500);
      } else if (!res.hasUpdate) {
        setStatus(`当前 Pacer v${res.currentVersion} 已是最新版本`);
      }
    }
  } catch (err) {
    if (trigger === 'manual') {
      showToast(`检查更新失败: ${String(err)}`, 'warn', 4500);
    }
  } finally {
    checkingUpdate.value = false;
  }
}

function handleOpenUpdateModal(recheck = true) {
  updateModalOpen.value = true;
  if (recheck && isTauriRuntime()) {
    void runAppUpdateCheck('manual');
  }
}

function handleUpdateSettings(payload: { autoCheck: boolean; serverUrl: string }) {
  autoCheckUpdate.value = payload.autoCheck;
  updateServerUrl.value = payload.serverUrl.trim() || 'https://fwpt.cn/pacer/api';
  localStorage.setItem('pacer.autoCheckUpdate.v1', autoCheckUpdate.value ? '1' : '0');
  localStorage.setItem('pacer.updateServerUrl.v1', updateServerUrl.value);
  setStatus('已保存启动检测与上报服务器设置');
}

function handleIgnoreUpdateVersion(ver: string) {
  ignoredUpdateVersion.value = ver;
  localStorage.setItem('pacer.ignoredUpdateVersion.v1', ver);
  updateModalOpen.value = false;
  setStatus(`已暂时忽略 v${ver} 更新提醒`);
}

async function handleOpenDownloadUrl(url: string) {
  try {
    await openExternalUrl(url);
  } catch (err) {
    showToast(`打开下载页失败: ${String(err)}`, 'warn', 5000);
  }
}
const liveTemplatesStore = useLiveTemplates();
const quickLiveTemplates = computed(() => {
  const priority = ['sel', 'selw', 'selc', 'selo', 'selg', 'ins', 'upd', 'del'];
  const picked: SqlLiveTemplate[] = [];
  for (const ab of priority) {
    const found = liveTemplatesStore.findByAbbrev(ab);
    if (found) picked.push(found);
  }
  return picked;
});

function openShortcutsModal(tab: 'keymap' | 'templates' = 'keymap') {
  shortcutsInitialTab.value = tab;
  activeModal.value = 'shortcuts';
}

function handleEnsureActiveSchemaLoaded() {
  const prof = activeProfile.value;
  const db = activeTab.value?.dbName || selectedDbName.value;
  if (!prof || !db) return;
  const key = `${prof.id}:${db}`;
  if (!tablesByKey[key]) {
    void loadTablesForDb(prof, db);
  }
}

const errorDiagnosticByTab = reactive<Record<string, SqlErrorDiagnostic | null>>({});

interface StatementSourceTrack {
  tabId: string;
  offsets: number[];
  docLength: number;
}

function handleEditorTablePicked(tableName: string) {
  const prof = activeProfile.value;
  const db = activeTab.value?.dbName || selectedDbName.value;
  if (!prof || !db || !tableName) return;
  const cKey = `${prof.id}:${db}:${tableName}`;
  if (!columnsByKey[cKey]) {
    void loadTableMetadata(prof, db, tableName);
  }
}

async function handleGotoTableFromEditor(tableName: string) {
  const prof = activeProfile.value;
  const db = activeTab.value?.dbName || selectedDbName.value;
  if (!prof || !db || !tableName) {
    setStatus('请先选择目标数据源与数据库后再跳转表结构', true);
    return;
  }
  leftTool.value = 'database';
  await selectTableNode(prof, db, tableName);
  setStatus(`已定位到数据表: ${db}.${tableName}`);
}

function handleJumpToEditorRange(payload: { tabId?: string; from: number; to: number }) {
  if (payload.tabId && payload.tabId !== activeTabId.value) {
    const found = tabs.value.find((t) => t.id === payload.tabId);
    if (found) {
      activeTabId.value = found.id;
    }
  }
  window.setTimeout(() => {
    editorRef.value?.jumpToRange(payload.from, payload.to);
  }, 0);
}

function handleQuickExpandLiveTemplate(tpl: SqlLiveTemplate) {
  if (!activeTab.value) {
    createNewConsoleTab('');
  }
  window.setTimeout(() => {
    editorRef.value?.expandTemplate(tpl);
  }, 0);
}
const editingProject = ref<WorkspaceProject | null>(null);
const editingProfile = ref<ConnectionProfile | null>(null);
const gridSqlContext = ref<GridMutationPreviewPayload | null>(null);
const exportedJson = ref('');
const dangerContext = ref<DangerModalContext | null>(null);
const pendingDangerAction = ref<(() => Promise<void>) | null>(null);
const paramContext = ref<ParamModalContext | null>(null);
const pendingParamExec = ref<{
  label: string;
  profile: ConnectionProfile;
  dbName: string;
  sourceTrack?: StatementSourceTrack;
} | null>(null);
const passwordProfile = ref<ConnectionProfile | null>(null);
const pendingAfterPassword = ref<(() => Promise<void>) | null>(null);
const pendingCloseTabId = ref<string | null>(null);
const unsavedContext = ref<{ title: string; path: string | null } | null>(null);
const activeToolModal = ref<ActiveToolModalKind>('none');
const toolTableContext = ref<TableToolContext | null>(null);
const toolDbContext = ref<DbToolContext | null>(null);

// v0.9.6 Advanced Tools / Monitor / ER Diagram / Favorites State
const FAVORITES_STORAGE_KEY = 'pacer.favorites.v1';

function loadInitialFavorites(): FavoriteTableEntry[] {
  try {
    const raw = localStorage.getItem(FAVORITES_STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) return parsed;
    }
  } catch {
    // ignore storage errors
  }
  return [];
}

const favorites = ref<FavoriteTableEntry[]>(loadInitialFavorites());
const batchTesting = ref(false);
const advancedModalKind = ref<AdvancedModalKind>('none');
const advancedInitialProfileId = ref('');
const advancedInitialDbName = ref('');
const advancedInitialTableName = ref('');
const redisEditorInit = ref<RedisEditorInitialData | null>(null);
const serverMonitorVisible = ref(false);
const serverMonitorProfile = ref<ConnectionProfile | null>(null);
const erDiagramVisible = ref(false);
const erDiagramProfile = ref<ConnectionProfile | null>(null);
const erDiagramDbName = ref('');

function isRedisProfile(profile: ConnectionProfile | null | undefined): boolean {
  return Boolean(profile && isRedisEngineKey(engineKeyOf(profile)));
}

const redisWorkspaceMode = ref<'visual' | 'console'>('visual');
const redisSelectedKey = ref<string | null>(null);
const redisSelectedKeyTrigger = ref(0);
const redisNewKeyTrigger = ref(0);
const isRedisVisualActive = computed(() =>
  Boolean(
    activeProfile.value &&
      isRedisProfile(activeProfile.value) &&
      redisWorkspaceMode.value === 'visual' &&
      !isMarkdownTab.value,
  ),
);

// ==================== v0.10.22 Competitive Parity Modals, Multi-Engine & IDE Power State ====================
type MultiEngineStudioMode = 'mongodb' | 'duckdb' | 'elasticsearch';

function getMultiEngineModeForProfile(
  profile: ConnectionProfile | null | undefined,
): MultiEngineStudioMode | null {
  if (!profile) return null;
  const eng = engineKeyOf(profile).toLowerCase();
  if (eng.includes('mongo')) return 'mongodb';
  if (eng.includes('duck')) return 'duckdb';
  if (eng.includes('elastic') || eng.includes('opensearch')) return 'elasticsearch';
  return null;
}

const multiEngineWorkspaceMode = ref<'visual' | 'console'>('visual');
const adhocMultiEngineMode = ref<MultiEngineStudioMode | null>(null);
const activeMultiEngineMode = computed<MultiEngineStudioMode | null>(() => {
  if (adhocMultiEngineMode.value) return adhocMultiEngineMode.value;
  return getMultiEngineModeForProfile(activeProfile.value);
});
const isMultiEngineVisualActive = computed(() => {
  if (isRedisVisualActive.value) return false;
  if (adhocMultiEngineMode.value !== null) return true;
  return Boolean(
    activeProfile.value &&
      getMultiEngineModeForProfile(activeProfile.value) !== null &&
      multiEngineWorkspaceMode.value === 'visual' &&
      !isMarkdownTab.value,
  );
});

function openMultiEngineStudio(mode: MultiEngineStudioMode) {
  adhocMultiEngineMode.value = mode;
  multiEngineWorkspaceMode.value = 'visual';
  const labelMap: Record<MultiEngineStudioMode, string> = {
    mongodb: 'MongoDB 文档与聚合工作台',
    duckdb: 'DuckDB 本地文件 SQL 分析工作台',
    elasticsearch: 'Elasticsearch REST 调试工作台',
  };
  setStatus(`已切换至 ${labelMap[mode]}`);
}

function exitMultiEngineStudioToConsole() {
  adhocMultiEngineMode.value = null;
  multiEngineWorkspaceMode.value = 'console';
}

const sqlParamModalOpen = ref(false);
const sqlParamModalSql = ref('');
const sqlParamModalTitle = ref('SQL 参数绑定');
const sqlParamModalMeta = ref<{
  label: string;
  profile: ConnectionProfile;
  dbName: string;
  sourceTrack?: StatementSourceTrack;
} | null>(null);

const localHistoryVisible = ref(false);
const aiAssistantVisible = ref(false);
const aiAssistantMode = ref<AiAssistMode>('text_to_sql');
const lastSqlErrorMessage = ref<string | null>(null);

const wholeDbDiffVisible = ref(false);
const wholeDbDiffInitialSourceProfileId = ref('');
const wholeDbDiffInitialSourceDb = ref('');

const findInDbVisible = ref(false);
const findInDbInitialProfileId = ref('');
const findInDbInitialDb = ref('');

const userPrivilegeVisible = ref(false);
const userPrivilegeInitialProfileId = ref('');
const userPrivilegeInitialDb = ref('');

const mockDataVisible = ref(false);
const mockDataInitialProfileId = ref('');
const mockDataInitialDb = ref('');
const mockDataInitialTable = ref('');

const backupRestoreVisible = ref(false);
const backupRestoreInitialProfileId = ref('');
const backupRestoreInitialDb = ref('');
const backupRestoreInitialTab = ref<'backup' | 'restore' | 'parallel_backup' | 'selective_restore' | 'streaming_backup' | 'streaming_restore'>('backup');

const automationTasksVisible = ref(false);
const commandPaletteVisible = ref(false);

// v0.10.23 Modals, Tab Organization & Concurrent Tab Execution State
const visualQueryBuilderVisible = ref(false);
const visualQueryBuilderProfileId = ref('');
const visualQueryBuilderDbName = ref('');
const biDashboardVisible = ref(false);
const routineProfilerVisible = ref(false);
const routineProfilerInitialTab = ref<'routine' | 'debugger' | 'profiler' | 'index' | 'olap'>('profiler');
const routineProfilerInitialSql = ref('');
const virtualFkModalVisible = ref(false);
const sqlFormatterProfileVisible = ref(false);

// v0.10.26 Ultimate Parity + v0.10.27 Docked Multi-Tab Workspace Router & Next-Gen Studios
const ultimateWorkspace = useUltimateParityWorkspace();
const workspaceTabs = useWorkspaceTabRouter();
const cloudTunnelModalOpen = ref(false);
const vectorGraphFloatingVisible = ref(false);
const vectorGraphInitialProfileId = ref('');
const vectorGraphInitialDbName = ref('');
const vectorGraphInitialSql = ref('');
const vectorGraphInitialTab = ref<VectorGraphTab>('vector');
const inlineAiDiffVisible = ref(false);
const inlineAiDiffSelectedSql = ref('');

function handleToggleStudioDockMode() {
  const next = workspaceTabs.togglePresentationMode();
  setStatus(
    next === 'docked'
      ? '已切换为「中央内联停靠标签」模式：ER 图、笔记本、向量/图库、湖仓、结构对比与 Git 均非阻塞内联打开'
      : '已切换为「居中悬浮弹窗」模式：工具工作台将以独立弹窗打开',
  );
}

function openSqlNotebookFromWorkspace(forceFloating = false) {
  const edTab = activeTab.value;
  const selectedText = editorRef.value?.getSelectedText?.()?.trim() || '';
  const profileId = edTab?.profileId ?? activeProfile.value?.id ?? '';
  const dbName = edTab?.dbName ?? selectedDbName.value ?? '';
  const sql = selectedText || edTab?.content?.trim() || '';
  if (!forceFloating && workspaceTabs.presentationMode.value === 'docked') {
    workspaceTabs.openStudioTab({ kind: 'sql-notebook', profileId, dbName, sql });
    setEditorCollapsed(false);
    return;
  }
  ultimateWorkspace.openSqlNotebook({ profileId, dbName, sql });
}

function openWorkspaceGitFromWorkspace(forceFloating = false) {
  const rootDir =
    activeProject.value?.rootDir ||
    mountedDir.value ||
    workspaceInfo.value?.workspaceDir ||
    '';
  const activeFilePath = activeTab.value?.path ?? null;
  if (!forceFloating && workspaceTabs.presentationMode.value === 'docked') {
    workspaceTabs.openStudioTab({
      kind: 'workspace-git',
      workspacePath: rootDir,
      activeFilePath,
    });
    setEditorCollapsed(false);
    return;
  }
  ultimateWorkspace.openWorkspaceGit({ workspacePath: rootDir, activeFilePath });
}

function openMppLakeStreamFromWorkspace(tab: MppLakeStreamTab = 'mpp', forceFloating = false) {
  const edTab = activeTab.value;
  const profileId = edTab?.profileId ?? activeProfile.value?.id ?? '';
  const dbName = edTab?.dbName ?? selectedDbName.value ?? '';
  if (!forceFloating && workspaceTabs.presentationMode.value === 'docked') {
    workspaceTabs.openStudioTab({ kind: 'mpp-lake-stream', profileId, dbName, mppTab: tab });
    setEditorCollapsed(false);
    return;
  }
  ultimateWorkspace.openMppLakeStream(tab, { profileId, dbName });
}

function openVectorGraphStudioFromWorkspace(tab: VectorGraphTab = 'vector', forceFloating = false) {
  const edTab = activeTab.value;
  const selectedText = editorRef.value?.getSelectedText?.()?.trim() || '';
  const profileId = edTab?.profileId ?? activeProfile.value?.id ?? '';
  const dbName = edTab?.dbName ?? selectedDbName.value ?? '';
  const sql = selectedText || edTab?.content?.trim() || '';
  if (!forceFloating && workspaceTabs.presentationMode.value === 'docked') {
    workspaceTabs.openStudioTab({
      kind: 'vector-graph-studio',
      profileId,
      dbName,
      sql,
      vectorTab: tab,
    });
    setEditorCollapsed(false);
    return;
  }
  vectorGraphInitialProfileId.value = profileId;
  vectorGraphInitialDbName.value = dbName;
  vectorGraphInitialSql.value = sql;
  vectorGraphInitialTab.value = tab;
  vectorGraphFloatingVisible.value = true;
}

function openCloudTunnelModal() {
  cloudTunnelModalOpen.value = true;
}

function handleApplyTunnelToConnection(payload: {
  host: string;
  port: number;
  label: string;
  tunnelId: string;
  kind: 'k8s_port_forward' | 'ssh_proxy_jump';
}) {
  cloudTunnelModalOpen.value = false;
  const prefill: ConnectionProfile = {
    id: '',
    name: `${payload.label || '私网隧道'} (127.0.0.1:${payload.port})`,
    projectId: activeProjectId.value,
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
  openConnectionModal(prefill);
  setStatus(`已将私网隧道 ${payload.host}:${payload.port} 填入新建连接配置`);
}

function openInlineAiDiffRewrite(payload?: { sql?: string; selectedSql?: string }) {
  workspaceTabs.activateSqlConsole();
  const tab = activeTab.value;
  if (!tab) {
    setStatus('请先打开 SQL 控制台标签页再使用行内 AI 改写 (Ctrl+I)', true);
    return;
  }
  const sel = (payload?.selectedSql ?? editorRef.value?.getSelectedText?.() ?? tab.cursor.selectedText ?? '').trim();
  inlineAiDiffSelectedSql.value = sel;
  inlineAiDiffVisible.value = true;
}

function handleAcceptInlineAiDiff(rewrittenSql: string) {
  inlineAiDiffVisible.value = false;
  if (!rewrittenSql.trim()) return;
  if (inlineAiDiffSelectedSql.value.trim()) {
    handleAiReplaceSelection(rewrittenSql);
  } else {
    handleAiReplaceAll(rewrittenSql);
  }
  inlineAiDiffSelectedSql.value = '';
}

function handlePopoutStudioTabToFloating(tab: DockedWorkspaceTab) {
  workspaceTabs.closeStudioTab(tab.id);
  if (tab.kind === 'sql-notebook') {
    ultimateWorkspace.openSqlNotebook({ profileId: tab.profileId, dbName: tab.dbName, sql: tab.sql });
  } else if (tab.kind === 'workspace-git') {
    ultimateWorkspace.openWorkspaceGit({
      workspacePath: tab.workspacePath || activeProject.value?.rootDir || mountedDir.value || workspaceInfo.value?.workspaceDir || '',
      activeFilePath: tab.activeFilePath ?? activeTab.value?.path ?? null,
    });
  } else if (tab.kind === 'mpp-lake-stream') {
    ultimateWorkspace.openMppLakeStream(tab.mppTab || 'mpp', { profileId: tab.profileId, dbName: tab.dbName });
  } else if (tab.kind === 'vector-graph-studio') {
    openVectorGraphStudioFromWorkspace(tab.vectorTab || 'vector', true);
  } else if (tab.kind === 'schema-diff') {
    wholeDbDiffInitialSourceProfileId.value = tab.profileId;
    wholeDbDiffInitialSourceDb.value = tab.dbName;
    wholeDbDiffVisible.value = true;
  } else if (tab.kind === 'er-diagram') {
    const prof = connections.value.find((c) => c.id === tab.profileId) ?? activeProfile.value;
    if (prof) {
      erDiagramProfile.value = prof;
      erDiagramDbName.value = tab.dbName;
      erDiagramVisible.value = true;
    }
  }
}

function handleSelectBottomDockTool(tool: BottomDockToolKind) {
  if (tool === 'results') {
    if (bottomVisible.value && workspaceTabs.bottomDockTool.value === 'results' && activeServiceTab.value === 'result') {
      setBottomVisible(false);
      return;
    }
    workspaceTabs.bottomDockTool.value = 'results';
    workspaceTabs.bottomDockCollapsed.value = false;
    activeServiceTab.value = 'result';
    setBottomVisible(true);
    return;
  }
  if (tool === 'output') {
    if (bottomVisible.value && workspaceTabs.bottomDockTool.value === 'output' && activeServiceTab.value === 'output') {
      setBottomVisible(false);
      return;
    }
    workspaceTabs.bottomDockTool.value = 'output';
    workspaceTabs.bottomDockCollapsed.value = false;
    activeServiceTab.value = 'output';
    setBottomVisible(true);
    return;
  }
  if (bottomVisible.value && workspaceTabs.bottomDockTool.value === tool) {
    setBottomVisible(false);
    return;
  }
  workspaceTabs.bottomDockTool.value = tool;
  workspaceTabs.bottomDockCollapsed.value = false;
  setBottomVisible(true);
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
    setStatus(ok ? `已在独立副屏窗口打开「${tab.title}」` : '未能打开独立副屏窗口', !ok);
  } catch (err) {
    setStatus(`打开独立副屏窗口失败: ${String(err)}`, true);
  }
}

function handleManualFreezeInactiveTabs() {
  const out = ultimateWorkspace.freezeInactiveResultTabs(resultTabs, activeResultTabId.value, 2000);
  setStatus(
    `非活跃结果页内存治理完成：已冻结 ${ultimateWorkspace.frozenResultTabCount.value} 个离屏标签（本次冻结 ${out.totalRowsFrozen} 行，释放离屏缓存 ${out.totalRowsShed} 行）`,
  );
}

watch(
  () => [activeResultTabId.value, resultTabs.value.length],
  () => {
    if (resultTabs.value.length > 1) {
      ultimateWorkspace.freezeInactiveResultTabs(resultTabs, activeResultTabId.value, 2000);
    }
  },
);

// v0.10.24 Full DataGrip Parity State (Sessions, Split Direction, Vim, Inlay Hints, Cache, Power Modals, Scratches)
const splitEditorDirection = ref<'right' | 'down'>(
  localStorage.getItem('pacer.splitEditorDirection') === 'down' ? 'down' : 'right',
);
const editorVimMode = ref<boolean>(localStorage.getItem('pacer.editor.vimMode') === '1');
const vimModeStatus = ref<VimMode | null>(null);
const editorInlayHints = ref<boolean>(localStorage.getItem('pacer.editor.inlayHints') !== '0');
const sessionIsolationMode = ref<'single' | 'per-console'>(
  localStorage.getItem('pacer.sessionIsolationMode') === 'single' ? 'single' : 'per-console',
);
const txStatusBySession = reactive<Record<string, TransactionStatus>>({});
const searchPathBySession = reactive<Record<string, string[]>>({});

const datagripModalMode = ref<DataGripPowerModalMode>('none');
const datagripModalProfileId = ref('');
const datagripModalDbName = ref('');
const datagripModalTableName = ref('');
const datagripModalObjectName = ref('');
const datagripModalColumnName = ref('');
const datagripModalSql = ref('');
const datagripModalScriptPath = ref('');
const datagripModalSelectionText = ref('');

// v0.10.25 Competitor Omni Workstation Modal State (Profiling, Federation, Migration, Lakehouse)
const competitorOmniVisible = ref(false);
const competitorOmniInitialTab = ref<CompetitorOmniTab>('profiling');
const competitorOmniProfileId = ref('');
const competitorOmniDbName = ref('');
const competitorOmniTableName = ref('');
const competitorOmniSql = ref('');
const competitorOmniLocalColumns = ref<string[]>([]);
const competitorOmniLocalRows = ref<Record<string, unknown>[]>([]);

function openCompetitorOmniModal(
  tab: CompetitorOmniTab,
  opts?: {
    profileId?: string;
    dbName?: string;
    tableName?: string;
    sql?: string;
    localColumns?: string[];
    localRows?: Record<string, unknown>[];
  },
) {
  const edTab = activeTab.value;
  const activeRes = resultTabs.value.find((r) => r.id === activeResultTabId.value) ?? resultTabs.value[0];
  competitorOmniInitialTab.value = tab;
  competitorOmniProfileId.value = opts?.profileId ?? edTab?.profileId ?? activeProfile.value?.id ?? '';
  competitorOmniDbName.value = opts?.dbName ?? edTab?.dbName ?? selectedDbName.value ?? '';
  competitorOmniTableName.value =
    opts?.tableName ?? activeRes?.sourceTable ?? inspectedTable.value?.tableName ?? '';
  const selectedText = editorRef.value?.getSelectedText?.()?.trim() || '';
  competitorOmniSql.value = opts?.sql ?? (selectedText || edTab?.content?.trim() || '');
  competitorOmniLocalColumns.value = opts?.localColumns ?? activeRes?.columns ?? [];
  competitorOmniLocalRows.value = opts?.localRows ?? activeRes?.rows ?? [];
  competitorOmniVisible.value = true;
}

const localScratches = ref<ScratchFileMeta[]>(loadLocalScratches());
const attachedExternalDirs = ref<AttachedExternalDirItem[]>(loadAttachedExternalDirs());
const clipboardHistory = ref<ClipboardHistoryEntry[]>(loadClipboardHistory());
const hydratedSchemaProfiles = new Set<string>();
const schemaPersistTimers = new Map<string, ReturnType<typeof setTimeout>>();

function getEffectiveSessionId(tabId?: string | null): string | null {
  if (sessionIsolationMode.value !== 'per-console') return null;
  const id = (tabId ?? activeTab.value?.id ?? '').trim();
  return id || null;
}

function getTxStatusKey(profileId: string, sessionId?: string | null): string {
  return sessionId ? `${profileId}::${sessionId}` : profileId;
}

function toggleSessionIsolationMode() {
  sessionIsolationMode.value =
    sessionIsolationMode.value === 'per-console' ? 'single' : 'per-console';
  try {
    localStorage.setItem('pacer.sessionIsolationMode', sessionIsolationMode.value);
  } catch {
    // ignore
  }
  if (activeProfile.value) {
    void refreshTransactionStatus(activeProfile.value.id, activeTab.value?.id);
  }
  setStatus(
    sessionIsolationMode.value === 'per-console'
      ? '已切换为「控制台独立会话隔离 (Per-Console Session)」：各标签页拥有独立事务上下文'
      : '已切换为「单连接共享会话 (Single Session)」模式',
  );
}

function toggleSplitEditorDirection() {
  splitEditorDirection.value = splitEditorDirection.value === 'right' ? 'down' : 'right';
  try {
    localStorage.setItem('pacer.splitEditorDirection', splitEditorDirection.value);
  } catch {
    // ignore
  }
  if (!splitTabId.value) {
    toggleSplitEditor();
  }
}

function toggleEditorVimMode() {
  editorVimMode.value = !editorVimMode.value;
  if (!editorVimMode.value) vimModeStatus.value = null;
  try {
    localStorage.setItem('pacer.editor.vimMode', editorVimMode.value ? '1' : '0');
  } catch {
    // ignore
  }
  setStatus(editorVimMode.value ? '已开启编辑器 Vim 模态编辑模式' : '已关闭编辑器 Vim 模式');
}

function toggleEditorInlayHints() {
  editorInlayHints.value = !editorInlayHints.value;
  try {
    localStorage.setItem('pacer.editor.inlayHints', editorInlayHints.value ? '1' : '0');
  } catch {
    // ignore
  }
  setStatus(editorInlayHints.value ? '已开启 INSERT 行内列名胶囊提示' : '已隐藏 INSERT 行内列名胶囊提示');
}

const activeSessionSearchPath = computed<string[]>(() => {
  const pid = activeProfile.value?.id;
  if (!pid) return [];
  const key = getTxStatusKey(pid, getEffectiveSessionId(activeTab.value?.id));
  return searchPathBySession[key] ?? [];
});

async function handlePromptSessionSearchPath() {
  const prof = activeProfile.value;
  if (!prof || isRedisProfile(prof)) return;
  const dbName = activeTab.value?.dbName || selectedDbName.value || '';
  const current = activeSessionSearchPath.value.join(', ') || dbName || 'public';
  const raw = window.prompt(
    '设置当前会话的多 Schema 搜索路径（逗号分隔，如 tenant_a, public）：',
    current,
  );
  if (raw === null) return;
  const schemas = raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  if (schemas.length === 0) return;
  try {
    const sid = getEffectiveSessionId(activeTab.value?.id);
    const applied = await setSessionSearchPath(prof.id, dbName, schemas, sid);
    searchPathBySession[getTxStatusKey(prof.id, sid)] = applied;
    setStatus(`已切换当前会话 search_path: ${applied.join(', ')}`);
  } catch (err) {
    setStatus(`切换 search_path 失败: ${String(err)}`, true);
  }
}

async function hydrateSchemaCacheForProfile(profileId: string) {
  if (!profileId || hydratedSchemaProfiles.has(profileId)) return;
  hydratedSchemaProfiles.add(profileId);
  try {
    const snap = await loadSchemaCacheSnapshot(profileId);
    if (!snap) return;
    if ((!databasesByProfile[profileId] || databasesByProfile[profileId].length === 0) && snap.databases?.length) {
      databasesByProfile[profileId] = snap.databases;
      rawDatabasesByProfile[profileId] = snap.databases;
    }
    if (snap.tablesByDb) {
      for (const [db, list] of Object.entries(snap.tablesByDb)) {
        const key = db.includes(':') ? db : `${profileId}:${db}`;
        if (!tablesByKey[key] || tablesByKey[key].length === 0) {
          tablesByKey[key] = list;
        }
      }
    }
    if (snap.columnsByTable) {
      for (const [tk, cols] of Object.entries(snap.columnsByTable)) {
        const key = tk.startsWith(`${profileId}:`) ? tk : `${profileId}:${tk}`;
        if (!columnsByKey[key] || columnsByKey[key].length === 0) {
          columnsByKey[key] = cols;
        }
      }
    }
  } catch {
    // non-fatal disk cache hydrate failure
  }
}

function schedulePersistSchemaCache(profileId: string) {
  if (!profileId) return;
  const prev = schemaPersistTimers.get(profileId);
  if (prev) clearTimeout(prev);
  schemaPersistTimers.set(
    profileId,
    setTimeout(() => {
      schemaPersistTimers.delete(profileId);
      const dbs = databasesByProfile[profileId] ?? [];
      if (dbs.length === 0) return;
      const tablesByDb: Record<string, TableMeta[]> = {};
      const columnsByTable: Record<string, ColumnMeta[]> = {};
      const prefix = `${profileId}:`;
      for (const [k, v] of Object.entries(tablesByKey)) {
        if (k.startsWith(prefix)) tablesByDb[k.slice(prefix.length)] = v;
      }
      for (const [k, v] of Object.entries(columnsByKey)) {
        if (k.startsWith(prefix)) columnsByTable[k.slice(prefix.length)] = v;
      }
      const snapshot: SchemaCacheSnapshotDto = {
        profileId,
        updatedAtEpochMs: Date.now(),
        signature: `${dbs.length}:${Object.keys(tablesByDb).length}:${Object.keys(columnsByTable).length}`,
        databases: dbs,
        tablesByDb,
        columnsByTable,
      };
      void saveSchemaCacheSnapshot(snapshot).catch(() => {});
    }, 1200),
  );
}

function openDataGripPowerModal(
  mode: DataGripPowerModalMode,
  opts?: {
    profileId?: string;
    dbName?: string;
    tableName?: string;
    objectName?: string;
    columnName?: string;
    sql?: string;
    scriptPath?: string;
    selectionText?: string;
  },
) {
  const tab = activeTab.value;
  datagripModalProfileId.value = opts?.profileId ?? tab?.profileId ?? activeProfile.value?.id ?? '';
  datagripModalDbName.value = opts?.dbName ?? tab?.dbName ?? selectedDbName.value ?? '';
  datagripModalTableName.value = opts?.tableName ?? inspectedTable.value?.tableName ?? '';
  datagripModalObjectName.value = opts?.objectName ?? inspectedTable.value?.tableName ?? '';
  datagripModalColumnName.value = opts?.columnName ?? '';
  const selectedText = editorRef.value?.getSelectedText?.()?.trim() || '';
  datagripModalSql.value = opts?.sql ?? (selectedText || tab?.content?.trim() || '');
  datagripModalScriptPath.value = opts?.scriptPath ?? '';
  datagripModalSelectionText.value = opts?.selectionText ?? (selectedText || tab?.content || '');
  datagripModalMode.value = mode;
}

function handleJumpToUsageHit(hit: DbObjectUsageHitDto) {
  datagripModalMode.value = 'none';
  if (hit.filePath) {
    void openLocalFileByPath(hit.filePath).then(() => {
      if (hit.line > 0) {
        void nextTick(() => editorRef.value?.jumpToLine?.(hit.line));
      }
    });
    return;
  }
  const prof = connections.value.find((c) => c.id === datagripModalProfileId.value) ?? activeProfile.value;
  if (prof && hit.objectName) {
    void handleViewDdl(prof, hit.schemaName || datagripModalDbName.value, hit.objectName);
  }
}

async function handleExecuteRefactorSql(payload: {
  profileId: string;
  dbName: string;
  statements: string[];
  title: string;
}) {
  const prof = connections.value.find((c) => c.id === payload.profileId) ?? activeProfile.value;
  if (!prof || payload.statements.length === 0) return;
  datagripModalMode.value = 'none';
  await runStatementsWithGuard(payload.statements, payload.title, prof, payload.dbName, false);
}

function handleOpenVirtualResultTab(payload: {
  title: string;
  columns: string[];
  rows: Record<string, unknown>[];
  format: string;
}) {
  datagripModalMode.value = 'none';
  const tabId = `vgrid-${Date.now()}`;
  const item: ResultTabItem = {
    id: tabId,
    title: payload.title || `虚拟网格 (${payload.format.toUpperCase()})`,
    sql: `-- 虚拟结果网格 (${payload.format.toUpperCase()}, ${payload.rows.length} 行)`,
    profileId: activeProfile.value?.id ?? 'virtual',
    profileName: '本地虚拟网格',
    profileEnv: 'DEV',
    engineKey: activeEngineKey.value,
    dbName: 'virtual',
    readOnly: true,
    sourceTable: null,
    availableTables: [],
    primaryKeys: [],
    columns: payload.columns,
    rows: payload.rows,
    summary: {
      success: true,
      database: 'virtual',
      totalRows: payload.rows.length,
      affectedRows: null,
      isDmlOrDdl: false,
      durationMs: 0,
      maskedColumns: {},
      errorMessage: null,
    },
  };
  resultTabs.value = mergeResultTabsWithPins([item]);
  activeResultTabId.value = tabId;
  openServiceTab('result');
  setStatus(`已将 ${payload.format.toUpperCase()} 文本解析为交互式结果网格（${payload.rows.length} 行 × ${payload.columns.length} 列）`);
}

function handlePasteClipboardHistoryText(text: string) {
  datagripModalMode.value = 'none';
  if (activeTab.value && !activeTab.value.readOnly) {
    const base = activeTab.value.content;
    updateTabContent(base ? `${base}\n${text}` : text);
    setStatus('已将剪贴板历史条目插入当前编辑器');
  } else {
    void copyText(text);
  }
}

async function handleNavigateRelatedRows(payload: {
  tab: ResultTabItem;
  direction: 'parent' | 'child';
  sourceTable: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  value: unknown;
  origin: 'physical' | 'virtual' | 'convention';
}) {
  const prof = connections.value.find((c) => c.id === payload.tab.profileId);
  if (!prof) {
    setStatus('未找到当前结果集的数据源', true);
    return;
  }
  const whereClause = `${quoteIdentifier(payload.targetColumn, payload.tab.engineKey)} = ${formatSqlLiteral(payload.value)}`;
  const sql = `${buildTablePageQuerySql({
    dbName: payload.tab.dbName,
    tableName: payload.targetTable,
    engineKey: payload.tab.engineKey,
    whereClause,
    limit: 100,
    offset: 0,
  })};`;
  const arrow = payload.direction === 'parent' ? '↑' : '↓';
  await executeStatementsBatch(
    [sql],
    `${arrow} ${payload.targetTable} (${payload.targetColumn})`,
    prof,
    payload.tab.dbName,
    payload.targetTable,
  );
}

async function handleRefreshMaterializedView(
  profile: ConnectionProfile,
  dbName: string,
  viewName: string,
) {
  const eng = engineKeyOf(profile);
  const qName = quoteIdentifier(viewName, eng);
  const sql = `REFRESH MATERIALIZED VIEW ${qName};`;
  await runStatementsWithGuard([sql], `刷新物化视图 ${viewName}`, profile, dbName, false);
}

async function handleRunGutterPinned(
  targetTab: EditorTab | null | undefined,
  payload: { sql: string; from: number; to: number },
) {
  const prevIds = new Set(resultTabs.value.map((r) => r.id));
  await handleRunGutterStatement(targetTab, payload);
  const created = resultTabs.value.find((r) => !prevIds.has(r.id));
  if (created && !created.pinned) {
    togglePinResultTab(created.id);
  }
}

async function handleCreateScratchFile(payload?: { fileName?: string; initialContent?: string }) {
  const name =
    payload?.fileName?.trim() || suggestNextScratchName(localScratches.value.map((s) => s.name));
  const content = payload?.initialContent ?? `-- 临时草稿 ${name}（不污染项目 Git 目录）\n`;
  let savedPath: string | undefined;
  if (isTauriRuntime()) {
    try {
      const p = await saveConsoleScratch(name, content);
      if (p) savedPath = p;
    } catch {
      // fallback to memory console tab
    }
  }
  const meta: ScratchFileMeta = {
    id: `scratch-${Date.now()}`,
    name,
    path: savedPath,
    updatedAt: new Date().toISOString(),
  };
  localScratches.value = [meta, ...localScratches.value.filter((s) => s.name !== name)].slice(0, 50);
  saveLocalScratches(localScratches.value);
  if (savedPath) {
    await openLocalFileByPath(savedPath);
  } else {
    createNewConsoleTab(content);
  }
  setStatus(`已新建临时草稿「${name}」`);
}

async function handleOpenScratchFile(scratch: ScratchFileMeta) {
  if (scratch.path) {
    await openLocalFileByPath(scratch.path);
  } else {
    createNewConsoleTab(`-- 临时草稿 ${scratch.name}\n`);
  }
}

function handleDeleteScratchFile(id: string) {
  localScratches.value = localScratches.value.filter((s) => s.id !== id);
  saveLocalScratches(localScratches.value);
  setStatus('已移除临时草稿记录');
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
  attachedExternalDirs.value = addAttachedExternalDir(target);
  await loadDirectory(target);
  setStatus(`已挂载外部脚本目录: ${target}`);
}

function handleDetachExternalDir(dirPath: string) {
  attachedExternalDirs.value = removeAttachedExternalDir(dirPath);
  setStatus(`已取消挂载外部目录: ${dirPath}`);
}

async function handleOpenAttachedDir(dirPath: string) {
  if (!dirPath) return;
  mountedDir.value = dirPath;
  await loadDirectory(dirPath);
  setStatus(`已切换到外部脚本目录: ${dirPath}`);
}

const searchEverywhereSymbols = computed<SearchEverywhereSymbolItem[]>(() => {
  const out: SearchEverywhereSymbolItem[] = [];
  const profileNameMap = new Map(connections.value.map((c) => [c.id, c.name]));
  for (const [key, list] of Object.entries(tablesByKey)) {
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
  for (const [key, cols] of Object.entries(columnsByKey)) {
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
  for (const [key, routines] of Object.entries(routinesByKey)) {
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
  for (const s of localScratches.value) {
    if (s.path) pushFile(s.path, s.name, '临时草稿', true);
  }
  for (const ent of workspaceEntries.value) {
    if (!ent.isDir) pushFile(ent.path, ent.name, mountedDir.value || '工作区');
  }
  for (const p of recentFiles.value) {
    pushFile(p, extractFileName(p), '最近打开');
  }
  return out;
});

async function handleSelectSearchEverywhereSymbol(payload: {
  item: SearchEverywhereSymbolItem;
  intent: 'open-data' | 'view-ddl';
}) {
  commandPaletteVisible.value = false;
  const prof = connections.value.find((c) => c.id === payload.item.profileId);
  if (!prof) return;
  const targetTable = payload.item.tableName || payload.item.name;
  if (payload.intent === 'view-ddl') {
    await handleViewDdl(prof, payload.item.dbName, targetTable);
  } else {
    const sql = `${buildTablePageQuerySql({
      dbName: payload.item.dbName,
      tableName: targetTable,
      engineKey: engineKeyOf(prof),
      limit: 100,
      offset: 0,
    })};`;
    await executeStatementsBatch([sql], targetTable, prof, payload.item.dbName, targetTable);
  }
}

async function handleSelectSearchEverywhereFile(item: SearchEverywhereFileItem) {
  commandPaletteVisible.value = false;
  await openLocalFileByPath(item.path);
}

const TAB_COLOR_SWATCHES = [
  { label: '无色', value: '' },
  { label: '绿色', value: '#22c55e' },
  { label: '蓝色', value: '#3b82f6' },
  { label: '琥珀', value: '#f59e0b' },
  { label: '红色', value: '#ef4444' },
  { label: '紫色', value: '#a855f7' },
];

const executingQueryByTab = reactive<Record<string, string>>({});
const activeRunningBatchCount = ref(0);

function isTabExecuting(tabId: string | undefined | null): boolean {
  return Boolean(tabId && executingQueryByTab[tabId]);
}

function togglePinEditorTab(tab: EditorTab) {
  tab.pinned = !tab.pinned;
  // Sort pinned tabs gently to the left
  tabs.value = [...tabs.value.filter((t) => t.pinned), ...tabs.value.filter((t) => !t.pinned)];
  setStatus(tab.pinned ? `已固定标签页「${tab.title}」` : `已取消固定标签页「${tab.title}」`);
}

function setEditorTabColor(tab: EditorTab, color: string) {
  tab.tabColor = color || null;
  setStatus(color ? `已设置「${tab.title}」标签颜色` : `已清除「${tab.title}」标签颜色`);
}

function openVisualQueryBuilder(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  visualQueryBuilderProfileId.value = target?.profile.id ?? '';
  visualQueryBuilderDbName.value = target?.dbName ?? '';
  visualQueryBuilderVisible.value = true;
}

function openBiDashboardModal() {
  biDashboardVisible.value = true;
}

function openRoutineProfilerModal(
  tab: 'routine' | 'debugger' | 'profiler' | 'index' | 'olap' = 'profiler',
  sqlOverride?: string,
) {
  routineProfilerInitialTab.value = tab;
  const sel = activeTab.value?.cursor.selectedText.trim();
  routineProfilerInitialSql.value = sqlOverride ?? (sel || activeTab.value?.content || '');
  routineProfilerVisible.value = true;
}

async function handleRunVisualBuilderSql(sql: string, profileId: string, dbName: string) {
  visualQueryBuilderVisible.value = false;
  const prof = connections.value.find((c) => c.id === profileId) ?? activeProfile.value;
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await runStatementsWithGuard([sql], '可视化查询', prof, dbName, false);
}

function handleApplySqlFormatterProfile(profile: SqlFormatterProfile) {
  sqlFormatterProfileVisible.value = false;
  const tab = activeTab.value;
  if (!tab || tab.readOnly) {
    setStatus(`已保存 SQL 格式化规范「${profile.presetName}」`);
    return;
  }
  const sel = tab.cursor.selectedText;
  if (sel.trim()) {
    editorRef.value?.replaceSelection(formatSqlWithProfile(sel, profile));
  } else if (tab.fileKind !== 'markdown') {
    updateTabContent(formatSqlWithProfile(tab.content, profile));
  }
  setStatus(`已按「${profile.presetName}」规范格式化当前 SQL`);
}

function getTabHistoryDocKey(tab: EditorTab | null | undefined): string {
  if (!tab) return 'console:default';
  return tab.path ? `file:${normalizeSlashPath(tab.path)}` : `console:${tab.title}`;
}

function recordActiveTabHistorySnapshot(
  tab: EditorTab | null | undefined,
  source: 'auto' | 'save' | 'manual' | 'run',
) {
  if (!tab || !tab.content.trim()) return;
  recordLocalHistorySnapshot(getTabHistoryDocKey(tab), tab.content, {
    docTitle: tab.title,
    source,
  });
}

function openLocalHistoryForActiveTab() {
  if (!activeTab.value) {
    setStatus('请先打开至少一个 SQL 控制台或脚本文件后再查看本地版本历史', true);
    return;
  }
  localHistoryVisible.value = true;
}

function handleRestoreLocalHistory(content: string) {
  const tab = activeTab.value;
  if (!tab) return;
  if (tab.readOnly) {
    setStatus('当前标签处于只读模式，无法恢复历史版本', true);
    return;
  }
  recordActiveTabHistorySnapshot(tab, 'auto');
  tab.content = content;
  editorRef.value?.replaceAll(content);
  localHistoryVisible.value = false;
  setStatus(`已恢复「${tab.title}」的本地历史快照`);
}

function openAiSqlAssistant(
  mode: AiAssistMode = 'text_to_sql',
  _payload?: { sql?: string; selectedSql?: string },
) {
  aiAssistantMode.value = mode;
  aiAssistantVisible.value = true;
}

function handleAiInsertSql(sql: string) {
  if (!activeTab.value) {
    createNewConsoleTab(sql);
  } else {
    editorRef.value?.insertText(`${sql}\n`);
  }
  setStatus('已将 AI 生成的 SQL 插入编辑器');
}

function handleAiReplaceSelection(sql: string) {
  if (!activeTab.value) {
    createNewConsoleTab(sql);
  } else {
    editorRef.value?.replaceSelection(sql);
  }
  setStatus('已用 AI 建议 SQL 替换当前选中内容');
}

function handleAiReplaceAll(sql: string) {
  if (!activeTab.value) {
    createNewConsoleTab(sql);
  } else {
    recordActiveTabHistorySnapshot(activeTab.value, 'auto');
    activeTab.value.content = sql;
    editorRef.value?.replaceAll(sql);
  }
  setStatus('已用 AI 优化 SQL 更新当前控制台');
}

function openWholeDbDiffModal(profile?: ConnectionProfile, dbName?: string, forceFloating = false) {
  const target = resolveActiveDbTarget(profile, dbName);
  const pid = target?.profile.id ?? '';
  const db = target?.dbName ?? '';
  if (!forceFloating && workspaceTabs.presentationMode.value === 'docked') {
    workspaceTabs.openStudioTab({ kind: 'schema-diff', profileId: pid, dbName: db });
    setEditorCollapsed(false);
    return;
  }
  wholeDbDiffInitialSourceProfileId.value = pid;
  wholeDbDiffInitialSourceDb.value = db;
  wholeDbDiffVisible.value = true;
}

function openFindInDbModal(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  findInDbInitialProfileId.value = target?.profile.id ?? '';
  findInDbInitialDb.value = target?.dbName ?? '';
  findInDbVisible.value = true;
}

function openUserPrivilegeModal(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  userPrivilegeInitialProfileId.value = target?.profile.id ?? '';
  userPrivilegeInitialDb.value = target?.dbName ?? '';
  userPrivilegeVisible.value = true;
}

function openMockDataModal(profile?: ConnectionProfile, dbName?: string, tableName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  mockDataInitialProfileId.value = target?.profile.id ?? '';
  mockDataInitialDb.value = target?.dbName ?? '';
  mockDataInitialTable.value = tableName ?? inspectedTable.value?.tableName ?? '';
  mockDataVisible.value = true;
}

function openBackupRestoreModal(
  profile?: ConnectionProfile,
  dbName?: string,
  initialTab: 'backup' | 'restore' | 'parallel_backup' | 'selective_restore' | 'streaming_backup' | 'streaming_restore' = 'backup',
) {
  const target = resolveActiveDbTarget(profile, dbName);
  backupRestoreInitialProfileId.value = target?.profile.id ?? '';
  backupRestoreInitialDb.value = target?.dbName ?? '';
  backupRestoreInitialTab.value = initialTab;
  backupRestoreVisible.value = true;
}

function openAutomationTasksModal() {
  automationTasksVisible.value = true;
}

async function handleFindInDbLocateRow(payload: {
  profileId: string;
  dbName: string;
  tableName: string;
  sql: string;
  whereClause: string;
}) {
  findInDbVisible.value = false;
  const prof = connections.value.find((c) => c.id === payload.profileId);
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await executeStatementsBatch(
    [payload.sql],
    `定位: ${payload.tableName}`,
    prof,
    payload.dbName,
    payload.tableName,
  );
}

async function handleRunWholeDbOrErdStatements(
  statements: string[],
  label: string,
  profileId: string,
  dbName: string,
  refreshDb = false,
) {
  wholeDbDiffVisible.value = false;
  erDiagramVisible.value = false;
  const prof = connections.value.find((c) => c.id === profileId);
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await runStatementsWithGuard(statements, label, prof, dbName, true);
  if (refreshDb && dbName) {
    await loadTablesForDb(prof, dbName);
  }
}

function handleCallRoutineFromTree(
  profile: ConnectionProfile,
  dbName: string,
  routine: RoutineMeta,
  sql: string,
) {
  syncActiveProjectForProfile(profile);
  createNewConsoleTab(`-- 调用 ${routine.kind}: ${dbName}.${routine.name}\n${sql}\n`, profile.id, dbName);
  setStatus(`已在控制台生成 ${routine.name} 调用模板，可直接填入参数执行`);
}

function handleInspectExtraObject(payload: {
  profile: ConnectionProfile;
  dbName: string;
  kind: 'trigger' | 'event' | 'sequence' | 'partition';
  name: string;
  definition?: string | null;
  tableName?: string;
}) {
  const kindLabels: Record<string, string> = {
    trigger: '触发器',
    event: '定时事件',
    sequence: '序列',
    partition: '表分区',
  };
  const kLabel = kindLabels[payload.kind] || payload.kind;
  ddlTitle.value = `${payload.profile.name} · ${payload.dbName}.${payload.name} (${kLabel})`;
  ddlText.value = payload.definition?.trim()
    ? `-- ${kLabel}: ${payload.dbName}.${payload.name}${payload.tableName ? ` (所属表: ${payload.tableName})` : ''}\n\n${payload.definition}`
    : `-- ${kLabel}: ${payload.dbName}.${payload.name}${payload.tableName ? ` (所属表: ${payload.tableName})` : ''}\n-- 当前数据库对象暂无源码定义。`;
  openServiceTab('ddl');
}

async function handleGotoDefinitionFromEditor(payload: {
  kind: 'table' | 'column';
  tableName: string;
  columnName?: string | null;
  aliasName?: string | null;
}) {
  const prof = activeProfile.value;
  const db = activeTab.value?.dbName || selectedDbName.value;
  if (!prof || !db || !payload.tableName) {
    setStatus('请先选择目标数据源与数据库后再跳转定义', true);
    return;
  }
  leftTool.value = 'database';
  await selectTableNode(prof, db, payload.tableName);
  rightTool.value = 'structure';
  if (payload.kind === 'column' && payload.columnName) {
    setStatus(`已定位到字段定义: ${db}.${payload.tableName}.${payload.columnName}`);
  } else {
    setStatus(`已定位到表定义: ${db}.${payload.tableName}`);
  }
}

async function handleDetachTabToWindow(tab: EditorTab) {
  const detachKey = `detached-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  try {
    localStorage.setItem(
      `pacer.detachedTab.${detachKey}`,
      JSON.stringify({
        title: tab.title,
        path: tab.path,
        fileKind: tab.fileKind,
        content: tab.content,
        profileId: tab.profileId,
        dbName: tab.dbName,
        createdAt: Date.now(),
      }),
    );
  } catch {
    // non-fatal storage quota
  }
  try {
    const ok = await openDetachedEditorWindow(
      detachKey,
      `Pacer Studio - ${tab.title}`,
      `detached=${encodeURIComponent(detachKey)}`,
    );
    if (ok) {
      setStatus(`已在独立窗口打开「${tab.title}」，可自由拖至副屏对比查看`);
    } else {
      toggleSplitEditor();
      setStatus('当前环境拦截弹窗，已自动切换为右侧分屏对比模式');
    }
  } catch (err) {
    toggleSplitEditor();
    setStatus(`打开独立窗口失败，已切至右侧分屏对比: ${String(err)}`, true);
  }
}

// Long-Transaction Hold Countdown & Lock-Wait Guard
const txStartedAtByProfile = reactive<Record<string, number>>({});
const txWarned120sByProfile = reactive<Record<string, boolean>>({});
const txNowMs = ref<number>(Date.now());
let txClockTimer: number | null = null;

function syncTxHoldClock(profileId: string, st: TransactionStatus | undefined) {
  if (st?.inTransaction) {
    if (!txStartedAtByProfile[profileId]) {
      txStartedAtByProfile[profileId] = Date.now();
      txWarned120sByProfile[profileId] = false;
    }
    if (txClockTimer === null) {
      txNowMs.value = Date.now();
      txClockTimer = window.setInterval(() => {
        txNowMs.value = Date.now();
        const activeEntries = Object.entries(txStartedAtByProfile);
        if (activeEntries.length === 0) {
          if (txClockTimer !== null) {
            window.clearInterval(txClockTimer);
            txClockTimer = null;
          }
          return;
        }
        for (const [pid, startedAt] of activeEntries) {
          if (!txWarned120sByProfile[pid] && Date.now() - startedAt >= 120_000) {
            txWarned120sByProfile[pid] = true;
            const prof = connections.value.find((c) => c.id === pid);
            showToast(
              `长事务锁表提醒：「${prof?.name || pid}」已有未提交事务持续超过 2 分钟，请及时 Commit 或 Rollback 避免锁等待！`,
              'warn',
              9000,
            );
          }
        }
      }, 1000);
    }
  } else {
    delete txStartedAtByProfile[profileId];
    delete txWarned120sByProfile[profileId];
    if (Object.keys(txStartedAtByProfile).length === 0 && txClockTimer !== null) {
      window.clearInterval(txClockTimer);
      txClockTimer = null;
    }
  }
}

const activeTxElapsedSec = computed<number>(() => {
  const pid = activeProfile.value?.id;
  if (!pid || !activeTxStatus.value.inTransaction) return 0;
  const startedAt = txStartedAtByProfile[pid];
  if (!startedAt) return 0;
  return Math.max(0, Math.floor((txNowMs.value - startedAt) / 1000));
});

function formatTxElapsed(sec: number): string {
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  if (m > 0) return `${m}m ${String(s).padStart(2, '0')}s`;
  return `${s}s`;
}

function looksLikeTransientIdleDisconnect(msg: string): boolean {
  const low = msg.toLowerCase();
  return (
    low.includes('broken pipe') ||
    low.includes('connection reset') ||
    low.includes('server has gone away') ||
    low.includes('lost connection') ||
    low.includes('closed by remote') ||
    low.includes('connection closed') ||
    low.includes('unexpected eof') ||
    low.includes('terminating connection due to administrator command') ||
    low.includes('pool timed out')
  );
}

const commandPaletteActions = computed<CommandPaletteAction[]>(() =>
  buildAppCommandPaletteActions({
    hasTab: Boolean(activeTab.value),
    hasProfile: Boolean(activeProfile.value),
    hasSplitTab: Boolean(splitTab.value),
    isWindowFullscreen: isWindowFullscreen.value,
    mcpRunning: Boolean(mcpStatus.value?.running),
    editorVimMode: editorVimMode.value,
    editorInlayHints: editorInlayHints.value,
    splitEditorDirection: splitEditorDirection.value,
    getShortcut: (id: string) => keymap.getDisplay(id as any),
  }),
);

function handleExecuteCommandPaletteAction(actionId: string) {
  commandPaletteVisible.value = false;
  switch (actionId) {
    case 'new-console':
      createNewConsoleTab('');
      break;
    case 'run-current':
      void runActiveEditor(false);
      break;
    case 'run-all':
      void runActiveEditor(true);
      break;
    case 'explain-plan':
      handleGenerateExplainPlan('standard', 'new-console');
      break;
    case 'format-sql':
      void formatActiveSql();
      break;
    case 'sql-formatter-profile':
      sqlFormatterProfileVisible.value = true;
      break;
    case 'visual-query-builder':
      openVisualQueryBuilder();
      break;
    case 'bi-dashboard':
      openBiDashboardModal();
      break;
    case 'sql-profiler':
      openRoutineProfilerModal('profiler');
      break;
    case 'index-advisor':
      openRoutineProfilerModal('index');
      break;
    case 'routine-designer':
      openRoutineProfilerModal('routine');
      break;
    case 'olap-cluster':
      openRoutineProfilerModal('olap');
      break;
    case 'virtual-fk-dict':
      virtualFkModalVisible.value = true;
      break;
    case 'ai-sql-assist':
      openAiSqlAssistant(lastSqlErrorMessage.value ? 'fix_error' : 'text_to_sql');
      break;
    case 'local-history':
      openLocalHistoryForActiveTab();
      break;
    case 'split-editor':
      toggleSplitEditor();
      break;
    case 'detach-window':
      if (activeTab.value) void handleDetachTabToWindow(activeTab.value);
      break;
    case 'find-in-db':
      openFindInDbModal();
      break;
    case 'object-search':
      handleOpenObjectSearch();
      break;
    case 'whole-db-diff':
      openWholeDbDiffModal();
      break;
    case 'table-schema-diff':
      handleOpenSchemaDiff();
      break;
    case 'data-diff':
      handleOpenCommercialTool('data-diff');
      break;
    case 'data-transfer':
      handleOpenCommercialTool('data-transfer');
      break;
    case 'data-dict':
      handleOpenCommercialTool('data-dict');
      break;
    case 'er-diagram':
      void handleOpenErDiagram();
      break;
    case 'create-table':
      openCreateTableFromToolbar();
      break;
    case 'mock-data':
      openMockDataModal();
      break;
    case 'backup-wizard':
      openBackupRestoreModal(undefined, undefined, 'backup');
      break;
    case 'restore-wizard':
      openBackupRestoreModal(undefined, undefined, 'restore');
      break;
    case 'streaming-import':
      openStreamingImportWizard();
      break;
    case 'automation-tasks':
      openAutomationTasksModal();
      break;
    case 'visual-explain-dag':
      openDataGripPowerModal('explain');
      break;
    case 'find-db-usages':
      openDataGripPowerModal('usages-rename');
      break;
    case 'sql-generator-ddl':
      openDataGripPowerModal('sql-generator');
      break;
    case 'session-stream-mgr':
      openDataGripPowerModal('sessions-stream');
      break;
    case 'clipboard-virtual-grid':
      openDataGripPowerModal('clipboard-grid');
      break;
    case 'toggle-vim-mode':
      toggleEditorVimMode();
      break;
    case 'toggle-inlay-hints':
      toggleEditorInlayHints();
      break;
    case 'toggle-split-direction':
      toggleSplitEditorDirection();
      break;
    case 'new-scratch-sql':
      void handleCreateScratchFile();
      break;
    case 'data-profiling-omni':
      openCompetitorOmniModal('profiling');
      break;
    case 'federated-sql-omni':
      openCompetitorOmniModal('federated');
      break;
    case 'migration-assess-omni':
      openCompetitorOmniModal('migration');
      break;
    case 'serverless-lakehouse-omni':
      openCompetitorOmniModal('lakehouse');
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
      openRoutineProfilerModal('debugger');
      break;
    case 'parallel-chunked-backup':
      openBackupRestoreModal(undefined, undefined, 'parallel_backup');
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
      openInlineAiDiffRewrite();
      break;
    case 'streaming-volume-backup':
      openBackupRestoreModal(undefined, undefined, 'streaming_backup');
      break;
    case 'toggle-studio-dock-mode':
      handleToggleStudioDockMode();
      break;
    case 'freeze-inactive-tabs':
      handleManualFreezeInactiveTabs();
      break;
    case 'user-privileges':
      openUserPrivilegeModal();
      break;
    case 'server-monitor':
      handleOpenServerMonitor();
      break;
    case 'mongo-studio':
      openMultiEngineStudio('mongodb');
      break;
    case 'duckdb-studio':
      openMultiEngineStudio('duckdb');
      break;
    case 'es-studio':
      openMultiEngineStudio('elasticsearch');
      break;
    case 'new-connection':
      openConnectionModal(null);
      break;
    case 'data-sources':
      openDataSourcesDialog(false);
      break;
    case 'import-export-conn':
      activeModal.value = 'import';
      break;
    case 'cloud-backup':
      openPacerServerModal(null, null, 'overview');
      break;
    case 'mcp-server':
      openMcpServerModal();
      break;
    case 'local-drivers':
      openLocalDriversModal(null);
      break;
    case 'keymap-config':
      openShortcutsModal('keymap');
      break;
    case 'toggle-fullscreen':
      void handleToggleFullscreen();
      break;
    case 'maximize-editor':
      handleToggleMaximizeEditor();
      break;
    case 'theme-light':
      applyTheme('light');
      break;
    case 'theme-dark':
      applyTheme('dark');
      break;
    case 'theme-eyecare':
      applyTheme('eyecare');
      break;
    default:
      break;
  }
}

function openRedisKeyInVisual(profile: ConnectionProfile, dbName: string, keyName: string) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  selectedDbName.value = dbName || 'db0';
  if (activeTab.value && !activeTab.value.path) {
    activeTab.value.profileId = profile.id;
    activeTab.value.dbName = dbName || 'db0';
  }
  redisWorkspaceMode.value = 'visual';
  redisSelectedKey.value = keyName;
  redisSelectedKeyTrigger.value += 1;
}

function handleRedisWorkspaceDbChange(dbName: string) {
  selectedDbName.value = dbName;
  if (activeTab.value && !activeTab.value.path) {
    activeTab.value.dbName = dbName;
  }
}

function handleRedisWorkspaceKeysChanged(profileId: string, dbName: string) {
  const prof = connections.value.find((c) => c.id === profileId);
  if (prof) {
    void loadTablesForDb(prof, dbName);
  }
}

const encodingModalContext = computed<EncodingModalContext | null>(() => {
  const tab = activeTab.value;
  if (!tab) return null;
  return {
    title: tab.title,
    path: tab.path,
    encoding: tab.encoding,
    hasBom: tab.hasBom,
    lineEnding: tab.lineEnding,
    lineCount: tab.cursor.lineCount,
    byteSize: tab.byteSize,
  };
});

function setStatus(msg: string, isError = false) {
  statusMessage.value = msg;
  statusIsError.value = isError;
}

function showToast(
  message: string,
  tone: 'info' | 'warn' | 'error' = 'warn',
  durationMs = 4500,
  action?: { label: string; onClick: () => void },
) {
  toastNotice.value = { message, tone, action };
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer);
  }
  toastTimer = window.setTimeout(() => {
    toastNotice.value = null;
    toastTimer = null;
  }, durationMs);
}

function handleGridNotify(message: string, level: 'info' | 'warn' | 'error' = 'info') {
  setStatus(message, level === 'warn' || level === 'error');
  if (level === 'warn' || level === 'error') {
    showToast(message, level);
  }
}

function pushProjectLog(opts: {
  projectId?: string | null;
  profileId?: string;
  profileName: string;
  dbName?: string;
  level: ConsoleLogEntry['level'];
  summary: string;
  detail?: string;
  durationMs?: number;
  sourceTabId?: string;
  errorFrom?: number;
  errorTo?: number;
}) {
  const defaultPid = projects.value[0]?.id || 'default-project';
  const pid = opts.projectId || (opts.profileId ? activeProjectId.value : defaultPid) || defaultPid;
  const ts = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  const entry = markRaw({
    id: `log-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
    timestamp: ts,
    projectId: pid,
    profileId: opts.profileId,
    profileName: opts.profileName,
    dbName: opts.dbName,
    level: opts.level,
    summary: opts.summary,
    detail: opts.detail,
    durationMs: opts.durationMs,
    sourceTabId: opts.sourceTabId,
    errorFrom: opts.errorFrom,
    errorTo: opts.errorTo,
  });
  // Always replace the array reference on shallowRef so child props (ResultGrid)
  // detect the prop change via Object.is and invalidate computed log lists/counts.
  const prev = consoleLogs.value;
  consoleLogs.value =
    prev.length >= 1200 ? [...prev.slice(prev.length - 1199), entry] : [...prev, entry];
}

function appendLog(line: string, level: ConsoleLogEntry['level'] = 'info', profileName = 'Pacer') {
  pushProjectLog({
    projectId: activeProjectId.value,
    profileName,
    level,
    summary: line,
  });
}

function clearConsoleLogs(projectId: string) {
  const defaultPid = projects.value[0]?.id || 'default-project';
  if (!projectId || projectId === 'ALL') {
    consoleLogs.value = [];
    setStatus('已清空全部项目的控制台输出日志');
  } else {
    consoleLogs.value = consoleLogs.value.filter(
      (entry) => (entry.projectId || defaultPid) !== projectId,
    );
    const projName = projects.value.find((p) => p.id === projectId)?.name ?? projectId;
    setStatus(`已清空项目「${projName}」的控制台输出日志`);
  }
}

function isTabDirty(tab: EditorTab): boolean {
  return tab.content !== tab.savedContent;
}

function updateTabContent(next: string) {
  updateTabContentByTarget(activeTab.value, next);
}

const byteSizeTimers = new Map<string, number>();

function scheduleTabByteSizeUpdate(tab: EditorTab) {
  const tabId = tab.id;
  const prev = byteSizeTimers.get(tabId);
  if (prev !== undefined) window.clearTimeout(prev);
  const timer = window.setTimeout(() => {
    byteSizeTimers.delete(tabId);
    const currentTab = tabs.value.find((t) => t.id === tabId);
    if (currentTab) {
      currentTab.byteSize = estimateUtf8Bytes(currentTab.content);
    }
  }, 250);
  byteSizeTimers.set(tabId, timer);
}

function updateTabContentByTarget(tab: EditorTab | null | undefined, next: string) {
  if (!tab) return;
  tab.content = next;
  tab.cursor.charCount = next.length;
  scheduleTabByteSizeUpdate(tab);
  if (errorDiagnosticByTab[tab.id]) {
    errorDiagnosticByTab[tab.id] = null;
  }
  scheduleAstInspect();
  scheduleSaveSession();
}

function handleSplitCursorChange(telemetry: EditorCursorTelemetry) {
  if (splitTab.value) {
    splitTab.value.cursor = telemetry;
  }
}

function handleCursorChange(telemetry: EditorCursorTelemetry) {
  const tab = activeTab.value;
  if (!tab) return;
  const prevSel = tab.cursor.selectedText.trim();
  const nextSel = telemetry.selectedText.trim();
  tab.cursor = telemetry;
  if (nextSel && nextSel !== prevSel) {
    scheduleAstInspect();
  }
}

// Debounced live AST analysis with monotonic request sequence guard
let astTimer: number | null = null;
let astInspectSeq = 0;
function scheduleAstInspect() {
  if (astTimer !== null) window.clearTimeout(astTimer);
  astTimer = window.setTimeout(() => {
    void refreshAstInspection();
  }, 450);
}

async function refreshAstInspection() {
  const tab = activeTab.value;
  const reqSeq = ++astInspectSeq;
  if (!tab) {
    astAnalysis.value = null;
    return;
  }
  const targetTabId = tab.id;
  let sqlCandidate = tab.cursor.selectedText.trim();
  if (!sqlCandidate) {
    if (tab.fileKind === 'markdown') {
      const enclosing = findEnclosingMarkdownBlock(tab.cursor.line);
      sqlCandidate = enclosing?.sql ?? activeMdBlocks.value[0]?.sql ?? '';
    } else {
      sqlCandidate = tab.content.trim();
    }
  }
  if (!sqlCandidate || sqlCandidate.length > 200_000) {
    astAnalysis.value = null;
    return;
  }
  try {
    const res = await analyzeSql(sqlCandidate, activeEngineKey.value);
    if (reqSeq !== astInspectSeq || activeTab.value?.id !== targetTabId) return;
    astAnalysis.value = res;
  } catch {
    // Keep last valid analysis on transient syntax state while typing
  }
}

function findEnclosingMarkdownBlock(cursorLine: number): MarkdownSqlBlock | null {
  return (
    activeMdBlocks.value.find((b) => cursorLine >= b.startLine && cursorLine <= b.endLine) ?? null
  );
}

// ==================== Project, Connection Tree & Table Operations (Extracted Composable) ====================
const {
  setConnHealth,
  handleModalTestResult,
  connHealthTooltip,
  looksLikeConnectionFailure,
  refreshProjectsAndConnections,
  selectProject,
  toggleProjectNode,
  collapseAllDatabaseTree,
  openProjectModal,
  handleSaveProject,
  handleDeleteProject,
  handleMoveProfileProject,
  loadDatabasesForProfile,
  loadTablesForDb,
  matchTableMetaInList,
  ensureDbTablesMeta,
  findTableMetaInDb,
  isCachedView,
  connectionsInProjectById,
  syncActiveProjectForProfile,
  applyTabDatabaseBinding,
  refreshActiveConnections,
  handleDisconnectProfile,
  handleRedisPrefixAction,
  confirmRedisPrefixExpire,
  toggleProfileNode,
  toggleDatabaseNode,
  loadTableMetadata,
  toggleTableNode,
  selectTableNode,
  refreshTransactionStatus,
  handleProfileSelectChange,
  handleDbSelectChange,
  handleSaveConnection,
  handleTestProfile,
  handleDeleteProfile,
  handleInitDemoSqlite,
  handleSubmitPassword,
  handleImportDbeaverPath,
  handleImportDbeaverText,
  handleExportDbeaverJson,
  handleExportDbeaverDbp,
  handleExportDbeaverFolder,
  handleExportConnectionsXlsx,
  handleExportSingleProfileToDbeaver,
  handleExportProjectToDbeaver,
  handleExportPacerBundle,
  handleImportPacerBundle,
  handleExportSingleProfileToPacerBundle,
  handleExportProjectToPacerBundle,
  ensureTableColumns,
  insertGeneratedSqlSnippet,
  handleQueryTop100,
  handleCountTable,
  handleViewDdl,
  handleGenSelect,
  handleGenInsert,
  handleGenUpdate,
  handleCopyTableColumns,
  handleRefreshProfile,
  handleRefreshDatabase,
  handleRefreshTable,
  handleDuplicateProfile,
  handleNewConsoleForDb,
  handleOpenCreateDatabase,
  resolveTargetDbContext,
  handleOpenCreateTable,
  handleOpenCreateView,
  openCreateTableFromToolbar,
  handleExportDbDdl,
  handleOpenImportTableData,
  handleOpenGenEntityCode,
  handleGenMockData,
  handleOpenRenameTable,
  handleTruncateTable,
  handleDropTable,
  handleRunToolStatements,
  handleSendToolSqlToEditor,
  toggleFavorite,
  handleTestAllConnections,
  resolveActiveDbTarget,
  handleOpenObjectSearch,
  handleOpenSchemaDiff,
  handleOpenAlterTable,
  runSimpleCollect,
  handleOpenRedisNewKey,
  handleOpenRedisEditKey,
  handleDumpSql,
  handleRunLocalSqlFile,
  handleExportFullQuery,
  handleOpenServerMonitor,
  handleKillServerSession,
  handleOpenErDiagram,
  handleRunAdvancedStatements,
  handleSendAdvancedSqlToEditor,
  handleJumpQueryFromTool,
  handleJumpStructureFromTool,
} = useConnectionTreeActions({
  t,
  projects,
  activeProjectId,
  activeProject,
  expandedProjects,
  connections,
  activeConnectedIds,
  selectedProfileId,
  selectedDbName,
  activeTab,
  tabs,
  activeProfile,
  rawDatabasesByProfile,
  databasesByProfile,
  tablesByKey,
  columnsByKey,
  indexesByKey,
  foreignKeysByKey,
  routinesByKey,
  expandedProfiles,
  expandedDatabases,
  expandedTables,
  txStatusByProfile,
  txStatusBySession,
  inspectedTable,
  rightTool,
  openMenu,
  busy,
  queryExecuting,
  editorCollapsed,
  activeModal,
  editingProject,
  editingProfile,
  passwordProfile,
  pendingAfterPassword,
  dangerContext,
  pendingDangerAction,
  exportedJson,
  activeToolModal,
  toolTableContext,
  toolDbContext,
  advancedModalKind,
  advancedInitialProfileId,
  advancedInitialDbName,
  advancedInitialTableName,
  serverMonitorVisible,
  serverMonitorProfile,
  erDiagramVisible,
  erDiagramProfile,
  erDiagramDbName,
  favorites,
  batchTesting,
  mountedDir,
  workspaceEntries,
  ddlText,
  ddlTitle,
  maxRowsLimit,
  redisWorkspaceMode,
  redisNewKeyTrigger,
  redisExpireModal,
  pacerSession,
  pacerClientPrefs,
  engineKeyOf,
  isRedisProfile,
  setBoundedCacheEntry,
  hydrateSchemaCacheForProfile,
  schedulePersistSchemaCache,
  getFileDbBinding,
  saveFileDbBinding,
  resolveValidProfileId,
  getEffectiveSessionId,
  getTxStatusKey,
  syncTxHoldClock,
  setStatus,
  showToast,
  appendLog,
  pushProjectLog,
  loadDirectory: (d, o) => loadDirectory(d, o),
  openServiceTab,
  setEditorCollapsed,
  createNewConsoleTab: (sql, pid, db, title) => createNewConsoleTab(sql, pid, db, title),
  insertEditorText: (txt) => editorRef.value?.insertText(txt),
  openConnectionModal: (p) => openConnectionModal(p),
  openRedisKeyInVisual,
  executeStatementsBatch: (s, l, p, db, hint) => executeStatementsBatch(s, l, p, db, hint),
  runStatementsWithGuard: (s, l, p, db, f) => runStatementsWithGuard(s, l, p, db, f),
  copyText: (txt) => copyText(txt),
  startQueryTimer: () => startQueryTimer(),
  stopQueryTimer: () => stopQueryTimer(),
  refreshHistory: () => refreshHistory(),
  onOpenDockedErDiagram: (profile, dbName) => {
    if (workspaceTabs.presentationMode.value !== 'docked') return false;
    workspaceTabs.openStudioTab({ kind: 'er-diagram', profileId: profile.id, dbName });
    setEditorCollapsed(false);
    return true;
  },
  onOpenDockedServerMonitor: () => {
    if (workspaceTabs.presentationMode.value !== 'docked') return false;
    workspaceTabs.bottomDockTool.value = 'monitor';
    workspaceTabs.bottomDockCollapsed.value = false;
    setBottomVisible(true);
    return true;
  },
});

// ==================== SQL Execution Engine (with High-Risk Guard) ====================

async function runActiveEditor(runAll: boolean) {
  const tab = activeTab.value;
  if (!tab) return;
  if (isTabExecuting(tab.id)) {
    setStatus('当前标签页已有查询正在执行，可切换其他标签并发执行或先点击停止');
    return;
  }
  const prof = activeProfile.value;
  if (!prof) {
    setStatus('请先在顶部工具栏选择一个目标数据源', true);
    return;
  }
  recordActiveTabHistorySnapshot(tab, 'run');
  await executeEditorTabSource(tab, prof, runAll);
}

async function runSplitEditor(runAll: boolean) {
  const tab = splitTab.value;
  if (!tab) return;
  if (isTabExecuting(tab.id)) {
    setStatus('分屏标签页已有查询正在执行，请稍候或先点击停止');
    return;
  }
  const prof = connections.value.find((c) => c.id === tab.profileId) ?? activeProfile.value;
  if (!prof) {
    setStatus('请先为分屏窗口选择目标数据源', true);
    return;
  }
  await executeEditorTabSource(tab, prof, runAll);
}

async function handleRunGutterStatement(
  targetTab: EditorTab | null | undefined,
  payload: { sql: string; from: number; to: number },
) {
  if (!targetTab) return;
  if (isTabExecuting(targetTab.id)) {
    setStatus('当前标签页已有查询正在执行，请稍候或先点击停止');
    return;
  }
  const prof =
    connections.value.find((c) => c.id === targetTab.profileId) ?? activeProfile.value;
  if (!prof) {
    setStatus('请先在顶部工具栏选择一个目标数据源', true);
    return;
  }
  const sql = payload.sql.trim();
  if (!sql) return;
  await runStatementsWithGuard([sql], targetTab.title, prof, targetTab.dbName, false, {
    tabId: targetTab.id,
    offsets: [payload.from],
    docLength: targetTab.content.length,
  });
}

async function executeEditorTabSource(tab: EditorTab, prof: ConnectionProfile, runAll: boolean) {
  const isRedis = isRedisProfile(prof);

  // 1. Selected text ALWAYS has highest priority (works in .md, .sql, .txt!)
  const selected = tab.cursor.selectedText.trim();
  if (!runAll && selected) {
    const approxIdx = Math.max(0, tab.content.indexOf(selected));
    if (isRedis) {
      const stmts = splitRedisCommands(selected);
      await runStatementsWithGuard(
        stmts.length > 0 ? stmts : [selected],
        '选中 Redis 命令',
        prof,
        tab.dbName,
        false,
        { tabId: tab.id, offsets: [approxIdx], docLength: tab.content.length },
      );
      return;
    }
    const localRanges = splitSqlStatementsWithRanges(selected, {
      engineKey: engineKeyOf(prof),
      fileKind: tab.fileKind,
    });
    const stmts = localRanges.length > 0 ? localRanges.map((r) => r.sql) : [selected];
    const offsets =
      localRanges.length > 0 ? localRanges.map((r) => approxIdx + r.from) : [approxIdx];
    await runStatementsWithGuard(stmts, '选中 SQL', prof, tab.dbName, false, {
      tabId: tab.id,
      offsets,
      docLength: tab.content.length,
    });
    return;
  }

  // 2. Markdown mode: execute enclosing SQL block or all fenced SQL blocks
  if (tab.fileKind === 'markdown') {
    if (runAll) {
      const blocks = extractMarkdownSqlBlocksLocal(tab.content);
      if (blocks.length === 0) {
        setStatus(t('mdNoBlocks'), true);
        return;
      }
      await runStatementsWithGuard(
        blocks.map((b) => b.sql),
        tab.title,
        prof,
        tab.dbName,
      );
      return;
    }
    const blocks = extractMarkdownSqlBlocksLocal(tab.content);
    const block =
      blocks.find((b) => tab.cursor.line >= b.startLine && tab.cursor.line <= b.endLine) ?? null;
    if (block) {
      await runStatementsWithGuard(
        [block.sql],
        block.title ? `${block.title}` : `SQL #${block.index + 1}`,
        prof,
        tab.dbName,
      );
      return;
    }
    setStatus('请先选中要执行的 SQL 文本，或将光标移入 ```sql 代码块内，或点击代码块上方「▶ 执行」', true);
    return;
  }

  // 3. Redis console: line-oriented commands without semicolons
  if (isRedis) {
    if (!runAll) {
      const cmd = extractRedisCommandAtLine(tab.content, tab.cursor.line) ?? tab.content.trim();
      if (!cmd) {
        setStatus('当前编辑器为空，无可执行 Redis 命令（如 GET user:1001、SCAN 0 COUNT 50）', true);
        return;
      }
      await runStatementsWithGuard([cmd], tab.title, prof, tab.dbName);
    } else {
      const cmds = splitRedisCommands(tab.content);
      if (cmds.length === 0) {
        setStatus('当前 Redis 控制台为空', true);
        return;
      }
      await runStatementsWithGuard(cmds, tab.title, prof, tab.dbName);
    }
    return;
  }

  // 4. Regular SQL console/file: single statement at cursor or full script
  const engineKey = engineKeyOf(prof);
  if (!runAll) {
    const stmt = await extractStatementAtCursor(tab.content, tab.cursor.cursorOffset);
    const toRun = (stmt ?? tab.content).trim();
    if (!toRun) {
      setStatus('当前编辑器为空，无可执行的 SQL 语句', true);
      return;
    }
    const stmtFrom =
      tab.cursor.activeStatement?.from ?? Math.max(0, tab.content.indexOf(toRun));
    await runStatementsWithGuard([toRun], tab.title, prof, tab.dbName, false, {
      tabId: tab.id,
      offsets: [stmtFrom],
      docLength: tab.content.length,
    });
  } else {
    const full = tab.content.trim();
    if (!full) {
      setStatus('当前脚本为空', true);
      return;
    }
    const localRanges = splitSqlStatementsWithRanges(tab.content, {
      engineKey,
      fileKind: tab.fileKind,
    });
    const analysis = await analyzeSql(full, engineKey);
    const stmts =
      analysis.statements.length > 0
        ? analysis.statements.map((s) => s.sql.trim()).filter(Boolean)
        : localRanges.length > 0
          ? localRanges.map((r) => r.sql)
          : [full];
    const offsets = stmts.map((s, idx) => {
      if (localRanges[idx]) return localRanges[idx].from;
      const found = tab.content.indexOf(s);
      return found >= 0 ? found : 0;
    });
    await runStatementsWithGuard(stmts, tab.title, prof, tab.dbName, false, {
      tabId: tab.id,
      offsets,
      docLength: tab.content.length,
    });
  }
}

async function runMarkdownBlock(block: MarkdownSqlBlock) {
  const prof = activeProfile.value;
  if (!prof) {
    setStatus('请先选择目标数据源再执行 Markdown SQL 代码块', true);
    return;
  }
  const title = block.title ? `#${block.index + 1} ${block.title}` : `SQL 块 #${block.index + 1}`;
  await runStatementsWithGuard([block.sql], title, prof, activeTab.value?.dbName ?? '');
}

async function explainMarkdownBlock(block: MarkdownSqlBlock) {
  await runExplainSql(block.sql);
}

function openMarkdownBlockInConsole(block: MarkdownSqlBlock) {
  const header = block.title ? `-- 来源文档: ${activeTab.value?.title} · ${block.title}\n` : '';
  createNewConsoleTab(`${header}${block.sql}\n`);
}

async function runStatementsWithGuard(
  statements: string[],
  label: string,
  profile: ConnectionProfile,
  dbName: string,
  skipParams = false,
  sourceTrack?: StatementSourceTrack,
) {
  const isRedis = isRedisProfile(profile);
  const joined = statements.join(isRedis ? '\n' : ';\n');

  // Redis keys naturally contain colons (`user:1001`); never trigger SQL named-parameter prompt for Redis.
  if (!skipParams && !isRedis) {
    const detectedParams = parseSqlParameters(joined, { engineKey: engineKeyOf(profile) });
    if (detectedParams.length > 0) {
      sqlParamModalSql.value = joined;
      sqlParamModalTitle.value = `SQL 参数绑定 · ${profile.name}${dbName ? ` / ${dbName}` : ''}`;
      sqlParamModalMeta.value = { label, profile, dbName, sourceTrack };
      sqlParamModalOpen.value = true;
      return;
    }
  }

  // Guard direct DML / ALTER TABLE / TRUNCATE against views
  if (!isRedis) {
    for (const stmt of statements) {
      const dmlTarget = extractDmlTargetTable(stmt);
      if (!dmlTarget) continue;
      const targetDb = dmlTarget.db || dbName;
      if (!targetDb) continue;
      const meta = await findTableMetaInDb(profile, targetDb, dmlTarget.table);
      if (meta && isViewTableType(meta.tableType)) {
        const msg = `「${meta.name}」是数据库视图（${meta.tableType || 'VIEW'}），不能执行 ${dmlTarget.action} 修改操作！`;
        setStatus(msg, true);
        showToast(msg, 'warn');
        pushProjectLog({
          projectId: profile.projectId || activeProjectId.value,
          profileId: profile.id,
          profileName: profile.name,
          dbName: targetDb,
          level: 'error',
          summary: '已阻止修改视图',
          detail: `${msg}\n${stmt}`,
        });
        return;
      }
    }
  }

  let analysis: ScriptAnalysis | null = null;
  try {
    analysis = await analyzeSql(joined, profile.dbType);
    astAnalysis.value = analysis;
  } catch {
    analysis = null;
  }

  const highWarnings =
    analysis?.statements.flatMap((s) =>
      s.warnings.filter((w) => w.level === 'HIGH' || w.level === 'CRITICAL'),
    ) ?? [];

  const joinedUpper = joined.toUpperCase();
  for (const plg of localPlugins.value) {
    if (!plg.enabled) continue;
    for (const rule of plg.sqlRules) {
      const pat = rule.pattern.trim().toUpperCase();
      if (pat && joinedUpper.includes(pat)) {
        highWarnings.push({
          code: rule.code,
          level: rule.level === 'CRITICAL' ? 'CRITICAL' : 'HIGH',
          message: `[插件 ${plg.name}] ${rule.message}`,
          statementIndex: 0,
        });
      }
    }
  }

  const isPacerWrite =
    pacerClientPrefs.value.pluginEnabled &&
    isPacerManagedProfile(profile) &&
    analysis !== null &&
    analysis.overallKind !== 'READ_ONLY';

  if (isPacerWrite) {
    openPacerTicketSubmit({
      profileId: profile.id,
      sourceProfile: profile,
      dbName,
      sqlText: joined,
      interceptNotice:
        '该数据源由 Pacer 平台安全托管，写操作（DML / DDL / DCL）已自动转入 SQL 变更审批工单流程，已为您预填默认说明。',
    });
    return;
  }

  const isBoundProdDirectWrite =
    pacerClientPrefs.value.pluginEnabled &&
    Boolean(pacerSession.value?.connected) &&
    pacerClientPrefs.value.directAuditMode === 'enforce_prod_ticket' &&
    !isPacerManagedProfile(profile) &&
    profile.env === 'PROD' &&
    Boolean(pacerClientPrefs.value.localInstanceBindings?.[profile.id]) &&
    analysis !== null &&
    analysis.overallKind !== 'READ_ONLY';

  if (isBoundProdDirectWrite) {
    openPacerTicketSubmit({
      sourceProfile: profile,
      instanceId: pacerClientPrefs.value.localInstanceBindings[profile.id],
      dbName,
      sqlText: joined,
      interceptNotice:
        '当前本地 PROD 连接已开启「生产写操作转交治理平台审批」，已自动关联服务端实例并预填默认内容。',
    });
    return;
  }

  const isProdWrite =
    profile.env === 'PROD' &&
    analysis !== null &&
    (analysis.overallKind === 'WRITE_DML' ||
      analysis.overallKind === 'WRITE_DDL' ||
      analysis.overallKind === 'ADMIN_OR_DCL');

  if (highWarnings.length > 0 || isProdWrite) {
    const warnings = [...highWarnings];
    if (isProdWrite && warnings.length === 0) {
      warnings.push({
        code: 'PROD_WRITE_GUARD',
        level: 'HIGH',
        message: '目标数据源已标记为 PROD（生产环境），写操作需要人工二次确认。',
        statementIndex: 0,
      });
    }
    dangerContext.value = {
      profileName: profile.name,
      env: profile.env,
      dbName,
      sql: joined,
      warnings: warnings.map((w) => ({ code: w.code, level: w.level, message: w.message })),
    };
    pendingDangerAction.value = () =>
      executeStatementsBatch(statements, label, profile, dbName, undefined, sourceTrack);
    activeModal.value = 'danger';
    return;
  }

  await executeStatementsBatch(statements, label, profile, dbName, undefined, sourceTrack);
}

async function handleConfirmParams(boundStatements: string[]) {
  activeModal.value = 'none';
  const meta = pendingParamExec.value;
  pendingParamExec.value = null;
  if (!meta) return;
  await runStatementsWithGuard(
    boundStatements,
    meta.label,
    meta.profile,
    meta.dbName,
    true,
    meta.sourceTrack,
  );
}

async function handleRunParamsRaw(rawStatements: string[]) {
  activeModal.value = 'none';
  const meta = pendingParamExec.value;
  pendingParamExec.value = null;
  if (!meta) return;
  await runStatementsWithGuard(
    rawStatements,
    meta.label,
    meta.profile,
    meta.dbName,
    true,
    meta.sourceTrack,
  );
}

async function handleSqlParamPromptExecute(payload: { sql: string }) {
  sqlParamModalOpen.value = false;
  const meta = sqlParamModalMeta.value;
  sqlParamModalMeta.value = null;
  if (!meta) return;
  const splitRanges = splitSqlStatementsWithRanges(payload.sql);
  const stmts =
    splitRanges.length > 0
      ? splitRanges.map((r) => r.sql.trim()).filter(Boolean)
      : [payload.sql.trim()].filter(Boolean);
  if (stmts.length === 0) return;
  await runStatementsWithGuard(
    stmts,
    meta.label,
    meta.profile,
    meta.dbName,
    true,
    meta.sourceTrack,
  );
}

async function confirmDangerExecution() {
  activeModal.value = 'none';
  if (pendingDangerAction.value) {
    const fn = pendingDangerAction.value;
    pendingDangerAction.value = null;
    await fn();
  }
}

function engineKeyOf(profile: ConnectionProfile): string {
  return typeof profile.dbType === 'string'
    ? profile.dbType
    : Object.values(profile.dbType)[0] ?? 'sqlite';
}

function isProfileReadOnly(profile: ConnectionProfile): boolean {
  const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
  return Boolean(cfg.readOnly) || !profile.capabilities.canDml;
}

async function resolveTableKeyMetadata(
  profile: ConnectionProfile,
  dbName: string,
  rawTableName: string,
  tablesMeta?: TableMeta[],
): Promise<{
  canonicalTableName: string;
  primaryKeys: string[];
  uniqueKeys: string[][];
  columns: ColumnMeta[];
}> {
  const matched = tablesMeta ? matchTableMetaInList(tablesMeta, rawTableName) : undefined;
  const canonical = matched?.name || rawTableName;
  const candidates = Array.from(
    new Set([canonical, rawTableName, rawTableName.toLowerCase(), rawTableName.toUpperCase()].filter(Boolean)),
  );

  let cols: ColumnMeta[] = [];
  let resolvedTable = canonical;

  for (const cand of candidates) {
    const cached = columnsByKey[`${profile.id}:${dbName}:${cand}`];
    if (cached && cached.length > 0) {
      cols = cached;
      resolvedTable = cand;
      break;
    }
  }

  if (cols.length === 0 && dbName) {
    for (const cand of candidates) {
      try {
        const fetched = await listColumns(profile.id, dbName, cand);
        if (fetched && fetched.length > 0) {
          cols = fetched;
          resolvedTable = cand;
          setBoundedCacheEntry(columnsByKey, `${profile.id}:${dbName}:${cand}`, fetched);
          if (cand !== rawTableName) {
            setBoundedCacheEntry(columnsByKey, `${profile.id}:${dbName}:${rawTableName}`, fetched);
          }
          break;
        }
      } catch {
        // try next casing candidate
      }
    }
  }

  const primaryKeys = cols.filter((c) => c.isPrimaryKey).map((c) => c.name);
  const uniqueKeys: string[][] = [];

  if (dbName && resolvedTable) {
    const idxKey = `${profile.id}:${dbName}:${resolvedTable}`;
    let idxs = indexesByKey[idxKey];
    if (!idxs && primaryKeys.length === 0) {
      try {
        idxs = await listIndexes(profile.id, dbName, resolvedTable);
        setBoundedCacheEntry(indexesByKey, idxKey, idxs);
      } catch {
        idxs = [];
      }
    }
    if (idxs && idxs.length > 0) {
      const uniqueCandidates = idxs
        .filter((i) => i.unique && i.columns.length > 0 && i.name.toUpperCase() !== 'PRIMARY')
        .sort((a, b) => a.columns.length - b.columns.length);
      for (const uk of uniqueCandidates) {
        uniqueKeys.push(uk.columns);
      }
    }
  }

  return {
    canonicalTableName: resolvedTable,
    primaryKeys,
    uniqueKeys,
    columns: cols,
  };
}

async function resolveTablePrimaryKeys(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
): Promise<string[]> {
  const meta = await resolveTableKeyMetadata(profile, dbName, tableName);
  return meta.primaryKeys;
}

async function resolveTableForeignKeys(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
): Promise<ForeignKeyMeta[]> {
  const k = `${profile.id}:${dbName}:${tableName}`;
  let fks = foreignKeysByKey[k];
  if (!fks && dbName) {
    try {
      fks = await listForeignKeys(profile.id, dbName, tableName);
      setBoundedCacheEntry(foreignKeysByKey, k, fks);
    } catch {
      fks = [];
    }
  }
  return fks ?? [];
}

function startQueryTimer(): string {
  stopQueryTimer();
  const qid = `q-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  activeQueryId.value = qid;
  queryElapsedMs.value = 0;
  const startedAt = Date.now();
  queryTimerHandle = window.setInterval(() => {
    queryElapsedMs.value = Date.now() - startedAt;
  }, 250);
  return qid;
}

function stopQueryTimer() {
  if (queryTimerHandle !== null) {
    window.clearInterval(queryTimerHandle);
    queryTimerHandle = null;
  }
  activeQueryId.value = null;
}

async function handleCancelRunningQuery() {
  const qid = activeQueryId.value;
  if (!qid) return;
  try {
    const ok = await cancelQuery(qid);
    if (ok) {
      setStatus('已发送停止查询指令，正在终止当前执行...');
      pushProjectLog({
        projectId: activeProjectId.value,
        profileId: activeProfile.value?.id,
        profileName: activeProfile.value?.name || '查询控制',
        level: 'warn',
        summary: '用户中止了正在执行的查询',
      });
    }
  } catch (err) {
    setStatus(`取消查询失败: ${String(err)}`, true);
  }
}

async function executeStatementsBatch(
  statements: string[],
  label: string,
  profile: ConnectionProfile,
  dbName: string,
  explicitTableName?: string,
  sourceTrack?: StatementSourceTrack,
) {
  if (sourceTrack?.tabId) {
    errorDiagnosticByTab[sourceTrack.tabId] = null;
  }
  activeRunningBatchCount.value += 1;
  busy.value = true;
  queryExecuting.value = true;
  const queryId = startQueryTimer();
  const trackTabId = sourceTrack?.tabId ?? activeTab.value?.id ?? null;
  if (trackTabId) {
    executingQueryByTab[trackTabId] = queryId;
  }
  openServiceTab('result');
  const newTabs: ResultTabItem[] = [];
  let totalRowsAll = 0;
  let totalMsAll = 0;
  let lastError: string | null = null;
  let firstFailedTabId: string | null = null;
  let firstFailedIndex = -1;
  let skippedCount = 0;
  const targetProjectId = profile.projectId || activeProjectId.value;
  const engineKey = engineKeyOf(profile);
  const readOnly = isProfileReadOnly(profile);
  const isRedis = isRedisProfile(profile);

  if (!explicitTableName && activeTab.value?.path) {
    saveFileDbBinding(activeTab.value.path, profile.id, dbName, targetProjectId);
  }

  try {
    for (let idx = 0; idx < statements.length; idx += 1) {
      const sql = statements[idx].trim();
      if (!sql) continue;
      const tabId = `res-${Date.now()}-${idx}`;
      const tabTitle = statements.length > 1 ? `${label} #${idx + 1}` : label;
      const detected = isRedis
        ? null
        : explicitTableName
          ? { db: dbName, table: explicitTableName }
          : extractSingleTableTarget(sql);
      const effectiveDb = detected?.db || dbName;
      const sourceTable = isRedis ? null : (detected?.table ?? null);

      // Kick off table/view, primary key & FK metadata lookup in parallel so wide queries never stall.
      const tablesMetaPromise =
        !isRedis && effectiveDb
          ? ensureDbTablesMeta(profile, effectiveDb).catch(() => [] as TableMeta[])
          : Promise.resolve([] as TableMeta[]);
      const keyMetaPromise =
        !isRedis && sourceTable && effectiveDb
          ? resolveTableKeyMetadata(profile, effectiveDb, sourceTable).catch(() => ({
              canonicalTableName: sourceTable,
              primaryKeys: [] as string[],
              uniqueKeys: [] as string[][],
              columns: [] as ColumnMeta[],
            }))
          : Promise.resolve({
              canonicalTableName: sourceTable || '',
              primaryKeys: [] as string[],
              uniqueKeys: [] as string[][],
              columns: [] as ColumnMeta[],
            });
      const fkPromise =
        !isRedis && sourceTable && effectiveDb
          ? resolveTableForeignKeys(profile, effectiveDb, sourceTable).catch(
              () => [] as ForeignKeyMeta[],
            )
          : Promise.resolve([] as ForeignKeyMeta[]);

      const rawColumns: string[] = [];
      const rawRows: Record<string, unknown>[] = [];

      pushProjectLog({
        projectId: targetProjectId,
        profileId: profile.id,
        profileName: profile.name,
        dbName: effectiveDb || undefined,
        level: 'sql',
        summary: isRedis ? '执行 Redis 命令' : '执行 SQL',
        detail: sql,
      });

      const effectiveSid = getEffectiveSessionId(trackTabId);
      let summary = await executeSql(
        profile.id,
        effectiveDb || null,
        sql,
        maxRowsLimit.value,
        (chunk) => {
          if (rawColumns.length === 0 && chunk.columns.length > 0) {
            rawColumns.push(...chunk.columns);
          }
          if (chunk.rows.length > 0) {
            rawRows.push(...chunk.rows);
          }
        },
        queryId,
        queryTimeoutSec.value > 0 ? queryTimeoutSec.value : undefined,
        false,
        effectiveSid,
      );

      // Silent idle-disconnect auto-reconnect (safe read-only queries only, outside active transactions)
      const activeTxForSession =
        txStatusBySession[getTxStatusKey(profile.id, effectiveSid)] ?? txStatusByProfile[profile.id];
      if (
        !summary.success &&
        summary.errorMessage &&
        !isWriteOrDdlStatement(sql) &&
        !activeTxForSession?.inTransaction &&
        looksLikeTransientIdleDisconnect(summary.errorMessage)
      ) {
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: effectiveDb || undefined,
          level: 'warn',
          summary: '检测到空闲连接断开，正在静默重连并自动重试查询...',
          detail: summary.errorMessage,
        });
        if (effectiveSid) {
          await closeConsoleSession(profile.id, effectiveSid).catch(() => {});
        } else {
          await disconnectConnection(profile.id).catch(() => {});
        }
        rawColumns.length = 0;
        rawRows.length = 0;
        summary = await executeSql(
          profile.id,
          effectiveDb || null,
          sql,
          maxRowsLimit.value,
          (chunk) => {
            if (rawColumns.length === 0 && chunk.columns.length > 0) {
              rawColumns.push(...chunk.columns);
            }
            if (chunk.rows.length > 0) {
              rawRows.push(...chunk.rows);
            }
          },
          queryId,
          queryTimeoutSec.value > 0 ? queryTimeoutSec.value : undefined,
          false,
          effectiveSid,
        );
      }

      let finalCols = rawColumns;
      if (
        !isRedis &&
        summary.success &&
        !summary.isDmlOrDdl &&
        finalCols.length === 0 &&
        sourceTable &&
        effectiveDb &&
        (explicitTableName ||
          /^\s*select\s+(?:distinct\s+)?(?:\*|[a-z0-9_$`"\[\]]+\.\*)\s+from\b/i.test(sql))
      ) {
        const cKey = `${profile.id}:${effectiveDb}:${sourceTable}`;
        let metaCols = columnsByKey[cKey];
        if (!metaCols) {
          try {
            metaCols = await listColumns(profile.id, effectiveDb, sourceTable);
            setBoundedCacheEntry(columnsByKey, cKey, metaCols);
          } catch {
            metaCols = [];
          }
        }
        if (metaCols && metaCols.length > 0) {
          finalCols = metaCols.map((c) => c.name);
        }
      }

      const [tablesMeta, initialKeyMeta, foreignKeys] = await Promise.all([
        tablesMetaPromise,
        keyMetaPromise,
        fkPromise,
      ]);
      const availableTables = tablesMeta
        .filter((t) => !isViewTableType(t.tableType))
        .map((t) => t.name);
      const viewNames = tablesMeta
        .filter((t) => isViewTableType(t.tableType))
        .map((t) => t.name);
      const sourceMeta = sourceTable ? matchTableMetaInList(tablesMeta, sourceTable) : undefined;
      const sourceIsView = isViewTableType(sourceMeta?.tableType);

      let finalKeyMeta = initialKeyMeta;
      if (
        !isRedis &&
        sourceTable &&
        effectiveDb &&
        finalKeyMeta.primaryKeys.length === 0 &&
        sourceMeta?.name &&
        sourceMeta.name !== finalKeyMeta.canonicalTableName
      ) {
        finalKeyMeta = await resolveTableKeyMetadata(profile, effectiveDb, sourceMeta.name, tablesMeta).catch(
          () => finalKeyMeta,
        );
      }
      const primaryKeys = finalKeyMeta.primaryKeys;
      const uniqueKeys = finalKeyMeta.uniqueKeys;
      const resolvedColMeta =
        finalKeyMeta.columns.length > 0
          ? finalKeyMeta.columns
          : !isRedis && sourceTable && effectiveDb
            ? (columnsByKey[`${profile.id}:${effectiveDb}:${sourceMeta?.name || sourceTable}`] ??
              columnsByKey[`${profile.id}:${effectiveDb}:${sourceTable}`] ??
              [])
            : [];

      const normalizedPageSize = [50, 100, 200, 500, 1000].includes(maxRowsLimit.value ?? 100)
        ? (maxRowsLimit.value ?? 100)
        : 100;
      const item: ResultTabItem = {
        id: tabId,
        title: tabTitle,
        sql,
        profileId: profile.id,
        profileName: profile.name,
        profileEnv: profile.env,
        engineKey,
        dbName: effectiveDb,
        readOnly: readOnly || isRedis,
        sourceTable: sourceMeta?.name ?? sourceTable,
        sourceIsView,
        sourceTableType: sourceMeta?.tableType ?? null,
        availableTables: isRedis ? [] : availableTables,
        viewNames: isRedis ? [] : viewNames,
        primaryKeys,
        uniqueKeys,
        foreignKeys,
        columnMeta: markRaw(resolvedColMeta),
        columns: markRaw(finalCols),
        rows: markRaw(rawRows),
        summary,
        serverWhere: '',
        serverOrderBy: '',
        pageIndex: 0,
        pageSize: normalizedPageSize,
        totalRowCount: null,
      };

      totalMsAll += summary.durationMs;
      totalRowsAll += summary.totalRows;

      if (summary.success) {
        setConnHealth(profile.id, 'ok', summary.routeDescription || undefined, summary.durationMs);
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: effectiveDb || undefined,
          level: 'success',
          durationMs: summary.durationMs,
          summary: `${
            summary.isDmlOrDdl
              ? `执行完成，影响 ${summary.affectedRows ?? 0} 行`
              : `查询成功，返回 ${summary.totalRows} 行`
          } (${summary.durationMs} ms)`,
        });
        if (summary.isDmlOrDdl) {
          recordNonProdDirectChangeInBackground(
            profile,
            effectiveDb || '',
            sql,
            summary.affectedRows ?? 0,
            summary.durationMs,
            false,
          );
        }
      } else {
        const rawErr = summary.errorMessage ?? '执行失败';
        const friendlyViewErr = formatViewMutationError(rawErr);
        lastError = friendlyViewErr ?? rawErr;
        if (friendlyViewErr) {
          showToast(friendlyViewErr, 'warn');
        }
        if (looksLikeConnectionFailure(lastError)) {
          setConnHealth(profile.id, 'error', lastError);
        }
        let errorDiag: SqlErrorDiagnostic | null = null;
        if (sourceTrack) {
          const stmtFrom = sourceTrack.offsets[idx] ?? 0;
          errorDiag = parseSqlErrorDiagnostic(lastError, sql, stmtFrom, sourceTrack.docLength);
          if (errorDiag && !errorDiagnosticByTab[sourceTrack.tabId]) {
            errorDiagnosticByTab[sourceTrack.tabId] = errorDiag;
          }
          item.errorSourceTabId = sourceTrack.tabId;
          item.errorFrom = errorDiag?.from ?? stmtFrom;
          item.errorTo = errorDiag?.to ?? stmtFrom;
        }
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: effectiveDb || undefined,
          level: 'error',
          durationMs: summary.durationMs,
          summary: `SQL 执行失败 (${summary.durationMs} ms)`,
          detail: lastError,
          sourceTabId: sourceTrack?.tabId,
          errorFrom: errorDiag?.from,
          errorTo: errorDiag?.to,
        });
      }
      newTabs.push(item);
      if (!summary.success && firstFailedTabId === null) {
        firstFailedTabId = item.id;
        firstFailedIndex = idx;
      }
      if (!summary.success && stopScriptOnError.value && idx < statements.length - 1) {
        skippedCount = statements.slice(idx + 1).filter((s) => s.trim()).length;
        if (skippedCount > 0) {
          pushProjectLog({
            projectId: targetProjectId,
            profileId: profile.id,
            profileName: profile.name,
            dbName: effectiveDb || undefined,
            level: 'warn',
            summary: `第 ${idx + 1} 条执行失败，已停止执行，跳过后续 ${skippedCount} 条`,
            detail: '可在状态栏关闭「遇错停止」以继续执行后续语句',
          });
          break;
        }
      }
    }

    if (newTabs.length > 0) {
      resultTabs.value = mergeResultTabsWithPins(newTabs);
      resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
      const focusTab = newTabs.find((t) => t.id === firstFailedTabId) ?? newTabs[0];
      activeResultTabId.value = focusTab.id;
      openServiceTab('result');
    }

    if (lastError) {
      lastSqlErrorMessage.value = lastError;
      const where = statements.length > 1 && firstFailedIndex >= 0 ? `第 ${firstFailedIndex + 1} 条` : '';
      const skipNote = skippedCount > 0 ? `，已停止并跳过后续 ${skippedCount} 条` : '';
      setStatus(`执行异常${where ? `（${where}）` : ''}${skipNote}: ${lastError}`, true);
    } else {
      lastSqlErrorMessage.value = null;
      setStatus(
        `执行成功 · ${newTabs.length} 条${isRedis ? '命令' : '语句'} · ${totalRowsAll} 行 · ${totalMsAll} ms (${profile.name})`,
      );
      if (
        dbName &&
        statements.some((s) =>
          /^(create|drop|alter|rename|truncate|del|unlink|flushdb|flushall)\b/i.test(s.trim()),
        )
      ) {
        void loadTablesForDb(profile, dbName);
      }
    }
    void refreshHistory();
  } catch (err) {
    const msg = String(err);
    const parsedPacer = parsePacerError(msg);
    if (parsedPacer.kind === 'approval') {
      openPacerTicketSubmit({
        profileId: profile.id,
        dbName,
        sqlText: statements.join(';\n'),
        interceptNotice: parsedPacer.message,
      });
      setStatus('写操作已自动转入 Pacer SQL 审批工单流程');
      return;
    }
    if (parsedPacer.kind === 'auth') {
      stopPacerPoller();
      if (pacerSession.value) {
        pacerSession.value = { ...pacerSession.value, connected: false, expired: true, user: null };
      }
      openPacerServerModal(parsedPacer.message);
      setStatus(`Pacer 登录会话已失效，请重新登录: ${parsedPacer.message}`, true);
      return;
    }
    if (looksLikeConnectionFailure(msg)) {
      setConnHealth(profile.id, 'error', msg);
    }
    pushProjectLog({
      projectId: targetProjectId,
      profileId: profile.id,
      profileName: profile.name,
      dbName: dbName || undefined,
      level: 'error',
      summary: 'SQL 执行异常',
      detail: msg,
    });
    const failedTabId = `res-err-${Date.now()}`;
    const failedItem: ResultTabItem = {
      id: failedTabId,
      title: label,
      sql: statements.join(';\n'),
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey,
      dbName,
      readOnly: true,
      sourceTable: null,
      availableTables: [],
      primaryKeys: [],
      columns: markRaw([]),
      rows: markRaw([]),
      summary: {
        success: false,
        database: dbName || '',
        totalRows: 0,
        affectedRows: null,
        isDmlOrDdl: false,
        durationMs: queryElapsedMs.value,
        maskedColumns: {},
        errorMessage: msg,
      },
      errorSourceTabId: sourceTrack?.tabId,
      errorFrom: sourceTrack?.offsets[0],
      errorTo: sourceTrack?.offsets[0],
    };
    resultTabs.value = mergeResultTabsWithPins([...newTabs, failedItem]);
    resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
    activeResultTabId.value = failedTabId;
    openServiceTab('result');
    setStatus(`执行 SQL 出错: ${msg}`, true);
  } finally {
    if (trackTabId && executingQueryByTab[trackTabId] === queryId) {
      delete executingQueryByTab[trackTabId];
    }
    activeRunningBatchCount.value = Math.max(0, activeRunningBatchCount.value - 1);
    if (activeRunningBatchCount.value === 0) {
      stopQueryTimer();
      queryExecuting.value = false;
      busy.value = false;
    }
    void refreshActiveConnections();
    if (!isRedis) {
      void refreshTransactionStatus(profile.id);
    }
  }
}

async function handleServerQueryPage(
  tab: ResultTabItem,
  opts: { where: string; orderBy: string; pageIndex: number; pageSize: number },
) {
  if (!tab.sourceTable) return;
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof) {
    setStatus('该结果集关联的数据源已不存在', true);
    return;
  }
  const sql = buildTablePageQuerySql({
    dbName: tab.dbName,
    tableName: tab.sourceTable,
    engineKey: tab.engineKey,
    whereClause: opts.where,
    orderByClause: opts.orderBy,
    limit: opts.pageSize,
    offset: opts.pageIndex * opts.pageSize,
  });
  busy.value = true;
  queryExecuting.value = true;
  const queryId = startQueryTimer();
  openServiceTab('result');
  try {
    const rawCols: string[] = [];
    const rawRows: Record<string, unknown>[] = [];
    const summary = await executeSql(
      prof.id,
      tab.dbName || null,
      sql,
      opts.pageSize,
      (chunk) => {
        if (rawCols.length === 0 && chunk.columns.length > 0) {
          rawCols.push(...chunk.columns);
        }
        if (chunk.rows.length > 0) {
          rawRows.push(...chunk.rows);
        }
      },
      queryId,
      queryTimeoutSec.value > 0 ? queryTimeoutSec.value : undefined,
    );
    const target = resultTabs.value.find((r) => r.id === tab.id) ?? tab;
    if (summary.success) {
      if (rawCols.length > 0) {
        target.columns = markRaw(rawCols);
      }
      target.rows = markRaw(rawRows);
      target.summary = summary;
      target.sql = `${sql};`;
      if ((target.serverWhere ?? '') !== opts.where) {
        target.totalRowCount = null;
      }
      target.serverWhere = opts.where;
      target.serverOrderBy = opts.orderBy;
      target.pageIndex = opts.pageIndex;
      target.pageSize = opts.pageSize;
      setStatus(
        `分页筛选完成 · 第 ${opts.pageIndex + 1} 页 · ${rawRows.length} 行 · ${summary.durationMs} ms`,
      );
    } else {
      setStatus(`服务端筛选失败: ${summary.errorMessage || '未知错误'}`, true);
    }
  } catch (err) {
    setStatus(`服务端分页查询异常: ${String(err)}`, true);
  } finally {
    stopQueryTimer();
    queryExecuting.value = false;
    busy.value = false;
  }
}

async function handleServerCountRows(tab: ResultTabItem) {
  if (!tab.sourceTable) return;
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof) return;
  const countSql = buildTableCountQuerySql({
    dbName: tab.dbName,
    tableName: tab.sourceTable,
    engineKey: tab.engineKey,
    whereClause: tab.serverWhere,
  });
  busy.value = true;
  openServiceTab('result');
  try {
    const rows: Record<string, unknown>[] = [];
    const summary = await executeSql(prof.id, tab.dbName || null, countSql, 5, (chunk) => {
      if (chunk.rows.length > 0) rows.push(...chunk.rows);
    });
    if (summary.success && rows.length > 0) {
      const firstVal = Object.values(rows[0])[0];
      const countNum = Number(firstVal ?? 0);
      const target = resultTabs.value.find((r) => r.id === tab.id) ?? tab;
      target.totalRowCount = Number.isFinite(countNum) ? countNum : 0;
      setStatus(`表 ${tab.sourceTable} 匹配总行数: ${target.totalRowCount.toLocaleString()} 条`);
    } else if (!summary.success) {
      setStatus(`统计总行数失败: ${summary.errorMessage || '未知错误'}`, true);
    }
  } catch (err) {
    setStatus(`统计总行数出错: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleJumpForeignKey(tab: ResultTabItem, fk: ForeignKeyMeta, cellValue: unknown) {
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof) {
    setStatus('未找到当前结果集的数据源', true);
    return;
  }
  const whereClause = `${quoteIdentifier(fk.referencedColumn, tab.engineKey)} = ${formatSqlLiteral(cellValue)}`;
  const sql = `${buildTablePageQuerySql({
    dbName: tab.dbName,
    tableName: fk.referencedTable,
    engineKey: tab.engineKey,
    whereClause,
    limit: 100,
    offset: 0,
  })};`;
  await executeStatementsBatch(
    [sql],
    `${fk.referencedTable} ← ${fk.columnName}`,
    prof,
    tab.dbName,
    fk.referencedTable,
  );
}

async function handleToggleTransactionMode() {
  const prof = activeProfile.value;
  if (!prof || isRedisProfile(prof)) return;
  const nextManual = !activeTxStatus.value.manualMode;
  const sid = getEffectiveSessionId(activeTab.value?.id);
  busy.value = true;
  try {
    const st = await setTransactionMode(prof.id, nextManual, sid);
    txStatusBySession[getTxStatusKey(prof.id, sid)] = st;
    if (!sid) txStatusByProfile[prof.id] = st;
    syncTxHoldClock(prof.id, st);
    setStatus(
      nextManual
        ? `已为「${prof.name}」${sid ? '当前独立控制台会话' : ''}开启手动事务模式 (Manual Tx)`
        : `已为「${prof.name}」${sid ? '当前独立控制台会话' : ''}恢复自动提交模式 (Auto-Commit)`,
    );
  } catch (err) {
    setStatus(`切换事务模式失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleCommitTransaction() {
  const prof = activeProfile.value;
  if (!prof || isRedisProfile(prof)) return;
  const sid = getEffectiveSessionId(activeTab.value?.id);
  busy.value = true;
  try {
    const st = await commitTransaction(prof.id, sid);
    txStatusBySession[getTxStatusKey(prof.id, sid)] = st;
    if (!sid) txStatusByProfile[prof.id] = st;
    syncTxHoldClock(prof.id, st);
    setStatus(`事务已提交 (COMMIT) · ${prof.name}`);
    pushProjectLog({
      projectId: prof.projectId || activeProjectId.value,
      profileId: prof.id,
      profileName: prof.name,
      level: 'success',
      summary: '手动事务已 COMMIT 提交',
    });
  } catch (err) {
    setStatus(`COMMIT 失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleRollbackTransaction() {
  const prof = activeProfile.value;
  if (!prof || isRedisProfile(prof)) return;
  const sid = getEffectiveSessionId(activeTab.value?.id);
  busy.value = true;
  try {
    const st = await rollbackTransaction(prof.id, sid);
    txStatusBySession[getTxStatusKey(prof.id, sid)] = st;
    if (!sid) txStatusByProfile[prof.id] = st;
    syncTxHoldClock(prof.id, st);
    setStatus(`事务已回滚 (ROLLBACK) · ${prof.name}`);
    pushProjectLog({
      projectId: prof.projectId || activeProjectId.value,
      profileId: prof.id,
      profileName: prof.name,
      level: 'warn',
      summary: '手动事务已 ROLLBACK 回滚',
    });
  } catch (err) {
    setStatus(`ROLLBACK 失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

function toggleSplitEditor() {
  if (splitTabId.value) {
    splitTabId.value = null;
    return;
  }
  if (!activeTab.value) {
    setStatus('请先打开至少 1 个编辑器标签页再开启分屏', true);
    return;
  }
  const other = tabs.value.find((t) => t.id !== activeTab.value?.id);
  splitTabId.value = other?.id ?? activeTab.value.id;
}

function handleOpenCommercialTool(
  kind: CommercialModalKind,
  profile?: ConnectionProfile,
  dbName?: string,
  tableName?: string,
) {
  const prof = profile ?? activeProfile.value;
  if (prof) syncActiveProjectForProfile(prof);
  commercialProfileId.value = prof?.id ?? '';
  commercialDbName.value = dbName ?? activeTab.value?.dbName ?? selectedDbName.value ?? '';
  commercialTableName.value = tableName ?? inspectedTable.value?.tableName ?? '';
  commercialModalKind.value = kind;
}

function handleSendCommercialSqlToEditor(sql: string, profileId?: string, dbName?: string) {
  commercialModalKind.value = 'none';
  handleSendToolSqlToEditor(sql, profileId, dbName);
}

async function handleRunCommercialStatements(
  statements: string[],
  label: string,
  profileId: string,
  dbName: string,
  refreshDb = false,
) {
  commercialModalKind.value = 'none';
  const prof = connections.value.find((c) => c.id === profileId);
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await runStatementsWithGuard(statements, label, prof, dbName, true);
  if (refreshDb && dbName) {
    await loadTablesForDb(prof, dbName);
  }
}

function handleInspectRoutine(profile: ConnectionProfile, dbName: string, routine: RoutineMeta) {
  const header = `-- ${routine.kind}: ${dbName}.${routine.name}${routine.returnType ? ` -> ${routine.returnType}` : ''}${routine.comment ? `\n-- ${routine.comment}` : ''}\n`;
  ddlTitle.value = `${profile.name} · ${dbName}.${routine.name} (${routine.kind})`;
  ddlText.value = routine.definition?.trim()
    ? `${header}\n${routine.definition}`
    : `${header}\n-- 当前数据库驱动未返回例程源码正文。`;
  openServiceTab('ddl');
}

async function handleResolveTableKeys(tab: ResultTabItem, tableName: string) {
  const cleanName = tableName.trim();
  if (!cleanName || !tab.dbName) return;
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof || isRedisProfile(prof)) return;
  try {
    const tablesMeta = await ensureDbTablesMeta(prof, tab.dbName).catch(() => [] as TableMeta[]);
    const keyMeta = await resolveTableKeyMetadata(prof, tab.dbName, cleanName, tablesMeta);
    const target = resultTabs.value.find((r) => r.id === tab.id) ?? tab;
    target.primaryKeys = keyMeta.primaryKeys;
    target.uniqueKeys = keyMeta.uniqueKeys;
    if (keyMeta.columns.length > 0) {
      target.columnMeta = markRaw(keyMeta.columns);
    }
  } catch {
    // non-fatal metadata lookup
  }
}

function handlePreviewGridMutations(payload: GridMutationPreviewPayload) {
  const profile = connections.value.find((c) => c.id === payload.profileId);
  if (profile && isPacerManagedProfile(profile)) {
    openPacerTicketSubmit({
      profileId: profile.id,
      dbName: payload.dbName,
      sqlText: payload.plan.statements.join(';\n'),
      reason: `表 ${payload.tableName} 数据变更`,
      interceptNotice:
        '当前结果集来自 Pacer 平台托管数据源，表格编辑生成的 DML 已自动填入审批工单，请确认后提交审核。',
    });
    return;
  }
  gridSqlContext.value = payload;
  activeModal.value = 'grid-sql';
}

async function runGridSqlExecution(
  payload: GridMutationPreviewPayload,
  editedSql: string,
  opts?: {
    closeModal?: boolean;
    inPlaceCell?: { origIdx: number; col: string; newVal: unknown };
    onDone?: (ok: boolean, errorMessage?: string) => void;
  },
) {
  const profile = connections.value.find((c) => c.id === payload.profileId);
  if (!profile) {
    const msg = '未找到对应的目标数据源';
    setStatus(msg, true);
    opts?.onDone?.(false, msg);
    return;
  }
  if (isPacerManagedProfile(profile)) {
    if (opts?.closeModal) {
      activeModal.value = 'none';
    }
    openPacerTicketSubmit({
      profileId: profile.id,
      dbName: payload.dbName,
      sqlText: editedSql,
      reason: `表 ${payload.tableName} 数据修改`,
      interceptNotice:
        '该数据源由 Pacer 平台安全托管，表格数据变更已自动转入审批工单流程。',
    });
    opts?.onDone?.(false, '已转入 Pacer 审批工单');
    return;
  }
  if (opts?.closeModal) {
    activeModal.value = 'none';
  }
  busy.value = true;
  const targetProjectId = profile.projectId || activeProjectId.value;
  const timeoutLimit = queryTimeoutSec.value > 0 ? queryTimeoutSec.value : undefined;
  let totalAffected = 0;
  let failedErr: string | null = null;

  try {
    const analysis = await analyzeSql(editedSql, profile.dbType);
    const stmts =
      analysis.statements.length > 0
        ? analysis.statements.map((s) => s.sql.trim()).filter(Boolean)
        : editedSql
            .split(';')
            .map((s) => s.trim())
            .filter(Boolean);

    if (stmts.length === 0) {
      failedErr = '没有可执行的数据修改 SQL 语句';
      setStatus(failedErr, true);
      opts?.onDone?.(false, failedErr);
      return;
    }

    // Reject modifying database views before touching the database
    if (!isRedisProfile(profile) && payload.dbName) {
      const payloadMeta = await findTableMetaInDb(profile, payload.dbName, payload.tableName);
      if (payloadMeta && isViewTableType(payloadMeta.tableType)) {
        const msg = `「${payloadMeta.name}」是数据库视图（${payloadMeta.tableType || 'VIEW'}），不能修改数据！`;
        setStatus(msg, true);
        showToast(msg, 'warn');
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: payload.dbName,
          level: 'error',
          summary: '已阻止修改视图',
          detail: msg,
        });
        opts?.onDone?.(false, msg);
        return;
      }
      for (const stmt of stmts) {
        const dmlTarget = extractDmlTargetTable(stmt);
        if (!dmlTarget) continue;
        const targetDb = dmlTarget.db || payload.dbName;
        const stmtMeta = await findTableMetaInDb(profile, targetDb, dmlTarget.table);
        if (stmtMeta && isViewTableType(stmtMeta.tableType)) {
          const msg = `「${stmtMeta.name}」是数据库视图（${stmtMeta.tableType || 'VIEW'}），不能修改数据！`;
          setStatus(msg, true);
          showToast(msg, 'warn');
          pushProjectLog({
            projectId: targetProjectId,
            profileId: profile.id,
            profileName: profile.name,
            dbName: targetDb,
            level: 'error',
            summary: '已阻止修改视图',
            detail: `${msg}\n${stmt}`,
          });
          opts?.onDone?.(false, msg);
          return;
        }
      }
    }

    for (const stmt of stmts) {
      pushProjectLog({
        projectId: targetProjectId,
        profileId: profile.id,
        profileName: profile.name,
        dbName: payload.dbName || undefined,
        level: 'sql',
        summary: `结果集修改提交 (${payload.tableName})`,
        detail: stmt,
      });

      const summary = await executeSql(
        profile.id,
        payload.dbName || null,
        stmt,
        null,
        () => {},
        undefined,
        timeoutLimit,
      );
      if (summary.success) {
        totalAffected += summary.affectedRows ?? 0;
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: payload.dbName || undefined,
          level: 'success',
          durationMs: summary.durationMs,
          summary: `修改成功，影响 ${summary.affectedRows ?? 0} 行 (${summary.durationMs} ms)`,
        });
      } else {
        const rawErr = summary.errorMessage ?? '修改提交失败';
        const friendlyViewErr = formatViewMutationError(rawErr, payload.tableName);
        failedErr = friendlyViewErr ?? rawErr;
        if (friendlyViewErr) {
          showToast(friendlyViewErr, 'warn');
        }
        pushProjectLog({
          projectId: targetProjectId,
          profileId: profile.id,
          profileName: profile.name,
          dbName: payload.dbName || undefined,
          level: 'error',
          summary: '结果集修改提交失败',
          detail: failedErr,
        });
        break;
      }
    }

    if (failedErr) {
      showToast(`数据修改失败: ${failedErr}`, 'error');
      setStatus(`数据修改失败: ${failedErr}`, true);
      opts?.onDone?.(false, failedErr);
    } else {
      const targetTab = resultTabs.value.find((r) => r.id === payload.resultTabId);
      if (opts?.inPlaceCell && targetTab) {
        const { origIdx, col, newVal } = opts.inPlaceCell;
        const existingRow = targetTab.rows[origIdx];
        if (existingRow) {
          const nextRows = [...targetTab.rows];
          nextRows[origIdx] = { ...existingRow, [col]: newVal };
          targetTab.rows = markRaw(nextRows);
        }
        setStatus(`单元格 [${col}] 已生成并执行 SQL（影响 ${totalAffected} 行）`);
      } else {
        resultGridRef.value?.clearDraft(payload.resultTabId);
        setStatus(`数据修改成功 · 共执行 ${stmts.length} 条 SQL，影响 ${totalAffected} 行`);

        if (targetTab) {
          const refreshedCols: string[] = [];
          const refreshedRows: Record<string, unknown>[] = [];
          const summary = await executeSql(
            profile.id,
            targetTab.dbName || null,
            targetTab.sql,
            maxRowsLimit.value,
            (chunk) => {
              if (refreshedCols.length === 0 && chunk.columns.length > 0) {
                refreshedCols.push(...chunk.columns);
              }
              if (chunk.rows.length > 0) {
                refreshedRows.push(...chunk.rows);
              }
            },
            undefined,
            timeoutLimit,
            true,
          );
          targetTab.columns = markRaw(refreshedCols.length > 0 ? refreshedCols : targetTab.columns);
          targetTab.rows = markRaw(refreshedRows);
          targetTab.summary = summary;
          openServiceTab('result');
        }
      }
      recordNonProdDirectChangeInBackground(
        profile,
        payload.dbName || '',
        stmts.join(';\n'),
        totalAffected,
        0,
        false,
      );
      void refreshHistory();
      opts?.onDone?.(true);
    }
  } catch (err) {
    const msg = String(err);
    pushProjectLog({
      projectId: targetProjectId,
      profileId: profile.id,
      profileName: profile.name,
      dbName: payload.dbName || undefined,
      level: 'error',
      summary: '结果集修改提交异常',
      detail: msg,
    });
    showToast(`数据修改异常: ${msg}`, 'error');
    setStatus(`数据修改异常: ${msg}`, true);
    opts?.onDone?.(false, msg);
  } finally {
    busy.value = false;
  }
}

async function handleExecuteGridSql(payload: GridMutationPreviewPayload, editedSql: string) {
  await runGridSqlExecution(payload, editedSql, { closeModal: true });
}

async function handleExecuteGridSqlDirect(
  payload: GridMutationPreviewPayload,
  sql: string,
  opts?: {
    inPlaceCell?: { origIdx: number; col: string; newVal: unknown };
    onDone?: (ok: boolean, errorMessage?: string) => void;
  },
) {
  await runGridSqlExecution(payload, sql, opts);
}

async function handleRerunResultTab(tab: ResultTabItem, silent = false) {
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof) {
    setStatus('该结果集关联的数据源已不存在', true);
    return;
  }
  if (!silent) {
    await executeStatementsBatch(
      [tab.sql],
      tab.title,
      prof,
      tab.dbName,
      tab.sourceTable ?? undefined,
    );
    return;
  }
  if (queryExecuting.value) return;
  try {
    const rawCols: string[] = [];
    const rawRows: Record<string, unknown>[] = [];
    const summary = await executeSql(
      prof.id,
      tab.dbName || null,
      tab.sql,
      tab.pageSize || maxRowsLimit.value,
      (chunk) => {
        if (rawCols.length === 0 && chunk.columns.length > 0) {
          rawCols.push(...chunk.columns);
        }
        if (chunk.rows.length > 0) {
          rawRows.push(...chunk.rows);
        }
      },
      undefined,
      queryTimeoutSec.value > 0 ? queryTimeoutSec.value : undefined,
      true,
    );
    const target = resultTabs.value.find((r) => r.id === tab.id);
    if (target && summary.success) {
      if (rawCols.length > 0) target.columns = markRaw(rawCols);
      target.rows = markRaw(rawRows);
      target.summary = summary;
    }
  } catch {
    // Watch Query silent background refresh keeps current UI undisturbed on transient errors
  }
}

async function handleRunConsoleQuickSql(sql: string) {
  const prof = activeProfile.value;
  if (!prof) {
    const msg = '请先在顶部工具栏选择一个目标数据源';
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  await runStatementsWithGuard(
    [sql],
    '控制台快捷执行',
    prof,
    activeTab.value?.dbName || selectedDbName.value,
  );
}

async function resolveActiveSqlForExplain(): Promise<string> {
  const tab = activeTab.value;
  if (!tab) return '';
  let sql = tab.cursor.selectedText.trim();
  if (!sql && tab.fileKind === 'markdown') {
    sql = findEnclosingMarkdownBlock(tab.cursor.line)?.sql ?? '';
  }
  if (!sql) {
    if (isRedisProfile(activeProfile.value)) {
      sql = extractRedisCommandAtLine(tab.content, tab.cursor.line) ?? tab.content;
    } else {
      sql = (await extractStatementAtCursor(tab.content, tab.cursor.cursorOffset)) ?? tab.content;
    }
  }
  return sql.trim();
}

async function runExplainActive() {
  const sql = await resolveActiveSqlForExplain();
  await runExplainSql(sql);
}

async function handleGenerateExplainPlan(
  mode: ExplainPlanMode = 'standard',
  target: 'new-console' | 'insert-editor' | 'run' | 'copy' = 'new-console',
) {
  openMenu.value = null;
  const rawSql = await resolveActiveSqlForExplain();
  if (!rawSql) {
    setStatus('当前编辑器没有可生成执行计划的语句', true);
    return;
  }

  const plan = buildExplainPlanSql(rawSql, activeEngineKey.value, mode);
  const profId = activeTab.value?.profileId || selectedProfileId.value || undefined;
  const dbName = activeTab.value?.dbName || selectedDbName.value || undefined;

  if (target === 'copy') {
    try {
      await navigator.clipboard.writeText(plan.fullScript);
      setStatus(`已复制 ${plan.dialectLabel} 执行计划 SQL (${plan.modeLabel})`);
    } catch (err) {
      setStatus(`复制执行计划 SQL 失败: ${String(err)}`, true);
    }
    return;
  }

  if (target === 'insert-editor') {
    const tab = activeTab.value;
    if (!tab || tab.readOnly || tab.fileKind === 'markdown') {
      createNewConsoleTab(plan.fullScript, profId, dbName);
      setStatus(
        `${tab?.fileKind === 'markdown' ? 'Markdown 文档' : '当前只读页签'}已改为在新控制台生成 ${plan.dialectLabel} 执行计划 (${plan.modeLabel})`,
      );
      return;
    }
    const base = tab.content.trimEnd();
    const nextDoc = base ? `${base}\n\n${plan.fullScript}` : plan.fullScript;
    updateTabContent(nextDoc);
    setStatus(`已在当前编辑器末尾插入 ${plan.dialectLabel} 执行计划 SQL (${plan.modeLabel})`);
    return;
  }

  if (target === 'run') {
    const prof = activeProfile.value;
    if (!prof || !plan.canRunDirectly) {
      createNewConsoleTab(plan.fullScript, profId, dbName);
      setStatus(
        `${plan.dialectLabel} 当前为语法方言生成模式（未绑定直连驱动），已在新控制台生成 ${plan.modeLabel}`,
      );
      return;
    }
    if (isRedisProfile(prof)) {
      if (plan.mode === 'verbose') {
        await executeStatementsBatch(['INFO'], 'Redis INFO', prof, dbName || 'db0');
      } else {
        await runExplainSql(rawSql, 'Redis · Key 诊断');
      }
      return;
    }
    if (plan.executesQuery && (prof.env === 'PROD' || isWriteOrDdlStatement(rawSql))) {
      createNewConsoleTab(plan.fullScript, profId, dbName);
      setStatus(
        `安全保护：${plan.modeLabel} 会实际运行语句（当前为 PROD 生产库或写操作），已在新控制台生成，请人工确认后再执行`,
      );
      return;
    }
    await runExplainSql(plan.sql, `${plan.dialectLabel} · ${plan.modeLabel}`);
    return;
  }

  createNewConsoleTab(plan.fullScript, profId, dbName);
  setStatus(
    `已按 ${plan.dialectLabel} 方言生成执行计划 (${plan.modeLabel})，按 ${keymap.getDisplay('runCurrent')} 可执行查看`,
  );
}

async function runExplainSql(sql: string, customTitle?: string) {
  const prof = activeProfile.value;
  const cleaned = sql.trim().replace(/;+\s*$/, '');
  if (!prof || !cleaned) {
    setStatus('请先选择数据源并提供有效 SQL 以查看执行计划', true);
    return;
  }
  busy.value = true;
  openServiceTab('result');
  try {
    const dbName = activeTab.value?.dbName || selectedDbName.value || 'main';
    const res = await explainSql(prof.id, dbName, cleaned);
    const tabId = `explain-${Date.now()}`;
    const item: ResultTabItem = {
      id: tabId,
      title: `${customTitle || 'EXPLAIN'} (${res.durationMs}ms)`,
      sql: cleaned,
      profileId: prof.id,
      profileName: prof.name,
      profileEnv: prof.env,
      engineKey: engineKeyOf(prof),
      dbName,
      readOnly: true,
      sourceTable: null,
      availableTables: [],
      primaryKeys: [],
      columns: res.columns,
      rows: res.rows,
      summary: {
        success: res.success,
        database: dbName,
        totalRows: res.rows.length,
        affectedRows: null,
        isDmlOrDdl: false,
        durationMs: res.durationMs,
        maskedColumns: {},
        errorMessage: res.errorMessage ?? null,
      },
    };
    resultTabs.value = mergeResultTabsWithPins([item]);
    resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
    activeResultTabId.value = tabId;
    openServiceTab('result');
    pushProjectLog({
      projectId: prof.projectId,
      profileId: prof.id,
      profileName: prof.name,
      dbName,
      level: res.success ? 'success' : 'error',
      durationMs: res.durationMs,
      summary: res.success
        ? `${customTitle || 'EXPLAIN'} 完成 (${res.rows.length} steps, ${res.durationMs} ms)`
        : `${customTitle || 'EXPLAIN'} 执行失败`,
      detail: res.success ? cleaned : (res.errorMessage ?? undefined),
    });
    setStatus(res.success ? `执行计划生成成功 (${res.durationMs}ms)` : `EXPLAIN 失败: ${res.errorMessage}`, !res.success);
  } catch (err) {
    const msg = String(err);
    const dbName = activeTab.value?.dbName || selectedDbName.value || 'main';
    const failedTabId = `explain-err-${Date.now()}`;
    const failedItem: ResultTabItem = {
      id: failedTabId,
      title: `${customTitle || 'EXPLAIN'} (失败)`,
      sql: cleaned,
      profileId: prof.id,
      profileName: prof.name,
      profileEnv: prof.env,
      engineKey: engineKeyOf(prof),
      dbName,
      readOnly: true,
      sourceTable: null,
      availableTables: [],
      primaryKeys: [],
      columns: markRaw([]),
      rows: markRaw([]),
      summary: {
        success: false,
        database: dbName,
        totalRows: 0,
        affectedRows: null,
        isDmlOrDdl: false,
        durationMs: 0,
        maskedColumns: {},
        errorMessage: msg,
      },
    };
    resultTabs.value = mergeResultTabsWithPins([failedItem]);
    resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
    activeResultTabId.value = failedTabId;
    openServiceTab('result');
    pushProjectLog({
      projectId: prof.projectId,
      profileId: prof.id,
      profileName: prof.name,
      level: 'error',
      summary: 'EXPLAIN 执行异常',
      detail: msg,
    });
    setStatus(`EXPLAIN 出错: ${msg}`, true);
  } finally {
    busy.value = false;
  }
}

async function formatActiveSql() {
  const tab = activeTab.value;
  if (!tab || tab.readOnly) return;
  const styleProfile = loadSqlFormatterProfile();
  const selected = tab.cursor.selectedText;
  // Selection present → format only the selected SQL (works in .sql, consoles and .md SQL blocks)
  if (selected.trim()) {
    try {
      const formatted = formatSqlWithProfile(selected, styleProfile);
      const keepTrailingNewline = /\n\s*$/.test(selected) && !/\n$/.test(formatted);
      editorRef.value?.replaceSelection(keepTrailingNewline ? `${formatted}\n` : formatted);
      setStatus(`已按「${styleProfile.presetName}」格式化选中的 SQL（Ctrl+Z 可撤销）`);
    } catch (err) {
      setStatus(`SQL 格式化失败: ${String(err)}`, true);
    }
    return;
  }
  if (tab.fileKind === 'markdown') {
    setStatus('Markdown 文档请先选中要格式化的 SQL 片段，或在控制台打开单个 SQL 块后格式化');
    return;
  }
  try {
    const formatted = formatSqlWithProfile(tab.content, styleProfile);
    updateTabContent(formatted);
    setStatus(`已按「${styleProfile.presetName}」完成全文 SQL 格式化`);
  } catch (err) {
    setStatus(`SQL 格式化失败: ${String(err)}`, true);
  }
}

// ==================== SQL Formatting Helpers, History & SQL-to-Doc Archive (Extracted Composable) ====================
const {
  handleConvertSelectionToIn,
  handleTransformSqlCase,
  handleMinifyActiveSql,
  handleCopySqlAsCode,
  refreshHistory,
  mergeResultTabsWithPins,
  togglePinResultTab,
  closeOtherResultTabs,
  closeResultTab,
  loadHistorySqlIntoEditor,
  handleToggleHistoryPin,
  handleDeleteHistoryEntry,
  handleRerunHistorySql,
  openDocCandidates,
  workspaceDocCandidates,
  handleArchiveHistorySql,
  handleArchiveEditorSql,
  handleConfirmArchiveSqlToDoc,
} = useSqlArchiveAndHistory({
  tabs,
  activeTab,
  activeTabId,
  activeProfile,
  activeProjectId,
  projects,
  connections,
  selectedDbName,
  editorCollapsed,
  editorRef,
  resultGridRef,
  resultTabs,
  activeResultTabId,
  historyEntries,
  workspaceEntries,
  fileTreeChildren,
  mountedDir,
  recentArchiveDocs,
  sqlToDocVisible,
  sqlToDocContext,
  sqlToDocSaving,
  sqlToDocError,
  sqlToDocNeedsReauth,
  updateTabContent: (content) => updateTabContent(content),
  setEditorCollapsed: (collapsed) => setEditorCollapsed(collapsed),
  setStatus: (msg, isErr) => setStatus(msg, isErr),
  copyText: (text) => copyText(text),
  createNewConsoleTab: (sql, pid, db) => createNewConsoleTab(sql, pid, db),
  isRedisProfile: (prof) => isRedisProfile(prof),
  runStatementsWithGuard: (stmts, title, prof, db) => runStatementsWithGuard(stmts, title, prof, db),
  openLocalFileByPath: (fp) => openLocalFileByPath(fp),
  recordRecentFile: (fp) => recordRecentFile(fp),
  loadDirectory: (dir) => loadDirectory(dir),
});

function handleActivateSqlConsoleTab(tabId: string) {
  workspaceTabs.activateSqlConsole();
  activeTabId.value = tabId;
  if (editorCollapsed.value) setEditorCollapsed(false);
}

function handleActivateStudioDockedTab(studioTabId: string) {
  workspaceTabs.selectStudioTab(studioTabId);
  if (editorCollapsed.value) setEditorCollapsed(false);
}

function handleRunSplitStatement(p: { tabId: string; sql: string; from?: number; to?: number }) {
  const target = tabs.value.find((t) => t.id === p.tabId);
  if (target) {
    void handleRunGutterStatement(target, {
      sql: p.sql,
      from: p.from ?? 0,
      to: p.to ?? p.sql.length,
    });
  }
}

function handleBackupRestored(pid: string, db: string) {
  const prof = connections.value.find((c) => c.id === pid);
  if (prof && db) void loadTablesForDb(prof, db);
}

// ==================== File, Markdown & Snippets Operations (Extracted Composable) ====================
const {
  bumpConsoleCounter,
  createNewConsoleTab,
  cleanupTabMaps,
  pushClosedTabs,
  closeEditorTab,
  confirmUnsavedSaveClose,
  confirmUnsavedDiscardClose,
  closeOtherTabs,
  closeAllTabs,
  closeTabsToLeft,
  closeTabsToRight,
  closeUnmodifiedTabs,
  tabCtxMenu,
  tabCtxTab,
  tabCtxIndex,
  openTabContextMenu,
  reopenLastClosedTab,
  switchAdjacentTab,
  recordRecentFile,
  openFileDtoInTab,
  replaceRecentFileEntry,
  reauthorizeAndOpenFile,
  openFileFromDialog,
  openLocalFileByPath,
  openDemoMarkdownHandbook,
  saveActiveTab,
  handleReloadEncoding,
  handleConvertEncoding,
  toggleLineEndingQuick,
  mountFolderDialog,
  reauthorizeAndMountDir,
  loadDirectory,
  toggleRootDirExpanded,
  closeMountedDir,
  toggleShowRecentFiles,
  removeRecentFile,
  clearRecentFiles,
  toggleFileDir,
  refreshDirectoryInTree,
  upsertProjectInList,
  handleBindProjectFolder,
  handleInitProjectScriptsDir,
  handleUnbindProjectFolder,
  handleSwitchToProjectFolder,
  handleCreateWorkspaceFile,
  handleCreateWorkspaceDir,
  handleRenameWorkspaceEntry,
  handleDuplicateWorkspaceFile,
  handleDeleteWorkspaceEntry,
  collapseAllFileDirs,
  locateFileInTreeByPath,
  locateActiveFileInTree,
  handleRevealInExplorer,
  insertSnippetIntoEditor,
  openNewSnippetForm,
  openEditSnippetForm,
  saveSnippetDraftForm,
  handleExportCustomSnippets,
  handleImportCustomSnippets,
  saveCurrentAsSnippet,
  removeCustomSnippet,
} = useWorkspaceFileActions({
  t,
  getKeymapDisplay: (id) => keymap.getDisplay(id),
  tabs,
  activeTabId,
  activeTab,
  splitTabId,
  closedTabsStack,
  projects,
  activeProjectId,
  activeProject,
  connections,
  projectConnections,
  selectedProfileId,
  selectedDbName,
  editorCollapsed,
  isTabletViewport,
  isPhoneViewport,
  mobilePane,
  leftTool,
  rightTool,
  openMenu,
  busy,
  activeModal,
  pendingCloseTabId,
  unsavedContext,
  astAnalysis,
  redisWorkspaceMode,
  mountedDir,
  rootDirExpanded,
  workspaceEntries,
  fileTreeChildren,
  expandedFileDirs,
  recentFiles,
  showRecentFiles,
  workspaceInfo,
  consoleScratchPaths,
  lastSavedScratchContent,
  errorDiagnosticByTab,
  byteSizeTimers,
  sessionIsolationMode,
  txStatusBySession,
  searchPathBySession,
  customSnippets,
  showSnippetEditorForm,
  editingSnippetId,
  snippetDraftTitle,
  snippetDraftCategory,
  snippetDraftSql,
  createEmptyCursor,
  resolveValidProfileId,
  isRedisProfile,
  isTabDirty,
  getTxStatusKey,
  getFileDbBinding,
  saveFileDbBinding,
  applyTabDatabaseBinding,
  setEditorCollapsed,
  scheduleAstInspect,
  focusEditor: () => editorRef.value?.focus(),
  insertEditorText: (txt) => editorRef.value?.insertText(txt),
  openFilesPanel,
  scrollFileExplorerToPath: async (fp) => {
    await fileExplorerRef.value?.scrollToActiveFile(fp);
  },
  recordActiveTabHistorySnapshot: (tab, reason) => recordActiveTabHistorySnapshot(tab, reason === 'save' ? 'save' : reason === 'execute' ? 'run' : 'manual'),
  setStatus,
  showToast,
  copyText: (text: string) => copyText(text),
  onConsoleTabActivated: () => workspaceTabs.activateSqlConsole(),
});

// ==================== Search Everywhere (Ctrl+K) ====================

const searchItems = computed<SearchEverywhereItem[]>(() => {
  // Strictly lazy: skip building thousands of table/action entries when Search modal is closed.
  if (activeModal.value !== 'search') return [];
  const items: SearchEverywhereItem[] = buildAppSearchEverywhereBaseActions({
    t,
    filesDockSide: filesDockSide.value,
    dialectLabel: activeExplainMeta.value.dialectLabel,
    localeNativeName: getLocaleNativeName(locale.value),
    getShortcut: (id: string) => keymap.getDisplay(id as any),
  });

  const connById = new Map<string, ConnectionProfile>();
  for (const prof of connections.value) {
    connById.set(prof.id, prof);
    items.push({
      id: `conn-${prof.id}`,
      category: 'connection',
      label: prof.name,
      detail: `${prof.env} · ${prof.fingerprint.host ?? prof.fingerprint.database ?? ''}`,
      badge: '数据源',
      payload: prof,
    });
  }

  for (const [k, tables] of Object.entries(tablesByKey)) {
    const sepIdx = k.indexOf(':');
    if (sepIdx < 0) continue;
    const profileId = k.slice(0, sepIdx);
    const dbName = k.slice(sepIdx + 1);
    const prof = connById.get(profileId);
    if (!prof) continue;
    for (const tbl of tables) {
      items.push({
        id: `tbl-${k}-${tbl.name}`,
        category: 'table',
        label: tbl.name,
        detail: `${prof.name} / ${dbName}`,
        badge: '数据表',
        payload: { profile: prof, dbName, tableName: tbl.name },
      });
    }
  }

  for (const tab of tabs.value) {
    items.push({
      id: `tab-${tab.id}`,
      category: 'tab',
      label: tab.title,
      detail: tab.path ?? '查询控制台',
      badge: tab.fileKind.toUpperCase(),
      payload: tab.id,
    });
  }

  for (const blk of activeMdBlocks.value) {
    items.push({
      id: `mdblk-${blk.index}`,
      category: 'md-block',
      label: `SQL 块 #${blk.index + 1}${blk.title ? ` · ${blk.title}` : ''}`,
      detail: `第 ${blk.startLine}-${blk.endLine} 行 · ${blk.sql.slice(0, 60)}`,
      badge: 'Markdown SQL',
      payload: blk,
    });
  }

  return items;
});

async function handleSelectSearchItem(item: SearchEverywhereItem) {
  activeModal.value = 'none';
  if (item.category === 'action') {
    if (item.id === 'act-vector-graph-studio') openVectorGraphStudioFromWorkspace('vector');
    else if (item.id === 'act-cloud-tunnel') openCloudTunnelModal();
    else if (item.id === 'act-inline-ai-diff') openInlineAiDiffRewrite();
    else if (item.id === 'act-sql-notebook') openSqlNotebookFromWorkspace();
    else if (item.id === 'act-workspace-git') openWorkspaceGitFromWorkspace();
    else if (item.id === 'act-mpp-workbench') openMppLakeStreamFromWorkspace('mpp');
    else if (item.id === 'act-open-file') await openFileFromDialog();
    else if (item.id === 'act-open-folder') await mountFolderDialog();
    else if (item.id === 'act-demo-md') await openDemoMarkdownHandbook();
    else if (item.id === 'act-new-project') openProjectModal(null);
    else if (item.id === 'act-dock-files') toggleFilesDockSide();
    else if (item.id === 'act-locate-file') await locateActiveFileInTree();
    else if (item.id === 'act-new-conn') {
      editingProfile.value = null;
      activeModal.value = 'connection';
    } else if (item.id === 'act-open-datasources') openDataSourcesDialog(false);
    else if (item.id === 'act-local-drivers') openLocalDriversModal(null);
    else if (item.id === 'act-ai-mcp') openMcpServerModal();
    else if (item.id === 'act-test-all-conn') await handleTestAllConnections();
    else if (item.id === 'act-create-table') openCreateTableFromToolbar();
    else if (item.id === 'act-object-search') handleOpenObjectSearch();
    else if (item.id === 'act-schema-diff') handleOpenSchemaDiff();
    else if (item.id === 'act-data-diff') handleOpenCommercialTool('data-diff');
    else if (item.id === 'act-data-transfer') handleOpenCommercialTool('data-transfer');
    else if (item.id === 'act-data-dict') handleOpenCommercialTool('data-dict');
    else if (item.id === 'act-split-editor') toggleSplitEditor();
    else if (item.id === 'act-er-diagram') await handleOpenErDiagram();
    else if (item.id === 'act-server-monitor') handleOpenServerMonitor();
    else if (item.id === 'act-import') activeModal.value = 'import';
    else if (item.id === 'act-new-console') createNewConsoleTab('');
    else if (item.id === 'act-gen-explain') await handleGenerateExplainPlan('standard', 'new-console');
    else if (item.id === 'act-format') await formatActiveSql();
    else if (item.id === 'act-minify-sql') handleMinifyActiveSql();
    else if (item.id === 'act-copy-java-sql') await handleCopySqlAsCode('java');
    else if (item.id === 'act-theme-dark') applyTheme('dark');
    else if (item.id === 'act-theme-light') applyTheme('light');
    else if (item.id === 'act-theme-eyecare') applyTheme('eyecare');
    else if (item.id === 'act-lang') toggleLocale();
    else if (item.id === 'act-encoding') activeModal.value = 'encoding';
    else if (item.id === 'act-shortcuts') openShortcutsModal('keymap');
    else if (item.id === 'act-live-templates') openShortcutsModal('templates');
  } else if (item.category === 'connection' && item.payload) {
    const prof = item.payload as ConnectionProfile;
    await handleProfileSelectChange(prof.id);
    leftTool.value = 'database';
  } else if (item.category === 'table' && item.payload) {
    const p = item.payload as { profile: ConnectionProfile; dbName: string; tableName: string };
    await selectTableNode(p.profile, p.dbName, p.tableName);
    await handleQueryTop100(p.profile, p.dbName, p.tableName);
  } else if (item.category === 'tab' && typeof item.payload === 'string') {
    activeTabId.value = item.payload;
  } else if (item.category === 'md-block' && item.payload) {
    const blk = item.payload as MarkdownSqlBlock;
    editorRef.value?.jumpToLine(blk.contentStartLine);
  }
}

// ==================== Configurable Keymap Global Dispatcher (Extracted Composable) ====================
const {
  isWindowFullscreen,
  onGlobalKeyup,
  handleToggleFullscreen,
  handleToggleMaximizeEditor,
  handleRefreshActiveSchema,
  onGlobalKeydown,
  onGlobalClick,
  copyText,
} = useGlobalKeymapDispatcher({
  keymap,
  activeModal,
  openMenu,
  mainMenuBarVisible,
  tabCtxMenu,
  leftTool,
  rightTool,
  bottomVisible,
  activeProfile,
  activeTab,
  selectedDbName,
  queryExecuting,
  editorFontSize,
  editorRef,
  clipboardHistory,
  inlineAiDiffVisible,
  cloudTunnelModalOpen,
  vectorGraphFloatingVisible,
  commandPaletteVisible,
  visualQueryBuilderVisible,
  biDashboardVisible,
  routineProfilerVisible,
  virtualFkModalVisible,
  sqlFormatterProfileVisible,
  sqlParamModalOpen,
  aiAssistantVisible,
  localHistoryVisible,
  wholeDbDiffVisible,
  findInDbVisible,
  userPrivilegeVisible,
  mockDataVisible,
  backupRestoreVisible,
  automationTasksVisible,
  mcpServerModalOpen,
  localDriversModalOpen,
  setStatus: (msg, isErr) => setStatus(msg, isErr),
  t: (key: 'copiedNotice') => t(key),
  setEditorCollapsed: (collapsed) => setEditorCollapsed(collapsed),
  loadDatabasesForProfile: (prof, silent) => loadDatabasesForProfile(prof, silent),
  loadTablesForDb: (prof, db) => loadTablesForDb(prof, db),
  closeEditorTab: (tabId) => closeEditorTab(tabId),
  reopenLastClosedTab: () => reopenLastClosedTab(),
  openInlineAiDiffRewrite: () => openInlineAiDiffRewrite(),
  toggleCommandPalette: () => {
    commandPaletteVisible.value = !commandPaletteVisible.value;
  },
  openDataSourcesDialog: (toggleIfOpen) => openDataSourcesDialog(toggleIfOpen),
  openDataGripPowerModal: (mode) => openDataGripPowerModal(mode),
  handleCreateScratchFile: () => handleCreateScratchFile(),
  handleCancelRunningQuery: () => handleCancelRunningQuery(),
  openShortcutsModal: (tab) => openShortcutsModal(tab),
  createNewConsoleTab: (sql) => createNewConsoleTab(sql),
  openFileFromDialog: () => openFileFromDialog(),
  saveActiveTab: (saveAs) => saveActiveTab(saveAs),
  locateActiveFileInTree: () => locateActiveFileInTree(),
  toggleLeftTool: (tool) => toggleLeftTool(tool),
  toggleFilesPanel: () => toggleFilesPanel(),
  toggleBottomMinimize: () => toggleBottomMinimize(),
  switchAdjacentTab: (delta) => switchAdjacentTab(delta),
  setEditorFontSize: (size) => setEditorFontSize(size),
  runActiveEditor: (runAll) => runActiveEditor(runAll),
  runExplainActive: () => runExplainActive(),
  formatActiveSql: () => formatActiveSql(),
});

function handleMdHeadingClick(line: number) {
  if (!activeTab.value) return;
  if (activeTab.value.mdViewMode === 'preview') {
    activeTab.value.mdViewMode = 'split';
    void nextTick(() => {
      editorRef.value?.jumpToLine(line);
    });
    return;
  }
  editorRef.value?.jumpToLine(line);
}

function onMdBlockJump(e: Event) {
  const select = e.target as HTMLSelectElement;
  const idx = Number(select.value);
  const blk = activeMdBlocks.value[idx];
  if (blk) {
    if (activeTab.value?.mdViewMode !== 'preview') {
      editorRef.value?.jumpToLine(blk.contentStartLine);
    }
    if (mdPreviewPaneRef.value) {
      const card = mdPreviewPaneRef.value.querySelector<HTMLElement>(
        `.md-sql-card[data-md-block-idx="${blk.index}"]`,
      );
      card?.scrollIntoView({ behavior: 'smooth', block: 'center' });
      highlightedMdBlockIdx.value = blk.index;
      if (mdHighlightTimer !== null) window.clearTimeout(mdHighlightTimer);
      mdHighlightTimer = window.setTimeout(() => {
        highlightedMdBlockIdx.value = null;
        mdHighlightTimer = null;
      }, 1400);
    }
  }
  select.value = '-1';
}

function toggleLeftTool(tool: 'database' | 'files' | 'snippets') {
  leftTool.value = leftTool.value === tool ? null : tool;
}

function toggleRightTool(tool: 'files' | 'structure' | 'extensions') {
  rightTool.value = rightTool.value === tool ? null : tool;
}

function openConnectionModal(profile: ConnectionProfile | null, targetProjectId?: string) {
  if (profile && isPacerManagedProfile(profile)) {
    openPacerServerModal(
      `「${profile.name}」由 Pacer 企业治理平台统一托管（零密码代理直连），可在此管理账号登录状态或刷新托管数据源。`,
    );
    return;
  }
  if (!profile && targetProjectId) {
    activeProjectId.value = targetProjectId;
    localStorage.setItem('pacer.activeProjectId', targetProjectId);
  }
  editingProfile.value = profile;
  activeModal.value = 'connection';
}

function openDataSourcesDialog(toggleIfOpen = false) {
  if (toggleIfOpen && activeModal.value === 'connection') {
    activeModal.value = 'none';
    return;
  }
  editingProfile.value = activeProfile.value ?? connections.value[0] ?? null;
  activeModal.value = 'connection';
}

function handleDuplicateProfileInModal(profile: ConnectionProfile) {
  const cloned: ConnectionProfile = {
    ...profile,
    id: '',
    name: `${profile.name} (副本)`,
  };
  editingProfile.value = cloned;
  activeModal.value = 'connection';
}

async function handleDeleteProfileInModal(profile: ConnectionProfile) {
  await handleDeleteProfile(profile);
  if (activeModal.value === 'connection') {
    editingProfile.value = connections.value[0] ?? null;
  }
}

function openImportModalForProject(targetProjectId?: string) {
  if (targetProjectId) {
    activeProjectId.value = targetProjectId;
    localStorage.setItem('pacer.activeProjectId', targetProjectId);
  }
  activeModal.value = 'import';
}

// ==================== Workspace Directory & Local Plugins ====================
function openWorkspaceDirInTree() {
  const dir = workspaceInfo.value?.workspaceDir;
  if (!dir) return;
  openFilesPanel();
  void loadDirectory(dir);
}

async function refreshLocalPlugins() {
  if (!isTauriRuntime()) return;
  try {
    localPlugins.value = await listLocalPlugins();
    setStatus(`已加载 ${localPlugins.value.length} 个本地工作空间插件`);
  } catch (err) {
    setStatus(`扫描本地插件失败: ${String(err)}`, true);
  }
}

async function handleCreateSamplePlugin() {
  if (!isTauriRuntime()) return;
  try {
    localPlugins.value = await createSamplePlugin();
    setStatus('已在 pacer-workspace/plugins 生成示例插件，立即热加载生效');
    if (mountedDir.value && workspaceInfo.value?.workspaceDir) {
      const mNorm = mountedDir.value.toLowerCase();
      const wNorm = workspaceInfo.value.workspaceDir.toLowerCase();
      if (wNorm.startsWith(mNorm) || mNorm.startsWith(wNorm)) {
        await loadDirectory(mountedDir.value);
      }
    }
  } catch (err) {
    setStatus(`生成示例插件失败: ${String(err)}`, true);
  }
}

const { scheduleSaveSession, restoreEditorSession, clearSessionSaveTimer } = useEditorSessionPersistence({
  tabs,
  activeTabId,
  selectedProfileId,
  selectedDbName,
  connections,
  consoleScratchPaths,
  lastSavedScratchContent,
  getFileDbBinding: (fp) => getFileDbBinding(fp),
  createEmptyCursor: (content) => createEmptyCursor(content),
  replaceRecentFileEntry: (oldP, newP) => replaceRecentFileEntry(oldP, newP),
  bumpConsoleCounter: () => bumpConsoleCounter(),
  resolveValidProfileId: (pid) => resolveValidProfileId(pid),
  applyTabDatabaseBinding: (tab, silent) => applyTabDatabaseBinding(tab, silent),
  showToast: (msg, lvl, dur, act) => showToast(msg, lvl, dur, act),
  reauthorizeAndOpenFile: (fp) => reauthorizeAndOpenFile(fp),
});

watch(
  [
    () =>
      tabs.value
        .map(
          (t) =>
            `${t.id}:${t.title}:${t.path ?? ''}:${t.profileId}:${t.dbName}:${t.mdViewMode}:${t.readOnly ? 1 : 0}`,
        )
        .join('|'),
    activeTabId,
    selectedProfileId,
    selectedDbName,
  ],
  () => {
    scheduleSaveSession();
  },
);

watch(activeTabId, () => {
  void applyTabDatabaseBinding(activeTab.value, false);
  scheduleAstInspect();
});

watch(
  [
    ohosPrivacyModalOpen,
    openMenu,
    () => tabCtxMenu.visible,
    updateModalOpen,
    mcpServerModalOpen,
    localDriversModalOpen,
    pacerServerModalOpen,
    pacerWorkflowOpen,
    pacerTicketModalOpen,
    pacerPluginHubOpen,
    () => redisExpireModal.visible,
    commercialModalKind,
    erDiagramVisible,
    serverMonitorVisible,
    advancedModalKind,
    activeToolModal,
    activeModal,
    isPhoneViewport,
    isTabletViewport,
    mobilePane,
    leftTool,
    rightTool,
  ],
  () => {
    if (!isOhosEnv) return;
    const canConsume =
      ohosPrivacyModalOpen.value ||
      openMenu.value !== null ||
      tabCtxMenu.visible ||
      updateModalOpen.value ||
      mcpServerModalOpen.value ||
      localDriversModalOpen.value ||
      pacerServerModalOpen.value ||
      pacerWorkflowOpen.value ||
      pacerTicketModalOpen.value ||
      pacerPluginHubOpen.value ||
      redisExpireModal.visible ||
      commercialModalKind.value !== 'none' ||
      erDiagramVisible.value ||
      serverMonitorVisible.value ||
      advancedModalKind.value !== 'none' ||
      activeToolModal.value !== 'none' ||
      activeModal.value !== 'none' ||
      (isPhoneViewport.value && mobilePane.value !== 'editor') ||
      (isTabletViewport.value && (leftTool.value !== null || rightTool.value !== null));
    setOhosCanConsumeBack(canConsume);
  },
  { immediate: true },
);

let unlistenVaultLocked: (() => void) | null = null;

onMounted(async () => {
  void initLocaleFromHost();
  void subscribeHostEvent<{ timeoutSec?: number }>('vault:locked', (payload) => {
    const sec = payload?.timeoutSec;
    showToast(
      sec
        ? `安全凭据保险库因空闲超过 ${sec} 秒已自动锁定，内存密码缓存已清擦`
        : '安全凭据保险库已锁定，内存密码缓存已清擦',
      'warn',
    );
  }).then((fn) => {
    unlistenVaultLocked = fn;
  });
  if (isOhosEnv) {
    installOhosClipboardBridge();
    window.__PACER_HANDLE_BACK__ = handleOhosBackPress;
    window.addEventListener('pacer-ohos-open-file', onOhosWindowOpenFileEvent);
  }
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', handlePacerVisibilityChange);
  }
  window.addEventListener('resize', handleWindowResize);
  if (isPhoneViewport.value || isTabletViewport.value) {
    leftTool.value = null;
    rightTool.value = null;
  }
  applyTheme(theme.value);
  window.addEventListener('keydown', onGlobalKeydown, { capture: true });
  window.addEventListener('keyup', onGlobalKeyup);
  window.addEventListener('click', onGlobalClick);

  // Parallelize startup IPC hydration to eliminate cold-start waterfalls
  const isDesktop = isTauriRuntime();
  const [wsInfo, extList, pluginList] = await Promise.all([
    isDesktop ? getWorkspaceInfo().catch(() => null) : Promise.resolve(null),
    isDesktop ? listExtensions().catch(() => []) : Promise.resolve([]),
    isDesktop ? listLocalPlugins().catch(() => []) : Promise.resolve([]),
    refreshProjectsAndConnections(),
    refreshActiveConnections(),
    refreshHistory(),
  ]);
  void hydratePacerSession(true);
  if (isDesktop) {
    void mcpGetStatus()
      .then((st) => {
        mcpStatus.value = st;
      })
      .catch(() => {});
  }
  if (isDesktop) {
    workspaceInfo.value = wsInfo;
    extensions.value = extList;
    localPlugins.value = pluginList;
  }
  await restoreEditorSession();
  if (isDesktop) {
    for (const tab of tabs.value) {
      if (!tab.path) {
        void saveConsoleScratch(tab.title, tab.content)
          .then((savedPath) => {
            if (savedPath) {
              consoleScratchPaths[tab.id] = savedPath;
              lastSavedScratchContent[tab.id] = tab.content;
            }
          })
          .catch(() => {});
      }
    }
    const curProj = activeProject.value;
    const startupDirCandidates: string[] = [];
    if (curProj?.rootDir) startupDirCandidates.push(curProj.rootDir);
    if (mountedDir.value && !startupDirCandidates.some((d) => sameFsPath(d, mountedDir.value))) {
      startupDirCandidates.push(mountedDir.value);
    }
    let mountedOk = false;
    for (const candidate of startupDirCandidates) {
      if (await loadDirectory(candidate, { silentFallback: true })) {
        mountedOk = true;
        break;
      }
    }
    if (!mountedOk && curProj && !curProj.rootDir && !localStorage.getItem('pacer.projectScriptsAutoInitDone')) {
      try {
        const initialized = await ensureProjectScriptsDir(curProj.id);
        upsertProjectInList(initialized);
        localStorage.setItem('pacer.projectScriptsAutoInitDone', '1');
        if (initialized.rootDir) {
          mountedOk = await loadDirectory(initialized.rootDir, { silentFallback: true });
        }
      } catch {
        // Fall through to workspaceDir below
      }
    }
    if (!mountedOk && workspaceInfo.value?.workspaceDir) {
      await loadDirectory(workspaceInfo.value.workspaceDir, { silentFallback: true });
    }
  } else {
    // Browser preview: seed active project's virtual scripts folder so right-side DataGrip panel is live
    const previewRoot = getPreviewDefaultScriptsRoot();
    if (projects.value.length > 0 && !projects.value[0].rootDir) {
      projects.value[0].rootDir = previewRoot;
    }
    void loadDirectory(previewRoot);
  }
  if (isOhosEnv) {
    await handleIncomingOhosFile();
  }
  // Hydrate detached multi-screen studio tool when launched with `?detachedTool=<key>`
  try {
    const hydratedTool = workspaceTabs.hydrateDetachedToolFromQuery(window.location.search);
    if (hydratedTool) {
      setEditorCollapsed(false);
      setStatus(`已载入独立副屏工作台「${hydratedTool.title}」`);
    }
  } catch {
    // non-fatal
  }
  // Hydrate detached multi-screen tab when launched with `?detached=<key>`
  try {
    const detachedKey = new URLSearchParams(window.location.search).get('detached');
    if (detachedKey) {
      const rawDetached = localStorage.getItem(`pacer.detachedTab.${detachedKey}`);
      if (rawDetached) {
        const snap = JSON.parse(rawDetached) as {
          title?: string;
          path?: string | null;
          fileKind?: string;
          content?: string;
          profileId?: string;
          dbName?: string;
        };
        createNewConsoleTab(snap.content || '', snap.profileId || '', snap.dbName || '');
        if (activeTab.value && snap.title) {
          activeTab.value.title = snap.title;
        }
        setStatus(`已载入独立副屏标签「${snap.title || '控制台'}」`);
      }
    }
  } catch {
    // non-fatal
  }
  scheduleAstInspect();
  if (autoCheckUpdate.value && isTauriRuntime()) {
    startupUpdateTimer = window.setTimeout(() => {
      startupUpdateTimer = null;
      void runAppUpdateCheck('startup', false);
    }, 1200);
  }
});

onBeforeUnmount(() => {
  if (unlistenVaultLocked) {
    unlistenVaultLocked();
    unlistenVaultLocked = null;
  }
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', handlePacerVisibilityChange);
  }
  if (isOhosEnv) {
    window.removeEventListener('pacer-ohos-open-file', onOhosWindowOpenFileEvent);
    delete window.__PACER_HANDLE_BACK__;
  }
  window.removeEventListener('resize', handleWindowResize);
  if (windowResizeRafId !== null) {
    window.cancelAnimationFrame(windowResizeRafId);
    windowResizeRafId = null;
  }
  if (resizeDragRafId !== null) {
    window.cancelAnimationFrame(resizeDragRafId);
    resizeDragRafId = null;
  }
  stopQueryTimer();
  stopPacerPoller();
  if (txClockTimer !== null) {
    window.clearInterval(txClockTimer);
    txClockTimer = null;
  }
  if (startupUpdateTimer !== null) {
    window.clearTimeout(startupUpdateTimer);
    startupUpdateTimer = null;
  }
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer);
    toastTimer = null;
  }
  if (mdDebounceTimer !== null) {
    window.clearTimeout(mdDebounceTimer);
    mdDebounceTimer = null;
  }
  if (astTimer !== null) {
    window.clearTimeout(astTimer);
    astTimer = null;
  }
  clearSessionSaveTimer();
  if (mdHighlightTimer !== null) {
    window.clearTimeout(mdHighlightTimer);
    mdHighlightTimer = null;
  }
  for (const timer of byteSizeTimers.values()) {
    window.clearTimeout(timer);
  }
  byteSizeTimers.clear();
  window.removeEventListener('keydown', onGlobalKeydown, { capture: true });
  window.removeEventListener('keyup', onGlobalKeyup);
  window.removeEventListener('click', onGlobalClick);
  window.removeEventListener('mousemove', onResizeMove);
  window.removeEventListener('mouseup', stopResize);
});
const modalRegistryHandlers = {
  closeMainModal: () => {
    pendingCloseTabId.value = null;
    pendingParamExec.value = null;
    unsavedContext.value = null;
    activeModal.value = 'none';
  },
  openPacerServerModal,
  openLocalDriversModal,
  handleSaveProject,
  handleDeleteProject,
  handleExecuteGridSql,
  handleSaveConnection,
  selectEditProfile: (prof: ConnectionProfile | null) => { editingProfile.value = prof; },
  handleDuplicateProfileInModal,
  handleDeleteProfileInModal,
  handleImportDbeaverPath,
  handleImportDbeaverText,
  handleExportDbeaverJson,
  handleExportDbeaverDbp,
  handleExportDbeaverFolder,
  handleExportConnectionsXlsx,
  handleExportPacerBundle,
  handleImportPacerBundle,
  handleModalTestResult,
  handleReloadEncoding,
  handleConvertEncoding,
  confirmDangerExecution,
  handleConfirmParams,
  handleRunParamsRaw,
  handleSubmitPassword,
  handleSelectSearchItem,
  confirmUnsavedSaveClose,
  confirmUnsavedDiscardClose,
  setStatus,
  showToast,
  closeToolModal: () => { activeToolModal.value = 'none'; },
  handleRunToolStatements,
  handleSendToolSqlToEditor,
  closeAdvancedModal: () => { advancedModalKind.value = 'none'; },
  handleJumpQueryFromTool,
  handleJumpStructureFromTool,
  handleSendAdvancedSqlToEditor,
  handleRunAdvancedStatements,
  closeServerMonitor: () => { serverMonitorVisible.value = false; },
  handleKillServerSession,
  closeErDiagram: () => { erDiagramVisible.value = false; },
  handleQueryTop100,
  handleRunWholeDbOrErdStatements,
  closeCommercialModal: () => { commercialModalKind.value = 'none'; },
  handleSendCommercialSqlToEditor,
  handleRunCommercialStatements,
  closeSqlToDoc: () => { sqlToDocVisible.value = false; },
  handleConfirmArchiveSqlToDoc,
  clearSqlToDocError: () => {
    sqlToDocError.value = null;
    sqlToDocNeedsReauth.value = false;
  },
  closeRedisExpireModal: () => { redisExpireModal.visible = false; },
  confirmRedisPrefixExpire,
  closeUpdateModal: () => { updateModalOpen.value = false; },
  recheckAppUpdate: () => { void runAppUpdateCheck('manual', false); },
  handleOpenDownloadUrl,
  handleIgnoreUpdateVersion,
  handleUpdateSettings,
  closePacerServerModal: () => { pacerServerModalOpen.value = false; },
  handlePacerAuthenticated,
  handlePacerSynced,
  handlePacerLoggedOut,
  handleServerDriversUpdated,
  handleCloudBackupRestored,
  handleToggleAutoCloudBackup,
  openPacerWorkflow,
  openPacerPluginHub,
  closeLocalDriversModal: () => { localDriversModalOpen.value = false; },
  handleLocalDriversUpdated,
  closeMcpServerModal: () => { mcpServerModalOpen.value = false; },
  handleMcpStatusChanged,
  closeStreamingImportWizard: () => { streamingImportWizardOpen.value = false; },
  closePacerTicketModal: () => { pacerTicketModalOpen.value = false; },
  handlePacerTicketSubmitted,
  handleCustomPluginTicketSubmitted,
  updateLocalPlugins: (list: LocalPluginManifest[]) => {
    localPlugins.value = list;
    void refreshActiveCustomPluginSession();
  },
  closePacerWorkflow: () => { pacerWorkflowOpen.value = false; },
  openPacerTicketSubmit,
  handleOpenTicketSqlInEditor,
  handlePacerSyncInstances,
  updatePacerPendingCount: (cnt: number) => { pacerPendingCount.value = cnt; },
  closePacerPluginHub: () => { pacerPluginHubOpen.value = false; },
  updateClientPrefs: (next: PacerClientPrefsDto) => {
    pacerClientPrefs.value = next;
    if (!next.pluginEnabled) stopPacerPoller();
    else if (pacerSession.value?.connected) startPacerPoller();
  },
  updateNonProdPolicy: (next: NonProdGovernancePolicyDto) => { pacerNonProdPolicy.value = next; },
  refreshActiveCustomPluginSession: () => { void refreshActiveCustomPluginSession(); },
  openPluginFile: (path: string) => {
    pacerPluginHubOpen.value = false;
    void openLocalFileByPath(path);
  },
  closeOhosPrivacyModal: () => { ohosPrivacyModalOpen.value = false; },
  setOhosLegalTab: (tab: 'summary' | 'privacy' | 'terms') => { ohosLegalTab.value = tab; },
  handleOhosWithdrawPrivacy,
  closeCloudTunnelModal: () => { cloudTunnelModalOpen.value = false; },
  handleApplyTunnelToConnection,
  closeVectorGraphFloating: () => { vectorGraphFloatingVisible.value = false; },
  handleOpenVirtualResultTab,
};

</script>

<template>
  <div
    class="ide-shell"
    :class="{
      'is-ohos': isOhosEnv,
      'is-tablet': isTabletViewport,
      'is-phone': isPhoneViewport,
    }"
    :style="{ '--project-color': activeProject?.color || 'var(--accent)' }"
    :data-mobile-pane="mobilePane"
  >
    <div
      v-if="toastNotice"
      class="pacer-toast"
      :class="`tone-${toastNotice.tone}`"
      role="alert"
    >
      <span style="flex: 1">{{ toastNotice.message }}</span>
      <button
        v-if="toastNotice.action"
        class="btn btn-sm"
        style="flex-shrink: 0; padding: 2px 8px; font-size: 11px"
        @click="toastNotice.action.onClick(); toastNotice = null"
      >
        {{ toastNotice.action.label }}
      </button>
      <button class="pacer-toast-close" title="关闭提示" @click="toastNotice = null">×</button>
    </div>
    <!-- ==================== 1. Top OpenIDEA Main Toolbar (40px Quiet Frame Bar) ==================== -->
    <header class="ide-header">
      <div class="header-left">
        <button
          type="button"
          class="oi-icon-btn md"
          :class="{ active: mainMenuBarVisible }"
          title="主菜单（文件 / 编辑 / 数据库 / 工具 / 帮助）"
          aria-label="主菜单"
          :aria-expanded="mainMenuBarVisible"
          @click.stop="mainMenuBarVisible = !mainMenuBarVisible; if (!mainMenuBarVisible) openMenu = null"
        >
          <IdeIcon name="menu" :size="16" />
        </button>

        <!-- Compact Project Monogram Badge & Switcher (OpenIDEA style) -->
        <div class="menu-trigger" @click.stop>
          <button
            type="button"
            class="oi-toolbar-widget"
            :class="{ open: openMenu === 'project' }"
            :title="`工作区项目：${activeProject?.name || '默认项目'}${activeProject?.description ? ` · ${activeProject.description}` : ''}`"
            @click="openMenu = openMenu === 'project' ? null : 'project'"
          >
            <span
              class="oi-project-avatar"
              :style="{ background: activeProject?.color || 'var(--accent)' }"
            >
              {{ projectMonogram(activeProject?.name) }}
            </span>
            <span class="oi-toolbar-widget-label">{{ activeProject?.name || '默认项目' }}</span>
            <span class="oi-toolbar-caret">▾</span>
          </button>

          <div v-if="openMenu === 'project'" class="dropdown-menu" style="min-width: 245px">
            <div class="oi-menu-section">切换工作区项目</div>
            <button
              v-for="proj in projects"
              :key="proj.id"
              class="dropdown-item"
              @click="selectProject(proj.id)"
            >
              <span style="display: inline-flex; align-items: center; gap: 7px; min-width: 0">
                <span
                  class="oi-project-avatar sm"
                  :style="{ background: proj.color || 'var(--accent)' }"
                >
                  {{ projectMonogram(proj.name) }}
                </span>
                <span style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                  {{ proj.name }}
                </span>
              </span>
              <span class="shortcut-hint">
                {{ connectionsInProjectById(proj.id).length }} 库
                {{ proj.id === activeProjectId ? '✓' : '' }}
              </span>
            </button>
            <div class="dropdown-sep" />
            <button class="dropdown-item" @click="openMenu = null; openProjectModal(null)">
              <span>{{ t('newProject') }}</span>
            </button>
            <button
              v-if="activeProject"
              class="dropdown-item"
              @click="openMenu = null; openProjectModal(activeProject)"
            >
              <span>{{ t('manageProject') }}</span>
            </button>
          </div>
        </div>

        <nav v-if="mainMenuBarVisible" class="menu-bar" @click.stop>
          <!-- 文件 -->
          <div class="menu-trigger">
            <button
              class="menu-btn"
              :class="{ open: openMenu === 'file' }"
              @click="openMenu = openMenu === 'file' ? null : 'file'"
            >
              {{ t('menuFile') }}
            </button>
            <div v-if="openMenu === 'file'" class="dropdown-menu">
              <button class="dropdown-item" @click="openMenu = null; openFileFromDialog()">
                <span>{{ t('openFile') }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('openFile') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; mountFolderDialog()">
                <span>{{ t('openFolder') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; createNewConsoleTab('')">
                <span>{{ t('newConsole') }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('newConsole') }}</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; saveActiveTab(false)">
                <span>{{ t('saveFile') }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('saveFile') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; saveActiveTab(true)">
                <span>{{ t('saveFileAs') }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('saveFileAs') }}</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; activeModal = 'encoding'">
                <span>{{ t('encodingModalTitle') }}...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openDemoMarkdownHandbook()">
                <span>{{ t('openDemoMd') }}</span>
              </button>
            </div>
          </div>

          <!-- 编辑 -->
          <div class="menu-trigger">
            <button
              class="menu-btn"
              :class="{ open: openMenu === 'edit' }"
              @click="openMenu = openMenu === 'edit' ? null : 'edit'"
            >
              {{ t('menuEdit') }}
            </button>
            <div v-if="openMenu === 'edit'" class="dropdown-menu">
              <button class="dropdown-item" @click="openMenu = null; formatActiveSql()">
                <span>{{ t('formatSql') }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('formatSql') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleConvertSelectionToIn()">
                <span>选中文本转为 SQL IN (...)</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleTransformSqlCase('upper')">
                <span>SQL 语句/选区转大写</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleTransformSqlCase('lower')">
                <span>SQL 语句/选区转小写</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleMinifyActiveSql()">
                <span>压缩为单行 SQL</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleCopySqlAsCode('java')">
                <span>复制为代码字符串 (Java String)</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleCopySqlAsCode('json')">
                <span>复制为单行 JSON 字符串</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; saveCurrentAsSnippet()">
                <span>保存当前 SQL 为代码片段</span>
              </button>
              <div class="dropdown-sep" />
              <button
                class="dropdown-item"
                @click="openMenu = null; activeTab && (activeTab.readOnly = !activeTab.readOnly)"
              >
                <span>{{ activeTab?.readOnly ? '解除只读保护' : '设为只读模式' }}</span>
              </button>
            </div>
          </div>

          <!-- 数据库 -->
          <div class="menu-trigger">
            <button
              class="menu-btn"
              :class="{ open: openMenu === 'database' }"
              @click="openMenu = openMenu === 'database' ? null : 'database'"
            >
              {{ t('menuDatabase') }}
            </button>
            <div v-if="openMenu === 'database'" class="dropdown-menu">
              <button class="dropdown-item" @click="openMenu = null; openDataSourcesDialog(false)">
                <span>数据源与连接配置...</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('openDataSources') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openConnectionModal(null)">
                <span>{{ t('newConnection') }}...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openProjectModal(null)">
                <span>{{ t('newProject') }}...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleTestAllConnections()">
                <span>批量测试当前项目连接</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openCreateTableFromToolbar()">
                <span>可视化新建数据表...</span>
              </button>
              <button
                class="dropdown-item"
                @click="
                  openMenu = null;
                  handleOpenErDiagram();
                "
              >
                <span>查看数据库 ER 关系图...</span>
              </button>
              <button
                class="dropdown-item"
                @click="
                  openMenu = null;
                  (() => {
                    const tTarget = resolveActiveDbTarget();
                    if (tTarget && tTarget.dbName) handleDumpSql(tTarget.profile, tTarget.dbName, null, true);
                  })();
                "
              >
                <span>转储当前库 SQL（结构 + 数据）...</span>
              </button>
              <button
                class="dropdown-item"
                @click="
                  openMenu = null;
                  (() => {
                    const tTarget = resolveActiveDbTarget();
                    if (tTarget) handleRunLocalSqlFile(tTarget.profile, tTarget.dbName);
                  })();
                "
              >
                <span>运行本地 SQL 文件...</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; activeModal = 'import'">
                <span>跨电脑导出 / 导入连接包 (.pacer-conn / DBeaver)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openPacerServerModal(null, null, 'overview')">
                <span>{{ pacerSession?.connected ? '官方账号云端备份与跨机同步...' : '登录官方账号备份 / 同步连接...' }}</span>
              </button>
              <button
                class="dropdown-item"
                @click="openMenu = null; activeModal = 'import'; handleExportDbeaverJson()"
              >
                <span>{{ t('exportDbeaver') }} (含账号密码 .dbp)</span>
              </button>
              <button
                class="dropdown-item"
                @click="openMenu = null; handleExportConnectionsXlsx(false)"
              >
                <span>导出数据源账号为 Excel (.xlsx)...</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; handleInitDemoSqlite()">
                <span>{{ t('openDemoDb') }}</span>
              </button>
            </div>
          </div>

          <!-- 工具 -->
          <div class="menu-trigger">
            <button
              class="menu-btn"
              :class="{ open: openMenu === 'tools' }"
              @click="openMenu = openMenu === 'tools' ? null : 'tools'"
            >
              {{ t('menuTools') }}
            </button>
            <div v-if="openMenu === 'tools'" class="dropdown-menu">
              <button class="dropdown-item" @click="openMenu = null; handleOpenObjectSearch()">
                <span>在数据库中全局查找表/字段/Key...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openFindInDbModal()">
                <span>全库按内容查数据 (Find in Database)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openWholeDbDiffModal()">
                <span>整库结构对比与一键同步 DDL...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleOpenSchemaDiff()">
                <span>单表结构对比与同步 DDL...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleOpenCommercialTool('data-diff')">
                <span>表数据内容对比与流式增量同步 SQL...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleOpenCommercialTool('data-transfer')">
                <span>跨库 / 跨引擎数据迁移向导...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleOpenCommercialTool('data-dict')">
                <span>生成并导出数据库数据字典 (Word / Excel / PDF / MD)...</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; openMockDataModal()">
                <span>仿真测试数据批量生成器...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openBackupRestoreModal(undefined, undefined, 'backup')">
                <span>可视化备份与还原向导 (.sql / .sql.gz)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openAutomationTasksModal()">
                <span>本地批处理与定时自动化任务...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openUserPrivilegeModal()">
                <span>可视化数据库用户与权限管理...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openAiSqlAssistant('text_to_sql')">
                <span>AI SQL 智能助手 (生成 / 诊断 / 调优)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openVisualQueryBuilder()">
                <span>可视化拖拽查询构建器 (多表连线拼 SQL)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openBiDashboardModal()">
                <span>多图表持久化 BI 数据看板与导出...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openRoutineProfilerModal('profiler')">
                <span>SQL 阶段耗时火焰图 / 索引顾问 / 例程设计器...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openRoutineProfilerModal('olap')">
                <span>OLAP 数仓集群监控 (Doris / StarRocks / ClickHouse)...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; virtualFkModalVisible = true">
                <span>虚拟外键与字段枚举字典配置...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; sqlFormatterProfileVisible = true">
                <span>SQL 代码格式化风格规范配置...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openLocalHistoryForActiveTab()">
                <span>本地版本历史与快照 Diff 恢复...</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; openSqlNotebookFromWorkspace()">
                <span>交互式 SQL 笔记本 (多单元链式分析与 HTML 报告)...</span>
                <span class="shortcut-hint">Notebook</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openWorkspaceGitFromWorkspace()">
                <span>工作区原生 Git 工具窗 (分支 / DAG / Blame / Diff)...</span>
                <span class="shortcut-hint">Git</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openMppLakeStreamFromWorkspace('mpp')">
                <span>数仓 / 云数仓 / ES / Kafka &amp; 时序工作台...</span>
                <span class="shortcut-hint">4 引擎</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openRoutineProfilerModal('debugger')">
                <span>存储过程 / 函数断点单步调试器 (Dry-Run 回滚)...</span>
                <span class="shortcut-hint">Debug</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openVectorGraphStudioFromWorkspace('vector')">
                <span>向量检索 / 图库拓扑 / ClickHouse 观测与字段血缘...</span>
                <span class="shortcut-hint">Vector/Graph</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openVectorGraphStudioFromWorkspace('lineage')">
                <span>SQL 字段级血缘与变更影响半径分析 DAG...</span>
                <span class="shortcut-hint">Lineage</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openCloudTunnelModal()">
                <span>云原生 K8s 端口转发与多跳 SSH ProxyJump 隧道...</span>
                <span class="shortcut-hint">K8s/SSH</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openBackupRestoreModal(undefined, undefined, 'streaming_backup')">
                <span>恒定内存滚动分卷流式备份与选择性恢复...</span>
                <span class="shortcut-hint">流式分卷</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openBackupRestoreModal(undefined, undefined, 'parallel_backup')">
                <span>多表并行分块压缩备份 (.pacer-bk) 与单表秒级恢复...</span>
                <span class="shortcut-hint">并行备份</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleToggleStudioDockMode()">
                <span>工作台模式：{{ workspaceTabs.presentationMode.value === 'docked' ? '当前为中央内联停靠标签（点此切悬浮）' : '当前为悬浮窗（点此切停靠标签）' }}</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; openMultiEngineStudio('mongodb')">
                <span>MongoDB 文档与聚合管道工作台</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openMultiEngineStudio('duckdb')">
                <span>DuckDB 本地文件 (Parquet / CSV / JSON) SQL 分析</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openMultiEngineStudio('elasticsearch')">
                <span>Elasticsearch 索引与 REST 调试工作台</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; commandPaletteVisible = true">
                <span>全局命令面板 (Find Action)...</span>
                <span class="shortcut-hint">{{ IS_MAC ? '⌘⇧A' : 'Ctrl+Shift+A' }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; toggleSplitEditor()">
                <span>{{ splitTab ? '关闭分屏对比编辑器' : '开启分屏对比编辑器' }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleOpenServerMonitor()">
                <span>服务器监控与活跃会话管理...</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleGenerateExplainPlan('standard', 'new-console')">
                <span>生成当前查询执行计划 ({{ activeExplainMeta.dialectLabel }})</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; activeModal = 'search'">
                <span>随处搜索 / 查找操作</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('searchEverywhere') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openShortcutsModal('keymap')">
                <span>快捷键配置 (DataGrip / IDEA)...</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('openKeymap') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleToggleFullscreen()">
                <span>{{ isWindowFullscreen ? '退出全屏模式' : '切换窗口全屏模式' }}</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('toggleFullscreen') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; handleToggleMaximizeEditor()">
                <span>隐藏全部工具窗口 / 最大化编辑器</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('maximizeEditor') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openShortcutsModal('templates')">
                <span>SQL 缩写模板 (sel + Tab)...</span>
                <span class="shortcut-hint">Tab</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; toggleFilesDockSide()">
                <span>文件与脚本面板停靠：移至{{ filesDockSide === 'right' ? '左侧' : '右侧' }}</span>
              </button>
              <button
                v-if="workspaceInfo"
                class="dropdown-item"
                @click="openMenu = null; openWorkspaceDirInTree()"
              >
                <span>在文件树中打开工作空间 (pacer-workspace)</span>
              </button>
              <button
                v-if="workspaceInfo"
                class="dropdown-item"
                @click="openMenu = null; handleRevealInExplorer(workspaceInfo.workspaceDir)"
              >
                <span>在{{ FILE_MANAGER_LABEL }}中打开工作空间目录</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; applyTheme('light')">
                <span style="display: inline-flex; align-items: center; gap: 7px">
                  <span class="theme-swatch" style="background: #ffffff" />
                  <span>{{ t('themeLight') }}</span>
                </span>
                <span v-if="theme === 'light'" class="shortcut-hint">✓</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; applyTheme('dark')">
                <span style="display: inline-flex; align-items: center; gap: 7px">
                  <span class="theme-swatch" style="background: #1c1c1e" />
                  <span>{{ t('themeDark') }}</span>
                </span>
                <span v-if="theme === 'dark'" class="shortcut-hint">✓</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; applyTheme('eyecare')">
                <span style="display: inline-flex; align-items: center; gap: 7px">
                  <span class="theme-swatch" style="background: #dcece1" />
                  <span>{{ t('themeEyecare') }}</span>
                </span>
                <span v-if="theme === 'eyecare'" class="shortcut-hint">✓</span>
              </button>
              <div class="dropdown-sep" />
              <div class="dropdown-lang-group">
                <div class="dropdown-section-label">{{ t('langLabel') }}</div>
                <div class="dropdown-lang-grid" data-i18n-skip>
                  <button
                    v-for="item in SUPPORTED_LOCALES"
                    :key="item.code"
                    class="dropdown-item"
                    :class="{ active: locale === item.code }"
                    data-i18n-skip
                    @click="openMenu = null; setLocale(item.code)"
                  >
                    <span data-i18n-skip>{{ item.nativeName }}</span>
                    <span v-if="locale === item.code" class="shortcut-hint">✓</span>
                  </button>
                </div>
              </div>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; openPacerPluginHub('plugins')">
                <span>治理平台插件中心与非生产免审策略...</span>
                <span class="shortcut-hint">{{ pacerClientPrefs.pluginEnabled ? '已启用' : '独立模式' }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openPacerWorkflow('ALL')">
                <span>Pacer 流程进度与审批中心...</span>
                <span v-if="pacerPendingCount > 0" class="shortcut-hint">待审 {{ pacerPendingCount }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openPacerServerModal()">
                <span>{{ pacerSession?.connected ? 'Pacer 平台账号与托管数据源...' : '登录 Pacer 企业治理平台...' }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openLocalDriversModal(null)">
                <span>本地驱动目录管理 (JDBC / ODBC)...</span>
                <span class="shortcut-hint">外置驱动</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openMcpServerModal()">
                <span>AI 大模型 MCP 模式与高危策略...</span>
                <span class="shortcut-hint">{{ mcpStatus?.running ? '运行中' : '未启动' }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openStreamingImportWizard()">
                <span>流式数据导入向导 (CSV / XLSX / JSON / Parquet)...</span>
                <span class="shortcut-hint">4 格式</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; rightTool = 'extensions'">
                <span>{{ t('toolExtensions') }}</span>
              </button>
            </div>
          </div>

          <!-- 帮助 -->
          <div class="menu-trigger">
            <button
              class="menu-btn"
              :class="{ open: openMenu === 'help' }"
              @click="openMenu = openMenu === 'help' ? null : 'help'"
            >
              {{ t('menuHelp') }}
            </button>
            <div v-if="openMenu === 'help'" class="dropdown-menu">
              <button class="dropdown-item" @click="openMenu = null; openShortcutsModal('keymap')">
                <span>快捷键配置 (DataGrip / IDEA)...</span>
                <span class="shortcut-hint">{{ keymap.getDisplay('openKeymap') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openShortcutsModal('templates')">
                <span>SQL 缩写模板 (sel + Tab)...</span>
                <span class="shortcut-hint">Tab</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; openDemoMarkdownHandbook()">
                <span>{{ t('openDemoMd') }}</span>
              </button>
              <button class="dropdown-item" @click="openMenu = null; setShowDemoManual(!showDemoManual)">
                <span>{{ showDemoManual ? t('hideDemoManual') : t('showDemoManual') }}</span>
              </button>
              <div class="dropdown-sep" />
              <button class="dropdown-item" @click="openMenu = null; handleOpenUpdateModal(true)">
                <span>检查更新与版本信息...</span>
                <span class="shortcut-hint">v{{ workspaceInfo?.appVersion || '0.10.18' }}</span>
              </button>
              <button
                class="dropdown-item"
                @click="
                  openMenu = null;
                  ohosLegalTab = 'summary';
                  ohosPrivacyModalOpen = true;
                "
              >
                <span>{{ isOhosEnv ? '隐私政策与鸿蒙合规说明...' : '隐私政策与用户协议...' }}</span>
                <span v-if="isOhosEnv" class="shortcut-hint">{{ ohosPlatformInfo?.deviceType || 'HarmonyOS' }}</span>
              </button>
            </div>
          </div>
        </nav>
      </div>

      <!-- Quiet Flat Execution Context & Run Actions (OpenIDEA Main Toolbar) -->
      <div class="header-center">
        <div class="oi-toolbar-flat-group">
          <span
            v-if="activeProfile"
            class="conn-status-dot"
            :class="connHealthByProfile[activeProfile.id]?.status ?? 'unknown'"
            :title="connHealthTooltip(activeProfile)"
          />
          <select
            class="oi-toolbar-select"
            :value="activeProfile?.id ?? ''"
            title="执行数据源（按左侧项目树分组展示全部数据源）"
            @change="handleProfileSelectChange(($event.target as HTMLSelectElement).value)"
          >
            <option value="">{{ t('noConnectionSelected') }}</option>
            <template v-if="projects.length > 1">
              <optgroup v-for="proj in projects" :key="proj.id" :label="proj.name">
                <option
                  v-for="prof in connectionsInProjectById(proj.id)"
                  :key="prof.id"
                  :value="prof.id"
                >
                  {{ prof.name }} [{{ prof.env }}]
                </option>
              </optgroup>
            </template>
            <template v-else>
              <option v-for="prof in connections" :key="prof.id" :value="prof.id">
                {{ prof.name }} [{{ prof.env }}]
              </option>
            </template>
          </select>

          <select
            class="oi-toolbar-select schema"
            :value="activeTab?.dbName || selectedDbName"
            title="当前执行数据库 / Schema（打开本地文件时自动记住并恢复）"
            @change="handleDbSelectChange(($event.target as HTMLSelectElement).value)"
          >
            <option value="">{{ t('noSchemaSelected') }}</option>
            <option
              v-if="
                (activeTab?.dbName || selectedDbName) &&
                !activeDatabases.some((d) => d.name === (activeTab?.dbName || selectedDbName))
              "
              :value="activeTab?.dbName || selectedDbName"
            >
              {{ activeTab?.dbName || selectedDbName }}
            </option>
            <option v-for="db in activeDatabases" :key="db.name" :value="db.name">
              {{ db.name }}
            </option>
          </select>

          <span class="oi-toolbar-sep" />

          <button
            type="button"
            class="oi-icon-btn md oi-run-play-btn"
            :disabled="busy || !activeProfile || !activeTab"
            :title="`${activeTab?.cursor.selectedText.trim() ? t('runSelected') : t('runCurrent')} (${keymap.getDisplay('runCurrent')})`"
            :aria-label="t('runCurrent')"
            @click="runActiveEditor(false)"
          >
            <IdeIcon name="play-outline" :size="16" />
          </button>

          <button
            type="button"
            class="oi-icon-btn md"
            :disabled="busy || !activeProfile || !activeTab"
            :title="`${t('runAll')} (${keymap.getDisplay('runAll')})`"
            :aria-label="t('runAll')"
            @click="runActiveEditor(true)"
          >
            <IdeIcon name="play-all" :size="15" />
          </button>

          <button
            v-if="queryExecuting"
            type="button"
            class="icon-btn btn-stop-query"
            :title="`停止正在执行的查询 (${keymap.getDisplay('cancelQuery')})`"
            @click="handleCancelRunningQuery"
          >
            <IdeIcon name="stop" :size="12" />
            <span style="font-family: var(--font-mono)">{{ (queryElapsedMs / 1000).toFixed(1) }}s</span>
          </button>

          <span class="oi-toolbar-sep" />

          <button
            type="button"
            class="oi-icon-btn md"
            title="打开交互式 SQL 笔记本 (多单元链式分析与图表)"
            aria-label="交互式 SQL 笔记本"
            @click="openSqlNotebookFromWorkspace()"
          >
            <IdeIcon name="file-md" :size="15" />
          </button>
          <button
            type="button"
            class="oi-icon-btn md"
            title="打开工作区原生 Git 工具窗 (分支 / SVG 历史图 / SQL Blame / Diff)"
            aria-label="工作区 Git 工具窗"
            @click="openWorkspaceGitFromWorkspace()"
          >
            <IdeIcon name="history" :size="15" />
          </button>
          <button
            type="button"
            class="oi-icon-btn md"
            title="打开 MPP 数仓 / 云数仓 / Elasticsearch / Kafka & 时序工作台"
            aria-label="数仓与流式工作台"
            @click="openMppLakeStreamFromWorkspace('mpp')"
          >
            <IdeIcon name="database" :size="15" />
          </button>
        </div>
      </div>

      <!-- Right Global Actions (Decluttered, Calm Hierarchy) -->
      <div class="header-right">
        <!-- Official Account / Governance Platform Single Entry -->
        <template v-if="pacerClientPrefs.pluginEnabled">
          <template v-if="activeCustomGovernancePlugin">
            <button
              class="header-toggle-btn pacer-header-acct-btn"
              :title="
                activeCustomPluginSession?.connected === false
                  ? `第三方审核通道「${activeCustomGovernancePlugin.name}」尚未认证，点击前往插件中心登录或填入令牌`
                  : `当前第三方审核通道：${activeCustomGovernancePlugin.name} (${activeCustomGovernancePlugin.governanceProvider?.serverUrl}) · 点击管理或切换`
              "
              @click="openPacerPluginHub('plugins')"
            >
              <span
                class="pacer-online-dot"
                :style="activeCustomPluginSession?.connected === false ? 'background: #f59e0b; box-shadow: none' : undefined"
              />
              <span class="pacer-acct-label">
                {{
                  activeCustomPluginSession?.connected === false
                    ? `${activeCustomGovernancePlugin.name} · 待认证`
                    : activeCustomPluginSession?.username
                      ? `${activeCustomGovernancePlugin.name} · ${activeCustomPluginSession.username}`
                      : activeCustomGovernancePlugin.name
                }}
              </span>
            </button>
          </template>
          <template v-else-if="pacerSession?.connected && pacerSession.user">
            <button
              class="header-toggle-btn pacer-header-acct-btn"
              :class="{ 'has-pending': pacerPendingCount > 0 }"
              :title="`已连接 Pacer 平台 (${pacerSession.serverUrl}) · 点击管理账号、云端配置备份与托管同步`"
              @click="openPacerServerModal(null, null, 'overview')"
            >
              <span v-if="pacerExecutingCount > 0" class="pacer-pulse-dot" title="有工单正在执行中" />
              <span v-else class="pacer-online-dot" />
              <span class="pacer-acct-label">{{ pacerSession.user.realName || pacerSession.user.username }}</span>
              <span v-if="pacerPendingCount > 0" class="pacer-nav-badge" title="待我审批工单">
                {{ pacerPendingCount > 99 ? '99+' : pacerPendingCount }}
              </span>
            </button>
          </template>
          <button
            v-else
            class="header-toggle-btn pacer-header-login-btn"
            title="登录 FWPT 官方账号 / Pacer 平台：云端加密备份连接与密码、跨电脑一键同步及企业治理"
            @click="openPacerServerModal()"
          >
            <span>登录平台</span>
          </button>
        </template>

        <!-- Unified Workspace Tools Popover (Settings Gear ⚙ — OpenIDEA Main Toolbar) -->
        <div class="menu-trigger" @click.stop>
          <button
            type="button"
            class="oi-icon-btn md"
            :class="{ active: openMenu === 'workspace-tools' || mcpStatus?.running }"
            aria-haspopup="menu"
            :aria-expanded="openMenu === 'workspace-tools'"
            aria-label="工作台与外观设置"
            title="工作台扩展与外观设置（AI MCP、本地驱动、插件中心、主题与语言）"
            @click="openMenu = openMenu === 'workspace-tools' ? null : 'workspace-tools'"
          >
            <IdeIcon name="gear" :size="16" />
            <span v-if="mcpStatus?.running" class="oi-dot-indicator" title="AI MCP 服务运行中" />
          </button>
          <div
            v-if="openMenu === 'workspace-tools'"
            class="dropdown-menu align-right workspace-tools-menu"
          >
            <button class="dropdown-item" @click="openMenu = null; openMcpServerModal()">
              <span>AI MCP 服务与安全策略...</span>
              <span class="shortcut-hint">{{ mcpStatus?.running ? '运行中' : '未启动' }}</span>
            </button>
            <button class="dropdown-item" @click="openMenu = null; openLocalDriversModal(null)">
              <span>本地驱动目录 (JDBC / ODBC)...</span>
              <span class="shortcut-hint">外置驱动</span>
            </button>
            <button class="dropdown-item" @click="openMenu = null; openPacerPluginHub('plugins')">
              <span>治理平台插件与免审策略...</span>
              <span class="shortcut-hint">{{ pacerClientPrefs.pluginEnabled ? '已启用' : '独立模式' }}</span>
            </button>
            <template v-if="pacerSession?.connected">
              <button
                class="dropdown-item"
                @click="openMenu = null; openPacerWorkflow(pacerPendingCount > 0 ? 'PENDING_ME' : 'ALL')"
              >
                <span>审批与执行流程进度中心...</span>
                <span v-if="pacerPendingCount > 0" class="shortcut-hint">待审 {{ pacerPendingCount }}</span>
              </button>
              <button
                class="dropdown-item"
                @click="openMenu = null; openPacerServerModal(null, null, 'drivers')"
              >
                <span>服务端驱动热更新状态...</span>
              </button>
            </template>
            <div class="dropdown-sep" />
            <div class="workspace-menu-section">
              <span class="workspace-menu-label">外观</span>
              <div class="workspace-theme-pills">
                <button
                  type="button"
                  class="workspace-theme-pill"
                  :class="{ active: theme === 'light' }"
                  @click="applyTheme('light')"
                >
                  浅色
                </button>
                <button
                  type="button"
                  class="workspace-theme-pill"
                  :class="{ active: theme === 'dark' }"
                  @click="applyTheme('dark')"
                >
                  深色
                </button>
                <button
                  type="button"
                  class="workspace-theme-pill"
                  :class="{ active: theme === 'eyecare' }"
                  @click="applyTheme('eyecare')"
                >
                  护眼
                </button>
              </div>
            </div>
            <div class="workspace-menu-section">
              <span class="workspace-menu-label">{{ t('langLabel') }}</span>
              <select
                class="lang-select-compact"
                :title="t('langLabel')"
                :aria-label="t('langLabel')"
                :value="locale"
                data-i18n-skip
                @change="setLocale(($event.target as HTMLSelectElement).value)"
              >
                <option
                  v-for="item in SUPPORTED_LOCALES"
                  :key="item.code"
                  :value="item.code"
                  data-i18n-skip
                >
                  {{ item.nativeName }}
                </option>
              </select>
            </div>
          </div>
        </div>

        <button
          type="button"
          class="oi-icon-btn md"
          :title="`随处搜索 (双击 Shift / ${keymap.getDisplay('searchEverywhere')})`"
          aria-label="随处搜索"
          @click="activeModal = 'search'"
        >
          <IdeIcon name="search" :size="16" />
        </button>

        <button
          class="btn btn-primary btn-sm"
          :title="`打开数据源与连接配置 (${keymap.getDisplay('openDataSources')})`"
          @click="openConnectionModal(null)"
        >
          <IdeIcon name="plus" :size="13" />
          <span>{{ t('newConnection') }}</span>
        </button>
      </div>
    </header>

    <!-- ==================== 2. IDE Main Body (OpenIDEA Islands + Tool Window Stripes) ==================== -->
    <div class="ide-body">
      <!-- Left Vertical Tool Window Stripe (OpenIDEA Signature Rail) -->
      <aside class="oi-stripe oi-stripe-left" aria-label="左侧工具窗口栏">
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: leftTool === 'database' }"
          :title="`${t('toolDatabase')} (${keymap.getDisplay('toggleDbPanel')})`"
          :aria-label="t('toolDatabase')"
          :aria-pressed="leftTool === 'database'"
          @click="leftTool = leftTool === 'database' ? null : 'database'"
        >
          <IdeIcon name="database" :size="17" />
          <span v-if="connections.length > 0" class="oi-stripe-badge">{{ connections.length }}</span>
        </button>
        <button
          v-if="filesDockSide === 'left'"
          type="button"
          class="oi-stripe-btn"
          :class="{ active: leftTool === 'files' }"
          :title="`项目脚本文件夹 (${keymap.getDisplay('toggleFilesPanel')})`"
          aria-label="项目脚本"
          :aria-pressed="leftTool === 'files'"
          @click="leftTool = leftTool === 'files' ? null : 'files'"
        >
          <IdeIcon name="folder" :size="17" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: leftTool === 'snippets' }"
          :title="t('toolSnippets')"
          :aria-label="t('toolSnippets')"
          :aria-pressed="leftTool === 'snippets'"
          @click="leftTool = leftTool === 'snippets' ? null : 'snippets'"
        >
          <IdeIcon name="snippets" :size="17" />
        </button>
        <button
          ref="stripeMoreBtnRef"
          type="button"
          class="oi-stripe-btn"
          :class="{ active: stripeMoreOpen }"
          title="更多工具窗口与布局..."
          aria-label="更多工具窗口"
          aria-haspopup="menu"
          :aria-expanded="stripeMoreOpen"
          @click.stop="stripeMoreOpen = !stripeMoreOpen"
        >
          <IdeIcon name="more-horizontal" :size="17" />
        </button>
        <ActionMenu
          :open="stripeMoreOpen"
          :anchor-el="stripeMoreBtnRef"
          align="start"
          title="工具窗口"
          :items="stripeMoreMenuItems"
          :min-width="228"
          @close="stripeMoreOpen = false"
        />
        <div class="oi-stripe-spacer" />
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: bottomVisible && (activeServiceTab === 'result' || activeServiceTab === 'output') }"
          :title="`结果集与控制台 (${keymap.getDisplay('toggleBottomPanel')})`"
          aria-label="结果集与控制台"
          :aria-pressed="bottomVisible"
          @click="handleClickServicesStripeButton"
        >
          <IdeIcon name="services" :size="17" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: bottomVisible && activeServiceTab === 'problems' }"
          title="SQL 静态检查与问题"
          aria-label="SQL 静态检查"
          @click="handleSelectServiceTab('problems')"
        >
          <IdeIcon name="warning" :size="16" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: bottomVisible && activeServiceTab === 'history' }"
          title="SQL 执行历史"
          aria-label="执行历史"
          @click="handleSelectServiceTab('history')"
        >
          <IdeIcon name="history" :size="16" />
        </button>
      </aside>

      <!-- Left Tool Window Island -->
      <section
        v-if="leftTool !== null"
        class="tool-window left oi-island"
        :style="{ width: `${leftWidth}px` }"
      >

        <DatabaseTree
          v-if="leftTool === 'database'"
          style="flex: 1; min-height: 0"
          :projects="projects"
          :active-project-id="activeProjectId"
          :expanded-projects="expandedProjects"
          :connections="connections"
          :active-profile-id="activeTab?.profileId || selectedProfileId"
          :active-db-name="activeTab?.dbName || selectedDbName"
          :databases-by-profile="databasesByProfile"
          :tables-by-key="tablesByKey"
          :columns-by-key="columnsByKey"
          :indexes-by-key="indexesByKey"
          :foreign-keys-by-key="foreignKeysByKey"
          :routines-by-key="routinesByKey"
          :expanded-profiles="expandedProfiles"
          :expanded-databases="expandedDatabases"
          :expanded-tables="expandedTables"
          :conn-health-by-profile="connHealthByProfile"
          :active-connected-ids="activeConnectedIds"
          :favorites="favorites"
          :batch-testing="batchTesting"
          :pacer-connected="Boolean(pacerSession?.connected)"
          :local-instance-bindings="pacerClientPrefs.localInstanceBindings"
          @new-project="openProjectModal(null)"
          @edit-project="openProjectModal"
          @delete-project="handleDeleteProject"
          @toggle-project="toggleProjectNode"
          @collapse-all-tree="collapseAllDatabaseTree"
          @move-profile-project="handleMoveProfileProject"
          @new-connection="openConnectionModal(null, $event)"
          @import-dbeaver="openImportModalForProject($event)"
          @export-pacer-profile="handleExportSingleProfileToPacerBundle"
          @export-pacer-project="handleExportProjectToPacerBundle"
          @export-dbeaver-profile="handleExportSingleProfileToDbeaver"
          @export-dbeaver-project="handleExportProjectToDbeaver"
          @init-demo="handleInitDemoSqlite($event)"
          @toggle-profile="toggleProfileNode"
          @toggle-database="toggleDatabaseNode"
          @toggle-table="toggleTableNode"
          @select-table="selectTableNode"
          @query-top100="handleQueryTop100"
          @count-table="handleCountTable"
          @view-ddl="handleViewDdl"
          @gen-select="handleGenSelect"
          @gen-insert="handleGenInsert"
          @gen-update="handleGenUpdate"
          @copy-table-columns="handleCopyTableColumns"
          @refresh-table="handleRefreshTable"
          @refresh-profile="handleRefreshProfile"
          @duplicate-profile="handleDuplicateProfile"
          @refresh-database="handleRefreshDatabase"
          @new-console-for-db="handleNewConsoleForDb"
          @create-database="handleOpenCreateDatabase"
          @create-table="handleOpenCreateTable"
          @create-view="handleOpenCreateView"
          @export-db-ddl="handleExportDbDdl"
          @import-table-data="handleOpenImportTableData"
          @gen-entity-code="handleOpenGenEntityCode"
          @gen-mock-data="handleGenMockData"
          @rename-table="handleOpenRenameTable"
          @truncate-table="handleTruncateTable"
          @drop-table="handleDropTable"
          @test-profile="handleTestProfile"
          @test-all-connections="handleTestAllConnections"
          @open-object-search="handleOpenObjectSearch"
          @open-schema-diff="handleOpenSchemaDiff"
          @open-alter-table="handleOpenAlterTable"
          @open-er-diagram="handleOpenErDiagram"
          @open-server-monitor="handleOpenServerMonitor"
          @open-data-diff="(p, d, tName) => handleOpenCommercialTool('data-diff', p, d, tName)"
          @open-data-transfer="(p, d, tName) => handleOpenCommercialTool('data-transfer', p, d, tName)"
          @open-data-dict="(p, d, tName) => handleOpenCommercialTool('data-dict', p, d, tName)"
          @open-find-in-db="(p, d) => openFindInDbModal(p, d)"
          @open-whole-db-diff="(p, d) => openWholeDbDiffModal(p, d)"
          @open-user-privileges="(p, d) => openUserPrivilegeModal(p, d)"
          @open-backup-restore="(p, d) => openBackupRestoreModal(p, d, 'backup')"
          @open-mock-data="(p, d, tName) => openMockDataModal(p, d, tName)"
          @inspect-routine="handleInspectRoutine"
          @call-routine="handleCallRoutineFromTree"
          @inspect-extra-object="handleInspectExtraObject"
          @dump-sql="handleDumpSql"
          @run-sql-file="handleRunLocalSqlFile"
          @open-redis-new-key="handleOpenRedisNewKey"
          @edit-redis-key="handleOpenRedisEditKey"
          @toggle-favorite="toggleFavorite"
          @disconnect-profile="handleDisconnectProfile"
          @toggle-proxy-mode="handleToggleProfileProxyMode"
          @open-server-drivers="openPacerServerModal(null, null, 'drivers')"
          @open-local-drivers="(db) => openLocalDriversModal(db)"
          @redis-prefix-action="handleRedisPrefixAction"
          @edit-profile="openConnectionModal"
          @delete-profile="handleDeleteProfile"
          @copy-text="copyText"
          @minimize-panel="leftTool = null"
          @refresh-materialized-view="handleRefreshMaterializedView"
          @open-sql-generator="(p, d, tb) => openDataGripPowerModal('sql-generator', { profileId: p.id, dbName: d, tableName: tb || '' })"
          @find-object-usages="(p, d, obj, parentTb) => openDataGripPowerModal('usages-rename', { profileId: p.id, dbName: d, tableName: parentTb || obj, objectName: obj })"
          @open-safe-rename="(p, d, _kind, tb, oldName) => openDataGripPowerModal('usages-rename', { profileId: p.id, dbName: d, tableName: tb, objectName: oldName, columnName: _kind === 'column' ? oldName : '' })"
          @inspect-synonym="(s) => setStatus(`同义词 ${s.name}${s.target ? ` -> ${s.target}` : ''}`)"
        />

        <FileExplorer
          v-else-if="leftTool === 'files' && filesDockSide === 'left'"
          ref="fileExplorerRef"
          style="flex: 1; min-height: 0"
          :active-project="activeProject"
          :mounted-dir="mountedDir"
          :root-expanded="rootDirExpanded"
          :root-entries="workspaceEntries"
          :children-by-dir="fileTreeChildren"
          :expanded-dirs="expandedFileDirs"
          :recent-files="recentFiles"
          :show-recent-files="showRecentFiles"
          :active-file-path="activeTab?.path ?? null"
          :dock-side="filesDockSide"
          :workspace-dir="workspaceInfo?.workspaceDir ?? ''"
          :show-demo-manual="showDemoManual"
          :scratches="localScratches"
          :attached-dirs="attachedExternalDirs"
          @mount-folder="mountFolderDialog"
          @bind-project-folder="handleBindProjectFolder"
          @init-project-scripts-dir="handleInitProjectScriptsDir"
          @unbind-project-folder="handleUnbindProjectFolder"
          @switch-to-project-folder="handleSwitchToProjectFolder"
          @open-workspace-dir="openWorkspaceDirInTree"
          @toggle-root-dir="toggleRootDirExpanded"
          @close-mounted-dir="closeMountedDir"
          @toggle-dir="toggleFileDir"
          @collapse-all-dirs="collapseAllFileDirs"
          @open-file-dialog="openFileFromDialog"
          @open-file="openLocalFileByPath"
          @locate-active-file="locateActiveFileInTree"
          @reveal-path="handleRevealInExplorer"
          @toggle-dock-side="toggleFilesDockSide"
          @toggle-show-recent="toggleShowRecentFiles"
          @remove-recent-file="removeRecentFile"
          @clear-recent-files="clearRecentFiles"
          @open-demo-md="openDemoMarkdownHandbook"
          @refresh-dir="loadDirectory(mountedDir)"
          @minimize-panel="minimizeFilesPanel"
          @create-file="handleCreateWorkspaceFile"
          @create-dir="handleCreateWorkspaceDir"
          @rename-entry="handleRenameWorkspaceEntry"
          @duplicate-file="handleDuplicateWorkspaceFile"
          @delete-entry="handleDeleteWorkspaceEntry"
          @copy-path="copyText"
          @create-scratch="handleCreateScratchFile"
          @open-scratch="handleOpenScratchFile"
          @delete-scratch="handleDeleteScratchFile"
          @attach-external-dir="handleAttachExternalDir"
          @detach-external-dir="handleDetachExternalDir"
          @open-attached-dir="handleOpenAttachedDir"
          @run-sql-script-stream="(fp) => openDataGripPowerModal('sessions-stream', { scriptPath: fp })"
        />

        <!-- SQL Snippets Tool Window (Extracted Static Component) -->
        <SqlSnippetsPanel
          v-else-if="leftTool === 'snippets'"
          :snippets="allSnippets"
          :categories="snippetCategories"
          :quick-live-templates="quickLiveTemplates"
          :filter="snippetFilter"
          :category-filter="snippetCategoryFilter"
          :show-editor-form="showSnippetEditorForm"
          :editing-snippet-id="editingSnippetId"
          :draft-title="snippetDraftTitle"
          :draft-category="snippetDraftCategory"
          :draft-sql="snippetDraftSql"
          @update:filter="snippetFilter = $event"
          @update:category-filter="snippetCategoryFilter = $event"
          @update:show-editor-form="showSnippetEditorForm = $event"
          @update:draft-title="snippetDraftTitle = $event"
          @update:draft-category="snippetDraftCategory = $event"
          @update:draft-sql="snippetDraftSql = $event"
          @open-templates="openShortcutsModal('templates')"
          @save-current="saveCurrentAsSnippet"
          @open-new="openNewSnippetForm"
          @export="handleExportCustomSnippets"
          @import="handleImportCustomSnippets"
          @close="leftTool = null"
          @save-draft="saveSnippetDraftForm"
          @expand-live-template="handleQuickExpandLiveTemplate"
          @edit-snippet="openEditSnippetForm"
          @remove-snippet="removeCustomSnippet"
          @insert-snippet="insertSnippetIntoEditor"
        />
      </section>

      <!-- Left Vertical Resizer -->
      <div
        v-if="leftTool !== null"
        class="resizer-v"
        :class="{ dragging: draggingPane === 'left' }"
        @mousedown="startResize('left', $event)"
      />

      <!-- ==================== Center Editor + Services Islands ==================== -->
      <main class="center-col">
        <RedisWorkspace
          v-if="isRedisVisualActive && activeProfile"
          class="oi-island"
          :profile="activeProfile"
          :db-name="activeTab?.dbName || selectedDbName || 'db0'"
          :databases="databasesByProfile[activeProfile.id] ?? []"
          :external-selected-key="redisSelectedKey"
          :external-key-trigger="redisSelectedKeyTrigger"
          :open-new-key-trigger="redisNewKeyTrigger"
          @update:db-name="handleRedisWorkspaceDbChange"
          @switch-to-console="redisWorkspaceMode = 'console'"
          @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
          @keys-changed="handleRedisWorkspaceKeysChanged"
          @copy-text="copyText"
        />
        <MongoWorkspace
          v-else-if="isMultiEngineVisualActive && activeMultiEngineMode"
          class="oi-island"
          :profile="activeProfile"
          :db-name="activeTab?.dbName || selectedDbName || ''"
          :databases="activeProfile ? (databasesByProfile[activeProfile.id] ?? []) : []"
          :initial-mode="activeMultiEngineMode"
          @update:db-name="handleRedisWorkspaceDbChange"
          @switch-to-console="exitMultiEngineStudioToConsole"
          @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
          @copy-text="copyText"
        />
        <template v-else>
        <!-- Editor Island -->
        <div class="editor-island oi-island" :class="{ collapsed: editorCollapsed }">
        <!-- Multi-tab Bar (OpenIDEA Islands Tabs) -->
        <div class="editor-tabs-bar">
          <div
            v-for="tab in tabs"
            :key="tab.id"
            class="editor-tab"
            :class="[
              { active: !workspaceTabs.activeDockedTab.value && tab.id === activeTabId, 'is-pinned': Boolean(tab.pinned) },
              !workspaceTabs.activeDockedTab.value && tab.id === activeTabId && activeProfile ? `env-${activeProfile.env}` : '',
            ]"
            :style="tab.tabColor ? { boxShadow: `inset 0 2px 0 ${tab.tabColor}` } : undefined"
            :title="tab.path ?? tab.title"
            @click="handleActivateSqlConsoleTab(tab.id)"
            @contextmenu.prevent="openTabContextMenu($event, tab)"
            @auxclick.middle.prevent="!tab.pinned && closeEditorTab(tab.id)"
          >
            <span v-if="tab.pinned" class="tab-pin-badge" title="已固定标签页">📌</span>
            <span v-if="tab.tabColor" class="tab-color-dot" :style="{ background: tab.tabColor }" />
            <span v-if="isTabExecuting(tab.id)" class="tab-running-spinner" title="该标签页正在并发执行查询" />
            <span class="oi-tab-icon" :class="tab.fileKind === 'markdown' ? 'is-md' : 'is-sql'">
              <IdeIcon :name="tab.fileKind === 'markdown' ? 'file-md' : 'file-sql'" :size="13" />
            </span>
            <span>{{ tab.title }}</span>
            <span v-if="isTabDirty(tab)" class="dirty-dot" title="未保存更改" />
            <button
              v-if="!tab.pinned"
              class="tab-close-btn"
              :title="
                IS_MAC
                  ? `关闭标签页 (${keymap.getDisplay('closeTab')})`
                  : `关闭标签页 (${keymap.getDisplay('closeTab')} / Ctrl+F4)`
              "
              @click.stop="closeEditorTab(tab.id)"
            >
              ×
            </button>
          </div>

          <!-- Inline Docked Studio Workspace Tabs (ER / Notebook / Vector-Graph / MPP / Schema Diff / Git) -->
          <div
            v-for="sTab in workspaceTabs.dockedTabs.value"
            :key="sTab.id"
            class="editor-tab is-studio-tab"
            :class="{ active: workspaceTabs.activeDockedTabId.value === sTab.id, 'is-pinned': Boolean(sTab.pinned) }"
            :title="`${sTab.title}（中央内联停靠工作台，可一键弹出独立副屏窗口）`"
            @click="handleActivateStudioDockedTab(sTab.id)"
            @auxclick.middle.prevent="!sTab.pinned && workspaceTabs.closeStudioTab(sTab.id)"
          >
            <span class="editor-tab-studio-badge">{{ sTab.badge }}</span>
            <span>{{ sTab.title }}</span>
            <button
              type="button"
              class="editor-tab-tearoff-btn"
              title="独立副屏窗口弹出"
              aria-label="独立副屏窗口弹出"
              @click.stop="handleTearOffStudioTab(sTab)"
            >
              ↗
            </button>
            <button
              v-if="!sTab.pinned"
              type="button"
              class="tab-close-btn"
              title="关闭工作台标签"
              @click.stop="workspaceTabs.closeStudioTab(sTab.id)"
            >
              ×
            </button>
          </div>

          <button
            type="button"
            class="oi-icon-btn"
            :title="`${t('newConsole')} (${keymap.getDisplay('newConsole')})`"
            aria-label="新建查询控制台"
            @click="createNewConsoleTab('')"
          >
            <IdeIcon name="plus" :size="14" />
          </button>

          <div class="editor-tabs-win-controls">
            <button
              v-if="activeProfile && isRedisProfile(activeProfile)"
              class="btn btn-sm btn-primary"
              title="返回 Redis 可视化管理工作台（键值树、增量编辑、实例概览与终端）"
              @click="redisWorkspaceMode = 'visual'"
            >
              Redis 可视化
            </button>
            <button
              v-else-if="activeProfile && getMultiEngineModeForProfile(activeProfile)"
              class="btn btn-sm btn-primary"
              title="返回多引擎可视化工作台（MongoDB 文档聚合 / DuckDB 文件分析 / Elasticsearch 调试）"
              @click="
                adhocMultiEngineMode = null;
                multiEngineWorkspaceMode = 'visual';
              "
            >
              可视化工作台
            </button>
            <button
              type="button"
              class="oi-icon-btn"
              :class="{ active: Boolean(splitTab) }"
              :title="splitTab ? '关闭右侧分屏对比' : '开启右侧分屏对比'"
              aria-label="切换分屏对比"
              @click="toggleSplitEditor"
            >
              <IdeIcon name="split" :size="15" />
            </button>
            <button
              ref="tabMoreBtnRef"
              type="button"
              class="oi-icon-btn"
              :class="{ active: tabMoreOpen }"
              title="编辑器标签与视图更多操作"
              aria-label="编辑器更多选项"
              aria-haspopup="menu"
              :aria-expanded="tabMoreOpen"
              @click.stop="tabMoreOpen = !tabMoreOpen"
            >
              <IdeIcon name="more-vertical" :size="15" />
            </button>
            <ActionMenu
              :open="tabMoreOpen"
              :anchor-el="tabMoreBtnRef"
              align="end"
              :items="tabMoreMenuItems"
              :min-width="214"
              @close="tabMoreOpen = false"
            />
          </div>
        </div>

        <div v-show="!editorCollapsed" class="editor-workspace-wrap">
        <!-- Inline Docked Studio Workspace Host (Non-Blocking Center Tab) -->
        <DockedWorkspaceHost
          v-if="workspaceTabs.activeDockedTab.value"
          :tab="workspaceTabs.activeDockedTab.value"
          :connections="connections"
          :databases-by-profile="databasesByProfile"
          :tables-by-key="tablesByKey"
          :columns-by-key="columnsByKey"
          :indexes-by-key="indexesByKey"
          :foreign-keys-by-key="foreignKeysByKey"
          :workspace-dir="activeProject?.rootDir || mountedDir || workspaceInfo?.workspaceDir || ''"
          :busy="busy"
          @close-tab="workspaceTabs.closeStudioTab"
          @back-to-console="workspaceTabs.activateSqlConsole"
          @popout-floating="handlePopoutStudioTabToFloating"
          @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
          @query-table="(prof, db, tbl) => { workspaceTabs.activateSqlConsole(); handleQueryTop100(prof, db, tbl); }"
          @send-sql-to-editor="(sql, pid, db) => handleSendToolSqlToEditor(sql, pid, db)"
          @run-statements="handleRunWholeDbOrErdStatements"
          @open-virtual-result-tab="handleOpenVirtualResultTab"
          @open-file="(fp) => void openLocalFileByPath(fp)"
        />
        <template v-else>
        <!-- Contextual Editor Sub-Toolbar -->
        <div v-if="activeTab" class="editor-subbar">
          <div class="subbar-group subbar-left">
            <template v-if="activeTab.cursor.selectedText.trim()">
              <button
                class="btn btn-sm btn-primary"
                style="flex-shrink: 0; white-space: nowrap; font-variant-numeric: tabular-nums"
                :disabled="busy || !activeProfile"
                :title="`${t('runSelected')} (${activeTab.cursor.selectedChars} 字符 · ${keymap.getDisplay('runCurrent')})`"
                @click="runActiveEditor(false)"
              >
                {{ locale === 'zh-CN' ? '执行选中' : 'Run Sel' }} ({{ activeTab.cursor.selectedChars }})
              </button>
              <button
                class="icon-btn compact"
                style="flex-shrink: 0"
                title="将选中的多行/逗号 ID 列表一键转为 SQL IN (...) 条件"
                @click="handleConvertSelectionToIn"
              >
                转 IN (...)
              </button>
            </template>

            <template v-if="isMarkdownTab">
              <div class="apple-segmented" style="flex: 0 0 auto; width: auto">
                <button
                  class="apple-seg-btn"
                  style="flex: 0 0 auto; padding: 0 9px; height: 22px; font-size: 11.5px"
                  :class="{ active: activeTab.mdViewMode === 'source' }"
                  @click="activeTab.mdViewMode = 'source'"
                >
                  {{ t('mdSourceOnly') }}
                </button>
                <button
                  class="apple-seg-btn"
                  style="flex: 0 0 auto; padding: 0 9px; height: 22px; font-size: 11.5px"
                  :class="{ active: activeTab.mdViewMode === 'split' }"
                  @click="activeTab.mdViewMode = 'split'"
                >
                  {{ t('mdSplitPreview') }}
                </button>
                <button
                  class="apple-seg-btn"
                  style="flex: 0 0 auto; padding: 0 9px; height: 22px; font-size: 11.5px"
                  :class="{ active: activeTab.mdViewMode === 'preview' }"
                  @click="activeTab.mdViewMode = 'preview'"
                >
                  {{ t('mdPreviewOnly') }}
                </button>
              </div>

              <select
                v-if="activeMdBlocks.length > 0"
                class="subbar-select"
                style="max-width: 220px"
                @change="onMdBlockJump"
              >
                <option value="-1">
                  {{ t('mdSqlBlocks') }} ({{ activeMdBlocks.length }}) — 跳转
                </option>
                <option v-for="blk in activeMdBlocks" :key="blk.index" :value="blk.index">
                  #{{ blk.index + 1 }} {{ blk.title || blk.language }} (L{{ blk.startLine }}-L{{ blk.endLine }})
                </option>
              </select>

              <span class="subbar-path-hint" :title="t('mdRunHint')">
                {{ t('mdRunHint') }}
              </span>
            </template>

            <template v-else-if="!activeTab.cursor.selectedText.trim()">
              <button
                type="button"
                class="oi-icon-btn oi-run-play-btn"
                :disabled="busy || !activeProfile"
                :title="`${t('runCurrent')} (${keymap.getDisplay('runCurrent')})`"
                :aria-label="t('runCurrent')"
                @click="runActiveEditor(false)"
              >
                <IdeIcon name="play-outline" :size="15" />
              </button>
              <button
                type="button"
                class="oi-icon-btn"
                :disabled="busy || !activeProfile"
                :title="`${t('runAll')} (${keymap.getDisplay('runAll')})`"
                :aria-label="t('runAll')"
                @click="runActiveEditor(true)"
              >
                <IdeIcon name="play-all" :size="14" />
              </button>
              <span class="oi-subbar-sep" />
              <span
                class="subbar-path-hint"
                :title="formatSubbarPathTitle(activeTab)"
              >
                {{ formatSubbarPathLabel(activeTab) }}
              </span>
            </template>
          </div>

          <div class="subbar-group subbar-right" role="toolbar" aria-label="编辑器快捷操作">
            <button
              v-if="canUseGovernanceActions && !isMarkdownTab"
              class="oi-chip-btn is-accent"
              :disabled="busy || pacerOneClickSubmitting || !activeTab"
              :title="
                activeCustomGovernancePlugin
                  ? `按插件配置自动填充默认参数并一键提交至「${activeCustomGovernancePlugin.name}」`
                  : '自动填充默认变更说明/类型/回滚建议并一键提交审核（SIT/UAT 等非生产环境支持免审直通留痕）'
              "
              @click="handleOneClickSubmitAudit"
            >
              {{ pacerOneClickSubmitting ? '提交中...' : '⚡ 提审' }}
            </button>

            <button
              v-if="!isMarkdownTab"
              type="button"
              class="ai-assist-trigger-btn"
              :class="{ active: inlineAiDiffVisible }"
              title="行内 AI SQL 改写与红绿差异对比 (Ctrl+I · Tab 接受 / Esc 取消)"
              @click="openInlineAiDiffRewrite()"
            >
              <IdeIcon name="sparkle" :size="13" />
              <span>AI 改写</span>
            </button>

            <button
              v-if="!isMarkdownTab"
              type="button"
              class="ai-assist-trigger-btn"
              :class="{ active: aiAssistantVisible }"
              title="AI SQL 智能助手（仅发送表结构 DDL，自然语言生成 / 报错修复 / 性能调优）"
              @click="openAiSqlAssistant(lastSqlErrorMessage ? 'fix_error' : 'text_to_sql')"
            >
              <IdeIcon name="sparkle" :size="13" />
              <span>AI 助手</span>
            </button>

            <button
              v-if="!isMarkdownTab"
              type="button"
              class="oi-icon-btn"
              :disabled="busy || !activeTab"
              :title="`${t('formatSql')} (${keymap.getDisplay('formatSql')})`"
              :aria-label="t('formatSql')"
              @click="formatActiveSql"
            >
              <IdeIcon name="format" :size="15" />
            </button>

            <div class="explain-split-wrap" @click.stop>
              <button
                type="button"
                class="oi-icon-btn"
                :disabled="busy || !activeTab"
                :title="`按当前数据源方言 (${activeExplainMeta.dialectLabel}) 在新控制台生成对应执行计划 SQL`"
                aria-label="生成执行计划"
                @click="handleGenerateExplainPlan('standard', 'new-console')"
              >
                <IdeIcon name="plan" :size="15" />
              </button>
              <button
                type="button"
                class="oi-icon-btn xs"
                :class="{ active: openMenu === 'explain-plan' }"
                :disabled="busy || !activeTab"
                title="选择执行计划模式（标准 / ANALYZE / 详细 / 插入当前编辑器 / 直接执行）"
                aria-label="选择执行计划模式"
                @click="openMenu = openMenu === 'explain-plan' ? null : 'explain-plan'"
              >
                <span style="font-size: 10px">▾</span>
              </button>
              <div
                v-if="openMenu === 'explain-plan'"
                class="dropdown-menu align-right explain-plan-menu"
              >
                <div class="explain-menu-head">
                  {{ activeExplainMeta.dialectLabel }} · 生成执行计划 SQL
                </div>
                <button
                  v-for="opt in activeExplainMeta.options"
                  :key="opt.mode"
                  class="dropdown-item"
                  :title="opt.description"
                  @click="handleGenerateExplainPlan(opt.mode, 'new-console')"
                >
                  <span style="display: inline-flex; align-items: center; gap: 6px">
                    <span>{{ opt.label }}</span>
                    <span v-if="opt.executesQuery" class="explain-exec-badge">实际执行</span>
                  </span>
                  <span class="shortcut-hint">{{ opt.shortSyntax }}</span>
                </button>
                <div class="dropdown-sep" />
                <button
                  class="dropdown-item"
                  :disabled="!activeTab || activeTab.readOnly || isMarkdownTab"
                  @click="handleGenerateExplainPlan('standard', 'insert-editor')"
                >
                  <span>插入到当前编辑器末尾</span>
                </button>
                <button
                  class="dropdown-item"
                  @click="handleGenerateExplainPlan('standard', 'copy')"
                >
                  <span>复制 {{ activeExplainMeta.dialectLabel }} 执行计划 SQL</span>
                </button>
                <template v-if="activeExplainMeta.canRunDirectly && activeProfile">
                  <div class="dropdown-sep" />
                  <button
                    class="dropdown-item"
                    @click="handleGenerateExplainPlan('standard', 'run')"
                  >
                    <span>直接生成并运行 ({{ activeExplainMeta.options[0].shortSyntax }})</span>
                  </button>
                  <button
                    v-if="
                      activeExplainAnalyzeOption &&
                      activeExplainAnalyzeOption.shortSyntax !== activeExplainMeta.options[0].shortSyntax
                    "
                    class="dropdown-item"
                    :title="activeExplainAnalyzeOption.description"
                    @click="handleGenerateExplainPlan('analyze', 'run')"
                  >
                    <span style="display: inline-flex; align-items: center; gap: 6px">
                      <span>直接生成并运行 ({{ activeExplainAnalyzeOption.shortSyntax }})</span>
                      <span
                        v-if="activeExplainAnalyzeOption.executesQuery"
                        class="explain-exec-badge"
                      >
                        实际执行
                      </span>
                    </span>
                  </button>
                </template>
              </div>
            </div>

            <select
              :value="maxRowsLimit === null ? '0' : String(maxRowsLimit)"
              class="subbar-select"
              :title="`${t('maxRows')}（默认 100；与 sel + Tab 查询条数联动）`"
              @change="setMaxRowsLimit(($event.target as HTMLSelectElement).value)"
            >
              <option value="100">100 行</option>
              <option value="500">500 行</option>
              <option value="1000">1000 行</option>
              <option value="5000">5000 行</option>
              <option value="0">{{ t('unlimited') }}</option>
            </select>

            <select
              :value="queryTimeoutSec"
              class="subbar-select"
              title="单次 SQL 执行超时限制（超时自动取消并释放连接）"
              @change="setQueryTimeoutSec(Number(($event.target as HTMLSelectElement).value) || 0)"
            >
              <option :value="0">超时: 不限</option>
              <option :value="15">15s</option>
              <option :value="30">30s</option>
              <option :value="60">60s</option>
              <option :value="300">5min</option>
            </select>

            <div
              v-if="activeProfile && !isRedisProfile(activeProfile) && !isMarkdownTab"
              class="tx-bar-group"
            >
              <button
                class="icon-btn compact"
                :class="{ active: sessionIsolationMode === 'per-console' }"
                title="切换连接会话模式：独立会话（每控制台独立事务与连接）/ 共享会话"
                @click="toggleSessionIsolationMode"
              >
                {{ sessionIsolationMode === 'per-console' ? '独立会话' : '共享会话' }}
              </button>
              <button
                v-if="activeSessionSearchPath.length > 0 || activeEngineKey === 'postgres' || activeEngineKey === 'oracle'"
                class="icon-btn compact"
                title="设置当前会话的多 Schema 搜索路径 (search_path)"
                @click="handlePromptSessionSearchPath"
              >
                路径: {{ activeSessionSearchPath.length > 0 ? activeSessionSearchPath.join(',') : (activeTab?.dbName || 'public') }}
              </button>
              <button
                class="icon-btn compact"
                :class="{ active: activeTxStatus.manualMode }"
                title="切换当前连接会话的事务模式：自动提交 (Auto) / 手动提交 (Manual)"
                @click="handleToggleTransactionMode"
              >
                事务: {{ activeTxStatus.manualMode ? '手动' : '自动' }}
              </button>
              <template v-if="activeTxStatus.manualMode || activeTxStatus.inTransaction">
                <span v-if="activeTxStatus.inTransaction" class="pill pill-test">
                  未提交 {{ activeTxStatus.pendingStatements }}
                </span>
                <span
                  v-if="activeTxStatus.inTransaction && activeTxElapsedSec > 0"
                  class="tx-lock-timer"
                  :class="{
                    'is-warn': activeTxElapsedSec >= 60 && activeTxElapsedSec < 180,
                    'is-danger': activeTxElapsedSec >= 180,
                  }"
                  title="当前手动事务已持续时间，长事务持锁可能导致业务阻塞，请及时 Commit 或 Rollback"
                >
                  持锁 {{ formatTxElapsed(activeTxElapsedSec) }}
                </span>
                <button
                  class="icon-btn compact"
                  style="color: var(--run-green-bright)"
                  :disabled="!activeTxStatus.inTransaction || busy"
                  title="提交当前手动事务 (COMMIT)"
                  @click="handleCommitTransaction"
                >
                  Commit
                </button>
                <button
                  class="icon-btn compact"
                  style="color: var(--prod)"
                  :disabled="!activeTxStatus.inTransaction || busy"
                  title="回滚当前手动事务 (ROLLBACK)"
                  @click="handleRollbackTransaction"
                >
                  Rollback
                </button>
              </template>
            </div>

            <button
              type="button"
              class="oi-icon-btn"
              :class="{ active: isTabDirty(activeTab) }"
              :disabled="!isTabDirty(activeTab) && Boolean(activeTab.path)"
              :title="`${t('btnSave')} (${keymap.getDisplay('saveFile')})`"
              :aria-label="t('btnSave')"
              @click="saveActiveTab(false)"
            >
              <IdeIcon name="save" :size="15" />
            </button>

            <button
              ref="subbarMoreBtnRef"
              type="button"
              class="oi-icon-btn subbar-more-btn"
              :class="{ active: openMenu === 'subbar-more' || Boolean(splitTab) }"
              aria-label="更多编辑器操作"
              aria-haspopup="menu"
              :aria-expanded="openMenu === 'subbar-more'"
              title="更多编辑器操作（存入文档、分屏对比、定位文件、SQL 静态检查）"
              @click.stop="openMenu = openMenu === 'subbar-more' ? null : 'subbar-more'"
            >
              <IdeIcon name="more-horizontal" :size="15" />
              <span
                v-if="astAnalysis && astAnalysis.statements.reduce((a, s) => a + s.warnings.length, 0) > 0"
                class="subbar-warn-dot"
                title="存在 SQL 静态检查提示"
              />
            </button>
            <ActionMenu
              :open="openMenu === 'subbar-more'"
              :anchor-el="subbarMoreBtnRef"
              align="end"
              :items="subbarMoreMenuItems"
              :min-width="224"
              @close="openMenu = null"
            />
          </div>
        </div>

        <!-- PROD Environment Guard Banner -->
        <div v-if="activeTab && activeProfile?.env === 'PROD'" class="prod-env-ribbon">
          <span>当前连接属于 <strong>PROD 生产环境</strong>（{{ activeProfile.name }}），DML/DDL 变更将弹出二次确认</span>
          <span style="opacity: 0.85">{{ activeTab.dbName ? `目标库: ${activeTab.dbName}` : '' }}</span>
        </div>

        <!-- Split Editor + Safe Markdown Preview -->
        <div
          v-if="activeTab"
          class="editor-split-area"
          :style="splitTab && splitEditorDirection === 'down' ? { flexDirection: 'column' } : undefined"
        >
          <div
            v-show="!isMarkdownTab || activeTab.mdViewMode !== 'preview'"
            class="editor-pane"
          >
            <InlineAiSqlDiffBar
              v-if="!isMarkdownTab"
              :visible="inlineAiDiffVisible"
              :dialect="activeEngineKey"
              :selected-sql="inlineAiDiffSelectedSql || activeTab.cursor.selectedText"
              :full-sql="activeTab.content"
              :schema-ddl-context="activeSchemaDdlContext"
              :last-error-message="lastSqlErrorMessage"
              @accept="handleAcceptInlineAiDiff"
              @dismiss="inlineAiDiffVisible = false"
              @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
            />
            <CodeEditor
              :key="activeTab.id"
              ref="editorRef"
              :model-value="activeTab.content"
              :file-kind="activeTab.fileKind"
              :engine-key="activeEngineKey"
              :theme="theme"
              :read-only="activeTab.readOnly"
              :font-size="editorFontSize"
              :word-wrap="editorWordWrap"
              :insert-hints="editorInsertHints"
              :show-inlay-hints="editorInlayHints"
              :vim-mode="editorVimMode"
              :schema-map="activeSchemaMap"
              :column-meta-map="activeColumnMetaMap"
              :table-comment-map="activeTableCommentMap"
              :foreign-key-map="activeForeignKeyMap"
              :file-path="activeTab.path"
              :total-bytes="activeTab.byteSize"
              :error-diagnostic="errorDiagnosticByTab[activeTab.id] ?? null"
              :max-rows-limit="maxRowsLimit"
              @update:model-value="updateTabContent"
              @cursor-change="handleCursorChange"
              @run-shortcut="runActiveEditor"
              @run-statement="handleRunGutterStatement(activeTab, $event)"
              @run-pinned="handleRunGutterPinned(activeTab, $event)"
              @visual-explain="(p) => openDataGripPowerModal('explain', { sql: p.sql })"
              @find-usages="(p) => openDataGripPowerModal('usages-rename', { objectName: p.symbolName || '', tableName: p.tableName || p.symbolName || '' })"
              @safe-rename-db="(p) => openDataGripPowerModal('usages-rename', { objectName: p.symbolName || '', tableName: p.tableName || p.symbolName || '', columnName: p.symbolKind === 'column' ? (p.symbolName || '') : '' })"
              @vim-mode-status="(m) => { vimModeStatus = m; }"
              @goto-table="handleGotoTableFromEditor"
              @goto-definition="handleGotoDefinitionFromEditor"
              @open-ai-assistant="(p) => openAiSqlAssistant(p.mode, p)"
              @inline-ai-rewrite="openInlineAiDiffRewrite"
              @open-local-history="openLocalHistoryForActiveTab"
              @open-split-compare="toggleSplitEditor"
              @open-formatter-profile="sqlFormatterProfileVisible = true"
              @explain-shortcut="runExplainActive"
              @save-shortcut="saveActiveTab(false)"
              @format-shortcut="formatActiveSql"
              @run-md-block="runMarkdownBlock"
              @explain-md-block="explainMarkdownBlock"
              @open-md-block-console="openMarkdownBlockInConsole"
              @ensure-schema-loaded="handleEnsureActiveSchemaLoaded"
              @table-picked="handleEditorTablePicked"
            />
          </div>

          <!-- XSS-safe Interactive Markdown Preview Pane (zero v-html) -->
          <div
            v-if="isMarkdownTab && activeTab.mdViewMode !== 'source'"
            ref="mdPreviewPaneRef"
            class="md-preview-pane"
          >
            <template v-for="(seg, idx) in activeMdSegments" :key="idx">
              <component
                :is="`h${Math.min(seg.level, 4)}`"
                v-if="seg.kind === 'heading'"
                style="cursor: pointer"
                :title="activeTab.mdViewMode === 'preview' ? '点击切至分屏并跳转到源码行' : '点击跳转到源码行'"
                @click="handleMdHeadingClick(seg.line)"
              >
                {{ seg.text }}
              </component>

              <hr
                v-else-if="seg.kind === 'hr'"
                style="border: none; border-top: 1px solid var(--border); margin: 12px 0"
              />

              <blockquote v-else-if="seg.kind === 'blockquote'">
                {{ seg.text }}
              </blockquote>

              <ul v-else-if="seg.kind === 'list'" style="margin: 6px 0; padding-left: 20px">
                <li v-for="(item, liIdx) in seg.items" :key="liIdx">{{ item }}</li>
              </ul>

              <div v-else-if="seg.kind === 'table'" class="md-table-wrap">
                <table class="md-preview-table">
                  <thead>
                    <tr>
                      <th v-for="(hdr, hIdx) in seg.headers" :key="hIdx">{{ hdr }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(row, rIdx) in seg.rows" :key="rIdx">
                      <td v-for="(cell, cIdx) in row" :key="cIdx">{{ cell }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <p v-else-if="seg.kind === 'paragraph'" style="margin: 6px 0; white-space: pre-wrap">
                {{ seg.text }}
              </p>

              <!-- Interactive Runnable SQL Card -->
              <div
                v-else-if="seg.kind === 'sql-code'"
                class="md-sql-card"
                :class="{ 'md-sql-card-flash': highlightedMdBlockIdx === seg.block.index }"
                :data-md-block-idx="seg.block.index"
              >
                <div class="md-sql-card-head">
                  <span>
                    SQL 块 #{{ seg.block.index + 1 }} · {{ seg.block.language.toUpperCase() }}
                    · L{{ seg.block.startLine }}-L{{ seg.block.endLine }}
                  </span>
                  <div style="display: flex; gap: 5px">
                    <button
                      class="cm-md-sql-lens-btn"
                      :disabled="busy || !activeProfile"
                      @click="runMarkdownBlock(seg.block)"
                    >
                      {{ t('runBlock') }}
                    </button>
                    <button
                      class="cm-md-sql-lens-btn secondary"
                      :disabled="busy || !activeProfile"
                      @click="explainMarkdownBlock(seg.block)"
                    >
                      EXPLAIN
                    </button>
                    <button
                      class="cm-md-sql-lens-btn secondary"
                      @click="openMarkdownBlockInConsole(seg.block)"
                    >
                      控制台打开
                    </button>
                    <button
                      class="cm-md-sql-lens-btn secondary"
                      title="复制此 SQL 块"
                      @click="copyText(seg.block.sql)"
                    >
                      复制
                    </button>
                  </div>
                </div>
                <pre>{{ seg.block.sql }}</pre>
              </div>

              <div v-else-if="seg.kind === 'code'" class="md-sql-card">
                <div class="md-sql-card-head">
                  <span>{{ seg.language }}</span>
                  <button
                    class="cm-md-sql-lens-btn secondary"
                    title="复制代码内容"
                    @click="copyText(seg.text)"
                  >
                    复制
                  </button>
                </div>
                <pre>{{ seg.text }}</pre>
              </div>
            </template>
          </div>

          <!-- Split Dual-Pane Secondary SQL Editor (Extracted SplitEditorPane) -->
          <SplitEditorPane
            v-if="splitTab && splitTabId && (!isMarkdownTab || activeTab.mdViewMode === 'source')"
            :tabs="tabs"
            :split-tab-id="splitTabId"
            :direction="splitEditorDirection"
            :engine-key="activeEngineKey"
            :theme="theme"
            :font-size="editorFontSize"
            :word-wrap="editorWordWrap"
            :insert-hints="editorInsertHints"
            :show-inlay-hints="editorInlayHints"
            :vim-mode="editorVimMode"
            :schema-map="activeSchemaMap"
            :column-meta-map="activeColumnMetaMap"
            :table-comment-map="activeTableCommentMap"
            :error-diagnostic="errorDiagnosticByTab[splitTab.id] ?? null"
            :max-rows-limit="maxRowsLimit"
            :busy="busy"
            :active-tab-content="activeTab.content"
            :active-tab-title="activeTab.title"
            @update:split-tab-id="splitTabId = $event"
            @update:content="(p) => updateTabContentByTarget(tabs.find((t) => t.id === p.tabId), p.content)"
            @cursor-change="handleSplitCursorChange"
            @toggle-direction="toggleSplitEditorDirection"
            @run-split="runSplitEditor"
            @run-statement="handleRunSplitStatement"
            @goto-table="handleGotoTableFromEditor"
            @close="splitTabId = null"
          />
        </div>

        <!-- Empty Editor State (when all console / file tabs are closed) -->
        <div v-else class="editor-empty-workspace">
          <span class="editor-empty-title">没有打开的 SQL 控制台或文档</span>
          <div class="editor-empty-shortcuts">
            <span>新建查询控制台</span>
            <span><kbd>{{ keymap.getDisplay('newConsole') }}</kbd></span>
            <span>打开 .md / .sql 文件</span>
            <span><kbd>{{ keymap.getDisplay('openFile') }}</kbd></span>
            <span>恢复刚关闭的标签页</span>
            <span><kbd>{{ keymap.getDisplay('reopenTab') }}</kbd></span>
            <span>随处搜索 / 快捷键配置</span>
            <span><kbd>{{ keymap.getDisplay('searchEverywhere') }}</kbd> / <kbd>{{ keymap.getDisplay('openKeymap') }}</kbd></span>
          </div>
          <div style="display: flex; gap: 8px; flex-wrap: wrap">
            <button class="btn btn-primary btn-sm" @click="createNewConsoleTab('')">
              新建查询控制台
            </button>
            <button class="btn btn-sm" @click="openFileFromDialog">
              打开本地文件
            </button>
            <button
              v-if="closedTabsStack.length > 0"
              class="btn btn-sm"
              @click="reopenLastClosedTab"
            >
              恢复刚关闭的标签页
            </button>
          </div>
        </div>
        </template>
        </div>

        <!-- Placeholder when both SQL Console and Bottom Services Panel are minimized -->
        <div v-if="editorCollapsed && !bottomVisible" class="center-both-minimized">
          <div class="center-both-minimized-title">SQL 查询控制台与底部结果面板均已收起</div>
          <div style="display: flex; gap: 8px; flex-wrap: wrap; justify-content: center">
            <button class="btn btn-primary btn-sm" @click="setEditorCollapsed(false)">
              展开 SQL 控制台
            </button>
            <button class="btn btn-sm" @click="openServiceTab('result')">
              展开结果集
            </button>
            <button class="btn btn-sm" @click="openServiceTab('output')">
              展开控制台输出
            </button>
          </div>
        </div>
        </div>

        <!-- Horizontal Resizer -->
        <div
          v-if="bottomVisible && !editorCollapsed"
          class="resizer-h"
          :class="{ dragging: draggingPane === 'bottom' }"
          @mousedown="startResize('bottom', $event)"
        />

        <!-- Bottom Services / Collapsible Docked Tool Strip Island -->
        <section
          class="services-panel oi-island"
          :class="{
            minimized: !bottomVisible,
            maximized: bottomVisible && editorCollapsed,
          }"
          :style="bottomVisible && !editorCollapsed ? { height: `${bottomHeight}px` } : undefined"
        >
          <BottomDockedToolStrip
            :active-tool="workspaceTabs.bottomDockTool.value"
            :collapsed="!bottomVisible"
            :maximized="bottomVisible && editorCollapsed"
            :connections="connections"
            :active-profile="activeProfile"
            :active-db-name="activeTab?.dbName || selectedDbName || ''"
            :active-sql="activeTab?.cursor.selectedText?.trim() || activeTab?.content || ''"
            :databases-by-profile="databasesByProfile"
            :workspace-dir="activeProject?.rootDir || mountedDir || workspaceInfo?.workspaceDir || ''"
            :active-file-path="activeTab?.path ?? null"
            :result-count="resultTabs.length"
            :error-log-count="consoleLogs.filter((l) => l.level === 'error').length"
            :busy="busy"
            @select-tool="handleSelectBottomDockTool"
            @toggle-collapse="toggleBottomMinimize"
            @toggle-maximize="toggleBottomMaximize"
            @promote-to-center="handlePromoteBottomToolToCenter"
            @kill-session="handleKillServerSession"
            @send-sql-to-editor="(sql, pid, db) => handleSendToolSqlToEditor(sql, pid, db)"
            @open-virtual-result-tab="handleOpenVirtualResultTab"
            @open-file="(fp) => void openLocalFileByPath(fp)"
            @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
          >
            <template #result-grid>
          <ResultGrid
            ref="resultGridRef"
            :projects="projects"
            :active-project-id="activeProjectId"
            :active-project-name="activeProject?.name ?? '默认项目'"
            :active-profile-name="activeProfile?.name ?? ''"
            :active-db-name="activeTab?.dbName || selectedDbName || ''"
            :connections="connections"
            :result-tabs="resultTabs"
            :active-result-tab-id="activeResultTabId"
            :active-service-tab="activeServiceTab"
            :console-logs="consoleLogs"
            :ddl-text="ddlText"
            :ddl-title="ddlTitle"
            :history-entries="historyEntries"
            :ast-analysis="astAnalysis"
            :all-foreign-keys-by-key="foreignKeysByKey"
            :executing="queryExecuting"
            :minimized="!bottomVisible"
            :maximized="bottomVisible && editorCollapsed"
            :toggle-shortcut-hint="keymap.getDisplay('toggleBottomPanel')"
            @open-virtual-fk-modal="virtualFkModalVisible = true"
            @open-data-profiling="
              (tab) =>
                openCompetitorOmniModal('profiling', {
                  profileId: tab.profileId,
                  dbName: tab.dbName,
                  tableName: tab.sourceTable || '',
                  sql: tab.sql,
                  localColumns: tab.columns,
                  localRows: tab.rows,
                })
            "
            @update:active-service-tab="openServiceTab($event)"
            @select-service-tab="handleSelectServiceTab"
            @toggle-minimize="toggleBottomMinimize"
            @toggle-maximize="toggleBottomMaximize"
            @update:active-result-tab-id="activeResultTabId = $event"
            @close-result-tab="closeResultTab"
            @toggle-pin-result-tab="togglePinResultTab"
            @close-other-result-tabs="closeOtherResultTabs"
            @load-history-sql="loadHistorySqlIntoEditor"
            @preview-grid-mutations="handlePreviewGridMutations"
            @execute-grid-sql-direct="handleExecuteGridSqlDirect"
            @resolve-table-keys="handleResolveTableKeys"
            @clear-console-logs="clearConsoleLogs"
            @run-console-sql="handleRunConsoleQuickSql"
            @send-sql-to-editor="createNewConsoleTab($event)"
            @jump-to-editor-range="handleJumpToEditorRange"
            @rerun-result="handleRerunResultTab"
            @server-query-page="handleServerQueryPage"
            @server-count-rows="handleServerCountRows"
            @jump-foreign-key="handleJumpForeignKey"
            @navigate-related-rows="handleNavigateRelatedRows"
            @open-data-diff="
              (tab) => {
                const p = connections.find((c) => c.id === tab.profileId);
                handleOpenCommercialTool('data-diff', p, tab.dbName, tab.sourceTable ?? undefined);
              }
            "
            @export-full-query="handleExportFullQuery"
            @toggle-history-pin="handleToggleHistoryPin"
            @delete-history-entry="handleDeleteHistoryEntry"
            @rerun-history-sql="handleRerunHistorySql"
            @archive-history-sql="handleArchiveHistorySql"
            @notify="handleGridNotify"
          />
            </template>
          </BottomDockedToolStrip>
        </section>
        </template>
      </main>

      <!-- Right Vertical Resizer -->
      <div
        v-if="rightTool !== null"
        class="resizer-v"
        :class="{ dragging: draggingPane === 'right' }"
        @mousedown="startResize('right', $event)"
      />

      <!-- Right Tool Window Island -->
      <section
        v-if="rightTool !== null"
        class="tool-window right oi-island"
        :style="{ width: `${rightWidth}px` }"
      >

        <FileExplorer
          v-if="rightTool === 'files' && filesDockSide === 'right'"
          ref="fileExplorerRef"
          style="flex: 1; min-height: 0"
          :active-project="activeProject"
          :mounted-dir="mountedDir"
          :root-expanded="rootDirExpanded"
          :root-entries="workspaceEntries"
          :children-by-dir="fileTreeChildren"
          :expanded-dirs="expandedFileDirs"
          :recent-files="recentFiles"
          :show-recent-files="showRecentFiles"
          :active-file-path="activeTab?.path ?? null"
          :dock-side="filesDockSide"
          :workspace-dir="workspaceInfo?.workspaceDir ?? ''"
          :show-demo-manual="showDemoManual"
          :scratches="localScratches"
          :attached-dirs="attachedExternalDirs"
          @mount-folder="mountFolderDialog"
          @bind-project-folder="handleBindProjectFolder"
          @init-project-scripts-dir="handleInitProjectScriptsDir"
          @unbind-project-folder="handleUnbindProjectFolder"
          @switch-to-project-folder="handleSwitchToProjectFolder"
          @open-workspace-dir="openWorkspaceDirInTree"
          @toggle-root-dir="toggleRootDirExpanded"
          @close-mounted-dir="closeMountedDir"
          @toggle-dir="toggleFileDir"
          @collapse-all-dirs="collapseAllFileDirs"
          @open-file-dialog="openFileFromDialog"
          @open-file="openLocalFileByPath"
          @locate-active-file="locateActiveFileInTree"
          @reveal-path="handleRevealInExplorer"
          @toggle-dock-side="toggleFilesDockSide"
          @toggle-show-recent="toggleShowRecentFiles"
          @remove-recent-file="removeRecentFile"
          @clear-recent-files="clearRecentFiles"
          @open-demo-md="openDemoMarkdownHandbook"
          @refresh-dir="loadDirectory(mountedDir)"
          @minimize-panel="minimizeFilesPanel"
          @create-file="handleCreateWorkspaceFile"
          @create-dir="handleCreateWorkspaceDir"
          @rename-entry="handleRenameWorkspaceEntry"
          @duplicate-file="handleDuplicateWorkspaceFile"
          @delete-entry="handleDeleteWorkspaceEntry"
          @copy-path="copyText"
          @create-scratch="handleCreateScratchFile"
          @open-scratch="handleOpenScratchFile"
          @delete-scratch="handleDeleteScratchFile"
          @attach-external-dir="handleAttachExternalDir"
          @detach-external-dir="handleDetachExternalDir"
          @open-attached-dir="handleOpenAttachedDir"
          @run-sql-script-stream="(fp) => openDataGripPowerModal('sessions-stream', { scriptPath: fp })"
        />

        <!-- Structure Inspector & Extension Center (Extracted Static Component) -->
        <RightInspectorPanel
          v-else-if="rightTool === 'structure' || rightTool === 'extensions'"
          :mode="rightTool"
          :connections="connections"
          :inspected-table="inspectedTable"
          :inspected-columns="inspectedColumns"
          :inspected-indexes="inspectedIndexes"
          :inspected-foreign-keys="inspectedForeignKeys"
          :inspected-is-view="inspectedIsView"
          :pacer-session="pacerSession"
          :pacer-pending-count="pacerPendingCount"
          :pacer-syncing="pacerSyncing"
          :mcp-status="mcpStatus"
          :local-plugins="localPlugins"
          :workspace-info="workspaceInfo"
          :extensions="extensions"
          @close="rightTool = null"
          @import-table-data="handleOpenImportTableData"
          @gen-entity-code="handleOpenGenEntityCode"
          @gen-mock-data="handleGenMockData"
          @view-ddl="handleViewDdl"
          @refresh-local-plugins="refreshLocalPlugins"
          @open-pacer-workflow="openPacerWorkflow"
          @open-pacer-server="(sec) => openPacerServerModal(null, null, sec)"
          @sync-pacer-instances="handlePacerSyncInstances"
          @open-pacer-plugin-hub="openPacerPluginHub"
          @open-local-drivers="openLocalDriversModal"
          @open-mcp-server="openMcpServerModal"
          @create-sample-plugin="handleCreateSamplePlugin"
          @reveal-in-explorer="handleRevealInExplorer"
          @open-local-file="openLocalFileByPath"
        />
      </section>

      <!-- Right Vertical Tool Window Stripe (OpenIDEA Signature Rail) -->
      <aside class="oi-stripe oi-stripe-right" aria-label="右侧工具窗口栏">
        <button
          v-if="filesDockSide === 'right'"
          type="button"
          class="oi-stripe-btn"
          :class="{ active: rightTool === 'files' }"
          :title="`项目脚本文件夹 (${keymap.getDisplay('toggleFilesPanel')})`"
          aria-label="项目脚本"
          :aria-pressed="rightTool === 'files'"
          @click="rightTool = rightTool === 'files' ? null : 'files'"
        >
          <IdeIcon name="folder" :size="17" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: rightTool === 'structure' }"
          :title="`${t('toolStructure')} (${keymap.getDisplay('toggleStructurePanel')})`"
          :aria-label="t('toolStructure')"
          :aria-pressed="rightTool === 'structure'"
          @click="rightTool = rightTool === 'structure' ? null : 'structure'"
        >
          <IdeIcon name="structure" :size="17" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: mcpStatus?.running }"
          title="AI MCP 服务与安全策略..."
          aria-label="AI MCP 服务"
          @click="openMcpServerModal()"
        >
          <IdeIcon name="sparkle" :size="16" />
          <span v-if="mcpStatus?.running" class="oi-dot-indicator" />
        </button>
        <button
          type="button"
          class="oi-stripe-btn"
          :class="{ active: rightTool === 'extensions' }"
          :title="t('toolExtensions')"
          :aria-label="t('toolExtensions')"
          :aria-pressed="rightTool === 'extensions'"
          @click="rightTool = rightTool === 'extensions' ? null : 'extensions'"
        >
          <IdeIcon name="extensions" :size="17" />
        </button>
      </aside>

      <!-- Tablet / Phone Slide-over Backdrop -->
      <div
        v-if="isTabletViewport && (leftTool !== null || rightTool !== null)"
        class="responsive-drawer-backdrop"
        @click="
          leftTool = null;
          rightTool = null;
        "
      />
    </div>

    <!-- ==================== 2.5 Mobile Bottom Navigation Bar (< 768px) ==================== -->
    <nav v-if="isPhoneViewport" class="mobile-bottom-nav" aria-label="移动端视图切换">
      <button
        class="mobile-nav-btn"
        :class="{ active: mobilePane === 'database' }"
        @click="selectMobilePane('database')"
      >
        <span>数据库</span>
      </button>
      <button
        class="mobile-nav-btn"
        :class="{ active: mobilePane === 'editor' }"
        @click="selectMobilePane('editor')"
      >
        <span>编辑器</span>
      </button>
      <button
        class="mobile-nav-btn"
        :class="{ active: mobilePane === 'results' }"
        @click="selectMobilePane('results')"
      >
        <span>结果集</span>
      </button>
      <button
        class="mobile-nav-btn"
        :class="{ active: mobilePane === 'files' }"
        @click="selectMobilePane('files')"
      >
        <span>文件</span>
      </button>
      <button
        class="mobile-nav-btn"
        @click="openConnectionModal(null)"
      >
        <span>连接</span>
      </button>
    </nav>

    <!-- ==================== 3. Bottom 26px Calm Status Bar ==================== -->
    <footer class="ide-statusbar">
      <div class="status-left">
        <span
          v-if="activeProfile"
          class="pill"
          :class="
            activeProfile.env === 'PROD'
              ? 'pill-prod'
              : activeProfile.env === 'TEST'
                ? 'pill-test'
                : 'pill-dev'
          "
          style="margin-right: 6px"
        >
          {{ activeProfile.env }}
        </span>
        <button
          v-if="activeProfile && isServerProxiedProfile(activeProfile)"
          type="button"
          class="pill"
          style="
            margin-right: 6px;
            background: var(--accent-soft);
            color: var(--accent);
            border: none;
            cursor: pointer;
          "
          title="当前连接通过 Pacer 服务端纳管代理执行（点击查看或热更新服务端驱动状态）"
          @click="openPacerServerModal(null, null, 'drivers')"
        >
          服务端代理
        </button>
        <button
          v-else-if="activeProfile && getLocalDriverBadgeInfo(activeProfile)"
          type="button"
          class="pill"
          :style="
            getLocalDriverBadgeInfo(activeProfile)?.mode === 'jdbc'
              ? 'margin-right: 6px; background: var(--dev-bg); color: var(--dev); border: none; cursor: pointer'
              : 'margin-right: 6px; background: var(--test-bg); color: var(--test); border: none; cursor: pointer'
          "
          :title="`${getLocalDriverBadgeInfo(activeProfile)?.detail}（点击管理本地驱动目录）`"
          @click="openLocalDriversModal(normalizeLocalDbType(activeProfile.dbType))"
        >
          {{ getLocalDriverBadgeInfo(activeProfile)?.label }}
        </button>
        <span v-if="activeProject" class="oi-breadcrumb">
          <IdeIcon name="folder" :size="12" />
          <span>{{ activeProject.name }}</span>
          <template v-if="activeTab">
            <span class="oi-breadcrumb-sep">›</span>
            <IdeIcon :name="activeTab.fileKind === 'markdown' ? 'file-md' : 'file-sql'" :size="12" />
            <span>{{ activeTab.title }}</span>
          </template>
        </span>
        <span v-if="statusMessage" class="status-divider" />
        <span class="status-msg" :class="{ error: statusIsError }" :title="statusMessage">
          {{ busy ? '正在执行... ' : '' }}{{ statusMessage }}
        </span>
        <button
          v-if="ultimateWorkspace.frozenResultTabCount.value > 0"
          type="button"
          class="pill pill-neutral"
          style="margin-left: 8px; border: none; cursor: pointer"
          title="非活跃结果页已自动冻结以降低内存占用（点击立即重新整理离屏缓存）"
          @click="handleManualFreezeInactiveTabs"
        >
          已冻结 {{ ultimateWorkspace.frozenResultTabCount.value }} 离屏页
        </button>
      </div>

      <div v-if="activeTab" class="status-right">
        <!-- Active INSERT Column Indicator (clickable to jump between value & column) -->
        <template v-if="activeTab.cursor.insertPair">
          <button
            class="status-widget status-insert-field"
            :class="{ 'is-overflow': activeTab.cursor.insertPair.isOverflow }"
            :title="
              activeTab.cursor.insertPair.isOverflow
                ? `第 ${activeTab.cursor.insertPair.columnIndex} 项超出列数定义（共 ${activeTab.cursor.insertPair.columnCount} 列）`
                : `INSERT 字段 ${activeTab.cursor.insertPair.columnIndex}/${activeTab.cursor.insertPair.columnCount}: ${activeTab.cursor.insertPair.tableName}.${activeTab.cursor.insertPair.columnName}${activeTab.cursor.insertPair.dataType ? ` (${activeTab.cursor.insertPair.dataType})` : ''}${activeTab.cursor.insertPair.comment ? ` · ${activeTab.cursor.insertPair.comment}` : ''}（点击跳转到${activeTab.cursor.insertPair.activeSide === 'value' ? '列定义' : '对应值'}）`
            "
            @click="jumpToActiveInsertPair"
          >
            <template v-if="activeTab.cursor.insertPair.isOverflow">
              超出列数 #{{ activeTab.cursor.insertPair.columnIndex }}/{{ activeTab.cursor.insertPair.columnCount }}
            </template>
            <template v-else>
              {{ activeTab.cursor.insertPair.tableName }}.{{ activeTab.cursor.insertPair.columnName }}
              ({{ activeTab.cursor.insertPair.columnIndex }}/{{ activeTab.cursor.insertPair.columnCount }})
            </template>
          </button>
          <span class="status-divider" />
        </template>

        <!-- Cursor Position, Total Lines & Selection -->
        <button
          class="status-widget"
          title="光标位置、总行数与选区统计"
          @click="editorRef?.focus()"
        >
          {{
            t('statusLineCol', {
              line: activeTab.cursor.line,
              col: activeTab.cursor.col,
            })
          }}
          · {{ t('statusTotalLines', { count: activeTab.cursor.lineCount }) }}
          <template v-if="activeTab.cursor.selectedChars > 0">
            ·
            {{
              t('statusSelection', {
                chars: activeTab.cursor.selectedChars,
                lines: activeTab.cursor.selectedLines,
              })
            }}
          </template>
        </button>

        <span class="status-divider status-secondary" />

        <!-- Byte Size -->
        <span class="status-widget status-secondary" style="cursor: default" title="文件字节大小">
          {{ formatBytes(activeTab.byteSize) }}
        </span>

        <span class="status-divider status-secondary" />

        <!-- Line Ending Toggle -->
        <button
          class="status-widget status-secondary"
          title="点击切换行尾换行符 (CRLF / LF)"
          @click="toggleLineEndingQuick"
        >
          {{ activeTab.lineEnding }}
        </button>

        <span class="status-divider" />

        <!-- File Encoding (Clickable -> Encoding Modal) -->
        <button
          class="status-widget"
          title="点击切换文件解码编码或转换保存编码 (UTF-8 / UTF-8 BOM / GBK / UTF-16)"
          @click="activeModal = 'encoding'"
        >
          {{ activeTab.encoding }}
        </button>

        <span class="status-divider status-secondary" />

        <!-- Inlay Hints Toggle -->
        <button
          class="status-widget status-secondary"
          :style="editorInlayHints ? 'color: var(--accent)' : undefined"
          title="切换 INSERT 行内参数列名提示标签"
          @click="toggleEditorInlayHints"
        >
          Hints
        </button>

        <span class="status-divider status-secondary" />

        <!-- Vim Modal Editing Toggle -->
        <button
          class="status-widget"
          :style="editorVimMode ? 'color: var(--dev); font-weight: 600' : undefined"
          title="切换 Vim 模态编辑模式 (Normal / Insert / Visual)"
          @click="toggleEditorVimMode"
        >
          {{ editorVimMode ? `Vim · ${(vimModeStatus || 'NORMAL').toUpperCase()}` : 'Vim' }}
        </button>

        <span class="status-divider status-secondary" />

        <!-- Indentation -->
        <span class="status-widget status-secondary" style="cursor: default">
          {{ t('statusSpaces') }}
        </span>

        <span class="status-divider" />

        <!-- Stop-on-error Toggle for multi-statement scripts -->
        <button
          class="status-widget"
          :style="stopScriptOnError ? { color: 'var(--accent)', fontWeight: 600 } : { color: 'var(--test)' }"
          title="执行多条语句/整个脚本时，遇到失败是否立即停止后续语句（点击切换）"
          @click="toggleStopScriptOnError"
        >
          {{ stopScriptOnError ? t('statusStopOnError') : t('statusContinueOnError') }}
        </button>

        <span class="status-divider status-compact-hide" />

        <!-- INSERT Column Inlay Hints Toggle -->
        <button
          class="status-widget status-compact-hide"
          :style="editorInsertHints ? { color: 'var(--accent)', fontWeight: 600 } : undefined"
          title="点击开启/关闭 INSERT 语句值前的字段名内联提示"
          @click="toggleEditorInsertHints"
        >
          {{ editorInsertHints ? t('statusInsertHintsOn') : t('statusInsertHintsOff') }}
        </button>

        <span class="status-divider" />

        <!-- Word Wrap Toggle -->
        <button
          class="status-widget"
          :style="editorWordWrap ? { color: 'var(--accent)', fontWeight: 600 } : undefined"
          title="点击切换编辑器自动换行"
          @click="toggleEditorWordWrap"
        >
          {{ editorWordWrap ? t('statusWrapOn') : t('statusWrapOff') }}
        </button>

        <span class="status-divider status-compact-hide" />

        <!-- Font Size Widget -->
        <button
          class="status-widget status-compact-hide"
          :title="`编辑器字号（${keymap.getDisplay('zoomIn')} / ${keymap.getDisplay('zoomOut')} 调整，点击重置 13px）`"
          @click="setEditorFontSize(13)"
        >
          {{ editorFontSize }}px
        </button>

        <span class="status-divider" />

        <!-- Dialect / File Kind -->
        <span class="status-widget" style="cursor: default">
          {{ activeDialectLabel }}
        </span>

        <span class="status-divider status-secondary" />

        <!-- Read-Only Toggle -->
        <button
          class="status-widget status-secondary"
          title="点击切换当前标签页只读/可写状态"
          @click="activeTab.readOnly = !activeTab.readOnly"
        >
          {{ activeTab.readOnly ? t('statusReadOnly') : t('statusEditable') }}
        </button>

        <span class="status-divider" />

        <!-- App Version & Update Status Indicator -->
        <button
          class="status-widget"
          :style="
            updateCheckResult?.hasUpdate
              ? { color: 'var(--accent)', fontWeight: 600 }
              : undefined
          "
          :title="
            updateCheckResult?.hasUpdate
              ? `发现新版本 v${updateCheckResult.latestVersion}（点击查看详情并下载）`
              : `当前 Pacer 版本 v${workspaceInfo?.appVersion || '0.10.18'}（点击检查更新与服务器上报状态）`
          "
          @click="handleOpenUpdateModal(true)"
        >
          <span v-if="checkingUpdate">检测更新中...</span>
          <span v-else-if="updateCheckResult?.hasUpdate">
            新版本 v{{ updateCheckResult.latestVersion }}
          </span>
          <span v-else>v{{ workspaceInfo?.appVersion || '0.10.18' }}</span>
        </button>
      </div>
    </footer>

    <!-- ==================== Core & Governance Modal Mount Registry (100% Static Imports) ==================== -->
    <StudioModalMountRegistry
      :active-modal="activeModal"
      :projects="projects"
      :active-project-id="activeProjectId"
      :editing-project="editingProject"
      :editing-profile="editingProfile"
      :raw-databases-by-profile="rawDatabasesByProfile"
      :grid-sql-context="gridSqlContext"
      :encoding-modal-context="encodingModalContext"
      :danger-context="dangerContext"
      :param-context="paramContext"
      :password-profile="passwordProfile"
      :unsaved-context="unsavedContext"
      :search-items="searchItems"
      :exported-json="exportedJson"
      :shortcuts-initial-tab="shortcutsInitialTab"
      :max-rows-limit="maxRowsLimit"
      :active-engine-key="activeEngineKey"
      :connections="connections"
      :pacer-session="pacerSession"
      :local-drivers-version="localDriversVersion"
      :conn-health-by-profile="connHealthByProfile"
      :busy="busy"
      :active-tool-modal="activeToolModal"
      :tool-table-context="toolTableContext"
      :tool-db-context="toolDbContext"
      :advanced-modal-kind="advancedModalKind"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :indexes-by-key="indexesByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :routines-by-key="routinesByKey"
      :advanced-initial-profile-id="advancedInitialProfileId"
      :advanced-initial-db-name="advancedInitialDbName"
      :advanced-initial-table-name="advancedInitialTableName"
      :redis-editor-init="redisEditorInit"
      :server-monitor-visible="serverMonitorVisible"
      :server-monitor-profile="serverMonitorProfile"
      :er-diagram-visible="erDiagramVisible"
      :er-diagram-profile="erDiagramProfile"
      :er-diagram-db-name="erDiagramDbName"
      :commercial-modal-kind="commercialModalKind"
      :commercial-profile-id="commercialProfileId"
      :commercial-db-name="commercialDbName"
      :commercial-table-name="commercialTableName"
      :sql-to-doc-visible="sqlToDocVisible"
      :sql-to-doc-context="sqlToDocContext"
      :open-doc-candidates="openDocCandidates"
      :workspace-doc-candidates="workspaceDocCandidates"
      :recent-archive-docs="recentArchiveDocs"
      :sql-to-doc-saving="sqlToDocSaving"
      :sql-to-doc-error="sqlToDocError"
      :sql-to-doc-needs-reauth="sqlToDocNeedsReauth"
      :redis-expire-modal="redisExpireModal"
      :update-modal-open="updateModalOpen"
      :checking-update="checkingUpdate"
      :workspace-info="workspaceInfo"
      :update-check-result="updateCheckResult"
      :auto-check-update="autoCheckUpdate"
      :update-server-url="updateServerUrl"
      :pacer-server-modal-open="pacerServerModalOpen"
      :pacer-pending-count="pacerPendingCount"
      :pacer-server-modal-notice="pacerServerModalNotice"
      :pacer-server-modal-section="pacerServerModalSection"
      :pacer-server-preset="pacerServerPreset"
      :pacer-client-prefs="pacerClientPrefs"
      :pacer-non-prod-policy="pacerNonProdPolicy"
      :local-drivers-modal-open="localDriversModalOpen"
      :local-drivers-initial-db-type="localDriversInitialDbType"
      :mcp-server-modal-open="mcpServerModalOpen"
      :streaming-import-wizard-open="streamingImportWizardOpen"
      :streaming-import-context="streamingImportContext"
      :pacer-ticket-modal-open="pacerTicketModalOpen"
      :pacer-ticket-draft="pacerTicketDraft"
      :managed-connections="managedConnections"
      :active-custom-governance-plugin="activeCustomGovernancePlugin"
      :pacer-workflow-open="pacerWorkflowOpen"
      :pacer-workflow-focus-ticket-id="pacerWorkflowFocusTicketId"
      :pacer-workflow-initial-scope="pacerWorkflowInitialScope"
      :pacer-plugin-hub-open="pacerPluginHubOpen"
      :pacer-plugin-hub-tab="pacerPluginHubTab"
      :local-plugins="localPlugins"
      :ohos-privacy-modal-open="ohosPrivacyModalOpen"
      :ohos-legal-tab="ohosLegalTab"
      :is-ohos-env="isOhosEnv"
      :ohos-platform-info="ohosPlatformInfo"
      :locale="locale"
      :cloud-tunnel-modal-open="cloudTunnelModalOpen"
      :vector-graph-floating-visible="vectorGraphFloatingVisible"
      :vector-graph-initial-profile-id="vectorGraphInitialProfileId"
      :vector-graph-initial-db-name="vectorGraphInitialDbName"
      :vector-graph-initial-sql="vectorGraphInitialSql"
      :vector-graph-initial-tab="vectorGraphInitialTab"
      :handlers="modalRegistryHandlers"
    />

    <!-- ==================== v0.10.22 Competitive Parity Modals & Drawers ==================== -->
    <SqlParamPromptModal
      :visible="sqlParamModalOpen"
      :sql="sqlParamModalSql"
      :engine-key="sqlParamModalMeta ? engineKeyOf(sqlParamModalMeta.profile) : activeEngineKey"
      :title="sqlParamModalTitle"
      @close="
        sqlParamModalOpen = false;
        sqlParamModalMeta = null;
      "
      @execute="handleSqlParamPromptExecute"
      @copy="copyText"
    />

    <LocalHistoryModal
      :visible="localHistoryVisible"
      :doc-key="getTabHistoryDocKey(activeTab)"
      :doc-title="activeTab?.title ?? ''"
      :current-content="activeTab?.content ?? ''"
      @close="localHistoryVisible = false"
      @restore="handleRestoreLocalHistory"
      @copy="copyText"
    />

    <AiSqlAssistantDrawer
      :visible="aiAssistantVisible"
      :dialect="activeEngineKey"
      :schema-ddl-context="activeSchemaDdlContext"
      :schema-map="activeSchemaMap"
      :column-meta-map="activeColumnMetaMap"
      :current-sql="activeTab?.content ?? ''"
      :selected-sql="activeTab?.cursor.selectedText ?? ''"
      :last-error-message="lastSqlErrorMessage"
      :initial-mode="aiAssistantMode"
      @close="aiAssistantVisible = false"
      @insert-sql="handleAiInsertSql"
      @replace-selection="handleAiReplaceSelection"
      @replace-all="handleAiReplaceAll"
      @notify="setStatus($event)"
    />

    <WholeDbSchemaDiffModal
      :visible="wholeDbDiffVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :indexes-by-key="indexesByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :initial-source-profile-id="wholeDbDiffInitialSourceProfileId"
      :initial-source-db="wholeDbDiffInitialSourceDb"
      :busy="busy"
      @close="wholeDbDiffVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { wholeDbDiffVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @run-statements="handleRunWholeDbOrErdStatements"
      @notify="setStatus($event)"
    />

    <FindInDatabaseModal
      :visible="findInDbVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :initial-profile-id="findInDbInitialProfileId"
      :initial-db-name="findInDbInitialDb"
      @close="findInDbVisible = false"
      @locate-row="handleFindInDbLocateRow"
      @send-sql-to-editor="(sql, pid, db) => { findInDbVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @notify="setStatus($event)"
    />

    <UserPrivilegeModal
      :visible="userPrivilegeVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :initial-profile-id="userPrivilegeInitialProfileId"
      :initial-db-name="userPrivilegeInitialDb"
      :busy="busy"
      @close="userPrivilegeVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { userPrivilegeVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @notify="setStatus($event)"
    />

    <MockDataModal
      :visible="mockDataVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :initial-profile-id="mockDataInitialProfileId"
      :initial-db-name="mockDataInitialDb"
      :initial-table-name="mockDataInitialTable"
      :busy="busy"
      @close="mockDataVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { mockDataVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @data-inserted="(pid, db, tbl, cnt) => setStatus(`已向 ${db}.${tbl} 成功写入 ${cnt} 行仿真测试数据`)"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
    />

    <BackupRestoreModal
      :visible="backupRestoreVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :routines-by-key="routinesByKey"
      :initial-profile-id="backupRestoreInitialProfileId"
      :initial-db-name="backupRestoreInitialDb"
      :initial-tab="backupRestoreInitialTab"
      :busy="busy"
      @close="backupRestoreVisible = false"
      @restored="handleBackupRestored"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
    />

    <AutomationTasksModal
      :visible="automationTasksVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="activeProfile?.id ?? ''"
      :initial-db-name="activeTab?.dbName || selectedDbName || ''"
      @close="automationTasksVisible = false"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
    />

    <CommandPaletteModal
      :visible="commandPaletteVisible"
      :actions="commandPaletteActions"
      :symbols="searchEverywhereSymbols"
      :files="searchEverywhereFiles"
      @close="commandPaletteVisible = false"
      @execute="handleExecuteCommandPaletteAction"
      @select-symbol="handleSelectSearchEverywhereSymbol"
      @select-file="handleSelectSearchEverywhereFile"
    />

    <!-- ==================== v0.10.24 Full DataGrip Parity Workstation Modal ==================== -->
    <DataGripPowerModals
      :mode="datagripModalMode"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :indexes-by-key="indexesByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :routines-by-key="routinesByKey"
      :initial-profile-id="datagripModalProfileId"
      :initial-db-name="datagripModalDbName"
      :initial-table-name="datagripModalTableName"
      :initial-object-name="datagripModalObjectName"
      :initial-column-name="datagripModalColumnName"
      :initial-sql="datagripModalSql"
      :initial-script-path="datagripModalScriptPath"
      :initial-selection-text="datagripModalSelectionText"
      :workspace-dir="workspaceInfo?.workspaceDir ?? ''"
      :clipboard-entries="clipboardHistory"
      @close="datagripModalMode = 'none'"
      @notify="(msg, lvl) => setStatus(msg, lvl === 'error')"
      @jump-to-usage="handleJumpToUsageHit"
      @execute-refactor-sql="handleExecuteRefactorSql"
      @open-sql-in-console="(p) => { datagripModalMode = 'none'; handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || ''); }"
      @paste-clipboard-text="handlePasteClipboardHistoryText"
      @open-virtual-result-tab="handleOpenVirtualResultTab"
      @sessions-changed="activeProfile && refreshTransactionStatus(activeProfile.id, activeTab?.id)"
    />

    <!-- ==================== v0.10.25 Full Competitor Parity Omni Modal ==================== -->
    <CompetitorOmniModal
      :visible="competitorOmniVisible"
      :initial-tab="competitorOmniInitialTab"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :initial-profile-id="competitorOmniProfileId"
      :initial-db-name="competitorOmniDbName"
      :initial-table-name="competitorOmniTableName"
      :initial-sql="competitorOmniSql"
      :local-grid-columns="competitorOmniLocalColumns"
      :local-grid-rows="competitorOmniLocalRows"
      @close="competitorOmniVisible = false"
      @notify="(msg, lvl) => setStatus(msg, lvl === 'error')"
      @open-sql-in-console="(p) => { competitorOmniVisible = false; handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || ''); }"
      @open-virtual-result-tab="(p) => { competitorOmniVisible = false; handleOpenVirtualResultTab(p); }"
    />

    <!-- ==================== v0.10.26 Ultimate Parity Modals (100% Static Imports) ==================== -->
    <SqlNotebookModal
      :visible="ultimateWorkspace.sqlNotebookVisible.value"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="ultimateWorkspace.sqlNotebookProfileId.value"
      :initial-db-name="ultimateWorkspace.sqlNotebookDbName.value"
      :initial-sql="ultimateWorkspace.sqlNotebookInitialSql.value"
      @close="ultimateWorkspace.sqlNotebookVisible.value = false"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
      @open-sql-in-console="(p) => { ultimateWorkspace.sqlNotebookVisible.value = false; handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || ''); }"
      @open-virtual-result-tab="(p) => { ultimateWorkspace.sqlNotebookVisible.value = false; handleOpenVirtualResultTab(p); }"
    />

    <WorkspaceGitModal
      :visible="ultimateWorkspace.workspaceGitVisible.value"
      :workspace-path="ultimateWorkspace.workspaceGitPath.value"
      :active-file-path="ultimateWorkspace.workspaceGitActiveFile.value"
      @close="ultimateWorkspace.workspaceGitVisible.value = false"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
      @open-file="(fp) => void openLocalFileByPath(fp)"
    />

    <MppLakeStreamModal
      :visible="ultimateWorkspace.mppLakeStreamVisible.value"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="ultimateWorkspace.mppLakeStreamProfileId.value"
      :initial-db-name="ultimateWorkspace.mppLakeStreamDbName.value"
      :initial-tab="ultimateWorkspace.mppLakeStreamTab.value"
      @close="ultimateWorkspace.mppLakeStreamVisible.value = false"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
      @open-sql-in-console="(p) => { ultimateWorkspace.mppLakeStreamVisible.value = false; handleSendToolSqlToEditor(p.sql, p.profileId || '', p.dbName || ''); }"
      @open-virtual-result-tab="(p) => { ultimateWorkspace.mppLakeStreamVisible.value = false; handleOpenVirtualResultTab(p); }"
    />

    <!-- ==================== v0.10.23 Competitive Parity Modals ==================== -->
    <VisualQueryBuilderModal
      :visible="visualQueryBuilderVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :tables-by-key="tablesByKey"
      :columns-by-key="columnsByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      :initial-profile-id="visualQueryBuilderProfileId"
      :initial-db-name="visualQueryBuilderDbName"
      @close="visualQueryBuilderVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { visualQueryBuilderVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @run-sql="handleRunVisualBuilderSql"
      @notify="setStatus($event)"
    />

    <BiDashboardModal
      :visible="biDashboardVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="activeProfile?.id ?? ''"
      :initial-db-name="activeTab?.dbName || selectedDbName || ''"
      @close="biDashboardVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { biDashboardVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
    />

    <RoutineDesignerProfilerModal
      :visible="routineProfilerVisible"
      :connections="connections"
      :databases-by-profile="databasesByProfile"
      :initial-profile-id="activeProfile?.id ?? ''"
      :initial-db-name="activeTab?.dbName || selectedDbName || ''"
      :initial-sql="routineProfilerInitialSql"
      :initial-tab="routineProfilerInitialTab"
      @close="routineProfilerVisible = false"
      @send-sql-to-editor="(sql, pid, db) => { routineProfilerVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @run-statements="handleRunWholeDbOrErdStatements"
      @notify="(msg, isErr) => setStatus(msg, Boolean(isErr))"
    />

    <VirtualFkDictModal
      :visible="virtualFkModalVisible"
      :available-tables="
        activeProfile && (activeTab?.dbName || selectedDbName)
          ? (tablesByKey[`${activeProfile.id}:${activeTab?.dbName || selectedDbName}`] ?? []).map((t) => t.name)
          : []
      "
      :current-table="inspectedTable?.tableName ?? null"
      :current-columns="
        inspectedTable
          ? (columnsByKey[`${inspectedTable.profileId}:${inspectedTable.dbName}:${inspectedTable.tableName}`] ?? [])
          : []
      "
      @close="virtualFkModalVisible = false"
      @updated="setStatus('已更新虚拟外键与字段枚举字典，网格与 ER 图已实时生效')"
      @notify="setStatus($event)"
    />

    <SqlFormatterProfileModal
      :visible="sqlFormatterProfileVisible"
      :sample-sql="activeTab?.content || undefined"
      @close="sqlFormatterProfileVisible = false"
      @saved="(p) => setStatus(`已保存 SQL 格式化规范「${p.presetName}」`)"
      @apply-to-editor="handleApplySqlFormatterProfile"
      @notify="setStatus($event)"
    />

    <!-- Editor Tab Right-Click Context Menu -->
    <div
      v-if="tabCtxMenu.visible && tabCtxTab"
      class="context-menu"
      :style="{ left: `${tabCtxMenu.x}px`, top: `${tabCtxMenu.y}px`, zIndex: 95 }"
      @click.stop
    >
      <button
        class="dropdown-item"
        @click="
          tabCtxMenu.visible = false;
          closeEditorTab(tabCtxTab.id);
        "
      >
        <span>关闭</span>
        <span class="shortcut-hint">{{ keymap.getDisplay('closeTab') }}</span>
      </button>
      <button
        class="dropdown-item"
        :disabled="tabs.length <= 1"
        @click="
          tabCtxMenu.visible = false;
          closeOtherTabs(tabCtxTab.id);
        "
      >
        <span>关闭其他标签页</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          tabCtxMenu.visible = false;
          closeAllTabs();
        "
      >
        <span>关闭所有标签页</span>
      </button>
      <button
        class="dropdown-item"
        :disabled="tabCtxIndex <= 0"
        @click="
          tabCtxMenu.visible = false;
          closeTabsToLeft(tabCtxTab.id);
        "
      >
        <span>关闭左侧标签页</span>
      </button>
      <button
        class="dropdown-item"
        :disabled="tabCtxIndex < 0 || tabCtxIndex >= tabs.length - 1"
        @click="
          tabCtxMenu.visible = false;
          closeTabsToRight(tabCtxTab.id);
        "
      >
        <span>关闭右侧标签页</span>
      </button>
      <button
        class="dropdown-item"
        :disabled="!tabs.some((t) => !isTabDirty(t))"
        @click="
          tabCtxMenu.visible = false;
          closeUnmodifiedTabs();
        "
      >
        <span>关闭未修改的标签页</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          tabCtxMenu.visible = false;
          togglePinEditorTab(tabCtxTab);
        "
      >
        <span>{{ tabCtxTab.pinned ? '取消固定标签页' : '固定标签页 (Pin Tab)' }}</span>
      </button>
      <div class="tab-color-swatches" title="为当前标签页设置自定义颜色标记">
        <span style="font-size: 11px; color: var(--text-secondary)">颜色:</span>
        <button
          v-for="sw in TAB_COLOR_SWATCHES"
          :key="sw.label"
          type="button"
          class="tab-color-swatch"
          :class="{ active: (tabCtxTab.tabColor || '') === sw.value }"
          :style="{ background: sw.value || 'transparent' }"
          :title="sw.label"
          @click="
            setEditorTabColor(tabCtxTab, sw.value);
            tabCtxMenu.visible = false;
          "
        />
      </div>
      <div class="dropdown-sep" />
      <button
        class="dropdown-item"
        @click="
          tabCtxMenu.visible = false;
          void handleDetachTabToWindow(tabCtxTab);
        "
      >
        <span>在独立窗口打开 (多屏对比)</span>
      </button>
      <button
        class="dropdown-item"
        @click="
          tabCtxMenu.visible = false;
          activeTabId = tabCtxTab.id;
          openLocalHistoryForActiveTab();
        "
      >
        <span>查看本地版本历史...</span>
      </button>
      <div class="dropdown-sep" />
      <button
        class="dropdown-item"
        :disabled="closedTabsStack.length === 0"
        @click="
          tabCtxMenu.visible = false;
          reopenLastClosedTab();
        "
      >
        <span>恢复刚关闭的标签页</span>
        <span class="shortcut-hint">{{ keymap.getDisplay('reopenTab') }}</span>
      </button>
      <template v-if="tabCtxTab.path">
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="
            tabCtxMenu.visible = false;
            locateFileInTreeByPath(tabCtxTab.path!);
          "
        >
          <span>在文件树中定位</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            tabCtxMenu.visible = false;
            handleRevealInExplorer(tabCtxTab.path!);
          "
        >
          <span>在{{ FILE_MANAGER_LABEL }}中定位</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            tabCtxMenu.visible = false;
            copyText(tabCtxTab.path!);
          "
        >
          <span>复制文件路径</span>
        </button>
      </template>
      <template v-else>
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="
            tabCtxMenu.visible = false;
            copyText(tabCtxTab.title);
          "
        >
          <span>复制标签页名称</span>
        </button>
      </template>
    </div>
  </div>
</template>
