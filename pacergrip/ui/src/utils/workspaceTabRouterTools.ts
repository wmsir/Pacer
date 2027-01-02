// Pure TypeScript docked workspace tab router helpers & secondary-monitor tear-off query codecs.
// Zero Vue/DOM/IPC imports so Node native unit tests can import directly.

export type DockedStudioKind =
  | 'er-diagram'
  | 'sql-notebook'
  | 'vector-graph-studio'
  | 'mpp-lake-stream'
  | 'schema-diff'
  | 'workspace-git';

export type BottomDockToolKind = 'results' | 'output' | 'git' | 'monitor' | 'lineage';

export type DockedMppSubTab = 'mpp' | 'cloud' | 'es' | 'stream';
export type DockedVectorSubTab = 'vector' | 'graph' | 'clickhouse' | 'lineage';

export interface DockedWorkspaceTab {
  id: string;
  kind: DockedStudioKind;
  title: string;
  badge: string;
  profileId: string;
  dbName: string;
  sql?: string;
  mppTab?: DockedMppSubTab;
  vectorTab?: DockedVectorSubTab;
  workspacePath?: string;
  activeFilePath?: string | null;
  pinned?: boolean;
  openedAt: number;
}

export interface StudioTabOpenRequest {
  kind: DockedStudioKind;
  title?: string;
  profileId?: string;
  dbName?: string;
  sql?: string;
  mppTab?: DockedMppSubTab;
  vectorTab?: DockedVectorSubTab;
  workspacePath?: string;
  activeFilePath?: string | null;
  forceNew?: boolean;
}

export interface DetachedToolSnapshot {
  kind: DockedStudioKind;
  title: string;
  profileId: string;
  dbName: string;
  sql?: string;
  mppTab?: DockedMppSubTab;
  vectorTab?: DockedVectorSubTab;
  workspacePath?: string;
  activeFilePath?: string | null;
  createdAt: number;
}

export interface StudioCatalogEntry {
  kind: DockedStudioKind;
  defaultTitle: string;
  shortLabel: string;
  badge: string;
  icon: string;
}

export const STUDIO_TAB_CATALOG: Readonly<Record<DockedStudioKind, StudioCatalogEntry>> = {
  'er-diagram': {
    kind: 'er-diagram',
    defaultTitle: 'ER 实体关系建模',
    shortLabel: 'ER 图',
    badge: 'ERD',
    icon: 'structure',
  },
  'sql-notebook': {
    kind: 'sql-notebook',
    defaultTitle: '交互式 SQL 笔记本',
    shortLabel: 'SQL 笔记本',
    badge: 'Notebook',
    icon: 'file-md',
  },
  'vector-graph-studio': {
    kind: 'vector-graph-studio',
    defaultTitle: '向量 / 图库 / 列式与血缘工作台',
    shortLabel: '向量与血缘',
    badge: 'Vector/Graph',
    icon: 'sparkle',
  },
  'mpp-lake-stream': {
    kind: 'mpp-lake-stream',
    defaultTitle: 'MPP / 云数仓与流式工作台',
    shortLabel: 'MPP/湖仓',
    badge: 'Lake/MPP',
    icon: 'database',
  },
  'schema-diff': {
    kind: 'schema-diff',
    defaultTitle: '整库结构对比与同步',
    shortLabel: '结构对比',
    badge: 'Diff',
    icon: 'split',
  },
  'workspace-git': {
    kind: 'workspace-git',
    defaultTitle: '工作区 Git 版本控制',
    shortLabel: 'Git 面板',
    badge: 'Git',
    icon: 'history',
  },
};

export function buildStudioTabTitle(req: StudioTabOpenRequest): string {
  if (req.title && req.title.trim()) return req.title.trim();
  const meta = STUDIO_TAB_CATALOG[req.kind];
  if (req.kind === 'er-diagram' && req.dbName) {
    return `ER 图 · ${req.dbName}`;
  }
  if (req.kind === 'schema-diff' && req.dbName) {
    return `结构对比 · ${req.dbName}`;
  }
  if (req.kind === 'vector-graph-studio') {
    const subMap: Record<DockedVectorSubTab, string> = {
      vector: '向量检索与 PCA',
      graph: '图库拓扑画布',
      clickhouse: 'ClickHouse 观测',
      lineage: '字段血缘影响',
    };
    return req.vectorTab ? subMap[req.vectorTab] : meta.defaultTitle;
  }
  if (req.kind === 'mpp-lake-stream' && req.mppTab) {
    const subMap: Record<DockedMppSubTab, string> = {
      mpp: 'Doris / StarRocks',
      cloud: '云数仓 SQL',
      es: 'ES 深度检索',
      stream: 'Kafka / 时序',
    };
    return `湖仓 · ${subMap[req.mppTab]}`;
  }
  return meta.defaultTitle;
}

export function createDockedTabState(
  req: StudioTabOpenRequest,
  nowMs = Date.now(),
  seq = 1,
): DockedWorkspaceTab {
  const meta = STUDIO_TAB_CATALOG[req.kind];
  return {
    id: `studio-${req.kind}-${nowMs.toString(36)}-${seq}`,
    kind: req.kind,
    title: buildStudioTabTitle(req),
    badge: meta.badge,
    profileId: req.profileId ?? '',
    dbName: req.dbName ?? '',
    sql: req.sql,
    mppTab: req.mppTab ?? 'mpp',
    vectorTab: req.vectorTab ?? 'vector',
    workspacePath: req.workspacePath ?? '',
    activeFilePath: req.activeFilePath ?? null,
    pinned: false,
    openedAt: nowMs,
  };
}

export function buildDetachedToolQuery(
  snapshot: DetachedToolSnapshot,
  storageKey: string,
): string {
  const params = new URLSearchParams();
  params.set('detachedTool', storageKey);
  params.set('kind', snapshot.kind);
  return params.toString();
}

export function parseDetachedToolQuery(
  search: string,
): { storageKey: string; kind: DockedStudioKind | null } | null {
  const params = new URLSearchParams(search || '');
  const storageKey = params.get('detachedTool');
  if (!storageKey) return null;
  const rawKind = params.get('kind') as DockedStudioKind | null;
  const validKind =
    rawKind && Object.prototype.hasOwnProperty.call(STUDIO_TAB_CATALOG, rawKind)
      ? rawKind
      : null;
  return { storageKey, kind: validKind };
}

export function reduceDockedTabsOnOpen(
  currentTabs: DockedWorkspaceTab[],
  req: StudioTabOpenRequest,
  nowMs = Date.now(),
  seq = 1,
): { tabs: DockedWorkspaceTab[]; activeTab: DockedWorkspaceTab; reused: boolean } {
  if (!req.forceNew) {
    const idx = currentTabs.findIndex(
      (t) =>
        t.kind === req.kind &&
        (req.kind === 'workspace-git' ||
          ((t.profileId || '') === (req.profileId || '') &&
            (t.dbName || '') === (req.dbName || ''))),
    );
    if (idx !== -1) {
      const existing = currentTabs[idx];
      const nextMpp = req.mppTab ?? existing.mppTab;
      const nextVector = req.vectorTab ?? existing.vectorTab;
      const updated: DockedWorkspaceTab = {
        ...existing,
        sql: req.sql !== undefined ? req.sql : existing.sql,
        mppTab: nextMpp,
        vectorTab: nextVector,
        workspacePath: req.workspacePath !== undefined ? req.workspacePath : existing.workspacePath,
        activeFilePath:
          req.activeFilePath !== undefined ? req.activeFilePath : existing.activeFilePath,
        title: buildStudioTabTitle({
          ...req,
          profileId: existing.profileId,
          dbName: existing.dbName,
          mppTab: nextMpp,
          vectorTab: nextVector,
        }),
      };
      const nextTabs = [...currentTabs];
      nextTabs[idx] = updated;
      return { tabs: nextTabs, activeTab: updated, reused: true };
    }
  }
  const created = createDockedTabState(req, nowMs, seq);
  return { tabs: [...currentTabs, created], activeTab: created, reused: false };
}

export function reduceDockedTabsOnClose(
  currentTabs: DockedWorkspaceTab[],
  activeTabId: string | null,
  closeTabId: string,
): { tabs: DockedWorkspaceTab[]; nextActiveTabId: string | null } {
  const idx = currentTabs.findIndex((t) => t.id === closeTabId);
  if (idx === -1) return { tabs: currentTabs, nextActiveTabId: activeTabId };
  const nextTabs = currentTabs.filter((t) => t.id !== closeTabId);
  if (activeTabId !== closeTabId) {
    return { tabs: nextTabs, nextActiveTabId: activeTabId };
  }
  const fallback = nextTabs[idx] ?? nextTabs[idx - 1] ?? null;
  return { tabs: nextTabs, nextActiveTabId: fallback ? fallback.id : null };
}
