import { computed, type ComputedRef, type Ref } from 'vue';
import {
  deleteHistoryEntry,
  isTauriRuntime,
  listQueryHistory,
  openTextFile,
  saveTextFile,
  toggleHistoryPin,
  type ConnectionProfile,
  type QueryHistoryEntry,
  type WorkspaceFileEntry,
  type WorkspaceProject,
} from '../api/ipc';
import {
  convertSelectionToSqlIn,
  escapeSqlAsCodeString,
  minifySqlText,
  splitRedisCommands,
  transformSqlTextCase,
} from '../utils/sqlTools';
import {
  detectDocFormat,
  extractFileName,
  formatNowTimestamp,
  formatSqlDocEntry,
  isFileNotFoundError,
  isUnauthorizedFileError,
  mergeDocContent,
} from '../utils/sqlDocArchive';
import type {
  SqlDocCandidate,
  SqlToDocContext,
  SqlToDocSubmitPayload,
} from '../components/SqlToDocModal.vue';
import type { ResultTabItem } from '../components/ResultGrid.vue';

export interface ArchiveEditorTabLike {
  id: string;
  title: string;
  path: string | null;
  content: string;
  savedContent: string;
  encoding: string;
  hasBom: boolean;
  lineEnding: 'LF' | 'CRLF';
  byteSize: number;
  readOnly: boolean;
  dbName: string;
  cursor: {
    selectedText: string;
    activeStatement?: { from: number; to: number } | null;
  };
}

export interface SqlArchiveAndHistoryDeps<TTab extends ArchiveEditorTabLike> {
  tabs: Ref<TTab[]>;
  activeTab: ComputedRef<TTab | null>;
  activeTabId: Ref<string>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  activeProjectId: Ref<string>;
  projects: Ref<WorkspaceProject[]>;
  connections: Ref<ConnectionProfile[]>;
  selectedDbName: Ref<string>;
  editorCollapsed: Ref<boolean>;
  editorRef: Ref<{ replaceSelection: (text: string) => void } | null>;
  resultGridRef: Ref<{ pruneTabState: (ids: string[]) => void } | null>;
  resultTabs: Ref<ResultTabItem[]>;
  activeResultTabId: Ref<string>;
  historyEntries: Ref<QueryHistoryEntry[]>;
  workspaceEntries: Ref<WorkspaceFileEntry[]>;
  fileTreeChildren: Record<string, WorkspaceFileEntry[]>;
  mountedDir: Ref<string | null>;
  recentArchiveDocs: Ref<string[]>;
  sqlToDocVisible: Ref<boolean>;
  sqlToDocContext: Ref<SqlToDocContext | null>;
  sqlToDocSaving: Ref<boolean>;
  sqlToDocError: Ref<string | null>;
  sqlToDocNeedsReauth: Ref<boolean>;
  updateTabContent: (content: string) => void;
  setEditorCollapsed: (collapsed: boolean) => void;
  setStatus: (msg: string, isError?: boolean) => void;
  copyText: (text: string) => Promise<void>;
  createNewConsoleTab: (initialSql?: string, profileId?: string, dbName?: string) => void;
  isRedisProfile: (prof?: ConnectionProfile | null) => boolean;
  runStatementsWithGuard: (
    stmts: string[],
    title: string,
    profile: ConnectionProfile,
    dbName: string,
  ) => Promise<void>;
  openLocalFileByPath: (filePath: string) => Promise<unknown>;
  recordRecentFile: (filePath: string) => void;
  loadDirectory: (dirPath: string) => Promise<unknown>;
}

const ARCHIVE_DOC_EXT_RE = /\.(md|markdown|mdx|sql|ddl|dml|psql|txt)$/i;

export function useSqlArchiveAndHistory<TTab extends ArchiveEditorTabLike>(
  deps: SqlArchiveAndHistoryDeps<TTab>,
) {
  function handleConvertSelectionToIn() {
    const tab = deps.activeTab.value;
    if (!tab || tab.readOnly) return;
    const sel = tab.cursor.selectedText;
    if (!sel.trim()) {
      deps.setStatus('请先选中多行/逗号分隔的列表文本（如 1001, 1002）', true);
      return;
    }
    const inClause = convertSelectionToSqlIn(sel);
    deps.editorRef.value?.replaceSelection(inClause);
    deps.setStatus(
      `已将选区转换为 SQL IN 条件: ${inClause.slice(0, 60)}${inClause.length > 60 ? '...' : ''}`,
    );
  }

  function handleTransformSqlCase(mode: 'upper' | 'lower') {
    const tab = deps.activeTab.value;
    if (!tab || tab.readOnly) return;
    const sel = tab.cursor.selectedText;
    if (sel.trim()) {
      deps.editorRef.value?.replaceSelection(transformSqlTextCase(sel, mode));
      deps.setStatus(`已将选中 SQL 转为${mode === 'upper' ? '大写' : '小写'}`);
    } else {
      deps.updateTabContent(transformSqlTextCase(tab.content, mode));
      deps.setStatus(`已将全文 SQL 转为${mode === 'upper' ? '大写' : '小写'}`);
    }
  }

  function handleMinifyActiveSql() {
    const tab = deps.activeTab.value;
    if (!tab || tab.readOnly) return;
    const sel = tab.cursor.selectedText;
    if (sel.trim()) {
      deps.editorRef.value?.replaceSelection(minifySqlText(sel));
      deps.setStatus('已将选中 SQL 压缩为单行');
    } else {
      deps.updateTabContent(minifySqlText(tab.content));
      deps.setStatus('已将当前控制台 SQL 压缩为单行');
    }
  }

  async function handleCopySqlAsCode(style: 'java' | 'json') {
    const tab = deps.activeTab.value;
    if (!tab) return;
    const source = tab.cursor.selectedText.trim() || tab.content.trim();
    if (!source) {
      deps.setStatus('当前编辑器为空，无内容可复制', true);
      return;
    }
    const code = escapeSqlAsCodeString(source, style);
    await deps.copyText(code);
    deps.setStatus(`已复制为 ${style === 'java' ? 'Java StringConcat' : 'JSON String'} 格式`);
  }

  async function refreshHistory() {
    if (!isTauriRuntime()) return;
    try {
      deps.historyEntries.value = await listQueryHistory();
    } catch {
      // non-fatal
    }
  }

  function mergeResultTabsWithPins(incoming: ResultTabItem[]): ResultTabItem[] {
    const pinnedExisting = deps.resultTabs.value.filter((r) => r.pinned).slice(0, 12);
    const unpinnedExisting = deps.resultTabs.value.filter((r) => !r.pinned);
    const maxTotal = 16;
    return [...pinnedExisting, ...incoming, ...unpinnedExisting].slice(
      0,
      Math.max(maxTotal, pinnedExisting.length + incoming.length),
    );
  }

  function togglePinResultTab(id: string) {
    const target = deps.resultTabs.value.find((r) => r.id === id);
    if (target) {
      target.pinned = !target.pinned;
    }
  }

  function closeOtherResultTabs(keepId: string) {
    deps.resultTabs.value = deps.resultTabs.value.filter((r) => r.id === keepId || r.pinned);
    deps.resultGridRef.value?.pruneTabState(deps.resultTabs.value.map((r) => r.id));
    if (!deps.resultTabs.value.some((r) => r.id === deps.activeResultTabId.value)) {
      deps.activeResultTabId.value = keepId;
    }
  }

  function closeResultTab(id: string) {
    deps.resultTabs.value = deps.resultTabs.value.filter((r) => r.id !== id);
    deps.resultGridRef.value?.pruneTabState(deps.resultTabs.value.map((r) => r.id));
    if (deps.activeResultTabId.value === id) {
      deps.activeResultTabId.value = deps.resultTabs.value[0]?.id ?? '';
    }
  }

  function loadHistorySqlIntoEditor(entry: QueryHistoryEntry) {
    deps.createNewConsoleTab(entry.sql, entry.profileId, entry.database ?? '');
    deps.setStatus(`已从执行历史载入 SQL (${entry.profileName})`);
  }

  async function handleToggleHistoryPin(entry: QueryHistoryEntry) {
    try {
      const next = await toggleHistoryPin(entry.id);
      deps.historyEntries.value = deps.historyEntries.value.map((item) =>
        item.id === entry.id ? { ...item, pinned: next } : item,
      );
      void refreshHistory();
      deps.setStatus(next ? '已置顶收藏该历史记录' : '已取消历史记录置顶');
    } catch (err) {
      deps.setStatus(`更新历史收藏状态失败: ${String(err)}`, true);
    }
  }

  async function handleDeleteHistoryEntry(entry: QueryHistoryEntry) {
    try {
      await deleteHistoryEntry(entry.id);
      deps.historyEntries.value = deps.historyEntries.value.filter((h) => h.id !== entry.id);
      deps.setStatus('已删除该条查询历史记录');
    } catch (err) {
      deps.setStatus(`删除查询历史失败: ${String(err)}`, true);
    }
  }

  async function handleRerunHistorySql(entry: QueryHistoryEntry) {
    const prof = deps.connections.value.find((c) => c.id === entry.profileId);
    if (!prof) {
      loadHistorySqlIntoEditor(entry);
      deps.setStatus('原数据源已不存在，已将 SQL 载入新控制台', true);
      return;
    }
    const stmts = deps.isRedisProfile(prof) ? splitRedisCommands(entry.sql) : [entry.sql];
    await deps.runStatementsWithGuard(stmts, `重放历史 (${entry.profileName})`, prof, entry.database ?? '');
  }

  const openDocCandidates = computed<SqlDocCandidate[]>(() =>
    deps.tabs.value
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
    for (const e of deps.workspaceEntries.value) pushEntry(e);
    for (const kids of Object.values(deps.fileTreeChildren)) {
      for (const e of kids) pushEntry(e);
    }
    return list;
  });

  function recordArchiveDocTarget(path: string) {
    const norm = path.replace(/\\/g, '/');
    deps.recentArchiveDocs.value = [
      norm,
      ...deps.recentArchiveDocs.value.filter((p) => p !== norm),
    ].slice(0, 10);
    localStorage.setItem('pacergrip.sqlArchiveTargets', JSON.stringify(deps.recentArchiveDocs.value));
  }

  function openSqlToDocModal(ctx: SqlToDocContext) {
    deps.sqlToDocContext.value = ctx;
    deps.sqlToDocError.value = null;
    deps.sqlToDocNeedsReauth.value = false;
    deps.sqlToDocVisible.value = true;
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
    const tab = deps.activeTab.value;
    if (!tab) return;
    let sql = tab.cursor.selectedText.trim();
    if (!sql && tab.cursor.activeStatement) {
      sql = tab.content.slice(tab.cursor.activeStatement.from, tab.cursor.activeStatement.to).trim();
    }
    if (!sql) {
      sql = tab.content.trim();
    }
    if (!sql) {
      deps.setStatus('当前编辑器没有可归档的 SQL 内容', true);
      return;
    }
    const prof = deps.activeProfile.value;
    const proj = deps.projects.value.find((p) => p.id === (prof?.projectId || deps.activeProjectId.value));
    openSqlToDocModal({
      sql,
      projectName: proj?.name,
      profileName: prof?.name,
      database: tab.dbName || deps.selectedDbName.value || undefined,
      timestamp: formatNowTimestamp(),
    });
  }

  async function handleConfirmArchiveSqlToDoc(payload: SqlToDocSubmitPayload) {
    const targetPath = payload.targetPath.trim();
    if (!targetPath) return;

    deps.sqlToDocSaving.value = true;
    deps.sqlToDocError.value = null;
    deps.sqlToDocNeedsReauth.value = false;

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
      const openTab = deps.tabs.value.find(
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
          if (deps.editorCollapsed.value) deps.setEditorCollapsed(false);
          deps.activeTabId.value = openTab.id;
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
            deps.sqlToDocError.value =
              '该路径尚未在当前工作区授权，请点击「重新选择文件授权」确认一次，后续将自动记住授权。';
            deps.sqlToDocNeedsReauth.value = true;
            return;
          }
          if (!isFileNotFoundError(readErr)) {
            throw readErr;
          }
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
          if (deps.editorCollapsed.value) deps.setEditorCollapsed(false);
          await deps.openLocalFileByPath(finalPath);
        }
      }

      recordArchiveDocTarget(finalPath);
      deps.recordRecentFile(finalPath);
      if (deps.mountedDir.value) {
        await deps.loadDirectory(deps.mountedDir.value);
      }
      deps.sqlToDocVisible.value = false;
      deps.setStatus(`已将 SQL 添加到文档: ${extractFileName(finalPath)}`);
    } catch (err) {
      if (isUnauthorizedFileError(err)) {
        deps.sqlToDocError.value =
          '该文档尚未在当前工作区授权，请点击「重新选择文件授权」确认一次，后续将自动记住授权。';
        deps.sqlToDocNeedsReauth.value = true;
      } else {
        deps.sqlToDocError.value = `写入文档失败: ${String(err)}`;
      }
    } finally {
      deps.sqlToDocSaving.value = false;
    }
  }

  return {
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
    recordArchiveDocTarget,
    openSqlToDocModal,
    handleArchiveHistorySql,
    handleArchiveEditorSql,
    handleConfirmArchiveSqlToDoc,
  };
}
