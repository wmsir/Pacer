import { ref, type ComputedRef, type Ref } from 'vue';
import { toggleWindowFullscreen, type ConnectionProfile } from '../api/ipc';
import { IS_MAC, matchesCombo, type ShortcutActionId } from '../utils/keymap';
import {
  pushClipboardHistoryEntry,
  type ClipboardHistoryEntry,
} from '../utils/datagripWorkbenchTools';
import type { ActiveModalKind } from '../components/Modals.vue';
import type { DataGripPowerModalMode } from '../components/DataGripPowerModals.vue';

export interface KeymapApiLike {
  doubleShiftSearch: Ref<boolean>;
  activePreset: Ref<string>;
  getCombo: (actionId: ShortcutActionId) => string;
  getDisplay: (actionId: ShortcutActionId) => string;
}

export interface GlobalKeymapDispatcherDeps {
  keymap: KeymapApiLike;
  activeModal: Ref<ActiveModalKind>;
  openMenu: Ref<string | null>;
  mainMenuBarVisible: Ref<boolean>;
  tabCtxMenu: { visible: boolean };
  leftTool: Ref<'database' | 'files' | 'snippets' | null>;
  rightTool: Ref<'files' | 'structure' | 'extensions' | null>;
  bottomVisible: Ref<boolean>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  activeTab: ComputedRef<{ id: string; dbName: string } | null>;
  selectedDbName: Ref<string>;
  queryExecuting: Ref<boolean>;
  editorFontSize: Ref<number>;
  editorRef: Ref<{ focus: () => void } | null>;
  clipboardHistory: Ref<ClipboardHistoryEntry[]>;
  // Overlay / Modal refs dismissed by Escape
  inlineAiDiffVisible: Ref<boolean>;
  cloudTunnelModalOpen: Ref<boolean>;
  vectorGraphFloatingVisible: Ref<boolean>;
  commandPaletteVisible: Ref<boolean>;
  visualQueryBuilderVisible: Ref<boolean>;
  biDashboardVisible: Ref<boolean>;
  routineProfilerVisible: Ref<boolean>;
  virtualFkModalVisible: Ref<boolean>;
  sqlFormatterProfileVisible: Ref<boolean>;
  sqlParamModalOpen: Ref<boolean>;
  aiAssistantVisible: Ref<boolean>;
  localHistoryVisible: Ref<boolean>;
  wholeDbDiffVisible: Ref<boolean>;
  findInDbVisible: Ref<boolean>;
  userPrivilegeVisible: Ref<boolean>;
  mockDataVisible: Ref<boolean>;
  backupRestoreVisible: Ref<boolean>;
  automationTasksVisible: Ref<boolean>;
  mcpServerModalOpen: Ref<boolean>;
  localDriversModalOpen: Ref<boolean>;
  competitorMigrationVisible?: Ref<boolean>;
  visualModifyTableVisible?: Ref<boolean>;
  dataDictionaryVisible?: Ref<boolean>;
  dataSyncReconcilerVisible?: Ref<boolean>;
  zenithPolicyRlsVisible?: Ref<boolean>;
  connectionFolderDiagVisible?: Ref<boolean>;
  sqlOutlineDrawerVisible?: Ref<boolean>;
  // Action callbacks
  openVisualModifyTable?: () => void;
  toggleSqlOutline?: () => void;
  openQuickObjectDoc?: () => void;
  setStatus: (msg: string, isError?: boolean) => void;
  t: (key: 'copiedNotice') => string;
  setEditorCollapsed: (collapsed: boolean) => void;
  loadDatabasesForProfile: (prof: ConnectionProfile, silent?: boolean) => Promise<void>;
  loadTablesForDb: (prof: ConnectionProfile, db: string) => Promise<void>;
  closeEditorTab: (tabId: string) => void;
  reopenLastClosedTab: () => void;
  openInlineAiDiffRewrite: () => void;
  toggleCommandPalette: () => void;
  openDataSourcesDialog: (toggleIfOpen?: boolean) => void;
  openDataGripPowerModal: (mode: DataGripPowerModalMode) => void;
  handleCreateScratchFile: () => Promise<void>;
  handleCancelRunningQuery: () => Promise<void>;
  openShortcutsModal: (tab: 'keymap' | 'templates') => void;
  createNewConsoleTab: (initialSql?: string) => void;
  openFileFromDialog: () => Promise<void>;
  saveActiveTab: (saveAs?: boolean) => Promise<void>;
  locateActiveFileInTree: () => Promise<void>;
  toggleLeftTool: (tool: 'database' | 'files' | 'snippets') => void;
  toggleFilesPanel: () => void;
  toggleBottomMinimize: () => void;
  switchAdjacentTab: (delta: number) => void;
  setEditorFontSize: (size: number) => void;
  runActiveEditor: (runAll: boolean) => Promise<void>;
  runExplainActive: () => Promise<void>;
  formatActiveSql: () => Promise<void>;
}

export function useGlobalKeymapDispatcher(deps: GlobalKeymapDispatcherDeps) {
  let lastShiftTapAt = 0;
  let otherKeyDuringShift = false;

  const isWindowFullscreen = ref(false);
  const savedPanelSnapshotBeforeMax = ref<{
    left: 'database' | 'files' | 'snippets' | null;
    right: 'files' | 'structure' | 'extensions' | null;
    bottom: boolean;
  } | null>(null);

  function onGlobalKeyup(e: KeyboardEvent) {
    if (!deps.keymap.doubleShiftSearch.value || deps.activeModal.value === 'shortcuts') return;
    if (e.key === 'Shift' && !otherKeyDuringShift) {
      const now = Date.now();
      if (now - lastShiftTapAt < 350) {
        lastShiftTapAt = 0;
        deps.activeModal.value = deps.activeModal.value === 'search' ? 'none' : 'search';
      } else {
        lastShiftTapAt = now;
      }
    }
  }

  async function handleToggleFullscreen() {
    try {
      const next = await toggleWindowFullscreen();
      isWindowFullscreen.value = next;
      deps.setStatus(next ? '已进入全屏模式（再按 F11 退出）' : '已退出全屏模式');
    } catch (err) {
      deps.setStatus(`切换全屏模式失败: ${String(err)}`, true);
    }
  }

  function handleToggleMaximizeEditor() {
    const anyPanelOpen =
      deps.leftTool.value !== null || deps.rightTool.value !== null || deps.bottomVisible.value;
    if (anyPanelOpen) {
      savedPanelSnapshotBeforeMax.value = {
        left: deps.leftTool.value,
        right: deps.rightTool.value,
        bottom: deps.bottomVisible.value,
      };
      deps.leftTool.value = null;
      deps.rightTool.value = null;
      deps.bottomVisible.value = false;
      deps.setEditorCollapsed(false);
      deps.setStatus(
        `已隐藏全部工具窗口，最大化编辑器（再按 ${deps.keymap.getDisplay('maximizeEditor')} 恢复）`,
      );
    } else {
      const prev = savedPanelSnapshotBeforeMax.value;
      deps.leftTool.value = prev?.left ?? 'database';
      deps.rightTool.value = prev?.right ?? null;
      deps.bottomVisible.value = prev?.bottom ?? true;
      savedPanelSnapshotBeforeMax.value = null;
      deps.setStatus('已恢复工具窗口布局');
    }
  }

  async function handleRefreshActiveSchema() {
    const prof = deps.activeProfile.value;
    if (!prof) {
      deps.setStatus('请先选择目标数据源后再刷新架构', true);
      return;
    }
    await deps.loadDatabasesForProfile(prof, false);
    const db = deps.activeTab.value?.dbName || deps.selectedDbName.value;
    if (db) {
      await deps.loadTablesForDb(prof, db);
    }
    deps.setStatus(`已刷新数据源「${prof.name}」${db ? ` / ${db}` : ''} 架构缓存`);
  }

  function onGlobalKeydown(e: KeyboardEvent) {
    if (e.key !== 'Shift') {
      otherKeyDuringShift = true;
    } else {
      otherKeyDuringShift = false;
    }

    if (deps.activeModal.value === 'shortcuts') {
      return;
    }

    const mod = e.ctrlKey || e.metaKey;
    const keyLow = e.key.toLowerCase();

    if (
      matchesCombo(e, deps.keymap.getCombo('toggleFullscreen')) ||
      (IS_MAC && e.ctrlKey && e.metaKey && !e.altKey && !e.shiftKey && e.code === 'KeyF')
    ) {
      e.preventDefault();
      e.stopPropagation();
      void handleToggleFullscreen();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('maximizeEditor'))) {
      e.preventDefault();
      e.stopPropagation();
      handleToggleMaximizeEditor();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('closeTab')) || (mod && e.key === 'F4')) {
      e.preventDefault();
      e.stopPropagation();
      if (deps.activeModal.value !== 'none') {
        deps.activeModal.value = 'none';
      } else if (deps.activeTab.value) {
        deps.closeEditorTab(deps.activeTab.value.id);
      }
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('reopenTab'))) {
      e.preventDefault();
      deps.reopenLastClosedTab();
      return;
    }

    // Visual Modify Table Designer (Ctrl+F6 / Cmd+F6)
    if (mod && !e.shiftKey && !e.altKey && e.key === 'F6') {
      e.preventDefault();
      e.stopPropagation();
      deps.openVisualModifyTable?.();
      return;
    }

    // SQL AST Structure Outline Drawer (Alt+7)
    if (e.altKey && !mod && !e.shiftKey && (e.code === 'Digit7' || e.key === '7')) {
      e.preventDefault();
      e.stopPropagation();
      deps.toggleSqlOutline?.();
      return;
    }

    // Quick Object Documentation Popup (Ctrl+Q)
    if (e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey && keyLow === 'q') {
      e.preventDefault();
      e.stopPropagation();
      deps.openQuickObjectDoc?.();
      return;
    }

    // Inline AI SQL Diff Rewrite Bar (Ctrl+I / Cmd+I)
    if (mod && !e.shiftKey && !e.altKey && keyLow === 'i' && deps.activeModal.value === 'none') {
      e.preventDefault();
      e.stopPropagation();
      deps.openInlineAiDiffRewrite();
      return;
    }

    // Find Action Command Palette (Ctrl+Shift+A / Cmd+Shift+A)
    if (mod && e.shiftKey && !e.altKey && keyLow === 'a') {
      e.preventDefault();
      e.stopPropagation();
      deps.toggleCommandPalette();
      return;
    }

    if (
      matchesCombo(e, deps.keymap.getCombo('searchEverywhere')) ||
      (mod &&
        !e.altKey &&
        !e.shiftKey &&
        (keyLow === 'n' || keyLow === 'e') &&
        deps.keymap.activePreset.value === 'idea')
    ) {
      e.preventDefault();
      deps.activeModal.value = deps.activeModal.value === 'search' ? 'none' : 'search';
      return;
    }

    if (
      matchesCombo(e, deps.keymap.getCombo('openDataSources')) ||
      (mod && e.altKey && e.shiftKey && e.code === 'KeyS') ||
      (IS_MAC && mod && !e.altKey && !e.shiftKey && e.code === 'Semicolon')
    ) {
      e.preventDefault();
      e.stopPropagation();
      deps.openDataSourcesDialog(true);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('refreshSchema'))) {
      e.preventDefault();
      void handleRefreshActiveSchema();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('findUsages'))) {
      e.preventDefault();
      deps.openDataGripPowerModal('usages-rename');
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('sqlGenerator'))) {
      e.preventDefault();
      deps.openDataGripPowerModal('sql-generator');
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('clipboardHistory'))) {
      e.preventDefault();
      deps.openDataGripPowerModal('clipboard-grid');
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('newScratch'))) {
      e.preventDefault();
      void deps.handleCreateScratchFile();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('cancelQuery'))) {
      if (deps.queryExecuting.value) {
        e.preventDefault();
        void deps.handleCancelRunningQuery();
        return;
      }
    }

    if (matchesCombo(e, deps.keymap.getCombo('openKeymap'))) {
      e.preventDefault();
      deps.openShortcutsModal('keymap');
      return;
    }

    if (
      matchesCombo(e, deps.keymap.getCombo('newConsole')) ||
      (mod && e.shiftKey && keyLow === 'l')
    ) {
      e.preventDefault();
      deps.createNewConsoleTab('');
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('openFile'))) {
      e.preventDefault();
      void deps.openFileFromDialog();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('saveFileAs'))) {
      e.preventDefault();
      void deps.saveActiveTab(true);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('saveFile'))) {
      e.preventDefault();
      e.stopPropagation();
      void deps.saveActiveTab(false);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('locateFile'))) {
      e.preventDefault();
      void deps.locateActiveFileInTree();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('toggleDbPanel'))) {
      e.preventDefault();
      deps.toggleLeftTool('database');
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('toggleFilesPanel'))) {
      e.preventDefault();
      deps.toggleFilesPanel();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('toggleStructurePanel'))) {
      e.preventDefault();
      deps.rightTool.value = deps.rightTool.value === 'structure' ? null : 'structure';
      return;
    }

    if (
      matchesCombo(e, deps.keymap.getCombo('toggleBottomPanel')) ||
      (e.altKey && !mod && !e.shiftKey && e.code === 'Digit4' && deps.keymap.activePreset.value === 'idea')
    ) {
      e.preventDefault();
      deps.toggleBottomMinimize();
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('prevTab'))) {
      e.preventDefault();
      deps.switchAdjacentTab(-1);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('nextTab'))) {
      e.preventDefault();
      deps.switchAdjacentTab(1);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('zoomIn'))) {
      e.preventDefault();
      deps.setEditorFontSize(deps.editorFontSize.value + 1);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('zoomOut'))) {
      e.preventDefault();
      deps.setEditorFontSize(deps.editorFontSize.value - 1);
      return;
    }

    if (matchesCombo(e, deps.keymap.getCombo('zoomReset'))) {
      e.preventDefault();
      deps.setEditorFontSize(13);
      return;
    }

    const targetEl = e.target as HTMLElement | null;
    const inEditor = Boolean(targetEl?.closest?.('.cm-editor'));
    const inInput =
      targetEl instanceof HTMLInputElement ||
      targetEl instanceof HTMLTextAreaElement ||
      targetEl instanceof HTMLSelectElement;
    if (deps.activeModal.value === 'none' && !inEditor && !inInput) {
      if (matchesCombo(e, deps.keymap.getCombo('runCurrent'))) {
        e.preventDefault();
        void deps.runActiveEditor(false);
        return;
      }
      if (matchesCombo(e, deps.keymap.getCombo('runAll'))) {
        e.preventDefault();
        void deps.runActiveEditor(true);
        return;
      }
      if (
        matchesCombo(e, deps.keymap.getCombo('explainSql')) ||
        (mod && e.altKey && e.shiftKey && e.code === 'KeyE')
      ) {
        e.preventDefault();
        void deps.runExplainActive();
        return;
      }
      if (matchesCombo(e, deps.keymap.getCombo('formatSql'))) {
        e.preventDefault();
        void deps.formatActiveSql();
        return;
      }
    }

    if (e.key === 'Escape') {
      deps.openMenu.value = null;
      deps.tabCtxMenu.visible = false;
      if (deps.inlineAiDiffVisible.value) {
        deps.inlineAiDiffVisible.value = false;
      } else if (deps.zenithPolicyRlsVisible?.value) {
        deps.zenithPolicyRlsVisible.value = false;
      } else if (deps.connectionFolderDiagVisible?.value) {
        deps.connectionFolderDiagVisible.value = false;
      } else if (deps.sqlOutlineDrawerVisible?.value) {
        deps.sqlOutlineDrawerVisible.value = false;
      } else if (deps.competitorMigrationVisible?.value) {
        deps.competitorMigrationVisible.value = false;
      } else if (deps.visualModifyTableVisible?.value) {
        deps.visualModifyTableVisible.value = false;
      } else if (deps.dataDictionaryVisible?.value) {
        deps.dataDictionaryVisible.value = false;
      } else if (deps.dataSyncReconcilerVisible?.value) {
        deps.dataSyncReconcilerVisible.value = false;
      } else if (deps.commandPaletteVisible.value) {
        deps.commandPaletteVisible.value = false;
      } else if (deps.cloudTunnelModalOpen.value) {
        deps.cloudTunnelModalOpen.value = false;
      } else if (deps.vectorGraphFloatingVisible.value) {
        deps.vectorGraphFloatingVisible.value = false;
      } else if (deps.visualQueryBuilderVisible.value) {
        deps.visualQueryBuilderVisible.value = false;
      } else if (deps.biDashboardVisible.value) {
        deps.biDashboardVisible.value = false;
      } else if (deps.routineProfilerVisible.value) {
        deps.routineProfilerVisible.value = false;
      } else if (deps.virtualFkModalVisible.value) {
        deps.virtualFkModalVisible.value = false;
      } else if (deps.sqlFormatterProfileVisible.value) {
        deps.sqlFormatterProfileVisible.value = false;
      } else if (deps.sqlParamModalOpen.value) {
        deps.sqlParamModalOpen.value = false;
      } else if (deps.aiAssistantVisible.value) {
        deps.aiAssistantVisible.value = false;
      } else if (deps.localHistoryVisible.value) {
        deps.localHistoryVisible.value = false;
      } else if (deps.wholeDbDiffVisible.value) {
        deps.wholeDbDiffVisible.value = false;
      } else if (deps.findInDbVisible.value) {
        deps.findInDbVisible.value = false;
      } else if (deps.userPrivilegeVisible.value) {
        deps.userPrivilegeVisible.value = false;
      } else if (deps.mockDataVisible.value) {
        deps.mockDataVisible.value = false;
      } else if (deps.backupRestoreVisible.value) {
        deps.backupRestoreVisible.value = false;
      } else if (deps.automationTasksVisible.value) {
        deps.automationTasksVisible.value = false;
      } else if (deps.mcpServerModalOpen.value) {
        deps.mcpServerModalOpen.value = false;
      } else if (deps.localDriversModalOpen.value) {
        deps.localDriversModalOpen.value = false;
      } else if (deps.activeModal.value !== 'none') {
        deps.activeModal.value = 'none';
      } else {
        deps.editorRef.value?.focus();
      }
    }
  }

  function onGlobalClick() {
    deps.openMenu.value = null;
    deps.mainMenuBarVisible.value = false;
    deps.tabCtxMenu.visible = false;
  }

  async function copyText(text: string) {
    try {
      await navigator.clipboard.writeText(text);
      deps.clipboardHistory.value = pushClipboardHistoryEntry(text, 'Pacer Studio');
      deps.setStatus(deps.t('copiedNotice'));
    } catch {
      deps.setStatus('复制失败', true);
    }
  }

  return {
    isWindowFullscreen,
    savedPanelSnapshotBeforeMax,
    onGlobalKeyup,
    handleToggleFullscreen,
    handleToggleMaximizeEditor,
    handleRefreshActiveSchema,
    onGlobalKeydown,
    onGlobalClick,
    copyText,
  };
}
