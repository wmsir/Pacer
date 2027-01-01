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
import Modals, {
  type ActiveModalKind,
  type DangerModalContext,
  type EncodingModalContext,
  type ParamModalContext,
  type SearchEverywhereItem,
} from './components/Modals.vue';
import TableToolsModals, {
  type ActiveToolModalKind,
  type DbToolContext,
  type TableToolContext,
} from './components/TableToolsModals.vue';
import AdvancedToolsModals, {
  type AdvancedModalKind,
  type RedisEditorInitialData,
} from './components/AdvancedToolsModals.vue';
import ServerMonitorModal from './components/ServerMonitorModal.vue';
import ErDiagramModal from './components/ErDiagramModal.vue';
import CommercialToolsModals, {
  type CommercialModalKind,
} from './components/CommercialToolsModals.vue';
import UpdateModal from './components/UpdateModal.vue';
import PacerServerModal from './components/PacerServerModal.vue';
import LocalDriversModal from './components/LocalDriversModal.vue';
import McpServerModal from './components/McpServerModal.vue';
import ImportWizard from './components/ImportWizard.vue';
import PermissionApprovalModal from './components/PermissionApprovalModal.vue';
import PacerTicketSubmitModal, {
  type PacerTicketDraftContext,
} from './components/PacerTicketSubmitModal.vue';
import PacerWorkflowCenter from './components/PacerWorkflowCenter.vue';
import PacerPluginHubModal from './components/PacerPluginHubModal.vue';
import { buildSmartTicketDefaults, isNonProdEnv } from './utils/pacerDefaults';
import { resolvePluginFieldsForConnection } from './utils/governancePresets';
import SqlToDocModal, {
  type SqlDocCandidate,
  type SqlToDocContext,
  type SqlToDocSubmitPayload,
} from './components/SqlToDocModal.vue';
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

const stripeMoreMenuItems = computed<ActionMenuEntry[]>(() => [
  { kind: 'header', label: '侧边工具窗口' },
  {
    id: 'tw-db',
    label: t('toolDatabase'),
    icon: 'database',
    checked: leftTool.value === 'database',
    shortcut: keymap.getDisplay('toggleDbPanel'),
    run: () => {
      leftTool.value = leftTool.value === 'database' ? null : 'database';
    },
  },
  {
    id: 'tw-files',
    label: '项目脚本文件夹',
    icon: 'folder',
    checked:
      (filesDockSide.value === 'right' && rightTool.value === 'files') ||
      (filesDockSide.value === 'left' && leftTool.value === 'files'),
    shortcut: keymap.getDisplay('toggleFilesPanel'),
    run: () => toggleFilesPanel(),
  },
  {
    id: 'tw-structure',
    label: t('toolStructure'),
    icon: 'structure',
    checked: rightTool.value === 'structure',
    shortcut: keymap.getDisplay('toggleStructurePanel'),
    run: () => {
      rightTool.value = rightTool.value === 'structure' ? null : 'structure';
    },
  },
  {
    id: 'tw-snippets',
    label: t('toolSnippets'),
    icon: 'snippets',
    checked: leftTool.value === 'snippets',
    run: () => {
      leftTool.value = leftTool.value === 'snippets' ? null : 'snippets';
    },
  },
  {
    id: 'tw-extensions',
    label: t('toolExtensions'),
    icon: 'extensions',
    checked: rightTool.value === 'extensions',
    run: () => {
      rightTool.value = rightTool.value === 'extensions' ? null : 'extensions';
    },
  },
  { kind: 'separator' },
  { kind: 'header', label: '底部服务窗口' },
  {
    id: 'tw-result',
    label: '结果集',
    icon: 'services',
    checked: bottomVisible.value && activeServiceTab.value === 'result',
    shortcut: keymap.getDisplay('toggleBottomPanel'),
    run: () => openServiceTab('result'),
  },
  {
    id: 'tw-output',
    label: '控制台输出',
    checked: bottomVisible.value && activeServiceTab.value === 'output',
    run: () => openServiceTab('output'),
  },
  {
    id: 'tw-history',
    label: '执行历史',
    icon: 'history',
    checked: bottomVisible.value && activeServiceTab.value === 'history',
    run: () => openServiceTab('history'),
  },
  {
    id: 'tw-problems',
    label: 'SQL 静态检查',
    icon: 'warning',
    checked: bottomVisible.value && activeServiceTab.value === 'problems',
    run: () => openServiceTab('problems'),
  },
  { kind: 'separator' },
  { kind: 'header', label: '工具与布局' },
  {
    id: 'tw-mcp',
    label: 'AI MCP 服务与策略...',
    icon: 'sparkle',
    badge: mcpStatus.value?.running ? '运行中' : undefined,
    run: () => openMcpServerModal(),
  },
  {
    id: 'tw-drivers',
    label: '本地驱动目录 (JDBC / ODBC)...',
    icon: 'sliders',
    run: () => openLocalDriversModal(null),
  },
  {
    id: 'tw-reset',
    label: '恢复默认工作台布局',
    icon: 'refresh',
    run: () => restoreDefaultIdeLayout(),
  },
]);

const tabMoreMenuItems = computed<ActionMenuEntry[]>(() => [
  { kind: 'header', label: '控制台与标签页' },
  {
    id: 'tab-new-console',
    label: t('newConsole'),
    icon: 'plus',
    shortcut: keymap.getDisplay('newConsole'),
    run: () => createNewConsoleTab(''),
  },
  {
    id: 'tab-open-file',
    label: t('openFile'),
    icon: 'folder',
    shortcut: keymap.getDisplay('openFile'),
    run: () => void openFileFromDialog(),
  },
  {
    id: 'tab-save',
    label: t('saveFile'),
    icon: 'save',
    shortcut: keymap.getDisplay('saveFile'),
    disabled: !activeTab.value,
    run: () => void saveActiveTab(false),
  },
  { kind: 'separator' },
  {
    id: 'tab-split',
    label: splitTab.value ? '关闭右侧分屏对比' : '开启右侧分屏对比',
    icon: 'split',
    checked: Boolean(splitTab.value),
    run: () => toggleSplitEditor(),
  },
  {
    id: 'tab-detach-window',
    label: '在独立窗口打开当前标签 (多屏对比)',
    icon: 'external',
    disabled: !activeTab.value,
    run: () => {
      if (activeTab.value) void handleDetachTabToWindow(activeTab.value);
    },
  },
  {
    id: 'tab-local-history',
    label: '本地版本历史与 Diff 恢复...',
    icon: 'history',
    disabled: !activeTab.value,
    run: () => openLocalHistoryForActiveTab(),
  },
  {
    id: 'tab-demo-md',
    label: t('openDemoMd'),
    icon: 'file-md',
    run: () => void openDemoMarkdownHandbook(),
  },
  {
    id: 'tab-collapse',
    label: editorCollapsed.value ? '展开 SQL 编辑器' : '收起 SQL 编辑器',
    icon: 'hide',
    run: () => toggleEditorMinimize(),
  },
  { kind: 'separator' },
  {
    id: 'tab-close-cur',
    label: '关闭当前标签页',
    shortcut: keymap.getDisplay('closeTab'),
    disabled: !activeTab.value,
    run: () => {
      if (activeTab.value) closeEditorTab(activeTab.value.id);
    },
  },
]);

const subbarMoreMenuItems = computed<ActionMenuEntry[]>(() => {
  const tab = activeTab.value;
  const items: ActionMenuEntry[] = [
    { kind: 'header', label: '脚本与分屏' },
    {
      id: 'subbar-archive',
      label: '存入 SQL / 文档...',
      icon: 'archive',
      disabled: !tab,
      run: () => handleArchiveEditorSql(),
    },
    {
      id: 'subbar-split',
      label: splitTab.value ? '关闭右侧分屏对比' : '开启右侧分屏对比',
      icon: 'split',
      checked: Boolean(splitTab.value),
      run: () => toggleSplitEditor(),
    },
    {
      id: 'subbar-split-direction',
      label: splitEditorDirection.value === 'right' ? '切换为上下分屏 (Split Down)' : '切换为左右分屏 (Split Right)',
      icon: 'split',
      run: () => toggleSplitEditorDirection(),
    },
    {
      id: 'subbar-visual-explain',
      label: '图形化执行计划与火焰图 (Visual Explain)...',
      icon: 'plan',
      run: () => openDataGripPowerModal('explain'),
    },
    {
      id: 'subbar-find-usages',
      label: '查找数据库与脚本引用 (Alt+F7)...',
      icon: 'search',
      run: () => openDataGripPowerModal('usages-rename'),
    },
    {
      id: 'subbar-sql-generator',
      label: '多对象 DDL SQL 生成器 (Ctrl+Alt+G)...',
      icon: 'file-sql',
      run: () => openDataGripPowerModal('sql-generator'),
    },
    {
      id: 'subbar-sessions-stream',
      label: '控制台独立会话管理与大脚本流式执行...',
      icon: 'sliders',
      run: () => openDataGripPowerModal('sessions-stream'),
    },
    {
      id: 'subbar-clipboard-grid',
      label: '剪贴板历史 / 对比 / 终端表格转虚拟网格 (Ctrl+Shift+V)...',
      icon: 'copy',
      run: () => openDataGripPowerModal('clipboard-grid'),
    },
    {
      id: 'subbar-data-profiling',
      label: '一键表/结果集数据质量剖析与字段直方图...',
      icon: 'plan',
      run: () => openCompetitorOmniModal('profiling'),
    },
    {
      id: 'subbar-federated-sql',
      label: '跨实例异构数据库联邦 SQL 查询台...',
      icon: 'database',
      run: () => openCompetitorOmniModal('federated'),
    },
    {
      id: 'subbar-migration-assess',
      label: '异构数据库国产化迁移语法兼容性评估...',
      icon: 'sliders',
      run: () => openCompetitorOmniModal('migration'),
    },
    {
      id: 'subbar-serverless-lakehouse',
      label: 'Serverless (Turso/D1) 与远程 Parquet 湖仓直查...',
      icon: 'external',
      run: () => openCompetitorOmniModal('lakehouse'),
    },
    {
      id: 'subbar-local-history',
      label: '本地版本历史与快照对比...',
      icon: 'history',
      disabled: !tab,
      run: () => openLocalHistoryForActiveTab(),
    },
    {
      id: 'subbar-ai-assist',
      label: 'AI SQL 智能助手 (生成 / 诊断 / 调优)...',
      icon: 'sparkle',
      run: () => openAiSqlAssistant('text_to_sql'),
    },
    {
      id: 'subbar-query-builder',
      label: '可视化拖拽查询构建器...',
      icon: 'plan',
      run: () => openVisualQueryBuilder(),
    },
    {
      id: 'subbar-profiler',
      label: 'SQL 耗时火焰图与智能索引顾问...',
      icon: 'sliders',
      run: () => openRoutineProfilerModal('profiler'),
    },
    {
      id: 'subbar-formatter-profile',
      label: 'SQL 代码格式化风格规范...',
      icon: 'format',
      run: () => {
        sqlFormatterProfileVisible.value = true;
      },
    },
    {
      id: 'subbar-detach-window',
      label: '在独立窗口中弹出当前标签...',
      icon: 'external',
      disabled: !tab,
      run: () => {
        if (tab) void handleDetachTabToWindow(tab);
      },
    },
  ];
  if (tab && (tab.path || consoleScratchPaths[tab.id])) {
    items.push({
      id: 'subbar-locate',
      label: '在项目脚本树中定位当前文件',
      icon: 'locate',
      run: () => void locateFileInTreeByPath(tab.path || consoleScratchPaths[tab.id]),
    });
  }
  if (astAnalysis.value) {
    const warnCnt = astAnalysis.value.statements.reduce((a, s) => a + s.warnings.length, 0);
    items.push(
      { kind: 'separator' },
      { kind: 'header', label: 'SQL 检查与诊断' },
      {
        id: 'subbar-ast',
        label: 'SQL 静态检查详情',
        icon: 'warning',
        badge: warnCnt > 0 ? `${astAnalysis.value.overallKind} · ${warnCnt}` : astAnalysis.value.overallKind,
        run: () => openServiceTab('problems'),
      },
    );
  }
  if (canUseGovernanceActions.value && !isMarkdownTab.value) {
    items.push(
      { kind: 'separator' },
      { kind: 'header', label: '企业治理与工单' },
      {
        id: 'subbar-gov-audit',
        label: pacerQuickAuditing.value ? '校验中...' : '服务端规则校验 SQL',
        icon: 'sparkle',
        disabled: busy.value || pacerQuickAuditing.value || !tab,
        run: () => void handleQuickServerAuditSql(),
      },
      {
        id: 'subbar-gov-ticket',
        label: '打开完整 SQL 工单表单...',
        icon: 'external',
        disabled: busy.value || !tab,
        run: () => openPacerTicketSubmit(),
      },
    );
  }
  return items;
});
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

// ==================== Pacer Enterprise Governance Platform Integration ====================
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
  connections.value.filter((c) => isPacerManagedProfile(c)),
);

const activeCustomGovernancePlugin = computed(() => {
  const aid = pacerClientPrefs.value.activePluginId;
  if (!aid) return null;
  return (
    localPlugins.value.find(
      (p) => p.id === aid && isThirdPartyGovernancePlugin(p),
    ) ?? null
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
      showToast(`您有 ${nextPending} 条新的 Pacer 待审批 SQL 工单，可点击顶部「流程进度」查看`, 'info');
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
      // Fallback to pending approvals endpoint for older servers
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
  } else if (pacerSession.value?.connected && pacerClientPrefs.value.pluginEnabled && pacerPollTimer === null) {
    startPacerPoller();
  }
}

async function hydratePacerSession(verifyRemote = true) {
  if (!isTauriRuntime()) return;
  try {
    const prefs = await pacerGetClientPrefs().catch(() => null);
    if (prefs) {
      pacerClientPrefs.value = prefs;
    }
    const prevManaged = managedConnections.value.length;
    const sess = await pacerGetSession(verifyRemote);
    pacerSession.value = sess;
    if (sess.connected) {
      if (sess.managedCount !== prevManaged) {
        await refreshProjectsAndConnections();
      }
      const [extList, policy] = await Promise.all([
        listExtensions().catch(() => extensions.value),
        pacerGetNonProdPolicy().catch(() => null),
      ]);
      extensions.value = extList;
      if (policy) {
        pacerNonProdPolicy.value = policy;
      }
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
  const targetEngine = engineKeyOf(profile);
  const targetHost = (profile.fingerprint.host ?? '').trim().toLowerCase();
  const targetPort = profile.fingerprint.port ?? null;
  const exact = managedConnections.value.find((m) => {
    const mh = (m.fingerprint.host ?? '').trim().toLowerCase();
    return (
      engineKeyOf(m) === targetEngine &&
      Boolean(targetHost) &&
      mh === targetHost &&
      (targetPort === null || m.fingerprint.port === targetPort)
    );
  });
  if (exact) return getPacerManagedInfo(exact)?.instanceId ?? null;
  const sameEngine = managedConnections.value.filter((m) => engineKeyOf(m) === targetEngine);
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
      openConnectionModal(profile);
      showToast(
        `请为「${profile.name}」选择要绑定的 Pacer 服务端纳管实例并开启服务端代理`,
        'info',
      );
      return;
    }
    busy.value = true;
    try {
      const updated = await setProfileProxyMode(profile.id, true, instId);
      connections.value = await listConnections();
      const prefs = await pacerGetClientPrefs().catch(() => null);
      if (prefs) pacerClientPrefs.value = prefs;
      delete rawDatabasesByProfile[profile.id];
      for (const k of Object.keys(tablesByKey)) {
        if (k.startsWith(`${profile.id}:`)) delete tablesByKey[k];
      }
      await refreshActiveConnections();
      showToast(
        `已切换「${updated.name}」为 Pacer 服务端纳管代理（免驱动 · 支持服务端热换驱动）`,
        'info',
      );
      setStatus(`「${updated.name}」已启用 Pacer 服务端纳管代理通道`);
      void handleTestProfile(updated);
    } catch (err) {
      const parsed = parsePacerError(err);
      showToast(`切换服务端代理失败: ${parsed.message}`, 'error');
      setStatus(`切换服务端代理失败: ${parsed.message}`, true);
    } finally {
      busy.value = false;
    }
    return;
  }

  busy.value = true;
  try {
    const updated = await setProfileProxyMode(profile.id, false, getHybridProxyInfo(profile)?.pacerInstanceId ?? null);
    connections.value = await listConnections();
    delete rawDatabasesByProfile[profile.id];
    for (const k of Object.keys(tablesByKey)) {
      if (k.startsWith(`${profile.id}:`)) delete tablesByKey[k];
    }
    await refreshActiveConnections();
    showToast(`已将「${updated.name}」切回本地直连模式`, 'info');
    setStatus(`「${updated.name}」已切换为本地直连模式`);
  } catch (err) {
    const msg = parsePacerError(err).message;
    showToast(`切回本地直连失败: ${msg}`, 'error');
    setStatus(`切回本地直连失败: ${msg}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleServerDriversUpdated() {
  await refreshActiveConnections();
  for (const c of connections.value) {
    if (isServerProxiedProfile(c) && connHealthByProfile[c.id]?.status === 'error') {
      delete connHealthByProfile[c.id];
    }
  }
  setStatus('服务端驱动已热更新，桌面端无需重装立即生效');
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
    resultTabs.value.find((tab) => tab.id === activeResultTabId.value) ?? resultTabs.value[0] ?? null;
  const connId = activeRes?.profileId || activeTab.value?.profileId || connections.value[0]?.id || '';
  const conn = connections.value.find((c) => c.id === connId);
  const dbName = activeRes?.dbName || activeTab.value?.dbName || 'main';
  const tblName = activeRes?.sourceTable || activeRes?.availableTables?.[0] || '';
  if (!connId || !conn) {
    showToast('请先选择或新建一个数据库连接后再打开流式导入向导', 'warn');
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
  await refreshActiveConnections();
  for (const c of connections.value) {
    if (!isServerProxiedProfile(c) && connHealthByProfile[c.id]?.status === 'error') {
      delete connHealthByProfile[c.id];
    }
  }
  setStatus('本地驱动配置已更新，重新连接立即生效');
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
  const activeProf = activeProfile.value;
  const boundId = activeProf ? pacerClientPrefs.value.localInstanceBindings?.[activeProf.id] : undefined;
  const fallbackProfileId =
    draft?.profileId ||
    (isPacerManagedProfile(activeProf) ? activeProf!.id : '');
  const fallbackSql =
    draft?.sqlText ??
    (activeTab.value?.cursor.selectedText.trim() || activeTab.value?.content.trim() || '');
  pacerTicketDraft.value = {
    profileId: fallbackProfileId,
    sourceProfile: draft?.sourceProfile ?? activeProf ?? null,
    instanceId: draft?.instanceId ?? boundId,
    dbName: draft?.dbName ?? activeTab.value?.dbName ?? selectedDbName.value ?? '',
    tabTitle: draft?.tabTitle ?? activeTab.value?.title ?? '',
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
  const tab = activeTab.value;
  const sql = (tab?.cursor.selectedText.trim() || tab?.content.trim() || '').trim();
  if (!sql) {
    showToast('当前编辑器为空，没有可校验的 SQL 语句', 'warn');
    return;
  }
  if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
    openPacerServerModal('请先登录 Pacer 治理平台（或启用外部平台插件）即可对任意本地/托管 SQL 执行服务端规范校验。');
    return;
  }
  const prof = activeProfile.value;
  const dbType = prof ? engineKeyOf(prof) : 'mysql';
  const envStr = prof?.env ?? 'DEV';

  pacerQuickAuditing.value = true;
  try {
    let data: Record<string, unknown>;
    if (activeCustomGovernancePlugin.value) {
      const gp = activeCustomGovernancePlugin.value.governanceProvider;
      if (activeCustomPluginSession.value && !activeCustomPluginSession.value.connected) {
        showToast(`请先在插件中心登录或配置「${activeCustomGovernancePlugin.value.name}」的访问凭据`, 'warn');
        openPacerPluginHub('plugins');
        return;
      }
      if (!gp?.auditPath?.trim()) {
        showToast(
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
          dbName: tab?.dbName || selectedDbName.value || null,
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

    pushProjectLog({
      projectId: prof?.projectId || activeProjectId.value,
      profileId: prof?.id,
      profileName: prof?.name || '服务端规范校验',
      dbName: tab?.dbName || undefined,
      level: blocking.length > 0 ? 'error' : warnings > 0 ? 'warn' : 'success',
      summary: summaryText,
      detail: detailLines || '全部 SQL 规范规则检查通过，可放心执行或一键提交审核。',
    });
    if (violations.length > 0) {
      openServiceTab('output');
    }
    showToast(summaryText, blocking.length > 0 ? 'error' : warnings > 0 ? 'warn' : 'info');
    setStatus(summaryText, blocking.length > 0);
  } catch (err) {
    const parsed = parsePacerError(err);
    if (parsed.kind === 'auth') {
      if (activeCustomGovernancePlugin.value) {
        showToast(parsed.message, 'warn');
        openPacerPluginHub('plugins');
      } else {
        openPacerServerModal(parsed.message);
      }
    } else {
      showToast(`服务端校验失败: ${parsed.message}`, 'error');
    }
  } finally {
    pacerQuickAuditing.value = false;
  }
}

async function handleOneClickSubmitAudit() {
  const tab = activeTab.value;
  const sql = (tab?.cursor.selectedText.trim() || tab?.content.trim() || '').trim();
  if (!sql) {
    showToast('当前编辑器为空，请先输入或选中要提交审核的 SQL', 'warn');
    return;
  }
  if (!pacerSession.value?.connected && !activeCustomGovernancePlugin.value) {
    openPacerServerModal('登录后即可使用「⚡ 一键提审」，自动填充默认内容并同步流程进度。');
    return;
  }

  const prof = activeProfile.value;
  const dbName = tab?.dbName || selectedDbName.value || '';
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

  // Fast 1-click config-driven path for active third-party platform (e.g. Archery / Yearning / SQLE / Bytebase / Custom HTTP)
  if (activeCustomGovernancePlugin.value) {
    const plg = activeCustomGovernancePlugin.value;
    const gp = plg.governanceProvider;
    if (activeCustomPluginSession.value && !activeCustomPluginSession.value.connected) {
      showToast(`请先登录或填入「${plg.name}」的访问凭据，然后再一键提交`, 'warn');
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
        // Optional pre-check when third-party platform exposes an audit endpoint (e.g. Archery sqlcheck)
        if (gp.auditPath?.trim()) {
          const auditData = await pacerCustomPluginInvoke({
            pluginId: plg.id,
            action: 'audit',
            payload: {
              ...resolvedFields,
              sql,
              sqlText: sql,
              dbName: dbName || null,
              dbType: prof ? engineKeyOf(prof) : 'mysql',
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
            dbType: prof ? engineKeyOf(prof) : 'mysql',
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
        showToast(
          okMsg,
          'info',
          turl ? 7000 : 4500,
          turl ? { label: '打开外部工单 ↗', onClick: () => void openExternalUrl(turl) } : undefined,
        );
        setStatus(turl ? `${okMsg} · ${turl}` : okMsg);
        pushProjectLog({
          projectId: prof?.projectId || activeProjectId.value,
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
          showToast(parsed.message, 'warn');
          openPacerPluginHub('plugins');
          return;
        }
        // Fall through to pre-filled modal so user can inspect/adjust parameters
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

  // Fast 1-click zero-dialog path for Non-Prod (DEV/SIT/UAT/TEST) when enabled!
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
      // Quick server rule check first so catastrophic errors still surface in modal!
      const auditData = await pacerAuditCheck(sql, prof ? engineKeyOf(prof) : 'mysql', envStr).catch(() => null);
      const rawViol = auditData
        ? ((auditData.violations ?? auditData.results ?? auditData.items ?? []) as Array<Record<string, unknown>>)
        : [];
      const hasBlocking =
        Array.isArray(rawViol) &&
        rawViol.some((v) => ['ERROR', 'CRITICAL', 'BLOCK'].includes(String(v.level ?? v.severity ?? '').toUpperCase()));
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
          dbType: prof ? engineKeyOf(prof) : 'mysql',
          env: envStr,
          dbName: dbName || null,
          ticketType: smart.ticketType,
          reason: smart.reason,
          sqlText: sql,
          rollbackSqlText: smart.rollbackSqlText || null,
          executionStatus: 'EXECUTED',
          clientSource: 'Pacer Desktop (One-Click)',
        });
        showToast(
          `⚡ 非生产 [${envStr}] 一键提交成功：已默认审核通过并留存修改记录 (#${ticket.businessKey || ticket.id})`,
          'info',
        );
        setStatus(`非生产 [${envStr}] 默认审核通过并留痕 · #${ticket.businessKey || ticket.id}`);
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
        showToast(
          `⚡ 非生产 [${envStr}] 一键提交成功 (#${ticket.businessKey || ticket.id})：${ticket.status === 'EXECUTED' ? '已默认通过并留存记录' : '已自动进入执行队列'}`,
          'info',
        );
        setStatus(`一键提交成功 · #${ticket.businessKey || ticket.id}`);
        void pollPacerWorkflowCounts(false);
        return;
      }
    } catch (err) {
      const parsed = parsePacerError(err);
      if (parsed.kind === 'auth') {
        openPacerServerModal(parsed.message);
        return;
      }
      // Fall back to pre-filled modal so user can inspect error details cleanly
    } finally {
      pacerOneClickSubmitting.value = false;
    }
  }

  // Standard path: open modal with ALL defaults already smartly filled!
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

  // Optional third-party non-prod direct change recording when plugin explicitly enables recordChangePath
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
          dbType: engineKeyOf(profile),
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
          pushProjectLog({
            projectId: profile.projectId || activeProjectId.value,
            profileId: profile.id,
            profileName: customPlg.name,
            dbName: dbName || undefined,
            level: 'info',
            summary: `已自动上报非生产 [${envStr}] 修改记录至「${customPlg.name}」${tid}`,
          });
        })
        .catch(() => {
          // Never disturb local direct execution on transient archive failure
        });
    }
    return;
  }

  if (
    !pacerSession.value?.connected ||
    !pacerNonProdPolicy.value.recordClientChangesEnabled
  ) {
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
    dbType: engineKeyOf(profile),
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
      pushProjectLog({
        projectId: profile.projectId || activeProjectId.value,
        profileId: profile.id,
        profileName: profile.name,
        dbName: dbName || undefined,
        level: 'info',
        summary: `已自动留存非生产 [${envStr}] 修改记录 (#${ticket.businessKey || ticket.id} · 默认审核通过)`,
      });
    })
    .catch(() => {
      // Never disturb local direct execution on transient archive failure
    });
}

async function handlePacerAuthenticated(payload: {
  session: PacerSessionDto;
  syncedCount: number;
  localMatchCount: number;
}) {
  pacerSession.value = payload.session;
  pacerServerModalNotice.value = null;
  await refreshProjectsAndConnections();
  const [extList, prefs, policy] = await Promise.all([
    listExtensions().catch(() => extensions.value),
    pacerGetClientPrefs().catch(() => null),
    pacerGetNonProdPolicy().catch(() => null),
  ]);
  extensions.value = extList;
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
  const localDirectCount = connections.value.filter((c) => !isPacerManagedProfile(c)).length;

  if (cloudMeta?.exists && cloudMeta.connectionCount > 0 && localDirectCount === 0) {
    pacerServerModalNotice.value = `欢迎回来，${who}！检测到您的官方账号在云端备份了 ${cloudMeta.connectionCount} 个数据库连接（含 ${cloudMeta.credentialCount} 条凭据），点击下方「从云端同步到本机」即可立即使用。`;
    pacerServerModalOpen.value = true;
    showToast(
      `欢迎回来，${who}！检测到云端有 ${cloudMeta.connectionCount} 个连接备份，可一键恢复到本机`,
      'info',
    );
    setStatus(`已登录官方账号 · 检测到云端 ${cloudMeta.connectionCount} 个连接备份可一键恢复`);
    return;
  }

  const cloudHint =
    cloudMeta?.exists && cloudMeta.connectionCount > 0
      ? `；云端已有 ${cloudMeta.connectionCount} 个连接备份`
      : '';
  showToast(
    `欢迎回来，${who}！已同步 ${payload.syncedCount} 个托管数据源${matchNote}${cloudHint}`,
    'info',
  );
  setStatus(`已连接平台账号 · 同步 ${payload.syncedCount} 个托管数据源${cloudHint}`);
  pacerServerModalOpen.value = false;
}

async function handleCloudBackupRestored(payload: CloudBackupRestoreResultDto) {
  await refreshProjectsAndConnections();
  const r = payload.result;
  if (!selectedProfileId.value && connections.value.length > 0) {
    selectedProfileId.value = connections.value[0].id;
    if (activeTab.value && !activeTab.value.profileId) {
      activeTab.value.profileId = connections.value[0].id;
    }
  }
  const summary = `已从云端恢复 ${r.importedConnections + r.updatedConnections} 个数据库连接（新增 ${r.importedConnections}、更新 ${r.updatedConnections}，含 ${r.importedCredentials} 条凭据）`;
  showToast(summary, 'info');
  setStatus(summary);
  for (const w of r.warnings) {
    appendLog(w, 'warn');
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
    showToast(
      enabled
        ? '已开启自动云同步：后续保存/修改本地连接将自动加密备份到官方账号云端'
        : '已关闭自动云同步（仍可随时手动点击备份或同步）',
      'info',
    );
  } catch (err) {
    showToast(`保存云同步设置失败: ${parsePacerError(err).message}`, 'error');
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
      showToast(`同步托管数据源失败: ${parsed.message}`, 'error');
    }
  } finally {
    pacerSyncing.value = false;
  }
}

async function handlePacerSynced(res: PacerSyncResultDto) {
  await refreshProjectsAndConnections();
  await hydratePacerSession(false);
  showToast(
    `已同步 ${res.syncedCount} 个 Pacer 托管数据源${res.removedCount > 0 ? `，清理 ${res.removedCount} 个已撤销授权实例` : ''}`,
    'info',
  );
  setStatus(`Pacer 托管数据源同步完成 (${res.syncedAt})`);
}

async function handlePacerLoggedOut(nextSession: PacerSessionDto) {
  stopPacerPoller();
  pacerSession.value = nextSession;
  pacerPendingCount.value = 0;
  pacerExecutingCount.value = 0;
  pacerWorkflowOpen.value = false;
  pacerTicketModalOpen.value = false;
  await refreshProjectsAndConnections();
  await refreshActiveConnections();
  extensions.value = await listExtensions().catch(() => extensions.value);
  showToast('已安全退出 Pacer 平台，本地令牌与托管数据源缓存已清除', 'info');
  setStatus('已退出 Pacer 平台（本地直连工作区不受影响）');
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
  setStatus(result.ticketUrl ? `${result.message} · ${result.ticketUrl}` : result.message);
  if (result.ticketUrl) {
    const urlToOpen = result.ticketUrl;
    showToast(result.message, 'info', 7000, {
      label: '打开外部工单 ↗',
      onClick: () => void openExternalUrl(urlToOpen),
    });
  }
  pushProjectLog({
    projectId: activeProfile.value?.projectId || activeProjectId.value,
    profileId: activeProfile.value?.id,
    profileName: result.pluginName,
    dbName: activeTab.value?.dbName || undefined,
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
    selectedProfileId.value = matchedProfile.id;
    if (payload.dbName) selectedDbName.value = payload.dbName;
  }
  createNewConsoleTab(
    payload.sqlText,
    matchedProfile?.id,
    payload.dbName ?? undefined,
    payload.title,
  );
}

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
let consoleCounter = 1;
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
const backupRestoreInitialTab = ref<'backup' | 'restore'>('backup');

const automationTasksVisible = ref(false);
const commandPaletteVisible = ref(false);

// v0.10.23 Modals, Tab Organization & Concurrent Tab Execution State
const visualQueryBuilderVisible = ref(false);
const visualQueryBuilderProfileId = ref('');
const visualQueryBuilderDbName = ref('');
const biDashboardVisible = ref(false);
const routineProfilerVisible = ref(false);
const routineProfilerInitialTab = ref<'routine' | 'profiler' | 'index' | 'olap'>('profiler');
const routineProfilerInitialSql = ref('');
const virtualFkModalVisible = ref(false);
const sqlFormatterProfileVisible = ref(false);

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
  tab: 'routine' | 'profiler' | 'index' | 'olap' = 'profiler',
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

function openWholeDbDiffModal(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  wholeDbDiffInitialSourceProfileId.value = target?.profile.id ?? '';
  wholeDbDiffInitialSourceDb.value = target?.dbName ?? '';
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
  initialTab: 'backup' | 'restore' = 'backup',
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

const commandPaletteActions = computed<CommandPaletteAction[]>(() => {
  const hasTab = Boolean(activeTab.value);
  const hasProfile = Boolean(activeProfile.value);
  return [
    { id: 'new-console', label: '新建 SQL 查询控制台', group: '编辑器', shortcut: keymap.getDisplay('newConsole'), keywords: ['console', 'sql', 'new', 'xinjian'] },
    { id: 'run-current', label: '执行当前 SQL / 选中语句', group: '编辑器', shortcut: keymap.getDisplay('runCurrent'), disabled: !hasTab || !hasProfile, keywords: ['run', 'exec', 'zhixing'] },
    { id: 'run-all', label: '执行整个脚本 (全部语句)', group: '编辑器', shortcut: keymap.getDisplay('runAll'), disabled: !hasTab || !hasProfile, keywords: ['run all', 'script'] },
    { id: 'explain-plan', label: '生成执行计划 (EXPLAIN)', group: '编辑器', shortcut: keymap.getDisplay('explainSql'), disabled: !hasTab, keywords: ['explain', 'plan', 'jihua'] },
    { id: 'format-sql', label: '格式化 SQL 代码', group: '编辑器', shortcut: keymap.getDisplay('formatSql'), disabled: !hasTab, keywords: ['format', 'beautify', 'geshihua'] },
    { id: 'sql-formatter-profile', label: '配置 SQL 代码格式化风格规范 (大小写/前导逗号/团队模板)', group: '编辑器', keywords: ['style', 'formatter', 'comma', 'guifan', 'geshihua'] },
    { id: 'visual-query-builder', label: '可视化拖拽查询构建器 (多表连线拼 SQL)', group: '查询与分析', badge: '可视化', keywords: ['query builder', 'visual', 'join', 'keshihua', 'goujian'] },
    { id: 'bi-dashboard', label: '多图表持久化 BI 数据看板与汇报导出', group: '查询与分析', badge: 'BI 看板', keywords: ['bi', 'dashboard', 'chart', 'kpi', 'kanban', 'tubiao'] },
    { id: 'sql-profiler', label: 'SQL 阶段耗时火焰图与改写 A/B 性能对比', group: '性能调优', badge: '火焰图', keywords: ['profile', 'flame', 'ab', 'xingneng', 'huoyantu'] },
    { id: 'index-advisor', label: '智能索引推荐顾问 (最左前缀联合索引 / 冗余索引)', group: '性能调优', badge: '索引顾问', keywords: ['index', 'advisor', 'suoyin', 'tuijian'] },
    { id: 'routine-designer', label: '存储过程与函数可视化设计器与调试台', group: '建模与同步', keywords: ['routine', 'procedure', 'function', 'guocheng'] },
    { id: 'olap-cluster', label: 'OLAP 数仓集群监控 (Doris / StarRocks / ClickHouse)', group: '运维与导入导出', badge: 'OLAP', keywords: ['doris', 'starrocks', 'clickhouse', 'olap', 'shucang'] },
    { id: 'virtual-fk-dict', label: '管理客户端虚拟外键与字段注释枚举字典', group: '数据检索与对比', badge: '虚拟外键', keywords: ['virtual fk', 'enum', 'dict', 'xuni', 'zidian'] },
    { id: 'ai-sql-assist', label: 'AI SQL 智能助手 (自然语言生成 / 报错修复 / 调优)', group: '智能辅助', badge: 'AI', keywords: ['ai', 'text to sql', 'fix', 'optimize', 'zhushou'] },
    { id: 'local-history', label: '查看本地版本历史与行级 Diff 恢复', group: '编辑器', disabled: !hasTab, keywords: ['history', 'snapshot', 'diff', 'lishi'] },
    { id: 'split-editor', label: splitTab.value ? '关闭右侧分屏对比' : '开启右侧分屏对比编辑器', group: '视图布局', keywords: ['split', 'fenping', 'compare'] },
    { id: 'detach-window', label: '独立窗口弹出当前标签 (多屏对比)', group: '视图布局', disabled: !hasTab, keywords: ['detach', 'popout', 'window', 'duoping'] },
    { id: 'find-in-db', label: '全库按内容查数据 (Find in Database)', group: '数据检索与对比', badge: '全库搜索', keywords: ['find', 'search', 'data', 'quanku', 'sou'] },
    { id: 'object-search', label: '全局搜索库表与字段对象', group: '数据检索与对比', keywords: ['object', 'table', 'column', 'duixiang'] },
    { id: 'whole-db-diff', label: '整库结构对比与一键同步 DDL', group: '建模与同步', badge: '整库同步', keywords: ['schema', 'diff', 'sync', 'zhengku', 'jiegou'] },
    { id: 'table-schema-diff', label: '单表结构差异对比与同步 DDL', group: '建模与同步', keywords: ['table', 'schema', 'diff'] },
    { id: 'data-diff', label: '表数据对比与流式增量同步 SQL', group: '数据检索与对比', keywords: ['data diff', 'shuju', 'duibi'] },
    { id: 'data-transfer', label: '跨库 / 跨引擎数据迁移向导', group: '运维与导入导出', keywords: ['transfer', 'migrate', 'qianyi'] },
    { id: 'data-dict', label: '导出数据库数据字典 (Word / Excel / PDF / MD)', group: '建模与同步', badge: 'Word/Excel/PDF', keywords: ['dict', 'docx', 'xlsx', 'pdf', 'zidian'] },
    { id: 'er-diagram', label: 'ER 关系图与正向可视化建模', group: '建模与同步', badge: '正向建模', keywords: ['er', 'erd', 'diagram', 'mermaid', 'plantuml', 'jianmo'] },
    { id: 'create-table', label: '可视化新建数据表 (7 页签完整设计器)', group: '建模与同步', keywords: ['create table', 'designer', 'jianbiao'] },
    { id: 'mock-data', label: '仿真测试数据批量生成器 (10 万行级)', group: '运维与导入导出', badge: '造数', keywords: ['mock', 'fake', 'zaoshu', 'ceshi'] },
    { id: 'backup-wizard', label: '可视化数据库备份 (分表/压缩 .sql.gz)', group: '运维与导入导出', keywords: ['backup', 'dump', 'beifen'] },
    { id: 'restore-wizard', label: '可视化 SQL 还原与错误明细导入', group: '运维与导入导出', keywords: ['restore', 'import', 'huanyuan'] },
    { id: 'streaming-import', label: '流式数据导入向导 (CSV / XLSX / JSON / Parquet)', group: '运维与导入导出', keywords: ['csv', 'xlsx', 'parquet', 'json', 'daoru'] },
    { id: 'automation-tasks', label: '本地批处理与定时自动化任务调度', group: '运维与导入导出', badge: 'Cron', keywords: ['automation', 'cron', 'schedule', 'dingshi', 'renwu'] },
    { id: 'user-privileges', label: '可视化数据库用户与权限矩阵管理', group: '安全与治理', keywords: ['user', 'grant', 'revoke', 'role', 'quanxian', 'yonghu'] },
    { id: 'server-monitor', label: '服务器实时监控、锁等待阻塞链与参数变量', group: '运维与导入导出', badge: '监控/锁链', keywords: ['monitor', 'lock', 'qps', 'tps', 'session', 'jiankong'] },
    { id: 'mongo-studio', label: '打开 MongoDB 文档与聚合管道工作台', group: '多引擎工作台', keywords: ['mongodb', 'nosql', 'aggregate', 'document'] },
    { id: 'duckdb-studio', label: '打开 DuckDB 本地文件 (Parquet/CSV/JSON) SQL 分析', group: '多引擎工作台', badge: '免建库', keywords: ['duckdb', 'parquet', 'csv', 'local file', 'fenxi'] },
    { id: 'es-studio', label: '打开 Elasticsearch 索引与 REST 调试工作台', group: '多引擎工作台', keywords: ['elasticsearch', 'es', 'rest', 'index'] },
    { id: 'new-connection', label: '新建数据库连接 (支持多跳 SSH / 代理 / 云鉴权)', group: '数据源连接', keywords: ['connection', 'ssh', 'proxy', 'lianjie'] },
    { id: 'data-sources', label: '管理全部数据源与连接配置', group: '数据源连接', shortcut: keymap.getDisplay('openDataSources'), keywords: ['datasource', 'shujuyuan'] },
    { id: 'import-export-conn', label: '跨电脑导出 / 导入连接包 (.pacer-conn / DBeaver)', group: '数据源连接', keywords: ['pacer-conn', 'dbeaver', 'export', 'import'] },
    { id: 'cloud-backup', label: '官方账号云端连接备份与多机同步', group: '数据源连接', keywords: ['cloud', 'backup', 'sync', 'yunduan'] },
    { id: 'mcp-server', label: 'AI MCP 本地服务与安全策略配置', group: '安全与治理', badge: mcpStatus.value?.running ? '运行中' : undefined, keywords: ['mcp', 'agent', 'policy'] },
    { id: 'local-drivers', label: '本地外置驱动目录管理 (JDBC / ODBC)', group: '安全与治理', keywords: ['driver', 'jdbc', 'odbc', 'qudong'] },
    { id: 'keymap-config', label: '快捷键方案配置 (DataGrip / IDEA)', group: '视图布局', shortcut: keymap.getDisplay('openKeymap'), keywords: ['keymap', 'shortcut', 'kuaijiejian'] },
    { id: 'toggle-fullscreen', label: isWindowFullscreen.value ? '退出窗口全屏模式' : '切换窗口全屏模式', group: '视图布局', shortcut: keymap.getDisplay('toggleFullscreen'), keywords: ['fullscreen', 'quanping'] },
    { id: 'maximize-editor', label: '隐藏全部工具窗口 / 最大化编辑器', group: '视图布局', shortcut: keymap.getDisplay('maximizeEditor'), keywords: ['maximize', 'zen', 'zuidahua'] },
    { id: 'theme-light', label: '切换外观主题：明亮浅色', group: '视图布局', keywords: ['theme', 'light', 'qianse'] },
    { id: 'theme-dark', label: '切换外观主题：深邃暗黑', group: '视图布局', keywords: ['theme', 'dark', 'anhei'] },
    { id: 'theme-eyecare', label: '切换外观主题：清新护眼', group: '视图布局', keywords: ['theme', 'eyecare', 'huyan'] },
    { id: 'visual-explain-dag', label: '图形化执行计划算子树与火焰图 (Visual Explain)', group: '性能与诊断', keywords: ['explain', 'dag', 'flamegraph', 'zhixingjihua'] },
    { id: 'find-db-usages', label: '查找跨库对象与脚本引用 (Find Usages)', group: '重构与血缘', shortcut: keymap.getDisplay('findUsages'), keywords: ['usages', 'reference', 'yinyong', 'alt+f7'] },
    { id: 'sql-generator-ddl', label: '多对象 DDL SQL 生成器 (拓扑排序)', group: '结构与建模', shortcut: keymap.getDisplay('sqlGenerator'), keywords: ['generator', 'ddl', 'export', 'ctrl+alt+g'] },
    { id: 'session-stream-mgr', label: '控制台独立会话管理与大脚本流式执行', group: '执行与会话', keywords: ['session', 'stream', 'transaction', 'huihua'] },
    { id: 'clipboard-virtual-grid', label: '剪贴板历史 / 选区对比 / 终端表格转虚拟网格', group: '编辑与效率', shortcut: keymap.getDisplay('clipboardHistory'), keywords: ['clipboard', 'ascii', 'virtual', 'diff', 'jianqieban'] },
    { id: 'toggle-vim-mode', label: editorVimMode.value ? '关闭编辑器 Vim 模态编辑模式' : '开启编辑器 Vim 模态编辑模式', group: '编辑与效率', keywords: ['vim', 'ideavim', 'modal'] },
    { id: 'toggle-inlay-hints', label: editorInlayHints.value ? '隐藏 INSERT 行内列名提示标签' : '显示 INSERT 行内列名提示标签', group: '编辑与效率', keywords: ['inlay', 'hints', 'insert'] },
    { id: 'toggle-split-direction', label: splitEditorDirection.value === 'right' ? '切换编辑器为上下分屏 (Split Down)' : '切换编辑器为左右分屏 (Split Right)', group: '视图布局', keywords: ['split', 'fenping', 'down', 'right'] },
    { id: 'new-scratch-sql', label: '新建临时草稿 SQL (Scratch File)', group: '文件与草稿', shortcut: keymap.getDisplay('newScratch'), keywords: ['scratch', 'caogao', 'temp'] },
    { id: 'data-profiling-omni', label: '一键表/结果集数据质量剖析与字段直方图 (Data Profiling)', group: '分析与治理', keywords: ['profile', 'histogram', 'quality', 'pouxi'] },
    { id: 'federated-sql-omni', label: '跨实例异构数据库联邦 SQL 查询台 (Federated Query)', group: '分析与治理', keywords: ['federated', 'cross', 'join', 'lianbang'] },
    { id: 'migration-assess-omni', label: '异构数据库迁移语法兼容性评估与改写报告', group: '分析与治理', keywords: ['migration', 'oracle', 'assess', 'qianyi'] },
    { id: 'serverless-lakehouse-omni', label: 'Serverless (Turso/D1) & 远程 S3/MinIO Parquet 湖仓直查', group: '云与湖仓', keywords: ['turso', 'libsql', 'd1', 'parquet', 's3', 'minio'] },
  ];
});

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

// ==================== Project & Connection Operations ====================

async function refreshProjectsAndConnections() {
  if (!isTauriRuntime()) {
    setStatus(t('browserFallbackNotice'));
    return;
  }
  try {
    const projList = await listProjects();
    if (projList.length > 0) {
      projects.value = projList;
      if (!projList.some((p) => p.id === activeProjectId.value)) {
        activeProjectId.value = projList[0].id;
        localStorage.setItem('pacer.activeProjectId', activeProjectId.value);
      }
      // Ensure active project is expanded on launch
      if (expandedProjects[activeProjectId.value] === undefined) {
        expandedProjects[activeProjectId.value] = true;
      }
    }

    let list = await listConnections();
    if (list.length === 0) {
      const demo = await createDemoSqliteConnection(activeProjectId.value);
      list = [demo];
      pushProjectLog({
        projectId: demo.projectId,
        profileId: demo.id,
        profileName: demo.name,
        level: 'info',
        summary: '自动初始化内置 SQLite 示例数据源',
      });
    }
    connections.value = list;

    const preferred =
      list.find((c) => c.projectId === activeProjectId.value) ?? list[0];
    if (preferred) {
      if (!selectedProfileId.value) {
        selectedProfileId.value = preferred.id;
      }
      if (activeTab.value && !activeTab.value.profileId) {
        activeTab.value.profileId = preferred.id;
        await loadDatabasesForProfile(preferred, true);
      } else if (!activeTab.value) {
        await loadDatabasesForProfile(preferred, true);
      }
    }

    const curProj = activeProject.value;
    if (curProj?.rootDir) {
      await loadDirectory(curProj.rootDir);
    }
  } catch (err) {
    setStatus(`加载项目与数据源失败: ${String(err)}`, true);
  }
}

async function selectProject(projectId: string) {
  openMenu.value = null;
  activeProjectId.value = projectId;
  expandedProjects[projectId] = true;
  localStorage.setItem('pacer.activeProjectId', projectId);
  localStorage.setItem('pacer.expandedProjects', JSON.stringify(expandedProjects));
  const proj = projects.value.find((p) => p.id === projectId);
  if (!proj) return;

  const isFirst = projects.value[0]?.id === projectId;
  const matchingConns = connections.value.filter(
    (c) => c.projectId === projectId || (isFirst && !c.projectId),
  );
  const currentPid = activeTab.value?.profileId || selectedProfileId.value;
  const currentBelongs = matchingConns.some((c) => c.id === currentPid);
  if (!currentBelongs) {
    const next = matchingConns[0];
    selectedProfileId.value = next?.id ?? '';
    selectedDbName.value = '';
    if (activeTab.value) {
      activeTab.value.profileId = next?.id ?? '';
      activeTab.value.dbName = '';
    }
    if (next) {
      await loadDatabasesForProfile(next, true);
      if (activeTab.value?.path && activeTab.value.profileId === next.id) {
        saveFileDbBinding(
          activeTab.value.path,
          next.id,
          activeTab.value.dbName || '',
          next.projectId || projectId,
        );
      }
    }
  }
  if (proj.rootDir) {
    void loadDirectory(proj.rootDir);
  } else {
    const belongsToOtherProject = projects.value.some(
      (other) => other.id !== proj.id && other.rootDir && pathsEqual(other.rootDir, mountedDir.value),
    );
    if (belongsToOtherProject) {
      mountedDir.value = '';
      workspaceEntries.value = [];
    }
  }
  setStatus(`已切换至项目: ${proj.name}（${matchingConns.length} 个数据源）`);
}

function toggleProjectNode(project: WorkspaceProject) {
  const wasExpanded = Boolean(expandedProjects[project.id]);
  expandedProjects[project.id] = !wasExpanded;
  localStorage.setItem('pacer.expandedProjects', JSON.stringify(expandedProjects));
  if (activeProjectId.value !== project.id) {
    activeProjectId.value = project.id;
    localStorage.setItem('pacer.activeProjectId', project.id);
    if (project.rootDir) {
      void loadDirectory(project.rootDir);
    } else {
      const belongsToOtherProject = projects.value.some(
        (other) =>
          other.id !== project.id && other.rootDir && pathsEqual(other.rootDir, mountedDir.value),
      );
      if (belongsToOtherProject) {
        mountedDir.value = '';
        workspaceEntries.value = [];
      }
    }
    setStatus(`已切换至项目: ${project.name}`);
  }
}

function collapseAllDatabaseTree() {
  for (const k of Object.keys(expandedTables)) expandedTables[k] = false;
  for (const k of Object.keys(expandedDatabases)) expandedDatabases[k] = false;
  for (const k of Object.keys(expandedProfiles)) expandedProfiles[k] = false;
  setStatus('已折叠全部数据源与库表节点');
}

function openProjectModal(project: WorkspaceProject | null) {
  editingProject.value = project;
  activeModal.value = 'project';
}

async function handleSaveProject(draft: ProjectDraft) {
  busy.value = true;
  try {
    const saved = await saveProject(draft);
    projects.value = await listProjects();
    activeModal.value = 'none';
    await selectProject(saved.id);
    pushProjectLog({
      projectId: saved.id,
      profileName: saved.name,
      level: 'success',
      summary: draft.id ? '已更新项目配置' : '已创建新项目',
    });
  } catch (err) {
    setStatus(`保存项目失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleDeleteProject(projectId: string) {
  busy.value = true;
  try {
    const remaining = await deleteProject(projectId);
    projects.value = remaining;
    connections.value = await listConnections();
    activeModal.value = 'none';
    if (remaining[0]) {
      await selectProject(remaining[0].id);
    }
    setStatus('已删除项目，原项目数据源已自动移入默认项目');
  } catch (err) {
    setStatus(`删除项目失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleMoveProfileProject(profile: ConnectionProfile, targetProjectId: string) {
  try {
    await assignConnectionProject(profile.id, targetProjectId);
    connections.value = await listConnections();
    const targetName = projects.value.find((p) => p.id === targetProjectId)?.name ?? targetProjectId;
    setStatus(`已将数据源「${profile.name}」移动至项目「${targetName}」`);
  } catch (err) {
    setStatus(`移动数据源失败: ${String(err)}`, true);
  }
}

const connHealthByProfile = reactive<Record<string, ConnectionHealthInfo>>({});

function setConnHealth(
  profileId: string,
  status: 'ok' | 'error' | 'testing',
  message?: string,
  latencyMs?: number,
) {
  connHealthByProfile[profileId] = {
    status,
    message,
    latencyMs,
    checkedAt: new Date().toLocaleTimeString(),
  };
}

function handleModalTestResult(
  profileId: string,
  ok: boolean,
  message: string,
  latencyMs?: number,
) {
  setConnHealth(profileId, ok ? 'ok' : 'error', message, latencyMs);
}

function connHealthTooltip(profile: ConnectionProfile): string {
  const h = connHealthByProfile[profile.id];
  if (!h) return `${profile.name} (${profile.env}) · 尚未检测连接`;
  if (h.status === 'ok') {
    const lat = h.latencyMs !== undefined ? ` (${h.latencyMs}ms)` : '';
    return `${profile.name} · 连接正常可使用${lat}`;
  }
  if (h.status === 'error') {
    return `${profile.name} · 无法连接：${h.message || '请检查配置'}`;
  }
  return `${profile.name} · 正在检测连接...`;
}

function looksLikeConnectionFailure(msg: string): boolean {
  const low = msg.toLowerCase();
  return (
    low.includes('transport error') ||
    low.includes('connection refused') ||
    low.includes('connection failed') ||
    low.includes('timed out') ||
    low.includes('timeout') ||
    low.includes('authentication') ||
    low.includes('access denied') ||
    low.includes('wrongpass') ||
    low.includes('closed by remote') ||
    low.includes('handshake failed') ||
    low.includes('eof')
  );
}

const dbLoadSeqByProfile = new Map<string, number>();
const tableLoadSeqByKey = new Map<string, number>();
const tableMetaLoadSeqByKey = new Map<string, number>();

async function loadDatabasesForProfile(profile: ConnectionProfile, autoSelectFirst = false) {
  void hydrateSchemaCacheForProfile(profile.id);
  const reqSeq = (dbLoadSeqByProfile.get(profile.id) ?? 0) + 1;
  dbLoadSeqByProfile.set(profile.id, reqSeq);
  setConnHealth(profile.id, 'testing', '正在加载数据库列表...');
  try {
    const rawDbs = await listDatabases(profile.id);
    if (dbLoadSeqByProfile.get(profile.id) !== reqSeq) return;
    setConnHealth(profile.id, 'ok', `已加载 ${rawDbs.length} 个数据库`);
    rawDatabasesByProfile[profile.id] = rawDbs;
    const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
    const preferredDb = (cfg.database ?? profile.fingerprint.database ?? '').trim();
    const dbs = cfg.schemaPattern?.trim()
      ? (() => {
          const matcher = compileFilterMatcher(cfg.schemaPattern, preferredDb);
          return rawDbs.filter((d) => matcher(d.name));
        })()
      : rawDbs;
    databasesByProfile[profile.id] = dbs;
    schedulePersistSchemaCache(profile.id);
    expandedProfiles[profile.id] = true;
    const defaultDb =
      (preferredDb ? dbs.find((d) => d.name === preferredDb)?.name : undefined) ??
      dbs.find((d) => !d.isSystem)?.name ??
      dbs[0]?.name ??
      '';
    if (autoSelectFirst && defaultDb) {
      if (selectedProfileId.value === profile.id && !selectedDbName.value) {
        selectedDbName.value = defaultDb;
      }
      if (activeTab.value && activeTab.value.profileId === profile.id) {
        if (!activeTab.value.dbName) {
          activeTab.value.dbName = defaultDb;
        }
        await loadTablesForDb(profile, activeTab.value.dbName);
      } else if (!activeTab.value && selectedProfileId.value === profile.id) {
        await loadTablesForDb(profile, defaultDb);
      }
    }
  } catch (err) {
    if (dbLoadSeqByProfile.get(profile.id) !== reqSeq) return;
    const msg = String(err);
    setConnHealth(profile.id, 'error', msg);
    if (msg.toLowerCase().includes('password') || msg.includes('密码') || msg.includes('denied')) {
      passwordProfile.value = profile;
      pendingAfterPassword.value = () => loadDatabasesForProfile(profile, autoSelectFirst);
      activeModal.value = 'password';
      return;
    }
    setStatus(`加载库列表失败 (${profile.name}): ${msg}`, true);
    pushProjectLog({
      projectId: profile.projectId,
      profileId: profile.id,
      profileName: profile.name,
      level: 'error',
      summary: '加载数据库列表失败',
      detail: msg,
    });
  }
}

async function loadTablesForDb(profile: ConnectionProfile, dbName: string) {
  const key = `${profile.id}:${dbName}`;
  const reqSeq = (tableLoadSeqByKey.get(key) ?? 0) + 1;
  tableLoadSeqByKey.set(key, reqSeq);
  try {
    const rawTables = await listTables(profile.id, dbName);
    if (tableLoadSeqByKey.get(key) !== reqSeq) return;
    const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
    const tables = cfg.objectFilter?.trim()
      ? (() => {
          const matcher = compileFilterMatcher(cfg.objectFilter);
          return rawTables.filter((t) => matcher(t.name));
        })()
      : rawTables;
    tablesByKey[key] = tables;
    expandedDatabases[key] = true;
    if (!isRedisProfile(profile)) {
      listRoutines(profile.id, dbName)
        .then((rts) => {
          if (tableLoadSeqByKey.get(key) !== reqSeq) return;
          setBoundedCacheEntry(routinesByKey, key, rts);
        })
        .catch(() => {});
    }
    // Throttled column prefetch (max 6 tables, concurrency 2; skip in single-session mode to prevent pool blocking)
    if (!cfg.options?.singleSessionMode) {
      const toPrefetch = tables
        .slice(0, 6)
        .filter((tbl) => !columnsByKey[`${profile.id}:${dbName}:${tbl.name}`]);
      if (toPrefetch.length > 0) {
        let cursor = 0;
        const workerCount = Math.min(2, toPrefetch.length);
        const runPrefetchWorker = async () => {
          while (cursor < toPrefetch.length) {
            if (tableLoadSeqByKey.get(key) !== reqSeq) return;
            const tbl = toPrefetch[cursor];
            cursor += 1;
            try {
              const cols = await listColumns(profile.id, dbName, tbl.name);
              if (tableLoadSeqByKey.get(key) !== reqSeq) return;
              setBoundedCacheEntry(columnsByKey, `${profile.id}:${dbName}:${tbl.name}`, cols);
            } catch {
              // Silent background prefetch failure
            }
          }
        };
        void Promise.all(Array.from({ length: workerCount }, () => runPrefetchWorker()));
      }
    }
  } catch (err) {
    if (tableLoadSeqByKey.get(key) !== reqSeq) return;
    setStatus(`加载表列表失败 (${dbName}): ${String(err)}`, true);
  }
}

function matchTableMetaInList(list: TableMeta[], tableName: string): TableMeta | undefined {
  const clean = tableName.trim().replace(/^[`"\[]|[`"\]]$/g, '');
  if (!clean) return undefined;
  const lower = clean.toLowerCase();
  const bare = lower.includes('.') ? lower.split('.').pop() ?? lower : lower;
  return (
    list.find((t) => t.name.toLowerCase() === lower) ??
    list.find((t) => {
      const tl = t.name.toLowerCase();
      return tl === bare || tl.endsWith(`.${bare}`);
    })
  );
}

async function ensureDbTablesMeta(
  profile: ConnectionProfile,
  dbName: string,
): Promise<TableMeta[]> {
  if (!dbName || isRedisProfile(profile)) return [];
  const key = `${profile.id}:${dbName}`;
  const cached = tablesByKey[key];
  if (cached && cached.length > 0) return cached;
  const reqSeq = (tableLoadSeqByKey.get(key) ?? 0) + 1;
  tableLoadSeqByKey.set(key, reqSeq);
  try {
    const rawTables = await listTables(profile.id, dbName);
    const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
    const filtered = cfg.objectFilter?.trim()
      ? (() => {
          const matcher = compileFilterMatcher(cfg.objectFilter);
          return rawTables.filter((t) => matcher(t.name));
        })()
      : rawTables;
    if (tableLoadSeqByKey.get(key) === reqSeq) {
      tablesByKey[key] = filtered;
      schedulePersistSchemaCache(profile.id);
    }
    return filtered;
  } catch {
    return cached ?? [];
  }
}

async function findTableMetaInDb(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
): Promise<TableMeta | undefined> {
  if (!tableName.trim() || isRedisProfile(profile)) return undefined;
  const list = await ensureDbTablesMeta(profile, dbName);
  return matchTableMetaInList(list, tableName);
}

function isCachedView(profileId: string, dbName: string, tableName: string): boolean {
  const list = tablesByKey[`${profileId}:${dbName}`];
  if (!list || list.length === 0) return false;
  const meta = matchTableMetaInList(list, tableName);
  return isViewTableType(meta?.tableType);
}

function connectionsInProjectById(projectId: string): ConnectionProfile[] {
  const isFirst = projects.value[0]?.id === projectId;
  return connections.value.filter(
    (c) => c.projectId === projectId || (isFirst && !c.projectId),
  );
}

function syncActiveProjectForProfile(profile: ConnectionProfile) {
  const pid = profile.projectId || projects.value[0]?.id || 'default-project';
  if (activeProjectId.value !== pid) {
    activeProjectId.value = pid;
    expandedProjects[pid] = true;
    localStorage.setItem('pacer.activeProjectId', pid);
    localStorage.setItem('pacer.expandedProjects', JSON.stringify(expandedProjects));
  }
}

async function applyTabDatabaseBinding(
  tab: EditorTab | null | undefined,
  preferSavedFileBinding = false,
) {
  if (!tab) return;
  if (preferSavedFileBinding && tab.path) {
    const saved = getFileDbBinding(tab.path);
    if (saved && connections.value.some((c) => c.id === saved.profileId)) {
      tab.profileId = saved.profileId;
      tab.dbName = saved.dbName || '';
    }
  }
  if (tab.profileId && !connections.value.some((c) => c.id === tab.profileId)) {
    tab.profileId = '';
    tab.dbName = '';
  }
  if (!tab.profileId) {
    const fallbackId = resolveValidProfileId(selectedProfileId.value);
    if (fallbackId) {
      tab.profileId = fallbackId;
      if (!tab.dbName && selectedDbName.value) {
        tab.dbName = selectedDbName.value;
      }
    }
  }
  const prof = connections.value.find((c) => c.id === tab.profileId);
  if (!prof) return;
  syncActiveProjectForProfile(prof);
  selectedProfileId.value = prof.id;
  selectedDbName.value = tab.dbName || '';
  if (!databasesByProfile[prof.id]) {
    await loadDatabasesForProfile(prof, !tab.dbName);
  }
  const targetDb = tab.dbName || selectedDbName.value;
  if (targetDb && !tablesByKey[`${prof.id}:${targetDb}`]) {
    void loadTablesForDb(prof, targetDb);
  }
}

async function refreshActiveConnections() {
  if (!isTauriRuntime()) {
    activeConnectedIds.value = [];
    return;
  }
  try {
    activeConnectedIds.value = await listActiveConnections();
  } catch {
    // non-fatal
  }
}

async function handleDisconnectProfile(profile: ConnectionProfile) {
  try {
    const closed = await disconnectConnection(profile.id);
    expandedProfiles[profile.id] = false;
    if (closed) {
      delete connHealthByProfile[profile.id];
      setStatus(`已主动断开数据源连接: ${profile.name}`);
      pushProjectLog({
        projectId: profile.projectId,
        profileId: profile.id,
        profileName: profile.name,
        level: 'info',
        summary: '已主动断开服务端连接会话',
      });
    } else {
      setStatus(`数据源 ${profile.name} 当前无活动会话`);
    }
  } catch (err) {
    setStatus(`断开连接失败: ${String(err)}`, true);
  } finally {
    void refreshActiveConnections();
  }
}

async function handleRedisPrefixAction(
  action: 'unlink' | 'expire' | 'bigkeys',
  profile: ConnectionProfile,
  dbName: string,
  prefix: string,
) {
  if (!isRedisProfile(profile)) return;
  const pattern = prefix ? `${prefix}*` : '*';
  const keysList = (tablesByKey[`${profile.id}:${dbName}`] ?? [])
    .map((t) => t.name)
    .filter((k) => (prefix ? k.startsWith(prefix) : true));

  if (action === 'bigkeys') {
    const scanCmd = `SCAN 0 MATCH ${quoteRedisArg(pattern)} COUNT 500`;
    await executeStatementsBatch([scanCmd], `扫描前缀 ${pattern}`, profile, dbName);
    return;
  }

  if (action === 'expire') {
    redisExpireModal.profile = profile;
    redisExpireModal.dbName = dbName;
    redisExpireModal.prefix = prefix;
    redisExpireModal.ttlSec = 3600;
    redisExpireModal.visible = true;
    return;
  }

  // action === 'unlink'
  if (keysList.length === 0) {
    setStatus(`当前已加载键列表中没有匹配前缀 "${pattern}" 的 Key`, true);
    return;
  }
  const previewNames = keysList.slice(0, 6).join(', ') + (keysList.length > 6 ? ` ... 等共 ${keysList.length} 个` : '');
  const cmd = `UNLINK ${keysList.map((k) => quoteRedisArg(k)).join(' ')}`;
  dangerContext.value = {
    profileName: profile.name,
    env: profile.env,
    dbName,
    sql: cmd,
    warnings: [
      {
        code: 'REDIS_UNLINK_PREFIX',
        level: 'CRITICAL',
        message: `即将异步移除前缀 "${pattern}" 下的 ${keysList.length} 个 Redis Key（命中预览: ${previewNames}），操作不可恢复。`,
      },
    ],
  };
  pendingDangerAction.value = async () => {
    await executeStatementsBatch([cmd], `批量删除前缀 ${pattern}`, profile, dbName);
    await loadTablesForDb(profile, dbName);
  };
  activeModal.value = 'danger';
}

async function confirmRedisPrefixExpire() {
  const prof = redisExpireModal.profile;
  if (!prof) {
    redisExpireModal.visible = false;
    return;
  }
  const ttl = Math.max(1, Math.floor(Number(redisExpireModal.ttlSec) || 60));
  const prefix = redisExpireModal.prefix;
  const dbName = redisExpireModal.dbName;
  const keysList = (tablesByKey[`${prof.id}:${dbName}`] ?? [])
    .map((t) => t.name)
    .filter((k) => (prefix ? k.startsWith(prefix) : true));
  redisExpireModal.visible = false;
  if (keysList.length === 0) {
    setStatus(`当前已加载键列表中没有匹配前缀 "${prefix}*" 的 Key`, true);
    return;
  }
  const cmds = keysList.map((k) => `EXPIRE ${quoteRedisArg(k)} ${ttl}`);
  await executeStatementsBatch(cmds, `批量设置 TTL (${ttl}s)`, prof, dbName);
  await loadTablesForDb(prof, dbName);
}

async function toggleProfileNode(profile: ConnectionProfile) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  if (activeTab.value) {
    activeTab.value.profileId = profile.id;
    if (activeTab.value.path) {
      saveFileDbBinding(
        activeTab.value.path,
        profile.id,
        activeTab.value.dbName || '',
        profile.projectId || activeProjectId.value,
      );
    }
  }
  if (expandedProfiles[profile.id]) {
    expandedProfiles[profile.id] = false;
    return;
  }
  await loadDatabasesForProfile(profile, true);
  void refreshActiveConnections();
}

async function toggleDatabaseNode(profile: ConnectionProfile, dbName: string) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  selectedDbName.value = dbName;
  if (activeTab.value) {
    activeTab.value.profileId = profile.id;
    activeTab.value.dbName = dbName;
    if (activeTab.value.path) {
      saveFileDbBinding(
        activeTab.value.path,
        profile.id,
        dbName,
        profile.projectId || activeProjectId.value,
      );
    }
  }
  const key = `${profile.id}:${dbName}`;
  if (expandedDatabases[key]) {
    expandedDatabases[key] = false;
    return;
  }
  await loadTablesForDb(profile, dbName);
}

async function loadTableMetadata(profile: ConnectionProfile, dbName: string, tableName: string) {
  const key = `${profile.id}:${dbName}:${tableName}`;
  const reqSeq = (tableMetaLoadSeqByKey.get(key) ?? 0) + 1;
  tableMetaLoadSeqByKey.set(key, reqSeq);
  const isRedis = isRedisProfile(profile);
  try {
    const [cols, idxs, fks] = await Promise.all([
      listColumns(profile.id, dbName, tableName),
      listIndexes(profile.id, dbName, tableName).catch(() => [] as IndexMeta[]),
      isRedis
        ? Promise.resolve([] as ForeignKeyMeta[])
        : listForeignKeys(profile.id, dbName, tableName).catch(() => [] as ForeignKeyMeta[]),
    ]);
    if (tableMetaLoadSeqByKey.get(key) !== reqSeq) return;
    setBoundedCacheEntry(columnsByKey, key, cols);
    setBoundedCacheEntry(indexesByKey, key, idxs);
    setBoundedCacheEntry(foreignKeysByKey, key, fks);
  } catch (err) {
    if (tableMetaLoadSeqByKey.get(key) !== reqSeq) return;
    setStatus(`读取表元数据失败 (${tableName}): ${String(err)}`, true);
  }
}

async function toggleTableNode(profile: ConnectionProfile, dbName: string, tableName: string) {
  const key = `${profile.id}:${dbName}:${tableName}`;
  expandedTables[key] = !expandedTables[key];
  if (expandedTables[key] && !columnsByKey[key]) {
    await loadTableMetadata(profile, dbName, tableName);
  }
}

async function selectTableNode(profile: ConnectionProfile, dbName: string, tableName: string) {
  syncActiveProjectForProfile(profile);
  if (isRedisProfile(profile)) {
    openRedisKeyInVisual(profile, dbName, tableName);
    return;
  }
  inspectedTable.value = { profileId: profile.id, dbName, tableName };
  if (rightTool.value === null) {
    rightTool.value = 'structure';
  }
  await loadTableMetadata(profile, dbName, tableName);
}

async function refreshTransactionStatus(profileId: string, tabId?: string | null) {
  const prof = connections.value.find((c) => c.id === profileId);
  if (!prof || isRedisProfile(prof) || !isTauriRuntime()) return;
  try {
    const sid = getEffectiveSessionId(tabId);
    const st = await getTransactionStatus(profileId, sid);
    txStatusBySession[getTxStatusKey(profileId, sid)] = st;
    if (!sid) txStatusByProfile[profileId] = st;
    syncTxHoldClock(profileId, st);
  } catch {
    // non-fatal
  }
}

async function handleProfileSelectChange(profileId: string) {
  selectedProfileId.value = profileId;
  selectedDbName.value = '';
  const tab = activeTab.value;
  if (tab) {
    tab.profileId = profileId;
    tab.dbName = '';
  }
  const prof = connections.value.find((c) => c.id === profileId);
  if (prof) {
    syncActiveProjectForProfile(prof);
    void refreshTransactionStatus(prof.id);
    await loadDatabasesForProfile(prof, true);
    const finalDb = activeTab.value?.dbName || selectedDbName.value || '';
    if (activeTab.value?.path && activeTab.value.profileId === prof.id) {
      saveFileDbBinding(
        activeTab.value.path,
        prof.id,
        finalDb,
        prof.projectId || activeProjectId.value,
      );
      setStatus(
        `已为 ${activeTab.value.title} 记住执行数据源: ${prof.name}${finalDb ? ` / ${finalDb}` : ''}`,
      );
    }
  }
}

async function handleDbSelectChange(dbName: string) {
  selectedDbName.value = dbName;
  const tab = activeTab.value;
  if (tab) {
    tab.dbName = dbName;
    if (tab.path && activeProfile.value) {
      saveFileDbBinding(
        tab.path,
        activeProfile.value.id,
        dbName,
        activeProfile.value.projectId || activeProjectId.value,
      );
      setStatus(
        `已为 ${tab.title} 记住执行数据库: ${activeProfile.value.name}${dbName ? ` / ${dbName}` : ''}`,
      );
    }
  }
  if (!activeProfile.value) return;
  if (dbName) {
    await loadTablesForDb(activeProfile.value, dbName);
  }
}

async function handleSaveConnection(
  draft: ConnectionDraft,
  password: string | null,
  closeAfter: boolean,
) {
  busy.value = true;
  try {
    const saved = await saveConnection(draft, password);
    connections.value = await listConnections();
    editingProfile.value = saved;
    selectedProfileId.value = saved.id;
    if (activeTab.value) {
      activeTab.value.profileId = saved.id;
    }
    setStatus(`已保存数据源: ${saved.name}`);
    pushProjectLog({
      projectId: saved.projectId,
      profileId: saved.id,
      profileName: saved.name,
      level: 'success',
      summary: '已保存数据源配置',
    });
    for (const k of Object.keys(tablesByKey)) {
      if (k.startsWith(`${saved.id}:`)) {
        delete tablesByKey[k];
      }
    }
    void loadDatabasesForProfile(saved, closeAfter);
    if (closeAfter) {
      activeModal.value = 'none';
    }
    if (pacerSession.value?.connected && pacerClientPrefs.value.autoCloudBackup) {
      void pacerCloudBackupUpload(null, true)
        .then((meta) => {
          setStatus(`已保存数据源「${saved.name}」并自动同步至云端（v${meta.revision}）`);
        })
        .catch(() => {
          // Non-fatal: manual cloud backup remains available in Account modal
        });
    }
  } catch (err) {
    const msg = String(err);
    setStatus(`保存数据源失败: ${msg}`, true);
    appendLog(`保存数据源失败: ${msg}`, 'error');
  } finally {
    busy.value = false;
  }
}

async function handleTestProfile(profile: ConnectionProfile) {
  busy.value = true;
  setConnHealth(profile.id, 'testing', '正在测试连接...');
  try {
    const ping = await testConnection(profile.id);
    if (ping.success) {
      setConnHealth(profile.id, 'ok', ping.serverVersion || ping.message, ping.latencyMs);
      setStatus(`连接测试成功: ${profile.name} (${ping.latencyMs}ms · ${ping.serverVersion ?? ''})`);
      pushProjectLog({
        projectId: profile.projectId,
        profileId: profile.id,
        profileName: profile.name,
        level: 'success',
        durationMs: ping.latencyMs,
        summary: `连接测试成功 (${ping.latencyMs} ms · ${ping.serverVersion ?? 'OK'})`,
      });
    } else {
      setConnHealth(profile.id, 'error', ping.message, ping.latencyMs);
      setStatus(`连接测试失败: ${ping.message}`, true);
      pushProjectLog({
        projectId: profile.projectId,
        profileId: profile.id,
        profileName: profile.name,
        level: 'error',
        summary: '连接测试失败',
        detail: ping.message,
      });
    }
  } catch (err) {
    const parsed = parsePacerError(err);
    const msg = parsed.kind === 'proxy_recommended' ? parsed.message : String(err);
    setConnHealth(profile.id, 'error', msg);
    setStatus(`连接测试出错: ${msg}`, true);
    if (parsed.kind === 'proxy_recommended') {
      showToast(msg, 'warn');
    }
    pushProjectLog({
      projectId: profile.projectId,
      profileId: profile.id,
      profileName: profile.name,
      level: 'error',
      summary: '连接测试异常',
      detail: msg,
    });
  } finally {
    busy.value = false;
    void refreshActiveConnections();
  }
}

async function handleDeleteProfile(profile: ConnectionProfile) {
  try {
    await deleteConnection(profile.id);
    connections.value = await listConnections();
    const fallbackId = connections.value[0]?.id ?? '';
    if (selectedProfileId.value === profile.id) {
      selectedProfileId.value = fallbackId;
      selectedDbName.value = '';
    }
    for (const tab of tabs.value) {
      if (tab.profileId === profile.id) {
        tab.profileId = fallbackId;
        tab.dbName = '';
      }
    }
    setStatus(`已删除数据源: ${profile.name}`);
  } catch (err) {
    setStatus(`删除数据源失败: ${String(err)}`, true);
  }
}

async function handleInitDemoSqlite(targetProjectId?: string) {
  busy.value = true;
  try {
    const pid = targetProjectId || activeProjectId.value;
    const demo = await createDemoSqliteConnection(pid);
    connections.value = await listConnections();
    expandedProjects[pid] = true;
    selectedProfileId.value = demo.id;
    if (activeTab.value) {
      activeTab.value.profileId = demo.id;
    }
    await loadDatabasesForProfile(demo, true);
    setStatus(`示例 SQLite 数据库已就绪: ${demo.name}`);
  } catch (err) {
    setStatus(`初始化示例库失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleSubmitPassword(profileId: string, password: string) {
  busy.value = true;
  setConnHealth(profileId, 'testing', '正在验证密码...');
  try {
    const ping = await testConnection(profileId, password);
    if (!ping.success) {
      setConnHealth(profileId, 'error', ping.message, ping.latencyMs);
      setStatus(`认证失败: ${ping.message}`, true);
      return;
    }
    setConnHealth(profileId, 'ok', ping.serverVersion || ping.message, ping.latencyMs);
    activeModal.value = 'none';
    setStatus(`认证成功 (${ping.latencyMs}ms)`);
    if (pendingAfterPassword.value) {
      const fn = pendingAfterPassword.value;
      pendingAfterPassword.value = null;
      await fn();
    }
  } catch (err) {
    const msg = String(err);
    setConnHealth(profileId, 'error', msg);
    setStatus(`密码认证失败: ${msg}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleImportDbeaverPath(path: string, includePasswords: boolean) {
  busy.value = true;
  try {
    const imported = await importDbeaverPath(path, includePasswords, activeProjectId.value);
    connections.value = await listConnections();
    setStatus(`已从 DBeaver 导入 ${imported.length} 个数据源到「${activeProject.value?.name ?? '当前项目'}」`);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 导入',
      level: 'success',
      summary: `成功导入 ${imported.length} 个数据源`,
      detail: path,
    });
    activeModal.value = 'none';
  } catch (err) {
    const msg = String(err);
    setStatus(`导入 DBeaver 路径失败: ${msg}`, true);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 导入',
      level: 'error',
      summary: '导入 DBeaver 路径失败',
      detail: msg,
    });
  } finally {
    busy.value = false;
  }
}

async function handleImportDbeaverText(text: string) {
  busy.value = true;
  try {
    const imported = await importDbeaverText(text, activeProjectId.value);
    connections.value = await listConnections();
    setStatus(`已从 DBeaver 配置解析导入 ${imported.length} 个数据源`);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 导入',
      level: 'success',
      summary: `成功解析并导入 ${imported.length} 个数据源`,
    });
    activeModal.value = 'none';
  } catch (err) {
    const msg = String(err);
    setStatus(`解析 DBeaver 配置失败: ${msg}`, true);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 导入',
      level: 'error',
      summary: '解析 DBeaver 配置失败',
      detail: msg,
    });
  } finally {
    busy.value = false;
  }
}

async function handleExportDbeaverJson() {
  busy.value = true;
  try {
    exportedJson.value = await exportDbeaverJson();
    setStatus('已生成 DBeaver 兼容 data-sources.json（不含明文密码）');
  } catch (err) {
    setStatus(`导出 DBeaver JSON 失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleExportDbeaverDbp(
  includePasswords = true,
  profileIds?: string[],
  defaultName = 'pacer-dbeaver-export.dbp',
) {
  busy.value = true;
  try {
    const savePath = await pickSaveDbeaverDbpPath(defaultName);
    if (!savePath) return;
    const res = await exportDbeaverDbp(savePath, includePasswords, profileIds);
    const pwdTip = res.includedPasswords ? '含 AES 加密账号密码' : '不含密码';
    setStatus(`已导出 ${res.count} 个数据源到 DBeaver 项目包 (${pwdTip}) -> ${res.path}`);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 导出',
      level: 'success',
      summary: `已导出 ${res.count} 个数据源 (${pwdTip})`,
      detail: res.path,
    });
  } catch (err) {
    setStatus(`导出 DBeaver 项目包失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleExportDbeaverFolder(includePasswords = true, profileIds?: string[]) {
  busy.value = true;
  try {
    const dirPath = await pickExportFolderPath();
    if (!dirPath) return;
    const res = await exportDbeaverFolder(dirPath, includePasswords, profileIds);
    const pwdTip = res.includedPasswords ? '含加密凭证文件 credentials-config.json' : '仅连接结构';
    setStatus(`已导出 ${res.count} 个数据源至目录 (${pwdTip}) -> ${res.path}`);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'DBeaver 目录导出',
      level: 'success',
      summary: `已导出 ${res.count} 个数据源 (${res.files.length} 个文件)`,
      detail: res.files.join('\n'),
    });
  } catch (err) {
    setStatus(`导出 DBeaver 目录失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleExportConnectionsXlsx(
  includePasswords = false,
  profileIds?: string[],
  defaultName = 'pacer-connections-accounts.xlsx',
) {
  busy.value = true;
  try {
    const savePath = await pickSaveXlsxPath(defaultName);
    if (!savePath) return;
    const res = await exportConnectionsXlsx(savePath, includePasswords, profileIds);
    setStatus(`已导出 ${res.count} 条数据源账号到 Excel (.xlsx) -> ${res.path}`);
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: 'Excel 账号导出',
      level: 'success',
      summary: `已导出 ${res.count} 条数据源账号到 Excel`,
      detail: res.path,
    });
  } catch (err) {
    setStatus(`导出 Excel (.xlsx) 失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleExportSingleProfileToDbeaver(profile: ConnectionProfile) {
  const safe = profile.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  await handleExportDbeaverDbp(true, [profile.id], `${safe || 'connection'}.dbp`);
}

async function handleExportProjectToDbeaver(project: WorkspaceProject) {
  const ids = connectionsInProjectById(project.id).map((c) => c.id);
  if (ids.length === 0) {
    setStatus(`项目「${project.name}」暂无数据源可导出`, true);
    return;
  }
  const safe = project.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  await handleExportDbeaverDbp(true, ids, `${safe || 'project'}-dbeaver.dbp`);
}

async function handleExportPacerBundle(
  includePasswords = true,
  passphrase = '',
  profileIds?: string[],
  defaultName = 'pacer-connections.pacer-conn',
) {
  busy.value = true;
  try {
    const savePath = await pickSavePacerBundlePath(defaultName);
    if (!savePath) return;
    const res = await exportPacerBundle(savePath, includePasswords, passphrase, profileIds);
    const encTip = passphrase.trim()
      ? '已口令加密'
      : res.includedPasswords
        ? '含用户名与密码，跨机导入即可直接使用'
        : '不含密码';
    const msg = `已导出 ${res.count} 个连接到 Pacer 跨机连接包（${encTip}）-> ${res.path}`;
    setStatus(msg);
    showToast(`已导出 ${res.count} 个连接到跨机连接包（${encTip}）`, 'info');
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: '跨机连接包导出',
      level: 'success',
      summary: `已导出 ${res.count} 个数据源 (${encTip})`,
      detail: res.path,
    });
  } catch (err) {
    const msg = `导出 Pacer 连接包失败: ${String(err)}`;
    setStatus(msg, true);
    showToast(msg, 'error');
  } finally {
    busy.value = false;
  }
}

async function handleImportPacerBundle(
  path: string,
  passphrase = '',
  mergeMode: 'merge' | 'replace' = 'merge',
) {
  busy.value = true;
  try {
    const res = await importPacerBundle(path, passphrase, mergeMode);
    await refreshProjectsAndConnections();
    if (!selectedProfileId.value && connections.value.length > 0) {
      selectedProfileId.value = connections.value[0].id;
      if (activeTab.value && !activeTab.value.profileId) {
        activeTab.value.profileId = connections.value[0].id;
      }
    }
    const msg = `已导入 Pacer 连接包：新增 ${res.importedConnections} 个、更新 ${res.updatedConnections} 个连接，恢复 ${res.importedCredentials} 条账号密码，现可直接连接使用`;
    setStatus(msg);
    showToast(msg, 'info');
    pushProjectLog({
      projectId: activeProjectId.value,
      profileName: '跨机连接包导入',
      level: 'success',
      summary: msg,
      detail: res.warnings.length > 0 ? res.warnings.join('\n') : path,
    });
    activeModal.value = 'none';
  } catch (err) {
    const raw = String(err);
    const msg = raw.includes('PASSPHRASE_REQUIRED')
      ? '该连接包已加密，请输入导出时设置的传输加密口令后再导入'
      : `导入 Pacer 连接包失败: ${raw}`;
    setStatus(msg, true);
    showToast(msg, 'error');
  } finally {
    busy.value = false;
  }
}

async function handleExportSingleProfileToPacerBundle(profile: ConnectionProfile) {
  const safe = profile.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  await handleExportPacerBundle(true, '', [profile.id], `${safe || 'connection'}.pacer-conn`);
}

async function handleExportProjectToPacerBundle(project: WorkspaceProject) {
  const ids = connectionsInProjectById(project.id).map((c) => c.id);
  if (ids.length === 0) {
    setStatus(`项目「${project.name}」暂无数据源可导出`, true);
    return;
  }
  const safe = project.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  await handleExportPacerBundle(true, '', ids, `${safe || 'project'}.pacer-conn`);
}

// ==================== Table Actions ====================

async function ensureTableColumns(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
): Promise<ColumnMeta[]> {
  const cKey = `${profile.id}:${dbName}:${tableName}`;
  if (!columnsByKey[cKey]) {
    await loadTableMetadata(profile, dbName, tableName);
  }
  return columnsByKey[cKey] ?? [];
}

function insertGeneratedSqlSnippet(profile: ConnectionProfile, dbName: string, snippet: string) {
  if (editorCollapsed.value) {
    setEditorCollapsed(false);
  }
  if (!activeTab.value) {
    createNewConsoleTab(snippet, profile.id, dbName);
  } else {
    editorRef.value?.insertText(snippet);
  }
}

async function handleQueryTop100(profile: ConnectionProfile, dbName: string, tableName: string) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  selectedDbName.value = dbName;
  if (activeTab.value && !activeTab.value.path) {
    activeTab.value.profileId = profile.id;
    activeTab.value.dbName = dbName;
  }
  if (isRedisProfile(profile)) {
    openRedisKeyInVisual(profile, dbName, tableName);
    return;
  }
  const engineKey = engineKeyOf(profile);
  const pageSize = maxRowsLimit.value ?? 100;
  const sql = `${buildTablePageQuerySql({
    dbName,
    tableName,
    engineKey,
    limit: pageSize,
    offset: 0,
  })};`;
  await executeStatementsBatch([sql], `${tableName} (前${pageSize}行)`, profile, dbName, tableName);
}

async function handleCountTable(profile: ConnectionProfile, dbName: string, tableName: string) {
  syncActiveProjectForProfile(profile);
  if (isRedisProfile(profile)) {
    const tbl = (tablesByKey[`${profile.id}:${dbName}`] ?? []).find((t) => t.name === tableName);
    const cmd = buildRedisCountCommand(tableName, tbl?.tableType);
    await executeStatementsBatch([cmd], `${tableName} (长度统计)`, profile, dbName);
    return;
  }
  const engineKey = engineKeyOf(profile);
  const quotedTable = quoteIdentifier(tableName, engineKey);
  const sql = `SELECT COUNT(*) AS total_rows FROM ${quotedTable};`;
  await executeStatementsBatch([sql], `${tableName} (行数统计)`, profile, dbName, tableName);
}

async function handleViewDdl(profile: ConnectionProfile, dbName: string, tableName: string) {
  busy.value = true;
  try {
    const ddl = await getTableDdl(profile.id, dbName, tableName);
    ddlText.value = ddl;
    ddlTitle.value = `${profile.name} · ${dbName}.${tableName}`;
    openServiceTab('ddl');
    setStatus(
      isRedisProfile(profile) ? `已加载 Redis Key 详情: ${tableName}` : `已加载表 DDL: ${tableName}`,
    );
  } catch (err) {
    setStatus(`获取详情失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleGenSelect(profile: ConnectionProfile, dbName: string, tableName: string) {
  if (isRedisProfile(profile)) {
    const tbl = (tablesByKey[`${profile.id}:${dbName}`] ?? []).find((t) => t.name === tableName);
    const limit = maxRowsLimit.value ?? 100;
    const cmd = `${buildRedisInspectCommand(tableName, tbl?.tableType, limit)}\n`;
    insertGeneratedSqlSnippet(profile, dbName, cmd);
    setStatus(`已生成 Redis Key ${tableName} 查询命令到编辑器`);
    return;
  }
  const cols = await ensureTableColumns(profile, dbName, tableName);
  const engineKey = engineKeyOf(profile);
  const quotedTable = quoteIdentifier(tableName, engineKey);
  const colList =
    cols.length > 0 ? cols.map((c) => `  ${quoteIdentifier(c.name, engineKey)}`).join(',\n') : '  *';
  const snippet = `SELECT\n${colList}\nFROM ${quotedTable}\nLIMIT 100;\n`;
  insertGeneratedSqlSnippet(profile, dbName, snippet);
  setStatus(`已生成 ${tableName} 查询语句到编辑器`);
}

async function handleGenInsert(profile: ConnectionProfile, dbName: string, tableName: string) {
  const cols = await ensureTableColumns(profile, dbName, tableName);
  const engineKey = engineKeyOf(profile);
  const quotedTable = quoteIdentifier(tableName, engineKey);
  const targetCols = cols.length > 0 ? cols.map((c) => c.name) : ['col1', 'col2'];
  const qCols = targetCols.map((c) => `  ${quoteIdentifier(c, engineKey)}`);
  const qVals =
    cols.length > 0
      ? cols.map((c) => `  :${c.name} /* ${c.dataType} */`)
      : ['  :val1', '  :val2'];
  const snippet = `INSERT INTO ${quotedTable} (\n${qCols.join(',\n')}\n) VALUES (\n${qVals.join(',\n')}\n);\n`;
  insertGeneratedSqlSnippet(profile, dbName, snippet);
  setStatus(`已生成 ${tableName} INSERT 模板（支持参数绑定执行）`);
}

async function handleGenUpdate(profile: ConnectionProfile, dbName: string, tableName: string) {
  const cols = await ensureTableColumns(profile, dbName, tableName);
  const engineKey = engineKeyOf(profile);
  const quotedTable = quoteIdentifier(tableName, engineKey);
  const pks = cols.filter((c) => c.isPrimaryKey);
  const nonPks = cols.filter((c) => !c.isPrimaryKey);
  const setTargets = nonPks.length > 0 ? nonPks.slice(0, 6) : cols.slice(0, 4);
  const setLines =
    setTargets.length > 0
      ? setTargets.map((c) => `  ${quoteIdentifier(c.name, engineKey)} = :${c.name}`)
      : ['  col1 = :val1'];
  const whereClause =
    pks.length > 0
      ? pks.map((pk) => `${quoteIdentifier(pk.name, engineKey)} = :${pk.name}`).join(' AND ')
      : cols[0]
        ? `${quoteIdentifier(cols[0].name, engineKey)} = :${cols[0].name}`
        : 'id = :id';
  const snippet = `UPDATE ${quotedTable}\nSET\n${setLines.join(',\n')}\nWHERE ${whereClause};\n`;
  insertGeneratedSqlSnippet(profile, dbName, snippet);
  setStatus(`已生成 ${tableName} UPDATE 安全模板`);
}

async function handleCopyTableColumns(profile: ConnectionProfile, dbName: string, tableName: string) {
  const cols = await ensureTableColumns(profile, dbName, tableName);
  if (cols.length === 0) {
    setStatus(`未读取到表 ${tableName} 的字段列表`, true);
    return;
  }
  const text = cols.map((c) => c.name).join(', ');
  await copyText(text);
  setStatus(`已复制 ${tableName} 全部 ${cols.length} 个列名到剪贴板`);
}

async function handleRefreshProfile(profile: ConnectionProfile) {
  await loadDatabasesForProfile(profile, false);
  setStatus(`已刷新数据源「${profile.name}」的数据库列表`);
}

async function handleRefreshDatabase(profile: ConnectionProfile, dbName: string) {
  await loadTablesForDb(profile, dbName);
  setStatus(`已刷新 ${profile.name} / ${dbName} 表列表`);
}

async function handleRefreshTable(profile: ConnectionProfile, dbName: string, tableName: string) {
  await loadTableMetadata(profile, dbName, tableName);
  setStatus(`已刷新表 ${tableName} 字段与索引元数据`);
}

function handleDuplicateProfile(profile: ConnectionProfile) {
  const cloned: ConnectionProfile = {
    ...profile,
    id: '',
    name: `${profile.name} (副本)`,
  };
  openConnectionModal(cloned);
}

function handleNewConsoleForDb(profile: ConnectionProfile, dbName: string) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  selectedDbName.value = dbName;
  if (isRedisProfile(profile)) {
    redisWorkspaceMode.value = 'console';
  }
  const seed = isRedisProfile(profile)
    ? `-- Redis 命令控制台: ${profile.name} (${dbName})\n-- 常用命令: PING | INFO keyspace | SCAN 0 COUNT 50 | GET key | HGETALL key | LRANGE key 0 99 | ZRANGE key 0 99 WITHSCORES\nSCAN 0 COUNT 50\n`
    : '';
  createNewConsoleTab(seed, profile.id, dbName);
  setStatus(`已新建查询控制台 -> ${profile.name} / ${dbName}`);
}

// ==================== High-Frequency Table Productivity Handlers ====================

function handleOpenCreateDatabase(profile: ConnectionProfile) {
  if (isRedisProfile(profile)) {
    const msg = 'Redis 为固定逻辑库（db0-db15），无需新建数据库';
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  const rawType = typeof profile.dbType === 'string' ? profile.dbType : Object.values(profile.dbType)[0] ?? '';
  if (rawType.toLowerCase().includes('sqlite')) {
    const msg = 'SQLite 为单文件数据库，请通过右键「新建数据源实例...」创建新库文件';
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  toolDbContext.value = {
    profileId: profile.id,
    profileName: profile.name,
    profileEnv: profile.env,
    engineKey: engineKeyOf(profile),
    dbName: '',
  };
  activeToolModal.value = 'create-database';
}

async function resolveTargetDbContext(
  profile: ConnectionProfile,
  dbName: string,
): Promise<string | null> {
  if (!databasesByProfile[profile.id]) {
    await loadDatabasesForProfile(profile, false);
  }
  const availableDbs = (databasesByProfile[profile.id] ?? []).map((d) => d.name);
  const targetDb =
    dbName ||
    (selectedDbName.value && availableDbs.includes(selectedDbName.value)
      ? selectedDbName.value
      : availableDbs[0] || '');
  if (!targetDb) {
    const msg = '当前实例暂无可用数据库，请先右键「新建数据库 / Schema」';
    setStatus(msg, true);
    showToast(msg, 'warn');
    return null;
  }
  selectedDbName.value = targetDb;
  toolDbContext.value = {
    profileId: profile.id,
    profileName: profile.name,
    profileEnv: profile.env,
    engineKey: engineKeyOf(profile),
    dbName: targetDb,
    availableDatabases: availableDbs,
  };
  return targetDb;
}

async function handleOpenCreateTable(profile: ConnectionProfile, dbName: string) {
  if (isRedisProfile(profile)) {
    setStatus('Redis 为键值数据库，请在控制台直接执行 SET / HSET / LPUSH / ZADD 创建键值', true);
    return;
  }
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  const resolved = await resolveTargetDbContext(profile, dbName);
  if (!resolved) return;
  activeToolModal.value = 'create-table';
}

async function handleOpenCreateView(profile: ConnectionProfile, dbName: string) {
  if (isRedisProfile(profile)) {
    setStatus('Redis 不支持视图对象', true);
    return;
  }
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  const resolved = await resolveTargetDbContext(profile, dbName);
  if (!resolved) return;
  activeToolModal.value = 'create-view';
}

function openCreateTableFromToolbar() {
  const prof = activeProfile.value ?? connections.value[0];
  if (!prof) {
    setStatus('请先创建并连接数据源，再使用可视化新建数据表', true);
    return;
  }
  const dbName = activeTab.value?.dbName || selectedDbName.value || databasesByProfile[prof.id]?.[0]?.name || '';
  if (!dbName) {
    setStatus('请先选择一个目标数据库，再使用可视化新建数据表', true);
    return;
  }
  handleOpenCreateTable(prof, dbName);
}

async function handleExportDbDdl(profile: ConnectionProfile, dbName: string) {
  if (isRedisProfile(profile)) {
    setStatus('Redis 不使用建表 DDL，可点击任意 Key 查看详细信息模板');
    return;
  }
  busy.value = true;
  try {
    let tables = tablesByKey[`${profile.id}:${dbName}`];
    if (!tables || tables.length === 0) {
      tables = await listTables(profile.id, dbName);
      tablesByKey[`${profile.id}:${dbName}`] = tables;
    }
    if (tables.length === 0) {
      setStatus(`数据库 ${dbName} 暂无可导出的表`, true);
      return;
    }
    const parts: string[] = [
      `-- Pacer 全量建表 DDL 导出`,
      `-- 数据源: ${profile.name} (${engineKeyOf(profile)})`,
      `-- 数据库: ${dbName}`,
      `-- 表数量: ${tables.length}`,
      `-- 导出时间: ${new Date().toLocaleString()}`,
      '',
    ];
    for (const tbl of tables) {
      parts.push(`-- ----------------------------`);
      parts.push(`-- Table structure for ${tbl.name}`);
      parts.push(`-- ----------------------------`);
      try {
        const ddl = await getTableDdl(profile.id, dbName, tbl.name);
        const trimmed = ddl.trim();
        parts.push(trimmed.endsWith(';') ? trimmed : `${trimmed};`);
      } catch (err) {
        parts.push(`-- [跳过 ${tbl.name}] 获取 DDL 失败: ${String(err)}`);
      }
      parts.push('');
    }
    createNewConsoleTab(parts.join('\n'), profile.id, dbName);
    if (activeTab.value) {
      activeTab.value.title = `${dbName}_ddl.sql`;
    }
    setStatus(`已导出 ${dbName} 共 ${tables.length} 张表的建表 DDL 到新标签页`);
  } catch (err) {
    setStatus(`导出全库 DDL 失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleOpenImportTableData(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  const meta = await findTableMetaInDb(profile, dbName, tableName);
  if (isViewTableType(meta?.tableType)) {
    const msg = `「${tableName}」是数据库视图，不能导入或修改数据！`;
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  const cols = await ensureTableColumns(profile, dbName, tableName);
  toolTableContext.value = {
    profileId: profile.id,
    profileName: profile.name,
    profileEnv: profile.env,
    engineKey: engineKeyOf(profile),
    dbName,
    tableName,
    columns: cols,
  };
  activeToolModal.value = 'import-data';
}

async function handleOpenGenEntityCode(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  const cols = await ensureTableColumns(profile, dbName, tableName);
  toolTableContext.value = {
    profileId: profile.id,
    profileName: profile.name,
    profileEnv: profile.env,
    engineKey: engineKeyOf(profile),
    dbName,
    tableName,
    columns: cols,
  };
  activeToolModal.value = 'codegen';
}

async function handleGenMockData(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  const meta = await findTableMetaInDb(profile, dbName, tableName);
  if (isViewTableType(meta?.tableType)) {
    const msg = `「${tableName}」是数据库视图，不能生成写入数据的 INSERT 语句！`;
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  const cols = await ensureTableColumns(profile, dbName, tableName);
  if (cols.length === 0) {
    setStatus(`未能读取 ${tableName} 的字段定义，请先刷新元数据`, true);
    return;
  }
  const sql = generateMockInsertSql(tableName, dbName, cols, engineKeyOf(profile), 10);
  insertGeneratedSqlSnippet(profile, dbName, `${sql}\n`);
  setStatus(`已生成 ${tableName} 10 行 Mock INSERT 数据到编辑器`);
}

async function handleOpenRenameTable(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  if (!isRedisProfile(profile) && isCachedView(profile.id, dbName, tableName)) {
    const msg = `「${tableName}」是数据库视图，请通过视图 DDL 修改定义！`;
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  toolTableContext.value = {
    profileId: profile.id,
    profileName: profile.name,
    profileEnv: profile.env,
    engineKey: engineKeyOf(profile),
    dbName,
    tableName,
    columns: columnsByKey[`${profile.id}:${dbName}:${tableName}`] ?? [],
  };
  activeToolModal.value = 'rename-table';
}

async function handleTruncateTable(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  const meta = await findTableMetaInDb(profile, dbName, tableName);
  if (isViewTableType(meta?.tableType)) {
    const msg = `「${tableName}」是数据库视图，不能执行 TRUNCATE 清空操作！`;
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  const sql = buildTruncateTableSql(dbName, tableName, engineKeyOf(profile));
  await runStatementsWithGuard([sql], `清空 ${tableName}`, profile, dbName, true);
}

async function handleDropTable(
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  const meta = isRedisProfile(profile) ? undefined : await findTableMetaInDb(profile, dbName, tableName);
  const isView = isViewTableType(meta?.tableType);
  const isMatView = (meta?.tableType ?? '').toUpperCase().includes('MATERIALIZED');
  const sql = isView
    ? buildDropViewSql(dbName, tableName, engineKeyOf(profile), isMatView)
    : buildDropTableSql(dbName, tableName, engineKeyOf(profile));
  const label = isRedisProfile(profile)
    ? `删除 Key ${tableName}`
    : isView
      ? `删除视图 ${tableName}`
      : `删除表 ${tableName}`;
  await runStatementsWithGuard([sql], label, profile, dbName, true);
}

async function handleRunToolStatements(
  statements: string[],
  label: string,
  profileId: string,
  dbName: string,
  refreshDb = false,
  refreshProfile = false,
) {
  activeToolModal.value = 'none';
  const prof = connections.value.find((c) => c.id === profileId);
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await runStatementsWithGuard(statements, label, prof, dbName, true);
  if (refreshProfile) {
    await loadDatabasesForProfile(prof, false);
  } else if (refreshDb && dbName) {
    await loadTablesForDb(prof, dbName);
  }
}

function handleSendToolSqlToEditor(sql: string, profileId?: string, dbName?: string) {
  activeToolModal.value = 'none';
  const prof = profileId ? connections.value.find((c) => c.id === profileId) : activeProfile.value;
  if (prof && dbName) {
    insertGeneratedSqlSnippet(prof, dbName, `${sql}\n`);
  } else if (activeTab.value) {
    editorRef.value?.insertText(`${sql}\n`);
  } else {
    createNewConsoleTab(`${sql}\n`, profileId, dbName);
  }
  setStatus('已将生成的语句写入控制台编辑器');
}

// ==================== v0.9.6 High-Frequency Utilities ====================

function toggleFavorite(profile: ConnectionProfile, dbName: string, tableName: string) {
  const idx = favorites.value.findIndex(
    (f) => f.profileId === profile.id && f.dbName === dbName && f.tableName === tableName,
  );
  if (idx >= 0) {
    favorites.value.splice(idx, 1);
    setStatus(`已从常用收藏移除: ${dbName}.${tableName}`);
  } else {
    favorites.value.unshift({
      profileId: profile.id,
      dbName,
      tableName,
      isRedis: isRedisProfile(profile),
    });
    if (favorites.value.length > 60) {
      favorites.value.length = 60;
    }
    setStatus(`已收藏常用对象: ${dbName}.${tableName}`);
  }
  try {
    localStorage.setItem(FAVORITES_STORAGE_KEY, JSON.stringify(favorites.value));
  } catch {
    // non-fatal
  }
}

async function handleTestAllConnections() {
  if (batchTesting.value) return;
  const projectConns = connectionsInProjectById(activeProjectId.value);
  const targets = projectConns.length > 0 ? projectConns : connections.value;
  if (targets.length === 0) {
    setStatus('当前项目暂无可测试的数据源连接', true);
    return;
  }
  batchTesting.value = true;
  let okCount = 0;
  let errCount = 0;
  try {
    for (const c of targets) {
      setConnHealth(c.id, 'testing', '正在批量检测...');
    }
    const batchSize = 4;
    for (let i = 0; i < targets.length; i += batchSize) {
      const slice = targets.slice(i, i + batchSize);
      await Promise.all(
        slice.map(async (prof) => {
          try {
            const ping = await testConnection(prof.id);
            if (ping.success) {
              okCount += 1;
              setConnHealth(prof.id, 'ok', ping.serverVersion || ping.message, ping.latencyMs);
            } else {
              errCount += 1;
              setConnHealth(prof.id, 'error', ping.message, ping.latencyMs);
            }
          } catch (err) {
            errCount += 1;
            setConnHealth(prof.id, 'error', String(err));
          }
        }),
      );
    }
    setStatus(`批量测活完成：${okCount} 个连接正常，${errCount} 个异常`, errCount > 0 && okCount === 0);
  } finally {
    batchTesting.value = false;
  }
}

function resolveActiveDbTarget(
  explicitProfile?: ConnectionProfile | null,
  explicitDb?: string,
): { profile: ConnectionProfile; dbName: string } | null {
  const prof = explicitProfile ?? activeProfile.value ?? connections.value[0];
  if (!prof) {
    setStatus('请先创建或选择一个数据源连接', true);
    return null;
  }
  const dbName =
    explicitDb ||
    (prof.id === activeTab.value?.profileId ? activeTab.value?.dbName : '') ||
    (prof.id === selectedProfileId.value ? selectedDbName.value : '') ||
    databasesByProfile[prof.id]?.[0]?.name ||
    (isRedisProfile(prof) ? 'db0' : '');
  return { profile: prof, dbName };
}

function handleOpenObjectSearch(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  advancedInitialProfileId.value = target?.profile.id ?? connections.value[0]?.id ?? '';
  advancedInitialDbName.value = target?.dbName ?? '';
  advancedInitialTableName.value = '';
  advancedModalKind.value = 'object-search';
}

function handleOpenSchemaDiff(
  profile?: ConnectionProfile,
  dbName?: string,
  tableName?: string,
) {
  const target = resolveActiveDbTarget(profile, dbName);
  advancedInitialProfileId.value = target?.profile.id ?? '';
  advancedInitialDbName.value = target?.dbName ?? '';
  advancedInitialTableName.value = tableName ?? inspectedTable.value?.tableName ?? '';
  advancedModalKind.value = 'schema-diff';
}

function handleOpenAlterTable(profile: ConnectionProfile, dbName: string, tableName: string) {
  if (isRedisProfile(profile)) {
    void handleOpenRedisEditKey(profile, dbName, tableName);
    return;
  }
  if (isCachedView(profile.id, dbName, tableName)) {
    const msg = `「${tableName}」是数据库视图，不能修改表结构！`;
    setStatus(msg, true);
    showToast(msg, 'warn');
    return;
  }
  syncActiveProjectForProfile(profile);
  advancedInitialProfileId.value = profile.id;
  advancedInitialDbName.value = dbName;
  advancedInitialTableName.value = tableName;
  advancedModalKind.value = 'alter-table';
}

async function runSimpleCollect(
  profileId: string,
  dbName: string,
  sql: string,
): Promise<Array<Record<string, unknown>>> {
  const rows: Array<Record<string, unknown>> = [];
  await executeSql(profileId, dbName, sql, 500, (chunk) => {
    rows.push(...chunk.rows);
  });
  return rows;
}

function handleOpenRedisNewKey(profile: ConnectionProfile, dbName: string) {
  syncActiveProjectForProfile(profile);
  selectedProfileId.value = profile.id;
  selectedDbName.value = dbName || 'db0';
  if (activeTab.value && !activeTab.value.path) {
    activeTab.value.profileId = profile.id;
    activeTab.value.dbName = dbName || 'db0';
  }
  redisWorkspaceMode.value = 'visual';
  redisNewKeyTrigger.value += 1;
}

async function handleOpenRedisEditKey(
  profile: ConnectionProfile,
  dbName: string,
  keyName: string,
) {
  openRedisKeyInVisual(profile, dbName, keyName);
}

async function handleDumpSql(
  profile: ConnectionProfile,
  dbName: string,
  tableNames: string[] | null,
  includeData: boolean,
) {
  if (isRedisProfile(profile)) {
    setStatus('Redis 不支持导出 SQL 转储文件，请在结果网格中导出 XLSX/JSON/CSV', true);
    return;
  }
  const baseName =
    tableNames && tableNames.length === 1
      ? `${tableNames[0]}${includeData ? '_full' : '_schema'}.sql`
      : `${dbName || profile.name}${includeData ? '_full' : '_schema'}.sql`;
  const safeFileName = baseName.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
  const savePath = await pickSaveSqlDumpPath(safeFileName);
  if (!savePath) return;

  busy.value = true;
  try {
    const res = await exportSqlDump({
      profileId: profile.id,
      dbName,
      tableNames,
      includeData,
      maxRowsPerTable: 20000,
      path: savePath,
    });
    const truncNote =
      res.truncatedTables.length > 0
        ? `（单表上限 20,000 行截断: ${res.truncatedTables.join(', ')}）`
        : '';
    setStatus(`SQL 转储完成：${res.tableCount} 张表，${res.rowCount} 行数据 -> ${res.path}${truncNote}`);
    pushProjectLog({
      projectId: profile.projectId,
      profileId: profile.id,
      profileName: profile.name,
      dbName,
      level: 'success',
      summary: `已转储 SQL 文件 (${res.tableCount} 表, ${res.rowCount} 行)${truncNote}`,
      detail: res.path,
    });
  } catch (err) {
    setStatus(`转储 SQL 文件失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleRunLocalSqlFile(profile: ConnectionProfile, dbName: string) {
  const path = await pickSqlScriptFile();
  if (!path) return;
  const fileName = path.split(/[\\/]/).pop() || path;
  if (isRedisProfile(profile)) {
    try {
      const opened = await openTextFile(path);
      const stmts = splitRedisCommands(opened.content.trim());
      if (stmts.length === 0) {
        setStatus('所选命令文件为空', true);
        return;
      }
      await runStatementsWithGuard(stmts, `运行脚本 ${opened.name}`, profile, dbName, true);
    } catch (err) {
      setStatus(`读取或执行命令文件失败: ${String(err)}`, true);
    }
    return;
  }

  busy.value = true;
  queryExecuting.value = true;
  const queryId = startQueryTimer();
  openServiceTab('output');
  setStatus(`正在服务端流式执行脚本 ${fileName}...`);
  pushProjectLog({
    projectId: profile.projectId,
    profileId: profile.id,
    profileName: profile.name,
    dbName: dbName || undefined,
    level: 'sql',
    summary: `开始流式执行 SQL 脚本: ${fileName}`,
    detail: path,
  });

  try {
    const res = await runSqlFileStream(
      profile.id,
      dbName || null,
      path,
      false,
      (prog) => {
        setStatus(
          `正在执行 ${fileName}：已执行 ${prog.executedStatements} 条（失败 ${prog.failedStatements}）...`,
        );
      },
      queryId,
    );
    const firstErr = res.errors?.[0] ?? '';
    const tail = res.cancelled
      ? '（已用户取消）'
      : res.failedStatements > 0
        ? `（失败 ${res.failedStatements} 条：${firstErr}）`
        : '';
    setStatus(
      `脚本执行完成 ${fileName}：共 ${res.totalStatements} 条 · 成功 ${res.succeededStatements} 条 · ${res.durationMs} ms${tail}`,
      res.failedStatements > 0 || res.cancelled,
    );
    pushProjectLog({
      projectId: profile.projectId,
      profileId: profile.id,
      profileName: profile.name,
      dbName: dbName || undefined,
      level: res.failedStatements > 0 ? 'error' : 'success',
      durationMs: res.durationMs,
      summary: `脚本 ${fileName} 完成：共 ${res.totalStatements} 条（成功 ${res.succeededStatements} / 失败 ${res.failedStatements}）`,
      detail: firstErr || path,
    });
    if (dbName) {
      void loadTablesForDb(profile, dbName);
    }
    void refreshHistory();
  } catch (err) {
    setStatus(`流式执行 SQL 脚本失败: ${String(err)}`, true);
  } finally {
    stopQueryTimer();
    queryExecuting.value = false;
    busy.value = false;
    void refreshActiveConnections();
    void refreshTransactionStatus(profile.id);
  }
}

async function handleExportFullQuery(tab: ResultTabItem, format: 'xlsx' | 'csv' | 'json') {
  const defaultName = `${tab.sourceTable || 'query_result'}_full.${format}`;
  const savePath = await pickQueryExportPath(defaultName, format);
  if (!savePath) return;

  busy.value = true;
  queryExecuting.value = true;
  const queryId = startQueryTimer();
  setStatus(`正在流式导出完整结果集至 ${format.toUpperCase()}...`);
  try {
    const res = await exportQueryToFile({
      profileId: tab.profileId,
      dbName: tab.dbName || null,
      sql: tab.sql,
      format,
      path: savePath,
      sheetName: tab.sourceTable || 'Result',
      queryId,
      onProgressUpdate: (prog) => {
        setStatus(`正在流式导出 (${format.toUpperCase()})：已写入 ${prog.exportedRows} 行...`);
      },
    });
    setStatus(
      `流式导出完成：共写入 ${res.exportedRows} 行 · ${res.durationMs} ms -> ${res.path}`,
    );
    pushProjectLog({
      projectId: connections.value.find((c) => c.id === tab.profileId)?.projectId,
      profileId: tab.profileId,
      profileName: tab.profileName,
      dbName: tab.dbName || undefined,
      level: 'success',
      durationMs: res.durationMs,
      summary: `流式导出 ${res.exportedRows} 行至 ${format.toUpperCase()}`,
      detail: res.path,
    });
  } catch (err) {
    setStatus(`流式导出查询结果失败: ${String(err)}`, true);
  } finally {
    stopQueryTimer();
    queryExecuting.value = false;
    busy.value = false;
  }
}

function handleOpenServerMonitor(profile?: ConnectionProfile) {
  const prof = profile ?? activeProfile.value ?? connections.value[0] ?? null;
  if (!prof) {
    setStatus('请先创建并选择数据源，再打开服务器监控', true);
    return;
  }
  serverMonitorProfile.value = prof;
  serverMonitorVisible.value = true;
}

async function handleKillServerSession(sql: string, label: string, profile: ConnectionProfile) {
  await runStatementsWithGuard([sql], label, profile, '', true);
}

async function handleOpenErDiagram(profile?: ConnectionProfile, dbName?: string) {
  const target = resolveActiveDbTarget(profile, dbName);
  if (!target || !target.dbName) {
    setStatus('请先选择一个关系型数据库后再查看 ER 关系图', true);
    return;
  }
  if (isRedisProfile(target.profile)) {
    setStatus('Redis 为键值数据库，不适用 ER 表关系图', true);
    return;
  }
  syncActiveProjectForProfile(target.profile);
  busy.value = true;
  try {
    const tKey = `${target.profile.id}:${target.dbName}`;
    let tables = tablesByKey[tKey];
    if (!tables || tables.length === 0) {
      tables = await listTables(target.profile.id, target.dbName);
      tablesByKey[tKey] = tables;
    }
    const toFetch = tables
      .slice(0, 48)
      .filter(
        (tb) =>
          !columnsByKey[`${target.profile.id}:${target.dbName}:${tb.name}`] ||
          !foreignKeysByKey[`${target.profile.id}:${target.dbName}:${tb.name}`],
      );
    for (let i = 0; i < toFetch.length; i += 6) {
      const batch = toFetch.slice(i, i + 6);
      await Promise.all(
        batch.map(async (tb) => {
          const ck = `${target.profile.id}:${target.dbName}:${tb.name}`;
          const [colsRes, fksRes] = await Promise.all([
            columnsByKey[ck]
              ? Promise.resolve(columnsByKey[ck])
              : listColumns(target.profile.id, target.dbName, tb.name).catch(() => [] as ColumnMeta[]),
            foreignKeysByKey[ck]
              ? Promise.resolve(foreignKeysByKey[ck])
              : listForeignKeys(target.profile.id, target.dbName, tb.name).catch(() => [] as ForeignKeyMeta[]),
          ]);
          setBoundedCacheEntry(columnsByKey, ck, colsRes);
          setBoundedCacheEntry(foreignKeysByKey, ck, fksRes);
        }),
      );
    }
    erDiagramProfile.value = target.profile;
    erDiagramDbName.value = target.dbName;
    erDiagramVisible.value = true;
  } catch (err) {
    setStatus(`加载 ER 关系图元数据失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function handleRunAdvancedStatements(
  statements: string[],
  label: string,
  profileId: string,
  dbName: string,
  refreshDb = false,
) {
  const editedTable = advancedInitialTableName.value;
  advancedModalKind.value = 'none';
  const prof = connections.value.find((c) => c.id === profileId);
  if (!prof) {
    setStatus('未找到目标数据源连接', true);
    return;
  }
  await runStatementsWithGuard(statements, label, prof, dbName, true);
  if (refreshDb) {
    if (editedTable) {
      delete columnsByKey[`${prof.id}:${dbName}:${editedTable}`];
      delete indexesByKey[`${prof.id}:${dbName}:${editedTable}`];
    }
    await loadTablesForDb(prof, dbName);
    if (editedTable && !isRedisProfile(prof)) {
      await loadTableMetadata(prof, dbName, editedTable);
    }
  }
}

function handleSendAdvancedSqlToEditor(sql: string, profileId?: string, dbName?: string) {
  advancedModalKind.value = 'none';
  handleSendToolSqlToEditor(sql, profileId, dbName);
}

function handleJumpQueryFromTool(profileId: string, dbName: string, tableName: string) {
  const prof = connections.value.find((c) => c.id === profileId);
  if (prof) {
    void handleQueryTop100(prof, dbName, tableName);
  }
}

function handleJumpStructureFromTool(profileId: string, dbName: string, tableName: string) {
  const prof = connections.value.find((c) => c.id === profileId);
  if (prof) {
    void selectTableNode(prof, dbName, tableName);
  }
}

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

function handleConvertSelectionToIn() {
  const tab = activeTab.value;
  if (!tab || tab.readOnly) return;
  const sel = tab.cursor.selectedText;
  if (!sel.trim()) {
    setStatus('请先选中多行/逗号分隔的列表文本（如 1001, 1002）', true);
    return;
  }
  const inClause = convertSelectionToSqlIn(sel);
  editorRef.value?.replaceSelection(inClause);
  setStatus(`已将选区转换为 SQL IN 条件: ${inClause.slice(0, 60)}${inClause.length > 60 ? '...' : ''}`);
}

function handleTransformSqlCase(mode: 'upper' | 'lower') {
  const tab = activeTab.value;
  if (!tab || tab.readOnly) return;
  const sel = tab.cursor.selectedText;
  if (sel.trim()) {
    editorRef.value?.replaceSelection(transformSqlTextCase(sel, mode));
    setStatus(`已将选中 SQL 转为${mode === 'upper' ? '大写' : '小写'}`);
  } else {
    updateTabContent(transformSqlTextCase(tab.content, mode));
    setStatus(`已将全文 SQL 转为${mode === 'upper' ? '大写' : '小写'}`);
  }
}

function handleMinifyActiveSql() {
  const tab = activeTab.value;
  if (!tab || tab.readOnly) return;
  const sel = tab.cursor.selectedText;
  if (sel.trim()) {
    editorRef.value?.replaceSelection(minifySqlText(sel));
    setStatus('已将选中 SQL 压缩为单行');
  } else {
    updateTabContent(minifySqlText(tab.content));
    setStatus('已将当前控制台 SQL 压缩为单行');
  }
}

async function handleCopySqlAsCode(style: 'java' | 'json') {
  const tab = activeTab.value;
  if (!tab) return;
  const source = tab.cursor.selectedText.trim() || tab.content.trim();
  if (!source) {
    setStatus('当前编辑器为空，无内容可复制', true);
    return;
  }
  const code = escapeSqlAsCodeString(source, style);
  await copyText(code);
  setStatus(`已复制为 ${style === 'java' ? 'Java StringConcat' : 'JSON String'} 格式`);
}

async function refreshHistory() {
  if (!isTauriRuntime()) return;
  try {
    historyEntries.value = await listQueryHistory();
  } catch {
    // non-fatal
  }
}

function mergeResultTabsWithPins(incoming: ResultTabItem[]): ResultTabItem[] {
  const pinnedExisting = resultTabs.value.filter((r) => r.pinned).slice(0, 12);
  const unpinnedExisting = resultTabs.value.filter((r) => !r.pinned);
  const maxTotal = 16;
  return [...pinnedExisting, ...incoming, ...unpinnedExisting].slice(
    0,
    Math.max(maxTotal, pinnedExisting.length + incoming.length),
  );
}

function togglePinResultTab(id: string) {
  const target = resultTabs.value.find((r) => r.id === id);
  if (target) {
    target.pinned = !target.pinned;
  }
}

function closeOtherResultTabs(keepId: string) {
  resultTabs.value = resultTabs.value.filter((r) => r.id === keepId || r.pinned);
  resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
  if (!resultTabs.value.some((r) => r.id === activeResultTabId.value)) {
    activeResultTabId.value = keepId;
  }
}

function closeResultTab(id: string) {
  resultTabs.value = resultTabs.value.filter((r) => r.id !== id);
  resultGridRef.value?.pruneTabState(resultTabs.value.map((r) => r.id));
  if (activeResultTabId.value === id) {
    activeResultTabId.value = resultTabs.value[0]?.id ?? '';
  }
}

function loadHistorySqlIntoEditor(entry: QueryHistoryEntry) {
  createNewConsoleTab(entry.sql, entry.profileId, entry.database ?? '');
  setStatus(`已从执行历史载入 SQL (${entry.profileName})`);
}

async function handleToggleHistoryPin(entry: QueryHistoryEntry) {
  try {
    const next = await toggleHistoryPin(entry.id);
    historyEntries.value = historyEntries.value.map((item) =>
      item.id === entry.id ? { ...item, pinned: next } : item,
    );
    void refreshHistory();
    setStatus(next ? '已置顶收藏该历史记录' : '已取消历史记录置顶');
  } catch (err) {
    setStatus(`更新历史收藏状态失败: ${String(err)}`, true);
  }
}

async function handleDeleteHistoryEntry(entry: QueryHistoryEntry) {
  try {
    await deleteHistoryEntry(entry.id);
    historyEntries.value = historyEntries.value.filter((h) => h.id !== entry.id);
    setStatus('已删除该条查询历史记录');
  } catch (err) {
    setStatus(`删除查询历史失败: ${String(err)}`, true);
  }
}

async function handleRerunHistorySql(entry: QueryHistoryEntry) {
  const prof = connections.value.find((c) => c.id === entry.profileId);
  if (!prof) {
    loadHistorySqlIntoEditor(entry);
    setStatus('原数据源已不存在，已将 SQL 载入新控制台', true);
    return;
  }
  const stmts = isRedisProfile(prof) ? splitRedisCommands(entry.sql) : [entry.sql];
  await runStatementsWithGuard(stmts, `重放历史 (${entry.profileName})`, prof, entry.database ?? '');
}

const ARCHIVE_DOC_EXT_RE = /\.(md|markdown|mdx|sql|ddl|dml|psql|txt)$/i;

const openDocCandidates = computed<SqlDocCandidate[]>(() =>
  tabs.value
    .filter((tb) => Boolean(tb.path))
    .map((tb) => ({
      path: tb.path as string,
      title: tb.title,
    })),
);

const workspaceDocCandidates = computed<SqlDocCandidate[]>(() => {
  const list: SqlDocCandidate[] = [];
  const seen = new Set<string>();
  const pushEntry = (entry: WorkspaceFileEntry) => {
    if (entry.isDir || !entry.path || !ARCHIVE_DOC_EXT_RE.test(entry.name)) return;
    const norm = entry.path.replace(/\\/g, '/');
    if (seen.has(norm)) return;
    seen.add(norm);
    list.push({ path: norm, title: entry.name });
  };
  for (const e of workspaceEntries.value) pushEntry(e);
  for (const kids of Object.values(fileTreeChildren)) {
    for (const e of kids) pushEntry(e);
  }
  return list;
});

function recordArchiveDocTarget(path: string) {
  const norm = path.replace(/\\/g, '/');
  recentArchiveDocs.value = [norm, ...recentArchiveDocs.value.filter((p) => p !== norm)].slice(0, 10);
  localStorage.setItem('pacergrip.sqlArchiveTargets', JSON.stringify(recentArchiveDocs.value));
}

function openSqlToDocModal(ctx: SqlToDocContext) {
  sqlToDocContext.value = ctx;
  sqlToDocError.value = null;
  sqlToDocNeedsReauth.value = false;
  sqlToDocVisible.value = true;
}

function handleArchiveHistorySql(entry: QueryHistoryEntry, projectName: string) {
  openSqlToDocModal({
    sql: entry.sql,
    projectName: projectName || undefined,
    profileName: entry.profileName,
    database: entry.database ?? undefined,
    timestamp: entry.timestamp,
    durationMs: entry.durationMs,
    success: entry.success,
  });
}

function handleArchiveEditorSql() {
  const tab = activeTab.value;
  if (!tab) return;
  let sql = tab.cursor.selectedText.trim();
  if (!sql && tab.cursor.activeStatement) {
    sql = tab.content.slice(tab.cursor.activeStatement.from, tab.cursor.activeStatement.to).trim();
  }
  if (!sql) {
    sql = tab.content.trim();
  }
  if (!sql) {
    setStatus('当前编辑器没有可归档的 SQL 内容', true);
    return;
  }
  const prof = activeProfile.value;
  const proj = projects.value.find((p) => p.id === (prof?.projectId || activeProjectId.value));
  openSqlToDocModal({
    sql,
    projectName: proj?.name,
    profileName: prof?.name,
    database: tab.dbName || selectedDbName.value || undefined,
    timestamp: formatNowTimestamp(),
  });
}

async function handleConfirmArchiveSqlToDoc(payload: SqlToDocSubmitPayload) {
  const targetPath = payload.targetPath.trim();
  if (!targetPath) return;

  sqlToDocSaving.value = true;
  sqlToDocError.value = null;
  sqlToDocNeedsReauth.value = false;

  try {
    const format = detectDocFormat(targetPath);
    const formattedEntry = formatSqlDocEntry(
      {
        sql: payload.sql,
        title: payload.title,
        description: payload.description,
        projectName: payload.projectName,
        profileName: payload.profileName,
        database: payload.database,
        timestamp: payload.timestamp,
        durationMs: payload.durationMs,
        success: payload.success,
        includeMeta: payload.includeMeta,
      },
      format,
    );

    const normTarget = targetPath.replace(/\\/g, '/').toLowerCase();
    const openTab = tabs.value.find(
      (tb) => tb.path && tb.path.replace(/\\/g, '/').toLowerCase() === normTarget,
    );

    let finalPath = targetPath;

    if (openTab) {
      const merged = mergeDocContent(openTab.content, formattedEntry, {
        format,
        filePath: targetPath,
        position: payload.position,
        lineEnding: openTab.lineEnding,
      });
      const stats = await saveTextFile(
        openTab.path as string,
        merged,
        openTab.encoding,
        openTab.lineEnding,
        openTab.hasBom,
      );
      finalPath = stats.path;
      openTab.path = stats.path;
      openTab.content = merged;
      openTab.savedContent = merged;
      openTab.encoding = stats.encoding;
      openTab.hasBom = stats.hasBom;
      openTab.lineEnding = stats.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
      openTab.byteSize = stats.byteSize;
      if (payload.openAfterSave) {
        if (editorCollapsed.value) setEditorCollapsed(false);
        activeTabId.value = openTab.id;
      }
    } else {
      let existingContent = '';
      let encoding = 'UTF-8';
      let lineEnding: 'LF' | 'CRLF' = 'LF';
      let hasBom = false;

      try {
        const dto = await openTextFile(targetPath);
        existingContent = dto.content;
        encoding = dto.encoding || 'UTF-8';
        lineEnding = dto.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
        hasBom = Boolean(dto.hasBom);
      } catch (readErr) {
        if (isUnauthorizedFileError(readErr)) {
          sqlToDocError.value =
            '该路径尚未在当前工作区授权，请点击「重新选择文件授权」确认一次，后续将自动记住授权。';
          sqlToDocNeedsReauth.value = true;
          return;
        }
        if (!isFileNotFoundError(readErr)) {
          throw readErr;
        }
        // 新建文件场景：磁盘尚无该文件，直接创建并写入
      }

      const merged = mergeDocContent(existingContent, formattedEntry, {
        format,
        filePath: targetPath,
        position: payload.position,
        lineEnding,
      });
      const stats = await saveTextFile(targetPath, merged, encoding, lineEnding, hasBom);
      finalPath = stats.path;

      if (payload.openAfterSave) {
        if (editorCollapsed.value) setEditorCollapsed(false);
        await openLocalFileByPath(finalPath);
      }
    }

    recordArchiveDocTarget(finalPath);
    recordRecentFile(finalPath);
    if (mountedDir.value) {
      await loadDirectory(mountedDir.value);
    }
    sqlToDocVisible.value = false;
    setStatus(`已将 SQL 添加到文档: ${extractFileName(finalPath)}`);
  } catch (err) {
    if (isUnauthorizedFileError(err)) {
      sqlToDocError.value =
        '该文档尚未在当前工作区授权，请点击「重新选择文件授权」确认一次，后续将自动记住授权。';
      sqlToDocNeedsReauth.value = true;
    } else {
      sqlToDocError.value = `写入文档失败: ${String(err)}`;
    }
  } finally {
    sqlToDocSaving.value = false;
  }
}

// ==================== File & Markdown Operations ====================

function createNewConsoleTab(
  initialSql = '',
  profileId?: string,
  dbName?: string,
  customTitle?: string,
) {
  if (editorCollapsed.value) {
    setEditorCollapsed(false);
  }
  if (isTabletViewport.value) {
    leftTool.value = null;
    rightTool.value = null;
  } else if (isPhoneViewport.value) {
    mobilePane.value = 'editor';
  }
  consoleCounter += 1;
  const id = `console-${Date.now()}-${consoleCounter}`;
  const current = activeTab.value;
  const preferredProfileId =
    (profileId && profileId.trim() ? profileId.trim() : null) ??
    (current?.profileId && current.profileId.trim() ? current.profileId.trim() : null);
  const resolvedProfileId = resolveValidProfileId(preferredProfileId);
  const sameProfileAsCurrent =
    Boolean(resolvedProfileId) && current?.profileId === resolvedProfileId;
  const resolvedDbName =
    (dbName && dbName.trim() ? dbName.trim() : '') ||
    (sameProfileAsCurrent && current?.dbName ? current.dbName : '') ||
    (resolvedProfileId === selectedProfileId.value ? selectedDbName.value : '') ||
    '';
  if (resolvedProfileId) {
    selectedProfileId.value = resolvedProfileId;
  }
  if (resolvedDbName || !selectedDbName.value) {
    selectedDbName.value = resolvedDbName;
  }
  const resolvedProf = connections.value.find((c) => c.id === resolvedProfileId) ?? null;
  if (resolvedProf && isRedisProfile(resolvedProf)) {
    redisWorkspaceMode.value = 'console';
  }
  const safeCustomTitle = customTitle?.trim();
  const tab: EditorTab = {
    id,
    title: safeCustomTitle ? safeCustomTitle : `console_${consoleCounter}.sql`,
    path: null,
    fileKind: 'sql',
    content: initialSql,
    savedContent: initialSql,
    encoding: 'UTF-8',
    hasBom: false,
    lineEnding: 'LF',
    byteSize: estimateUtf8Bytes(initialSql),
    readOnly: false,
    profileId: resolvedProfileId,
    dbName: resolvedDbName,
    mdViewMode: 'source',
    cursor: createEmptyCursor(initialSql),
  };
  tabs.value.push(tab);
  activeTabId.value = id;
  scheduleAstInspect();
  void nextTick(() => {
    editorRef.value?.focus();
  });
  if (isTauriRuntime()) {
    void saveConsoleScratch(tab.title, tab.content)
      .then((p) => {
        if (p) {
          consoleScratchPaths[tab.id] = p;
          lastSavedScratchContent[tab.id] = tab.content;
        }
      })
      .catch(() => {});
  }
}

function cleanupTabMaps(tabId: string) {
  delete errorDiagnosticByTab[tabId];
  delete lastSavedScratchContent[tabId];
  delete consoleScratchPaths[tabId];
  const pendingTimer = byteSizeTimers.get(tabId);
  if (pendingTimer !== undefined) {
    window.clearTimeout(pendingTimer);
    byteSizeTimers.delete(tabId);
  }
}

function pushClosedTabs(list: EditorTab[]) {
  if (list.length === 0) return;
  for (let i = list.length - 1; i >= 0; i--) {
    const item = list[i];
    if (item.profileId) selectedProfileId.value = item.profileId;
    if (item.dbName) selectedDbName.value = item.dbName;
    cleanupTabMaps(item.id);
    closedTabsStack.value.unshift({ ...item });
  }
  if (closedTabsStack.value.length > 30) {
    closedTabsStack.value.length = 30;
  }
}

function closeEditorTab(id: string, force = false) {
  const idx = tabs.value.findIndex((t) => t.id === id);
  if (idx < 0) return;
  const closing = tabs.value[idx];
  if (!force && closing.path && isTabDirty(closing)) {
    pendingCloseTabId.value = id;
    unsavedContext.value = { title: closing.title, path: closing.path };
    activeModal.value = 'unsaved';
    return;
  }
  pushClosedTabs([closing]);
  if (sessionIsolationMode.value === 'per-console' && closing.profileId) {
    delete txStatusBySession[getTxStatusKey(closing.profileId, closing.id)];
    delete searchPathBySession[getTxStatusKey(closing.profileId, closing.id)];
    void closeConsoleSession(closing.profileId, closing.id).catch(() => {});
  }
  tabs.value = tabs.value.filter((t) => t.id !== id);
  if (splitTabId.value === id) {
    splitTabId.value = null;
  }
  if (tabs.value.length === 0) {
    activeTabId.value = '';
    astAnalysis.value = null;
    return;
  }
  if (activeTabId.value === id) {
    const next = tabs.value[Math.max(0, idx - 1)] ?? tabs.value[0];
    if (next) activeTabId.value = next.id;
  }
}

async function confirmUnsavedSaveClose() {
  const targetId = pendingCloseTabId.value;
  activeModal.value = 'none';
  pendingCloseTabId.value = null;
  unsavedContext.value = null;
  if (!targetId) return;
  const prevActive = activeTabId.value;
  activeTabId.value = targetId;
  await saveActiveTab(false);
  const stillDirty = tabs.value.find((t) => t.id === targetId && isTabDirty(t));
  if (!stillDirty) {
    closeEditorTab(targetId, true);
  } else if (prevActive && tabs.value.some((t) => t.id === prevActive)) {
    activeTabId.value = prevActive;
  }
}

function confirmUnsavedDiscardClose() {
  const targetId = pendingCloseTabId.value;
  activeModal.value = 'none';
  pendingCloseTabId.value = null;
  unsavedContext.value = null;
  if (targetId) {
    closeEditorTab(targetId, true);
  }
}

function closeOtherTabs(keepId: string) {
  const target = tabs.value.find((t) => t.id === keepId);
  if (!target) return;
  const toClose = tabs.value.filter((t) => t.id !== keepId && !t.pinned);
  pushClosedTabs(toClose);
  tabs.value = tabs.value.filter((t) => t.id === keepId || Boolean(t.pinned));
  activeTabId.value = target.id;
  if (splitTabId.value && !tabs.value.some((t) => t.id === splitTabId.value)) {
    splitTabId.value = null;
  }
  scheduleAstInspect();
}

function closeAllTabs() {
  if (tabs.value.length === 0) return;
  const toClose = tabs.value.filter((t) => !t.pinned);
  pushClosedTabs(toClose);
  tabs.value = tabs.value.filter((t) => Boolean(t.pinned));
  if (tabs.value.length === 0) {
    activeTabId.value = '';
    splitTabId.value = null;
    astAnalysis.value = null;
  } else {
    activeTabId.value = tabs.value[0].id;
    if (splitTabId.value && !tabs.value.some((t) => t.id === splitTabId.value)) {
      splitTabId.value = null;
    }
  }
}

function closeTabsToLeft(targetId: string) {
  const targetIdx = tabs.value.findIndex((t) => t.id === targetId);
  if (targetIdx <= 0) return;
  const toClose = tabs.value.slice(0, targetIdx);
  pushClosedTabs(toClose);
  tabs.value = tabs.value.slice(targetIdx);
  if (!tabs.value.some((t) => t.id === activeTabId.value)) {
    activeTabId.value = targetId;
  }
  if (splitTabId.value && !tabs.value.some((t) => t.id === splitTabId.value)) {
    splitTabId.value = null;
  }
}

function closeTabsToRight(targetId: string) {
  const targetIdx = tabs.value.findIndex((t) => t.id === targetId);
  if (targetIdx < 0 || targetIdx >= tabs.value.length - 1) return;
  const toClose = tabs.value.slice(targetIdx + 1);
  pushClosedTabs(toClose);
  tabs.value = tabs.value.slice(0, targetIdx + 1);
  if (!tabs.value.some((t) => t.id === activeTabId.value)) {
    activeTabId.value = targetId;
  }
  if (splitTabId.value && !tabs.value.some((t) => t.id === splitTabId.value)) {
    splitTabId.value = null;
  }
}

function closeUnmodifiedTabs() {
  const toClose = tabs.value.filter((t) => !isTabDirty(t));
  if (toClose.length === 0) return;
  pushClosedTabs(toClose);
  tabs.value = tabs.value.filter((t) => isTabDirty(t));
  if (tabs.value.length === 0) {
    activeTabId.value = '';
    splitTabId.value = null;
    astAnalysis.value = null;
  } else {
    if (!tabs.value.some((t) => t.id === activeTabId.value)) {
      activeTabId.value = tabs.value[0].id;
    }
    if (splitTabId.value && !tabs.value.some((t) => t.id === splitTabId.value)) {
      splitTabId.value = null;
    }
  }
}

// Editor Tab Right-Click Context Menu
const tabCtxMenu = reactive<{
  visible: boolean;
  x: number;
  y: number;
  tabId: string;
}>({
  visible: false,
  x: 0,
  y: 0,
  tabId: '',
});

const tabCtxTab = computed<EditorTab | null>(
  () => tabs.value.find((t) => t.id === tabCtxMenu.tabId) ?? null,
);

const tabCtxIndex = computed<number>(
  () => tabs.value.findIndex((t) => t.id === tabCtxMenu.tabId),
);

function openTabContextMenu(ev: MouseEvent, tab: EditorTab) {
  ev.preventDefault();
  ev.stopPropagation();
  openMenu.value = null;
  const maxX = Math.max(8, window.innerWidth - 220);
  const maxY = Math.max(8, window.innerHeight - 310);
  tabCtxMenu.x = Math.min(ev.clientX, maxX);
  tabCtxMenu.y = Math.min(ev.clientY, maxY);
  tabCtxMenu.tabId = tab.id;
  tabCtxMenu.visible = true;
}

function reopenLastClosedTab() {
  const last = closedTabsStack.value.shift();
  if (!last) return;
  const revived: EditorTab = { ...last, id: `tab-${Date.now()}` };
  tabs.value.push(revived);
  activeTabId.value = revived.id;
  if (revived.profileId) selectedProfileId.value = revived.profileId;
  if (revived.dbName) selectedDbName.value = revived.dbName;
  scheduleAstInspect();
  setStatus(`已恢复标签页: ${revived.title}`);
}

function switchAdjacentTab(delta: number) {
  if (tabs.value.length <= 1) return;
  const idx = tabs.value.findIndex((t) => t.id === activeTabId.value);
  if (idx < 0) return;
  const nextIdx = (idx + delta + tabs.value.length) % tabs.value.length;
  activeTabId.value = tabs.value[nextIdx].id;
}

function recordRecentFile(path: string) {
  const norm = normalizeSlashPath(path);
  if (!norm) return;
  recentFiles.value = [norm, ...recentFiles.value.filter((p) => !sameFsPath(p, norm))].slice(0, 12);
  localStorage.setItem('pacergrip.recentFiles', JSON.stringify(recentFiles.value));
}

function openFileDtoInTab(dto: OpenedFileDto) {
  const existing = tabs.value.find((t) => t.path && sameFsPath(t.path, dto.path));
  const defaultMdMode: EditorTab['mdViewMode'] = 'preview';
  const savedBinding = getFileDbBinding(dto.path);
  const boundProf = savedBinding
    ? connections.value.find((c) => c.id === savedBinding.profileId)
    : undefined;

  let targetTab: EditorTab;
  if (existing) {
    existing.content = dto.content;
    existing.savedContent = dto.content;
    existing.encoding = dto.encoding;
    existing.hasBom = dto.hasBom;
    existing.lineEnding = dto.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
    existing.byteSize = dto.byteSize;
    existing.fileKind = dto.fileKind;
    existing.cursor = createEmptyCursor(dto.content);
    if (boundProf && savedBinding) {
      existing.profileId = boundProf.id;
      existing.dbName = savedBinding.dbName || '';
    }
    targetTab = existing;
    activeTabId.value = existing.id;
  } else {
    const current = activeTab.value;
    const id = `file-${Date.now()}`;
    const resolvedProfileId =
      (boundProf ? boundProf.id : undefined) ??
      current?.profileId ??
      (selectedProfileId.value || projectConnections.value[0]?.id || connections.value[0]?.id || '');
    const resolvedDbName =
      (boundProf && savedBinding ? savedBinding.dbName || '' : undefined) ??
      current?.dbName ??
      selectedDbName.value ??
      '';
    targetTab = {
      id,
      title: dto.name,
      path: dto.path,
      fileKind: dto.fileKind,
      content: dto.content,
      savedContent: dto.content,
      encoding: dto.encoding,
      hasBom: dto.hasBom,
      lineEnding: dto.lineEnding === 'CRLF' ? 'CRLF' : 'LF',
      byteSize: dto.byteSize,
      readOnly: false,
      profileId: resolvedProfileId,
      dbName: resolvedDbName,
      mdViewMode: dto.fileKind === 'markdown' ? defaultMdMode : 'source',
      cursor: createEmptyCursor(dto.content),
    };
    tabs.value.push(targetTab);
    activeTabId.value = id;
  }
  if (editorCollapsed.value) {
    setEditorCollapsed(false);
  }
  void applyTabDatabaseBinding(targetTab, false);
  recordRecentFile(dto.path);
  setStatus(
    `已打开 ${dto.name} · ${dto.encoding} · ${dto.lineEnding} · 共 ${dto.lineCount} 行 · ${formatBytes(dto.byteSize)}${
      dto.sqlBlocks.length > 0 ? ` · 检测到 ${dto.sqlBlocks.length} 个可执行 SQL 块` : ''
    }${
      boundProf && savedBinding
        ? ` · 已自动选中库: ${boundProf.name}${savedBinding.dbName ? `/${savedBinding.dbName}` : ''}`
        : ''
    }`,
  );
  scheduleAstInspect();
}

function replaceRecentFileEntry(stalePath: string, replacementPath?: string | null) {
  recentFiles.value = replaceRecentFilePath(recentFiles.value, stalePath, replacementPath, 12);
  localStorage.setItem('pacergrip.recentFiles', JSON.stringify(recentFiles.value));
}

async function reauthorizeAndOpenFile(stalePath: string, encodingOverride?: string) {
  try {
    const picked = await pickTextFileToOpen(stalePath);
    if (!picked) return;
    if (!sameFsPath(picked, stalePath) && recentFiles.value.some((p) => sameFsPath(p, stalePath))) {
      replaceRecentFileEntry(stalePath, picked);
    }
    await openLocalFileByPath(picked, encodingOverride);
  } catch (err) {
    setStatus(`打开文件失败: ${String(err)}`, true);
  }
}

async function openFileFromDialog() {
  try {
    const picked = await pickTextFileToOpen();
    if (!picked) return;
    await openLocalFileByPath(picked);
  } catch (err) {
    setStatus(`打开文件失败: ${String(err)}`, true);
  }
}

async function openLocalFileByPath(path: string, encodingOverride?: string) {
  busy.value = true;
  try {
    const dto = await openTextFile(path, encodingOverride);
    redisWorkspaceMode.value = 'console';
    openFileDtoInTab(dto);
  } catch (err) {
    // Auto-heal stale demo handbook paths left over from portable/previous workspace folders
    if (
      (isUnauthorizedFileError(err) || isFileNotFoundError(err)) &&
      isDemoHandbookPath(path) &&
      isTauriRuntime()
    ) {
      try {
        const healedDto = await createDemoMarkdownFile();
        redisWorkspaceMode.value = 'console';
        replaceRecentFileEntry(path, healedDto.path);
        openFileDtoInTab(healedDto);
        const notice = '检测到历史或便携版示例手册路径，已自动切换至当前工作区的「示例查询手册.md」';
        setStatus(notice);
        showToast(notice, 'info', 5000);
        return;
      } catch {
        // Fall through to standard error handling if active demo creation fails
      }
    }

    const classified = classifyFileAccessError(err, path, 'read');
    if (classified.kind === 'unauthorized') {
      setStatus(classified.summary, true);
      showToast(classified.summary, 'warn', 9000, {
        label: '重新选择授权',
        onClick: () => {
          void reauthorizeAndOpenFile(path, encodingOverride);
        },
      });
    } else if (classified.kind === 'not_found') {
      setStatus(classified.summary, true);
      const isInRecent = recentFiles.value.some((p) => sameFsPath(p, path));
      showToast(
        classified.summary,
        'warn',
        7500,
        isInRecent
          ? {
              label: '移出最近列表',
              onClick: () => {
                removeRecentFile(path);
                setStatus(`已将失效路径「${classified.fileName}」移出最近打开列表`);
              },
            }
          : {
              label: '重新选择文件',
              onClick: () => {
                void reauthorizeAndOpenFile(path, encodingOverride);
              },
            },
      );
    } else {
      setStatus(`读取文件失败: ${classified.summary}`, true);
    }
  } finally {
    busy.value = false;
  }
}

async function openDemoMarkdownHandbook() {
  busy.value = true;
  try {
    const dto = await createDemoMarkdownFile();
    openFileDtoInTab(dto);
  } catch (err) {
    setStatus(`打开示例 Markdown 手册失败: ${String(err)}`, true);
  } finally {
    busy.value = false;
  }
}

async function saveActiveTab(forceSaveAs = false) {
  const tab = activeTab.value;
  if (!tab) return;
  try {
    let targetPath = forceSaveAs ? null : tab.path;
    if (!targetPath) {
      targetPath = await pickSaveFilePath(tab.title);
      if (!targetPath) return;
    }
    const stats = await saveTextFile(
      targetPath,
      tab.content,
      tab.encoding,
      tab.lineEnding,
      tab.hasBom,
    );
    tab.path = stats.path;
    tab.title = stats.path.split('/').pop() ?? tab.title;
    tab.savedContent = tab.content;
    tab.encoding = stats.encoding;
    tab.hasBom = stats.hasBom;
    tab.lineEnding = stats.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
    tab.byteSize = stats.byteSize;
    if (tab.title.toLowerCase().endsWith('.md') || tab.title.toLowerCase().endsWith('.markdown')) {
      tab.fileKind = 'markdown';
    }
    recordRecentFile(stats.path);
    recordActiveTabHistorySnapshot(tab, 'save');
    if (tab.profileId) {
      saveFileDbBinding(stats.path, tab.profileId, tab.dbName || '', activeProjectId.value);
    }
    setStatus(
      t('savedNotice', {
        name: tab.title,
        encoding: stats.encoding,
        eol: stats.lineEnding,
        lines: stats.lineCount,
      }),
    );
    if (mountedDir.value) {
      await loadDirectory(mountedDir.value, { silentFallback: true });
    }
  } catch (err) {
    const classified = classifyFileAccessError(err, tab.path || tab.title, 'write');
    if (classified.kind === 'unauthorized') {
      setStatus(classified.summary, true);
      showToast(classified.summary, 'warn', 8500, {
        label: '另存为并授权',
        onClick: () => {
          void saveActiveTab(true);
        },
      });
    } else {
      setStatus(`保存文件失败: ${classified.summary}`, true);
    }
  }
}

async function handleReloadEncoding(encoding: string) {
  const tab = activeTab.value;
  if (!tab?.path) return;
  await openLocalFileByPath(tab.path, encoding);
  activeModal.value = 'none';
}

function handleConvertEncoding(encoding: string, hasBom: boolean, lineEnding: 'CRLF' | 'LF') {
  const tab = activeTab.value;
  if (!tab) return;
  tab.encoding = encoding;
  tab.hasBom = hasBom;
  tab.lineEnding = lineEnding;
  // Force dirty indicator if user explicitly changed save encoding on a disk file
  if (tab.path) {
    tab.savedContent = tab.savedContent === tab.content ? `${tab.savedContent}\0__enc_dirty__` : tab.savedContent;
  }
  activeModal.value = 'none';
  setStatus(`已切换保存格式为 ${encoding} (${lineEnding})，按 ${keymap.getDisplay('saveFile')} 保存生效`);
}

function toggleLineEndingQuick() {
  const tab = activeTab.value;
  if (!tab) return;
  tab.lineEnding = tab.lineEnding === 'LF' ? 'CRLF' : 'LF';
  setStatus(`当前行尾符已切换为 ${tab.lineEnding}`);
}

async function mountFolderDialog() {
  try {
    const dir = await pickDirectoryToMount();
    if (!dir) return;
    await loadDirectory(dir);
    openFilesPanel();
  } catch (err) {
    setStatus(`挂载本地目录失败: ${String(err)}`, true);
  }
}

async function reauthorizeAndMountDir(staleDir: string) {
  try {
    const dir = await pickDirectoryToMount(staleDir);
    if (!dir) return;
    await loadDirectory(dir);
    openFilesPanel();
  } catch (err) {
    setStatus(`挂载本地目录失败: ${String(err)}`, true);
  }
}

async function loadDirectory(
  dirPath: string,
  options?: { silentFallback?: boolean },
): Promise<boolean> {
  if (!dirPath) return false;
  try {
    const norm = normalizeSlashPath(dirPath) || dirPath;
    workspaceEntries.value = await listWorkspaceFiles(norm);
    mountedDir.value = norm;
    rootDirExpanded.value = true;
    fileTreeChildren[norm] = workspaceEntries.value;
    localStorage.setItem('pacergrip.mountedDir', mountedDir.value);
    // Refresh any currently expanded subdirectories too
    for (const expandedPath of Object.keys(expandedFileDirs)) {
      if (expandedFileDirs[expandedPath] && expandedPath.startsWith(norm)) {
        listWorkspaceFiles(expandedPath)
          .then((kids) => {
            fileTreeChildren[expandedPath] = kids;
          })
          .catch(() => {});
      }
    }
    return true;
  } catch (err) {
    const classified = classifyFileAccessError(err, dirPath, 'dir');
    if (options?.silentFallback && (classified.kind === 'unauthorized' || classified.kind === 'not_found')) {
      if (sameFsPath(dirPath, mountedDir.value)) {
        mountedDir.value = '';
        localStorage.removeItem('pacergrip.mountedDir');
      }
      return false;
    }
    if (classified.kind === 'unauthorized') {
      setStatus(classified.summary, true);
      showToast(classified.summary, 'warn', 8500, {
        label: '重新选择文件夹',
        onClick: () => {
          void reauthorizeAndMountDir(dirPath);
        },
      });
    } else if (classified.kind === 'not_found') {
      setStatus(classified.summary, true);
      showToast(classified.summary, 'warn', 7000, {
        label: '选择其他文件夹',
        onClick: () => {
          void mountFolderDialog();
        },
      });
    } else {
      setStatus(`读取目录失败: ${classified.summary}`, true);
    }
    return false;
  }
}

function toggleRootDirExpanded() {
  rootDirExpanded.value = !rootDirExpanded.value;
}

function closeMountedDir() {
  mountedDir.value = '';
  workspaceEntries.value = [];
  for (const k of Object.keys(expandedFileDirs)) {
    delete expandedFileDirs[k];
  }
  for (const k of Object.keys(fileTreeChildren)) {
    delete fileTreeChildren[k];
  }
  localStorage.removeItem('pacergrip.mountedDir');
  setStatus('已关闭当前打开的文件夹');
}

function toggleShowRecentFiles() {
  showRecentFiles.value = !showRecentFiles.value;
  localStorage.setItem('pacer.showRecentFiles', showRecentFiles.value ? '1' : '0');
}

function removeRecentFile(targetPath: string) {
  const norm = targetPath.replace(/\\/g, '/').toLowerCase();
  recentFiles.value = recentFiles.value.filter(
    (p) => p.replace(/\\/g, '/').toLowerCase() !== norm,
  );
  localStorage.setItem('pacergrip.recentFiles', JSON.stringify(recentFiles.value));
}

function clearRecentFiles() {
  recentFiles.value = [];
  localStorage.setItem('pacergrip.recentFiles', '[]');
}

async function toggleFileDir(dirPath: string) {
  if (expandedFileDirs[dirPath]) {
    expandedFileDirs[dirPath] = false;
    return;
  }
  try {
    fileTreeChildren[dirPath] = await listWorkspaceFiles(dirPath);
    expandedFileDirs[dirPath] = true;
  } catch (err) {
    const classified = classifyFileAccessError(err, dirPath, 'dir');
    setStatus(`展开目录失败: ${classified.summary}`, true);
  }
}

async function refreshDirectoryInTree(dirPath: string) {
  const norm = normalizeFsPath(dirPath);
  if (!norm) return;
  if (pathsEqual(norm, mountedDir.value)) {
    await loadDirectory(norm);
    return;
  }
  try {
    fileTreeChildren[norm] = await listWorkspaceFiles(norm);
    expandedFileDirs[norm] = true;
    if (mountedDir.value && pathsEqual(getPathParentDir(norm), mountedDir.value)) {
      workspaceEntries.value = await listWorkspaceFiles(mountedDir.value);
      fileTreeChildren[mountedDir.value] = workspaceEntries.value;
    }
  } catch {
    if (mountedDir.value) {
      await loadDirectory(mountedDir.value);
    }
  }
}

function upsertProjectInList(updated: WorkspaceProject) {
  const idx = projects.value.findIndex((p) => p.id === updated.id);
  if (idx >= 0) {
    projects.value.splice(idx, 1, updated);
  } else {
    projects.value.push(updated);
  }
}

async function handleBindProjectFolder() {
  const proj = activeProject.value;
  if (!proj) {
    await mountFolderDialog();
    return;
  }
  try {
    const dir = await pickDirectoryToMount();
    if (!dir) return;
    const updated = await bindProjectRootDir(proj.id, dir);
    upsertProjectInList(updated);
    if (updated.rootDir) {
      await loadDirectory(updated.rootDir);
    }
    openFilesPanel();
    setStatus(`已为项目「${updated.name}」绑定脚本文件夹: ${updated.rootDir ?? dir}`);
  } catch (err) {
    setStatus(`绑定项目脚本文件夹失败: ${String(err)}`, true);
  }
}

async function handleInitProjectScriptsDir() {
  const proj = activeProject.value;
  if (!proj) return;
  try {
    const updated = await ensureProjectScriptsDir(proj.id);
    upsertProjectInList(updated);
    if (updated.rootDir) {
      await loadDirectory(updated.rootDir);
    }
    openFilesPanel();
    setStatus(`已就绪项目「${updated.name}」默认脚本目录: ${updated.rootDir ?? ''}`);
  } catch (err) {
    setStatus(`初始化项目脚本目录失败: ${String(err)}`, true);
  }
}

async function handleUnbindProjectFolder() {
  const proj = activeProject.value;
  if (!proj) return;
  const previousRoot = proj.rootDir;
  try {
    const updated = await bindProjectRootDir(proj.id, null);
    upsertProjectInList(updated);
    if (previousRoot && pathsEqual(mountedDir.value, previousRoot)) {
      mountedDir.value = '';
      workspaceEntries.value = [];
      localStorage.removeItem('pacergrip.mountedDir');
    }
    setStatus(`已解除项目「${updated.name}」的脚本文件夹绑定（不会删除磁盘上的任何文件）`);
  } catch (err) {
    setStatus(`解除项目脚本目录绑定失败: ${String(err)}`, true);
  }
}

async function handleSwitchToProjectFolder() {
  const rootDir = activeProject.value?.rootDir;
  if (!rootDir) return;
  await loadDirectory(rootDir);
  openFilesPanel();
}

async function handleCreateWorkspaceFile(payload: {
  parentDir: string;
  fileName: string;
  initialContent: string;
}) {
  try {
    const dto = await createWorkspaceFile(
      payload.parentDir,
      payload.fileName,
      payload.initialContent,
    );
    await refreshDirectoryInTree(payload.parentDir);
    redisWorkspaceMode.value = 'console';
    openFileDtoInTab(dto);
    setStatus(`已新建脚本文件: ${dto.name}`);
  } catch (err) {
    setStatus(`新建脚本文件失败: ${String(err)}`, true);
  }
}

async function handleCreateWorkspaceDir(payload: { parentDir: string; dirName: string }) {
  try {
    const entry = await createWorkspaceDir(payload.parentDir, payload.dirName);
    await refreshDirectoryInTree(payload.parentDir);
    fileTreeChildren[entry.path] = [];
    expandedFileDirs[entry.path] = true;
    setStatus(`已新建子文件夹: ${entry.name}`);
  } catch (err) {
    setStatus(`新建子文件夹失败: ${String(err)}`, true);
  }
}

async function handleRenameWorkspaceEntry(payload: { oldPath: string; newName: string }) {
  try {
    const renamed = await renameWorkspaceEntry(payload.oldPath, payload.newName);
    const oldNorm = normalizeFsPath(payload.oldPath);
    const newNorm = normalizeFsPath(renamed.path);

    for (const tab of tabs.value) {
      if (!tab.path) continue;
      const mapped = remapPathAfterRename(tab.path, oldNorm, newNorm);
      if (mapped) {
        tab.path = mapped;
        tab.title = getPathBaseName(mapped) || tab.title;
        tab.fileKind = inferScriptFileKind(tab.title);
      }
    }

    let recentChanged = false;
    recentFiles.value = recentFiles.value.map((rf) => {
      const mapped = remapPathAfterRename(rf, oldNorm, newNorm);
      if (mapped) {
        recentChanged = true;
        return mapped;
      }
      return rf;
    });
    if (recentChanged) {
      localStorage.setItem('pacergrip.recentFiles', JSON.stringify(recentFiles.value));
    }

    for (const key of Object.keys(expandedFileDirs)) {
      const mapped = remapPathAfterRename(key, oldNorm, newNorm);
      if (mapped && mapped !== key) {
        const wasOpen = expandedFileDirs[key];
        delete expandedFileDirs[key];
        expandedFileDirs[mapped] = wasOpen;
      }
    }

    await refreshDirectoryInTree(getPathParentDir(newNorm));
    setStatus(`已重命名为: ${renamed.name}`);
  } catch (err) {
    setStatus(`重命名失败: ${String(err)}`, true);
  }
}

async function handleDuplicateWorkspaceFile(sourcePath: string) {
  try {
    const dto = await duplicateWorkspaceFile(sourcePath);
    await refreshDirectoryInTree(getPathParentDir(dto.path));
    redisWorkspaceMode.value = 'console';
    openFileDtoInTab(dto);
    setStatus(`已复制脚本为: ${dto.name}`);
  } catch (err) {
    setStatus(`复制脚本失败: ${String(err)}`, true);
  }
}

async function handleDeleteWorkspaceEntry(payload: {
  targetPath: string;
  isDir: boolean;
  recursive: boolean;
}) {
  try {
    const parentDir = getPathParentDir(payload.targetPath);
    await deleteWorkspaceEntry(payload.targetPath, payload.recursive);

    const affectedTabs = tabs.value.filter(
      (tab) => tab.path && isPathEqualOrDescendant(tab.path, payload.targetPath),
    );
    for (const tab of affectedTabs) {
      if (tab.content === tab.savedContent && tabs.value.length > 1) {
        const idx = tabs.value.findIndex((x) => x.id === tab.id);
        if (idx >= 0) {
          tabs.value.splice(idx, 1);
          if (activeTabId.value === tab.id) {
            activeTabId.value = tabs.value[Math.max(0, idx - 1)]?.id ?? '';
          }
        }
      } else {
        tab.path = null;
      }
    }

    recentFiles.value = recentFiles.value.filter(
      (rf) => !isPathEqualOrDescendant(rf, payload.targetPath),
    );
    localStorage.setItem('pacergrip.recentFiles', JSON.stringify(recentFiles.value));

    for (const key of Object.keys(expandedFileDirs)) {
      if (isPathEqualOrDescendant(key, payload.targetPath)) {
        delete expandedFileDirs[key];
      }
    }
    for (const key of Object.keys(fileTreeChildren)) {
      if (isPathEqualOrDescendant(key, payload.targetPath)) {
        delete fileTreeChildren[key];
      }
    }

    await refreshDirectoryInTree(parentDir);
    setStatus(`已删除${payload.isDir ? '文件夹' : '脚本文件'}: ${getPathBaseName(payload.targetPath)}`);
  } catch (err) {
    setStatus(`删除失败: ${String(err)}`, true);
  }
}

function collapseAllFileDirs() {
  for (const k of Object.keys(expandedFileDirs)) {
    expandedFileDirs[k] = false;
  }
}

async function locateFileInTreeByPath(filePath: string) {
  if (!filePath) {
    setStatus('当前标签页尚未保存到本地磁盘，无法定位位置', true);
    return;
  }
  openFilesPanel();
  rootDirExpanded.value = true;
  const normFile = filePath.replace(/\\/g, '/');
  const lastSlash = normFile.lastIndexOf('/');
  const parent = lastSlash > 0 ? normFile.slice(0, lastSlash) : normFile;
  const normRoot = mountedDir.value.replace(/\\/g, '/').replace(/\/+$/, '');

  // If no mounted dir or active file lies outside mounted dir, mount its parent folder automatically
  if (!normRoot || !normFile.toLowerCase().startsWith(`${normRoot.toLowerCase()}/`)) {
    await loadDirectory(parent);
    await fileExplorerRef.value?.scrollToActiveFile(normFile);
    setStatus(`已自动挂载并定位文件: ${normFile}`);
    return;
  }

  // Walk every ancestor folder from mountedDir down to parent and expand in tree
  const rel = parent.slice(normRoot.length).replace(/^\/+/, '');
  const segments = rel ? rel.split('/').filter(Boolean) : [];
  let cursor = normRoot;
  let currentEntries = workspaceEntries.value;
  for (const seg of segments) {
    const matched = currentEntries.find(
      (entry) => entry.isDir && entry.name.toLowerCase() === seg.toLowerCase(),
    );
    cursor = matched ? matched.path : `${cursor}/${seg}`;
    try {
      const kids = await listWorkspaceFiles(cursor);
      fileTreeChildren[cursor] = kids;
      expandedFileDirs[cursor] = true;
      currentEntries = kids;
    } catch {
      break;
    }
  }
  await fileExplorerRef.value?.scrollToActiveFile(normFile);
  setStatus(`已在文件树中定位: ${normFile}`);
}

async function locateActiveFileInTree() {
  await locateFileInTreeByPath(activeTab.value?.path ?? '');
}

async function handleRevealInExplorer(targetPath: string) {
  if (!targetPath) return;
  try {
    await revealInExplorer(targetPath);
  } catch (err) {
    if (
      isUnauthorizedFileError(err) &&
      isDemoHandbookPath(targetPath) &&
      workspaceInfo.value?.workspaceDir
    ) {
      try {
        const activeDemo = `${normalizeSlashPath(workspaceInfo.value.workspaceDir)}/示例查询手册.md`;
        await revealInExplorer(activeDemo);
        return;
      } catch {
        // fall through to friendly message
      }
    }
    const classified = classifyFileAccessError(err, targetPath, 'reveal');
    setStatus(`打开系统位置失败: ${classified.summary}`, true);
  }
}

// ==================== Snippets ====================

function insertSnippetIntoEditor(sql: string) {
  if (editorCollapsed.value) {
    setEditorCollapsed(false);
  }
  if (!activeTab.value) {
    createNewConsoleTab(sql);
  } else {
    editorRef.value?.insertText(`\n${sql}\n`);
  }
  setStatus('已插入 SQL 代码片段到编辑器');
}

function openNewSnippetForm() {
  const tab = activeTab.value;
  editingSnippetId.value = null;
  snippetDraftTitle.value = '';
  snippetDraftCategory.value = '自定义';
  snippetDraftSql.value = (tab?.cursor.selectedText.trim() || '').slice(0, 4000);
  showSnippetEditorForm.value = true;
}

function openEditSnippetForm(snip: SqlSnippet) {
  editingSnippetId.value = snip.id;
  snippetDraftTitle.value = snip.title;
  snippetDraftCategory.value = snip.category || '自定义';
  snippetDraftSql.value = snip.sql;
  showSnippetEditorForm.value = true;
}

function saveSnippetDraftForm() {
  const sql = snippetDraftSql.value.trim();
  if (!sql) {
    setStatus('请输入代码片段 SQL 内容', true);
    return;
  }
  const title = snippetDraftTitle.value.trim() || sql.split('\n')[0].replace(/^--\s*/, '').slice(0, 32) || '自定义 SQL 片段';
  const category = snippetDraftCategory.value.trim() || '自定义';
  if (editingSnippetId.value && editingSnippetId.value.startsWith('custom-')) {
    customSnippets.value = customSnippets.value.map((s) =>
      s.id === editingSnippetId.value ? { ...s, title, category, sql } : s,
    );
  } else {
    const entry: SqlSnippet = {
      id: `custom-${Date.now()}`,
      title,
      category,
      sql,
    };
    customSnippets.value = [entry, ...customSnippets.value].slice(0, 80);
  }
  localStorage.setItem('pacergrip.snippets', JSON.stringify(customSnippets.value));
  showSnippetEditorForm.value = false;
  editingSnippetId.value = null;
  setStatus(`已保存代码片段: ${title}`);
}

async function handleExportCustomSnippets() {
  if (customSnippets.value.length === 0) {
    setStatus('当前没有自定义代码片段可导出', true);
    return;
  }
  const payload = JSON.stringify(customSnippets.value, null, 2);
  if (isTauriRuntime()) {
    const path = await pickSaveFilePath('pacer_snippets.json');
    if (path) {
      await saveTextFile(path, payload, 'UTF-8', 'LF', false);
      setStatus(`已导出 ${customSnippets.value.length} 个代码片段 -> ${path}`);
      return;
    }
  }
  await copyText(payload);
}

async function handleImportCustomSnippets() {
  if (!isTauriRuntime()) return;
  const path = await pickTextFileToOpen();
  if (!path) return;
  try {
    const opened = await openTextFile(path);
    const parsed = JSON.parse(opened.content);
    if (!Array.isArray(parsed)) {
      setStatus('导入文件格式错误，应为代码片段 JSON 数组', true);
      return;
    }
    const existingIds = new Set(customSnippets.value.map((s) => s.id));
    let added = 0;
    const nextList = [...customSnippets.value];
    for (const raw of parsed) {
      if (!raw || typeof raw.sql !== 'string' || !raw.sql.trim()) continue;
      const id =
        typeof raw.id === 'string' && raw.id.startsWith('custom-') && !existingIds.has(raw.id)
          ? raw.id
          : `custom-${Date.now()}-${added}`;
      existingIds.add(id);
      nextList.unshift({
        id,
        title: String(raw.title || '导入片段'),
        category: String(raw.category || '自定义'),
        sql: raw.sql,
      });
      added += 1;
    }
    customSnippets.value = nextList.slice(0, 80);
    localStorage.setItem('pacergrip.snippets', JSON.stringify(customSnippets.value));
    setStatus(`已导入 ${added} 个自定义 SQL 代码片段`);
  } catch (err) {
    setStatus(`导入代码片段失败: ${String(err)}`, true);
  }
}

function saveCurrentAsSnippet() {
  const tab = activeTab.value;
  if (!tab) {
    openNewSnippetForm();
    return;
  }
  const sql = (tab.cursor.selectedText.trim() || tab.content.trim()).slice(0, 4000);
  if (!sql) {
    openNewSnippetForm();
    return;
  }
  const title = sql.split('\n')[0].replace(/^--\s*/, '').slice(0, 32) || '自定义 SQL 片段';
  const entry: SqlSnippet = {
    id: `custom-${Date.now()}`,
    title,
    category: '自定义',
    sql,
  };
  customSnippets.value = [entry, ...customSnippets.value].slice(0, 80);
  localStorage.setItem('pacergrip.snippets', JSON.stringify(customSnippets.value));
  setStatus(`已保存代码片段: ${title}`);
}

function removeCustomSnippet(id: string) {
  customSnippets.value = customSnippets.value.filter((s) => s.id !== id);
  localStorage.setItem('pacergrip.snippets', JSON.stringify(customSnippets.value));
}

// ==================== Search Everywhere (Ctrl+K) ====================

const searchItems = computed<SearchEverywhereItem[]>(() => {
  // Strictly lazy: skip building thousands of table/action entries when Search modal is closed.
  if (activeModal.value !== 'search') return [];
  const items: SearchEverywhereItem[] = [
    { id: 'act-open-file', category: 'action', label: t('openFile'), detail: '打开本地 Markdown / SQL 文件并检测编码', badge: keymap.getDisplay('openFile') },
    { id: 'act-open-folder', category: 'action', label: t('openFolder'), detail: '挂载本地目录到文件资源管理器', badge: '文件' },
    { id: 'act-demo-md', category: 'action', label: t('openDemoMd'), detail: '体验 Markdown 内联 CodeLens 与选中执行 SQL', badge: '示例' },
    { id: 'act-new-project', category: 'action', label: t('newProject'), detail: '新建多数据源工作区项目（共享统一控制台日志）', badge: '项目' },
    { id: 'act-dock-files', category: 'action', label: `将本地文件面板移至${filesDockSide.value === 'right' ? '左侧' : '右侧'}`, detail: '自由配置本地文件与脚本停靠在左侧或右侧', badge: '布局' },
    { id: 'act-locate-file', category: 'action', label: '在文件树中定位当前打开的文件', detail: '自动展开目录树并滚动高亮当前文档', badge: keymap.getDisplay('locateFile') },
    { id: 'act-new-conn', category: 'action', label: t('newConnection'), detail: '配置 TiDB / MySQL / PostgreSQL / SQLite / Redis 数据源', badge: '数据库' },
    { id: 'act-open-datasources', category: 'action', label: '数据源与连接配置管理器...', detail: '按快捷键快速打开数据源列表与连接属性设置窗', badge: keymap.getDisplay('openDataSources') },
    { id: 'act-local-drivers', category: 'action', label: '本地驱动目录管理 (JDBC / ODBC)...', detail: '导入官方 JDBC (.jar) 或选用系统 ODBC 驱动接管本地直连，免等待客户端发版', badge: '驱动' },
    { id: 'act-ai-mcp', category: 'action', label: 'AI MCP 模式与高危策略...', detail: '启动本地 MCP 服务供 AI 助手安全访问数据库，配置无 WHERE 拦截与只读防线', badge: 'MCP' },
    { id: 'act-test-all-conn', category: 'action', label: '批量测活当前项目数据源', detail: '并发探测数据源连通性并更新健康状态指示点', badge: '运维' },
    { id: 'act-create-table', category: 'action', label: '可视化新建数据表...', detail: '零手写 DDL，可视化设计字段、主键、自增与索引并实时预览生成 SQL', badge: '建模' },
    { id: 'act-object-search', category: 'action', label: '在数据库中全局查找表/字段/Key...', detail: '跨表检索表名、列名、注释与 Redis Key 模式', badge: '搜索' },
    { id: 'act-schema-diff', category: 'action', label: '表结构对比与同步 DDL...', detail: '对比任意两张表或跨环境差异并生成 ALTER 同步脚本', badge: '比对' },
    { id: 'act-data-diff', category: 'action', label: '表数据内容对比与同步 SQL...', detail: '按主键比对两表真实数据行差异并生成 INSERT/UPDATE/DELETE 同步脚本', badge: '同步' },
    { id: 'act-data-transfer', category: 'action', label: '跨库 / 跨引擎数据迁移向导...', detail: '支持 MySQL/PostgreSQL/SQLite 自动方言建表与分批高效迁移数据', badge: '迁移' },
    { id: 'act-data-dict', category: 'action', label: '生成并导出数据库数据字典...', detail: '批量汇总字段/索引/外键/例程元数据并导出 Markdown / HTML 文档', badge: '文档' },
    { id: 'act-split-editor', category: 'action', label: '开启 / 关闭双栏分屏编辑器', detail: '同时并排查看或对照编辑两份 SQL 脚本', badge: '分屏' },
    { id: 'act-er-diagram', category: 'action', label: '查看当前库 ER 关系图谱...', detail: '交互式画布展示数据表关联并支持导出 SVG', badge: 'ER图' },
    { id: 'act-server-monitor', category: 'action', label: '打开实例服务器监控与会话管理...', detail: '实时监控 QPS/内存/活跃会话，支持安全终止异常查询', badge: '监控' },
    { id: 'act-import', category: 'action', label: t('importDbeaver'), detail: '扫描本机 DBeaver 或导入 data-sources.json / .dbp / .xml', badge: 'DBeaver' },
    { id: 'act-new-console', category: 'action', label: t('newConsole'), detail: '新建 SQL 查询控制台标签页', badge: keymap.getDisplay('newConsole') },
    {
      id: 'act-gen-explain',
      category: 'action',
      label: `生成当前查询执行计划 (${activeExplainMeta.value.dialectLabel})`,
      detail: '按当前数据源方言生成标准 / ANALYZE / 详细执行计划 SQL',
      badge: activeExplainMeta.value.dialectLabel,
    },
    { id: 'act-format', category: 'action', label: t('formatSql'), detail: '格式化当前控制台 SQL', badge: keymap.getDisplay('formatSql') },
    { id: 'act-minify-sql', category: 'action', label: '压缩为单行 SQL', detail: '去除换行与注释，适合日志/命令行快速复制粘贴', badge: 'SQL' },
    { id: 'act-copy-java-sql', category: 'action', label: '复制 SQL 为 Java 代码字符串', detail: '自动转义引号与换行，直接粘贴进 Java/Spring 代码', badge: '代码' },
    { id: 'act-theme-light', category: 'action', label: `切换主题：${t('themeLight')}`, detail: '清爽明亮的浅色外观与编辑器配色', badge: '主题' },
    { id: 'act-theme-dark', category: 'action', label: `切换主题：${t('themeDark')}`, detail: '沉稳柔和的深色外观与编辑器配色', badge: '主题' },
    { id: 'act-theme-eyecare', category: 'action', label: `切换主题：${t('themeEyecare')}`, detail: '柔和护眼纸感配色，适合长时间阅读', badge: '护眼' },
    { id: 'act-lang', category: 'action', label: `${t('langLabel')} (${getLocaleNativeName(locale.value)})`, detail: '16 languages / 17 locales instant switch', badge: 'i18n' },
    { id: 'act-encoding', category: 'action', label: t('encodingModalTitle'), detail: '重新解码 GBK/UTF-8 BOM 或转换保存编码', badge: '编码' },
    { id: 'act-shortcuts', category: 'action', label: '快捷键配置', detail: '自定义修改所有菜单与编辑器快捷键，支持 IDEA / VS Code 预设', badge: keymap.getDisplay('openKeymap') },
    { id: 'act-live-templates', category: 'action', label: 'SQL 缩写模板配置 (sel + Tab)', detail: '自定义输入缩写按 Tab 展开 SQL，并自动弹出当前库表与字段列表', badge: 'Tab' },
  ];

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
    if (item.id === 'act-open-file') await openFileFromDialog();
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

// ==================== Configurable Keymap Global Dispatcher ====================
let lastShiftTapAt = 0;
let otherKeyDuringShift = false;

function onGlobalKeyup(e: KeyboardEvent) {
  if (!keymap.doubleShiftSearch.value || activeModal.value === 'shortcuts') return;
  if (e.key === 'Shift' && !otherKeyDuringShift) {
    const now = Date.now();
    if (now - lastShiftTapAt < 350) {
      lastShiftTapAt = 0;
      activeModal.value = activeModal.value === 'search' ? 'none' : 'search';
    } else {
      lastShiftTapAt = now;
    }
  }
}

const isWindowFullscreen = ref(false);
const savedPanelSnapshotBeforeMax = ref<{
  left: 'database' | 'files' | 'snippets' | null;
  right: 'files' | 'structure' | 'extensions' | null;
  bottom: boolean;
} | null>(null);

async function handleToggleFullscreen() {
  try {
    const next = await toggleWindowFullscreen();
    isWindowFullscreen.value = next;
    setStatus(next ? '已进入全屏模式（再按 F11 退出）' : '已退出全屏模式');
  } catch (err) {
    setStatus(`切换全屏模式失败: ${String(err)}`, true);
  }
}

function handleToggleMaximizeEditor() {
  const anyPanelOpen = leftTool.value !== null || rightTool.value !== null || bottomVisible.value;
  if (anyPanelOpen) {
    savedPanelSnapshotBeforeMax.value = {
      left: leftTool.value,
      right: rightTool.value,
      bottom: bottomVisible.value,
    };
    leftTool.value = null;
    rightTool.value = null;
    bottomVisible.value = false;
    setEditorCollapsed(false);
    setStatus(`已隐藏全部工具窗口，最大化编辑器（再按 ${keymap.getDisplay('maximizeEditor')} 恢复）`);
  } else {
    const prev = savedPanelSnapshotBeforeMax.value;
    leftTool.value = prev?.left ?? 'database';
    rightTool.value = prev?.right ?? null;
    bottomVisible.value = prev?.bottom ?? true;
    savedPanelSnapshotBeforeMax.value = null;
    setStatus('已恢复工具窗口布局');
  }
}

async function handleRefreshActiveSchema() {
  const prof = activeProfile.value;
  if (!prof) {
    setStatus('请先选择目标数据源后再刷新架构', true);
    return;
  }
  await loadDatabasesForProfile(prof, false);
  const db = activeTab.value?.dbName || selectedDbName.value;
  if (db) {
    await loadTablesForDb(prof, db);
  }
  setStatus(`已刷新数据源「${prof.name}」${db ? ` / ${db}` : ''} 架构缓存`);
}

function onGlobalKeydown(e: KeyboardEvent) {
  if (e.key !== 'Shift') {
    otherKeyDuringShift = true;
  } else {
    otherKeyDuringShift = false;
  }

  // While recording inside the Keymap Configurator modal, let the modal capture raw keys cleanly
  if (activeModal.value === 'shortcuts') {
    return;
  }

  const mod = e.ctrlKey || e.metaKey;
  const keyLow = e.key.toLowerCase();

  // DataGrip / IDEA Full Screen (F11 on Win/Linux; Ctrl+Cmd+F / Cmd+Option+F on macOS)
  if (
    matchesCombo(e, keymap.getCombo('toggleFullscreen')) ||
    (IS_MAC && e.ctrlKey && e.metaKey && !e.altKey && !e.shiftKey && e.code === 'KeyF')
  ) {
    e.preventDefault();
    e.stopPropagation();
    void handleToggleFullscreen();
    return;
  }

  // DataGrip / IDEA Hide All Tool Windows / Maximize Editor (Ctrl+Shift+F12)
  if (matchesCombo(e, keymap.getCombo('maximizeEditor'))) {
    e.preventDefault();
    e.stopPropagation();
    handleToggleMaximizeEditor();
    return;
  }

  // Close current SQL / file editor tab (DataGrip/IDEA default: Ctrl+F4 on Win/Linux, Cmd+W on macOS)
  if (matchesCombo(e, keymap.getCombo('closeTab')) || (mod && e.key === 'F4')) {
    e.preventDefault();
    e.stopPropagation();
    if (activeModal.value !== 'none') {
      activeModal.value = 'none';
    } else if (activeTab.value) {
      closeEditorTab(activeTab.value.id);
    }
    return;
  }

  if (matchesCombo(e, keymap.getCombo('reopenTab'))) {
    e.preventDefault();
    reopenLastClosedTab();
    return;
  }

  // DataGrip / IDEA Find Action Command Palette (Ctrl+Shift+A / Cmd+Shift+A)
  if (mod && e.shiftKey && !e.altKey && keyLow === 'a') {
    e.preventDefault();
    e.stopPropagation();
    commandPaletteVisible.value = !commandPaletteVisible.value;
    return;
  }

  if (
    matchesCombo(e, keymap.getCombo('searchEverywhere')) ||
    (mod && !e.altKey && !e.shiftKey && (keyLow === 'n' || keyLow === 'e') && keymap.activePreset.value === 'idea')
  ) {
    e.preventDefault();
    activeModal.value = activeModal.value === 'search' ? 'none' : 'search';
    return;
  }

  if (
    matchesCombo(e, keymap.getCombo('openDataSources')) ||
    (mod && e.altKey && e.shiftKey && e.code === 'KeyS') ||
    (IS_MAC && mod && !e.altKey && !e.shiftKey && e.code === 'Semicolon')
  ) {
    e.preventDefault();
    e.stopPropagation();
    openDataSourcesDialog(true);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('refreshSchema'))) {
    e.preventDefault();
    void handleRefreshActiveSchema();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('findUsages'))) {
    e.preventDefault();
    openDataGripPowerModal('usages-rename');
    return;
  }

  if (matchesCombo(e, keymap.getCombo('sqlGenerator'))) {
    e.preventDefault();
    openDataGripPowerModal('sql-generator');
    return;
  }

  if (matchesCombo(e, keymap.getCombo('clipboardHistory'))) {
    e.preventDefault();
    openDataGripPowerModal('clipboard-grid');
    return;
  }

  if (matchesCombo(e, keymap.getCombo('newScratch'))) {
    e.preventDefault();
    void handleCreateScratchFile();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('cancelQuery'))) {
    if (queryExecuting.value) {
      e.preventDefault();
      void handleCancelRunningQuery();
      return;
    }
  }

  if (matchesCombo(e, keymap.getCombo('openKeymap'))) {
    e.preventDefault();
    openShortcutsModal('keymap');
    return;
  }

  if (
    matchesCombo(e, keymap.getCombo('newConsole')) ||
    (mod && e.shiftKey && keyLow === 'l')
  ) {
    e.preventDefault();
    createNewConsoleTab('');
    return;
  }

  if (matchesCombo(e, keymap.getCombo('openFile'))) {
    e.preventDefault();
    void openFileFromDialog();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('saveFileAs'))) {
    e.preventDefault();
    void saveActiveTab(true);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('saveFile'))) {
    e.preventDefault();
    e.stopPropagation();
    void saveActiveTab(false);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('locateFile'))) {
    e.preventDefault();
    void locateActiveFileInTree();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('toggleDbPanel'))) {
    e.preventDefault();
    toggleLeftTool('database');
    return;
  }

  if (matchesCombo(e, keymap.getCombo('toggleFilesPanel'))) {
    e.preventDefault();
    toggleFilesPanel();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('toggleStructurePanel'))) {
    e.preventDefault();
    rightTool.value = rightTool.value === 'structure' ? null : 'structure';
    return;
  }

  if (
    matchesCombo(e, keymap.getCombo('toggleBottomPanel')) ||
    (e.altKey && !mod && !e.shiftKey && e.code === 'Digit4' && keymap.activePreset.value === 'idea')
  ) {
    e.preventDefault();
    toggleBottomMinimize();
    return;
  }

  if (matchesCombo(e, keymap.getCombo('prevTab'))) {
    e.preventDefault();
    switchAdjacentTab(-1);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('nextTab'))) {
    e.preventDefault();
    switchAdjacentTab(1);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('zoomIn'))) {
    e.preventDefault();
    setEditorFontSize(editorFontSize.value + 1);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('zoomOut'))) {
    e.preventDefault();
    setEditorFontSize(editorFontSize.value - 1);
    return;
  }

  if (matchesCombo(e, keymap.getCombo('zoomReset'))) {
    e.preventDefault();
    setEditorFontSize(13);
    return;
  }

  const targetEl = e.target as HTMLElement | null;
  const inEditor = Boolean(targetEl?.closest?.('.cm-editor'));
  const inInput =
    targetEl instanceof HTMLInputElement ||
    targetEl instanceof HTMLTextAreaElement ||
    targetEl instanceof HTMLSelectElement;
  if (activeModal.value === 'none' && !inEditor && !inInput) {
    if (matchesCombo(e, keymap.getCombo('runCurrent'))) {
      e.preventDefault();
      void runActiveEditor(false);
      return;
    }
    if (matchesCombo(e, keymap.getCombo('runAll'))) {
      e.preventDefault();
      void runActiveEditor(true);
      return;
    }
    if (
      matchesCombo(e, keymap.getCombo('explainSql')) ||
      (mod && e.altKey && e.shiftKey && e.code === 'KeyE')
    ) {
      e.preventDefault();
      void runExplainActive();
      return;
    }
    if (matchesCombo(e, keymap.getCombo('formatSql'))) {
      e.preventDefault();
      void formatActiveSql();
      return;
    }
  }

  if (e.key === 'Escape') {
    openMenu.value = null;
    tabCtxMenu.visible = false;
    if (commandPaletteVisible.value) {
      commandPaletteVisible.value = false;
    } else if (visualQueryBuilderVisible.value) {
      visualQueryBuilderVisible.value = false;
    } else if (biDashboardVisible.value) {
      biDashboardVisible.value = false;
    } else if (routineProfilerVisible.value) {
      routineProfilerVisible.value = false;
    } else if (virtualFkModalVisible.value) {
      virtualFkModalVisible.value = false;
    } else if (sqlFormatterProfileVisible.value) {
      sqlFormatterProfileVisible.value = false;
    } else if (sqlParamModalOpen.value) {
      sqlParamModalOpen.value = false;
    } else if (aiAssistantVisible.value) {
      aiAssistantVisible.value = false;
    } else if (localHistoryVisible.value) {
      localHistoryVisible.value = false;
    } else if (wholeDbDiffVisible.value) {
      wholeDbDiffVisible.value = false;
    } else if (findInDbVisible.value) {
      findInDbVisible.value = false;
    } else if (userPrivilegeVisible.value) {
      userPrivilegeVisible.value = false;
    } else if (mockDataVisible.value) {
      mockDataVisible.value = false;
    } else if (backupRestoreVisible.value) {
      backupRestoreVisible.value = false;
    } else if (automationTasksVisible.value) {
      automationTasksVisible.value = false;
    } else if (mcpServerModalOpen.value) {
      mcpServerModalOpen.value = false;
    } else if (localDriversModalOpen.value) {
      localDriversModalOpen.value = false;
    } else if (activeModal.value !== 'none') {
      activeModal.value = 'none';
    } else {
      editorRef.value?.focus();
    }
  }
}

function onGlobalClick() {
  openMenu.value = null;
  mainMenuBarVisible.value = false;
  tabCtxMenu.visible = false;
}

async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text);
    clipboardHistory.value = pushClipboardHistoryEntry(text, 'Pacer Studio');
    setStatus(t('copiedNotice'));
  } catch {
    setStatus('复制失败', true);
  }
}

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

// ==================== Workspace Tabs Session Persistence ====================
const SESSION_TABS_KEY = 'pacer.session.tabs.v1';

interface SavedSessionTab {
  title: string;
  path: string | null;
  fileKind: string;
  content?: string;
  profileId: string;
  dbName: string;
  mdViewMode: 'source' | 'split' | 'preview';
  readOnly: boolean;
}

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

let sessionSaveTimer: number | null = null;
function scheduleSaveSession() {
  if (sessionSaveTimer !== null) window.clearTimeout(sessionSaveTimer);
  sessionSaveTimer = window.setTimeout(() => {
    try {
      const payload = {
        activeIndex: tabs.value.findIndex((t) => t.id === activeTabId.value),
        selectedProfileId: selectedProfileId.value,
        selectedDbName: selectedDbName.value,
        tabs: tabs.value.slice(0, 20).map(
          (t): SavedSessionTab => ({
            title: t.title,
            path: t.path,
            fileKind: t.fileKind,
            content: t.path ? undefined : t.content.slice(0, 50000),
            profileId: t.profileId,
            dbName: t.dbName,
            mdViewMode: t.mdViewMode,
            readOnly: t.readOnly,
          }),
        ),
      };
      localStorage.setItem(SESSION_TABS_KEY, JSON.stringify(payload));
    } catch {
      // non-fatal
    }
    if (isTauriRuntime()) {
      for (const tab of tabs.value) {
        if (
          !tab.path &&
          tab.content.length <= 500_000 &&
          lastSavedScratchContent[tab.id] !== tab.content
        ) {
          const snapshot = tab.content;
          void saveConsoleScratch(tab.title, snapshot)
            .then((savedPath) => {
              if (savedPath) {
                consoleScratchPaths[tab.id] = savedPath;
                lastSavedScratchContent[tab.id] = snapshot;
              }
            })
            .catch(() => {});
        }
      }
    }
  }, 1200);
}

async function restoreEditorSession() {
  try {
    const raw = localStorage.getItem(SESSION_TABS_KEY);
    if (!raw) return;
    const saved = JSON.parse(raw) as {
      activeIndex?: number;
      selectedProfileId?: string;
      selectedDbName?: string;
      tabs?: SavedSessionTab[];
    };
    if (saved.selectedProfileId) selectedProfileId.value = saved.selectedProfileId;
    if (saved.selectedDbName) selectedDbName.value = saved.selectedDbName;
    if (!Array.isArray(saved.tabs)) return;

    const baseTs = Date.now();
    const isDesktop = isTauriRuntime();
    const skippedUnauthorizedPaths: string[] = [];
    const restoredSlots = await Promise.all(
      saved.tabs.map(async (s, i): Promise<EditorTab | null> => {
        if (s.path && isDesktop) {
          try {
            const dto = await openTextFile(s.path);
            const fileBinding = getFileDbBinding(dto.path);
            const fallbackProfId =
              s.profileId || fileBinding?.profileId || selectedProfileId.value || connections.value[0]?.id || '';
            const fallbackDb = s.dbName || fileBinding?.dbName || '';
            return {
              id: `restored-${baseTs}-${i}`,
              title: dto.name,
              path: dto.path,
              fileKind: dto.fileKind,
              content: dto.content,
              savedContent: dto.content,
              encoding: dto.encoding,
              hasBom: dto.hasBom,
              lineEnding: dto.lineEnding === 'CRLF' ? 'CRLF' : 'LF',
              byteSize: dto.byteSize,
              readOnly: Boolean(s.readOnly),
              profileId: fallbackProfId,
              dbName: fallbackDb,
              mdViewMode: dto.fileKind === 'markdown' ? (s.mdViewMode || 'preview') : 'source',
              cursor: createEmptyCursor(dto.content),
            };
          } catch (restoreErr) {
            if (
              (isUnauthorizedFileError(restoreErr) || isFileNotFoundError(restoreErr)) &&
              isDemoHandbookPath(s.path)
            ) {
              try {
                const healed = await createDemoMarkdownFile();
                replaceRecentFileEntry(s.path, healed.path);
                return {
                  id: `restored-${baseTs}-${i}`,
                  title: healed.name,
                  path: healed.path,
                  fileKind: healed.fileKind,
                  content: healed.content,
                  savedContent: healed.content,
                  encoding: healed.encoding,
                  hasBom: healed.hasBom,
                  lineEnding: healed.lineEnding === 'CRLF' ? 'CRLF' : 'LF',
                  byteSize: healed.byteSize,
                  readOnly: Boolean(s.readOnly),
                  profileId: s.profileId || selectedProfileId.value || connections.value[0]?.id || '',
                  dbName: s.dbName || '',
                  mdViewMode: s.mdViewMode || 'preview',
                  cursor: createEmptyCursor(healed.content),
                };
              } catch {
                return null;
              }
            }
            if (isUnauthorizedFileError(restoreErr)) {
              skippedUnauthorizedPaths.push(s.path);
            }
            // File may have been moved/deleted or outside workspace; skip safely
            return null;
          }
        }
        if (!s.path) {
          const content = s.content ?? '';
          consoleCounter += 1;
          return {
            id: `restored-console-${baseTs}-${i}`,
            title: s.title || `console_${consoleCounter}.sql`,
            path: null,
            fileKind: s.fileKind || 'sql',
            content,
            savedContent: content,
            encoding: 'UTF-8',
            hasBom: false,
            lineEnding: 'LF',
            byteSize: estimateUtf8Bytes(content),
            readOnly: Boolean(s.readOnly),
            profileId: resolveValidProfileId(s.profileId),
            dbName:
              s.profileId && connections.value.some((c) => c.id === s.profileId)
                ? s.dbName || ''
                : '',
            mdViewMode: 'source',
            cursor: createEmptyCursor(content),
          };
        }
        return null;
      }),
    );
    const restored = restoredSlots.filter((item): item is EditorTab => item !== null);
    if (saved.tabs.length === 0) {
      tabs.value = [];
      activeTabId.value = '';
    } else if (restored.length > 0) {
      tabs.value = restored;
      const idx = Math.max(0, Math.min(saved.activeIndex ?? 0, restored.length - 1));
      activeTabId.value = restored[idx].id;
      void applyTabDatabaseBinding(restored[idx], false);
    }
    if (skippedUnauthorizedPaths.length > 0) {
      const firstPath = skippedUnauthorizedPaths[0];
      showToast(
        `上次会话中有 ${skippedUnauthorizedPaths.length} 个工作区外文件需重新授权后才能恢复`,
        'info',
        7500,
        {
          label: '重新选择打开',
          onClick: () => {
            void reauthorizeAndOpenFile(firstPath);
          },
        },
      );
    }
  } catch {
    // non-fatal
  }
}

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
  if (sessionSaveTimer !== null) {
    window.clearTimeout(sessionSaveTimer);
    sessionSaveTimer = null;
  }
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

        <!-- SQL Snippets Tool Window -->
        <div v-else-if="leftTool === 'snippets'" style="display: flex; flex-direction: column; flex: 1; min-height: 0">
          <div class="tw-header">
            <span class="tw-title">
              <span class="tw-title-text">{{ t('toolSnippets') }}</span>
            </span>
            <div class="tw-actions" style="gap: 4px">
              <button
                class="icon-btn compact"
                title="管理与自定义 SQL 缩写模板 (输入 sel 按 Tab 自动展开)"
                @click="openShortcutsModal('templates')"
              >
                缩写
              </button>
              <button
                class="icon-btn compact"
                title="保存当前选中/编辑器 SQL 为片段"
                @click="saveCurrentAsSnippet"
              >
                快存
              </button>
              <button
                class="icon-btn compact"
                title="手动新建自定义代码片段"
                @click="openNewSnippetForm"
              >
                新建
              </button>
              <button
                class="icon-btn compact"
                title="导出自定义代码片段为 JSON"
                @click="handleExportCustomSnippets"
              >
                导出
              </button>
              <button
                class="icon-btn compact"
                title="从 JSON 文件导入代码片段"
                @click="handleImportCustomSnippets"
              >
                导入
              </button>
              <button
                class="icon-btn compact"
                title="收起左侧栏"
                @click="leftTool = null"
              >
                收起
              </button>
            </div>
          </div>
          <div class="tw-search" style="display: flex; flex-direction: column; gap: 6px">
            <input v-model="snippetFilter" class="field" placeholder="筛选 SQL 模板..." />
            <div class="snippet-category-pills">
              <button
                v-for="cat in snippetCategories"
                :key="cat"
                class="icon-btn compact"
                :class="{ active: snippetCategoryFilter === cat }"
                @click="snippetCategoryFilter = cat"
              >
                {{ cat === 'ALL' ? '全部' : cat }}
              </button>
            </div>
          </div>
          <div class="tw-body">
            <div v-if="showSnippetEditorForm" class="snippet-editor-card">
              <div style="font-size: 12px; font-weight: 600; margin-bottom: 6px">
                {{ editingSnippetId ? '编辑代码片段' : '新建自定义代码片段' }}
              </div>
              <div style="display: flex; gap: 6px; margin-bottom: 6px">
                <input v-model="snippetDraftTitle" class="field" placeholder="片段标题..." style="flex: 1" />
                <input v-model="snippetDraftCategory" class="field" placeholder="分组..." style="width: 82px" />
              </div>
              <textarea
                v-model="snippetDraftSql"
                class="field"
                rows="4"
                style="font-family: var(--font-mono); font-size: 11px; margin-bottom: 6px"
                placeholder="输入 SQL / Redis 模板..."
              />
              <div style="display: flex; justify-content: flex-end; gap: 6px">
                <button class="btn btn-sm" @click="showSnippetEditorForm = false">取消</button>
                <button class="btn btn-sm btn-primary" @click="saveSnippetDraftForm">保存</button>
              </div>
            </div>
            <div v-if="quickLiveTemplates.length > 0" class="live-tpl-strip">
              <div class="live-tpl-strip-title">
                <span>SQL 缩写快插 (编辑器输入缩写按 Tab)</span>
                <button
                  class="icon-btn compact"
                  title="自定义或新增 SQL 缩写模板"
                  @click="openShortcutsModal('templates')"
                >
                  自定义
                </button>
              </div>
              <div class="live-tpl-chips">
                <button
                  v-for="tpl in quickLiveTemplates"
                  :key="tpl.id"
                  class="live-tpl-chip"
                  :title="`${tpl.description}\n点击立即插入，或输入 ${tpl.abbrev} 后按 Tab 展开`"
                  @click="handleQuickExpandLiveTemplate(tpl)"
                >
                  <span class="live-tpl-abbr">{{ tpl.abbrev }}</span>
                  <span class="live-tpl-tab">Tab</span>
                </button>
              </div>
            </div>
            <div
              v-for="snip in allSnippets"
              :key="snip.id"
              style="
                padding: 8px;
                margin-bottom: 6px;
                border: 1px solid var(--border);
                border-radius: 6px;
                background: var(--bg-chrome);
              "
            >
              <div
                style="
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  gap: 6px;
                  margin-bottom: 4px;
                "
              >
                <span style="font-size: 12px; font-weight: 600">{{ snip.title }}</span>
                <span class="pill pill-neutral">{{ snip.category }}</span>
              </div>
              <pre
                style="
                  margin: 0 0 6px;
                  padding: 6px;
                  background: var(--bg-editor);
                  border-radius: 4px;
                  font-family: var(--font-mono);
                  font-size: 11px;
                  max-height: 78px;
                  overflow: hidden;
                  color: var(--text-secondary);
                "
              >{{ snip.sql }}</pre>
              <div style="display: flex; justify-content: flex-end; gap: 4px">
                <button
                  v-if="snip.id.startsWith('custom-')"
                  class="btn btn-sm"
                  @click="openEditSnippetForm(snip)"
                >
                  编辑
                </button>
                <button
                  v-if="snip.id.startsWith('custom-')"
                  class="btn btn-sm"
                  @click="removeCustomSnippet(snip.id)"
                >
                  {{ t('btnDelete') }}
                </button>
                <button class="btn btn-sm btn-primary" @click="insertSnippetIntoEditor(snip.sql)">
                  {{ t('insertSnippet') }}
                </button>
              </div>
            </div>
          </div>
        </div>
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
              { active: tab.id === activeTabId, 'is-pinned': Boolean(tab.pinned) },
              tab.id === activeTabId && activeProfile ? `env-${activeProfile.env}` : '',
            ]"
            :style="tab.tabColor ? { boxShadow: `inset 0 2px 0 ${tab.tabColor}` } : undefined"
            :title="tab.path ?? tab.title"
            @click="
              activeTabId = tab.id;
              if (editorCollapsed) setEditorCollapsed(false);
            "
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

          <!-- Split Dual-Pane Secondary SQL Editor -->
          <div
            v-if="splitTab && (!isMarkdownTab || activeTab.mdViewMode === 'source')"
            class="editor-pane editor-pane-split"
          >
            <div class="split-pane-header">
              <div style="display: flex; align-items: center; gap: 6px; min-width: 0">
                <span style="font-size: 11px; color: var(--text-secondary)">分屏:</span>
                <select
                  v-model="splitTabId"
                  class="field"
                  style="width: auto; max-width: 220px; padding: 1px 6px; font-size: 11px"
                >
                  <option v-for="tb in tabs" :key="tb.id" :value="tb.id">
                    {{ tb.title }}
                  </option>
                </select>
              </div>
              <div style="display: flex; align-items: center; gap: 4px">
                <button
                  class="icon-btn compact"
                  :title="splitEditorDirection === 'right' ? '切换为上下分屏 (Split Down)' : '切换为左右分屏 (Split Right)'"
                  @click="toggleSplitEditorDirection"
                >
                  {{ splitEditorDirection === 'right' ? '上下分屏' : '左右分屏' }}
                </button>
                <button
                  class="btn btn-sm"
                  :disabled="busy"
                  title="执行分屏编辑器当前 SQL"
                  @click="runSplitEditor(false)"
                >
                  运行
                </button>
                <button
                  class="icon-btn compact"
                  title="关闭分屏"
                  @click="splitTabId = null"
                >
                  ×
                </button>
              </div>
            </div>
            <CodeEditor
              :key="splitTab.id"
              ref="splitEditorRef"
              :model-value="splitTab.content"
              :file-kind="splitTab.fileKind"
              :engine-key="activeEngineKey"
              :theme="theme"
              :read-only="splitTab.readOnly"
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
              @update:model-value="updateTabContentByTarget(splitTab, $event)"
              @cursor-change="handleSplitCursorChange"
              @run-shortcut="runSplitEditor"
              @run-statement="handleRunGutterStatement(splitTab, $event)"
              @goto-table="handleGotoTableFromEditor"
            />
          </div>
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

        <!-- Bottom Services / Result Grid Island -->
        <section
          class="services-panel oi-island"
          :class="{
            minimized: !bottomVisible,
            maximized: bottomVisible && editorCollapsed,
          }"
          :style="bottomVisible && !editorCollapsed ? { height: `${bottomHeight}px` } : undefined"
        >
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

        <!-- Structure & Indexes Inspector -->
        <template v-else-if="rightTool === 'structure'">
          <div class="tw-header">
            <span class="tw-title">{{ t('toolStructure') }}</span>
            <div class="tw-actions" style="gap: 4px">
              <template v-if="inspectedTable">
              <template
                v-if="!isRedisProfile(connections.find((c) => c.id === inspectedTable?.profileId))"
              >
                <button
                  v-if="!inspectedIsView"
                  class="icon-btn compact"
                  title="导入 CSV / JSON 数据到当前表"
                  @click="
                    () => {
                      const p = connections.find((c) => c.id === inspectedTable?.profileId);
                      if (p && inspectedTable) {
                        handleOpenImportTableData(p, inspectedTable.dbName, inspectedTable.tableName);
                      }
                    }
                  "
                >
                  导入
                </button>
                <button
                  class="icon-btn compact"
                  title="生成实体代码 (Java/Go/TS/Python/Rust)"
                  @click="
                    () => {
                      const p = connections.find((c) => c.id === inspectedTable?.profileId);
                      if (p && inspectedTable) {
                        handleOpenGenEntityCode(p, inspectedTable.dbName, inspectedTable.tableName);
                      }
                    }
                  "
                >
                  代码
                </button>
                <button
                  v-if="!inspectedIsView"
                  class="icon-btn compact"
                  title="生成 10 行 Mock INSERT 数据"
                  @click="
                    () => {
                      const p = connections.find((c) => c.id === inspectedTable?.profileId);
                      if (p && inspectedTable) {
                        handleGenMockData(p, inspectedTable.dbName, inspectedTable.tableName);
                      }
                    }
                  "
                >
                  Mock
                </button>
              </template>
              <button
                class="icon-btn compact"
                title="查看建表 DDL / Key 操作详情"
                @click="
                  () => {
                    const p = connections.find((c) => c.id === inspectedTable?.profileId);
                    if (p && inspectedTable) {
                      handleViewDdl(p, inspectedTable.dbName, inspectedTable.tableName);
                    }
                  }
                "
              >
                {{
                  isRedisProfile(connections.find((c) => c.id === inspectedTable?.profileId))
                    ? 'INFO'
                    : 'DDL'
                }}
              </button>
              </template>
              <button
                type="button"
                class="oi-icon-btn"
                title="隐藏右侧检查器面板"
                aria-label="隐藏右侧检查器面板"
                @click="rightTool = null"
              >
                <IdeIcon name="hide" :size="15" />
              </button>
            </div>
          </div>

          <div class="tw-body">
            <div v-if="!inspectedTable" class="empty-state">
              {{ t('emptyStructureHint') }}
            </div>
            <template v-else>
              <div
                style="
                  padding: 8px 10px;
                  margin-bottom: 10px;
                  background: var(--bg-elevated);
                  border: 1px solid var(--border);
                  border-radius: 9px;
                  font-size: 12px;
                "
              >
                <div style="display: flex; align-items: center; gap: 6px; font-weight: 600; font-family: var(--font-mono)">
                  <span>{{ inspectedTable.dbName }}.{{ inspectedTable.tableName }}</span>
                  <span v-if="inspectedIsView" class="tree-view-badge">视图</span>
                </div>
                <div style="font-size: 11px; color: var(--text-secondary); margin-top: 3px">
                  {{ t('columnsLabel') }}: {{ inspectedColumns.length }} ·
                  {{ t('indexesLabel') }}: {{ inspectedIndexes.length }}
                </div>
              </div>

              <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 8px 2px 4px">
                {{ t('columnsLabel') }} ({{ inspectedColumns.length }})
              </div>
              <div
                v-for="col in inspectedColumns"
                :key="col.name"
                style="
                  padding: 5px 6px;
                  border-bottom: 1px solid var(--border-subtle);
                  font-size: 12px;
                "
              >
                <div style="display: flex; align-items: center; justify-content: space-between; gap: 6px">
                  <div style="display: inline-flex; align-items: center; gap: 5px; min-width: 0; overflow: hidden; text-overflow: ellipsis">
                    <span v-if="col.isPrimaryKey" class="tree-kind-tag pk">PK</span>
                    <span style="font-family: var(--font-mono)">{{ col.name }}</span>
                  </div>
                  <div style="display: flex; align-items: center; gap: 4px; flex-shrink: 0">
                    <span style="color: var(--text-secondary); font-family: var(--font-mono); font-size: 11px">
                      {{ col.dataType }}
                    </span>
                    <span
                      class="pill"
                      :class="col.nullable ? 'pill-neutral' : 'pill-test'"
                    >
                      {{ col.nullable ? t('nullableYes') : t('nullableNo') }}
                    </span>
                  </div>
                </div>
                <div
                  v-if="col.defaultValue || col.comment"
                  style="
                    font-size: 11px;
                    color: var(--text-muted);
                    margin-top: 2px;
                    display: flex;
                    gap: 8px;
                    flex-wrap: wrap;
                  "
                >
                  <span v-if="col.defaultValue" style="font-family: var(--font-mono)">
                    default={{ col.defaultValue }}
                  </span>
                  <span v-if="col.comment">{{ col.comment }}</span>
                </div>
              </div>

              <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 12px 2px 4px">
                {{ t('indexesLabel') }} ({{ inspectedIndexes.length }})
              </div>
              <div
                v-if="inspectedIndexes.length === 0"
                style="font-size: 11.5px; color: var(--text-muted); padding: 4px 6px"
              >
                无额外索引或驱动暂未返回索引信息
              </div>
              <div
                v-for="idx in inspectedIndexes"
                :key="idx.name"
                style="
                  padding: 5px 6px;
                  border-bottom: 1px solid var(--border-subtle);
                  font-size: 12px;
                "
              >
                <div style="display: flex; align-items: center; gap: 5px">
                  <span v-if="idx.unique" class="pill pill-dev">{{ t('uniqueLabel') }}</span>
                  <span style="font-family: var(--font-mono); font-weight: 600">{{ idx.name }}</span>
                </div>
                <div style="font-size: 11px; color: var(--text-secondary); font-family: var(--font-mono); margin-top: 2px">
                  ({{ idx.columns.join(', ') }})
                </div>
              </div>

              <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 12px 2px 4px">
                外键关联 ({{ inspectedForeignKeys.length }})
              </div>
              <div
                v-if="inspectedForeignKeys.length === 0"
                style="font-size: 11.5px; color: var(--text-muted); padding: 4px 6px"
              >
                无外键约束
              </div>
              <div
                v-for="fk in inspectedForeignKeys"
                :key="`${fk.name}-${fk.columnName}`"
                style="
                  padding: 5px 6px;
                  border-bottom: 1px solid var(--border-subtle);
                  font-size: 12px;
                "
              >
                <div style="font-family: var(--font-mono); font-weight: 600">
                  {{ fk.columnName }} → {{ fk.referencedTable }}.{{ fk.referencedColumn }}
                </div>
                <div style="font-size: 11px; color: var(--text-secondary); margin-top: 2px">
                  {{ fk.name }}
                  <template v-if="fk.onDelete"> · ON DELETE {{ fk.onDelete }}</template>
                  <template v-if="fk.onUpdate"> · ON UPDATE {{ fk.onUpdate }}</template>
                </div>
              </div>
            </template>
          </div>
        </template>

        <!-- Pacer Extension Center (Hot-Loaded Local Plugins + Native Rust Traits) -->
        <template v-else-if="rightTool === 'extensions'">
          <div class="tw-header">
            <span class="tw-title">
              <span class="tw-title-text">{{ t('extModalTitle') }}</span>
            </span>
            <div class="tw-actions">
              <button
                type="button"
                class="oi-icon-btn"
                title="重新扫描本地扩展插件"
                aria-label="刷新扩展插件"
                @click="refreshLocalPlugins"
              >
                <IdeIcon name="refresh" :size="15" />
              </button>
              <button
                type="button"
                class="oi-icon-btn"
                title="隐藏右侧检查器面板"
                aria-label="隐藏右侧检查器面板"
                @click="rightTool = null"
              >
                <IdeIcon name="hide" :size="15" />
              </button>
            </div>
          </div>
          <div class="tw-body" style="padding: 10px; font-size: 12px; line-height: 1.55">
            <p style="margin: 0 0 6px">{{ t('extEmptyP1') }}</p>
            <p style="margin: 0 0 10px; color: var(--text-secondary)">{{ t('extEmptyP2') }}</p>

            <!-- 0. Built-in Pacer Integrated Enterprise Governance Hub -->
            <div
              style="
                padding: 10px 12px;
                border: 1px solid var(--border);
                border-radius: 10px;
                background: var(--bg-elevated);
                margin-bottom: 10px;
              "
            >
              <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px">
                <strong>Pacer 一体化治理引擎</strong>
                <span class="pill" :class="pacerSession?.connected ? 'pill-dev' : 'pill-neutral'">
                  {{ pacerSession?.connected ? '已在线集成' : '未登录平台' }}
                </span>
              </div>
              <div style="font-size: 11.5px; color: var(--text-secondary); margin-bottom: 8px">
                <template v-if="pacerSession?.connected && pacerSession.user">
                  当前账号：<strong>{{ pacerSession.user.realName || pacerSession.user.username }}</strong> ·
                  已托管 <strong>{{ pacerSession.managedCount }}</strong> 个数据源 ·
                  待审批 <strong>{{ pacerPendingCount }}</strong> 条
                </template>
                <template v-else>
                  原生内置免编译启用：登录 Pacer 服务端即可零密码同步授权数据库、查询自动脱敏、写操作自动转审批工单并实时追踪流程进度。
                </template>
              </div>
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <button
                  v-if="pacerSession?.connected"
                  class="btn btn-primary btn-sm"
                  @click="openPacerWorkflow(pacerPendingCount > 0 ? 'PENDING_ME' : 'ALL')"
                >
                  流程进度中心{{ pacerPendingCount > 0 ? ` (${pacerPendingCount})` : '' }}
                </button>
                <button
                  class="btn btn-sm"
                  :class="{ 'btn-primary': !pacerSession?.connected }"
                  @click="openPacerServerModal()"
                >
                  {{ pacerSession?.connected ? '平台账号管理' : '立即登录 Pacer' }}
                </button>
                <button
                  v-if="pacerSession?.connected"
                  class="btn btn-sm"
                  :disabled="pacerSyncing"
                  @click="handlePacerSyncInstances"
                >
                  {{ pacerSyncing ? '同步中...' : '同步托管库' }}
                </button>
                <button
                  v-if="pacerSession?.connected"
                  class="btn btn-sm"
                  @click="openPacerServerModal(null, null, 'drivers')"
                >
                  服务端驱动状态
                </button>
                <button
                  class="btn btn-sm"
                  @click="openPacerPluginHub('plugins')"
                >
                  插件与免审策略
                </button>
                <button
                  class="btn btn-sm"
                  @click="openLocalDriversModal(null)"
                >
                  本地驱动目录
                </button>
                <button
                  class="btn btn-sm"
                  @click="openMcpServerModal()"
                >
                  AI MCP 模式{{ mcpStatus?.running ? ' (运行中)' : '' }}
                </button>
              </div>
            </div>

            <!-- 1. Local Workspace JSON Plugin Pack -->
            <div
              style="
                padding: 10px 12px;
                border: 1px solid var(--border);
                border-radius: 10px;
                background: var(--bg-elevated);
                margin-bottom: 10px;
              "
            >
              <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 5px">
                <strong>工作空间本地插件（热加载）</strong>
                <span class="pill pill-dev">{{ localPlugins.length }} 个已加载</span>
              </div>
              <div
                v-if="workspaceInfo"
                style="
                  font-family: var(--font-mono);
                  font-size: 10.5px;
                  color: var(--text-secondary);
                  word-break: break-all;
                  margin-bottom: 8px;
                "
              >
                目录: {{ workspaceInfo.pluginsDir }}
                <span class="pill pill-neutral" style="margin-left: 4px">
                  {{
                    workspaceInfo.isPortable
                      ? IS_MAC
                        ? '应用同级工作空间'
                        : 'EXE 同级工作空间'
                      : '系统数据目录'
                  }}
                </span>
              </div>
              <div style="display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 6px">
                <button class="btn btn-primary btn-sm" @click="handleCreateSamplePlugin">
                  生成示例插件包
                </button>
                <button
                  v-if="workspaceInfo"
                  class="btn btn-sm"
                  @click="handleRevealInExplorer(workspaceInfo.pluginsDir)"
                >
                  打开插件目录
                </button>
                <button class="btn btn-sm" @click="refreshLocalPlugins">
                  重新扫描
                </button>
              </div>
              <div style="font-size: 11px; color: var(--text-secondary)">
                扩展方法：在插件目录下新建 <code>&lt;插件名&gt;/pacer-plugin.json</code>，配置
                <code>snippets</code>（自动加入「SQL 代码片段」）与 <code>sqlRules</code>（自动注入执行安全拦截规则），无需重新编译即可即时生效。
              </div>

              <div v-if="localPlugins.length > 0" style="margin-top: 8px; display: flex; flex-direction: column; gap: 6px">
                <div
                  v-for="plg in localPlugins"
                  :key="plg.id"
                  style="
                    padding: 8px 10px;
                    border: 1px solid var(--border);
                    border-radius: 8px;
                    background: var(--bg-chrome);
                  "
                >
                  <div style="display: flex; align-items: center; justify-content: space-between; gap: 6px">
                    <strong style="font-size: 12px; overflow: hidden; text-overflow: ellipsis">
                      {{ plg.name }}
                    </strong>
                    <span class="pill pill-neutral">v{{ plg.version || '1.0' }}</span>
                  </div>
                  <div style="font-size: 11px; color: var(--text-secondary); margin-top: 2px">
                    {{ plg.description }}
                  </div>
                  <div style="display: flex; align-items: center; justify-content: space-between; margin-top: 4px; font-size: 10.5px; color: var(--text-muted)">
                    <span>模板 {{ plg.snippets.length }} 条 · 审计规则 {{ plg.sqlRules.length }} 条</span>
                    <button
                      class="cell-inline-btn"
                      @click="openLocalFileByPath(plg.manifestPath)"
                    >
                      编辑 JSON
                    </button>
                  </div>
                </div>
              </div>
            </div>

            <!-- 2. Native Rust Trait Extension Hooks -->
            <div
              style="
                padding: 10px 12px;
                border: 1px solid var(--border);
                border-radius: 10px;
                background: var(--bg-elevated);
                margin-bottom: 8px;
              "
            >
              <div style="font-weight: 600; margin-bottom: 6px">内置核心扩展能力（默认启用）</div>
              <div
                style="
                  font-family: var(--font-mono);
                  font-size: 10.8px;
                  color: var(--text-secondary);
                  word-break: break-all;
                  display: flex;
                  flex-direction: column;
                  gap: 4px;
                "
              >
                <div>1. <code>pacer_core::extension::GovernanceExtension</code>（执行前审批拦截 &amp; 审计上报）</div>
                <div>2. <code>pacer_core::extension::AiSqlExtension</code>（Text2SQL &amp; 查询优化）</div>
                <div>3. 内置状态：<code>pacer-extension</code> 默认启用，开箱即用</div>
              </div>
            </div>

            <div v-if="extensions.length > 0">
              <div style="font-weight: 600; margin-bottom: 6px">已启用内核插件</div>
              <div
                v-for="ext in extensions"
                :key="ext.id"
                style="
                  padding: 8px 10px;
                  border: 1px solid var(--border);
                  border-radius: 8px;
                  margin-bottom: 6px;
                "
              >
                <div style="display: flex; justify-content: space-between; align-items: center">
                  <strong>{{ ext.name }}</strong>
                  <span class="pill pill-neutral">{{ ext.kind }}</span>
                </div>
                <div style="font-size: 11px; color: var(--text-secondary); margin-top: 3px">
                  {{ ext.description }}
                </div>
              </div>
            </div>
            <div v-else style="font-size: 11.5px; color: var(--text-muted)">
              当前未启用编译期内核插件（纯原生独立运行模式）。
            </div>
          </div>
        </template>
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

    <!-- ==================== All Modals ==================== -->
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
      @close="
        pendingCloseTabId = null;
        pendingParamExec = null;
        unsavedContext = null;
        activeModal = 'none';
      "
      @open-pacer-server="(sec) => openPacerServerModal(null, null, sec || 'overview')"
      @open-local-drivers="(db) => openLocalDriversModal(db)"
      @save-project="handleSaveProject"
      @delete-project="handleDeleteProject"
      @execute-grid-sql="handleExecuteGridSql"
      @save-connection="handleSaveConnection"
      @select-edit-profile="editingProfile = $event"
      @new-edit-profile="editingProfile = null"
      @duplicate-edit-profile="handleDuplicateProfileInModal"
      @delete-edit-profile="handleDeleteProfileInModal"
      @import-dbeaver-path="handleImportDbeaverPath"
      @import-dbeaver-text="handleImportDbeaverText"
      @export-dbeaver-json="handleExportDbeaverJson"
      @export-dbeaver-dbp="handleExportDbeaverDbp"
      @export-dbeaver-folder="handleExportDbeaverFolder"
      @export-connections-xlsx="handleExportConnectionsXlsx"
      @export-pacer-bundle="handleExportPacerBundle"
      @import-pacer-bundle="handleImportPacerBundle"
      @test-profile-result="handleModalTestResult"
      @reload-encoding="handleReloadEncoding"
      @convert-encoding="handleConvertEncoding"
      @confirm-danger="confirmDangerExecution"
      @confirm-params="handleConfirmParams"
      @run-params-raw="handleRunParamsRaw"
      @submit-password="handleSubmitPassword"
      @select-search-item="handleSelectSearchItem"
      @unsaved-save-close="confirmUnsavedSaveClose"
      @unsaved-discard-close="confirmUnsavedDiscardClose"
      @notify="setStatus($event)"
    />

    <TableToolsModals
      :active-tool-modal="activeToolModal"
      :table-context="toolTableContext"
      :db-context="toolDbContext"
      :busy="busy"
      @close="activeToolModal = 'none'"
      @run-statements="handleRunToolStatements"
      @send-sql-to-editor="handleSendToolSqlToEditor"
      @notify="setStatus($event)"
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
      @close="advancedModalKind = 'none'"
      @jump-query="handleJumpQueryFromTool"
      @jump-structure="handleJumpStructureFromTool"
      @send-sql-to-editor="handleSendAdvancedSqlToEditor"
      @run-statements="handleRunAdvancedStatements"
      @notify="setStatus($event)"
    />

    <ServerMonitorModal
      :visible="serverMonitorVisible"
      :profile="serverMonitorProfile"
      :busy="busy"
      @close="serverMonitorVisible = false"
      @kill-session="handleKillServerSession"
      @notify="setStatus($event)"
    />

    <ErDiagramModal
      :visible="erDiagramVisible"
      :profile="erDiagramProfile"
      :db-name="erDiagramDbName"
      :tables="erDiagramProfile && erDiagramDbName ? (tablesByKey[`${erDiagramProfile.id}:${erDiagramDbName}`] ?? []) : []"
      :columns-by-key="columnsByKey"
      :foreign-keys-by-key="foreignKeysByKey"
      @close="erDiagramVisible = false"
      @query-table="
        (prof, db, tbl) => {
          erDiagramVisible = false;
          handleQueryTop100(prof, db, tbl);
        }
      "
      @send-sql-to-editor="(sql, pid, db) => { erDiagramVisible = false; handleSendToolSqlToEditor(sql, pid, db); }"
      @run-statements="handleRunWholeDbOrErdStatements"
      @notify="setStatus($event)"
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
      @restored="
        (pid, db) => {
          const prof = connections.find((c) => c.id === pid);
          if (prof && db) void loadTablesForDb(prof, db);
        }
      "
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
      @close="commercialModalKind = 'none'"
      @send-sql-to-editor="handleSendCommercialSqlToEditor"
      @run-statements="handleRunCommercialStatements"
      @notify="setStatus($event)"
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
      @close="sqlToDocVisible = false"
      @confirm="handleConfirmArchiveSqlToDoc"
      @clear-error="
        sqlToDocError = null;
        sqlToDocNeedsReauth = false;
      "
    />

    <!-- Redis Prefix Batch TTL Modal -->
    <div v-if="redisExpireModal.visible" class="modal-backdrop" @click.self="redisExpireModal.visible = false">
      <div class="modal-card" style="width: 400px">
        <div class="modal-header">
          <span>批量设置前缀 TTL 过期时间</span>
          <button class="icon-btn" @click="redisExpireModal.visible = false">✕</button>
        </div>
        <div class="modal-body">
          <div style="font-size: 12px; margin-bottom: 8px">
            目标前缀: <strong style="font-family: var(--font-mono)">{{ redisExpireModal.prefix || '*' }}*</strong>
          </div>
          <label class="form-label">过期时间 (TTL 秒)</label>
          <input v-model.number="redisExpireModal.ttlSec" type="number" min="1" class="field" />
        </div>
        <div class="modal-footer">
          <button class="btn" @click="redisExpireModal.visible = false">取消</button>
          <button class="btn btn-primary" @click="confirmRedisPrefixExpire">应用 EXPIRE</button>
        </div>
      </div>
    </div>

    <UpdateModal
      :visible="updateModalOpen"
      :checking="checkingUpdate"
      :current-version="workspaceInfo?.appVersion || '0.10.18'"
      :result="updateCheckResult"
      :auto-check-enabled="autoCheckUpdate"
      :server-url="updateServerUrl"
      @close="updateModalOpen = false"
      @recheck="runAppUpdateCheck('manual', false)"
      @open-download="handleOpenDownloadUrl"
      @ignore-version="handleIgnoreUpdateVersion"
      @update-settings="handleUpdateSettings"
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
      @close="pacerServerModalOpen = false"
      @authenticated="handlePacerAuthenticated"
      @synced="handlePacerSynced"
      @logged-out="handlePacerLoggedOut"
      @drivers-updated="handleServerDriversUpdated"
      @cloud-restored="handleCloudBackupRestored"
      @toggle-auto-cloud-backup="handleToggleAutoCloudBackup"
      @open-workflow="openPacerWorkflow(pacerPendingCount > 0 ? 'PENDING_ME' : 'ALL')"
      @open-plugin-hub="openPacerPluginHub('plugins')"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <LocalDriversModal
      :visible="localDriversModalOpen"
      :initial-db-type="localDriversInitialDbType"
      @close="localDriversModalOpen = false"
      @updated="handleLocalDriversUpdated"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <McpServerModal
      :visible="mcpServerModalOpen"
      :connections="connections"
      @close="mcpServerModalOpen = false"
      @status-changed="handleMcpStatusChanged"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <ImportWizard
      :visible="streamingImportWizardOpen"
      :connection-id="streamingImportContext.connectionId"
      :connection-name="streamingImportContext.connectionName"
      :database="streamingImportContext.database"
      :table-name="streamingImportContext.tableName"
      :table-columns="streamingImportContext.tableColumns"
      @close="streamingImportWizardOpen = false"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <PermissionApprovalModal
      :pacer-connected="Boolean(pacerSession?.connected)"
      @ticket-forwarded="
        (res) =>
          showToast(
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
      @close="pacerTicketModalOpen = false"
      @submitted="handlePacerTicketSubmitted"
      @custom-submitted="handleCustomPluginTicketSubmitted"
      @plugins-updated="(list) => (localPlugins = list)"
      @open-plugin-hub="openPacerPluginHub('plugins')"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <PacerWorkflowCenter
      :visible="pacerWorkflowOpen"
      :session="pacerSession"
      :managed-connections="managedConnections"
      :active-custom-plugin="activeCustomGovernancePlugin"
      :initial-ticket-id="pacerWorkflowFocusTicketId"
      :initial-scope="pacerWorkflowInitialScope"
      @close="pacerWorkflowOpen = false"
      @open-new-ticket="(payload) => openPacerTicketSubmit(payload)"
      @open-sql-in-editor="handleOpenTicketSqlInEditor"
      @open-server-modal="openPacerServerModal()"
      @open-plugin-hub="openPacerPluginHub(activeCustomGovernancePlugin ? 'plugins' : 'policy')"
      @sync-instances="handlePacerSyncInstances"
      @pending-count-updated="(cnt) => (pacerPendingCount = cnt)"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <PacerPluginHubModal
      :visible="pacerPluginHubOpen"
      :initial-tab="pacerPluginHubTab"
      :session="pacerSession"
      :client-prefs="pacerClientPrefs"
      :non-prod-policy="pacerNonProdPolicy"
      :local-plugins="localPlugins"
      :connections="connections"
      @close="pacerPluginHubOpen = false"
      @prefs-updated="
        (next) => {
          pacerClientPrefs = next;
          if (!next.pluginEnabled) stopPacerPoller();
          else if (pacerSession?.connected) startPacerPoller();
        }
      "
      @policy-updated="(next) => (pacerNonProdPolicy = next)"
      @plugins-updated="(list) => { localPlugins = list; void refreshActiveCustomPluginSession(); }"
      @custom-session-changed="refreshActiveCustomPluginSession"
      @open-server-login="(preset) => openPacerServerModal(null, preset)"
      @open-workflow="openPacerWorkflow('ALL')"
      @open-plugin-file="(path) => { pacerPluginHubOpen = false; openLocalFileByPath(path); }"
      @notify="(msg, lvl) => showToast(msg, lvl || 'info')"
    />

    <!-- In-App Privacy Policy, Terms & Compliance Modal (All Desktop OSes + HarmonyOS) -->
    <div
      v-if="ohosPrivacyModalOpen"
      class="modal-backdrop"
      @click.self="ohosPrivacyModalOpen = false"
    >
      <div class="modal-card" style="width: min(640px, 94vw); max-height: 86vh">
        <div class="modal-header">
          <span>{{ isOhosEnv ? '隐私政策、用户协议与鸿蒙合规声明' : '隐私政策与用户协议' }}</span>
          <button class="icon-btn" @click="ohosPrivacyModalOpen = false">×</button>
        </div>
        <div class="modal-body" style="display: flex; flex-direction: column; gap: 10px">
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <button
              class="btn btn-sm"
              :class="{ 'btn-primary': ohosLegalTab === 'summary' }"
              @click="ohosLegalTab = 'summary'"
            >
              合规摘要
            </button>
            <button
              class="btn btn-sm"
              :class="{ 'btn-primary': ohosLegalTab === 'privacy' }"
              @click="ohosLegalTab = 'privacy'"
            >
              《隐私政策》全文
            </button>
            <button
              class="btn btn-sm"
              :class="{ 'btn-primary': ohosLegalTab === 'terms' }"
              @click="ohosLegalTab = 'terms'"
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
            class="btn"
            style="color: var(--stop-red); border-color: var(--stop-red)"
            @click="handleOhosWithdrawPrivacy"
          >
            撤回隐私同意
          </button>
          <span v-else />
          <button class="btn btn-primary" @click="ohosPrivacyModalOpen = false">我知道了</button>
        </div>
      </div>
    </div>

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
