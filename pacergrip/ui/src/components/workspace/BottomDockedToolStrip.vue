<script setup lang="ts">
import { computed } from 'vue';
import type { ConnectionProfile, DatabaseMeta } from '../../api/ipc';
import WorkspaceGitModal from '../WorkspaceGitModal.vue';
import ServerMonitorModal from '../ServerMonitorModal.vue';
import VectorAndGraphStudio from '../VectorAndGraphStudio.vue';
import IdeIcon from '../IdeIcon.vue';
import {
  openDetachedToolWindow,
  type BottomDockToolKind,
  type DockedStudioKind,
} from '../../composables/useWorkspaceTabRouter';

const props = defineProps<{
  activeTool: BottomDockToolKind;
  collapsed: boolean;
  maximized: boolean;
  connections: ConnectionProfile[];
  activeProfile: ConnectionProfile | null;
  activeDbName: string;
  activeSql: string;
  databasesByProfile: Record<string, DatabaseMeta[]>;
  workspaceDir: string;
  activeFilePath?: string | null;
  resultCount: number;
  errorLogCount: number;
  busy: boolean;
}>();

const emit = defineEmits<{
  (e: 'select-tool', tool: BottomDockToolKind): void;
  (e: 'toggle-collapse'): void;
  (e: 'toggle-maximize'): void;
  (e: 'promote-to-center', kind: DockedStudioKind): void;
  (e: 'kill-session', sql: string, label: string, profile: ConnectionProfile): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
  (e: 'open-file', filePath: string): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

interface DockStripButton {
  id: BottomDockToolKind;
  label: string;
  title: string;
  badge?: string;
  promoteKind?: DockedStudioKind;
}

const stripTools = computed<DockStripButton[]>(() => [
  {
    id: 'results',
    label: '结果集',
    title: '底部停靠结果网格与数据编辑工作区',
    badge: props.resultCount > 0 ? String(props.resultCount) : undefined,
  },
  {
    id: 'output',
    label: '控制台输出',
    title: '实时 SQL 执行日志与报错跟踪',
    badge: props.errorLogCount > 0 ? `${props.errorLogCount}!` : undefined,
  },
  {
    id: 'git',
    label: 'Git 版本控制',
    title: '无弹窗内联查看工作区 Git 变更、分支与提交图',
    promoteKind: 'workspace-git',
  },
  {
    id: 'monitor',
    label: '实时监控',
    title: '无弹窗内联查看实例会话、锁等待阻塞树与性能指标',
  },
  {
    id: 'lineage',
    label: '字段血缘',
    title: '无弹窗内联解析当前 SQL 的列级血缘与变更影响半径',
    promoteKind: 'vector-graph-studio',
  },
]);

const activeToolMeta = computed(
  () => stripTools.value.find((item) => item.id === props.activeTool) ?? stripTools.value[0],
);

const isResultGridMode = computed(
  () => props.activeTool === 'results' || props.activeTool === 'output',
);

async function handleTearOffActiveBottomTool() {
  const kind: DockedStudioKind =
    props.activeTool === 'git' ? 'workspace-git' : 'vector-graph-studio';
  const ok = await openDetachedToolWindow({
    kind,
    profileId: props.activeProfile?.id ?? '',
    dbName: props.activeDbName,
    sql: props.activeSql,
    vectorTab: 'lineage',
    workspacePath: props.workspaceDir,
    activeFilePath: props.activeFilePath,
  });
  emit(
    'notify',
    ok ? `已在独立副屏窗口打开「${activeToolMeta.value.label}」` : '未能打开独立副屏窗口',
    !ok,
  );
}
</script>

<template>
  <div class="bottom-dock-wrapper">
    <!-- OpenIDEA-style Collapsible Bottom Tool Strip -->
    <div class="bottom-dock-strip" role="tablist" aria-label="底部停靠工具栏">
      <div class="bottom-dock-tabs">
        <button
          v-for="item in stripTools"
          :key="item.id"
          type="button"
          role="tab"
          class="bottom-dock-tab"
          :aria-selected="!collapsed && activeTool === item.id"
          :class="{
            active: !collapsed && activeTool === item.id,
            'is-collapsed-active': collapsed && activeTool === item.id,
          }"
          :title="item.title"
          @click="emit('select-tool', item.id)"
        >
          <span>{{ item.label }}</span>
          <span
            v-if="item.badge"
            class="bottom-dock-badge"
            :class="{ danger: item.id === 'output' && errorLogCount > 0 }"
          >
            {{ item.badge }}
          </span>
        </button>
      </div>

      <div class="bottom-dock-actions">
        <button
          v-if="!collapsed && activeToolMeta.promoteKind"
          type="button"
          class="icon-btn compact"
          title="在中央主工作区标签页中全幅打开"
          @click="emit('promote-to-center', activeToolMeta.promoteKind!)"
        >
          主区打开
        </button>
        <button
          v-if="!collapsed && (activeTool === 'git' || activeTool === 'lineage')"
          type="button"
          class="icon-btn compact"
          title="独立副屏窗口打开"
          @click="handleTearOffActiveBottomTool"
        >
          <IdeIcon name="external" :size="12" />
          <span>副屏</span>
        </button>
        <button
          v-if="!collapsed"
          type="button"
          class="icon-btn compact"
          :class="{ active: maximized }"
          :title="maximized ? '还原上下分栏高度' : '最大化底部停靠工具区'"
          @click="emit('toggle-maximize')"
        >
          {{ maximized ? '还原' : '放大' }}
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :title="collapsed ? '展开底部停靠工具区' : '折叠底部停靠工具区'"
          @click="emit('toggle-collapse')"
        >
          {{ collapsed ? '展开' : '折叠' }}
        </button>
      </div>
    </div>

    <!-- Docked Content Area -->
    <div v-show="!collapsed" class="bottom-dock-body">
      <div v-show="isResultGridMode" class="bottom-dock-slot-fill">
        <slot name="result-grid" />
      </div>

      <WorkspaceGitModal
        v-if="activeTool === 'git'"
        :visible="true"
        :docked="true"
        :workspace-path="workspaceDir"
        :active-file-path="activeFilePath"
        @close="emit('select-tool', 'results')"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-file="(fp) => emit('open-file', fp)"
      />

      <ServerMonitorModal
        v-else-if="activeTool === 'monitor' && activeProfile"
        :visible="true"
        :docked="true"
        :profile="activeProfile"
        :busy="busy"
        @close="emit('select-tool', 'results')"
        @kill-session="(sql, label, prof) => emit('kill-session', sql, label, prof)"
        @notify="(msg) => emit('notify', msg)"
      />
      <div v-else-if="activeTool === 'monitor'" class="bottom-dock-empty">
        请先选择一个活动数据库连接以开启实时监控与锁阻塞树诊断。
      </div>

      <VectorAndGraphStudio
        v-else-if="activeTool === 'lineage'"
        :visible="true"
        :docked="true"
        :connections="connections"
        :databases-by-profile="databasesByProfile"
        :initial-profile-id="activeProfile?.id ?? ''"
        :initial-db-name="activeDbName"
        :initial-sql="activeSql"
        initial-tab="lineage"
        @close="emit('select-tool', 'results')"
        @notify="(msg, isErr) => emit('notify', msg, isErr)"
        @open-sql-in-console="(p) => emit('send-sql-to-editor', p.sql, p.profileId, p.dbName)"
        @open-virtual-result-tab="(p) => emit('open-virtual-result-tab', p)"
      />
    </div>
  </div>
</template>

<style scoped>
.bottom-dock-wrapper {
  display: flex;
  flex-direction: column;
  flex: 1 1 0%;
  min-block-size: 0;
  min-inline-size: 0;
}

.bottom-dock-strip {
  display: flex;
  align-items: safe center;
  justify-content: space-between;
  gap: 8px;
  padding: 2px 8px;
  min-block-size: 28px;
  border-block-end: 1px solid var(--border-subtle, var(--border));
  background: var(--bg-chrome, var(--bg-island));
  flex-shrink: 0;
}

.bottom-dock-tabs {
  display: flex;
  align-items: center;
  gap: 2px;
  overflow-x: auto;
  min-inline-size: 0;
}

.bottom-dock-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex: none;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  padding: 4px 9px;
  border-radius: 5px;
  cursor: pointer;
  white-space: nowrap;
}

.bottom-dock-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.bottom-dock-tab[aria-selected='true'] {
  color: var(--accent);
  font-weight: 600;
}

.bottom-dock-tab[aria-selected='true']::after {
  content: '';
  position: absolute;
  inset: auto 6px 0;
  border-block-end: 2px solid var(--accent);
}

.bottom-dock-tab.is-collapsed-active {
  color: var(--text-primary);
  opacity: 0.85;
}

.bottom-dock-badge {
  font-size: 10px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.bottom-dock-badge.danger {
  background: var(--prod-bg);
  color: var(--prod);
}

.bottom-dock-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.bottom-dock-body {
  display: flex;
  flex-direction: column;
  flex: 1 1 0%;
  min-block-size: 0;
  min-inline-size: 0;
  overflow: hidden;
}

.bottom-dock-slot-fill {
  display: flex;
  flex-direction: column;
  flex: 1 1 0%;
  min-block-size: 0;
  min-inline-size: 0;
}

.bottom-dock-empty {
  display: grid;
  place-items: center;
  flex: 1;
  padding: 16px;
  font-size: 12px;
  color: var(--text-secondary);
}
</style>
