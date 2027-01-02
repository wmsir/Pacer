<template>
  <aside class="left-table-sidebar" :class="{ 'is-collapsed': collapsed }">
    <div v-if="!collapsed" class="sidebar-header">
      <div class="sidebar-head-top">
        <span class="sidebar-title">
          <el-icon><Grid /></el-icon>
          <span>数据表列表 ({{ filteredTables.length }})</span>
        </span>
        <div class="sidebar-head-btns">
          <el-button size="small" link :icon="Refresh" :loading="loading" @click="emit('refresh')">
            刷新
          </el-button>
          <el-tooltip content="收起库表目录栏以扩大编辑空间" placement="top">
            <el-button size="small" link :icon="Fold" @click="emit('update:collapsed', true)" />
          </el-tooltip>
        </div>
      </div>
      <el-input
        :model-value="searchQuery"
        placeholder="搜索表名或注释..."
        size="small"
        clearable
        :prefix-icon="Search"
        @update:model-value="(v: string) => emit('update:searchQuery', v)"
      />
    </div>

    <div
      v-else
      class="sidebar-collapsed-rail"
      title="点击展开数据表列表"
      @click="emit('update:collapsed', false)"
    >
      <el-icon :size="16"><Expand /></el-icon>
      <span class="collapsed-vertical-text">展开库表目录 ({{ filteredTables.length }})</span>
    </div>

    <div v-if="!collapsed" v-loading="loading" class="table-list-scroll">
      <div
        v-for="tbl in filteredTables"
        :key="tbl.tableName"
        class="table-list-item"
        :class="{ active: activeTable === tbl.tableName }"
        @click="emit('select-table', tbl.tableName)"
      >
        <div class="tbl-item-top">
          <el-icon class="tbl-icon"><Tickets /></el-icon>
          <span class="tbl-name" :title="tbl.tableName">{{ tbl.tableName }}</span>
          <el-tooltip
            :content="isTableGranted(tbl.tableName) ? '当前表已获查询授权，点击可续期' : '即用即申：快捷申请该表限时只读权限'"
            placement="top"
          >
            <el-button
              size="small"
              link
              :type="isTableGranted(tbl.tableName) ? 'success' : 'warning'"
              :icon="isTableGranted(tbl.tableName) ? Key : Lock"
              class="grant-btn"
              @click.stop="emit('quick-access', tbl.tableName)"
            />
          </el-tooltip>
        </div>
        <div v-if="tbl.tableComment" class="tbl-item-desc">
          {{ tbl.tableComment }}
        </div>
      </div>

      <div v-if="!loading && filteredTables.length === 0" class="empty-tables-tip">
        {{ selectedDbName ? '当前库下未发现数据表' : '请先在上方选择实例与数据库' }}
      </div>
    </div>
  </aside>
</template>

<script setup lang="ts">
import { Grid, Tickets, Refresh, Search, Fold, Expand, Key, Lock } from '@element-plus/icons-vue'

export interface SidebarTableItem {
  tableName: string
  tableComment: string
  tableRows?: number
  dataLength?: number
}

defineProps<{
  filteredTables: SidebarTableItem[]
  loading: boolean
  collapsed: boolean
  searchQuery: string
  activeTable: string
  selectedDbName: string
  isTableGranted: (tableName: string) => boolean
}>()

const emit = defineEmits<{
  (e: 'update:collapsed', val: boolean): void
  (e: 'update:searchQuery', val: string): void
  (e: 'refresh'): void
  (e: 'select-table', tableName: string): void
  (e: 'quick-access', tableName: string): void
}>()
</script>

<style scoped>
.left-table-sidebar {
  width: 270px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  display: flex;
  flex-direction: column;
  box-shadow: var(--shadow-sm);
  flex-shrink: 0;
  transition: width 0.22s ease;
}

.left-table-sidebar.is-collapsed {
  width: 40px;
}

.sidebar-head-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.sidebar-head-btns {
  display: flex;
  align-items: center;
  gap: 4px;
}

.sidebar-collapsed-rail {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 14px 4px;
  gap: 10px;
  cursor: pointer;
  height: 100%;
  color: var(--c-text-2);
  user-select: none;
  transition: background 0.2s;
}

.sidebar-collapsed-rail:hover {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.collapsed-vertical-text {
  writing-mode: vertical-rl;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 2px;
}

.sidebar-header {
  padding: 12px;
  border-bottom: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.sidebar-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
  display: flex;
  align-items: center;
  gap: 6px;
}

.table-list-scroll {
  flex: 1;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 6px;
}

.table-list-item {
  padding: 8px 10px;
  border-radius: 4px;
  cursor: pointer;
  margin-bottom: 4px;
  transition: all 0.2s;
}

.table-list-item:hover {
  background-color: var(--c-accent-soft);
}

.table-list-item.active {
  background-color: var(--c-accent-border);
  border-left: 3px solid var(--c-accent);
}

.tbl-item-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.tbl-icon {
  color: var(--c-accent);
  font-size: 14px;
}

.tbl-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.grant-btn {
  margin-left: auto;
  padding: 0 2px;
}

.tbl-item-desc {
  font-size: 11px;
  color: var(--c-text-3);
  margin-top: 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.empty-tables-tip {
  text-align: center;
  color: var(--c-text-3);
  font-size: 12px;
  padding: 30px 10px;
}
</style>
