import { reactive, type ComputedRef, type Ref } from 'vue';
import {
  assignConnectionProject,
  createDemoSqliteConnection,
  deleteConnection,
  deleteProject,
  disconnectConnection,
  executeSql,
  exportConnectionsXlsx,
  exportDbeaverDbp,
  exportDbeaverFolder,
  exportDbeaverJson,
  exportPacerBundle,
  exportQueryToFile,
  exportSqlDump,
  getTableDdl,
  getTransactionStatus,
  importDbeaverPath,
  importDbeaverText,
  importPacerBundle,
  isTauriRuntime,
  listActiveConnections,
  listColumns,
  listConnections,
  listDatabases,
  listForeignKeys,
  listIndexes,
  listProjects,
  listRoutines,
  listTables,
  openTextFile,
  pacerCloudBackupUpload,
  parsePacerError,
  pickExportFolderPath,
  pickQueryExportPath,
  pickSaveDbeaverDbpPath,
  pickSavePacerBundlePath,
  pickSaveSqlDumpPath,
  pickSaveXlsxPath,
  pickSqlScriptFile,
  runSqlFileStream,
  saveConnection,
  saveProject,
  testConnection,
  type ColumnMeta,
  type ConnectionDraft,
  type ConnectionProfile,
  type DatabaseMeta,
  type DirectConfig,
  type ForeignKeyMeta,
  type IndexMeta,
  type PacerClientPrefsDto,
  type PacerSessionDto,
  type ProjectDraft,
  type RoutineMeta,
  type TableMeta,
  type TransactionStatus,
  type WorkspaceProject,
} from '../api/ipc';
import {
  buildDropTableSql,
  buildDropViewSql,
  buildRedisCountCommand,
  buildRedisInspectCommand,
  buildTruncateTableSql,
  compileFilterMatcher,
  generateMockInsertSql,
  isViewTableType,
  quoteIdentifier,
  quoteRedisArg,
  splitRedisCommands,
} from '../utils/sqlTools';
import { buildTablePageQuerySql } from '../utils/commercialTools';
import { pathsEqual } from '../utils/projectScripts';
import type { ConnectionHealthInfo, FavoriteTableEntry } from '../components/DatabaseTree.vue';
import type { ActiveModalKind, DangerModalContext } from '../components/Modals.vue';
import type { ActiveToolModalKind, DbToolContext, TableToolContext } from '../components/TableToolsModals.vue';
import type { AdvancedModalKind } from '../components/AdvancedToolsModals.vue';
import type { ConsoleLogEntry, ResultTabItem } from '../components/ResultGrid.vue';

export interface ConnectionTreeTabLike {
  id: string;
  title: string;
  path: string | null;
  profileId: string;
  dbName: string;
}

export interface ConnectionTreeActionsContext {
  t: (key: any, params?: Record<string, string | number>) => string;
  projects: Ref<WorkspaceProject[]>;
  activeProjectId: Ref<string>;
  activeProject: ComputedRef<WorkspaceProject | null>;
  expandedProjects: Record<string, boolean>;
  connections: Ref<ConnectionProfile[]>;
  activeConnectedIds: Ref<string[]>;
  selectedProfileId: Ref<string>;
  selectedDbName: Ref<string>;
  activeTab: ComputedRef<ConnectionTreeTabLike | null>;
  tabs: Ref<ConnectionTreeTabLike[]>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  rawDatabasesByProfile: Record<string, DatabaseMeta[]>;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  indexesByKey: Record<string, IndexMeta[]>;
  foreignKeysByKey: Record<string, ForeignKeyMeta[]>;
  routinesByKey: Record<string, RoutineMeta[]>;
  expandedProfiles: Record<string, boolean>;
  expandedDatabases: Record<string, boolean>;
  expandedTables: Record<string, boolean>;
  txStatusByProfile: Record<string, TransactionStatus>;
  txStatusBySession: Record<string, TransactionStatus>;
  inspectedTable: Ref<{ profileId: string; dbName: string; tableName: string } | null>;
  rightTool: Ref<'files' | 'structure' | 'extensions' | null>;
  openMenu: Ref<any>;
  busy: Ref<boolean>;
  queryExecuting: Ref<boolean>;
  editorCollapsed: Ref<boolean>;
  activeModal: Ref<ActiveModalKind>;
  editingProject: Ref<WorkspaceProject | null>;
  editingProfile: Ref<ConnectionProfile | null>;
  passwordProfile: Ref<ConnectionProfile | null>;
  pendingAfterPassword: Ref<(() => Promise<void>) | null>;
  dangerContext: Ref<DangerModalContext | null>;
  pendingDangerAction: Ref<(() => Promise<void>) | null>;
  exportedJson: Ref<string>;
  activeToolModal: Ref<ActiveToolModalKind>;
  toolTableContext: Ref<TableToolContext | null>;
  toolDbContext: Ref<DbToolContext | null>;
  advancedModalKind: Ref<AdvancedModalKind>;
  advancedInitialProfileId: Ref<string>;
  advancedInitialDbName: Ref<string>;
  advancedInitialTableName: Ref<string>;
  serverMonitorVisible: Ref<boolean>;
  serverMonitorProfile: Ref<ConnectionProfile | null>;
  erDiagramVisible: Ref<boolean>;
  erDiagramProfile: Ref<ConnectionProfile | null>;
  erDiagramDbName: Ref<string>;
  favorites: Ref<FavoriteTableEntry[]>;
  batchTesting: Ref<boolean>;
  mountedDir: Ref<string>;
  workspaceEntries: Ref<any[]>;
  ddlText: Ref<string>;
  ddlTitle: Ref<string>;
  maxRowsLimit: Ref<number | null>;
  redisWorkspaceMode: Ref<'visual' | 'console'>;
  redisNewKeyTrigger: Ref<number>;
  redisExpireModal: {
    visible: boolean;
    profile: ConnectionProfile | null;
    dbName: string;
    prefix: string;
    ttlSec: number;
  };
  pacerSession: Ref<PacerSessionDto | null>;
  pacerClientPrefs: Ref<PacerClientPrefsDto>;
  engineKeyOf: (profile: ConnectionProfile) => string;
  isRedisProfile: (profile: ConnectionProfile | null | undefined) => boolean;
  setBoundedCacheEntry: <T>(cache: Record<string, T>, key: string, value: T) => void;
  hydrateSchemaCacheForProfile: (profileId: string) => Promise<void>;
  schedulePersistSchemaCache: (profileId: string) => void;
  getFileDbBinding: (path?: string | null) => { profileId: string; dbName: string } | null;
  saveFileDbBinding: (path: string, profileId: string, dbName: string, projectId?: string) => void;
  resolveValidProfileId: (preferredId?: string | null) => string;
  getEffectiveSessionId: (tabId?: string | null) => string | null;
  getTxStatusKey: (profileId: string, sid?: string | null) => string;
  syncTxHoldClock: (profileId: string, st: TransactionStatus | undefined) => void;
  setStatus: (msg: string, isError?: boolean) => void;
  showToast: (msg: string, tone?: 'info' | 'warn' | 'error', duration?: number) => void;
  appendLog: (line: string, level?: ConsoleLogEntry['level'], profileName?: string) => void;
  pushProjectLog: (opts: {
    projectId?: string | null;
    profileId?: string;
    profileName: string;
    dbName?: string;
    level: ConsoleLogEntry['level'];
    summary: string;
    detail?: string;
    durationMs?: number;
  }) => void;
  loadDirectory: (dirPath: string, options?: { silentFallback?: boolean }) => Promise<boolean>;
  openServiceTab: (tab: 'result' | 'output' | 'ddl' | 'history' | 'problems') => void;
  setEditorCollapsed: (collapsed: boolean) => void;
  createNewConsoleTab: (initialSql?: string, profileId?: string, dbName?: string, customTitle?: string) => void;
  insertEditorText: (text: string) => void;
  openConnectionModal: (profile: ConnectionProfile | null) => void;
  openRedisKeyInVisual: (profile: ConnectionProfile, dbName: string, keyName: string) => void;
  executeStatementsBatch: (
    statements: string[],
    label: string,
    profile: ConnectionProfile,
    dbName: string,
    sourceTableHint?: string,
  ) => Promise<void>;
  runStatementsWithGuard: (
    statements: string[],
    label: string,
    profile: ConnectionProfile,
    dbName: string,
    forceModalConfirm?: boolean,
  ) => Promise<void>;
  copyText: (text: string) => Promise<void>;
  startQueryTimer: () => string;
  stopQueryTimer: () => void;
  refreshHistory: () => Promise<void>;
  onOpenDockedErDiagram?: (profile: ConnectionProfile, dbName: string) => boolean;
  onOpenDockedServerMonitor?: (profile: ConnectionProfile) => boolean;
}

const FAVORITES_STORAGE_KEY = 'pacer.favorites.v1';

export function useConnectionTreeActions(ctx: ConnectionTreeActionsContext) {
  const connHealthByProfile = reactive<Record<string, ConnectionHealthInfo>>({});
  const dbLoadSeqByProfile = new Map<string, number>();
  const tableLoadSeqByKey = new Map<string, number>();
  const tableMetaLoadSeqByKey = new Map<string, number>();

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

  async function refreshProjectsAndConnections() {
    if (!isTauriRuntime()) {
      ctx.setStatus(ctx.t('browserFallbackNotice'));
      return;
    }
    try {
      const projList = await listProjects();
      if (projList.length > 0) {
        ctx.projects.value = projList;
        if (!projList.some((p) => p.id === ctx.activeProjectId.value)) {
          ctx.activeProjectId.value = projList[0].id;
          localStorage.setItem('pacer.activeProjectId', ctx.activeProjectId.value);
        }
        if (ctx.expandedProjects[ctx.activeProjectId.value] === undefined) {
          ctx.expandedProjects[ctx.activeProjectId.value] = true;
        }
      }

      let list = await listConnections();
      if (list.length === 0) {
        const demo = await createDemoSqliteConnection(ctx.activeProjectId.value);
        list = [demo];
        ctx.pushProjectLog({
          projectId: demo.projectId,
          profileId: demo.id,
          profileName: demo.name,
          level: 'info',
          summary: '自动初始化内置 SQLite 示例数据源',
        });
      }
      ctx.connections.value = list;

      const preferred = list.find((c) => c.projectId === ctx.activeProjectId.value) ?? list[0];
      if (preferred) {
        if (!ctx.selectedProfileId.value) {
          ctx.selectedProfileId.value = preferred.id;
        }
        if (ctx.activeTab.value && !ctx.activeTab.value.profileId) {
          ctx.activeTab.value.profileId = preferred.id;
          await loadDatabasesForProfile(preferred, true);
        } else if (!ctx.activeTab.value) {
          await loadDatabasesForProfile(preferred, true);
        }
      }

      const curProj = ctx.activeProject.value;
      if (curProj?.rootDir) {
        await ctx.loadDirectory(curProj.rootDir);
      }
    } catch (err) {
      ctx.setStatus(`加载项目与数据源失败: ${String(err)}`, true);
    }
  }

  async function selectProject(projectId: string) {
    ctx.openMenu.value = null;
    ctx.activeProjectId.value = projectId;
    ctx.expandedProjects[projectId] = true;
    localStorage.setItem('pacer.activeProjectId', projectId);
    localStorage.setItem('pacer.expandedProjects', JSON.stringify(ctx.expandedProjects));
    const proj = ctx.projects.value.find((p) => p.id === projectId);
    if (!proj) return;

    const isFirst = ctx.projects.value[0]?.id === projectId;
    const matchingConns = ctx.connections.value.filter(
      (c) => c.projectId === projectId || (isFirst && !c.projectId),
    );
    const currentPid = ctx.activeTab.value?.profileId || ctx.selectedProfileId.value;
    const currentBelongs = matchingConns.some((c) => c.id === currentPid);
    if (!currentBelongs) {
      const next = matchingConns[0];
      ctx.selectedProfileId.value = next?.id ?? '';
      ctx.selectedDbName.value = '';
      if (ctx.activeTab.value) {
        ctx.activeTab.value.profileId = next?.id ?? '';
        ctx.activeTab.value.dbName = '';
      }
      if (next) {
        await loadDatabasesForProfile(next, true);
        if (ctx.activeTab.value?.path && ctx.activeTab.value.profileId === next.id) {
          ctx.saveFileDbBinding(
            ctx.activeTab.value.path,
            next.id,
            ctx.activeTab.value.dbName || '',
            next.projectId || projectId,
          );
        }
      }
    }
    if (proj.rootDir) {
      void ctx.loadDirectory(proj.rootDir);
    } else {
      const belongsToOtherProject = ctx.projects.value.some(
        (other) => other.id !== proj.id && other.rootDir && pathsEqual(other.rootDir, ctx.mountedDir.value),
      );
      if (belongsToOtherProject) {
        ctx.mountedDir.value = '';
        ctx.workspaceEntries.value = [];
      }
    }
    ctx.setStatus(`已切换至项目: ${proj.name}（${matchingConns.length} 个数据源）`);
  }

  function toggleProjectNode(project: WorkspaceProject) {
    const wasExpanded = Boolean(ctx.expandedProjects[project.id]);
    ctx.expandedProjects[project.id] = !wasExpanded;
    localStorage.setItem('pacer.expandedProjects', JSON.stringify(ctx.expandedProjects));
    if (ctx.activeProjectId.value !== project.id) {
      ctx.activeProjectId.value = project.id;
      localStorage.setItem('pacer.activeProjectId', project.id);
      if (project.rootDir) {
        void ctx.loadDirectory(project.rootDir);
      } else {
        const belongsToOtherProject = ctx.projects.value.some(
          (other) =>
            other.id !== project.id && other.rootDir && pathsEqual(other.rootDir, ctx.mountedDir.value),
        );
        if (belongsToOtherProject) {
          ctx.mountedDir.value = '';
          ctx.workspaceEntries.value = [];
        }
      }
      ctx.setStatus(`已切换至项目: ${project.name}`);
    }
  }

  function collapseAllDatabaseTree() {
    for (const k of Object.keys(ctx.expandedTables)) ctx.expandedTables[k] = false;
    for (const k of Object.keys(ctx.expandedDatabases)) ctx.expandedDatabases[k] = false;
    for (const k of Object.keys(ctx.expandedProfiles)) ctx.expandedProfiles[k] = false;
    ctx.setStatus('已折叠全部数据源与库表节点');
  }

  function openProjectModal(project: WorkspaceProject | null) {
    ctx.editingProject.value = project;
    ctx.activeModal.value = 'project';
  }

  async function handleSaveProject(draft: ProjectDraft) {
    ctx.busy.value = true;
    try {
      const saved = await saveProject(draft);
      ctx.projects.value = await listProjects();
      ctx.activeModal.value = 'none';
      await selectProject(saved.id);
      ctx.pushProjectLog({
        projectId: saved.id,
        profileName: saved.name,
        level: 'success',
        summary: draft.id ? '已更新项目配置' : '已创建新项目',
      });
    } catch (err) {
      ctx.setStatus(`保存项目失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleDeleteProject(projectId: string) {
    ctx.busy.value = true;
    try {
      const remaining = await deleteProject(projectId);
      ctx.projects.value = remaining;
      ctx.connections.value = await listConnections();
      ctx.activeModal.value = 'none';
      if (remaining[0]) {
        await selectProject(remaining[0].id);
      }
      ctx.setStatus('已删除项目，原项目数据源已自动移入默认项目');
    } catch (err) {
      ctx.setStatus(`删除项目失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleMoveProfileProject(profile: ConnectionProfile, targetProjectId: string) {
    try {
      await assignConnectionProject(profile.id, targetProjectId);
      ctx.connections.value = await listConnections();
      const targetName =
        ctx.projects.value.find((p) => p.id === targetProjectId)?.name ?? targetProjectId;
      ctx.setStatus(`已将数据源「${profile.name}」移动至项目「${targetName}」`);
    } catch (err) {
      ctx.setStatus(`移动数据源失败: ${String(err)}`, true);
    }
  }

  async function loadDatabasesForProfile(profile: ConnectionProfile, autoSelectFirst = false) {
    void ctx.hydrateSchemaCacheForProfile(profile.id);
    const reqSeq = (dbLoadSeqByProfile.get(profile.id) ?? 0) + 1;
    dbLoadSeqByProfile.set(profile.id, reqSeq);
    setConnHealth(profile.id, 'testing', '正在加载数据库列表...');
    try {
      const rawDbs = await listDatabases(profile.id);
      if (dbLoadSeqByProfile.get(profile.id) !== reqSeq) return;
      setConnHealth(profile.id, 'ok', `已加载 ${rawDbs.length} 个数据库`);
      ctx.rawDatabasesByProfile[profile.id] = rawDbs;
      const cfg = (profile.mode?.config ?? {}) as Partial<DirectConfig>;
      const preferredDb = (cfg.database ?? profile.fingerprint.database ?? '').trim();
      const dbs = cfg.schemaPattern?.trim()
        ? (() => {
            const matcher = compileFilterMatcher(cfg.schemaPattern, preferredDb);
            return rawDbs.filter((d) => matcher(d.name));
          })()
        : rawDbs;
      ctx.databasesByProfile[profile.id] = dbs;
      ctx.schedulePersistSchemaCache(profile.id);
      ctx.expandedProfiles[profile.id] = true;
      const defaultDb =
        (preferredDb ? dbs.find((d) => d.name === preferredDb)?.name : undefined) ??
        dbs.find((d) => !d.isSystem)?.name ??
        dbs[0]?.name ??
        '';
      if (autoSelectFirst && defaultDb) {
        if (ctx.selectedProfileId.value === profile.id && !ctx.selectedDbName.value) {
          ctx.selectedDbName.value = defaultDb;
        }
        if (ctx.activeTab.value && ctx.activeTab.value.profileId === profile.id) {
          if (!ctx.activeTab.value.dbName) {
            ctx.activeTab.value.dbName = defaultDb;
          }
          await loadTablesForDb(profile, ctx.activeTab.value.dbName);
        } else if (!ctx.activeTab.value && ctx.selectedProfileId.value === profile.id) {
          await loadTablesForDb(profile, defaultDb);
        }
      }
    } catch (err) {
      if (dbLoadSeqByProfile.get(profile.id) !== reqSeq) return;
      const msg = String(err);
      setConnHealth(profile.id, 'error', msg);
      if (msg.toLowerCase().includes('password') || msg.includes('密码') || msg.includes('denied')) {
        ctx.passwordProfile.value = profile;
        ctx.pendingAfterPassword.value = () => loadDatabasesForProfile(profile, autoSelectFirst);
        ctx.activeModal.value = 'password';
        return;
      }
      ctx.setStatus(`加载库列表失败 (${profile.name}): ${msg}`, true);
      ctx.pushProjectLog({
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
      ctx.tablesByKey[key] = tables;
      ctx.expandedDatabases[key] = true;
      if (!ctx.isRedisProfile(profile)) {
        listRoutines(profile.id, dbName)
          .then((rts) => {
            if (tableLoadSeqByKey.get(key) !== reqSeq) return;
            ctx.setBoundedCacheEntry(ctx.routinesByKey, key, rts);
          })
          .catch(() => {});
      }
      if (!cfg.options?.singleSessionMode) {
        const toPrefetch = tables
          .slice(0, 6)
          .filter((tbl) => !ctx.columnsByKey[`${profile.id}:${dbName}:${tbl.name}`]);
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
                ctx.setBoundedCacheEntry(ctx.columnsByKey, `${profile.id}:${dbName}:${tbl.name}`, cols);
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
      ctx.setStatus(`加载表列表失败 (${dbName}): ${String(err)}`, true);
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

  async function ensureDbTablesMeta(profile: ConnectionProfile, dbName: string): Promise<TableMeta[]> {
    if (!dbName || ctx.isRedisProfile(profile)) return [];
    const key = `${profile.id}:${dbName}`;
    const cached = ctx.tablesByKey[key];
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
        ctx.tablesByKey[key] = filtered;
        ctx.schedulePersistSchemaCache(profile.id);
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
    if (!tableName.trim() || ctx.isRedisProfile(profile)) return undefined;
    const list = await ensureDbTablesMeta(profile, dbName);
    return matchTableMetaInList(list, tableName);
  }

  function isCachedView(profileId: string, dbName: string, tableName: string): boolean {
    const list = ctx.tablesByKey[`${profileId}:${dbName}`];
    if (!list || list.length === 0) return false;
    const meta = matchTableMetaInList(list, tableName);
    return isViewTableType(meta?.tableType);
  }

  function connectionsInProjectById(projectId: string): ConnectionProfile[] {
    const isFirst = ctx.projects.value[0]?.id === projectId;
    return ctx.connections.value.filter(
      (c) => c.projectId === projectId || (isFirst && !c.projectId),
    );
  }

  function syncActiveProjectForProfile(profile: ConnectionProfile) {
    const pid = profile.projectId || ctx.projects.value[0]?.id || 'default-project';
    if (ctx.activeProjectId.value !== pid) {
      ctx.activeProjectId.value = pid;
      ctx.expandedProjects[pid] = true;
      localStorage.setItem('pacer.activeProjectId', pid);
      localStorage.setItem('pacer.expandedProjects', JSON.stringify(ctx.expandedProjects));
    }
  }

  async function applyTabDatabaseBinding(
    tab: ConnectionTreeTabLike | null | undefined,
    preferSavedFileBinding = false,
  ) {
    if (!tab) return;
    if (preferSavedFileBinding && tab.path) {
      const saved = ctx.getFileDbBinding(tab.path);
      if (saved && ctx.connections.value.some((c) => c.id === saved.profileId)) {
        tab.profileId = saved.profileId;
        tab.dbName = saved.dbName || '';
      }
    }
    if (tab.profileId && !ctx.connections.value.some((c) => c.id === tab.profileId)) {
      tab.profileId = '';
      tab.dbName = '';
    }
    if (!tab.profileId) {
      const fallbackId = ctx.resolveValidProfileId(ctx.selectedProfileId.value);
      if (fallbackId) {
        tab.profileId = fallbackId;
        if (!tab.dbName && ctx.selectedDbName.value) {
          tab.dbName = ctx.selectedDbName.value;
        }
      }
    }
    const prof = ctx.connections.value.find((c) => c.id === tab.profileId);
    if (!prof) return;
    syncActiveProjectForProfile(prof);
    ctx.selectedProfileId.value = prof.id;
    ctx.selectedDbName.value = tab.dbName || '';
    if (!ctx.databasesByProfile[prof.id]) {
      await loadDatabasesForProfile(prof, !tab.dbName);
    }
    const targetDb = tab.dbName || ctx.selectedDbName.value;
    if (targetDb && !ctx.tablesByKey[`${prof.id}:${targetDb}`]) {
      void loadTablesForDb(prof, targetDb);
    }
  }

  async function refreshActiveConnections() {
    if (!isTauriRuntime()) {
      ctx.activeConnectedIds.value = [];
      return;
    }
    try {
      ctx.activeConnectedIds.value = await listActiveConnections();
    } catch {
      // non-fatal
    }
  }

  async function handleDisconnectProfile(profile: ConnectionProfile) {
    try {
      const closed = await disconnectConnection(profile.id);
      ctx.expandedProfiles[profile.id] = false;
      if (closed) {
        delete connHealthByProfile[profile.id];
        ctx.setStatus(`已主动断开数据源连接: ${profile.name}`);
        ctx.pushProjectLog({
          projectId: profile.projectId,
          profileId: profile.id,
          profileName: profile.name,
          level: 'info',
          summary: '已主动断开服务端连接会话',
        });
      } else {
        ctx.setStatus(`数据源 ${profile.name} 当前无活动会话`);
      }
    } catch (err) {
      ctx.setStatus(`断开连接失败: ${String(err)}`, true);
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
    if (!ctx.isRedisProfile(profile)) return;
    const pattern = prefix ? `${prefix}*` : '*';
    const keysList = (ctx.tablesByKey[`${profile.id}:${dbName}`] ?? [])
      .map((t) => t.name)
      .filter((k) => (prefix ? k.startsWith(prefix) : true));

    if (action === 'bigkeys') {
      const scanCmd = `SCAN 0 MATCH ${quoteRedisArg(pattern)} COUNT 500`;
      await ctx.executeStatementsBatch([scanCmd], `扫描前缀 ${pattern}`, profile, dbName);
      return;
    }

    if (action === 'expire') {
      ctx.redisExpireModal.profile = profile;
      ctx.redisExpireModal.dbName = dbName;
      ctx.redisExpireModal.prefix = prefix;
      ctx.redisExpireModal.ttlSec = 3600;
      ctx.redisExpireModal.visible = true;
      return;
    }

    if (keysList.length === 0) {
      ctx.setStatus(`当前已加载键列表中没有匹配前缀 "${pattern}" 的 Key`, true);
      return;
    }
    const previewNames =
      keysList.slice(0, 6).join(', ') + (keysList.length > 6 ? ` ... 等共 ${keysList.length} 个` : '');
    const cmd = `UNLINK ${keysList.map((k) => quoteRedisArg(k)).join(' ')}`;
    ctx.dangerContext.value = {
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
    ctx.pendingDangerAction.value = async () => {
      await ctx.executeStatementsBatch([cmd], `批量删除前缀 ${pattern}`, profile, dbName);
      await loadTablesForDb(profile, dbName);
    };
    ctx.activeModal.value = 'danger';
  }

  async function confirmRedisPrefixExpire() {
    const prof = ctx.redisExpireModal.profile;
    if (!prof) {
      ctx.redisExpireModal.visible = false;
      return;
    }
    const ttl = Math.max(1, Math.floor(Number(ctx.redisExpireModal.ttlSec) || 60));
    const prefix = ctx.redisExpireModal.prefix;
    const dbName = ctx.redisExpireModal.dbName;
    const keysList = (ctx.tablesByKey[`${prof.id}:${dbName}`] ?? [])
      .map((t) => t.name)
      .filter((k) => (prefix ? k.startsWith(prefix) : true));
    ctx.redisExpireModal.visible = false;
    if (keysList.length === 0) {
      ctx.setStatus(`当前已加载键列表中没有匹配前缀 "${prefix}*" 的 Key`, true);
      return;
    }
    const cmds = keysList.map((k) => `EXPIRE ${quoteRedisArg(k)} ${ttl}`);
    await ctx.executeStatementsBatch(cmds, `批量设置 TTL (${ttl}s)`, prof, dbName);
    await loadTablesForDb(prof, dbName);
  }

  async function toggleProfileNode(profile: ConnectionProfile) {
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    if (ctx.activeTab.value) {
      ctx.activeTab.value.profileId = profile.id;
      if (ctx.activeTab.value.path) {
        ctx.saveFileDbBinding(
          ctx.activeTab.value.path,
          profile.id,
          ctx.activeTab.value.dbName || '',
          profile.projectId || ctx.activeProjectId.value,
        );
      }
    }
    if (ctx.expandedProfiles[profile.id]) {
      ctx.expandedProfiles[profile.id] = false;
      return;
    }
    await loadDatabasesForProfile(profile, true);
    void refreshActiveConnections();
  }

  async function toggleDatabaseNode(profile: ConnectionProfile, dbName: string) {
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    ctx.selectedDbName.value = dbName;
    if (ctx.activeTab.value) {
      ctx.activeTab.value.profileId = profile.id;
      ctx.activeTab.value.dbName = dbName;
      if (ctx.activeTab.value.path) {
        ctx.saveFileDbBinding(
          ctx.activeTab.value.path,
          profile.id,
          dbName,
          profile.projectId || ctx.activeProjectId.value,
        );
      }
    }
    const key = `${profile.id}:${dbName}`;
    if (ctx.expandedDatabases[key]) {
      ctx.expandedDatabases[key] = false;
      return;
    }
    await loadTablesForDb(profile, dbName);
  }

  async function loadTableMetadata(profile: ConnectionProfile, dbName: string, tableName: string) {
    const key = `${profile.id}:${dbName}:${tableName}`;
    const reqSeq = (tableMetaLoadSeqByKey.get(key) ?? 0) + 1;
    tableMetaLoadSeqByKey.set(key, reqSeq);
    const isRedis = ctx.isRedisProfile(profile);
    try {
      const [cols, idxs, fks] = await Promise.all([
        listColumns(profile.id, dbName, tableName),
        listIndexes(profile.id, dbName, tableName).catch(() => [] as IndexMeta[]),
        isRedis
          ? Promise.resolve([] as ForeignKeyMeta[])
          : listForeignKeys(profile.id, dbName, tableName).catch(() => [] as ForeignKeyMeta[]),
      ]);
      if (tableMetaLoadSeqByKey.get(key) !== reqSeq) return;
      ctx.setBoundedCacheEntry(ctx.columnsByKey, key, cols);
      ctx.setBoundedCacheEntry(ctx.indexesByKey, key, idxs);
      ctx.setBoundedCacheEntry(ctx.foreignKeysByKey, key, fks);
    } catch (err) {
      if (tableMetaLoadSeqByKey.get(key) !== reqSeq) return;
      ctx.setStatus(`读取表元数据失败 (${tableName}): ${String(err)}`, true);
    }
  }

  async function toggleTableNode(profile: ConnectionProfile, dbName: string, tableName: string) {
    const key = `${profile.id}:${dbName}:${tableName}`;
    ctx.expandedTables[key] = !ctx.expandedTables[key];
    if (ctx.expandedTables[key] && !ctx.columnsByKey[key]) {
      await loadTableMetadata(profile, dbName, tableName);
    }
  }

  async function selectTableNode(profile: ConnectionProfile, dbName: string, tableName: string) {
    syncActiveProjectForProfile(profile);
    if (ctx.isRedisProfile(profile)) {
      ctx.openRedisKeyInVisual(profile, dbName, tableName);
      return;
    }
    ctx.inspectedTable.value = { profileId: profile.id, dbName, tableName };
    if (ctx.rightTool.value === null) {
      ctx.rightTool.value = 'structure';
    }
    await loadTableMetadata(profile, dbName, tableName);
  }

  async function refreshTransactionStatus(profileId: string, tabId?: string | null) {
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (!prof || ctx.isRedisProfile(prof) || !isTauriRuntime()) return;
    try {
      const sid = ctx.getEffectiveSessionId(tabId);
      const st = await getTransactionStatus(profileId, sid);
      ctx.txStatusBySession[ctx.getTxStatusKey(profileId, sid)] = st;
      if (!sid) ctx.txStatusByProfile[profileId] = st;
      ctx.syncTxHoldClock(profileId, st);
    } catch {
      // non-fatal
    }
  }

  async function handleProfileSelectChange(profileId: string) {
    ctx.selectedProfileId.value = profileId;
    ctx.selectedDbName.value = '';
    const tab = ctx.activeTab.value;
    if (tab) {
      tab.profileId = profileId;
      tab.dbName = '';
    }
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (prof) {
      syncActiveProjectForProfile(prof);
      void refreshTransactionStatus(prof.id);
      await loadDatabasesForProfile(prof, true);
      const finalDb = ctx.activeTab.value?.dbName || ctx.selectedDbName.value || '';
      if (ctx.activeTab.value?.path && ctx.activeTab.value.profileId === prof.id) {
        ctx.saveFileDbBinding(
          ctx.activeTab.value.path,
          prof.id,
          finalDb,
          prof.projectId || ctx.activeProjectId.value,
        );
        ctx.setStatus(
          `已为 ${ctx.activeTab.value.title} 记住执行数据源: ${prof.name}${finalDb ? ` / ${finalDb}` : ''}`,
        );
      }
    }
  }

  async function handleDbSelectChange(dbName: string) {
    ctx.selectedDbName.value = dbName;
    const tab = ctx.activeTab.value;
    if (tab) {
      tab.dbName = dbName;
      if (tab.path && ctx.activeProfile.value) {
        ctx.saveFileDbBinding(
          tab.path,
          ctx.activeProfile.value.id,
          dbName,
          ctx.activeProfile.value.projectId || ctx.activeProjectId.value,
        );
        ctx.setStatus(
          `已为 ${tab.title} 记住执行数据库: ${ctx.activeProfile.value.name}${dbName ? ` / ${dbName}` : ''}`,
        );
      }
    }
    if (!ctx.activeProfile.value) return;
    if (dbName) {
      await loadTablesForDb(ctx.activeProfile.value, dbName);
    }
  }

  async function handleSaveConnection(
    draft: ConnectionDraft,
    password: string | null,
    closeAfter: boolean,
  ) {
    ctx.busy.value = true;
    try {
      const saved = await saveConnection(draft, password);
      ctx.connections.value = await listConnections();
      ctx.editingProfile.value = saved;
      ctx.selectedProfileId.value = saved.id;
      if (ctx.activeTab.value) {
        ctx.activeTab.value.profileId = saved.id;
      }
      ctx.setStatus(`已保存数据源: ${saved.name}`);
      ctx.pushProjectLog({
        projectId: saved.projectId,
        profileId: saved.id,
        profileName: saved.name,
        level: 'success',
        summary: '已保存数据源配置',
      });
      for (const k of Object.keys(ctx.tablesByKey)) {
        if (k.startsWith(`${saved.id}:`)) {
          delete ctx.tablesByKey[k];
        }
      }
      void loadDatabasesForProfile(saved, closeAfter);
      if (closeAfter) {
        ctx.activeModal.value = 'none';
      }
      if (ctx.pacerSession.value?.connected && ctx.pacerClientPrefs.value.autoCloudBackup) {
        void pacerCloudBackupUpload(null, true)
          .then((meta) => {
            ctx.setStatus(`已保存数据源「${saved.name}」并自动同步至云端（v${meta.revision}）`);
          })
          .catch(() => {});
      }
    } catch (err) {
      const msg = String(err);
      ctx.setStatus(`保存数据源失败: ${msg}`, true);
      ctx.appendLog(`保存数据源失败: ${msg}`, 'error');
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleTestProfile(profile: ConnectionProfile) {
    ctx.busy.value = true;
    setConnHealth(profile.id, 'testing', '正在测试连接...');
    try {
      const ping = await testConnection(profile.id);
      if (ping.success) {
        setConnHealth(profile.id, 'ok', ping.serverVersion || ping.message, ping.latencyMs);
        ctx.setStatus(`连接测试成功: ${profile.name} (${ping.latencyMs}ms · ${ping.serverVersion ?? ''})`);
        ctx.pushProjectLog({
          projectId: profile.projectId,
          profileId: profile.id,
          profileName: profile.name,
          level: 'success',
          durationMs: ping.latencyMs,
          summary: `连接测试成功 (${ping.latencyMs} ms · ${ping.serverVersion ?? 'OK'})`,
        });
      } else {
        setConnHealth(profile.id, 'error', ping.message, ping.latencyMs);
        ctx.setStatus(`连接测试失败: ${ping.message}`, true);
        ctx.pushProjectLog({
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
      ctx.setStatus(`连接测试出错: ${msg}`, true);
      if (parsed.kind === 'proxy_recommended') {
        ctx.showToast(msg, 'warn');
      }
      ctx.pushProjectLog({
        projectId: profile.projectId,
        profileId: profile.id,
        profileName: profile.name,
        level: 'error',
        summary: '连接测试异常',
        detail: msg,
      });
    } finally {
      ctx.busy.value = false;
      void refreshActiveConnections();
    }
  }

  async function handleDeleteProfile(profile: ConnectionProfile) {
    try {
      await deleteConnection(profile.id);
      ctx.connections.value = await listConnections();
      const fallbackId = ctx.connections.value[0]?.id ?? '';
      if (ctx.selectedProfileId.value === profile.id) {
        ctx.selectedProfileId.value = fallbackId;
        ctx.selectedDbName.value = '';
      }
      for (const tab of ctx.tabs.value) {
        if (tab.profileId === profile.id) {
          tab.profileId = fallbackId;
          tab.dbName = '';
        }
      }
      ctx.setStatus(`已删除数据源: ${profile.name}`);
    } catch (err) {
      ctx.setStatus(`删除数据源失败: ${String(err)}`, true);
    }
  }

  async function handleInitDemoSqlite(targetProjectId?: string) {
    ctx.busy.value = true;
    try {
      const pid = targetProjectId || ctx.activeProjectId.value;
      const demo = await createDemoSqliteConnection(pid);
      ctx.connections.value = await listConnections();
      ctx.expandedProjects[pid] = true;
      ctx.selectedProfileId.value = demo.id;
      if (ctx.activeTab.value) {
        ctx.activeTab.value.profileId = demo.id;
      }
      await loadDatabasesForProfile(demo, true);
      ctx.setStatus(`示例 SQLite 数据库已就绪: ${demo.name}`);
    } catch (err) {
      ctx.setStatus(`初始化示例库失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleSubmitPassword(profileId: string, password: string) {
    ctx.busy.value = true;
    setConnHealth(profileId, 'testing', '正在验证密码...');
    try {
      const ping = await testConnection(profileId, password);
      if (!ping.success) {
        setConnHealth(profileId, 'error', ping.message, ping.latencyMs);
        ctx.setStatus(`认证失败: ${ping.message}`, true);
        return;
      }
      setConnHealth(profileId, 'ok', ping.serverVersion || ping.message, ping.latencyMs);
      ctx.activeModal.value = 'none';
      ctx.setStatus(`认证成功 (${ping.latencyMs}ms)`);
      if (ctx.pendingAfterPassword.value) {
        const fn = ctx.pendingAfterPassword.value;
        ctx.pendingAfterPassword.value = null;
        await fn();
      }
    } catch (err) {
      const msg = String(err);
      setConnHealth(profileId, 'error', msg);
      ctx.setStatus(`密码认证失败: ${msg}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleImportDbeaverPath(path: string, includePasswords: boolean) {
    ctx.busy.value = true;
    try {
      const imported = await importDbeaverPath(path, includePasswords, ctx.activeProjectId.value);
      ctx.connections.value = await listConnections();
      ctx.setStatus(
        `已从 DBeaver 导入 ${imported.length} 个数据源到「${ctx.activeProject.value?.name ?? '当前项目'}」`,
      );
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 导入',
        level: 'success',
        summary: `成功导入 ${imported.length} 个数据源`,
        detail: path,
      });
      ctx.activeModal.value = 'none';
    } catch (err) {
      const msg = String(err);
      ctx.setStatus(`导入 DBeaver 路径失败: ${msg}`, true);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 导入',
        level: 'error',
        summary: '导入 DBeaver 路径失败',
        detail: msg,
      });
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleImportDbeaverText(text: string) {
    ctx.busy.value = true;
    try {
      const imported = await importDbeaverText(text, ctx.activeProjectId.value);
      ctx.connections.value = await listConnections();
      ctx.setStatus(`已从 DBeaver 配置解析导入 ${imported.length} 个数据源`);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 导入',
        level: 'success',
        summary: `成功解析并导入 ${imported.length} 个数据源`,
      });
      ctx.activeModal.value = 'none';
    } catch (err) {
      const msg = String(err);
      ctx.setStatus(`解析 DBeaver 配置失败: ${msg}`, true);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 导入',
        level: 'error',
        summary: '解析 DBeaver 配置失败',
        detail: msg,
      });
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportDbeaverJson() {
    ctx.busy.value = true;
    try {
      ctx.exportedJson.value = await exportDbeaverJson();
      ctx.setStatus('已生成 DBeaver 兼容 data-sources.json（不含明文密码）');
    } catch (err) {
      ctx.setStatus(`导出 DBeaver JSON 失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportDbeaverDbp(
    includePasswords = true,
    profileIds?: string[],
    defaultName = 'pacer-dbeaver-export.dbp',
  ) {
    ctx.busy.value = true;
    try {
      const savePath = await pickSaveDbeaverDbpPath(defaultName);
      if (!savePath) return;
      const res = await exportDbeaverDbp(savePath, includePasswords, profileIds);
      const pwdTip = res.includedPasswords ? '含 AES 加密账号密码' : '不含密码';
      ctx.setStatus(`已导出 ${res.count} 个数据源到 DBeaver 项目包 (${pwdTip}) -> ${res.path}`);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 导出',
        level: 'success',
        summary: `已导出 ${res.count} 个数据源 (${pwdTip})`,
        detail: res.path,
      });
    } catch (err) {
      ctx.setStatus(`导出 DBeaver 项目包失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportDbeaverFolder(includePasswords = true, profileIds?: string[]) {
    ctx.busy.value = true;
    try {
      const dirPath = await pickExportFolderPath();
      if (!dirPath) return;
      const res = await exportDbeaverFolder(dirPath, includePasswords, profileIds);
      const pwdTip = res.includedPasswords ? '含加密凭证文件 credentials-config.json' : '仅连接结构';
      ctx.setStatus(`已导出 ${res.count} 个数据源至目录 (${pwdTip}) -> ${res.path}`);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'DBeaver 目录导出',
        level: 'success',
        summary: `已导出 ${res.count} 个数据源 (${res.files.length} 个文件)`,
        detail: res.files.join('\n'),
      });
    } catch (err) {
      ctx.setStatus(`导出 DBeaver 目录失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportConnectionsXlsx(
    includePasswords = false,
    profileIds?: string[],
    defaultName = 'pacer-connections-accounts.xlsx',
  ) {
    ctx.busy.value = true;
    try {
      const savePath = await pickSaveXlsxPath(defaultName);
      if (!savePath) return;
      const res = await exportConnectionsXlsx(savePath, includePasswords, profileIds);
      ctx.setStatus(`已导出 ${res.count} 条数据源账号到 Excel (.xlsx) -> ${res.path}`);
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: 'Excel 账号导出',
        level: 'success',
        summary: `已导出 ${res.count} 条数据源账号到 Excel`,
        detail: res.path,
      });
    } catch (err) {
      ctx.setStatus(`导出 Excel (.xlsx) 失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportSingleProfileToDbeaver(profile: ConnectionProfile) {
    const safe = profile.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
    await handleExportDbeaverDbp(true, [profile.id], `${safe || 'connection'}.dbp`);
  }

  async function handleExportProjectToDbeaver(project: WorkspaceProject) {
    const ids = connectionsInProjectById(project.id).map((c) => c.id);
    if (ids.length === 0) {
      ctx.setStatus(`项目「${project.name}」暂无数据源可导出`, true);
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
    ctx.busy.value = true;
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
      ctx.setStatus(msg);
      ctx.showToast(`已导出 ${res.count} 个连接到跨机连接包（${encTip}）`, 'info');
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: '跨机连接包导出',
        level: 'success',
        summary: `已导出 ${res.count} 个数据源 (${encTip})`,
        detail: res.path,
      });
    } catch (err) {
      const msg = `导出 Pacer 连接包失败: ${String(err)}`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'error');
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleImportPacerBundle(
    path: string,
    passphrase = '',
    mergeMode: 'merge' | 'replace' = 'merge',
  ) {
    ctx.busy.value = true;
    try {
      const res = await importPacerBundle(path, passphrase, mergeMode);
      await refreshProjectsAndConnections();
      if (!ctx.selectedProfileId.value && ctx.connections.value.length > 0) {
        ctx.selectedProfileId.value = ctx.connections.value[0].id;
        if (ctx.activeTab.value && !ctx.activeTab.value.profileId) {
          ctx.activeTab.value.profileId = ctx.connections.value[0].id;
        }
      }
      const msg = `已导入 Pacer 连接包：新增 ${res.importedConnections} 个、更新 ${res.updatedConnections} 个连接，恢复 ${res.importedCredentials} 条账号密码，现可直接连接使用`;
      ctx.setStatus(msg);
      ctx.showToast(msg, 'info');
      ctx.pushProjectLog({
        projectId: ctx.activeProjectId.value,
        profileName: '跨机连接包导入',
        level: 'success',
        summary: msg,
        detail: res.warnings.length > 0 ? res.warnings.join('\n') : path,
      });
      ctx.activeModal.value = 'none';
    } catch (err) {
      const raw = String(err);
      const msg = raw.includes('PASSPHRASE_REQUIRED')
        ? '该连接包已加密，请输入导出时设置的传输加密口令后再导入'
        : `导入 Pacer 连接包失败: ${raw}`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'error');
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleExportSingleProfileToPacerBundle(profile: ConnectionProfile) {
    const safe = profile.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
    await handleExportPacerBundle(true, '', [profile.id], `${safe || 'connection'}.pacer-conn`);
  }

  async function handleExportProjectToPacerBundle(project: WorkspaceProject) {
    const ids = connectionsInProjectById(project.id).map((c) => c.id);
    if (ids.length === 0) {
      ctx.setStatus(`项目「${project.name}」暂无数据源可导出`, true);
      return;
    }
    const safe = project.name.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
    await handleExportPacerBundle(true, '', ids, `${safe || 'project'}.pacer-conn`);
  }

  async function ensureTableColumns(
    profile: ConnectionProfile,
    dbName: string,
    tableName: string,
  ): Promise<ColumnMeta[]> {
    const cKey = `${profile.id}:${dbName}:${tableName}`;
    if (!ctx.columnsByKey[cKey]) {
      await loadTableMetadata(profile, dbName, tableName);
    }
    return ctx.columnsByKey[cKey] ?? [];
  }

  function insertGeneratedSqlSnippet(profile: ConnectionProfile, dbName: string, snippet: string) {
    if (ctx.editorCollapsed.value) {
      ctx.setEditorCollapsed(false);
    }
    if (!ctx.activeTab.value) {
      ctx.createNewConsoleTab(snippet, profile.id, dbName);
    } else {
      ctx.insertEditorText(snippet);
    }
  }

  async function handleQueryTop100(profile: ConnectionProfile, dbName: string, tableName: string) {
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    ctx.selectedDbName.value = dbName;
    if (ctx.activeTab.value && !ctx.activeTab.value.path) {
      ctx.activeTab.value.profileId = profile.id;
      ctx.activeTab.value.dbName = dbName;
    }
    if (ctx.isRedisProfile(profile)) {
      ctx.openRedisKeyInVisual(profile, dbName, tableName);
      return;
    }
    const engineKey = ctx.engineKeyOf(profile);
    const pageSize = ctx.maxRowsLimit.value ?? 100;
    const sql = `${buildTablePageQuerySql({
      dbName,
      tableName,
      engineKey,
      limit: pageSize,
      offset: 0,
    })};`;
    await ctx.executeStatementsBatch([sql], `${tableName} (前${pageSize}行)`, profile, dbName, tableName);
  }

  async function handleCountTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    syncActiveProjectForProfile(profile);
    if (ctx.isRedisProfile(profile)) {
      const tbl = (ctx.tablesByKey[`${profile.id}:${dbName}`] ?? []).find((t) => t.name === tableName);
      const cmd = buildRedisCountCommand(tableName, tbl?.tableType);
      await ctx.executeStatementsBatch([cmd], `${tableName} (长度统计)`, profile, dbName);
      return;
    }
    const engineKey = ctx.engineKeyOf(profile);
    const quotedTable = quoteIdentifier(tableName, engineKey);
    const sql = `SELECT COUNT(*) AS total_rows FROM ${quotedTable};`;
    await ctx.executeStatementsBatch([sql], `${tableName} (行数统计)`, profile, dbName, tableName);
  }

  async function handleViewDdl(profile: ConnectionProfile, dbName: string, tableName: string) {
    ctx.busy.value = true;
    try {
      const ddl = await getTableDdl(profile.id, dbName, tableName);
      ctx.ddlText.value = ddl;
      ctx.ddlTitle.value = `${profile.name} · ${dbName}.${tableName}`;
      ctx.openServiceTab('ddl');
      ctx.setStatus(
        ctx.isRedisProfile(profile) ? `已加载 Redis Key 详情: ${tableName}` : `已加载表 DDL: ${tableName}`,
      );
    } catch (err) {
      ctx.setStatus(`获取详情失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleGenSelect(profile: ConnectionProfile, dbName: string, tableName: string) {
    if (ctx.isRedisProfile(profile)) {
      const tbl = (ctx.tablesByKey[`${profile.id}:${dbName}`] ?? []).find((t) => t.name === tableName);
      const limit = ctx.maxRowsLimit.value ?? 100;
      const cmd = `${buildRedisInspectCommand(tableName, tbl?.tableType, limit)}\n`;
      insertGeneratedSqlSnippet(profile, dbName, cmd);
      ctx.setStatus(`已生成 Redis Key ${tableName} 查询命令到编辑器`);
      return;
    }
    const cols = await ensureTableColumns(profile, dbName, tableName);
    const engineKey = ctx.engineKeyOf(profile);
    const quotedTable = quoteIdentifier(tableName, engineKey);
    const colList =
      cols.length > 0 ? cols.map((c) => `  ${quoteIdentifier(c.name, engineKey)}`).join(',\n') : '  *';
    const snippet = `SELECT\n${colList}\nFROM ${quotedTable}\nLIMIT 100;\n`;
    insertGeneratedSqlSnippet(profile, dbName, snippet);
    ctx.setStatus(`已生成 ${tableName} 查询语句到编辑器`);
  }

  async function handleGenInsert(profile: ConnectionProfile, dbName: string, tableName: string) {
    const cols = await ensureTableColumns(profile, dbName, tableName);
    const engineKey = ctx.engineKeyOf(profile);
    const quotedTable = quoteIdentifier(tableName, engineKey);
    const targetCols = cols.length > 0 ? cols.map((c) => c.name) : ['col1', 'col2'];
    const qCols = targetCols.map((c) => `  ${quoteIdentifier(c, engineKey)}`);
    const qVals =
      cols.length > 0
        ? cols.map((c) => `  :${c.name} /* ${c.dataType} */`)
        : ['  :val1', '  :val2'];
    const snippet = `INSERT INTO ${quotedTable} (\n${qCols.join(',\n')}\n) VALUES (\n${qVals.join(',\n')}\n);\n`;
    insertGeneratedSqlSnippet(profile, dbName, snippet);
    ctx.setStatus(`已生成 ${tableName} INSERT 模板（支持参数绑定执行）`);
  }

  async function handleGenUpdate(profile: ConnectionProfile, dbName: string, tableName: string) {
    const cols = await ensureTableColumns(profile, dbName, tableName);
    const engineKey = ctx.engineKeyOf(profile);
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
    ctx.setStatus(`已生成 ${tableName} UPDATE 安全模板`);
  }

  async function handleCopyTableColumns(profile: ConnectionProfile, dbName: string, tableName: string) {
    const cols = await ensureTableColumns(profile, dbName, tableName);
    if (cols.length === 0) {
      ctx.setStatus(`未读取到表 ${tableName} 的字段列表`, true);
      return;
    }
    await ctx.copyText(cols.map((c) => c.name).join(', '));
    ctx.setStatus(`已复制 ${tableName} 全部 ${cols.length} 个列名到剪贴板`);
  }

  async function handleRefreshProfile(profile: ConnectionProfile) {
    await loadDatabasesForProfile(profile, false);
    ctx.setStatus(`已刷新数据源「${profile.name}」的数据库列表`);
  }

  async function handleRefreshDatabase(profile: ConnectionProfile, dbName: string) {
    await loadTablesForDb(profile, dbName);
    ctx.setStatus(`已刷新 ${profile.name} / ${dbName} 表列表`);
  }

  async function handleRefreshTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    await loadTableMetadata(profile, dbName, tableName);
    ctx.setStatus(`已刷新表 ${tableName} 字段与索引元数据`);
  }

  function handleDuplicateProfile(profile: ConnectionProfile) {
    const cloned: ConnectionProfile = {
      ...profile,
      id: '',
      name: `${profile.name} (副本)`,
    };
    ctx.openConnectionModal(cloned);
  }

  function handleNewConsoleForDb(profile: ConnectionProfile, dbName: string) {
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    ctx.selectedDbName.value = dbName;
    if (ctx.isRedisProfile(profile)) {
      ctx.redisWorkspaceMode.value = 'console';
    }
    const seed = ctx.isRedisProfile(profile)
      ? `-- Redis 命令控制台: ${profile.name} (${dbName})\n-- 常用命令: PING | INFO keyspace | SCAN 0 COUNT 50 | GET key | HGETALL key | LRANGE key 0 99 | ZRANGE key 0 99 WITHSCORES\nSCAN 0 COUNT 50\n`
      : '';
    ctx.createNewConsoleTab(seed, profile.id, dbName);
    ctx.setStatus(`已新建查询控制台 -> ${profile.name} / ${dbName}`);
  }

  function handleOpenCreateDatabase(profile: ConnectionProfile) {
    if (ctx.isRedisProfile(profile)) {
      const msg = 'Redis 为固定逻辑库（db0-db15），无需新建数据库';
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    const rawType = typeof profile.dbType === 'string' ? profile.dbType : Object.values(profile.dbType)[0] ?? '';
    if (rawType.toLowerCase().includes('sqlite')) {
      const msg = 'SQLite 为单文件数据库，请通过右键「新建数据源实例...」创建新库文件';
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    ctx.toolDbContext.value = {
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey: ctx.engineKeyOf(profile),
      dbName: '',
    };
    ctx.activeToolModal.value = 'create-database';
  }

  async function resolveTargetDbContext(
    profile: ConnectionProfile,
    dbName: string,
  ): Promise<string | null> {
    if (!ctx.databasesByProfile[profile.id]) {
      await loadDatabasesForProfile(profile, false);
    }
    const availableDbs = (ctx.databasesByProfile[profile.id] ?? []).map((d) => d.name);
    const targetDb =
      dbName ||
      (ctx.selectedDbName.value && availableDbs.includes(ctx.selectedDbName.value)
        ? ctx.selectedDbName.value
        : availableDbs[0] || '');
    if (!targetDb) {
      const msg = '当前实例暂无可用数据库，请先右键「新建数据库 / Schema」';
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return null;
    }
    ctx.selectedDbName.value = targetDb;
    ctx.toolDbContext.value = {
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey: ctx.engineKeyOf(profile),
      dbName: targetDb,
      availableDatabases: availableDbs,
    };
    return targetDb;
  }

  async function handleOpenCreateTable(profile: ConnectionProfile, dbName: string) {
    if (ctx.isRedisProfile(profile)) {
      ctx.setStatus('Redis 为键值数据库，请在控制台直接执行 SET / HSET / LPUSH / ZADD 创建键值', true);
      return;
    }
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    const resolved = await resolveTargetDbContext(profile, dbName);
    if (!resolved) return;
    ctx.activeToolModal.value = 'create-table';
  }

  async function handleOpenCreateView(profile: ConnectionProfile, dbName: string) {
    if (ctx.isRedisProfile(profile)) {
      ctx.setStatus('Redis 不支持视图对象', true);
      return;
    }
    syncActiveProjectForProfile(profile);
    ctx.selectedProfileId.value = profile.id;
    const resolved = await resolveTargetDbContext(profile, dbName);
    if (!resolved) return;
    ctx.activeToolModal.value = 'create-view';
  }

  function openCreateTableFromToolbar() {
    const prof = ctx.activeProfile.value ?? ctx.connections.value[0];
    if (!prof) {
      ctx.setStatus('请先创建并连接数据源，再使用可视化新建数据表', true);
      return;
    }
    const dbName =
      ctx.activeTab.value?.dbName || ctx.selectedDbName.value || ctx.databasesByProfile[prof.id]?.[0]?.name || '';
    if (!dbName) {
      ctx.setStatus('请先选择一个目标数据库，再使用可视化新建数据表', true);
      return;
    }
    void handleOpenCreateTable(prof, dbName);
  }

  async function handleExportDbDdl(profile: ConnectionProfile, dbName: string) {
    if (ctx.isRedisProfile(profile)) {
      ctx.setStatus('Redis 不使用建表 DDL，可点击任意 Key 查看详细信息模板');
      return;
    }
    ctx.busy.value = true;
    try {
      let tables = ctx.tablesByKey[`${profile.id}:${dbName}`];
      if (!tables || tables.length === 0) {
        tables = await listTables(profile.id, dbName);
        ctx.tablesByKey[`${profile.id}:${dbName}`] = tables;
      }
      if (tables.length === 0) {
        ctx.setStatus(`数据库 ${dbName} 暂无可导出的表`, true);
        return;
      }
      const parts: string[] = [
        `-- Pacer 全量建表 DDL 导出`,
        `-- 数据源: ${profile.name} (${ctx.engineKeyOf(profile)})`,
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
      ctx.createNewConsoleTab(parts.join('\n'), profile.id, dbName);
      if (ctx.activeTab.value) {
        ctx.activeTab.value.title = `${dbName}_ddl.sql`;
      }
      ctx.setStatus(`已导出 ${dbName} 共 ${tables.length} 张表的建表 DDL 到新标签页`);
    } catch (err) {
      ctx.setStatus(`导出全库 DDL 失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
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
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    const cols = await ensureTableColumns(profile, dbName, tableName);
    ctx.toolTableContext.value = {
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey: ctx.engineKeyOf(profile),
      dbName,
      tableName,
      columns: cols,
    };
    ctx.activeToolModal.value = 'import-data';
  }

  async function handleOpenGenEntityCode(
    profile: ConnectionProfile,
    dbName: string,
    tableName: string,
  ) {
    const cols = await ensureTableColumns(profile, dbName, tableName);
    ctx.toolTableContext.value = {
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey: ctx.engineKeyOf(profile),
      dbName,
      tableName,
      columns: cols,
    };
    ctx.activeToolModal.value = 'codegen';
  }

  async function handleGenMockData(profile: ConnectionProfile, dbName: string, tableName: string) {
    const meta = await findTableMetaInDb(profile, dbName, tableName);
    if (isViewTableType(meta?.tableType)) {
      const msg = `「${tableName}」是数据库视图，不能生成写入数据的 INSERT 语句！`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    const cols = await ensureTableColumns(profile, dbName, tableName);
    if (cols.length === 0) {
      ctx.setStatus(`未能读取 ${tableName} 的字段定义，请先刷新元数据`, true);
      return;
    }
    const sql = generateMockInsertSql(tableName, dbName, cols, ctx.engineKeyOf(profile), 10);
    insertGeneratedSqlSnippet(profile, dbName, `${sql}\n`);
    ctx.setStatus(`已生成 ${tableName} 10 行 Mock INSERT 数据到编辑器`);
  }

  async function handleOpenRenameTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    if (!ctx.isRedisProfile(profile) && isCachedView(profile.id, dbName, tableName)) {
      const msg = `「${tableName}」是数据库视图，请通过视图 DDL 修改定义！`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    ctx.toolTableContext.value = {
      profileId: profile.id,
      profileName: profile.name,
      profileEnv: profile.env,
      engineKey: ctx.engineKeyOf(profile),
      dbName,
      tableName,
      columns: ctx.columnsByKey[`${profile.id}:${dbName}:${tableName}`] ?? [],
    };
    ctx.activeToolModal.value = 'rename-table';
  }

  async function handleTruncateTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    const meta = await findTableMetaInDb(profile, dbName, tableName);
    if (isViewTableType(meta?.tableType)) {
      const msg = `「${tableName}」是数据库视图，不能执行 TRUNCATE 清空操作！`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    const sql = buildTruncateTableSql(dbName, tableName, ctx.engineKeyOf(profile));
    await ctx.runStatementsWithGuard([sql], `清空 ${tableName}`, profile, dbName, true);
  }

  async function handleDropTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    const meta = ctx.isRedisProfile(profile)
      ? undefined
      : await findTableMetaInDb(profile, dbName, tableName);
    const isView = isViewTableType(meta?.tableType);
    const isMatView = (meta?.tableType ?? '').toUpperCase().includes('MATERIALIZED');
    const sql = isView
      ? buildDropViewSql(dbName, tableName, ctx.engineKeyOf(profile), isMatView)
      : buildDropTableSql(dbName, tableName, ctx.engineKeyOf(profile));
    const label = ctx.isRedisProfile(profile)
      ? `删除 Key ${tableName}`
      : isView
        ? `删除视图 ${tableName}`
        : `删除表 ${tableName}`;
    await ctx.runStatementsWithGuard([sql], label, profile, dbName, true);
  }

  async function handleRunToolStatements(
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb = false,
    refreshProfile = false,
  ) {
    ctx.activeToolModal.value = 'none';
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (!prof) {
      ctx.setStatus('未找到目标数据源连接', true);
      return;
    }
    await ctx.runStatementsWithGuard(statements, label, prof, dbName, true);
    if (refreshProfile) {
      await loadDatabasesForProfile(prof, false);
    } else if (refreshDb && dbName) {
      await loadTablesForDb(prof, dbName);
    }
  }

  function handleSendToolSqlToEditor(sql: string, profileId?: string, dbName?: string) {
    ctx.activeToolModal.value = 'none';
    const prof = profileId
      ? ctx.connections.value.find((c) => c.id === profileId)
      : ctx.activeProfile.value;
    if (prof && dbName) {
      insertGeneratedSqlSnippet(prof, dbName, `${sql}\n`);
    } else if (ctx.activeTab.value) {
      ctx.insertEditorText(`${sql}\n`);
    } else {
      ctx.createNewConsoleTab(`${sql}\n`, profileId, dbName);
    }
    ctx.setStatus('已将生成的语句写入控制台编辑器');
  }

  function toggleFavorite(profile: ConnectionProfile, dbName: string, tableName: string) {
    const idx = ctx.favorites.value.findIndex(
      (f) => f.profileId === profile.id && f.dbName === dbName && f.tableName === tableName,
    );
    if (idx >= 0) {
      ctx.favorites.value.splice(idx, 1);
      ctx.setStatus(`已从常用收藏移除: ${dbName}.${tableName}`);
    } else {
      ctx.favorites.value.unshift({
        profileId: profile.id,
        dbName,
        tableName,
        isRedis: ctx.isRedisProfile(profile),
      });
      if (ctx.favorites.value.length > 60) {
        ctx.favorites.value.length = 60;
      }
      ctx.setStatus(`已收藏常用对象: ${dbName}.${tableName}`);
    }
    try {
      localStorage.setItem(FAVORITES_STORAGE_KEY, JSON.stringify(ctx.favorites.value));
    } catch {
      // non-fatal
    }
  }

  async function handleTestAllConnections() {
    if (ctx.batchTesting.value) return;
    const projectConns = connectionsInProjectById(ctx.activeProjectId.value);
    const targets = projectConns.length > 0 ? projectConns : ctx.connections.value;
    if (targets.length === 0) {
      ctx.setStatus('当前项目暂无可测试的数据源连接', true);
      return;
    }
    ctx.batchTesting.value = true;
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
      ctx.setStatus(`批量测活完成：${okCount} 个连接正常，${errCount} 个异常`, errCount > 0 && okCount === 0);
    } finally {
      ctx.batchTesting.value = false;
    }
  }

  function resolveActiveDbTarget(
    explicitProfile?: ConnectionProfile | null,
    explicitDb?: string,
  ): { profile: ConnectionProfile; dbName: string } | null {
    const prof = explicitProfile ?? ctx.activeProfile.value ?? ctx.connections.value[0];
    if (!prof) {
      ctx.setStatus('请先创建或选择一个数据源连接', true);
      return null;
    }
    const dbName =
      explicitDb ||
      (prof.id === ctx.activeTab.value?.profileId ? ctx.activeTab.value?.dbName : '') ||
      (prof.id === ctx.selectedProfileId.value ? ctx.selectedDbName.value : '') ||
      ctx.databasesByProfile[prof.id]?.[0]?.name ||
      (ctx.isRedisProfile(prof) ? 'db0' : '');
    return { profile: prof, dbName };
  }

  function handleOpenObjectSearch(profile?: ConnectionProfile, dbName?: string) {
    const target = resolveActiveDbTarget(profile, dbName);
    ctx.advancedInitialProfileId.value = target?.profile.id ?? ctx.connections.value[0]?.id ?? '';
    ctx.advancedInitialDbName.value = target?.dbName ?? '';
    ctx.advancedInitialTableName.value = '';
    ctx.advancedModalKind.value = 'object-search';
  }

  function handleOpenSchemaDiff(profile?: ConnectionProfile, dbName?: string, tableName?: string) {
    const target = resolveActiveDbTarget(profile, dbName);
    ctx.advancedInitialProfileId.value = target?.profile.id ?? '';
    ctx.advancedInitialDbName.value = target?.dbName ?? '';
    ctx.advancedInitialTableName.value = tableName ?? ctx.inspectedTable.value?.tableName ?? '';
    ctx.advancedModalKind.value = 'schema-diff';
  }

  function handleOpenAlterTable(profile: ConnectionProfile, dbName: string, tableName: string) {
    if (ctx.isRedisProfile(profile)) {
      void handleOpenRedisEditKey(profile, dbName, tableName);
      return;
    }
    if (isCachedView(profile.id, dbName, tableName)) {
      const msg = `「${tableName}」是数据库视图，不能修改表结构！`;
      ctx.setStatus(msg, true);
      ctx.showToast(msg, 'warn');
      return;
    }
    syncActiveProjectForProfile(profile);
    ctx.advancedInitialProfileId.value = profile.id;
    ctx.advancedInitialDbName.value = dbName;
    ctx.advancedInitialTableName.value = tableName;
    ctx.advancedModalKind.value = 'alter-table';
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
    ctx.selectedProfileId.value = profile.id;
    ctx.selectedDbName.value = dbName || 'db0';
    if (ctx.activeTab.value && !ctx.activeTab.value.path) {
      ctx.activeTab.value.profileId = profile.id;
      ctx.activeTab.value.dbName = dbName || 'db0';
    }
    ctx.redisWorkspaceMode.value = 'visual';
    ctx.redisNewKeyTrigger.value += 1;
  }

  async function handleOpenRedisEditKey(profile: ConnectionProfile, dbName: string, keyName: string) {
    ctx.openRedisKeyInVisual(profile, dbName, keyName);
  }

  async function handleDumpSql(
    profile: ConnectionProfile,
    dbName: string,
    tableNames: string[] | null,
    includeData: boolean,
  ) {
    if (ctx.isRedisProfile(profile)) {
      ctx.setStatus('Redis 不支持导出 SQL 转储文件，请在结果网格中导出 XLSX/JSON/CSV', true);
      return;
    }
    const baseName =
      tableNames && tableNames.length === 1
        ? `${tableNames[0]}${includeData ? '_full' : '_schema'}.sql`
        : `${dbName || profile.name}${includeData ? '_full' : '_schema'}.sql`;
    const safeFileName = baseName.replace(/[^\w.\-\u4e00-\u9fa5]/g, '_');
    const savePath = await pickSaveSqlDumpPath(safeFileName);
    if (!savePath) return;

    ctx.busy.value = true;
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
      ctx.setStatus(`SQL 转储完成：${res.tableCount} 张表，${res.rowCount} 行数据 -> ${res.path}${truncNote}`);
      ctx.pushProjectLog({
        projectId: profile.projectId,
        profileId: profile.id,
        profileName: profile.name,
        dbName,
        level: 'success',
        summary: `已转储 SQL 文件 (${res.tableCount} 表, ${res.rowCount} 行)${truncNote}`,
        detail: res.path,
      });
    } catch (err) {
      ctx.setStatus(`转储 SQL 文件失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleRunLocalSqlFile(profile: ConnectionProfile, dbName: string) {
    const path = await pickSqlScriptFile();
    if (!path) return;
    const fileName = path.split(/[\\/]/).pop() || path;
    if (ctx.isRedisProfile(profile)) {
      try {
        const opened = await openTextFile(path);
        const stmts = splitRedisCommands(opened.content.trim());
        if (stmts.length === 0) {
          ctx.setStatus('所选命令文件为空', true);
          return;
        }
        await ctx.runStatementsWithGuard(stmts, `运行脚本 ${opened.name}`, profile, dbName, true);
      } catch (err) {
        ctx.setStatus(`读取或执行命令文件失败: ${String(err)}`, true);
      }
      return;
    }

    ctx.busy.value = true;
    ctx.queryExecuting.value = true;
    const queryId = ctx.startQueryTimer();
    ctx.openServiceTab('output');
    ctx.setStatus(`正在服务端流式执行脚本 ${fileName}...`);
    ctx.pushProjectLog({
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
          ctx.setStatus(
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
      ctx.setStatus(
        `脚本执行完成 ${fileName}：共 ${res.totalStatements} 条 · 成功 ${res.succeededStatements} 条 · ${res.durationMs} ms${tail}`,
        res.failedStatements > 0 || res.cancelled,
      );
      ctx.pushProjectLog({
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
      void ctx.refreshHistory();
    } catch (err) {
      ctx.setStatus(`流式执行 SQL 脚本失败: ${String(err)}`, true);
    } finally {
      ctx.stopQueryTimer();
      ctx.queryExecuting.value = false;
      ctx.busy.value = false;
      void refreshActiveConnections();
      void refreshTransactionStatus(profile.id);
    }
  }

  async function handleExportFullQuery(tab: ResultTabItem, format: 'xlsx' | 'csv' | 'json') {
    const defaultName = `${tab.sourceTable || 'query_result'}_full.${format}`;
    const savePath = await pickQueryExportPath(defaultName, format);
    if (!savePath) return;

    ctx.busy.value = true;
    ctx.queryExecuting.value = true;
    const queryId = ctx.startQueryTimer();
    ctx.setStatus(`正在流式导出完整结果集至 ${format.toUpperCase()}...`);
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
          ctx.setStatus(`正在流式导出 (${format.toUpperCase()})：已写入 ${prog.exportedRows} 行...`);
        },
      });
      ctx.setStatus(`流式导出完成：共写入 ${res.exportedRows} 行 · ${res.durationMs} ms -> ${res.path}`);
      ctx.pushProjectLog({
        projectId: ctx.connections.value.find((c) => c.id === tab.profileId)?.projectId,
        profileId: tab.profileId,
        profileName: tab.profileName,
        dbName: tab.dbName || undefined,
        level: 'success',
        durationMs: res.durationMs,
        summary: `流式导出 ${res.exportedRows} 行至 ${format.toUpperCase()}`,
        detail: res.path,
      });
    } catch (err) {
      ctx.setStatus(`流式导出查询结果失败: ${String(err)}`, true);
    } finally {
      ctx.stopQueryTimer();
      ctx.queryExecuting.value = false;
      ctx.busy.value = false;
    }
  }

  function handleOpenServerMonitor(profile?: ConnectionProfile) {
    const prof = profile ?? ctx.activeProfile.value ?? ctx.connections.value[0] ?? null;
    if (!prof) {
      ctx.setStatus('请先创建并选择数据源，再打开服务器监控', true);
      return;
    }
    ctx.serverMonitorProfile.value = prof;
    if (ctx.onOpenDockedServerMonitor?.(prof)) {
      return;
    }
    ctx.serverMonitorVisible.value = true;
  }

  async function handleKillServerSession(sql: string, label: string, profile: ConnectionProfile) {
    await ctx.runStatementsWithGuard([sql], label, profile, '', true);
  }

  async function handleOpenErDiagram(profile?: ConnectionProfile, dbName?: string) {
    const target = resolveActiveDbTarget(profile, dbName);
    if (!target || !target.dbName) {
      ctx.setStatus('请先选择一个关系型数据库后再查看 ER 关系图', true);
      return;
    }
    if (ctx.isRedisProfile(target.profile)) {
      ctx.setStatus('Redis 为键值数据库，不适用 ER 表关系图', true);
      return;
    }
    syncActiveProjectForProfile(target.profile);
    ctx.busy.value = true;
    try {
      const tKey = `${target.profile.id}:${target.dbName}`;
      let tables = ctx.tablesByKey[tKey];
      if (!tables || tables.length === 0) {
        tables = await listTables(target.profile.id, target.dbName);
        ctx.tablesByKey[tKey] = tables;
      }
      const toFetch = tables
        .slice(0, 48)
        .filter(
          (tb) =>
            !ctx.columnsByKey[`${target.profile.id}:${target.dbName}:${tb.name}`] ||
            !ctx.foreignKeysByKey[`${target.profile.id}:${target.dbName}:${tb.name}`],
        );
      for (let i = 0; i < toFetch.length; i += 6) {
        const batch = toFetch.slice(i, i + 6);
        await Promise.all(
          batch.map(async (tb) => {
            const ck = `${target.profile.id}:${target.dbName}:${tb.name}`;
            const [colsRes, fksRes] = await Promise.all([
              ctx.columnsByKey[ck]
                ? Promise.resolve(ctx.columnsByKey[ck])
                : listColumns(target.profile.id, target.dbName, tb.name).catch(() => [] as ColumnMeta[]),
              ctx.foreignKeysByKey[ck]
                ? Promise.resolve(ctx.foreignKeysByKey[ck])
                : listForeignKeys(target.profile.id, target.dbName, tb.name).catch(() => [] as ForeignKeyMeta[]),
            ]);
            ctx.setBoundedCacheEntry(ctx.columnsByKey, ck, colsRes);
            ctx.setBoundedCacheEntry(ctx.foreignKeysByKey, ck, fksRes);
          }),
        );
      }
      ctx.erDiagramProfile.value = target.profile;
      ctx.erDiagramDbName.value = target.dbName;
      if (ctx.onOpenDockedErDiagram?.(target.profile, target.dbName)) {
        return;
      }
      ctx.erDiagramVisible.value = true;
    } catch (err) {
      ctx.setStatus(`加载 ER 关系图元数据失败: ${String(err)}`, true);
    } finally {
      ctx.busy.value = false;
    }
  }

  async function handleRunAdvancedStatements(
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb = false,
  ) {
    const editedTable = ctx.advancedInitialTableName.value;
    ctx.advancedModalKind.value = 'none';
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (!prof) {
      ctx.setStatus('未找到目标数据源连接', true);
      return;
    }
    await ctx.runStatementsWithGuard(statements, label, prof, dbName, true);
    if (refreshDb) {
      if (editedTable) {
        delete ctx.columnsByKey[`${prof.id}:${dbName}:${editedTable}`];
        delete ctx.indexesByKey[`${prof.id}:${dbName}:${editedTable}`];
      }
      await loadTablesForDb(prof, dbName);
      if (editedTable && !ctx.isRedisProfile(prof)) {
        await loadTableMetadata(prof, dbName, editedTable);
      }
    }
  }

  function handleSendAdvancedSqlToEditor(sql: string, profileId?: string, dbName?: string) {
    ctx.advancedModalKind.value = 'none';
    handleSendToolSqlToEditor(sql, profileId, dbName);
  }

  function handleJumpQueryFromTool(profileId: string, dbName: string, tableName: string) {
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (prof) {
      void handleQueryTop100(prof, dbName, tableName);
    }
  }

  function handleJumpStructureFromTool(profileId: string, dbName: string, tableName: string) {
    const prof = ctx.connections.value.find((c) => c.id === profileId);
    if (prof) {
      void selectTableNode(prof, dbName, tableName);
    }
  }

  return {
    connHealthByProfile,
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
  };
}
