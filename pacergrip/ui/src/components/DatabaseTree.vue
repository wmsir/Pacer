<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue';
import { useI18n } from '../i18n';
import {
  getLocalDriverBadgeInfo,
  isHybridServerProxyProfile,
  isNativeRuntime,
  isPacerManagedProfile,
  isServerProxiedProfile,
  listDbObjectsExtra,
  listRoutines,
  normalizeLocalDbType,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type DbExtraObjectsDto,
  type ForeignKeyMeta,
  type IndexMeta,
  type RoutineMeta,
  type TableMeta,
  type WorkspaceProject,
} from '../api/ipc';
import { buildRedisNamespaceTree, type RedisNamespaceNode } from '../utils/commercialTools';
import { isViewTableType } from '../utils/sqlTools';
import {
  buildDbObjectDragPayload,
  buildRoutineCallTemplate,
  formatApproxRowCount,
  resolveProfileColorTag,
} from '../utils/erdForwardDdl';
import {
  TREE_OBJECT_COLOR_PRESETS,
  groupTablesByPrefix,
  loadTreeObjectColors,
  resolveTreeObjectColor,
  saveTreeObjectColor,
  scoreSpeedSearchCandidate,
  type TablePrefixGroupNode,
  type TreeObjectColorPreset,
} from '../utils/datagripWorkbenchTools';
import {
  groupProfilesByFolderPath,
  loadConnectionColorRibbonMap,
  loadConnectionFolderMap,
  resolveEnvRibbonColor,
  type ConnectionFolderNode,
} from '../utils/zenithStudioTools';
import IdeIcon from './IdeIcon.vue';
import ActionMenu, { type ActionMenuEntry } from './ActionMenu.vue';

type DbExtraObjectsExtended = DbExtraObjectsDto & {
  materializedViews?: Array<{ name: string; definition?: string | null; comment?: string | null }>;
  synonyms?: Array<{ name: string; targetObject?: string | null; targetSchema?: string | null }>;
};

export interface ConnectionHealthInfo {
  status: 'ok' | 'error' | 'testing';
  message?: string;
  latencyMs?: number;
  checkedAt?: string;
}

export interface FavoriteTableEntry {
  profileId: string;
  dbName: string;
  tableName: string;
  isRedis?: boolean;
}

const props = defineProps<{
  projects: WorkspaceProject[];
  activeProjectId: string;
  expandedProjects: Record<string, boolean>;
  connections: ConnectionProfile[];
  activeProfileId: string;
  activeDbName: string;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  indexesByKey: Record<string, IndexMeta[]>;
  foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
  routinesByKey?: Record<string, RoutineMeta[]>;
  extraObjectsByKey?: Record<string, DbExtraObjectsDto>;
  expandedProfiles: Record<string, boolean>;
  expandedDatabases: Record<string, boolean>;
  expandedTables: Record<string, boolean>;
  connHealthByProfile?: Record<string, ConnectionHealthInfo>;
  activeConnectedIds?: string[];
  favorites?: FavoriteTableEntry[];
  batchTesting?: boolean;
  pacerConnected?: boolean;
  localInstanceBindings?: Record<string, number>;
  folderRevision?: number;
}>();

const emit = defineEmits<{
  (e: 'new-connection', projectId?: string): void;
  (e: 'new-project'): void;
  (e: 'edit-project', project: WorkspaceProject): void;
  (e: 'delete-project', projectId: string): void;
  (e: 'toggle-project', project: WorkspaceProject): void;
  (e: 'collapse-all-tree'): void;
  (e: 'move-profile-project', profile: ConnectionProfile, projectId: string): void;
  (e: 'import-dbeaver', projectId?: string): void;
  (e: 'open-competitor-migration', projectId?: string): void;
  (e: 'export-dbeaver-profile', profile: ConnectionProfile): void;
  (e: 'export-dbeaver-project', project: WorkspaceProject): void;
  (e: 'export-pacer-project', project: WorkspaceProject): void;
  (e: 'export-pacer-profile', profile: ConnectionProfile): void;
  (e: 'init-demo', projectId?: string): void;
  (e: 'toggle-profile', profile: ConnectionProfile): void;
  (e: 'toggle-database', profile: ConnectionProfile, dbName: string): void;
  (e: 'toggle-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'select-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'query-top100', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'view-ddl', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-select', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'test-profile', profile: ConnectionProfile): void;
  (e: 'edit-profile', profile: ConnectionProfile): void;
  (e: 'duplicate-profile', profile: ConnectionProfile): void;
  (e: 'refresh-profile', profile: ConnectionProfile): void;
  (e: 'delete-profile', profile: ConnectionProfile): void;
  (e: 'refresh-database', profile: ConnectionProfile, dbName: string): void;
  (e: 'new-console-for-db', profile: ConnectionProfile, dbName: string): void;
  (e: 'create-database', profile: ConnectionProfile): void;
  (e: 'create-table', profile: ConnectionProfile, dbName: string): void;
  (e: 'create-view', profile: ConnectionProfile, dbName: string): void;
  (e: 'export-db-ddl', profile: ConnectionProfile, dbName: string): void;
  (e: 'count-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'copy-table-columns', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-insert', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-update', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'import-table-data', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-entity-code', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-mock-data', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'rename-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'truncate-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'drop-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'refresh-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'test-all-connections'): void;
  (e: 'open-object-search', profile?: ConnectionProfile, dbName?: string): void;
  (e: 'open-schema-diff', profile?: ConnectionProfile, dbName?: string, tableName?: string): void;
  (e: 'open-alter-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'open-er-diagram', profile: ConnectionProfile, dbName: string): void;
  (e: 'open-server-monitor', profile: ConnectionProfile): void;
  (e: 'open-data-diff', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'open-data-transfer', profile: ConnectionProfile, dbName: string, tableName?: string): void;
  (e: 'open-data-dict', profile: ConnectionProfile, dbName: string, tableName?: string): void;
  (e: 'open-find-in-db', profile: ConnectionProfile, dbName: string): void;
  (e: 'open-whole-db-diff', profile: ConnectionProfile, dbName?: string): void;
  (e: 'open-user-privileges', profile: ConnectionProfile, dbName?: string): void;
  (e: 'open-backup-restore', profile: ConnectionProfile, dbName: string): void;
  (e: 'open-mock-data', profile: ConnectionProfile, dbName: string, tableName?: string): void;
  (e: 'inspect-routine', profile: ConnectionProfile, dbName: string, routine: RoutineMeta): void;
  (e: 'call-routine', profile: ConnectionProfile, dbName: string, routine: RoutineMeta, sql: string): void;
  (
    e: 'inspect-extra-object',
    payload: {
      profile: ConnectionProfile;
      dbName: string;
      kind: 'trigger' | 'event' | 'sequence' | 'partition';
      name: string;
      definition?: string | null;
      tableName?: string;
    },
  ): void;
  (e: 'dump-sql', profile: ConnectionProfile, dbName: string, tableNames: string[] | null, includeData: boolean): void;
  (e: 'run-sql-file', profile: ConnectionProfile, dbName: string): void;
  (e: 'open-redis-new-key', profile: ConnectionProfile, dbName: string): void;
  (e: 'edit-redis-key', profile: ConnectionProfile, dbName: string, keyName: string): void;
  (e: 'toggle-favorite', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'disconnect-profile', profile: ConnectionProfile): void;
  (e: 'toggle-proxy-mode', profile: ConnectionProfile, useServerProxy: boolean): void;
  (e: 'open-server-drivers'): void;
  (e: 'open-local-drivers', dbType?: string): void;
  (e: 'redis-prefix-action', action: 'unlink' | 'expire' | 'bigkeys', profile: ConnectionProfile, dbName: string, prefix: string): void;
  (e: 'copy-text', text: string): void;
  (e: 'minimize-panel'): void;
  (e: 'refresh-materialized-view', profile: ConnectionProfile, dbName: string, viewName: string): void;
  (e: 'open-sql-generator', profile: ConnectionProfile, dbName: string, tableName?: string): void;
  (e: 'find-object-usages', profile: ConnectionProfile, dbName: string, objectName: string, parentTable?: string): void;
  (e: 'open-safe-rename', profile: ConnectionProfile, dbName: string, targetKind: 'table' | 'column', tableName: string, oldName: string): void;
  (e: 'inspect-synonym', payload: { profile: ConnectionProfile; dbName: string; name: string; target?: string | null }): void;
  (e: 'open-quick-doc', profile: ConnectionProfile, dbName: string, objectName: string): void;
  (e: 'open-folder-organizer'): void;
}>();

function connStatusClass(profileId: string): 'ok' | 'error' | 'testing' | 'unknown' {
  return props.connHealthByProfile?.[profileId]?.status ?? 'unknown';
}

function connStatusTitle(profile: ConnectionProfile): string {
  const h = props.connHealthByProfile?.[profile.id];
  if (!h) {
    return `${profile.name} (${profile.env}) · 尚未测试连接（点击右侧 ✓ 图标或展开即可检测）`;
  }
  if (h.status === 'ok') {
    const lat = h.latencyMs !== undefined ? ` · ${h.latencyMs}ms` : '';
    return `${profile.name} · 连接正常可使用${lat}${h.message ? ` (${h.message})` : ''}`;
  }
  if (h.status === 'error') {
    return `${profile.name} · 无法连接：${h.message || '请检查网络、主机端口或认证信息'}`;
  }
  return `${profile.name} · 正在测试连接...`;
}

const { t } = useI18n();
const search = ref('');
const debouncedSearch = ref('');
let searchDebounceTimer: number | null = null;
watch(search, (next) => {
  if (searchDebounceTimer !== null) {
    window.clearTimeout(searchDebounceTimer);
    searchDebounceTimer = null;
  }
  if (!next.trim()) {
    debouncedSearch.value = '';
    return;
  }
  searchDebounceTimer = window.setTimeout(() => {
    searchDebounceTimer = null;
    debouncedSearch.value = search.value;
  }, 120);
});
onBeforeUnmount(() => {
  if (searchDebounceTimer !== null) {
    window.clearTimeout(searchDebounceTimer);
    searchDebounceTimer = null;
  }
});
const objectFilter = ref<'all' | 'table' | 'view'>('all');
const PREFIX_GROUPING_STORAGE_KEY = 'pacer.treePrefixGrouping.v1';
const prefixGroupingEnabled = ref<boolean>(
  typeof localStorage !== 'undefined' && localStorage.getItem(PREFIX_GROUPING_STORAGE_KEY) === '1',
);
const expandedPrefixGroups = ref<Record<string, boolean>>({});
const objectColorMap = ref<Record<string, string>>(loadTreeObjectColors());

// v0.10.29 Multi-Level Connection Folder Groups & Environment Color Ribbons
const FOLDER_GROUP_STORAGE_KEY = 'pacer.treeConnectionFolderGrouping.v1';
const folderGroupingEnabled = ref<boolean>(
  typeof localStorage === 'undefined' || localStorage.getItem(FOLDER_GROUP_STORAGE_KEY) !== '0',
);
const connectionFolderMap = ref<Record<string, string>>(loadConnectionFolderMap());
const connectionRibbonMap = ref<Record<string, string>>(loadConnectionColorRibbonMap());
const collapsedConnectionFolders = reactive<Record<string, boolean>>({});

watch(
  () => props.folderRevision,
  () => {
    connectionFolderMap.value = loadConnectionFolderMap();
    connectionRibbonMap.value = loadConnectionColorRibbonMap();
  },
);

function toggleFolderGrouping() {
  folderGroupingEnabled.value = !folderGroupingEnabled.value;
  if (typeof localStorage !== 'undefined') {
    try {
      localStorage.setItem(FOLDER_GROUP_STORAGE_KEY, folderGroupingEnabled.value ? '1' : '0');
    } catch {
      // ignore
    }
  }
}

function isConnectionFolderExpanded(projId: string, folderPath: string): boolean {
  return collapsedConnectionFolders[`${projId}:${folderPath}`] !== true;
}

function toggleConnectionFolder(projId: string, folderPath: string) {
  const key = `${projId}:${folderPath}`;
  collapsedConnectionFolders[key] = !collapsedConnectionFolders[key];
}

type ProjectTreeRenderEntry =
  | {
      kind: 'folder';
      key: string;
      path: string;
      name: string;
      depth: number;
      totalCount: number;
      ribbonColor: string;
    }
  | {
      kind: 'profile';
      key: string;
      profile: ConnectionProfile;
      depth: number;
      ribbonColor: string;
    };

function projectTreeEntries(projId: string): ProjectTreeRenderEntry[] {
  const list = connectionsInProject(projId);
  if (!folderGroupingEnabled.value) {
    return list.map((p) => ({
      kind: 'profile',
      key: `p:${p.id}`,
      profile: p,
      depth: 0,
      ribbonColor: resolveEnvRibbonColor(p.env, connectionRibbonMap.value[p.id] ?? p.color),
    }));
  }
  const tree = groupProfilesByFolderPath(list, connectionFolderMap.value, connectionRibbonMap.value);
  const out: ProjectTreeRenderEntry[] = [];
  function walk(nodes: ConnectionFolderNode[]) {
    for (const node of nodes) {
      out.push({
        kind: 'folder',
        key: `cf:${projId}:${node.path}`,
        path: node.path,
        name: node.name,
        depth: node.depth,
        totalCount: node.totalCount,
        ribbonColor: node.envRibbonColor,
      });
      if (isConnectionFolderExpanded(projId, node.path)) {
        if (node.children.length > 0) walk(node.children);
        for (const p of node.profiles) {
          out.push({
            kind: 'profile',
            key: `p:${p.id}`,
            profile: p,
            depth: node.depth + 1,
            ribbonColor: tree.ribbonByProfileId[p.id],
          });
        }
      }
    }
  }
  walk(tree.folders);
  for (const p of tree.rootProfiles) {
    out.push({
      kind: 'profile',
      key: `p:${p.id}`,
      profile: p,
      depth: 0,
      ribbonColor: tree.ribbonByProfileId[p.id],
    });
  }
  return out;
}

// DataGrip-style Focus Blind-Type Speed Search
const treeBodyRef = ref<HTMLElement | null>(null);
const speedSearchQuery = ref('');
const speedMatchNodes = ref<HTMLElement[]>([]);
const speedMatchIndex = ref(0);

function togglePrefixGrouping() {
  prefixGroupingEnabled.value = !prefixGroupingEnabled.value;
  if (typeof localStorage !== 'undefined') {
    try {
      localStorage.setItem(PREFIX_GROUPING_STORAGE_KEY, prefixGroupingEnabled.value ? '1' : '0');
    } catch {
      // Ignore quota errors
    }
  }
}

function isPrefixGroupExpanded(key: string): boolean {
  return expandedPrefixGroups.value[key] === true;
}

function togglePrefixGroup(key: string) {
  expandedPrefixGroups.value[key] = !isPrefixGroupExpanded(key);
}

function dbColorKey(profileId: string, dbName: string): string {
  return `db:${profileId}:${dbName}`;
}

function tableColorKey(profileId: string, dbName: string, tableName: string): string {
  return `tbl:${profileId}:${dbName}:${tableName}`;
}

function objectColorPresetFor(key: string): TreeObjectColorPreset | null {
  return resolveTreeObjectColor(objectColorMap.value[key]);
}

function applyObjectColor(key: string, colorId: string | null) {
  objectColorMap.value = saveTreeObjectColor(key, colorId);
}

function clearSpeedSearch() {
  speedSearchQuery.value = '';
  for (const el of speedMatchNodes.value) {
    el.classList.remove('speed-match', 'speed-match-current');
  }
  speedMatchNodes.value = [];
  speedMatchIndex.value = 0;
}

function refreshSpeedSearchMatches() {
  for (const el of speedMatchNodes.value) {
    el.classList.remove('speed-match', 'speed-match-current');
  }
  const q = speedSearchQuery.value.trim();
  const container = treeBodyRef.value;
  if (!q || !container) {
    speedMatchNodes.value = [];
    speedMatchIndex.value = 0;
    return;
  }
  const rows = Array.from(container.querySelectorAll<HTMLElement>('[data-speed-label]'));
  const hits: Array<{ el: HTMLElement; score: number }> = [];
  for (const row of rows) {
    const label = row.dataset.speedLabel ?? '';
    const score = scoreSpeedSearchCandidate(q, label);
    if (score > 0) {
      row.classList.add('speed-match');
      hits.push({ el: row, score });
    }
  }
  speedMatchNodes.value = hits.map((h) => h.el);
  if (hits.length > 0) {
    speedMatchIndex.value = Math.min(speedMatchIndex.value, hits.length - 1);
    highlightCurrentSpeedMatch();
  } else {
    speedMatchIndex.value = 0;
  }
}

function highlightCurrentSpeedMatch() {
  for (const el of speedMatchNodes.value) {
    el.classList.remove('speed-match-current');
  }
  const cur = speedMatchNodes.value[speedMatchIndex.value];
  if (!cur) return;
  cur.classList.add('speed-match-current');
  const nodeKey = cur.dataset.nodeKey;
  if (nodeKey) {
    selectedNodeKey.value = nodeKey;
  }
  cur.scrollIntoView({ block: 'nearest' });
}

function stepSpeedMatch(delta: number) {
  const len = speedMatchNodes.value.length;
  if (len === 0) return;
  speedMatchIndex.value = (speedMatchIndex.value + delta + len) % len;
  highlightCurrentSpeedMatch();
}

function handleTreeKeydown(ev: KeyboardEvent) {
  const target = ev.target as HTMLElement | null;
  if (
    target &&
    (target.tagName === 'INPUT' ||
      target.tagName === 'TEXTAREA' ||
      target.tagName === 'SELECT' ||
      target.isContentEditable)
  ) {
    return;
  }
  if (ev.ctrlKey || ev.metaKey || ev.altKey) return;

  if (ev.key === 'Escape' && speedSearchQuery.value) {
    ev.preventDefault();
    clearSpeedSearch();
    return;
  }
  if (speedSearchQuery.value) {
    if (ev.key === 'ArrowDown') {
      ev.preventDefault();
      stepSpeedMatch(1);
      return;
    }
    if (ev.key === 'ArrowUp') {
      ev.preventDefault();
      stepSpeedMatch(-1);
      return;
    }
    if (ev.key === 'Backspace') {
      ev.preventDefault();
      speedSearchQuery.value = speedSearchQuery.value.slice(0, -1);
      speedMatchIndex.value = 0;
      void nextTick(refreshSpeedSearchMatches);
      return;
    }
    if (ev.key === 'Enter') {
      ev.preventDefault();
      const cur = speedMatchNodes.value[speedMatchIndex.value];
      cur?.click();
      return;
    }
  }
  if (ev.key.length === 1 && /[A-Za-z0-9_.\-$]/.test(ev.key)) {
    ev.preventDefault();
    speedSearchQuery.value += ev.key;
    speedMatchIndex.value = 0;
    void nextTick(refreshSpeedSearchMatches);
  }
}

const TABLE_PAGE_STEP = 200;
const visibleTableLimitByDb = ref<Record<string, number>>({});
const expandedTablesGroup = ref<Record<string, boolean>>({});
const expandedViewsGroup = ref<Record<string, boolean>>({});
const expandedMatViewsGroup = ref<Record<string, boolean>>({});
const expandedSynonymsGroup = ref<Record<string, boolean>>({});
const expandedRoutinesGroup = ref<Record<string, boolean>>({});
const expandedTriggersGroup = ref<Record<string, boolean>>({});
const expandedEventsGroup = ref<Record<string, boolean>>({});
const expandedSequencesGroup = ref<Record<string, boolean>>({});
const expandedPartitionsGroup = ref<Record<string, boolean>>({});
const expandedRedisFolders = ref<Record<string, boolean>>({});
const localExtraObjectsByKey = reactive<Record<string, DbExtraObjectsDto>>({});
const localRoutinesByKey = reactive<Record<string, RoutineMeta[]>>({});
const extraFetchInFlight = new Set<string>();
const redisTreeMode = ref(true);
const redisDelimiter = ref(':');
const selectedNodeKey = ref('');
const favoritesCollapsed = ref(false);
const moreMenuOpen = ref(false);

function profileEngineKey(profile: ConnectionProfile): string {
  if (typeof profile.dbType === 'string') return profile.dbType;
  return Object.values(profile.dbType)[0] ?? 'mysql';
}

function profileColorTag(profile: ConnectionProfile): string | null {
  return resolveProfileColorTag(
    profile as ConnectionProfile & { colorTag?: string | null },
  );
}

async function ensureDbExtraLoaded(profileId: string, dbName: string, force = false) {
  const key = `${profileId}:${dbName}`;
  const prof = profileByIdMap.value.get(profileId);
  if (!prof || isRedisProfile(prof) || !isNativeRuntime()) return;
  if (!force && (props.extraObjectsByKey?.[key] || localExtraObjectsByKey[key])) return;
  if (extraFetchInFlight.has(key)) return;
  extraFetchInFlight.add(key);
  try {
    const [extra, routines] = await Promise.all([
      listDbObjectsExtra(profileId, dbName).catch(() => null),
      !(props.routinesByKey?.[key]?.length)
        ? listRoutines(profileId, dbName).catch(() => null)
        : Promise.resolve(null),
    ]);
    if (extra) localExtraObjectsByKey[key] = extra;
    if (routines) localRoutinesByKey[key] = routines;
  } finally {
    extraFetchInFlight.delete(key);
  }
}

watch(
  () => Object.keys(props.expandedDatabases).filter((k) => props.expandedDatabases[k]),
  (expandedKeys) => {
    for (const key of expandedKeys) {
      const sep = key.indexOf(':');
      if (sep < 0) continue;
      const profileId = key.slice(0, sep);
      const dbName = key.slice(sep + 1);
      void ensureDbExtraLoaded(profileId, dbName, false);
    }
  },
  { immediate: true },
);

function extraObjectsForDb(profileId: string, dbName: string): DbExtraObjectsExtended | null {
  const key = `${profileId}:${dbName}`;
  return (props.extraObjectsByKey?.[key] ?? localExtraObjectsByKey[key] ?? null) as DbExtraObjectsExtended | null;
}

interface TreeMaterializedViewItem {
  name: string;
  comment?: string | null;
  definition?: string | null;
}

interface TreeSynonymItem {
  name: string;
  target?: string | null;
}

function isSynonymTable(tbl: TableMeta): boolean {
  return (tbl.tableType ?? '').toUpperCase().includes('SYNONYM');
}

function filterRegularViewTables(profileId: string, dbName: string): TableMeta[] {
  return filterViewTables(profileId, dbName).filter((t) => !isMaterializedView(t));
}

function materializedViewsForDb(profileId: string, dbName: string): TreeMaterializedViewItem[] {
  const q = debouncedSearch.value.trim().toLowerCase();
  const out: TreeMaterializedViewItem[] = [];
  const seen = new Set<string>();
  for (const tbl of props.tablesByKey[`${profileId}:${dbName}`] ?? []) {
    if (!isMaterializedView(tbl)) continue;
    const low = tbl.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q) && !(tbl.comment ?? '').toLowerCase().includes(q)) continue;
    out.push({ name: tbl.name, comment: tbl.comment });
  }
  const extra = extraObjectsForDb(profileId, dbName);
  for (const mv of extra?.materializedViews ?? []) {
    const low = mv.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q) && !(mv.comment ?? '').toLowerCase().includes(q)) continue;
    out.push({ name: mv.name, comment: mv.comment, definition: mv.definition });
  }
  return out;
}

function synonymsForDb(profileId: string, dbName: string): TreeSynonymItem[] {
  const q = debouncedSearch.value.trim().toLowerCase();
  const out: TreeSynonymItem[] = [];
  const seen = new Set<string>();
  for (const tbl of props.tablesByKey[`${profileId}:${dbName}`] ?? []) {
    if (!isSynonymTable(tbl)) continue;
    const low = tbl.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q)) continue;
    out.push({ name: tbl.name, target: tbl.comment });
  }
  const extra = extraObjectsForDb(profileId, dbName);
  for (const syn of extra?.synonyms ?? []) {
    const low = syn.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q) && !(syn.targetObject ?? '').toLowerCase().includes(q)) continue;
    const target = [syn.targetSchema, syn.targetObject].filter(Boolean).join('.');
    out.push({ name: syn.name, target: target || null });
  }
  return out;
}

function groupedBaseTableNodes(profileId: string, dbName: string): TablePrefixGroupNode<TableMeta>[] {
  const visible = visibleBaseTables(profileId, dbName);
  if (!prefixGroupingEnabled.value) {
    return visible.map((table) => ({
      kind: 'table',
      id: `table:${table.name}`,
      label: table.name,
      table,
    }));
  }
  return groupTablesByPrefix(visible, 2);
}

function handleFavoriteClick(fav: FavoriteTableEntry) {
  const prof = profileOfFavorite(fav.profileId);
  if (prof) emit('select-table', prof, fav.dbName, fav.tableName);
}

function handleFavoriteDblClick(fav: FavoriteTableEntry) {
  const prof = profileOfFavorite(fav.profileId);
  if (prof) emit('query-top100', prof, fav.dbName, fav.tableName);
}

function handleFavoriteToggle(fav: FavoriteTableEntry) {
  const prof = profileOfFavorite(fav.profileId);
  if (prof) emit('toggle-favorite', prof, fav.dbName, fav.tableName);
}

function tableStatsFor(profileId: string, dbName: string, tableName: string) {
  const extra = extraObjectsForDb(profileId, dbName);
  if (!extra?.tableStats) return null;
  return extra.tableStats[tableName] ?? extra.tableStats[tableName.toLowerCase()] ?? null;
}

function tableDisplayComment(profileId: string, dbName: string, tbl: TableMeta): string {
  return tbl.comment || tableStatsFor(profileId, dbName, tbl.name)?.comment || '';
}

function tableDisplayRows(profileId: string, dbName: string, tbl: TableMeta): string {
  const rows = tbl.estimatedRows ?? tableStatsFor(profileId, dbName, tbl.name)?.approxRows ?? null;
  return formatApproxRowCount(rows);
}

function routinesOnlyForDb(profileId: string, dbName: string): RoutineMeta[] {
  const key = `${profileId}:${dbName}`;
  const raw = props.routinesByKey?.[key] ?? localRoutinesByKey[key] ?? [];
  const q = debouncedSearch.value.trim().toLowerCase();
  return raw.filter((r) => {
    if (r.kind.toUpperCase().includes('TRIGGER')) return false;
    if (q && !r.name.toLowerCase().includes(q)) return false;
    return true;
  });
}

interface TreeTriggerItem {
  name: string;
  tableName: string;
  timing: string;
  event: string;
  definition?: string | null;
}

function triggersForDb(profileId: string, dbName: string): TreeTriggerItem[] {
  const key = `${profileId}:${dbName}`;
  const extra = extraObjectsForDb(profileId, dbName);
  const out: TreeTriggerItem[] = [];
  const seen = new Set<string>();
  const q = debouncedSearch.value.trim().toLowerCase();

  for (const tr of extra?.triggers ?? []) {
    const low = tr.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q) && !tr.tableName.toLowerCase().includes(q)) continue;
    out.push(tr);
  }
  const routines = props.routinesByKey?.[key] ?? localRoutinesByKey[key] ?? [];
  for (const rt of routines) {
    if (!rt.kind.toUpperCase().includes('TRIGGER')) continue;
    const low = rt.name.toLowerCase();
    if (seen.has(low)) continue;
    seen.add(low);
    if (q && !low.includes(q)) continue;
    out.push({
      name: rt.name,
      tableName: '',
      timing: 'TRIGGER',
      event: '',
      definition: rt.definition,
    });
  }
  return out;
}

function eventsForDb(profileId: string, dbName: string) {
  const extra = extraObjectsForDb(profileId, dbName);
  const q = debouncedSearch.value.trim().toLowerCase();
  return (extra?.events ?? []).filter((e) => !q || e.name.toLowerCase().includes(q));
}

function sequencesForDb(profileId: string, dbName: string) {
  const extra = extraObjectsForDb(profileId, dbName);
  const q = debouncedSearch.value.trim().toLowerCase();
  return (extra?.sequences ?? []).filter((s) => !q || s.name.toLowerCase().includes(q));
}

function partitionsForDb(profileId: string, dbName: string) {
  const extra = extraObjectsForDb(profileId, dbName);
  const q = debouncedSearch.value.trim().toLowerCase();
  return (extra?.partitions ?? []).filter(
    (pt) =>
      !q ||
      pt.partitionName.toLowerCase().includes(q) ||
      pt.tableName.toLowerCase().includes(q),
  );
}

function onDragTableStart(
  ev: DragEvent,
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
) {
  if (!ev.dataTransfer) return;
  const payload = buildDbObjectDragPayload({
    kind: 'table',
    table: tableName,
    dbName,
    engineKey: profileEngineKey(profile),
  });
  ev.dataTransfer.setData(payload.mime, payload.json);
  ev.dataTransfer.setData('text/plain', payload.plainText);
  ev.dataTransfer.effectAllowed = 'copy';
}

function onDragColumnStart(
  ev: DragEvent,
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
  columnName: string,
) {
  if (!ev.dataTransfer) return;
  const payload = buildDbObjectDragPayload({
    kind: 'column',
    table: tableName,
    column: columnName,
    dbName,
    engineKey: profileEngineKey(profile),
  });
  ev.dataTransfer.setData(payload.mime, payload.json);
  ev.dataTransfer.setData('text/plain', payload.plainText);
  ev.dataTransfer.effectAllowed = 'copy';
}

function emitCallRoutineTemplate(
  profile: ConnectionProfile,
  dbName: string,
  routine: RoutineMeta,
) {
  const sql = buildRoutineCallTemplate({
    name: routine.name,
    kind: routine.kind,
    dbName,
    engineKey: profileEngineKey(profile),
    definition: routine.definition,
  });
  emit('call-routine', profile, dbName, routine, sql);
}

function tableLimitForDb(dbKey: string): number {
  return visibleTableLimitByDb.value[dbKey] ?? TABLE_PAGE_STEP;
}

function showMoreTablesForDb(dbKey: string, total: number, all = false) {
  visibleTableLimitByDb.value[dbKey] = all
    ? total
    : Math.min(total, tableLimitForDb(dbKey) + TABLE_PAGE_STEP);
}

interface FlatRedisRow {
  node: RedisNamespaceNode;
  depth: number;
}

function flattenedRedisNodes(profileId: string, dbName: string): FlatRedisRow[] {
  const tree = buildRedisNamespaceTree(filterTables(profileId, dbName), redisDelimiter.value);
  const out: FlatRedisRow[] = [];
  function walk(list: RedisNamespaceNode[], depth: number) {
    for (const n of list) {
      out.push({ node: n, depth });
      if (n.isFolder && expandedRedisFolders.value[`${profileId}:${dbName}:${n.id}`]) {
        walk(n.children, depth + 1);
      }
    }
  }
  walk(tree, 0);
  return out;
}

function toggleRedisFolder(profileId: string, dbName: string, nodeId: string) {
  const k = `${profileId}:${dbName}:${nodeId}`;
  expandedRedisFolders.value[k] = !expandedRedisFolders.value[k];
}

function isTablesGroupExpanded(key: string): boolean {
  return expandedTablesGroup.value[key] !== false;
}

function toggleTablesGroup(key: string) {
  expandedTablesGroup.value[key] = !isTablesGroupExpanded(key);
}

function isViewsGroupExpanded(key: string): boolean {
  return expandedViewsGroup.value[key] !== false;
}

function toggleViewsGroup(key: string) {
  expandedViewsGroup.value[key] = !isViewsGroupExpanded(key);
}

function toggleRoutinesGroup(key: string) {
  expandedRoutinesGroup.value[key] = !expandedRoutinesGroup.value[key];
}

function isViewTable(tbl: TableMeta): boolean {
  return isViewTableType(tbl.tableType);
}

function isMaterializedView(tbl: TableMeta): boolean {
  return (tbl.tableType ?? '').toUpperCase().includes('MATERIALIZED');
}

function findTableMeta(profileId: string, dbName: string, tableName: string): TableMeta | undefined {
  const list = props.tablesByKey[`${profileId}:${dbName}`] ?? [];
  const lower = tableName.toLowerCase();
  return list.find((t) => t.name === tableName) ?? list.find((t) => t.name.toLowerCase() === lower);
}

function isViewByName(profileId: string, dbName: string, tableName: string): boolean {
  const meta = findTableMeta(profileId, dbName, tableName);
  return meta ? isViewTable(meta) : false;
}

function isFavorited(profileId: string, dbName: string, tableName: string): boolean {
  return Boolean(
    props.favorites?.some(
      (f) => f.profileId === profileId && f.dbName === dbName && f.tableName === tableName,
    ),
  );
}

const profileByIdMap = computed(() => {
  const m = new Map<string, ConnectionProfile>();
  for (const c of props.connections) m.set(c.id, c);
  return m;
});

function profileOfFavorite(profileId: string): ConnectionProfile | undefined {
  return profileByIdMap.value.get(profileId);
}

const ctxMenu = ref<{
  visible: boolean;
  x: number;
  y: number;
  kind:
    | 'project'
    | 'profile'
    | 'database'
    | 'tables-group'
    | 'views-group'
    | 'table'
    | 'redis-folder'
    | 'routine'
    | 'extra-object';
  project?: WorkspaceProject;
  profile?: ConnectionProfile;
  dbName?: string;
  tableName?: string;
  isView?: boolean;
  isMaterializedView?: boolean;
  redisPrefix?: string;
  routine?: RoutineMeta;
  extraObj?: {
    kind: 'trigger' | 'event' | 'sequence' | 'partition';
    name: string;
    definition?: string | null;
    tableName?: string;
  };
  synonymObj?: TreeSynonymItem;
}>({
  visible: false,
  x: 0,
  y: 0,
  kind: 'profile',
});

function engineShort(dbType: string | Record<string, string>): string {
  const raw = typeof dbType === 'string' ? dbType : Object.values(dbType)[0] ?? 'DB';
  const norm = raw.toLowerCase();
  if (norm.includes('tidb')) return 'TiDB';
  if (norm.includes('sqlite')) return 'SQLite';
  if (norm.includes('redis')) return 'Redis';
  if (norm.includes('postgres')) return 'PG';
  if (norm.includes('mysql')) return 'MySQL';
  if (norm.includes('maria')) return 'MariaDB';
  if (norm.includes('clickhouse')) return 'CH';
  if (norm.includes('mongo')) return 'Mongo';
  if (norm.includes('oracle')) return 'Oracle';
  if (norm.includes('dameng') || norm === 'dm') return 'DM8';
  if (norm.includes('kingbase')) return 'KB';
  if (norm.includes('gauss')) return 'OG';
  if (norm.includes('oceanbase')) return 'OB';
  if (norm.includes('sqlserver')) return 'MSSQL';
  return raw.toUpperCase();
}

function isRedisProfile(profile?: ConnectionProfile | null): boolean {
  if (!profile) return false;
  const raw =
    typeof profile.dbType === 'string'
      ? profile.dbType
      : Object.values(profile.dbType)[0] ?? '';
  return raw.toLowerCase().includes('redis');
}

const connectionsByProjectMap = computed(() => {
  const firstProjectId = props.projects[0]?.id;
  const q = debouncedSearch.value.trim().toLowerCase();
  const grouped = new Map<string, ConnectionProfile[]>();
  for (const proj of props.projects) {
    grouped.set(proj.id, []);
  }
  for (const c of props.connections) {
    const pid = c.projectId || firstProjectId;
    if (!pid) continue;
    const bucket = grouped.get(pid);
    if (!bucket) continue;
    if (!q) {
      bucket.push(c);
      continue;
    }
    if (c.name.toLowerCase().includes(q)) {
      bucket.push(c);
      continue;
    }
    const dbs = props.databasesByProfile[c.id] ?? [];
    let matched = false;
    for (const db of dbs) {
      if (db.name.toLowerCase().includes(q)) {
        matched = true;
        break;
      }
      const tbls = props.tablesByKey[`${c.id}:${db.name}`] ?? [];
      for (let i = 0; i < tbls.length; i += 1) {
        if (tbls[i].name.toLowerCase().includes(q)) {
          matched = true;
          break;
        }
      }
      if (matched) break;
    }
    if (matched) bucket.push(c);
  }
  return grouped;
});

function connectionsInProject(projectId: string): ConnectionProfile[] {
  return connectionsByProjectMap.value.get(projectId) ?? [];
}

const visibleProjects = computed(() => {
  const q = debouncedSearch.value.trim().toLowerCase();
  if (!q) return props.projects;
  return props.projects.filter(
    (proj) =>
      proj.name.toLowerCase().includes(q) || connectionsInProject(proj.id).length > 0,
  );
});

interface FilteredDbObjects {
  all: TableMeta[];
  base: TableMeta[];
  views: TableMeta[];
}

const EMPTY_DB_OBJECTS: FilteredDbObjects = { all: [], base: [], views: [] };

const filteredDbObjectsMap = computed<Record<string, FilteredDbObjects>>(() => {
  const q = debouncedSearch.value.trim().toLowerCase();
  const mode = objectFilter.value;
  const out: Record<string, FilteredDbObjects> = {};
  for (const [key, rawList] of Object.entries(props.tablesByKey)) {
    if (!props.expandedDatabases[key]) continue;
    const sep = key.indexOf(':');
    const profileId = sep >= 0 ? key.slice(0, sep) : '';
    const dbName = sep >= 0 ? key.slice(sep + 1) : key;
    const prof = profileByIdMap.value.get(profileId);
    const ancestorHit =
      Boolean(q) &&
      (dbName.toLowerCase().includes(q) || Boolean(prof && prof.name.toLowerCase().includes(q)));

    const base: TableMeta[] = [];
    const views: TableMeta[] = [];
    const all: TableMeta[] = [];
    for (let i = 0; i < rawList.length; i += 1) {
      const tb = rawList[i];
      if (isSynonymTable(tb)) continue;
      const isV = isViewTable(tb);
      if (q && !ancestorHit) {
        const hit =
          tb.name.toLowerCase().includes(q) ||
          Boolean(tb.comment && tb.comment.toLowerCase().includes(q));
        if (!hit) continue;
      }
      if (isV) {
        if (mode !== 'table') {
          views.push(tb);
          all.push(tb);
        }
      } else if (mode !== 'view') {
        base.push(tb);
        all.push(tb);
      }
    }
    out[key] = { all, base, views };
  }
  return out;
});

function filterTables(profileId: string, dbName: string): TableMeta[] {
  return (filteredDbObjectsMap.value[`${profileId}:${dbName}`] ?? EMPTY_DB_OBJECTS).all;
}

function filterBaseTables(profileId: string, dbName: string): TableMeta[] {
  return (filteredDbObjectsMap.value[`${profileId}:${dbName}`] ?? EMPTY_DB_OBJECTS).base;
}

function filterViewTables(profileId: string, dbName: string): TableMeta[] {
  return (filteredDbObjectsMap.value[`${profileId}:${dbName}`] ?? EMPTY_DB_OBJECTS).views;
}

function visibleBaseTables(profileId: string, dbName: string): TableMeta[] {
  const list = filterBaseTables(profileId, dbName);
  // Pin favorited tables at the top while keeping relative order within each bucket
  const pinned: TableMeta[] = [];
  const rest: TableMeta[] = [];
  for (let i = 0; i < list.length; i += 1) {
    const tbl = list[i];
    if (isFavorited(profileId, dbName, tbl.name)) {
      pinned.push(tbl);
    } else {
      rest.push(tbl);
    }
  }
  const ordered = pinned.length > 0 ? [...pinned, ...rest] : list;
  const limit = tableLimitForDb(`${profileId}:${dbName}`);
  return ordered.length > limit ? ordered.slice(0, limit) : ordered;
}

function isSqliteProfile(profile?: ConnectionProfile | null): boolean {
  if (!profile) return false;
  const raw =
    typeof profile.dbType === 'string'
      ? profile.dbType
      : Object.values(profile.dbType)[0] ?? '';
  return raw.toLowerCase().includes('sqlite');
}

function clampContextPos(ev: MouseEvent, estHeight = 340): { x: number; y: number } {
  const vw = typeof window !== 'undefined' ? window.innerWidth : 1280;
  const vh = typeof window !== 'undefined' ? window.innerHeight : 800;
  return {
    x: Math.max(8, Math.min(ev.clientX, Math.max(8, vw - 248))),
    y: Math.max(8, Math.min(ev.clientY, Math.max(8, vh - estHeight))),
  };
}

function openProjectContext(ev: MouseEvent, project: WorkspaceProject) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 240);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'project',
    project,
  };
}

function openProfileContext(ev: MouseEvent, profile: ConnectionProfile) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 420);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'profile',
    profile,
  };
}

function openDatabaseContext(ev: MouseEvent, profile: ConnectionProfile, dbName: string) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 420);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'database',
    profile,
    dbName,
  };
}

function openTablesGroupContext(ev: MouseEvent, profile: ConnectionProfile, dbName: string) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 160);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'tables-group',
    profile,
    dbName,
  };
}

function openViewsGroupContext(ev: MouseEvent, profile: ConnectionProfile, dbName: string) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 160);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'views-group',
    profile,
    dbName,
  };
}

function openTableContext(
  ev: MouseEvent,
  profile: ConnectionProfile,
  dbName: string,
  tableName: string,
  forceMaterializedView = false,
) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 520);
  const meta = findTableMeta(profile.id, dbName, tableName);
  const isMview = forceMaterializedView || Boolean(meta && isMaterializedView(meta));
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'table',
    profile,
    dbName,
    tableName,
    isView: !isRedisProfile(profile) && (isMview || isViewByName(profile.id, dbName, tableName)),
    isMaterializedView: isMview,
  };
}

function openSynonymContext(
  ev: MouseEvent,
  profile: ConnectionProfile,
  dbName: string,
  syn: TreeSynonymItem,
) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 180);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'extra-object',
    profile,
    dbName,
    synonymObj: syn,
  };
}

function openRedisFolderContext(
  ev: MouseEvent,
  profile: ConnectionProfile,
  dbName: string,
  prefix: string,
) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 200);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'redis-folder',
    profile,
    dbName,
    redisPrefix: prefix,
  };
}

function openRoutineContext(
  ev: MouseEvent,
  profile: ConnectionProfile,
  dbName: string,
  routine: RoutineMeta,
) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 180);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'routine',
    profile,
    dbName,
    routine,
  };
}

function openExtraObjectContext(
  ev: MouseEvent,
  profile: ConnectionProfile,
  dbName: string,
  extraObj: {
    kind: 'trigger' | 'event' | 'sequence' | 'partition';
    name: string;
    definition?: string | null;
    tableName?: string;
  },
) {
  ev.preventDefault();
  const pos = clampContextPos(ev, 160);
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    kind: 'extra-object',
    profile,
    dbName,
    extraObj,
  };
}

function closeContext() {
  ctxMenu.value.visible = false;
  moreMenuOpen.value = false;
}

const moreBtnRef = ref<HTMLButtonElement | null>(null);

const dbOptionsMenuItems = computed<ActionMenuEntry[]>(() => {
  const items: ActionMenuEntry[] = [
    { kind: 'header', label: '数据源与项目' },
    {
      id: 'db-new-conn',
      label: t('newConnection'),
      icon: 'plus',
      run: () => emit('new-connection', props.activeProjectId),
    },
    {
      id: 'db-new-proj',
      label: t('newProject'),
      icon: 'folder-plus',
      run: () => emit('new-project'),
    },
    {
      id: 'db-import',
      label: t('importDbeaver'),
      icon: 'archive',
      run: () => emit('import-dbeaver', props.activeProjectId),
    },
    {
      id: 'db-competitor-mig',
      label: '客户端连接一键迁移 (Navicat / DataGrip / DSN)...',
      icon: 'database',
      run: () => emit('open-competitor-migration', props.activeProjectId),
    },
    {
      id: 'db-test-all',
      label: '批量检测连接健康',
      icon: 'refresh',
      disabled: Boolean(props.batchTesting),
      run: () => emit('test-all-connections'),
    },
    { kind: 'separator' },
    { kind: 'header', label: '驱动与示例' },
  ];
  if (props.pacerConnected) {
    items.push({
      id: 'db-server-drv',
      label: '刷新 / 查看服务端驱动状态...',
      icon: 'sliders',
      run: () => emit('open-server-drivers'),
    });
  }
  items.push(
    {
      id: 'db-local-drv',
      label: '本地驱动目录 (JDBC / ODBC)...',
      icon: 'folder',
      run: () => emit('open-local-drivers'),
    },
    {
      id: 'db-demo',
      label: t('openDemoDb'),
      icon: 'database',
      run: () => emit('init-demo', props.activeProjectId),
    },
    { kind: 'separator' },
    { kind: 'header', label: '视图与布局' },
    {
      id: 'db-collapse-all',
      label: '全部折叠目录树',
      icon: 'collapse-all',
      run: () => emit('collapse-all-tree'),
    },
    {
      id: 'db-hide',
      label: '隐藏数据源面板',
      icon: 'hide',
      run: () => emit('minimize-panel'),
    },
  );
  return items;
});
</script>

<template>
  <div
    class="db-tree-root"
    tabindex="0"
    style="display: flex; flex-direction: column; width: 100%; height: 100%; outline: none"
    @click="closeContext"
    @keydown="handleTreeKeydown"
  >
    <div class="tw-header">
      <span class="tw-title" :title="t('toolDatabase')">
        <span class="tw-title-text">数据源</span>
        <span v-if="connections.length > 0" class="oi-header-count">{{ connections.length }}</span>
      </span>
      <div class="tw-actions" @click.stop>
        <button
          type="button"
          class="oi-icon-btn"
          :title="t('newConnection')"
          :aria-label="t('newConnection')"
          @click="emit('new-connection', activeProjectId)"
        >
          <IdeIcon name="plus" :size="15" />
        </button>
        <button
          type="button"
          class="oi-icon-btn"
          title="在数据库中全局搜索表名、字段名与 Redis Key"
          aria-label="全局查找数据库对象"
          @click="emit('open-object-search')"
        >
          <IdeIcon name="search" :size="15" />
        </button>
        <button
          type="button"
          class="oi-icon-btn"
          :disabled="batchTesting"
          title="批量检测全部数据源连接健康"
          aria-label="批量检测连接健康"
          @click="emit('test-all-connections')"
        >
          <IdeIcon name="refresh" :size="15" />
        </button>
        <button
          ref="moreBtnRef"
          type="button"
          class="oi-icon-btn"
          :class="{ active: moreMenuOpen }"
          aria-label="数据源更多选项"
          aria-haspopup="menu"
          :aria-expanded="moreMenuOpen"
          title="数据源选项 (更多操作与布局)"
          @click="ctxMenu.visible = false; moreMenuOpen = !moreMenuOpen"
        >
          <IdeIcon name="more-vertical" :size="15" />
        </button>
        <button
          type="button"
          class="oi-icon-btn"
          title="隐藏数据源面板"
          aria-label="隐藏数据源面板"
          @click="emit('minimize-panel')"
        >
          <IdeIcon name="hide" :size="15" />
        </button>
      </div>
    </div>

    <div class="tw-search">
      <div class="oi-search-wrap">
        <span class="oi-search-icon"><IdeIcon name="search" :size="14" /></span>
        <input
          v-model="search"
          class="field oi-search-input"
          :placeholder="t('treeSearchPlaceholder')"
        />
      </div>
      <div class="tree-obj-filter-row">
        <button
          class="tree-filter-chip"
          :class="{ active: objectFilter === 'all' }"
          @click="objectFilter = 'all'"
        >
          {{ t('treeFilterAll') }}
        </button>
        <button
          class="tree-filter-chip"
          :class="{ active: objectFilter === 'table' }"
          @click="objectFilter = 'table'"
        >
          {{ t('treeFilterTable') }}
        </button>
        <button
          class="tree-filter-chip"
          :class="{ active: objectFilter === 'view' }"
          @click="objectFilter = 'view'"
        >
          {{ t('treeFilterView') }}
        </button>
        <button
          type="button"
          class="tree-filter-chip tree-prefix-toggle"
          :class="{ active: prefixGroupingEnabled }"
          title="按表名前缀自动折叠归组（共享 prefix_ 的 2 张及以上表归入虚拟文件夹）"
          @click="togglePrefixGrouping"
        >
          前缀分组
        </button>
        <button
          type="button"
          class="tree-filter-chip"
          :class="{ active: folderGroupingEnabled }"
          title="按多级目录路径 (/) 折叠归组数据库连接"
          @click="toggleFolderGrouping"
        >
          目录分组
        </button>
        <button
          type="button"
          class="tree-filter-chip"
          title="整理多级连接目录与环境色标，或导出脱敏诊断包"
          @click="emit('open-folder-organizer')"
        >
          分组整理
        </button>
      </div>
    </div>

    <!-- Floating DataGrip-style Focus Blind-Type Speed Search Bar -->
    <div v-if="speedSearchQuery" class="tree-speed-search-bar" role="status" aria-live="polite">
      <span class="tree-speed-tag">Speed Search</span>
      <span class="tree-speed-query">{{ speedSearchQuery }}</span>
      <span class="tree-speed-count" :class="{ empty: speedMatchNodes.length === 0 }">
        {{ speedMatchNodes.length > 0 ? `${speedMatchIndex + 1} / ${speedMatchNodes.length}` : '0 命中' }}
      </span>
      <button
        type="button"
        class="icon-btn compact"
        title="上一个匹配节点 (↑)"
        :disabled="speedMatchNodes.length === 0"
        @click.stop="stepSpeedMatch(-1)"
      >
        ↑
      </button>
      <button
        type="button"
        class="icon-btn compact"
        title="下一个匹配节点 (↓)"
        :disabled="speedMatchNodes.length === 0"
        @click.stop="stepSpeedMatch(1)"
      >
        ↓
      </button>
      <button
        type="button"
        class="icon-btn compact"
        title="清除 Speed Search (Esc)"
        @click.stop="clearSpeedSearch"
      >
        ×
      </button>
    </div>

    <div ref="treeBodyRef" class="tw-body">
      <!-- Pinned Favorite Tables / Keys -->
      <div v-if="favorites && favorites.length > 0" class="favorites-section">
        <div
          class="tree-row project-tree-row"
          @click="favoritesCollapsed = !favoritesCollapsed"
        >
          <span class="tree-chevron">{{ favoritesCollapsed ? '›' : '▾' }}</span>
          <span class="tree-label" style="font-weight: 600">{{ t('treeFavorites') }}</span>
          <span class="pill pill-neutral">{{ favorites.length }}</span>
        </div>
        <div v-if="!favoritesCollapsed">
          <div
            v-for="fav in favorites"
            :key="`fav-${fav.profileId}-${fav.dbName}-${fav.tableName}`"
            class="tree-row favorite-row"
            style="padding-left: 22px"
            :title="`${profileOfFavorite(fav.profileId)?.name || fav.profileId} / ${fav.dbName}.${fav.tableName}`"
            :data-speed-label="fav.tableName"
            @click="handleFavoriteClick(fav)"
            @dblclick="handleFavoriteDblClick(fav)"
          >
            <span class="tree-label">{{ fav.tableName }}</span>
            <span
              v-if="!fav.isRedis && isViewByName(fav.profileId, fav.dbName, fav.tableName)"
              class="tree-view-badge"
            >
              视图
            </span>
            <span class="tree-meta">{{ fav.dbName }}</span>
            <span class="tree-hover-actions" @click.stop>
              <button
                class="icon-btn compact"
                title="查询前100行 / 读取 Key"
                @click="handleFavoriteDblClick(fav)"
              >
                查表
              </button>
              <button
                class="icon-btn compact"
                title="取消收藏"
                @click="handleFavoriteToggle(fav)"
              >
                ×
              </button>
            </span>
          </div>
        </div>
      </div>

      <div v-if="visibleProjects.length === 0" class="empty-state">
        <div>{{ t('treeEmptyMatch') }}</div>
        <div style="display: flex; gap: 6px; margin-top: 8px; flex-wrap: wrap">
          <button class="btn btn-primary btn-sm" @click="emit('new-project')">
            {{ t('newProject') }}
          </button>
        </div>
      </div>

      <!-- Root Level: Collapsible Workspace Projects -->
      <div v-for="proj in visibleProjects" :key="proj.id" style="margin-bottom: 4px">
        <div
          class="tree-row project-tree-row"
          :class="{
            'project-active': proj.id === activeProjectId,
            selected: selectedNodeKey === `proj:${proj.id}`,
          }"
          :title="proj.description || proj.name"
          @click="
            selectedNodeKey = `proj:${proj.id}`;
            emit('toggle-project', proj);
          "
          @contextmenu="openProjectContext($event, proj)"
        >
          <span class="tree-chevron">{{ expandedProjects[proj.id] ? '▾' : '›' }}</span>
          <span
            class="project-dot"
            :style="{ background: proj.color || 'var(--accent)', width: '7px', height: '7px' }"
          />
          <span class="tree-label" style="font-weight: 600">{{ proj.name }}</span>
          <span class="tree-meta">{{ connectionsInProject(proj.id).length }}</span>
          <span class="tree-hover-actions" @click.stop>
            <button
              class="icon-btn compact"
              title="在此项目新建数据源"
              @click="emit('new-connection', proj.id)"
            >
              + 连接
            </button>
            <button
              class="icon-btn compact"
              title="编辑项目"
              @click="emit('edit-project', proj)"
            >
              编辑
            </button>
          </span>
        </div>

        <!-- Project's Data Sources -->
        <div v-if="expandedProjects[proj.id]">
          <div
            v-if="connectionsInProject(proj.id).length === 0"
            style="
              padding: 4px 8px 6px 28px;
              font-size: 11.5px;
              color: var(--text-muted);
              display: flex;
              align-items: center;
              gap: 6px;
            "
          >
            <span>暂无数据源</span>
            <button
              class="conn-link-btn"
              style="font-size: 11.5px"
              @click="emit('new-connection', proj.id)"
            >
              + 添加
            </button>
          </div>

          <template v-for="entry in projectTreeEntries(proj.id)" :key="entry.key">
            <div
              v-if="entry.kind === 'folder'"
              class="tree-row tree-conn-folder-row"
              :style="{
                paddingLeft: `${18 + entry.depth * 14}px`,
                borderLeft: `3px solid ${entry.ribbonColor}`,
              }"
              :title="`连接目录：${entry.path}（${entry.totalCount} 个数据源）`"
              @click="toggleConnectionFolder(proj.id, entry.path)"
            >
              <span class="tree-chevron">
                {{ isConnectionFolderExpanded(proj.id, entry.path) ? '▾' : '›' }}
              </span>
              <span class="tree-prefix-badge">DIR</span>
              <span class="tree-label" style="font-weight: 600">{{ entry.name }}</span>
              <span class="tree-meta">{{ entry.totalCount }}</span>
            </div>

          <div v-else v-for="p in [entry.profile]" :key="p.id">
            <div
              class="tree-row"
              :style="{
                paddingLeft: `${18 + entry.depth * 14}px`,
                borderLeft: `3px solid ${entry.ribbonColor}`,
              }"
              :class="{ selected: selectedNodeKey === `p:${p.id}` || activeProfileId === p.id }"
              @click="
                selectedNodeKey = `p:${p.id}`;
                emit('toggle-profile', p);
              "
              @contextmenu="openProfileContext($event, p)"
            >
              <span class="tree-chevron">{{ expandedProfiles[p.id] ? '▾' : '›' }}</span>
              <span
                v-if="profileColorTag(p)"
                class="profile-color-tag-dot"
                :style="{ background: profileColorTag(p) ?? undefined }"
                :title="`自定义色标: ${profileColorTag(p)}`"
              />
              <span
                class="conn-status-dot"
                :class="connStatusClass(p.id)"
                :title="connStatusTitle(p)"
              />
              <span class="tree-label" style="font-weight: 500">{{ p.name }}</span>
              <span
                v-if="isPacerManagedProfile(p)"
                class="pill"
                style="font-size: 9px; padding: 0 5px; flex-shrink: 0; background: var(--accent-soft); color: var(--accent)"
                title="Pacer 服务端纳管代理：免客户端驱动、服务端热换驱动即时生效、字段自动脱敏、写操作自动转审批工单"
              >
                服务端代理
              </span>
              <span
                v-else-if="isHybridServerProxyProfile(p)"
                class="pill"
                style="font-size: 9px; padding: 0 5px; flex-shrink: 0; background: var(--accent-soft); color: var(--accent)"
                title="已开启 Pacer 服务端纳管代理通道：免本地驱动、服务端热换驱动免重装客户端（右键可一键切回本地直连）"
              >
                服务端代理
              </span>
              <span
                v-if="!isServerProxiedProfile(p) && getLocalDriverBadgeInfo(p)"
                class="pill"
                :style="
                  getLocalDriverBadgeInfo(p)?.mode === 'jdbc'
                    ? 'font-size: 9px; padding: 0 5px; flex-shrink: 0; background: var(--dev-bg); color: var(--dev)'
                    : 'font-size: 9px; padding: 0 5px; flex-shrink: 0; background: var(--test-bg); color: var(--test)'
                "
                :title="getLocalDriverBadgeInfo(p)?.detail"
              >
                {{ getLocalDriverBadgeInfo(p)?.label }}
              </span>
              <span
                v-if="!isServerProxiedProfile(p) && localInstanceBindings?.[p.id]"
                class="pill"
                style="font-size: 9px; padding: 0 5px; flex-shrink: 0; background: var(--dev-bg); color: var(--dev)"
                title="本地直连已关联至治理平台实例：支持一键校验、提单审核与非生产免审留痕"
              >
                联审
              </span>
              <span
                v-if="activeConnectedIds?.includes(p.id)"
                class="pill pill-dev"
                style="font-size: 9px; padding: 0 5px; flex-shrink: 0"
                title="活跃连接会话与连接池已建立"
              >
                LIVE
              </span>
              <span
                v-if="p.env === 'PROD' || p.env === 'TEST' || p.env === 'SIT' || p.env === 'UAT'"
                class="pill"
                :class="p.env === 'PROD' ? 'pill-prod' : 'pill-test'"
                style="font-size: 9px; padding: 0 5px; flex-shrink: 0"
              >
                {{ p.env }}
              </span>
              <span class="tree-meta">{{ engineShort(p.dbType) }}</span>
              <span class="tree-hover-actions" @click.stop>
                <button class="icon-btn compact" title="刷新数据库列表" @click="emit('refresh-profile', p)">
                  刷新
                </button>
                <button
                  class="icon-btn compact"
                  :title="p.mode?.kind === 'pacerManaged' ? '查看 Pacer 平台托管连接状态' : t('btnEdit')"
                  @click="emit('edit-profile', p)"
                >
                  {{ p.mode?.kind === 'pacerManaged' ? '平台' : '编辑' }}
                </button>
              </span>
            </div>

            <!-- Databases / Schemas -->
            <div v-if="expandedProfiles[p.id] && databasesByProfile[p.id]">
              <div
                v-if="databasesByProfile[p.id].length === 0"
                class="tree-row"
                style="padding-left: 34px; color: var(--text-muted); font-size: 11.5px; cursor: default"
              >
                <span class="tree-label">暂无可见架构（请检查架构筛选规则）</span>
                <button
                  type="button"
                  class="icon-btn compact"
                  title="打开连接配置编辑架构筛选规则"
                  @click.stop="emit('edit-profile', p)"
                >
                  编辑架构
                </button>
              </div>
              <div v-for="db in databasesByProfile[p.id]" :key="db.name">
                <div
                  class="tree-row"
                  :data-speed-label="db.name"
                  :data-node-key="`d:${p.id}:${db.name}`"
                  :style="{
                    paddingLeft: '34px',
                    borderLeft: objectColorPresetFor(dbColorKey(p.id, db.name))
                      ? `3px solid ${objectColorPresetFor(dbColorKey(p.id, db.name))?.color}`
                      : undefined,
                    background: objectColorPresetFor(dbColorKey(p.id, db.name))?.bg,
                  }"
                  :class="{
                    selected:
                      selectedNodeKey === `d:${p.id}:${db.name}` ||
                      (activeProfileId === p.id && activeDbName === db.name),
                  }"
                  @click="
                    selectedNodeKey = `d:${p.id}:${db.name}`;
                    emit('toggle-database', p, db.name);
                  "
                  @contextmenu="openDatabaseContext($event, p, db.name)"
                >
                  <span class="tree-chevron">{{ expandedDatabases[`${p.id}:${db.name}`] ? '▾' : '›' }}</span>
                  <span
                    v-if="objectColorPresetFor(dbColorKey(p.id, db.name))"
                    class="tree-obj-color-dot"
                    :style="{ background: objectColorPresetFor(dbColorKey(p.id, db.name))?.color }"
                  />
                  <span class="tree-label">{{ db.name }}</span>
                  <span class="tree-meta">{{ db.tableCount ?? '' }}</span>
                  <span class="tree-hover-actions" @click.stop>
                    <button
                      class="icon-btn compact"
                      title="刷新此库表与对象列表"
                      @click="
                        emit('refresh-database', p, db.name);
                        ensureDbExtraLoaded(p.id, db.name, true);
                      "
                    >
                      刷新
                    </button>
                    <button
                      class="icon-btn compact"
                      title="在此库新建查询控制台"
                      @click="emit('new-console-for-db', p, db.name)"
                    >
                      查询
                    </button>
                  </span>
                </div>

                <!-- Tables / Redis Namespaces -->
                <div v-if="expandedDatabases[`${p.id}:${db.name}`]">
                  <div
                    v-if="isRedisProfile(p)"
                    style="display: flex; align-items: center; gap: 4px; padding: 3px 8px 3px 46px; font-size: 11px; color: var(--text-secondary)"
                  >
                    <button
                      class="tree-filter-chip"
                      :class="{ active: redisTreeMode }"
                      @click="redisTreeMode = true"
                    >
                      树形
                    </button>
                    <button
                      class="tree-filter-chip"
                      :class="{ active: !redisTreeMode }"
                      @click="redisTreeMode = false"
                    >
                      平铺
                    </button>
                    <select
                      v-if="redisTreeMode"
                      v-model="redisDelimiter"
                      class="field"
                      style="width: auto; padding: 0 5px; font-size: 11px; height: 22px"
                      title="Redis 命名空间分隔符"
                    >
                      <option value=":">:</option>
                      <option value="/">/</option>
                      <option value=".">.</option>
                    </select>
                    <button
                      class="icon-btn compact"
                      title="扫描 Top 20 大 Key (MEMORY USAGE)"
                      @click="emit('redis-prefix-action', 'bigkeys', p, db.name, '')"
                    >
                      大Key
                    </button>
                  </div>

                  <template v-if="isRedisProfile(p) && redisTreeMode">
                    <template v-for="item in flattenedRedisNodes(p.id, db.name)" :key="item.node.id">
                      <div
                        v-if="item.node.isFolder"
                        class="tree-row"
                        :style="{ paddingLeft: `${48 + item.depth * 14}px` }"
                        @click="toggleRedisFolder(p.id, db.name, item.node.id)"
                        @contextmenu="openRedisFolderContext($event, p, db.name, item.node.prefix)"
                      >
                        <span class="tree-chevron">
                          {{ expandedRedisFolders[`${p.id}:${db.name}:${item.node.id}`] ? '▾' : '›' }}
                        </span>
                        <span class="tree-label" style="font-weight: 500">{{ item.node.label }}</span>
                        <span class="tree-meta">{{ item.node.keyCount }}</span>
                      </div>
                      <div
                        v-else-if="item.node.meta"
                        class="tree-row"
                        :style="{ paddingLeft: `${52 + item.depth * 14}px` }"
                        :class="{ selected: selectedNodeKey === `t:${p.id}:${db.name}:${item.node.meta.name}` }"
                        @click="
                          selectedNodeKey = `t:${p.id}:${db.name}:${item.node.meta!.name}`;
                          emit('select-table', p, db.name, item.node.meta!.name);
                          emit('toggle-table', p, db.name, item.node.meta!.name);
                        "
                        @dblclick="emit('query-top100', p, db.name, item.node.meta!.name)"
                        @contextmenu="openTableContext($event, p, db.name, item.node.meta!.name)"
                      >
                        <span class="tree-label">
                          {{ item.node.prefix ? item.node.meta.name.slice(item.node.prefix.length) : item.node.meta.name }}
                        </span>
                        <span class="tree-meta">
                          {{ [item.node.meta.tableType, item.node.meta.engine].filter(Boolean).join(' · ') }}
                        </span>
                      </div>
                    </template>
                  </template>

                  <template v-else>
                    <!-- Base Tables Group -->
                    <div
                      v-if="
                        objectFilter !== 'view' &&
                        (filterBaseTables(p.id, db.name).length > 0 ||
                          (filterViewTables(p.id, db.name).length === 0 && !search.trim()))
                      "
                    >
                      <div
                        class="tree-row tree-group-row"
                        style="padding-left: 46px"
                        @click="toggleTablesGroup(`${p.id}:${db.name}`)"
                        @contextmenu="openTablesGroupContext($event, p, db.name)"
                      >
                        <span class="tree-chevron">
                          {{ isTablesGroupExpanded(`${p.id}:${db.name}`) ? '▾' : '›' }}
                        </span>
                        <span class="tree-label">
                          表 ({{ filterBaseTables(p.id, db.name).length }})
                        </span>
                      </div>

                      <div v-if="isTablesGroupExpanded(`${p.id}:${db.name}`)">
                        <div
                          v-if="filterBaseTables(p.id, db.name).length === 0"
                          class="tree-row"
                          style="padding-left: 62px; color: var(--text-muted); font-size: 11.5px"
                        >
                          <span>暂无数据表</span>
                        </div>

                        <template v-for="node in groupedBaseTableNodes(p.id, db.name)" :key="node.id">
                          <!-- Virtual Prefix Folder (e.g. sys_*, ord_*) -->
                          <div v-if="node.kind === 'group' && node.tables">
                            <div
                              class="tree-row tree-prefix-folder-row"
                              style="padding-left: 56px"
                              :data-speed-label="node.label"
                              :data-node-key="`pg:${p.id}:${db.name}:${node.id}`"
                              @click="togglePrefixGroup(`${p.id}:${db.name}:${node.id}`)"
                            >
                              <span class="tree-chevron">
                                {{ isPrefixGroupExpanded(`${p.id}:${db.name}:${node.id}`) ? '▾' : '›' }}
                              </span>
                              <span class="tree-prefix-badge">GRP</span>
                              <span class="tree-label" style="font-weight: 600">{{ node.label }}</span>
                              <span class="tree-meta">{{ node.tables.length }} 张表</span>
                            </div>

                            <div v-if="isPrefixGroupExpanded(`${p.id}:${db.name}:${node.id}`)">
                              <div v-for="tbl in node.tables" :key="`ptbl-${tbl.name}`">
                                <div
                                  class="tree-row"
                                  :data-speed-label="tbl.name"
                                  :data-node-key="`t:${p.id}:${db.name}:${tbl.name}`"
                                  :style="{
                                    paddingLeft: '70px',
                                    borderLeft: objectColorPresetFor(tableColorKey(p.id, db.name, tbl.name))
                                      ? `3px solid ${objectColorPresetFor(tableColorKey(p.id, db.name, tbl.name))?.color}`
                                      : undefined,
                                    background: objectColorPresetFor(tableColorKey(p.id, db.name, tbl.name))?.bg,
                                  }"
                                  :class="{
                                    selected: selectedNodeKey === `t:${p.id}:${db.name}:${tbl.name}`,
                                    'tree-row-pinned': isFavorited(p.id, db.name, tbl.name),
                                  }"
                                  :draggable="!isRedisProfile(p)"
                                  :title="
                                    [
                                      tbl.name,
                                      tableDisplayComment(p.id, db.name, tbl),
                                      tableDisplayRows(p.id, db.name, tbl) ? `估算行数: ${tableDisplayRows(p.id, db.name, tbl)}` : '',
                                    ]
                                      .filter(Boolean)
                                      .join(' · ')
                                  "
                                  @dragstart="!isRedisProfile(p) && onDragTableStart($event, p, db.name, tbl.name)"
                                  @click="
                                    selectedNodeKey = `t:${p.id}:${db.name}:${tbl.name}`;
                                    emit('select-table', p, db.name, tbl.name);
                                    emit('toggle-table', p, db.name, tbl.name);
                                  "
                                  @dblclick="emit('query-top100', p, db.name, tbl.name)"
                                  @contextmenu="openTableContext($event, p, db.name, tbl.name)"
                                >
                                  <span class="tree-chevron">
                                    {{ expandedTables[`${p.id}:${db.name}:${tbl.name}`] ? '▾' : '›' }}
                                  </span>
                                  <span
                                    v-if="objectColorPresetFor(tableColorKey(p.id, db.name, tbl.name))"
                                    class="tree-obj-color-dot"
                                    :style="{ background: objectColorPresetFor(tableColorKey(p.id, db.name, tbl.name))?.color }"
                                  />
                                  <button
                                    type="button"
                                    class="tree-star-btn"
                                    :class="{ active: isFavorited(p.id, db.name, tbl.name) }"
                                    :title="isFavorited(p.id, db.name, tbl.name) ? '取消置顶收藏' : '星标置顶收藏'"
                                    @click.stop="emit('toggle-favorite', p, db.name, tbl.name)"
                                  >
                                    {{ isFavorited(p.id, db.name, tbl.name) ? '★' : '☆' }}
                                  </button>
                                  <span class="tree-label">{{ tbl.name }}</span>
                                  <span
                                    v-if="tableDisplayComment(p.id, db.name, tbl) && !isRedisProfile(p)"
                                    class="tree-col-comment"
                                  >
                                    {{ tableDisplayComment(p.id, db.name, tbl) }}
                                  </span>
                                  <span class="tree-meta">{{ tableDisplayRows(p.id, db.name, tbl) }}</span>
                                  <span class="tree-hover-actions" @click.stop>
                                    <button
                                      class="icon-btn compact"
                                      :title="t('ctxQueryTop100')"
                                      @click="emit('query-top100', p, db.name, tbl.name)"
                                    >
                                      查表
                                    </button>
                                    <button
                                      class="icon-btn compact"
                                      :title="t('ctxViewDdl')"
                                      @click="emit('view-ddl', p, db.name, tbl.name)"
                                    >
                                      DDL
                                    </button>
                                  </span>
                                </div>

                                <div v-if="expandedTables[`${p.id}:${db.name}:${tbl.name}`]">
                                  <div
                                    v-for="col in columnsByKey[`${p.id}:${db.name}:${tbl.name}`] ?? []"
                                    :key="col.name"
                                    class="tree-row"
                                    style="padding-left: 88px"
                                    :data-speed-label="`${tbl.name}.${col.name}`"
                                    draggable="true"
                                    @dragstart="onDragColumnStart($event, p, db.name, tbl.name, col.name)"
                                    @dblclick="emit('copy-text', col.name)"
                                  >
                                    <span v-if="col.isPrimaryKey" class="tree-kind-tag pk">PK</span>
                                    <span class="tree-label">{{ col.name }}</span>
                                    <span v-if="col.comment" class="tree-col-comment">{{ col.comment }}</span>
                                    <span class="tree-meta">{{ col.dataType }}</span>
                                  </div>
                                </div>
                              </div>
                            </div>
                          </div>

                          <!-- Standard Flat Table Row -->
                          <div v-else-if="node.table" :key="`tbl-${node.table.name}`">
                            <div
                              class="tree-row"
                              :data-speed-label="node.table.name"
                              :data-node-key="`t:${p.id}:${db.name}:${node.table.name}`"
                              :style="{
                                paddingLeft: '58px',
                                borderLeft: objectColorPresetFor(tableColorKey(p.id, db.name, node.table.name))
                                  ? `3px solid ${objectColorPresetFor(tableColorKey(p.id, db.name, node.table.name))?.color}`
                                  : undefined,
                                background: objectColorPresetFor(tableColorKey(p.id, db.name, node.table.name))?.bg,
                              }"
                              :class="{
                                selected: selectedNodeKey === `t:${p.id}:${db.name}:${node.table.name}`,
                                'tree-row-pinned': isFavorited(p.id, db.name, node.table.name),
                              }"
                              :draggable="!isRedisProfile(p)"
                              :title="
                                [
                                  node.table.name,
                                  tableDisplayComment(p.id, db.name, node.table),
                                  tableDisplayRows(p.id, db.name, node.table) ? `估算行数: ${tableDisplayRows(p.id, db.name, node.table)}` : '',
                                  !isRedisProfile(p) ? '可拖拽到 SQL 编辑器插入表名（按住 Shift 插入 SELECT *）' : '',
                                ]
                                  .filter(Boolean)
                                  .join(' · ')
                              "
                              @dragstart="!isRedisProfile(p) && onDragTableStart($event, p, db.name, node.table.name)"
                              @click="
                                selectedNodeKey = `t:${p.id}:${db.name}:${node.table.name}`;
                                emit('select-table', p, db.name, node.table.name);
                                emit('toggle-table', p, db.name, node.table.name);
                              "
                              @dblclick="emit('query-top100', p, db.name, node.table.name)"
                              @contextmenu="openTableContext($event, p, db.name, node.table.name)"
                            >
                              <span class="tree-chevron">
                                {{ expandedTables[`${p.id}:${db.name}:${node.table.name}`] ? '▾' : '›' }}
                              </span>
                              <span
                                v-if="objectColorPresetFor(tableColorKey(p.id, db.name, node.table.name))"
                                class="tree-obj-color-dot"
                                :style="{ background: objectColorPresetFor(tableColorKey(p.id, db.name, node.table.name))?.color }"
                              />
                              <button
                                type="button"
                                class="tree-star-btn"
                                :class="{ active: isFavorited(p.id, db.name, node.table.name) }"
                                :title="isFavorited(p.id, db.name, node.table.name) ? '取消置顶收藏' : '星标置顶收藏'"
                                @click.stop="emit('toggle-favorite', p, db.name, node.table.name)"
                              >
                                {{ isFavorited(p.id, db.name, node.table.name) ? '★' : '☆' }}
                              </button>
                              <span class="tree-label">{{ node.table.name }}</span>
                              <span
                                v-if="tableDisplayComment(p.id, db.name, node.table) && !isRedisProfile(p)"
                                class="tree-col-comment"
                              >
                                {{ tableDisplayComment(p.id, db.name, node.table) }}
                              </span>
                              <span class="tree-meta">
                                {{
                                  isRedisProfile(p)
                                    ? [node.table.tableType, node.table.engine].filter(Boolean).join(' · ')
                                    : tableDisplayRows(p.id, db.name, node.table)
                                }}
                              </span>
                              <span class="tree-hover-actions" @click.stop>
                                <button
                                  class="icon-btn compact"
                                  :title="isRedisProfile(p) ? '读取键值 (GET / HGETALL / LRANGE ...)' : t('ctxQueryTop100')"
                                  @click="emit('query-top100', p, db.name, node.table.name)"
                                >
                                  查表
                                </button>
                                <button
                                  class="icon-btn compact"
                                  :title="isRedisProfile(p) ? '查看 Key 详细信息与命令模板' : t('ctxViewDdl')"
                                  @click="emit('view-ddl', p, db.name, node.table.name)"
                                >
                                  {{ isRedisProfile(p) ? 'INFO' : 'DDL' }}
                                </button>
                              </span>
                            </div>

                            <!-- Columns, Indexes & Foreign Keys -->
                            <div v-if="expandedTables[`${p.id}:${db.name}:${node.table.name}`]">
                              <div
                                v-for="col in columnsByKey[`${p.id}:${db.name}:${node.table.name}`] ?? []"
                                :key="col.name"
                                class="tree-row"
                                style="padding-left: 76px"
                                :data-speed-label="`${node.table.name}.${col.name}`"
                                :draggable="!isRedisProfile(p)"
                                :title="[col.name, col.dataType, col.isPrimaryKey ? 'PK' : '', col.nullable ? 'NULL' : 'NOT NULL', col.comment ? `注释: ${col.comment}` : '', '双击复制 · 拖拽插入到 SQL 编辑器'].filter(Boolean).join('\n')"
                                @dragstart="!isRedisProfile(p) && onDragColumnStart($event, p, db.name, node.table.name, col.name)"
                                @dblclick="emit('copy-text', col.name)"
                              >
                                <span v-if="col.isPrimaryKey" class="tree-kind-tag pk">PK</span>
                                <span class="tree-label">{{ col.name }}</span>
                                <span v-if="col.comment" class="tree-col-comment">{{ col.comment }}</span>
                                <span class="tree-meta">{{ col.dataType }}</span>
                              </div>

                              <div
                                v-for="idx in indexesByKey[`${p.id}:${db.name}:${node.table.name}`] ?? []"
                                :key="`idx-${idx.name}`"
                                class="tree-row"
                                style="padding-left: 76px"
                              >
                                <span class="tree-kind-tag idx">IDX</span>
                                <span class="tree-label" style="color: var(--text-secondary)">
                                  {{ idx.name }}
                                </span>
                                <span class="tree-meta">{{ idx.columns.join(',') }}</span>
                              </div>

                              <div
                                v-for="fk in foreignKeysByKey?.[`${p.id}:${db.name}:${node.table.name}`] ?? []"
                                :key="`fk-${fk.name}-${fk.columnName}`"
                                class="tree-row"
                                style="padding-left: 76px"
                                :title="`外键 ${fk.name}: ${fk.columnName} -> ${fk.referencedTable}.${fk.referencedColumn}`"
                              >
                                <span class="tree-kind-tag fk">FK</span>
                                <span class="tree-label" style="color: var(--accent)">
                                  {{ fk.columnName }}
                                </span>
                                <span class="tree-meta">→ {{ fk.referencedTable }}.{{ fk.referencedColumn }}</span>
                              </div>
                            </div>
                          </div>
                        </template>
                        <div
                          v-if="filterBaseTables(p.id, db.name).length > tableLimitForDb(`${p.id}:${db.name}`)"
                          style="display: flex; align-items: center; gap: 6px; padding: 4px 8px 6px 60px"
                        >
                          <button
                            class="icon-btn compact"
                            @click="showMoreTablesForDb(`${p.id}:${db.name}`, filterBaseTables(p.id, db.name).length, false)"
                          >
                            显示更多（剩余 {{ filterBaseTables(p.id, db.name).length - tableLimitForDb(`${p.id}:${db.name}`) }} 张表）
                          </button>
                          <button
                            class="icon-btn compact"
                            @click="showMoreTablesForDb(`${p.id}:${db.name}`, filterBaseTables(p.id, db.name).length, true)"
                          >
                            全部
                          </button>
                        </div>
                      </div>
                    </div>

                    <!-- Dedicated Views Group -->
                    <div
                      v-if="
                        objectFilter !== 'table' &&
                        (filterRegularViewTables(p.id, db.name).length > 0 || objectFilter === 'view')
                      "
                    >
                      <div
                        class="tree-row tree-group-row tree-group-view"
                        style="padding-left: 46px"
                        @click="toggleViewsGroup(`${p.id}:${db.name}`)"
                        @contextmenu="openViewsGroupContext($event, p, db.name)"
                      >
                        <span class="tree-chevron">
                          {{ isViewsGroupExpanded(`${p.id}:${db.name}`) ? '▾' : '›' }}
                        </span>
                        <span class="tree-label">
                          视图 ({{ filterRegularViewTables(p.id, db.name).length }})
                        </span>
                      </div>

                      <div v-if="isViewsGroupExpanded(`${p.id}:${db.name}`)">
                        <div
                          v-if="filterRegularViewTables(p.id, db.name).length === 0"
                          class="tree-row"
                          style="padding-left: 62px; color: var(--text-muted); font-size: 11.5px"
                        >
                          <span>暂无视图</span>
                        </div>
                        <div v-for="tbl in filterRegularViewTables(p.id, db.name)" :key="`view-${tbl.name}`">
                          <div
                            class="tree-row tree-row-view"
                            style="padding-left: 58px"
                            :data-speed-label="tbl.name"
                            :data-node-key="`t:${p.id}:${db.name}:${tbl.name}`"
                            :class="{ selected: selectedNodeKey === `t:${p.id}:${db.name}:${tbl.name}` }"
                            draggable="true"
                            :title="`${tbl.name}（视图 · 只读 · 可拖拽到编辑器）${tbl.comment ? ` — ${tbl.comment}` : ''}`"
                            @dragstart="onDragTableStart($event, p, db.name, tbl.name)"
                            @click="
                              selectedNodeKey = `t:${p.id}:${db.name}:${tbl.name}`;
                              emit('select-table', p, db.name, tbl.name);
                              emit('toggle-table', p, db.name, tbl.name);
                            "
                            @dblclick="emit('query-top100', p, db.name, tbl.name)"
                            @contextmenu="openTableContext($event, p, db.name, tbl.name)"
                          >
                            <span class="tree-chevron">
                              {{ expandedTables[`${p.id}:${db.name}:${tbl.name}`] ? '▾' : '›' }}
                            </span>
                            <span class="tree-label">{{ tbl.name }}</span>
                            <span class="tree-view-badge">视图</span>
                            <span class="tree-hover-actions" @click.stop>
                              <button
                                class="icon-btn compact"
                                :title="t('ctxQueryTop100')"
                                @click="emit('query-top100', p, db.name, tbl.name)"
                              >
                                查表
                              </button>
                              <button
                                class="icon-btn compact"
                                title="查看视图定义 (DDL)"
                                @click="emit('view-ddl', p, db.name, tbl.name)"
                              >
                                DDL
                              </button>
                            </span>
                          </div>

                          <!-- View Columns -->
                          <div v-if="expandedTables[`${p.id}:${db.name}:${tbl.name}`]">
                            <div
                              v-for="col in columnsByKey[`${p.id}:${db.name}:${tbl.name}`] ?? []"
                              :key="col.name"
                              class="tree-row"
                              style="padding-left: 76px"
                              :data-speed-label="`${tbl.name}.${col.name}`"
                              draggable="true"
                              title="双击复制 · 拖拽插入到 SQL 编辑器"
                              @dragstart="onDragColumnStart($event, p, db.name, tbl.name, col.name)"
                              @dblclick="emit('copy-text', col.name)"
                            >
                              <span class="tree-label">{{ col.name }}</span>
                              <span class="tree-meta">{{ col.dataType }}</span>
                            </div>
                          </div>
                        </div>
                      </div>
                    </div>

                    <!-- Dedicated Materialized Views Group -->
                    <div
                      v-if="!isRedisProfile(p) && materializedViewsForDb(p.id, db.name).length > 0"
                    >
                      <div
                        class="tree-row tree-group-row"
                        style="padding-left: 46px"
                        @click="expandedMatViewsGroup[`${p.id}:${db.name}`] = !expandedMatViewsGroup[`${p.id}:${db.name}`]"
                      >
                        <span class="tree-chevron">
                          {{ expandedMatViewsGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                        </span>
                        <span class="tree-label">
                          物化视图 ({{ materializedViewsForDb(p.id, db.name).length }})
                        </span>
                      </div>
                      <div v-if="expandedMatViewsGroup[`${p.id}:${db.name}`]">
                        <div
                          v-for="mv in materializedViewsForDb(p.id, db.name)"
                          :key="`mv-${mv.name}`"
                          class="tree-row tree-row-view"
                          style="padding-left: 62px"
                          :data-speed-label="mv.name"
                          :data-node-key="`mv:${p.id}:${db.name}:${mv.name}`"
                          :title="`物化视图 ${mv.name}${mv.comment ? ` — ${mv.comment}` : ''}（右键可一键刷新）`"
                          @click="
                            selectedNodeKey = `mv:${p.id}:${db.name}:${mv.name}`;
                            emit('select-table', p, db.name, mv.name);
                          "
                          @dblclick="emit('query-top100', p, db.name, mv.name)"
                          @contextmenu="openTableContext($event, p, db.name, mv.name, true)"
                        >
                          <span class="tree-mview-badge">MV</span>
                          <span class="tree-label">{{ mv.name }}</span>
                          <span class="tree-hover-actions" @click.stop>
                            <button
                              class="icon-btn compact"
                              title="一键刷新物化视图 (REFRESH MATERIALIZED VIEW)"
                              @click="emit('refresh-materialized-view', p, db.name, mv.name)"
                            >
                              刷新
                            </button>
                            <button
                              class="icon-btn compact"
                              title="查看物化视图 DDL"
                              @click="emit('view-ddl', p, db.name, mv.name)"
                            >
                              DDL
                            </button>
                          </span>
                        </div>
                      </div>
                    </div>
                  </template>

                  <!-- Stored Procedures & Functions Group -->
                  <div
                    v-if="
                      !isRedisProfile(p) &&
                      routinesOnlyForDb(p.id, db.name).length > 0
                    "
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="toggleRoutinesGroup(`${p.id}:${db.name}`)"
                    >
                      <span class="tree-chevron">
                        {{ expandedRoutinesGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        存储过程 &amp; 函数 ({{ routinesOnlyForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedRoutinesGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="rt in routinesOnlyForDb(p.id, db.name)"
                        :key="`rt-${rt.kind}-${rt.name}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :title="`${rt.kind}: ${rt.name}${rt.comment ? ` — ${rt.comment}` : ''}（右键可直接生成调用/填参执行模板）`"
                        @click="emit('inspect-routine', p, db.name, rt)"
                        @contextmenu="openRoutineContext($event, p, db.name, rt)"
                      >
                        <span class="tree-routine-tag">{{ rt.kind.slice(0, 4) }}</span>
                        <span class="tree-label">{{ rt.name }}</span>
                        <span class="tree-meta">{{ rt.returnType || '' }}</span>
                        <span class="tree-hover-actions" @click.stop>
                          <button
                            class="icon-btn compact"
                            title="生成调用 / 填参执行模板"
                            @click="emitCallRoutineTemplate(p, db.name, rt)"
                          >
                            调用
                          </button>
                        </span>
                      </div>
                    </div>
                  </div>

                  <!-- Triggers Group -->
                  <div
                    v-if="!isRedisProfile(p) && triggersForDb(p.id, db.name).length > 0"
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="expandedTriggersGroup[`${p.id}:${db.name}`] = !expandedTriggersGroup[`${p.id}:${db.name}`]"
                    >
                      <span class="tree-chevron">
                        {{ expandedTriggersGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        触发器 ({{ triggersForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedTriggersGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="tr in triggersForDb(p.id, db.name)"
                        :key="`tr-${tr.name}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :title="`触发器 ${tr.name} (${tr.timing} ${tr.event}${tr.tableName ? ` ON ${tr.tableName}` : ''})`"
                        @click="
                          emit('inspect-extra-object', {
                            profile: p,
                            dbName: db.name,
                            kind: 'trigger',
                            name: tr.name,
                            definition: tr.definition,
                            tableName: tr.tableName,
                          })
                        "
                        @contextmenu="
                          openExtraObjectContext($event, p, db.name, {
                            kind: 'trigger',
                            name: tr.name,
                            definition: tr.definition,
                            tableName: tr.tableName,
                          })
                        "
                      >
                        <span class="tree-extra-tag trg">TRG</span>
                        <span class="tree-label">{{ tr.name }}</span>
                        <span class="tree-meta">{{ tr.tableName || `${tr.timing} ${tr.event}`.trim() }}</span>
                      </div>
                    </div>
                  </div>

                  <!-- Scheduled Events Group -->
                  <div
                    v-if="!isRedisProfile(p) && eventsForDb(p.id, db.name).length > 0"
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="expandedEventsGroup[`${p.id}:${db.name}`] = !expandedEventsGroup[`${p.id}:${db.name}`]"
                    >
                      <span class="tree-chevron">
                        {{ expandedEventsGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        定时事件 ({{ eventsForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedEventsGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="ev in eventsForDb(p.id, db.name)"
                        :key="`ev-${ev.name}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :title="`定时事件 ${ev.name} · 计划: ${ev.schedule} · 状态: ${ev.status}`"
                        @click="
                          emit('inspect-extra-object', {
                            profile: p,
                            dbName: db.name,
                            kind: 'event',
                            name: ev.name,
                            definition: ev.definition,
                          })
                        "
                        @contextmenu="
                          openExtraObjectContext($event, p, db.name, {
                            kind: 'event',
                            name: ev.name,
                            definition: ev.definition,
                          })
                        "
                      >
                        <span class="tree-extra-tag evt">EVT</span>
                        <span class="tree-label">{{ ev.name }}</span>
                        <span class="tree-meta">{{ ev.schedule || ev.status }}</span>
                      </div>
                    </div>
                  </div>

                  <!-- Sequences Group -->
                  <div
                    v-if="!isRedisProfile(p) && sequencesForDb(p.id, db.name).length > 0"
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="expandedSequencesGroup[`${p.id}:${db.name}`] = !expandedSequencesGroup[`${p.id}:${db.name}`]"
                    >
                      <span class="tree-chevron">
                        {{ expandedSequencesGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        序列 ({{ sequencesForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedSequencesGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="sq in sequencesForDb(p.id, db.name)"
                        :key="`seq-${sq.name}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :title="`序列 ${sq.name}${sq.currentValue ? ` · 当前值: ${sq.currentValue}` : ''}${sq.incrementBy ? ` · 步长: ${sq.incrementBy}` : ''}`"
                        @click="
                          emit('inspect-extra-object', {
                            profile: p,
                            dbName: db.name,
                            kind: 'sequence',
                            name: sq.name,
                          })
                        "
                        @contextmenu="
                          openExtraObjectContext($event, p, db.name, {
                            kind: 'sequence',
                            name: sq.name,
                          })
                        "
                      >
                        <span class="tree-extra-tag seq">SEQ</span>
                        <span class="tree-label">{{ sq.name }}</span>
                        <span class="tree-meta">{{ sq.currentValue ?? '' }}</span>
                      </div>
                    </div>
                  </div>

                  <!-- Table Partitions Group -->
                  <div
                    v-if="!isRedisProfile(p) && partitionsForDb(p.id, db.name).length > 0"
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="expandedPartitionsGroup[`${p.id}:${db.name}`] = !expandedPartitionsGroup[`${p.id}:${db.name}`]"
                    >
                      <span class="tree-chevron">
                        {{ expandedPartitionsGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        表分区 ({{ partitionsForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedPartitionsGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="pt in partitionsForDb(p.id, db.name)"
                        :key="`pt-${pt.tableName}-${pt.partitionName}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :title="`表分区 ${pt.tableName}.${pt.partitionName}${pt.method ? ` (${pt.method})` : ''}`"
                        @click="
                          emit('inspect-extra-object', {
                            profile: p,
                            dbName: db.name,
                            kind: 'partition',
                            name: pt.partitionName,
                            tableName: pt.tableName,
                          })
                        "
                        @contextmenu="
                          openExtraObjectContext($event, p, db.name, {
                            kind: 'partition',
                            name: pt.partitionName,
                            tableName: pt.tableName,
                          })
                        "
                      >
                        <span class="tree-extra-tag part">PRT</span>
                        <span class="tree-label">{{ pt.tableName }}.{{ pt.partitionName }}</span>
                        <span class="tree-meta">
                          {{ [pt.method, formatApproxRowCount(pt.tableRows)].filter(Boolean).join(' · ') }}
                        </span>
                      </div>
                    </div>
                  </div>

                  <!-- Synonyms Group -->
                  <div
                    v-if="!isRedisProfile(p) && synonymsForDb(p.id, db.name).length > 0"
                  >
                    <div
                      class="tree-row tree-group-row"
                      style="padding-left: 46px"
                      @click="expandedSynonymsGroup[`${p.id}:${db.name}`] = !expandedSynonymsGroup[`${p.id}:${db.name}`]"
                    >
                      <span class="tree-chevron">
                        {{ expandedSynonymsGroup[`${p.id}:${db.name}`] ? '▾' : '›' }}
                      </span>
                      <span class="tree-label">
                        同义词 ({{ synonymsForDb(p.id, db.name).length }})
                      </span>
                    </div>
                    <div v-if="expandedSynonymsGroup[`${p.id}:${db.name}`]">
                      <div
                        v-for="syn in synonymsForDb(p.id, db.name)"
                        :key="`syn-${syn.name}`"
                        class="tree-row"
                        style="padding-left: 66px"
                        :data-speed-label="syn.name"
                        :title="`同义词 ${syn.name}${syn.target ? ` -> ${syn.target}` : ''}`"
                        @click="
                          emit('inspect-synonym', {
                            profile: p,
                            dbName: db.name,
                            name: syn.name,
                            target: syn.target,
                          })
                        "
                        @contextmenu="openSynonymContext($event, p, db.name, syn)"
                      >
                        <span class="tree-extra-tag syn">SYN</span>
                        <span class="tree-label">{{ syn.name }}</span>
                        <span class="tree-meta">{{ syn.target ? `→ ${syn.target}` : '' }}</span>
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>
          </template>
        </div>
      </div>
    </div>

    <!-- Context Menu (Clean Apple Text Menu, Zero Emojis) -->
    <div
      v-if="ctxMenu.visible"
      class="context-menu"
      :style="{ left: `${ctxMenu.x}px`, top: `${ctxMenu.y}px` }"
      @click.stop="closeContext"
    >
      <template v-if="ctxMenu.kind === 'project' && ctxMenu.project">
        <button class="dropdown-item" @click="emit('new-connection', ctxMenu.project.id)">
          <span>在此项目新建数据源...</span>
        </button>
        <button class="dropdown-item" @click="emit('import-dbeaver', ctxMenu.project.id)">
          <span>导入 DBeaver 连接到此项目...</span>
        </button>
        <button class="dropdown-item" @click="emit('open-competitor-migration', ctxMenu.project.id)">
          <span>客户端连接一键迁移 (Navicat / DataGrip / DSN)...</span>
        </button>
        <button class="dropdown-item" @click="emit('export-pacer-project', ctxMenu.project)">
          <span>导出此项目给其他电脑使用 (.pacer-conn)...</span>
        </button>
        <button class="dropdown-item" @click="emit('export-dbeaver-project', ctxMenu.project)">
          <span>导出此项目数据源给 DBeaver (.dbp)...</span>
        </button>
        <button class="dropdown-item" @click="emit('edit-project', ctxMenu.project)">
          <span>{{ t('manageProject') }}</span>
        </button>
        <template v-if="projects.length > 1">
          <div class="dropdown-sep" />
          <button
            class="dropdown-item"
            style="color: var(--prod)"
            @click="emit('delete-project', ctxMenu.project.id)"
          >
            <span>{{ t('deleteProject') }}</span>
          </button>
        </template>
      </template>

      <template v-else-if="ctxMenu.kind === 'profile' && ctxMenu.profile">
        <button
          class="dropdown-item"
          @click="emit('new-connection', ctxMenu.profile.projectId || activeProjectId)"
        >
          <span>新建数据源实例...</span>
        </button>
        <button
          v-if="!isRedisProfile(ctxMenu.profile) && !isSqliteProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('create-database', ctxMenu.profile)"
        >
          <span>新建数据库 / Schema...</span>
        </button>
        <button
          v-if="!isRedisProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('create-table', ctxMenu.profile, '')"
        >
          <span>可视化新建数据表...</span>
        </button>
        <button
          v-if="!isRedisProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('create-view', ctxMenu.profile, '')"
        >
          <span>新建视图 (CREATE VIEW)...</span>
        </button>
        <button
          class="dropdown-item"
          @click="
            emit(
              'new-console-for-db',
              ctxMenu.profile,
              databasesByProfile[ctxMenu.profile.id]?.[0]?.name || '',
            )
          "
        >
          <span>新建查询控制台</span>
        </button>
        <div class="dropdown-sep" />
        <button class="dropdown-item" @click="emit('refresh-profile', ctxMenu.profile)">
          <span>刷新数据库列表</span>
        </button>
        <button class="dropdown-item" @click="emit('test-profile', ctxMenu.profile)">
          <span>{{ t('btnTest') }}</span>
        </button>
        <button
          v-if="activeConnectedIds?.includes(ctxMenu.profile.id)"
          class="dropdown-item"
          @click="emit('disconnect-profile', ctxMenu.profile)"
        >
          <span>断开连接（释放连接池/隧道）</span>
        </button>
        <template v-if="!isPacerManagedProfile(ctxMenu.profile) && (pacerConnected || isHybridServerProxyProfile(ctxMenu.profile))">
          <button
            v-if="isHybridServerProxyProfile(ctxMenu.profile)"
            class="dropdown-item"
            @click="emit('toggle-proxy-mode', ctxMenu.profile, false)"
          >
            <span>切换为本地直连模式</span>
          </button>
          <button
            v-else
            class="dropdown-item"
            @click="emit('toggle-proxy-mode', ctxMenu.profile, true)"
          >
            <span>切换为 Pacer 服务端代理（热换驱动）</span>
          </button>
        </template>
        <button
          v-if="pacerConnected && isServerProxiedProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('open-server-drivers')"
        >
          <span>刷新 / 查看服务端驱动状态...</span>
        </button>
        <button
          v-if="
            !isServerProxiedProfile(ctxMenu.profile) &&
            !isRedisProfile(ctxMenu.profile) &&
            !isSqliteProfile(ctxMenu.profile)
          "
          class="dropdown-item"
          @click="emit('open-local-drivers', normalizeLocalDbType(ctxMenu.profile.dbType))"
        >
          <span>管理本地驱动目录 (JDBC / ODBC)...</span>
        </button>
        <button class="dropdown-item" @click="emit('open-server-monitor', ctxMenu.profile)">
          <span>服务器监控与活跃会话管理...</span>
        </button>
        <template v-if="!isRedisProfile(ctxMenu.profile)">
          <button class="dropdown-item" @click="emit('open-whole-db-diff', ctxMenu.profile)">
            <span>整库结构对比与同步...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-user-privileges', ctxMenu.profile)">
            <span>可视化用户与权限管理...</span>
          </button>
        </template>
        <button class="dropdown-item" @click="emit('edit-profile', ctxMenu.profile)">
          <span>{{ t('btnEdit') }}</span>
        </button>
        <button class="dropdown-item" @click="emit('duplicate-profile', ctxMenu.profile)">
          <span>复制数据源配置...</span>
        </button>
        <button class="dropdown-item" @click="emit('export-pacer-profile', ctxMenu.profile)">
          <span>导出此连接给其他电脑使用 (.pacer-conn)...</span>
        </button>
        <button class="dropdown-item" @click="emit('export-dbeaver-profile', ctxMenu.profile)">
          <span>导出此账号配置给 DBeaver (.dbp)...</span>
        </button>
        <button class="dropdown-item" @click="emit('copy-text', ctxMenu.profile.name)">
          <span>{{ t('ctxCopyName') }}</span>
        </button>
        <template v-if="projects.length > 1">
          <div class="dropdown-sep" />
          <div style="padding: 3px 10px; font-size: 10.5px; color: var(--text-secondary)">
            {{ t('moveToProject') }}
          </div>
          <button
            v-for="proj in projects.filter((pr) => pr.id !== ctxMenu.profile?.projectId)"
            :key="proj.id"
            class="dropdown-item"
            @click="emit('move-profile-project', ctxMenu.profile, proj.id)"
          >
            <span>→ {{ proj.name }}</span>
          </button>
        </template>
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          style="color: var(--prod)"
          @click="emit('delete-profile', ctxMenu.profile)"
        >
          <span>{{ t('btnDelete') }}</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'database' && ctxMenu.profile && ctxMenu.dbName">
        <button class="dropdown-item" @click="emit('refresh-database', ctxMenu.profile, ctxMenu.dbName)">
          <span>{{ isRedisProfile(ctxMenu.profile) ? '刷新 Key 列表 (SCAN)' : '刷新数据表列表' }}</span>
        </button>
        <button class="dropdown-item" @click="emit('new-console-for-db', ctxMenu.profile, ctxMenu.dbName)">
          <span>{{ isRedisProfile(ctxMenu.profile) ? '新建此库 Redis 命令控制台' : '新建此库 SQL 查询控制台' }}</span>
        </button>
        <button class="dropdown-item" @click="emit('open-object-search', ctxMenu.profile, ctxMenu.dbName)">
          <span>{{ isRedisProfile(ctxMenu.profile) ? '按模式检索 Key...' : '在此库中查找表/字段...' }}</span>
        </button>
        <button
          v-if="!isRedisProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('open-find-in-db', ctxMenu.profile, ctxMenu.dbName)"
        >
          <span>全库按内容查数据（跨表找值）...</span>
        </button>
        <template v-if="isRedisProfile(ctxMenu.profile)">
          <button class="dropdown-item" @click="emit('open-redis-new-key', ctxMenu.profile, ctxMenu.dbName)">
            <span>可视化新建 Redis Key...</span>
          </button>
        </template>
        <template v-else>
          <button class="dropdown-item" @click="emit('create-table', ctxMenu.profile, ctxMenu.dbName)">
            <span>可视化新建数据表...</span>
          </button>
          <button class="dropdown-item" @click="emit('create-view', ctxMenu.profile, ctxMenu.dbName)">
            <span>新建视图 (CREATE VIEW)...</span>
          </button>
          <button
            v-if="!isSqliteProfile(ctxMenu.profile)"
            class="dropdown-item"
            @click="emit('create-database', ctxMenu.profile)"
          >
            <span>在此实例新建数据库 / Schema...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-er-diagram', ctxMenu.profile, ctxMenu.dbName)">
            <span>查看 / 正向建模 ER 关系图...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-whole-db-diff', ctxMenu.profile, ctxMenu.dbName)">
            <span>整库结构对比与同步...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-user-privileges', ctxMenu.profile, ctxMenu.dbName)">
            <span>可视化用户与权限管理...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-backup-restore', ctxMenu.profile, ctxMenu.dbName)">
            <span>可视化备份与还原向导...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-mock-data', ctxMenu.profile, ctxMenu.dbName)">
            <span>批量仿真造数向导...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-data-dict', ctxMenu.profile, ctxMenu.dbName)">
            <span>生成并导出数据字典 (.md / .html)...</span>
          </button>
          <button class="dropdown-item" @click="emit('open-data-transfer', ctxMenu.profile, ctxMenu.dbName)">
            <span>跨库数据迁移向导...</span>
          </button>
          <div class="dropdown-sep" />
          <button class="dropdown-item" @click="emit('dump-sql', ctxMenu.profile, ctxMenu.dbName, null, false)">
            <span>转储 SQL 文件（仅结构 .sql）...</span>
          </button>
          <button class="dropdown-item" @click="emit('dump-sql', ctxMenu.profile, ctxMenu.dbName, null, true)">
            <span>转储 SQL 文件（结构 + 数据 .sql）...</span>
          </button>
          <button class="dropdown-item" @click="emit('export-db-ddl', ctxMenu.profile, ctxMenu.dbName)">
            <span>查看全库建表 DDL（新控制台）</span>
          </button>
          <button class="dropdown-item" @click="emit('open-sql-generator', ctxMenu.profile, ctxMenu.dbName)">
            <span>SQL 生成器 (Ctrl+Alt+G)...</span>
          </button>
          <button class="dropdown-item" @click="emit('run-sql-file', ctxMenu.profile, ctxMenu.dbName)">
            <span>运行本地 SQL 文件...</span>
          </button>
        </template>
        <div class="dropdown-sep" />
        <div class="ctx-color-row" @click.stop>
          <span class="ctx-color-label">对象标色</span>
          <div class="ctx-color-swatches">
            <button
              v-for="preset in TREE_OBJECT_COLOR_PRESETS"
              :key="`dbc-${preset.id}`"
              type="button"
              class="ctx-color-swatch"
              :class="{ active: objectColorMap[dbColorKey(ctxMenu.profile.id, ctxMenu.dbName)] === preset.id }"
              :style="{ background: preset.color }"
              :title="`标记为${preset.label}`"
              @click="applyObjectColor(dbColorKey(ctxMenu.profile.id, ctxMenu.dbName), preset.id); closeContext()"
            />
            <button
              type="button"
              class="ctx-color-clear"
              title="清除标色"
              @click="applyObjectColor(dbColorKey(ctxMenu.profile.id, ctxMenu.dbName), null); closeContext()"
            >
              ×
            </button>
          </div>
        </div>
        <div class="dropdown-sep" />
        <button class="dropdown-item" @click="emit('copy-text', ctxMenu.dbName)">
          <span>{{ isRedisProfile(ctxMenu.profile) ? '复制逻辑库名称' : '复制数据库名' }}</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'tables-group' && ctxMenu.profile && ctxMenu.dbName">
        <button class="dropdown-item" @click="emit('create-table', ctxMenu.profile, ctxMenu.dbName)">
          <span>可视化新建数据表...</span>
        </button>
        <button class="dropdown-item" @click="emit('refresh-database', ctxMenu.profile, ctxMenu.dbName)">
          <span>刷新数据表列表</span>
        </button>
        <button class="dropdown-item" @click="emit('new-console-for-db', ctxMenu.profile, ctxMenu.dbName)">
          <span>新建此库 SQL 查询控制台</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'views-group' && ctxMenu.profile && ctxMenu.dbName">
        <button class="dropdown-item" @click="emit('create-view', ctxMenu.profile, ctxMenu.dbName)">
          <span>新建视图 (CREATE VIEW)...</span>
        </button>
        <button class="dropdown-item" @click="emit('refresh-database', ctxMenu.profile, ctxMenu.dbName)">
          <span>刷新视图列表</span>
        </button>
        <button class="dropdown-item" @click="emit('new-console-for-db', ctxMenu.profile, ctxMenu.dbName)">
          <span>新建此库 SQL 查询控制台</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'table' && ctxMenu.profile && ctxMenu.dbName && ctxMenu.tableName">
        <div
          v-if="ctxMenu.isView"
          class="dropdown-item"
          style="color: var(--accent); font-size: 11.5px; cursor: default; font-weight: 600"
        >
          <span>数据库视图（只读，不可修改数据）</span>
        </div>
        <button
          class="dropdown-item"
          @click="emit('query-top100', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '读取键值内容 (GET/HGETALL/...)' : t('ctxQueryTop100') }}</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('count-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '统计长度 / 元素数量' : ctxMenu.isView ? '统计视图总行数 (COUNT(*))' : '统计表总行数 (COUNT(*))' }}</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('view-ddl', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '查看 Key 详情与操作命令' : ctxMenu.isView ? '查看视图定义 (DDL)' : t('ctxViewDdl') }}</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('select-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '在右侧查看 Key 属性结构' : ctxMenu.isView ? '在右侧查看视图字段结构' : t('ctxViewStructure') }}</span>
        </button>
        <button
          v-if="!isRedisProfile(ctxMenu.profile)"
          class="dropdown-item"
          @click="emit('open-quick-doc', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>快速对象文档 (Ctrl+Q)...</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('toggle-favorite', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>
            {{
              isFavorited(ctxMenu.profile.id, ctxMenu.dbName, ctxMenu.tableName)
                ? '取消常用收藏'
                : '加入常用收藏'
            }}
          </span>
        </button>
        <template v-if="isRedisProfile(ctxMenu.profile)">
          <div class="dropdown-sep" />
          <button
            class="dropdown-item"
            @click="emit('edit-redis-key', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>可视化编辑 Key 与 TTL...</span>
          </button>
        </template>
        <template v-else>
          <div class="dropdown-sep" />
          <button
            v-if="ctxMenu.isMaterializedView"
            class="dropdown-item"
            @click="emit('refresh-materialized-view', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>一键刷新物化视图 (REFRESH)...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('open-sql-generator', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>SQL 生成器 (Ctrl+Alt+G)...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('find-object-usages', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>查找引用 (Alt+F7)...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-safe-rename', ctxMenu.profile, ctxMenu.dbName, 'table', ctxMenu.tableName, ctxMenu.tableName)"
          >
            <span>安全重命名重构 (Shift+F6)...</span>
          </button>
          <div class="dropdown-sep" />
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-alter-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>设计/修改表结构 (Ctrl+F6)...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-schema-diff', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>表结构对比与同步...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-data-diff', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>数据内容对比与同步 SQL...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-data-transfer', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>迁移此表到其他库...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('open-data-dict', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>生成数据字典...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('dump-sql', ctxMenu.profile, ctxMenu.dbName, [ctxMenu.tableName], true)"
          >
            <span>转储此表 SQL（结构 + 数据 .sql）...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('import-table-data', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>导入 CSV / JSON 数据...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('gen-entity-code', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>生成实体代码 (Java/Go/TS/Py/Rust)...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-mock-data', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>批量仿真造数向导...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('open-backup-restore', ctxMenu.profile, ctxMenu.dbName)"
          >
            <span>备份与还原向导...</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('gen-mock-data', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>快速生成 10 行测试 INSERT</span>
          </button>
        </template>
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="emit('gen-select', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '插入查询命令到控制台' : t('ctxGenSelect') }}</span>
        </button>
        <template v-if="!isRedisProfile(ctxMenu.profile)">
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('gen-insert', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>生成 INSERT 模板到编辑器</span>
          </button>
          <button
            v-if="!ctxMenu.isView"
            class="dropdown-item"
            @click="emit('gen-update', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>生成 UPDATE 模板到编辑器</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('copy-table-columns', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
          >
            <span>复制全部列名（逗号分隔）</span>
          </button>
        </template>
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          @click="emit('refresh-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '刷新 Key 属性与 TTL' : '刷新字段与索引元数据' }}</span>
        </button>
        <button
          v-if="!ctxMenu.isView"
          class="dropdown-item"
          @click="emit('rename-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '重命名 Key...' : '重命名表...' }}</span>
        </button>
        <button class="dropdown-item" @click="emit('copy-text', ctxMenu.tableName)">
          <span>{{ isRedisProfile(ctxMenu.profile) ? '复制 Key 名称' : ctxMenu.isView ? '复制视图名称' : t('ctxCopyName') }}</span>
        </button>
        <div class="dropdown-sep" />
        <div class="ctx-color-row" @click.stop>
          <span class="ctx-color-label">对象标色</span>
          <div class="ctx-color-swatches">
            <button
              v-for="preset in TREE_OBJECT_COLOR_PRESETS"
              :key="`tblc-${preset.id}`"
              type="button"
              class="ctx-color-swatch"
              :class="{ active: objectColorMap[tableColorKey(ctxMenu.profile.id, ctxMenu.dbName, ctxMenu.tableName)] === preset.id }"
              :style="{ background: preset.color }"
              :title="`标记为${preset.label}`"
              @click="applyObjectColor(tableColorKey(ctxMenu.profile.id, ctxMenu.dbName, ctxMenu.tableName), preset.id); closeContext()"
            />
            <button
              type="button"
              class="ctx-color-clear"
              title="清除标色"
              @click="applyObjectColor(tableColorKey(ctxMenu.profile.id, ctxMenu.dbName, ctxMenu.tableName), null); closeContext()"
            >
              ×
            </button>
          </div>
        </div>
        <div class="dropdown-sep" />
        <button
          v-if="!isRedisProfile(ctxMenu.profile) && !ctxMenu.isView"
          class="dropdown-item"
          style="color: var(--prod)"
          @click="emit('truncate-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>清空表数据 (TRUNCATE)</span>
        </button>
        <button
          class="dropdown-item"
          style="color: var(--prod)"
          @click="emit('drop-table', ctxMenu.profile, ctxMenu.dbName, ctxMenu.tableName)"
        >
          <span>{{ isRedisProfile(ctxMenu.profile) ? '删除 Key (DEL)' : ctxMenu.isView ? '删除视图 (DROP VIEW)' : '删除表 (DROP TABLE)' }}</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'routine' && ctxMenu.profile && ctxMenu.dbName && ctxMenu.routine">
        <button
          class="dropdown-item"
          @click="emitCallRoutineTemplate(ctxMenu.profile, ctxMenu.dbName, ctxMenu.routine)"
        >
          <span>生成调用 / 填参执行模板</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('inspect-routine', ctxMenu.profile, ctxMenu.dbName, ctxMenu.routine)"
        >
          <span>查看定义源码 (DDL)</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('find-object-usages', ctxMenu.profile, ctxMenu.dbName, ctxMenu.routine.name)"
        >
          <span>查找引用 (Alt+F7)...</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('open-sql-generator', ctxMenu.profile, ctxMenu.dbName, ctxMenu.routine.name)"
        >
          <span>SQL 生成器 (Ctrl+Alt+G)...</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('copy-text', ctxMenu.routine.name)"
        >
          <span>复制名称 ({{ ctxMenu.routine.name }})</span>
        </button>
      </template>

      <template v-else-if="ctxMenu.kind === 'extra-object' && ctxMenu.profile && ctxMenu.dbName && (ctxMenu.extraObj || ctxMenu.synonymObj)">
        <template v-if="ctxMenu.extraObj">
          <button
            class="dropdown-item"
            @click="
              emit('inspect-extra-object', {
                profile: ctxMenu.profile,
                dbName: ctxMenu.dbName,
                ...ctxMenu.extraObj,
              })
            "
          >
            <span>查看对象详情 / 定义</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('find-object-usages', ctxMenu.profile, ctxMenu.dbName, ctxMenu.extraObj.name)"
          >
            <span>查找引用 (Alt+F7)...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('copy-text', ctxMenu.extraObj.name)"
          >
            <span>复制对象名称 ({{ ctxMenu.extraObj.name }})</span>
          </button>
        </template>
        <template v-else-if="ctxMenu.synonymObj">
          <button
            class="dropdown-item"
            @click="
              emit('inspect-synonym', {
                profile: ctxMenu.profile,
                dbName: ctxMenu.dbName,
                name: ctxMenu.synonymObj.name,
                target: ctxMenu.synonymObj.target,
              })
            "
          >
            <span>查看同义词目标</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('find-object-usages', ctxMenu.profile, ctxMenu.dbName, ctxMenu.synonymObj.name)"
          >
            <span>查找引用 (Alt+F7)...</span>
          </button>
          <button
            class="dropdown-item"
            @click="emit('copy-text', ctxMenu.synonymObj.name)"
          >
            <span>复制同义词名称 ({{ ctxMenu.synonymObj.name }})</span>
          </button>
        </template>
      </template>

      <template v-else-if="ctxMenu.kind === 'redis-folder' && ctxMenu.profile && ctxMenu.dbName && ctxMenu.redisPrefix">
        <button
          class="dropdown-item"
          @click="emit('redis-prefix-action', 'bigkeys', ctxMenu.profile, ctxMenu.dbName, ctxMenu.redisPrefix)"
        >
          <span>扫描此命名空间 Top 20 大 Key...</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('redis-prefix-action', 'expire', ctxMenu.profile, ctxMenu.dbName, ctxMenu.redisPrefix)"
        >
          <span>批量设置过期时间 (EXPIRE)...</span>
        </button>
        <button
          class="dropdown-item"
          @click="emit('copy-text', ctxMenu.redisPrefix)"
        >
          <span>复制 Key 前缀 ({{ ctxMenu.redisPrefix }})</span>
        </button>
        <div class="dropdown-sep" />
        <button
          class="dropdown-item"
          style="color: var(--prod)"
          @click="emit('redis-prefix-action', 'unlink', ctxMenu.profile, ctxMenu.dbName, ctxMenu.redisPrefix)"
        >
          <span>批量删除前缀 Key ({{ ctxMenu.redisPrefix }}* UNLINK)...</span>
        </button>
      </template>
    </div>

    <ActionMenu
      :open="moreMenuOpen"
      :anchor-el="moreBtnRef"
      align="end"
      :items="dbOptionsMenuItems"
      :min-width="220"
      @close="moreMenuOpen = false"
    />
  </div>
</template>

<style scoped>
.profile-color-tag-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
  box-shadow: 0 0 0 1px rgba(0, 0, 0, 0.16);
}

.tree-star-btn {
  background: transparent;
  border: none;
  padding: 0 2px;
  margin-right: 1px;
  font-size: 11px;
  line-height: 1;
  color: var(--text-faint);
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.12s ease, color 0.12s ease;
  flex-shrink: 0;
}

.tree-row:hover .tree-star-btn,
.tree-star-btn.active {
  opacity: 1;
}

.tree-star-btn.active {
  color: var(--test);
}

.tree-row-pinned {
  font-weight: 500;
}

.tree-extra-tag {
  font-size: 9px;
  font-family: var(--font-mono);
  font-weight: 600;
  padding: 0 4px;
  border-radius: 3px;
  flex-shrink: 0;
}

.tree-extra-tag.trg {
  background: var(--test-bg);
  color: var(--test);
}

.tree-extra-tag.evt {
  background: var(--accent-soft);
  color: var(--accent);
}

.tree-extra-tag.seq {
  background: var(--dev-bg);
  color: var(--dev);
}

.tree-extra-tag.part {
  background: var(--bg-control);
  color: var(--text-secondary);
}

.tree-extra-tag.syn {
  background: color-mix(in srgb, var(--accent) 14%, transparent);
  color: var(--accent);
}

.tree-prefix-toggle {
  margin-left: auto;
}

.tree-prefix-badge {
  font-size: 9px;
  font-family: var(--font-mono);
  font-weight: 700;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--accent-soft);
  color: var(--accent);
  flex-shrink: 0;
}

.tree-obj-color-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}

.tree-speed-search-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 8px;
  margin: 0 6px 4px;
  border-radius: 6px;
  border: 1px solid var(--accent);
  background: color-mix(in srgb, var(--accent) 10%, var(--bg-elevated, var(--bg-island)));
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.16);
  font-size: 11.5px;
}

.tree-speed-tag {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--accent);
  color: #ffffff;
  flex-shrink: 0;
}

.tree-speed-query {
  font-family: var(--font-mono);
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1;
}

.tree-speed-count {
  font-family: var(--font-mono);
  font-size: 10.5px;
  color: var(--accent);
  flex-shrink: 0;
}

.tree-speed-count.empty {
  color: var(--prod);
}

:deep(.tree-row.speed-match) {
  background: color-mix(in srgb, var(--accent) 12%, transparent);
}

:deep(.tree-row.speed-match-current) {
  outline: 1.5px solid var(--accent);
  background: color-mix(in srgb, var(--accent) 22%, transparent);
}

.ctx-color-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
}

.ctx-color-label {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.ctx-color-swatches {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.ctx-color-swatch {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  border: 1.5px solid transparent;
  cursor: pointer;
  padding: 0;
}

.ctx-color-swatch.active {
  border-color: var(--text-primary);
  transform: scale(1.15);
}

.ctx-color-clear {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  border: 1px solid var(--border-control, var(--border));
  background: transparent;
  color: var(--text-secondary);
  font-size: 11px;
  line-height: 1;
  padding: 0;
  cursor: pointer;
}
</style>
