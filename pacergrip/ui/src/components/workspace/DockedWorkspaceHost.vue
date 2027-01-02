<script setup lang="ts">
import { computed } from 'vue';
import type {
  ColumnMeta,
  ConnectionProfile,
  DatabaseMeta,
  ForeignKeyMeta,
  IndexMeta,
  TableMeta,
} from '../../api/ipc';
import ErDiagramModal from '../ErDiagramModal.vue';
import SqlNotebookModal from '../SqlNotebookModal.vue';
import VectorAndGraphStudio from '../VectorAndGraphStudio.vue';
import MppLakeStreamModal from '../MppLakeStreamModal.vue';
import WholeDbSchemaDiffModal from '../WholeDbSchemaDiffModal.vue';
import WorkspaceGitModal from '../WorkspaceGitModal.vue';
import IdeIcon from '../IdeIcon.vue';
import {
  STUDIO_TAB_CATALOG,
  openDetachedToolWindow,
  type DockedWorkspaceTab,
} from '../../composables/useWorkspaceTabRouter';

const props = defineProps<{
  tab: DockedWorkspaceTab;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  indexesByKey: Record<string, IndexMeta[]>;
  foreignKeysByKey: Record<string, ForeignKeyMeta[]>;
  workspaceDir: string;
  busy: boolean;
}>();

const emit = defineEmits<{
  (e: 'close-tab', tabId: string): void;
  (e: 'back-to-console'): void;
  (e: 'popout-floating', tab: DockedWorkspaceTab): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'query-table', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (
    e: 'run-statements',
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb?: boolean,
  ): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
  (e: 'open-file', filePath: string): void;
  (
    e: 'open-omni-tool',
    tool: 'competitor-migration' | 'visual-modify-table' | 'interactive-data-dict' | 'cross-db-data-sync' | 'logical-shard-query' | 'sql-unit-test-sarif',
  ): void;
}>();

const activeProfile = computed<ConnectionProfile | null>(() => {
  if (props.tab.profileId) {
    const found = props.connections.find((c) => c.id === props.tab.profileId);
    if (found) return found;
  }
  return props.connections[0] ?? null;
});

const erTables = computed<TableMeta[]>(() => {
  const prof = activeProfile.value;
  if (!prof || !props.tab.dbName) return [];
  return props.tablesByKey[`${prof.id}:${props.tab.dbName}`] ?? [];
});

const catalogMeta = computed(() => STUDIO_TAB_CATALOG[props.tab.kind]);

async function handleTearOffWindow() {
  try {
    const ok = await openDetachedToolWindow(props.tab);
    if (ok) {
      emit('notify', `已在独立副屏窗口打开「${props.tab.title}」`);
    } else {
      emit('notify', '未能打开独立副屏窗口，请检查系统窗口权限', true);
    }
  } catch (err) {
    emit('notify', `打开独立副屏窗口失败：${String(err)}`, true);
  }
}

function handleSwitchToFloating() {
  emit('popout-floating', props.tab);
}

function handleOpenSqlFromStudio(payload: { sql: string; profileId?: string; dbName?: string }) {
  emit('send-sql-to-editor', payload.sql, payload.profileId, payload.dbName);
  emit('back-to-console');
}
</script>

<template>
  <section
    class="docked-ws-host"
    role="region"
    :aria-label="tab.title"
  >
    <!-- Non-blocking Docked Tab Utility Bar -->
    <div class="docked-ws-bar">
      <div class="docked-ws-bar-left">
        <span class="pill pill-accent">{{ catalogMeta.badge }}</span>
        <strong class="docked-ws-title">{{ tab.title }}</strong>
        <span v-if="activeProfile" class="docked-ws-ctx">
          {{ activeProfile.name }}{{ tab.dbName ? ` / ${tab.dbName}` : '' }}
        </span>
      </div>

      <div class="docked-ws-bar-actions">
        <button
          type="button"
          class="btn btn-sm"
          title="打开跨库数据同步·逻辑分片直查·事务沙盒单元测试台"
          @click="emit('open-omni-tool', 'cross-db-data-sync')"
        >
          同步与分片
        </button>
        <button
          type="button"
          class="btn btn-sm"
          title="生成当前数据库交互式 HTML / Markdown 数据字典"
          @click="emit('open-omni-tool', 'interactive-data-dict')"
        >
          数据字典
        </button>
        <button
          type="button"
          class="btn btn-sm"
          title="切回 SQL 查询控制台标签页（保留当前工作台后台驻留）"
          @click="emit('back-to-console')"
        >
          返回 SQL 控制台
        </button>
        <button
          type="button"
          class="btn btn-sm"
          title="在居中悬浮窗与内联工作区标签之间自由切换"
          @click="handleSwitchToFloating"
        >
          悬浮窗口模式
        </button>
        <button
          type="button"
          class="btn btn-sm btn-primary"
          title="将当前工作台剥离至独立操作系统窗口，支持双屏/副屏并排操作"
          @click="handleTearOffWindow"
        >
          <IdeIcon name="external" :size="12" />
          <span>独立副屏窗口</span>
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="关闭该工作台标签页"
          aria-label="关闭工作台标签页"
          @click="emit('close-tab', tab.id)"
        >
          ×
        </button>
      </div>
    </div>

    <!-- Inline Mounted Studio Canvas -->
    <div class="docked-ws-stage">
      <ErDiagramModal
        v-if="tab.kind === 'er-diagram' && activeProfile"
        :visible="true"
        :docked="true"
        :profile="activeProfile"
        :db-name="tab.dbName"
        :tables="erTables"
        :columns-by-key="columnsByKey"
        :foreign-keys-by-key="foreignKeysByKey"
        @close="emit('close-tab', tab.id)"
        @query-table="(prof, db, tbl) => emit('query-table', prof, db, tbl)"
        @send-sql-to-editor="(sql, pid, db) => handleOpenSqlFromStudio({ sql, profileId: pid, dbName: db })"
        @run-statements="(stmts, label, pid, db, refresh) => emit('run-statements', stmts, label, pid, db, refresh)"
        @notify="(msg) => emit('notify', msg)"
      />
      <div v-else-if="tab.kind === 'er-diagram'" class="docked-ws-empty">
        请先在左侧数据库树选择一个数据源与数据库后再打开 ER 关系建模视图。
      </div>

      <SqlNotebookModal
        v-else-if="tab.kind === 'sql-notebook'"
        :visible="true"
        :docked="true"
        :connections="connections"
        :databases-by-profile="databasesByProfile"
        :initial-profile-id="tab.profileId || activeProfile?.id || ''"
        :initial-db-name="tab.dbName"
        :initial-sql="tab.sql"
        @close="emit('close-tab', tab.id)"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-sql-in-console="handleOpenSqlFromStudio"
        @open-virtual-result-tab="(p) => emit('open-virtual-result-tab', p)"
      />

      <VectorAndGraphStudio
        v-else-if="tab.kind === 'vector-graph-studio'"
        :visible="true"
        :docked="true"
        :connections="connections"
        :databases-by-profile="databasesByProfile"
        :initial-profile-id="tab.profileId || activeProfile?.id || ''"
        :initial-db-name="tab.dbName"
        :initial-sql="tab.sql"
        :initial-tab="tab.vectorTab || 'vector'"
        @close="emit('close-tab', tab.id)"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-sql-in-console="handleOpenSqlFromStudio"
        @open-virtual-result-tab="(p) => emit('open-virtual-result-tab', p)"
      />

      <MppLakeStreamModal
        v-else-if="tab.kind === 'mpp-lake-stream'"
        :visible="true"
        :docked="true"
        :connections="connections"
        :databases-by-profile="databasesByProfile"
        :initial-profile-id="tab.profileId || activeProfile?.id || ''"
        :initial-db-name="tab.dbName"
        :initial-tab="tab.mppTab || 'mpp'"
        @close="emit('close-tab', tab.id)"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-sql-in-console="handleOpenSqlFromStudio"
        @open-virtual-result-tab="(p) => emit('open-virtual-result-tab', p)"
      />

      <WholeDbSchemaDiffModal
        v-else-if="tab.kind === 'schema-diff'"
        :visible="true"
        :docked="true"
        :connections="connections"
        :databases-by-profile="databasesByProfile"
        :tables-by-key="tablesByKey"
        :columns-by-key="columnsByKey"
        :indexes-by-key="indexesByKey"
        :foreign-keys-by-key="foreignKeysByKey"
        :initial-source-profile-id="tab.profileId || activeProfile?.id || ''"
        :initial-source-db="tab.dbName"
        :busy="busy"
        @close="emit('close-tab', tab.id)"
        @send-sql-to-editor="(sql, pid, db) => handleOpenSqlFromStudio({ sql, profileId: pid, dbName: db })"
        @run-statements="(stmts, label, pid, db, refresh) => emit('run-statements', stmts, label, pid, db, refresh)"
        @notify="(msg) => emit('notify', msg)"
      />

      <WorkspaceGitModal
        v-else-if="tab.kind === 'workspace-git'"
        :visible="true"
        :docked="true"
        :workspace-path="tab.workspacePath || workspaceDir"
        :active-file-path="tab.activeFilePath"
        @close="emit('close-tab', tab.id)"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-file="(fp) => emit('open-file', fp)"
      />
    </div>
  </section>
</template>

<style scoped>
.docked-ws-host {
  display: flex;
  flex-direction: column;
  flex: 1 1 0%;
  min-block-size: 0;
  min-inline-size: 0;
  background: var(--bg-island, var(--bg-editor));
}

.docked-ws-bar {
  display: flex;
  align-items: safe center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
  border-block-end: 1px solid var(--border-subtle, var(--border));
  background: var(--bg-chrome, var(--bg-island));
  flex-shrink: 0;
  flex-wrap: wrap;
}

.docked-ws-bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-inline-size: 0;
}

.docked-ws-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.docked-ws-ctx {
  font-size: 11px;
  font-family: var(--font-mono);
  color: var(--text-secondary);
  white-space: nowrap;
}

.docked-ws-bar-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.docked-ws-bar-actions .btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.docked-ws-stage {
  display: flex;
  flex-direction: column;
  flex: 1 1 0%;
  min-block-size: 0;
  min-inline-size: 0;
  overflow: auto;
  scrollbar-gutter: stable;
  overscroll-behavior: contain;
}

.docked-ws-empty {
  display: grid;
  place-items: center;
  flex: 1;
  padding: 24px;
  font-size: 12.5px;
  color: var(--text-secondary);
}
</style>
