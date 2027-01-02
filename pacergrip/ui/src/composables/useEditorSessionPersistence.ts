import type { Ref } from 'vue';
import {
  createDemoMarkdownFile,
  isTauriRuntime,
  openTextFile,
  saveConsoleScratch,
  type ConnectionProfile,
} from '../api/ipc';
import { estimateUtf8Bytes } from '../utils/sqlTools';
import { isFileNotFoundError, isUnauthorizedFileError } from '../utils/sqlDocArchive';
import { isDemoHandbookPath } from '../utils/workspacePathRecovery';
import type { EditorCursorTelemetry } from '../components/CodeEditor.vue';

const SESSION_TABS_KEY = 'pacer.session.tabs.v1';

export interface SavedSessionTab {
  title: string;
  path: string | null;
  fileKind: string;
  content?: string;
  profileId: string;
  dbName: string;
  mdViewMode: 'source' | 'split' | 'preview';
  readOnly: boolean;
}

export interface SessionEditorTabLike {
  id: string;
  title: string;
  path: string | null;
  fileKind: string;
  content: string;
  savedContent: string;
  encoding: string;
  hasBom: boolean;
  lineEnding: 'LF' | 'CRLF';
  byteSize: number;
  readOnly: boolean;
  profileId: string;
  dbName: string;
  mdViewMode: 'source' | 'split' | 'preview';
  cursor: EditorCursorTelemetry;
}

export interface EditorSessionPersistenceDeps<TTab extends SessionEditorTabLike> {
  tabs: Ref<TTab[]>;
  activeTabId: Ref<string>;
  selectedProfileId: Ref<string>;
  selectedDbName: Ref<string>;
  connections: Ref<ConnectionProfile[]>;
  consoleScratchPaths: Record<string, string>;
  lastSavedScratchContent: Record<string, string>;
  getFileDbBinding: (filePath: string) => { profileId: string; dbName: string } | null;
  createEmptyCursor: (content: string) => EditorCursorTelemetry;
  replaceRecentFileEntry: (oldPath: string, newPath: string) => void;
  bumpConsoleCounter: () => number;
  resolveValidProfileId: (profileId?: string) => string;
  applyTabDatabaseBinding: (tab: TTab | null | undefined, silent?: boolean) => Promise<void>;
  showToast: (
    message: string,
    level?: 'info' | 'warn' | 'error',
    durationMs?: number,
    action?: { label: string; onClick: () => void },
  ) => void;
  reauthorizeAndOpenFile: (filePath: string) => Promise<void>;
}

export function useEditorSessionPersistence<TTab extends SessionEditorTabLike>(
  deps: EditorSessionPersistenceDeps<TTab>,
) {
  let sessionSaveTimer: number | null = null;

  function scheduleSaveSession() {
    if (sessionSaveTimer !== null) window.clearTimeout(sessionSaveTimer);
    sessionSaveTimer = window.setTimeout(() => {
      try {
        const payload = {
          activeIndex: deps.tabs.value.findIndex((t) => t.id === deps.activeTabId.value),
          selectedProfileId: deps.selectedProfileId.value,
          selectedDbName: deps.selectedDbName.value,
          tabs: deps.tabs.value.slice(0, 20).map(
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
        for (const tab of deps.tabs.value) {
          if (
            !tab.path &&
            tab.content.length <= 500_000 &&
            deps.lastSavedScratchContent[tab.id] !== tab.content
          ) {
            const snapshot = tab.content;
            void saveConsoleScratch(tab.title, snapshot)
              .then((savedPath) => {
                if (savedPath) {
                  deps.consoleScratchPaths[tab.id] = savedPath;
                  deps.lastSavedScratchContent[tab.id] = snapshot;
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
      if (saved.selectedProfileId) deps.selectedProfileId.value = saved.selectedProfileId;
      if (saved.selectedDbName) deps.selectedDbName.value = saved.selectedDbName;
      if (!Array.isArray(saved.tabs)) return;

      const baseTs = Date.now();
      const isDesktop = isTauriRuntime();
      const skippedUnauthorizedPaths: string[] = [];
      const restoredSlots: Array<TTab | null> = await Promise.all(
        saved.tabs.map(async (s, i): Promise<TTab | null> => {
          if (s.path && isDesktop) {
            try {
              const dto = await openTextFile(s.path);
              const fileBinding = deps.getFileDbBinding(dto.path);
              const fallbackProfId =
                s.profileId ||
                fileBinding?.profileId ||
                deps.selectedProfileId.value ||
                deps.connections.value[0]?.id ||
                '';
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
                mdViewMode: dto.fileKind === 'markdown' ? s.mdViewMode || 'preview' : 'source',
                cursor: deps.createEmptyCursor(dto.content),
              } as TTab;
            } catch (restoreErr) {
              if (
                (isUnauthorizedFileError(restoreErr) || isFileNotFoundError(restoreErr)) &&
                isDemoHandbookPath(s.path)
              ) {
                try {
                  const healed = await createDemoMarkdownFile();
                  deps.replaceRecentFileEntry(s.path, healed.path);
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
                    profileId:
                      s.profileId ||
                      deps.selectedProfileId.value ||
                      deps.connections.value[0]?.id ||
                      '',
                    dbName: s.dbName || '',
                    mdViewMode: s.mdViewMode || 'preview',
                    cursor: deps.createEmptyCursor(healed.content),
                  } as TTab;
                } catch {
                  return null;
                }
              }
              if (isUnauthorizedFileError(restoreErr)) {
                skippedUnauthorizedPaths.push(s.path);
              }
              return null;
            }
          }
          if (!s.path) {
            const content = s.content ?? '';
            const restoredSeq = deps.bumpConsoleCounter();
            return {
              id: `restored-console-${baseTs}-${i}`,
              title: s.title || `console_${restoredSeq}.sql`,
              path: null,
              fileKind: s.fileKind || 'sql',
              content,
              savedContent: content,
              encoding: 'UTF-8',
              hasBom: false,
              lineEnding: 'LF',
              byteSize: estimateUtf8Bytes(content),
              readOnly: Boolean(s.readOnly),
              profileId: deps.resolveValidProfileId(s.profileId),
              dbName:
                s.profileId && deps.connections.value.some((c) => c.id === s.profileId)
                  ? s.dbName || ''
                  : '',
              mdViewMode: 'source',
              cursor: deps.createEmptyCursor(content),
            } as TTab;
          }
          return null;
        }),
      );
      const restored: TTab[] = restoredSlots.filter((item): item is TTab => item !== null);
      if (saved.tabs.length === 0) {
        deps.tabs.value = [];
        deps.activeTabId.value = '';
      } else if (restored.length > 0) {
        deps.tabs.value = restored;
        const idx = Math.max(0, Math.min(saved.activeIndex ?? 0, restored.length - 1));
        deps.activeTabId.value = restored[idx].id;
        void deps.applyTabDatabaseBinding(restored[idx], false);
      }
      if (skippedUnauthorizedPaths.length > 0) {
        const firstPath = skippedUnauthorizedPaths[0];
        deps.showToast(
          `上次会话中有 ${skippedUnauthorizedPaths.length} 个工作区外文件需重新授权后才能恢复`,
          'info',
          7500,
          {
            label: '重新选择打开',
            onClick: () => {
              void deps.reauthorizeAndOpenFile(firstPath);
            },
          },
        );
      }
    } catch {
      // non-fatal
    }
  }

  function clearSessionSaveTimer() {
    if (sessionSaveTimer !== null) {
      window.clearTimeout(sessionSaveTimer);
      sessionSaveTimer = null;
    }
  }

  return {
    scheduleSaveSession,
    restoreEditorSession,
    clearSessionSaveTimer,
  };
}
