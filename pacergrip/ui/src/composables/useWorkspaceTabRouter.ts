import { computed, ref } from 'vue';
import { openDetachedEditorWindow } from '../api/ipc';
import {
  STUDIO_TAB_CATALOG,
  buildDetachedToolQuery,
  buildStudioTabTitle,
  createDockedTabState,
  parseDetachedToolQuery,
  reduceDockedTabsOnClose,
  reduceDockedTabsOnOpen,
  type BottomDockToolKind,
  type DetachedToolSnapshot,
  type DockedStudioKind,
  type DockedWorkspaceTab,
  type StudioCatalogEntry,
  type StudioTabOpenRequest,
} from '../utils/workspaceTabRouterTools';

export {
  STUDIO_TAB_CATALOG,
  buildDetachedToolQuery,
  buildStudioTabTitle,
  createDockedTabState,
  parseDetachedToolQuery,
  reduceDockedTabsOnClose,
  reduceDockedTabsOnOpen,
  type BottomDockToolKind,
  type DetachedToolSnapshot,
  type DockedStudioKind,
  type DockedWorkspaceTab,
  type StudioCatalogEntry,
  type StudioTabOpenRequest,
};

const DOCK_PREF_KEY = 'pacer.workspace.studioDockMode.v1';
const DETACHED_TOOL_STORAGE_PREFIX = 'pacer.detachedTool.';

export async function openDetachedToolWindow(
  tabOrReq: DockedWorkspaceTab | StudioTabOpenRequest,
): Promise<boolean> {
  const snapshot: DetachedToolSnapshot = {
    kind: tabOrReq.kind,
    title: buildStudioTabTitle(tabOrReq),
    profileId: tabOrReq.profileId ?? '',
    dbName: tabOrReq.dbName ?? '',
    sql: tabOrReq.sql,
    mppTab: tabOrReq.mppTab,
    vectorTab: tabOrReq.vectorTab,
    workspacePath: tabOrReq.workspacePath,
    activeFilePath: tabOrReq.activeFilePath,
    createdAt: Date.now(),
  };
  const key = `${snapshot.kind}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  try {
    globalThis.localStorage?.setItem(
      `${DETACHED_TOOL_STORAGE_PREFIX}${key}`,
      JSON.stringify(snapshot),
    );
  } catch {
    // Non-fatal in private browsing or restricted storage
  }
  const safeLabel = `pacer-tool-${key}`.replace(/[^a-zA-Z0-9_-]/g, '-').slice(0, 48);
  const queryString = buildDetachedToolQuery(snapshot, key);
  return openDetachedEditorWindow(safeLabel, `Pacer — ${snapshot.title}`, queryString);
}

export function readDetachedToolSnapshot(storageKey: string): DetachedToolSnapshot | null {
  try {
    const raw = globalThis.localStorage?.getItem(`${DETACHED_TOOL_STORAGE_PREFIX}${storageKey}`);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as DetachedToolSnapshot;
    if (
      !parsed ||
      !parsed.kind ||
      !Object.prototype.hasOwnProperty.call(STUDIO_TAB_CATALOG, parsed.kind)
    ) {
      return null;
    }
    return parsed;
  } catch {
    return null;
  }
}

export function useWorkspaceTabRouter() {
  const dockedTabs = ref<DockedWorkspaceTab[]>([]);
  const activeDockedTabId = ref<string | null>(null);
  const bottomDockTool = ref<BottomDockToolKind>('results');
  const bottomDockCollapsed = ref<boolean>(false);
  let tabSeq = 0;

  const initialMode = (() => {
    try {
      return globalThis.localStorage?.getItem(DOCK_PREF_KEY) === 'floating' ? 'floating' : 'docked';
    } catch {
      return 'docked';
    }
  })();
  const presentationMode = ref<'docked' | 'floating'>(initialMode);

  const activeDockedTab = computed<DockedWorkspaceTab | null>(() => {
    if (!activeDockedTabId.value) return null;
    return dockedTabs.value.find((t) => t.id === activeDockedTabId.value) ?? null;
  });

  function setPresentationMode(mode: 'docked' | 'floating') {
    presentationMode.value = mode;
    try {
      globalThis.localStorage?.setItem(DOCK_PREF_KEY, mode);
    } catch {
      // ignore
    }
  }

  function togglePresentationMode(): 'docked' | 'floating' {
    const next = presentationMode.value === 'docked' ? 'floating' : 'docked';
    setPresentationMode(next);
    return next;
  }

  function openStudioTab(req: StudioTabOpenRequest): DockedWorkspaceTab {
    tabSeq += 1;
    const result = reduceDockedTabsOnOpen(dockedTabs.value, req, Date.now(), tabSeq);
    dockedTabs.value = result.tabs;
    activeDockedTabId.value = result.activeTab.id;
    return result.activeTab;
  }

  function selectStudioTab(tabId: string) {
    if (dockedTabs.value.some((t) => t.id === tabId)) {
      activeDockedTabId.value = tabId;
    }
  }

  function activateSqlConsole() {
    activeDockedTabId.value = null;
  }

  function closeStudioTab(tabId: string) {
    const result = reduceDockedTabsOnClose(dockedTabs.value, activeDockedTabId.value, tabId);
    dockedTabs.value = result.tabs;
    activeDockedTabId.value = result.nextActiveTabId;
  }

  function togglePinStudioTab(tabId: string) {
    const target = dockedTabs.value.find((t) => t.id === tabId);
    if (target) {
      target.pinned = !target.pinned;
    }
  }

  function closeAllUnpinnedStudioTabs() {
    const kept = dockedTabs.value.filter((t) => t.pinned);
    dockedTabs.value = kept;
    if (activeDockedTabId.value && !kept.some((t) => t.id === activeDockedTabId.value)) {
      activeDockedTabId.value = kept[0]?.id ?? null;
    }
  }

  function selectBottomDockTool(tool: BottomDockToolKind) {
    if (bottomDockTool.value === tool && !bottomDockCollapsed.value) {
      return;
    }
    bottomDockTool.value = tool;
    bottomDockCollapsed.value = false;
  }

  function toggleBottomDockCollapsed() {
    bottomDockCollapsed.value = !bottomDockCollapsed.value;
  }

  function hydrateDetachedToolFromQuery(search: string): DockedWorkspaceTab | null {
    const parsed = parseDetachedToolQuery(search);
    if (!parsed) return null;
    const snap = readDetachedToolSnapshot(parsed.storageKey);
    if (!snap) {
      if (!parsed.kind) return null;
      return openStudioTab({ kind: parsed.kind, forceNew: true });
    }
    return openStudioTab({
      kind: snap.kind,
      title: snap.title,
      profileId: snap.profileId,
      dbName: snap.dbName,
      sql: snap.sql,
      mppTab: snap.mppTab,
      vectorTab: snap.vectorTab,
      workspacePath: snap.workspacePath,
      activeFilePath: snap.activeFilePath,
      forceNew: true,
    });
  }

  return {
    dockedTabs,
    activeDockedTabId,
    activeDockedTab,
    presentationMode,
    bottomDockTool,
    bottomDockCollapsed,
    setPresentationMode,
    togglePresentationMode,
    openStudioTab,
    selectStudioTab,
    activateSqlConsole,
    closeStudioTab,
    togglePinStudioTab,
    closeAllUnpinnedStudioTabs,
    selectBottomDockTool,
    toggleBottomDockCollapsed,
    hydrateDetachedToolFromQuery,
  };
}
