import { computed, nextTick, reactive, type ComputedRef, type Ref } from 'vue';
import {
  bindProjectRootDir,
  closeConsoleSession,
  createDemoMarkdownFile,
  createWorkspaceDir,
  createWorkspaceFile,
  deleteWorkspaceEntry,
  duplicateWorkspaceFile,
  ensureProjectScriptsDir,
  isTauriRuntime,
  listWorkspaceFiles,
  openTextFile,
  pickDirectoryToMount,
  pickSaveFilePath,
  pickTextFileToOpen,
  renameWorkspaceEntry,
  revealInExplorer,
  saveConsoleScratch,
  saveTextFile,
  type ConnectionProfile,
  type OpenedFileDto,
  type ScriptAnalysis,
  type WorkspaceFileEntry,
  type WorkspaceInfoDto,
  type WorkspaceProject,
} from '../api/ipc';
import { estimateUtf8Bytes, formatBytes, type SqlSnippet } from '../utils/sqlTools';
import { isFileNotFoundError, isUnauthorizedFileError } from '../utils/sqlDocArchive';
import {
  classifyFileAccessError,
  isDemoHandbookPath,
  normalizeSlashPath,
  replaceRecentFilePath,
  sameFsPath,
} from '../utils/workspacePathRecovery';
import {
  getPathBaseName,
  getPathParentDir,
  inferScriptFileKind,
  isPathEqualOrDescendant,
  normalizeFsPath,
  pathsEqual,
  remapPathAfterRename,
} from '../utils/projectScripts';
import type { EditorCursorTelemetry } from '../components/CodeEditor.vue';
import type { ActiveModalKind } from '../components/Modals.vue';
import type { SqlErrorDiagnostic } from '../utils/sqlIntel';

export interface WorkspaceEditorTab {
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

export interface WorkspaceFileActionsContext {
  t: (key: any, params?: Record<string, string | number>) => string;
  getKeymapDisplay: (actionId: any) => string;
  tabs: Ref<WorkspaceEditorTab[]>;
  activeTabId: Ref<string>;
  activeTab: ComputedRef<WorkspaceEditorTab | null>;
  splitTabId: Ref<string | null>;
  closedTabsStack: Ref<WorkspaceEditorTab[]>;
  projects: Ref<WorkspaceProject[]>;
  activeProjectId: Ref<string>;
  activeProject: ComputedRef<WorkspaceProject | null>;
  connections: Ref<ConnectionProfile[]>;
  projectConnections: ComputedRef<ConnectionProfile[]>;
  selectedProfileId: Ref<string>;
  selectedDbName: Ref<string>;
  editorCollapsed: Ref<boolean>;
  isTabletViewport: ComputedRef<boolean>;
  isPhoneViewport: ComputedRef<boolean>;
  mobilePane: Ref<'database' | 'editor' | 'results' | 'files'>;
  leftTool: Ref<'database' | 'files' | 'snippets' | null>;
  rightTool: Ref<'files' | 'structure' | 'extensions' | null>;
  openMenu: Ref<any>;
  busy: Ref<boolean>;
  activeModal: Ref<ActiveModalKind>;
  pendingCloseTabId: Ref<string | null>;
  unsavedContext: Ref<{ title: string; path: string | null } | null>;
  astAnalysis: Ref<ScriptAnalysis | null>;
  redisWorkspaceMode: Ref<'visual' | 'console'>;
  mountedDir: Ref<string>;
  rootDirExpanded: Ref<boolean>;
  workspaceEntries: Ref<WorkspaceFileEntry[]>;
  fileTreeChildren: Record<string, WorkspaceFileEntry[]>;
  expandedFileDirs: Record<string, boolean>;
  recentFiles: Ref<string[]>;
  showRecentFiles: Ref<boolean>;
  workspaceInfo: Ref<WorkspaceInfoDto | null>;
  consoleScratchPaths: Record<string, string>;
  lastSavedScratchContent: Record<string, string>;
  errorDiagnosticByTab: Record<string, SqlErrorDiagnostic | null>;
  byteSizeTimers: Map<string, number>;
  sessionIsolationMode: Ref<'single' | 'per-console'>;
  txStatusBySession: Record<string, any>;
  searchPathBySession: Record<string, string[]>;
  customSnippets: Ref<SqlSnippet[]>;
  showSnippetEditorForm: Ref<boolean>;
  editingSnippetId: Ref<string | null>;
  snippetDraftTitle: Ref<string>;
  snippetDraftCategory: Ref<string>;
  snippetDraftSql: Ref<string>;
  createEmptyCursor: (content: string) => EditorCursorTelemetry;
  resolveValidProfileId: (preferredId?: string | null) => string;
  isRedisProfile: (profile: ConnectionProfile | null | undefined) => boolean;
  isTabDirty: (tab: WorkspaceEditorTab) => boolean;
  getTxStatusKey: (profileId: string, sid?: string | null) => string;
  getFileDbBinding: (path?: string | null) => { profileId: string; dbName: string } | null;
  saveFileDbBinding: (path: string, profileId: string, dbName: string, projectId?: string) => void;
  applyTabDatabaseBinding: (tab: WorkspaceEditorTab | null | undefined, preferSaved?: boolean) => Promise<void>;
  setEditorCollapsed: (collapsed: boolean) => void;
  scheduleAstInspect: () => void;
  focusEditor: () => void;
  insertEditorText: (text: string) => void;
  openFilesPanel: () => void;
  scrollFileExplorerToPath: (filePath: string) => Promise<void>;
  recordActiveTabHistorySnapshot: (tab: WorkspaceEditorTab, reason?: 'save' | 'execute' | 'manual' | 'auto') => void;
  setStatus: (msg: string, isError?: boolean) => void;
  showToast: (
    msg: string,
    tone?: 'info' | 'warn' | 'error',
    duration?: number,
    action?: { label: string; onClick: () => void },
  ) => void;
  copyText: (text: string) => Promise<void>;
  onConsoleTabActivated?: () => void;
}

export function useWorkspaceFileActions(ctx: WorkspaceFileActionsContext) {
  let consoleCounter = 1;

  function bumpConsoleCounter(): number {
    consoleCounter += 1;
    return consoleCounter;
  }

  function createNewConsoleTab(
    initialSql = '',
    profileId?: string,
    dbName?: string,
    customTitle?: string,
  ) {
    ctx.onConsoleTabActivated?.();
    if (ctx.editorCollapsed.value) {
      ctx.setEditorCollapsed(false);
    }
    if (ctx.isTabletViewport.value) {
      ctx.leftTool.value = null;
      ctx.rightTool.value = null;
    } else if (ctx.isPhoneViewport.value) {
      ctx.mobilePane.value = 'editor';
    }
    consoleCounter += 1;
    const id = `console-${Date.now()}-${consoleCounter}`;
    const current = ctx.activeTab.value;
    const preferredProfileId =
      (profileId && profileId.trim() ? profileId.trim() : null) ??
      (current?.profileId && current.profileId.trim() ? current.profileId.trim() : null);
    const resolvedProfileId = ctx.resolveValidProfileId(preferredProfileId);
    const sameProfileAsCurrent =
      Boolean(resolvedProfileId) && current?.profileId === resolvedProfileId;
    const resolvedDbName =
      (dbName && dbName.trim() ? dbName.trim() : '') ||
      (sameProfileAsCurrent && current?.dbName ? current.dbName : '') ||
      (resolvedProfileId === ctx.selectedProfileId.value ? ctx.selectedDbName.value : '') ||
      '';
    if (resolvedProfileId) {
      ctx.selectedProfileId.value = resolvedProfileId;
    }
    if (resolvedDbName || !ctx.selectedDbName.value) {
      ctx.selectedDbName.value = resolvedDbName;
    }
    const resolvedProf = ctx.connections.value.find((c) => c.id === resolvedProfileId) ?? null;
    if (resolvedProf && ctx.isRedisProfile(resolvedProf)) {
      ctx.redisWorkspaceMode.value = 'console';
    }
    const safeCustomTitle = customTitle?.trim();
    const tab: WorkspaceEditorTab = {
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
      cursor: ctx.createEmptyCursor(initialSql),
    };
    ctx.tabs.value.push(tab);
    ctx.activeTabId.value = id;
    ctx.scheduleAstInspect();
    void nextTick(() => {
      ctx.focusEditor();
    });
    if (isTauriRuntime()) {
      void saveConsoleScratch(tab.title, tab.content)
        .then((p) => {
          if (p) {
            ctx.consoleScratchPaths[tab.id] = p;
            ctx.lastSavedScratchContent[tab.id] = tab.content;
          }
        })
        .catch(() => {});
    }
  }

  function cleanupTabMaps(tabId: string) {
    delete ctx.errorDiagnosticByTab[tabId];
    delete ctx.lastSavedScratchContent[tabId];
    delete ctx.consoleScratchPaths[tabId];
    const pendingTimer = ctx.byteSizeTimers.get(tabId);
    if (pendingTimer !== undefined) {
      window.clearTimeout(pendingTimer);
      ctx.byteSizeTimers.delete(tabId);
    }
  }

  function pushClosedTabs(list: WorkspaceEditorTab[]) {
    if (list.length === 0) return;
    for (let i = list.length - 1; i >= 0; i--) {
      const item = list[i];
      if (item.profileId) ctx.selectedProfileId.value = item.profileId;
      if (item.dbName) ctx.selectedDbName.value = item.dbName;
      cleanupTabMaps(item.id);
      ctx.closedTabsStack.value.unshift({ ...item });
    }
    if (ctx.closedTabsStack.value.length > 30) {
      ctx.closedTabsStack.value.length = 30;
    }
  }

  function closeEditorTab(id: string, force = false) {
    const idx = ctx.tabs.value.findIndex((t) => t.id === id);
    if (idx < 0) return;
    const closing = ctx.tabs.value[idx];
    if (!force && closing.path && ctx.isTabDirty(closing)) {
      ctx.pendingCloseTabId.value = id;
      ctx.unsavedContext.value = { title: closing.title, path: closing.path };
      ctx.activeModal.value = 'unsaved';
      return;
    }
    pushClosedTabs([closing]);
    if (ctx.sessionIsolationMode.value === 'per-console' && closing.profileId) {
      delete ctx.txStatusBySession[ctx.getTxStatusKey(closing.profileId, closing.id)];
      delete ctx.searchPathBySession[ctx.getTxStatusKey(closing.profileId, closing.id)];
      void closeConsoleSession(closing.profileId, closing.id).catch(() => {});
    }
    ctx.tabs.value = ctx.tabs.value.filter((t) => t.id !== id);
    if (ctx.splitTabId.value === id) {
      ctx.splitTabId.value = null;
    }
    if (ctx.tabs.value.length === 0) {
      ctx.activeTabId.value = '';
      ctx.astAnalysis.value = null;
      return;
    }
    if (ctx.activeTabId.value === id) {
      const next = ctx.tabs.value[Math.max(0, idx - 1)] ?? ctx.tabs.value[0];
      if (next) ctx.activeTabId.value = next.id;
    }
  }

  async function confirmUnsavedSaveClose() {
    const targetId = ctx.pendingCloseTabId.value;
    ctx.activeModal.value = 'none';
    ctx.pendingCloseTabId.value = null;
    ctx.unsavedContext.value = null;
    if (!targetId) return;
    const prevActive = ctx.activeTabId.value;
    ctx.activeTabId.value = targetId;
    await saveActiveTab(false);
    const stillDirty = ctx.tabs.value.find((t) => t.id === targetId && ctx.isTabDirty(t));
    if (!stillDirty) {
      closeEditorTab(targetId, true);
    } else if (prevActive && ctx.tabs.value.some((t) => t.id === prevActive)) {
      ctx.activeTabId.value = prevActive;
    }
  }

  function confirmUnsavedDiscardClose() {
    const targetId = ctx.pendingCloseTabId.value;
    ctx.activeModal.value = 'none';
    ctx.pendingCloseTabId.value = null;
    ctx.unsavedContext.value = null;
    if (targetId) {
      closeEditorTab(targetId, true);
    }
  }

  function closeOtherTabs(keepId: string) {
    const target = ctx.tabs.value.find((t) => t.id === keepId);
    if (!target) return;
    const toClose = ctx.tabs.value.filter((t) => t.id !== keepId && !t.pinned);
    pushClosedTabs(toClose);
    ctx.tabs.value = ctx.tabs.value.filter((t) => t.id === keepId || Boolean(t.pinned));
    ctx.activeTabId.value = target.id;
    if (ctx.splitTabId.value && !ctx.tabs.value.some((t) => t.id === ctx.splitTabId.value)) {
      ctx.splitTabId.value = null;
    }
    ctx.scheduleAstInspect();
  }

  function closeAllTabs() {
    if (ctx.tabs.value.length === 0) return;
    const toClose = ctx.tabs.value.filter((t) => !t.pinned);
    pushClosedTabs(toClose);
    ctx.tabs.value = ctx.tabs.value.filter((t) => Boolean(t.pinned));
    if (ctx.tabs.value.length === 0) {
      ctx.activeTabId.value = '';
      ctx.splitTabId.value = null;
      ctx.astAnalysis.value = null;
    } else {
      ctx.activeTabId.value = ctx.tabs.value[0].id;
      if (ctx.splitTabId.value && !ctx.tabs.value.some((t) => t.id === ctx.splitTabId.value)) {
        ctx.splitTabId.value = null;
      }
    }
  }

  function closeTabsToLeft(targetId: string) {
    const targetIdx = ctx.tabs.value.findIndex((t) => t.id === targetId);
    if (targetIdx <= 0) return;
    const toClose = ctx.tabs.value.slice(0, targetIdx);
    pushClosedTabs(toClose);
    ctx.tabs.value = ctx.tabs.value.slice(targetIdx);
    if (!ctx.tabs.value.some((t) => t.id === ctx.activeTabId.value)) {
      ctx.activeTabId.value = targetId;
    }
    if (ctx.splitTabId.value && !ctx.tabs.value.some((t) => t.id === ctx.splitTabId.value)) {
      ctx.splitTabId.value = null;
    }
  }

  function closeTabsToRight(targetId: string) {
    const targetIdx = ctx.tabs.value.findIndex((t) => t.id === targetId);
    if (targetIdx < 0 || targetIdx >= ctx.tabs.value.length - 1) return;
    const toClose = ctx.tabs.value.slice(targetIdx + 1);
    pushClosedTabs(toClose);
    ctx.tabs.value = ctx.tabs.value.slice(0, targetIdx + 1);
    if (!ctx.tabs.value.some((t) => t.id === ctx.activeTabId.value)) {
      ctx.activeTabId.value = targetId;
    }
    if (ctx.splitTabId.value && !ctx.tabs.value.some((t) => t.id === ctx.splitTabId.value)) {
      ctx.splitTabId.value = null;
    }
  }

  function closeUnmodifiedTabs() {
    const toClose = ctx.tabs.value.filter((t) => !ctx.isTabDirty(t));
    if (toClose.length === 0) return;
    pushClosedTabs(toClose);
    ctx.tabs.value = ctx.tabs.value.filter((t) => ctx.isTabDirty(t));
    if (ctx.tabs.value.length === 0) {
      ctx.activeTabId.value = '';
      ctx.splitTabId.value = null;
      ctx.astAnalysis.value = null;
    } else {
      if (!ctx.tabs.value.some((t) => t.id === ctx.activeTabId.value)) {
        ctx.activeTabId.value = ctx.tabs.value[0].id;
      }
      if (ctx.splitTabId.value && !ctx.tabs.value.some((t) => t.id === ctx.splitTabId.value)) {
        ctx.splitTabId.value = null;
      }
    }
  }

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

  const tabCtxTab = computed<WorkspaceEditorTab | null>(
    () => ctx.tabs.value.find((t) => t.id === tabCtxMenu.tabId) ?? null,
  );

  const tabCtxIndex = computed<number>(
    () => ctx.tabs.value.findIndex((t) => t.id === tabCtxMenu.tabId),
  );

  function openTabContextMenu(ev: MouseEvent, tab: WorkspaceEditorTab) {
    ev.preventDefault();
    ev.stopPropagation();
    ctx.openMenu.value = null;
    const maxX = Math.max(8, window.innerWidth - 220);
    const maxY = Math.max(8, window.innerHeight - 310);
    tabCtxMenu.x = Math.min(ev.clientX, maxX);
    tabCtxMenu.y = Math.min(ev.clientY, maxY);
    tabCtxMenu.tabId = tab.id;
    tabCtxMenu.visible = true;
  }

  function reopenLastClosedTab() {
    const last = ctx.closedTabsStack.value.shift();
    if (!last) return;
    ctx.onConsoleTabActivated?.();
    const revived: WorkspaceEditorTab = { ...last, id: `tab-${Date.now()}` };
    ctx.tabs.value.push(revived);
    ctx.activeTabId.value = revived.id;
    if (revived.profileId) ctx.selectedProfileId.value = revived.profileId;
    if (revived.dbName) ctx.selectedDbName.value = revived.dbName;
    ctx.scheduleAstInspect();
    ctx.setStatus(`已恢复标签页: ${revived.title}`);
  }

  function switchAdjacentTab(delta: number) {
    if (ctx.tabs.value.length <= 1) return;
    const idx = ctx.tabs.value.findIndex((t) => t.id === ctx.activeTabId.value);
    if (idx < 0) return;
    const nextIdx = (idx + delta + ctx.tabs.value.length) % ctx.tabs.value.length;
    ctx.onConsoleTabActivated?.();
    ctx.activeTabId.value = ctx.tabs.value[nextIdx].id;
  }

  function recordRecentFile(path: string) {
    const norm = normalizeSlashPath(path);
    if (!norm) return;
    ctx.recentFiles.value = [
      norm,
      ...ctx.recentFiles.value.filter((p) => !sameFsPath(p, norm)),
    ].slice(0, 12);
    localStorage.setItem('pacergrip.recentFiles', JSON.stringify(ctx.recentFiles.value));
  }

  function openFileDtoInTab(dto: OpenedFileDto) {
    ctx.onConsoleTabActivated?.();
    const existing = ctx.tabs.value.find((t) => t.path && sameFsPath(t.path, dto.path));
    const defaultMdMode: WorkspaceEditorTab['mdViewMode'] = 'preview';
    const savedBinding = ctx.getFileDbBinding(dto.path);
    const boundProf = savedBinding
      ? ctx.connections.value.find((c) => c.id === savedBinding.profileId)
      : undefined;

    let targetTab: WorkspaceEditorTab;
    if (existing) {
      existing.content = dto.content;
      existing.savedContent = dto.content;
      existing.encoding = dto.encoding;
      existing.hasBom = dto.hasBom;
      existing.lineEnding = dto.lineEnding === 'CRLF' ? 'CRLF' : 'LF';
      existing.byteSize = dto.byteSize;
      existing.fileKind = dto.fileKind;
      existing.cursor = ctx.createEmptyCursor(dto.content);
      if (boundProf && savedBinding) {
        existing.profileId = boundProf.id;
        existing.dbName = savedBinding.dbName || '';
      }
      targetTab = existing;
      ctx.activeTabId.value = existing.id;
    } else {
      const current = ctx.activeTab.value;
      const id = `file-${Date.now()}`;
      const resolvedProfileId =
        (boundProf ? boundProf.id : undefined) ??
        current?.profileId ??
        (ctx.selectedProfileId.value || ctx.projectConnections.value[0]?.id || ctx.connections.value[0]?.id || '');
      const resolvedDbName =
        (boundProf && savedBinding ? savedBinding.dbName || '' : undefined) ??
        current?.dbName ??
        ctx.selectedDbName.value ??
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
        cursor: ctx.createEmptyCursor(dto.content),
      };
      ctx.tabs.value.push(targetTab);
      ctx.activeTabId.value = id;
    }
    if (ctx.editorCollapsed.value) {
      ctx.setEditorCollapsed(false);
    }
    void ctx.applyTabDatabaseBinding(targetTab, false);
    recordRecentFile(dto.path);
    ctx.setStatus(
      `已打开 ${dto.name} · ${dto.encoding} · ${dto.lineEnding} · 共 ${dto.lineCount} 行 · ${formatBytes(dto.byteSize)}${
        dto.sqlBlocks.length > 0 ? ` · 检测到 ${dto.sqlBlocks.length} 个可执行 SQL 块` : ''
      }${
        boundProf && savedBinding
          ? ` · 已自动选中库: ${boundProf.name}${savedBinding.dbName ? `/${savedBinding.dbName}` : ''}`
          : ''
      }`,
    );
    ctx.scheduleAstInspect();
  }

  function replaceRecentFileEntry(stalePath: string, replacementPath?: string | null) {
    ctx.recentFiles.value = replaceRecentFilePath(ctx.recentFiles.value, stalePath, replacementPath, 12);
    localStorage.setItem('pacergrip.recentFiles', JSON.stringify(ctx.recentFiles.value));
  }

  async function reauthorizeAndOpenFile(stalePath: string, encodingOverride?: string) {
    try {
      const picked = await pickTextFileToOpen(stalePath);
      if (!picked) return;
      if (!sameFsPath(picked, stalePath) && ctx.recentFiles.value.some((p) => sameFsPath(p, stalePath))) {
        replaceRecentFileEntry(stalePath, picked);
      }
      await openLocalFileByPath(picked, encodingOverride);
    } catch (err) {
      ctx.setStatus(`打开文件失败: ${String(err)}`, true);
    }
  }

  async function openFileFromDialog() {
    try {
      const picked = await pickTextFileToOpen();
      if (!picked) return;
      await openLocalFileByPath(picked);
    } catch (err) {
      ctx.setStatus(`打开文件失败: ${String(err)}`, true);
    }
  }

  async function openLocalFileByPath(path: string, encodingOverride?: string) {
    ctx.busy.value = true;
    try {
      const dto = await openTextFile(path, encodingOverride);
      ctx.redisWorkspaceMode.value = 'console';
      openFileDtoInTab(dto);
    } catch (err) {
      if (
        (isUnauthorizedFileError(err) || isFileNotFoundError(err)) &&
        isDemoHandbookPath(path) &&
        isTauriRuntime()
      ) {
        try {
          const healedDto = await createDemoMarkdownFile();
          ctx.redisWorkspaceMode.value = 'console';
          replaceRecentFileEntry(path, healedDto.path);
          openFileDtoInTab(healedDto);
          const notice = '检测到历史或便携版示例手册路径，已自动切换至当前工作区的「示例查询手册.md」';
          ctx.setStatus(notice);
          ctx.showToast(notice, 'info', 5000);
          return;
        } catch {
          // fall through
        }
      }

      const classified = classifyFileAccessError(err, path, 'read');
      if (classified.kind === 'unauthorized') {
        ctx.setStatus(classified.summary, true);
        ctx.showToast(classified.summary, 'warn', 9000, {
          label: '重新选择授权',
          onClick: () => {
            void reauthorizeAndOpenFile(path, encodingOverride);
          },
        });
      } else if (classified.kind === 'not_found') {
        ctx.setStatus(classified.summary, true);
        const isInRecent = ctx.recentFiles.value.some((p) => sameFsPath(p, path));
        ctx.showToast(
          classified.summary,
          'warn',
          7500,
          isInRecent
            ? {
                label: '移出最近列表',
                onClick: () => {
                  removeRecentFile(path);
                  ctx.setStatus(`已将失效路径「${classified.fileName}」移出最近打开列表`);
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
        ctx.setStatus(`读取文件失败: ${classified.summary}`, true);
      }
    } finally {
      ctx.busy.value = false;
    }
  }

  async function openDemoMarkdownHandbook() {
    ctx.busy.value = true;
    try {
      const dto = await createDemoMarkdownFile();
      openFileDtoInTab(dto);
    } catch (err) {
      ctx.setStatus(`打开示例 Markdown 手册失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function saveActiveTab(forceSaveAs = false) {
    const tab = ctx.activeTab.value;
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
      ctx.recordActiveTabHistorySnapshot(tab, 'save');
      if (tab.profileId) {
        ctx.saveFileDbBinding(stats.path, tab.profileId, tab.dbName || '', ctx.activeProjectId.value);
      }
      ctx.setStatus(
        ctx.t('savedNotice', {
          name: tab.title,
          encoding: stats.encoding,
          eol: stats.lineEnding,
          lines: stats.lineCount,
        }),
      );
      if (ctx.mountedDir.value) {
        await loadDirectory(ctx.mountedDir.value, { silentFallback: true });
      }
    } catch (err) {
      const classified = classifyFileAccessError(err, tab.path || tab.title, 'write');
      if (classified.kind === 'unauthorized') {
        ctx.setStatus(classified.summary, true);
        ctx.showToast(classified.summary, 'warn', 8500, {
          label: '另存为并授权',
          onClick: () => {
            void saveActiveTab(true);
          },
        });
      } else {
        ctx.setStatus(`保存文件失败: ${classified.summary}`, true);
      }
    }
  }

  async function handleReloadEncoding(encoding: string) {
    const tab = ctx.activeTab.value;
    if (!tab?.path) return;
    await openLocalFileByPath(tab.path, encoding);
    ctx.activeModal.value = 'none';
  }

  function handleConvertEncoding(encoding: string, hasBom: boolean, lineEnding: 'CRLF' | 'LF') {
    const tab = ctx.activeTab.value;
    if (!tab) return;
    tab.encoding = encoding;
    tab.hasBom = hasBom;
    tab.lineEnding = lineEnding;
    if (tab.path) {
      tab.savedContent =
        tab.savedContent === tab.content ? `${tab.savedContent}\0__enc_dirty__` : tab.savedContent;
    }
    ctx.activeModal.value = 'none';
    ctx.setStatus(
      `已切换保存格式为 ${encoding} (${lineEnding})，按 ${ctx.getKeymapDisplay('saveFile')} 保存生效`,
    );
  }

  function toggleLineEndingQuick() {
    const tab = ctx.activeTab.value;
    if (!tab) return;
    tab.lineEnding = tab.lineEnding === 'LF' ? 'CRLF' : 'LF';
    ctx.setStatus(`当前行尾符已切换为 ${tab.lineEnding}`);
  }

  async function mountFolderDialog() {
    try {
      const dir = await pickDirectoryToMount();
      if (!dir) return;
      await loadDirectory(dir);
      ctx.openFilesPanel();
    } catch (err) {
      ctx.setStatus(`挂载本地目录失败: ${String(err)}`, true);
    }
  }

  async function reauthorizeAndMountDir(staleDir: string) {
    try {
      const dir = await pickDirectoryToMount(staleDir);
      if (!dir) return;
      await loadDirectory(dir);
      ctx.openFilesPanel();
    } catch (err) {
      ctx.setStatus(`挂载本地目录失败: ${String(err)}`, true);
    }
  }

  async function loadDirectory(
    dirPath: string,
    options?: { silentFallback?: boolean },
  ): Promise<boolean> {
    if (!dirPath) return false;
    try {
      const norm = normalizeSlashPath(dirPath) || dirPath;
      ctx.workspaceEntries.value = await listWorkspaceFiles(norm);
      ctx.mountedDir.value = norm;
      ctx.rootDirExpanded.value = true;
      ctx.fileTreeChildren[norm] = ctx.workspaceEntries.value;
      localStorage.setItem('pacergrip.mountedDir', ctx.mountedDir.value);
      for (const expandedPath of Object.keys(ctx.expandedFileDirs)) {
        if (ctx.expandedFileDirs[expandedPath] && expandedPath.startsWith(norm)) {
          listWorkspaceFiles(expandedPath)
            .then((kids) => {
              ctx.fileTreeChildren[expandedPath] = kids;
            })
            .catch(() => {});
        }
      }
      return true;
    } catch (err) {
      const classified = classifyFileAccessError(err, dirPath, 'dir');
      if (options?.silentFallback && (classified.kind === 'unauthorized' || classified.kind === 'not_found')) {
        if (sameFsPath(dirPath, ctx.mountedDir.value)) {
          ctx.mountedDir.value = '';
          localStorage.removeItem('pacergrip.mountedDir');
        }
        return false;
      }
      if (classified.kind === 'unauthorized') {
        ctx.setStatus(classified.summary, true);
        ctx.showToast(classified.summary, 'warn', 8500, {
          label: '重新选择文件夹',
          onClick: () => {
            void reauthorizeAndMountDir(dirPath);
          },
        });
      } else if (classified.kind === 'not_found') {
        ctx.setStatus(classified.summary, true);
        ctx.showToast(classified.summary, 'warn', 7000, {
          label: '选择其他文件夹',
          onClick: () => {
            void mountFolderDialog();
          },
        });
      } else {
        ctx.setStatus(`读取目录失败: ${classified.summary}`, true);
      }
      return false;
    }
  }

  function toggleRootDirExpanded() {
    ctx.rootDirExpanded.value = !ctx.rootDirExpanded.value;
  }

  function closeMountedDir() {
    ctx.mountedDir.value = '';
    ctx.workspaceEntries.value = [];
    for (const k of Object.keys(ctx.expandedFileDirs)) delete ctx.expandedFileDirs[k];
    for (const k of Object.keys(ctx.fileTreeChildren)) delete ctx.fileTreeChildren[k];
    localStorage.removeItem('pacergrip.mountedDir');
    ctx.setStatus('已关闭当前打开的文件夹');
  }

  function toggleShowRecentFiles() {
    ctx.showRecentFiles.value = !ctx.showRecentFiles.value;
    localStorage.setItem('pacer.showRecentFiles', ctx.showRecentFiles.value ? '1' : '0');
  }

  function removeRecentFile(targetPath: string) {
    const norm = targetPath.replace(/\\/g, '/').toLowerCase();
    ctx.recentFiles.value = ctx.recentFiles.value.filter(
      (p) => p.replace(/\\/g, '/').toLowerCase() !== norm,
    );
    localStorage.setItem('pacergrip.recentFiles', JSON.stringify(ctx.recentFiles.value));
  }

  function clearRecentFiles() {
    ctx.recentFiles.value = [];
    localStorage.setItem('pacergrip.recentFiles', '[]');
  }

  async function toggleFileDir(dirPath: string) {
    if (ctx.expandedFileDirs[dirPath]) {
      ctx.expandedFileDirs[dirPath] = false;
      return;
    }
    try {
      ctx.fileTreeChildren[dirPath] = await listWorkspaceFiles(dirPath);
      ctx.expandedFileDirs[dirPath] = true;
    } catch (err) {
      const classified = classifyFileAccessError(err, dirPath, 'dir');
      ctx.setStatus(`展开目录失败: ${classified.summary}`, true);
    }
  }

  async function refreshDirectoryInTree(dirPath: string) {
    const norm = normalizeFsPath(dirPath);
    if (!norm) return;
    if (pathsEqual(norm, ctx.mountedDir.value)) {
      await loadDirectory(norm);
      return;
    }
    try {
      ctx.fileTreeChildren[norm] = await listWorkspaceFiles(norm);
      ctx.expandedFileDirs[norm] = true;
      if (ctx.mountedDir.value && pathsEqual(getPathParentDir(norm), ctx.mountedDir.value)) {
        ctx.workspaceEntries.value = await listWorkspaceFiles(ctx.mountedDir.value);
        ctx.fileTreeChildren[ctx.mountedDir.value] = ctx.workspaceEntries.value;
      }
    } catch {
      if (ctx.mountedDir.value) {
        await loadDirectory(ctx.mountedDir.value);
      }
    }
  }

  function upsertProjectInList(updated: WorkspaceProject) {
    const idx = ctx.projects.value.findIndex((p) => p.id === updated.id);
    if (idx >= 0) {
      ctx.projects.value.splice(idx, 1, updated);
    } else {
      ctx.projects.value.push(updated);
    }
  }

  async function handleBindProjectFolder() {
    const proj = ctx.activeProject.value;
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
      ctx.openFilesPanel();
      ctx.setStatus(`已为项目「${updated.name}」绑定脚本文件夹: ${updated.rootDir ?? dir}`);
    } catch (err) {
      ctx.setStatus(`绑定项目脚本文件夹失败: ${String(err)}`, true);
    }
  }

  async function handleInitProjectScriptsDir() {
    const proj = ctx.activeProject.value;
    if (!proj) return;
    try {
      const updated = await ensureProjectScriptsDir(proj.id);
      upsertProjectInList(updated);
      if (updated.rootDir) {
        await loadDirectory(updated.rootDir);
      }
      ctx.openFilesPanel();
      ctx.setStatus(`已就绪项目「${updated.name}」默认脚本目录: ${updated.rootDir ?? ''}`);
    } catch (err) {
      ctx.setStatus(`初始化项目脚本目录失败: ${String(err)}`, true);
    }
  }

  async function handleUnbindProjectFolder() {
    const proj = ctx.activeProject.value;
    if (!proj) return;
    const previousRoot = proj.rootDir;
    try {
      const updated = await bindProjectRootDir(proj.id, null);
      upsertProjectInList(updated);
      if (previousRoot && pathsEqual(ctx.mountedDir.value, previousRoot)) {
        ctx.mountedDir.value = '';
        ctx.workspaceEntries.value = [];
        localStorage.removeItem('pacergrip.mountedDir');
      }
      ctx.setStatus(`已解除项目「${updated.name}」的脚本文件夹绑定（不会删除磁盘上的任何文件）`);
    } catch (err) {
      ctx.setStatus(`解除项目脚本目录绑定失败: ${String(err)}`, true);
    }
  }

  async function handleSwitchToProjectFolder() {
    const rootDir = ctx.activeProject.value?.rootDir;
    if (!rootDir) return;
    await loadDirectory(rootDir);
    ctx.openFilesPanel();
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
      ctx.redisWorkspaceMode.value = 'console';
      openFileDtoInTab(dto);
      ctx.setStatus(`已新建脚本文件: ${dto.name}`);
    } catch (err) {
      ctx.setStatus(`新建脚本文件失败: ${String(err)}`, true);
    }
  }

  async function handleCreateWorkspaceDir(payload: { parentDir: string; dirName: string }) {
    try {
      const entry = await createWorkspaceDir(payload.parentDir, payload.dirName);
      await refreshDirectoryInTree(payload.parentDir);
      ctx.fileTreeChildren[entry.path] = [];
      ctx.expandedFileDirs[entry.path] = true;
      ctx.setStatus(`已新建子文件夹: ${entry.name}`);
    } catch (err) {
      ctx.setStatus(`新建子文件夹失败: ${String(err)}`, true);
    }
  }

  async function handleRenameWorkspaceEntry(payload: { oldPath: string; newName: string }) {
    try {
      const renamed = await renameWorkspaceEntry(payload.oldPath, payload.newName);
      const oldNorm = normalizeFsPath(payload.oldPath);
      const newNorm = normalizeFsPath(renamed.path);

      for (const tab of ctx.tabs.value) {
        if (!tab.path) continue;
        const mapped = remapPathAfterRename(tab.path, oldNorm, newNorm);
        if (mapped) {
          tab.path = mapped;
          tab.title = getPathBaseName(mapped) || tab.title;
          tab.fileKind = inferScriptFileKind(tab.title);
        }
      }

      let recentChanged = false;
      ctx.recentFiles.value = ctx.recentFiles.value.map((rf) => {
        const mapped = remapPathAfterRename(rf, oldNorm, newNorm);
        if (mapped) {
          recentChanged = true;
          return mapped;
        }
        return rf;
      });
      if (recentChanged) {
        localStorage.setItem('pacergrip.recentFiles', JSON.stringify(ctx.recentFiles.value));
      }

      for (const key of Object.keys(ctx.expandedFileDirs)) {
        const mapped = remapPathAfterRename(key, oldNorm, newNorm);
        if (mapped && mapped !== key) {
          const wasOpen = ctx.expandedFileDirs[key];
          delete ctx.expandedFileDirs[key];
          ctx.expandedFileDirs[mapped] = wasOpen;
        }
      }

      await refreshDirectoryInTree(getPathParentDir(newNorm));
      ctx.setStatus(`已重命名为: ${renamed.name}`);
    } catch (err) {
      ctx.setStatus(`重命名失败: ${String(err)}`, true);
    }
  }

  async function handleDuplicateWorkspaceFile(sourcePath: string) {
    try {
      const dto = await duplicateWorkspaceFile(sourcePath);
      await refreshDirectoryInTree(getPathParentDir(dto.path));
      ctx.redisWorkspaceMode.value = 'console';
      openFileDtoInTab(dto);
      ctx.setStatus(`已复制脚本为: ${dto.name}`);
    } catch (err) {
      ctx.setStatus(`复制脚本失败: ${String(err)}`, true);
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

      const affectedTabs = ctx.tabs.value.filter(
        (tab) => tab.path && isPathEqualOrDescendant(tab.path, payload.targetPath),
      );
      for (const tab of affectedTabs) {
        if (tab.content === tab.savedContent && ctx.tabs.value.length > 1) {
          const idx = ctx.tabs.value.findIndex((x) => x.id === tab.id);
          if (idx >= 0) {
            ctx.tabs.value.splice(idx, 1);
            if (ctx.activeTabId.value === tab.id) {
              ctx.activeTabId.value = ctx.tabs.value[Math.max(0, idx - 1)]?.id ?? '';
            }
          }
        } else {
          tab.path = null;
        }
      }

      ctx.recentFiles.value = ctx.recentFiles.value.filter(
        (rf) => !isPathEqualOrDescendant(rf, payload.targetPath),
      );
      localStorage.setItem('pacergrip.recentFiles', JSON.stringify(ctx.recentFiles.value));

      for (const key of Object.keys(ctx.expandedFileDirs)) {
        if (isPathEqualOrDescendant(key, payload.targetPath)) {
          delete ctx.expandedFileDirs[key];
        }
      }
      for (const key of Object.keys(ctx.fileTreeChildren)) {
        if (isPathEqualOrDescendant(key, payload.targetPath)) {
          delete ctx.fileTreeChildren[key];
        }
      }

      await refreshDirectoryInTree(parentDir);
      ctx.setStatus(
        `已删除${payload.isDir ? '文件夹' : '脚本文件'}: ${getPathBaseName(payload.targetPath)}`,
      );
    } catch (err) {
      ctx.setStatus(`删除失败: ${String(err)}`, true);
    }
  }

  function collapseAllFileDirs() {
    for (const k of Object.keys(ctx.expandedFileDirs)) {
      ctx.expandedFileDirs[k] = false;
    }
  }

  async function locateFileInTreeByPath(filePath: string) {
    if (!filePath) {
      ctx.setStatus('当前标签页尚未保存到本地磁盘，无法定位位置', true);
      return;
    }
    ctx.openFilesPanel();
    ctx.rootDirExpanded.value = true;
    const normFile = filePath.replace(/\\/g, '/');
    const lastSlash = normFile.lastIndexOf('/');
    const parent = lastSlash > 0 ? normFile.slice(0, lastSlash) : normFile;
    const normRoot = ctx.mountedDir.value.replace(/\\/g, '/').replace(/\/+$/, '');

    if (!normRoot || !normFile.toLowerCase().startsWith(`${normRoot.toLowerCase()}/`)) {
      await loadDirectory(parent);
      await ctx.scrollFileExplorerToPath(normFile);
      ctx.setStatus(`已自动挂载并定位文件: ${normFile}`);
      return;
    }

    const rel = parent.slice(normRoot.length).replace(/^\/+/, '');
    const segments = rel ? rel.split('/').filter(Boolean) : [];
    let cursor = normRoot;
    let currentEntries = ctx.workspaceEntries.value;
    for (const seg of segments) {
      const matched = currentEntries.find(
        (entry) => entry.isDir && entry.name.toLowerCase() === seg.toLowerCase(),
      );
      cursor = matched ? matched.path : `${cursor}/${seg}`;
      try {
        const kids = await listWorkspaceFiles(cursor);
        ctx.fileTreeChildren[cursor] = kids;
        ctx.expandedFileDirs[cursor] = true;
        currentEntries = kids;
      } catch {
        break;
      }
    }
    await ctx.scrollFileExplorerToPath(normFile);
    ctx.setStatus(`已在文件树中定位: ${normFile}`);
  }

  async function locateActiveFileInTree() {
    await locateFileInTreeByPath(ctx.activeTab.value?.path ?? '');
  }

  async function handleRevealInExplorer(targetPath: string) {
    if (!targetPath) return;
    try {
      await revealInExplorer(targetPath);
    } catch (err) {
      if (
        isUnauthorizedFileError(err) &&
        isDemoHandbookPath(targetPath) &&
        ctx.workspaceInfo.value?.workspaceDir
      ) {
        try {
          const activeDemo = `${normalizeSlashPath(ctx.workspaceInfo.value.workspaceDir)}/示例查询手册.md`;
          await revealInExplorer(activeDemo);
          return;
        } catch {
          // fall through
        }
      }
      const classified = classifyFileAccessError(err, targetPath, 'reveal');
      ctx.setStatus(`打开系统位置失败: ${classified.summary}`, true);
    }
  }

  // ==================== Snippets ====================

  function insertSnippetIntoEditor(sql: string) {
    ctx.onConsoleTabActivated?.();
    if (ctx.editorCollapsed.value) {
      ctx.setEditorCollapsed(false);
    }
    if (!ctx.activeTab.value) {
      createNewConsoleTab(sql);
    } else {
      ctx.insertEditorText(`\n${sql}\n`);
    }
    ctx.setStatus('已插入 SQL 代码片段到编辑器');
  }

  function openNewSnippetForm() {
    const tab = ctx.activeTab.value;
    ctx.editingSnippetId.value = null;
    ctx.snippetDraftTitle.value = '';
    ctx.snippetDraftCategory.value = '自定义';
    ctx.snippetDraftSql.value = (tab?.cursor.selectedText.trim() || '').slice(0, 4000);
    ctx.showSnippetEditorForm.value = true;
  }

  function openEditSnippetForm(snip: SqlSnippet) {
    ctx.editingSnippetId.value = snip.id;
    ctx.snippetDraftTitle.value = snip.title;
    ctx.snippetDraftCategory.value = snip.category || '自定义';
    ctx.snippetDraftSql.value = snip.sql;
    ctx.showSnippetEditorForm.value = true;
  }

  function saveSnippetDraftForm() {
    const sql = ctx.snippetDraftSql.value.trim();
    if (!sql) {
      ctx.setStatus('请输入代码片段 SQL 内容', true);
      return;
    }
    const title =
      ctx.snippetDraftTitle.value.trim() ||
      sql.split('\n')[0].replace(/^--\s*/, '').slice(0, 32) ||
      '自定义 SQL 片段';
    const category = ctx.snippetDraftCategory.value.trim() || '自定义';
    if (ctx.editingSnippetId.value && ctx.editingSnippetId.value.startsWith('custom-')) {
      ctx.customSnippets.value = ctx.customSnippets.value.map((s) =>
        s.id === ctx.editingSnippetId.value ? { ...s, title, category, sql } : s,
      );
    } else {
      const entry: SqlSnippet = {
        id: `custom-${Date.now()}`,
        title,
        category,
        sql,
      };
      ctx.customSnippets.value = [entry, ...ctx.customSnippets.value].slice(0, 80);
    }
    localStorage.setItem('pacergrip.snippets', JSON.stringify(ctx.customSnippets.value));
    ctx.showSnippetEditorForm.value = false;
    ctx.editingSnippetId.value = null;
    ctx.setStatus(`已保存代码片段: ${title}`);
  }

  async function handleExportCustomSnippets() {
    if (ctx.customSnippets.value.length === 0) {
      ctx.setStatus('当前没有自定义代码片段可导出', true);
      return;
    }
    const payload = JSON.stringify(ctx.customSnippets.value, null, 2);
    if (isTauriRuntime()) {
      const path = await pickSaveFilePath('pacer_snippets.json');
      if (path) {
        await saveTextFile(path, payload, 'UTF-8', 'LF', false);
        ctx.setStatus(`已导出 ${ctx.customSnippets.value.length} 个代码片段 -> ${path}`);
        return;
      }
    }
    await ctx.copyText(payload);
  }

  async function handleImportCustomSnippets() {
    if (!isTauriRuntime()) return;
    const path = await pickTextFileToOpen();
    if (!path) return;
    try {
      const opened = await openTextFile(path);
      const parsed = JSON.parse(opened.content);
      if (!Array.isArray(parsed)) {
        ctx.setStatus('导入文件格式错误，应为代码片段 JSON 数组', true);
        return;
      }
      const existingIds = new Set(ctx.customSnippets.value.map((s) => s.id));
      let added = 0;
      const nextList = [...ctx.customSnippets.value];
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
      ctx.customSnippets.value = nextList.slice(0, 80);
      localStorage.setItem('pacergrip.snippets', JSON.stringify(ctx.customSnippets.value));
      ctx.setStatus(`已导入 ${added} 个自定义 SQL 代码片段`);
    } catch (err) {
      ctx.setStatus(`导入代码片段失败: ${String(err)}`, true);
    }
  }

  function saveCurrentAsSnippet() {
    const tab = ctx.activeTab.value;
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
    ctx.customSnippets.value = [entry, ...ctx.customSnippets.value].slice(0, 80);
    localStorage.setItem('pacergrip.snippets', JSON.stringify(ctx.customSnippets.value));
    ctx.setStatus(`已保存代码片段: ${title}`);
  }

  function removeCustomSnippet(id: string) {
    ctx.customSnippets.value = ctx.customSnippets.value.filter((s) => s.id !== id);
    localStorage.setItem('pacergrip.snippets', JSON.stringify(ctx.customSnippets.value));
  }

  return {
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
  };
}
