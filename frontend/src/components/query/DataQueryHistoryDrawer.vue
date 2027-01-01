<template>
  <el-drawer
    :model-value="modelValue"
    title="查询历史与收藏"
    size="480px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-tabs
      :model-value="activeTab"
      class="history-drawer-tabs"
      @update:model-value="(v: any) => emit('update:activeTab', v)"
      @tab-change="(n: any) => emit('tab-change', n)"
    >
      <!-- 本地历史 -->
      <el-tab-pane :label="`本地历史 (${localHistoryCount})`" name="local">
        <div class="history-toolbar">
          <el-input
            :model-value="localHistoryKeyword"
            placeholder="搜索 SQL、实例或数据库名..."
            size="small"
            clearable
            :prefix-icon="Search"
            style="flex: 1;"
            @update:model-value="(v: string) => emit('update:localHistoryKeyword', v)"
          />
          <el-button
            size="small"
            type="danger"
            plain
            :icon="Delete"
            :disabled="localHistoryCount === 0"
            @click="emit('clear-local-history')"
          >
            清空本地历史
          </el-button>
        </div>

        <div v-if="filteredLocalHistory.length === 0" class="history-empty-wrap">
          <el-empty
            :description="localHistoryCount === 0 ? '暂无本地查询历史，执行 SQL 后将自动记录' : '未匹配到相关历史 SQL'"
            :image-size="68"
          />
        </div>

        <div v-else class="history-list">
          <div v-for="item in filteredLocalHistory" :key="item.id" class="history-card">
            <div class="history-card-meta">
              <div class="history-meta-left">
                <el-tag size="small" :type="item.success ? 'success' : 'danger'" effect="plain">
                  {{ item.success ? '成功' : '失败' }}
                </el-tag>
                <span class="history-target" :title="`${item.instanceName || '-'} / ${item.dbName || '-'}`">
                  {{ item.instanceName || '未知实例' }} / {{ item.dbName || '-' }}
                </span>
              </div>
              <span class="history-time">{{ formatTime(item.timestamp) }}</span>
            </div>

            <pre class="history-card-sql">{{ item.sql }}</pre>

            <div class="history-card-footer">
              <span class="history-stats">
                返回 {{ item.totalRows }} 行 · {{ item.durationMs }}ms
              </span>
              <div class="history-card-actions">
                <el-button size="small" link type="primary" @click="emit('apply-sql', item.sql, 'current')">
                  载入编辑器
                </el-button>
                <el-button size="small" link :icon="Plus" @click="emit('apply-sql', item.sql, 'new')">
                  新窗口
                </el-button>
                <el-button size="small" link type="danger" :icon="Delete" @click="emit('delete-local-item', item.id)">
                  删除
                </el-button>
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>

      <!-- 服务端查询记录（仅 ADMIN / DBA / AUDITOR 可见） -->
      <el-tab-pane v-if="canViewServerHistory" label="服务端查询记录" name="server">
        <div class="history-toolbar">
          <el-input
            :model-value="serverHistoryKeyword"
            placeholder="搜索 SQL 或实例..."
            size="small"
            clearable
            :prefix-icon="Search"
            style="flex: 1;"
            @update:model-value="(v: string) => emit('update:serverHistoryKeyword', v)"
            @keyup.enter="emit('fetch-server-history')"
            @clear="emit('fetch-server-history')"
          />
          <el-checkbox
            :model-value="serverHistoryOnlyMine"
            size="small"
            @update:model-value="(v: any) => emit('update:serverHistoryOnlyMine', Boolean(v))"
            @change="emit('fetch-server-history')"
          >
            仅看本人
          </el-checkbox>
          <el-button
            size="small"
            :icon="Refresh"
            :loading="serverHistoryLoading"
            @click="emit('fetch-server-history')"
          >
            刷新
          </el-button>
        </div>

        <el-alert
          v-if="serverHistoryError"
          :title="serverHistoryError"
          type="warning"
          :closable="false"
          show-icon
          style="margin-bottom: 12px;"
        />

        <div v-loading="serverHistoryLoading" class="server-history-body">
          <div v-if="!serverHistoryLoading && !serverHistoryError && serverHistoryList.length === 0" class="history-empty-wrap">
            <el-empty description="暂无符合条件的服务端查询记录" :image-size="68" />
          </div>

          <div v-else-if="serverHistoryList.length > 0" class="history-list">
            <div v-for="item in serverHistoryList" :key="item.id" class="history-card">
              <div class="history-card-meta">
                <div class="history-meta-left">
                  <el-tag size="small" :type="item.status === 'SUCCESS' ? 'success' : 'danger'" effect="plain">
                    {{ item.status === 'SUCCESS' ? '成功' : (item.status || '失败') }}
                  </el-tag>
                  <el-tag v-if="item.opType" size="small" type="info" effect="plain">
                    {{ item.opType }}
                  </el-tag>
                  <span class="history-target" :title="`${item.instanceName || '-'} / ${item.dbName || '-'}`">
                    {{ item.instanceName || '未知实例' }} / {{ item.dbName || '-' }}
                  </span>
                </div>
                <span class="history-time">{{ formatTime(item.createTime) }}</span>
              </div>

              <pre class="history-card-sql">{{ item.sqlText || '' }}</pre>

              <div class="history-card-footer">
                <span class="history-stats">
                  {{ item.realName || item.username || '-' }} · {{ item.resultRows ?? 0 }} 行 · {{ item.costMs ?? 0 }}ms
                </span>
                <div class="history-card-actions">
                  <el-button size="small" link type="primary" :disabled="!item.sqlText" @click="emit('apply-sql', item.sqlText || '', 'current')">
                    载入编辑器
                  </el-button>
                  <el-button size="small" link :icon="Plus" :disabled="!item.sqlText" @click="emit('apply-sql', item.sqlText || '', 'new')">
                    新窗口
                  </el-button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>

      <!-- 我的查询记录 -->
      <el-tab-pane v-if="!canViewServerHistory" label="我的查询记录" name="mine">
        <div class="history-toolbar">
          <el-input
            :model-value="myHistoryKeyword"
            placeholder="搜索 SQL、实例或数据库名..."
            size="small"
            clearable
            :prefix-icon="Search"
            style="flex: 1;"
            @update:model-value="(v: string) => emit('update:myHistoryKeyword', v)"
            @keyup.enter="emit('fetch-my-history')"
            @clear="emit('fetch-my-history')"
          />
          <el-button size="small" :icon="Refresh" :loading="myHistoryLoading" @click="emit('fetch-my-history')">刷新</el-button>
        </div>
        <div v-loading="myHistoryLoading" class="server-history-body">
          <div v-if="!myHistoryLoading && myHistoryList.length === 0" class="history-empty-wrap">
            <el-empty description="暂无查询记录" :image-size="68" />
          </div>
          <div v-else class="history-list">
            <div v-for="item in myHistoryList" :key="item.id" class="history-card">
              <div class="history-card-meta">
                <div class="history-meta-left">
                  <el-tag size="small" :type="item.status === 'SUCCESS' ? 'success' : 'danger'" effect="plain">
                    {{ item.status === 'SUCCESS' ? '成功' : (item.status || '失败') }}
                  </el-tag>
                  <span class="history-target" :title="`${item.instanceName || '-'} / ${item.dbName || '-'}`">
                    {{ item.instanceName || '未知实例' }} / {{ item.dbName || '-' }}
                  </span>
                </div>
                <span class="history-time">{{ formatTime(item.createTime) }}</span>
              </div>
              <pre class="history-card-sql">{{ item.sqlText || '' }}</pre>
              <div class="history-card-footer">
                <span class="history-stats">{{ item.resultRows ?? 0 }} 行 · {{ item.costMs ?? 0 }}ms</span>
                <div class="history-card-actions">
                  <el-button size="small" link type="primary" :disabled="!item.sqlText" @click="emit('apply-sql', item.sqlText || '', 'current')">载入编辑器</el-button>
                  <el-button size="small" link :icon="Plus" :disabled="!item.sqlText" @click="emit('apply-sql', item.sqlText || '', 'new')">新窗口</el-button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>

      <!-- 我的收藏 -->
      <el-tab-pane :label="`我的收藏${savedQueriesCount ? ` (${savedQueriesCount})` : ''}`" name="saved">
        <div class="history-toolbar">
          <el-input
            :model-value="savedKeyword"
            placeholder="搜索名称或 SQL..."
            size="small"
            clearable
            :prefix-icon="Search"
            style="flex: 1;"
            @update:model-value="(v: string) => emit('update:savedKeyword', v)"
          />
          <el-button size="small" :icon="Refresh" :loading="savedLoading" @click="emit('fetch-saved-queries')">刷新</el-button>
        </div>
        <div v-loading="savedLoading" class="server-history-body">
          <div v-if="!savedLoading && filteredSavedQueries.length === 0" class="history-empty-wrap">
            <el-empty
              :description="savedQueriesCount === 0 ? '还没有收藏，在编辑器上方点「收藏」即可保存常用 SQL' : '未匹配到相关收藏'"
              :image-size="68"
            />
          </div>
          <div v-else class="history-list">
            <div v-for="item in filteredSavedQueries" :key="item.id" class="history-card">
              <div class="history-card-meta">
                <div class="history-meta-left">
                  <el-icon color="var(--el-color-warning)"><Star /></el-icon>
                  <b class="history-target" :title="item.title">{{ item.title }}</b>
                </div>
                <span class="history-time">{{ formatTime(item.updateTime) }}</span>
              </div>
              <pre class="history-card-sql">{{ item.sqlText }}</pre>
              <div class="history-card-footer">
                <span class="history-stats">{{ savedTargetLabel(item) }}</span>
                <div class="history-card-actions">
                  <el-button size="small" link type="primary" @click="emit('apply-saved', item, 'current')">载入编辑器</el-button>
                  <el-button size="small" link :icon="Plus" @click="emit('apply-saved', item, 'new')">新窗口</el-button>
                  <el-button size="small" link :icon="EditPen" @click="emit('rename-saved', item)">改名</el-button>
                  <el-button size="small" link type="danger" :icon="Delete" @click="emit('delete-saved', item)">删除</el-button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>
</template>

<script setup lang="ts">
import { Delete, EditPen, Plus, Refresh, Search, Star } from '@element-plus/icons-vue'

defineProps<{
  modelValue: boolean
  activeTab: 'local' | 'server' | 'mine' | 'saved'
  localHistoryCount: number
  localHistoryKeyword: string
  filteredLocalHistory: any[]
  canViewServerHistory: boolean
  serverHistoryKeyword: string
  serverHistoryOnlyMine: boolean
  serverHistoryLoading: boolean
  serverHistoryError: string
  serverHistoryList: any[]
  myHistoryKeyword: string
  myHistoryLoading: boolean
  myHistoryList: any[]
  savedQueriesCount: number
  savedKeyword: string
  savedLoading: boolean
  filteredSavedQueries: any[]
  formatTime: (v?: string | number) => string
  savedTargetLabel: (item: any) => string
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
  (e: 'update:activeTab', v: 'local' | 'server' | 'mine' | 'saved'): void
  (e: 'tab-change', tabName: string | number): void
  (e: 'update:localHistoryKeyword', v: string): void
  (e: 'clear-local-history'): void
  (e: 'apply-sql', sql: string, target: 'current' | 'new'): void
  (e: 'delete-local-item', id: string): void
  (e: 'update:serverHistoryKeyword', v: string): void
  (e: 'update:serverHistoryOnlyMine', v: boolean): void
  (e: 'fetch-server-history'): void
  (e: 'update:myHistoryKeyword', v: string): void
  (e: 'fetch-my-history'): void
  (e: 'update:savedKeyword', v: string): void
  (e: 'fetch-saved-queries'): void
  (e: 'apply-saved', item: any, target: 'current' | 'new'): void
  (e: 'rename-saved', item: any): void
  (e: 'delete-saved', item: any): void
}>()
</script>

<style scoped>
.history-toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.history-empty-wrap { padding: 24px 0; }
.history-list { display: flex; flex-direction: column; gap: 10px; }
.history-card { border: 1px solid var(--c-border); border-radius: 8px; padding: 10px 12px; background: var(--c-surface); }
.history-card-meta { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; font-size: 12px; }
.history-meta-left { display: flex; align-items: center; gap: 6px; min-width: 0; }
.history-target { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--c-text-2); }
.history-time { font-size: 11px; color: var(--c-text-4); flex-shrink: 0; }
.history-card-sql { margin: 0 0 8px; padding: 8px; border-radius: 6px; background: var(--c-muted-bg); border: 1px solid var(--c-border); font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 11.5px; max-height: 120px; overflow: auto; white-space: pre-wrap; word-break: break-all; }
.history-card-footer { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; }
.history-stats { font-size: 11.5px; color: var(--c-text-3); }
.history-card-actions { display: flex; align-items: center; gap: 4px; }
</style>
