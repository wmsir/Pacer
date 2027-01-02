import { computed, ref, type ComputedRef, type Ref } from 'vue';
import type { ConnectionProfile, DatabaseMeta, MarkdownSqlBlock, TableMeta } from '../api/ipc';
import type { SearchEverywhereItem } from '../components/Modals.vue';
import type { ZenithPolicyRlsTab } from '../components/ZenithPolicyAndRlsModal.vue';
import type { ConnectionFolderDiagTab } from '../components/ConnectionFolderAndDiagModal.vue';
import { buildAppSearchEverywhereBaseActions } from './useUltimateParityWorkspace';

export interface ZenithTabLike {
  id: string;
  title: string;
  path: string | null;
  fileKind: string;
  content: string;
  profileId: string;
  dbName: string;
  cursor: { selectedText: string };
}

export interface UseZenithStudioWorkspaceDeps {
  activeModal: Ref<string>;
  connections: Ref<ConnectionProfile[]>;
  activeProfile: ComputedRef<ConnectionProfile | null>;
  activeTab: ComputedRef<ZenithTabLike | null>;
  tabs: Ref<ZenithTabLike[]>;
  activeTabId: Ref<string>;
  selectedDbName: Ref<string>;
  inspectedTable: Ref<{ profileId: string; dbName: string; tableName: string } | null>;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  activeMdBlocks: ComputedRef<MarkdownSqlBlock[]>;
  filesDockSide: Ref<'left' | 'right'>;
  activeExplainDialectLabel: ComputedRef<string>;
  localeNativeName: ComputedRef<string>;
  t: (k: any) => string;
  getShortcut: (id: string) => string;
  editorRef: Ref<{ getSelectedText?: () => string; jumpToLine?: (line: number) => void } | null>;
  setStatus: (msg: string, isError?: boolean) => void;
  selectTableNode: (prof: ConnectionProfile, db: string, tbl: string) => Promise<void>;
  handleQueryTop100: (prof: ConnectionProfile, db: string, tbl: string) => Promise<void>;
  handleProfileSelectChange: (profileId: string) => Promise<void>;
  setLeftToolDatabase: () => void;
  dispatchSearchAction: (actionId: string) => Promise<void>;
}

export function useZenithStudioWorkspace(deps: UseZenithStudioWorkspaceDeps) {
  // ==================== v0.10.29 SQL Outline (Alt+7) & Quick Doc (Ctrl+Q) ====================
  const sqlOutlineDrawerVisible = ref(false);
  const sqlOutlineDrawerMode = ref<'outline' | 'quickdoc'>('outline');
  const quickDocTargetObject = ref('');

  function toggleSqlOutline() {
    if (sqlOutlineDrawerVisible.value && sqlOutlineDrawerMode.value === 'outline') {
      sqlOutlineDrawerVisible.value = false;
      return;
    }
    sqlOutlineDrawerMode.value = 'outline';
    sqlOutlineDrawerVisible.value = true;
  }

  function inferCursorObjectName(): string {
    const sel = deps.editorRef.value?.getSelectedText?.()?.trim() || deps.activeTab.value?.cursor.selectedText?.trim() || '';
    if (sel && /^[a-zA-Z_][a-zA-Z0-9_.$]*$/.test(sel)) {
      return sel.includes('.') ? sel.split('.').pop() || sel : sel;
    }
    if (deps.inspectedTable.value?.tableName) {
      return deps.inspectedTable.value.tableName;
    }
    const content = deps.activeTab.value?.content || '';
    const m = /\b(?:FROM|JOIN|UPDATE|INTO)\s+[`"\[]?([a-zA-Z_][a-zA-Z0-9_.]*)[`"\]]?/i.exec(content);
    if (m && m[1]) {
      return m[1].includes('.') ? m[1].split('.').pop() || m[1] : m[1];
    }
    return '';
  }

  function openQuickObjectDoc(explicitObject?: string, explicitDb?: string) {
    if (explicitDb) {
      deps.selectedDbName.value = explicitDb;
    }
    const target = (explicitObject ?? '').trim() || inferCursorObjectName();
    quickDocTargetObject.value = target;
    sqlOutlineDrawerMode.value = 'quickdoc';
    sqlOutlineDrawerVisible.value = true;
    if (!target) {
      deps.setStatus('快速对象文档已打开：请在搜索框输入表名或在 SQL 中选中表名后按 Ctrl+Q');
    }
  }

  // ==================== v0.10.29 Policy/RLS & Connection Folder/Diag Modals ====================
  const zenithPolicyRlsVisible = ref(false);
  const zenithPolicyRlsTab = ref<ZenithPolicyRlsTab>('plan-regression');
  const zenithPolicyRlsProfileId = ref('');
  const zenithPolicyRlsDbName = ref('');
  const zenithPolicyRlsSql = ref('');
  const zenithPolicyRlsTableName = ref('');

  const connectionFolderDiagVisible = ref(false);
  const connectionFolderDiagTab = ref<ConnectionFolderDiagTab>('folders');
  const connectionFolderRevision = ref(0);

  function openZenithPolicyRlsModal(
    tab: ZenithPolicyRlsTab = 'plan-regression',
    opts?: { profileId?: string; dbName?: string; sql?: string; tableName?: string },
  ) {
    const edTab = deps.activeTab.value;
    const sel = deps.editorRef.value?.getSelectedText?.()?.trim() || '';
    zenithPolicyRlsTab.value = tab;
    zenithPolicyRlsProfileId.value = opts?.profileId ?? edTab?.profileId ?? deps.activeProfile.value?.id ?? '';
    zenithPolicyRlsDbName.value = opts?.dbName ?? edTab?.dbName ?? deps.selectedDbName.value ?? '';
    zenithPolicyRlsSql.value = opts?.sql ?? (sel || edTab?.content?.trim() || '');
    zenithPolicyRlsTableName.value = opts?.tableName ?? deps.inspectedTable.value?.tableName ?? '';
    zenithPolicyRlsVisible.value = true;
  }

  function openConnectionFolderDiagModal(tab: ConnectionFolderDiagTab = 'folders') {
    connectionFolderDiagTab.value = tab;
    connectionFolderDiagVisible.value = true;
  }

  const zenithModalRegistryProps = computed(() => ({
    policyRlsVisible: zenithPolicyRlsVisible.value,
    policyRlsTab: zenithPolicyRlsTab.value,
    policyRlsProfileId: zenithPolicyRlsProfileId.value,
    policyRlsDbName: zenithPolicyRlsDbName.value,
    policyRlsSql: zenithPolicyRlsSql.value,
    policyRlsTableName: zenithPolicyRlsTableName.value,
    folderDiagVisible: connectionFolderDiagVisible.value,
    folderDiagTab: connectionFolderDiagTab.value,
    closePolicyRls: () => {
      zenithPolicyRlsVisible.value = false;
    },
    closeFolderDiag: () => {
      connectionFolderDiagVisible.value = false;
    },
    onFoldersUpdated: () => {
      connectionFolderRevision.value += 1;
    },
  }));

  function handleZenithCommandAction(actionId: string): boolean {
    switch (actionId) {
      case 'sql-structure-outline':
        toggleSqlOutline();
        return true;
      case 'quick-object-doc':
        openQuickObjectDoc();
        return true;
      case 'plan-regression-hint':
        openZenithPolicyRlsModal('plan-regression');
        return true;
      case 'policy-as-code-dsl':
        openZenithPolicyRlsModal('policy-dsl');
        return true;
      case 'pg-rls-simulator':
        openZenithPolicyRlsModal('pg-rls');
        return true;
      case 'connection-folder-organizer':
        openConnectionFolderDiagModal('folders');
        return true;
      case 'export-redacted-diag':
        openConnectionFolderDiagModal('diagnostic');
        return true;
      default:
        return false;
    }
  }

  // ==================== Search Everywhere Builder (Extracted from App.vue) ====================
  const searchItems = computed<SearchEverywhereItem[]>(() => {
    if (deps.activeModal.value !== 'search') return [];
    const items: SearchEverywhereItem[] = buildAppSearchEverywhereBaseActions({
      t: deps.t,
      filesDockSide: deps.filesDockSide.value,
      dialectLabel: deps.activeExplainDialectLabel.value,
      localeNativeName: deps.localeNativeName.value,
      getShortcut: deps.getShortcut,
    });

    const connById = new Map<string, ConnectionProfile>();
    for (const prof of deps.connections.value) {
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

    for (const [k, tables] of Object.entries(deps.tablesByKey)) {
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

    for (const tab of deps.tabs.value) {
      items.push({
        id: `tab-${tab.id}`,
        category: 'tab',
        label: tab.title,
        detail: tab.path ?? '查询控制台',
        badge: tab.fileKind.toUpperCase(),
        payload: tab.id,
      });
    }

    for (const blk of deps.activeMdBlocks.value) {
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
    deps.activeModal.value = 'none';
    if (item.category === 'action') {
      await deps.dispatchSearchAction(item.id);
    } else if (item.category === 'connection' && item.payload) {
      const prof = item.payload as ConnectionProfile;
      await deps.handleProfileSelectChange(prof.id);
      deps.setLeftToolDatabase();
    } else if (item.category === 'table' && item.payload) {
      const p = item.payload as { profile: ConnectionProfile; dbName: string; tableName: string };
      await deps.selectTableNode(p.profile, p.dbName, p.tableName);
      await deps.handleQueryTop100(p.profile, p.dbName, p.tableName);
    } else if (item.category === 'tab' && typeof item.payload === 'string') {
      deps.activeTabId.value = item.payload;
    } else if (item.category === 'md-block' && item.payload) {
      const blk = item.payload as MarkdownSqlBlock;
      deps.editorRef.value?.jumpToLine?.(blk.contentStartLine);
    }
  }

  return {
    sqlOutlineDrawerVisible,
    sqlOutlineDrawerMode,
    quickDocTargetObject,
    toggleSqlOutline,
    openQuickObjectDoc,
    zenithPolicyRlsVisible,
    connectionFolderDiagVisible,
    connectionFolderRevision,
    openZenithPolicyRlsModal,
    openConnectionFolderDiagModal,
    zenithModalRegistryProps,
    handleZenithCommandAction,
    searchItems,
    handleSelectSearchItem,
  };
}
