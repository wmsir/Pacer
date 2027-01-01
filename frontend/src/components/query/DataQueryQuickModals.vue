<template>
  <!-- 1. 子查询 / CTE 执行范围选择器 -->
  <el-dialog
    :model-value="scopePickerVisible"
    title="选择要执行的 SQL 范围（子查询 / CTE / 主语句）"
    width="620px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:scopePickerVisible', v)"
  >
    <div class="scope-picker-list">
      <div
        v-for="(item, idx) in scopeCandidates"
        :key="item.id"
        class="scope-picker-item"
        @click="emit('choose-scope', item)"
      >
        <div class="scope-item-head">
          <span class="scope-item-idx">{{ idx + 1 }}</span>
          <el-tag size="small" :type="item.kind === 'inner_subquery' ? 'success' : item.kind === 'cte_body' ? 'warning' : 'primary'">
            {{ item.badge }}
          </el-tag>
          <strong>{{ item.label }}</strong>
          <span class="scope-item-lines">第 {{ item.startLine }}~{{ item.endLine }} 行</span>
        </div>
        <code class="scope-item-preview">{{ item.preview }}</code>
      </div>
    </div>
    <template #footer>
      <el-button @click="emit('update:scopePickerVisible', false)">取消</el-button>
    </template>
  </el-dialog>

  <!-- 2. 收藏 SQL 对话框 -->
  <el-dialog
    :model-value="saveQueryDialogVisible"
    title="收藏 SQL"
    width="520px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:saveQueryDialogVisible', v)"
  >
    <el-form label-width="60px" @submit.prevent>
      <el-form-item label="名称">
        <el-input
          :model-value="saveQueryTitle"
          maxlength="100"
          show-word-limit
          placeholder="不填则用 SQL 开头作为名称"
          @update:model-value="(v: string) => emit('update:saveQueryTitle', v)"
          @keyup.enter="emit('submit-save-query')"
        />
      </el-form-item>
      <el-form-item label="位置">
        <span class="history-stats">{{ instanceLabel }} / {{ dbName || '-' }}（载入时自动切换）</span>
      </el-form-item>
    </el-form>
    <pre class="history-card-sql" style="max-height: 200px;">{{ currentSql }}</pre>
    <template #footer>
      <el-button @click="emit('update:saveQueryDialogVisible', false)">取消</el-button>
      <el-button type="primary" :loading="saveQuerySubmitting" @click="emit('submit-save-query')">收藏</el-button>
    </template>
  </el-dialog>

  <!-- 3. 即用即申：内嵌库表查询权限快捷申请抽屉 -->
  <el-drawer
    :model-value="quickAccessDrawerVisible"
    title="快捷申请库表只读查询权限"
    size="440px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:quickAccessDrawerVisible', v)"
  >
    <el-form label-position="top" @submit.prevent>
      <el-form-item label="目标实例与数据库">
        <el-tag type="primary" effect="plain" style="font-weight: 600;">
          {{ instanceLabel }} / {{ dbName || '-' }}
        </el-tag>
      </el-form-item>
      <el-form-item label="申请目标表（多个表以逗号分隔，输入 * 申请整库）" required>
        <el-input
          v-model="quickAccessForm.tablesText"
          placeholder="例如：orders, order_items"
          clearable
        />
      </el-form-item>
      <el-form-item label="快捷有效期">
        <div style="display: flex; gap: 8px; flex-wrap: wrap;">
          <el-button
            v-for="opt in EXPIRE_OPTS"
            :key="opt.hours"
            size="small"
            :type="quickAccessForm.expireHours === opt.hours ? 'primary' : 'default'"
            @click="quickAccessForm.expireHours = opt.hours"
          >
            {{ opt.label }}
          </el-button>
        </div>
      </el-form-item>
      <el-form-item label="业务排查原因" required>
        <el-input
          v-model="quickAccessForm.reason"
          type="textarea"
          :rows="3"
          maxlength="300"
          show-word-limit
          placeholder="简述本次查询的业务背景或故障排查单号"
        />
      </el-form-item>
    </el-form>
    <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 16px;">
      <el-button link type="primary" @click="goToAllAccessRequests">
        查看我的全部申请记录 →
      </el-button>
      <div style="display: flex; gap: 8px;">
        <el-button @click="emit('update:quickAccessDrawerVisible', false)">取消</el-button>
        <el-button type="primary" :loading="quickAccessSubmitting" @click="emit('submit-quick-access')">
          提交权限申请
        </el-button>
      </div>
    </div>
  </el-drawer>

  <!-- 4. 快捷键速查浮层 -->
  <el-dialog
    :model-value="shortcutHelpVisible"
    title="查询控制台快捷键速查"
    width="460px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:shortcutHelpVisible', v)"
  >
    <el-table :data="shortcutList" size="small" border>
      <el-table-column label="快捷键" prop="keys" width="170">
        <template #default="{ row }">
          <kbd class="kbd-chip">{{ row.keys }}</kbd>
        </template>
      </el-table-column>
      <el-table-column label="功能说明" prop="desc" />
    </el-table>
  </el-dialog>
</template>

<script setup lang="ts">
import type { WebExecutableRange } from '../../utils/webSqlIntel'

const EXPIRE_OPTS = [
  { label: '2 小时', hours: 2 },
  { label: '1 天 (24h)', hours: 24 },
  { label: '7 天 (168h)', hours: 168 }
]

defineProps<{
  scopePickerVisible: boolean
  scopeCandidates: WebExecutableRange[]
  saveQueryDialogVisible: boolean
  saveQueryTitle: string
  saveQuerySubmitting: boolean
  currentSql: string
  instanceLabel: string
  dbName: string
  quickAccessDrawerVisible: boolean
  quickAccessSubmitting: boolean
  quickAccessForm: { tablesText: string; expireHours: number; reason: string }
  shortcutHelpVisible: boolean
  shortcutList: Array<{ keys: string; desc: string }>
}>()

const emit = defineEmits<{
  (e: 'update:scopePickerVisible', v: boolean): void
  (e: 'choose-scope', item: WebExecutableRange): void
  (e: 'update:saveQueryDialogVisible', v: boolean): void
  (e: 'update:saveQueryTitle', v: string): void
  (e: 'submit-save-query'): void
  (e: 'update:quickAccessDrawerVisible', v: boolean): void
  (e: 'submit-quick-access'): void
  (e: 'navigate-query-access'): void
  (e: 'update:shortcutHelpVisible', v: boolean): void
}>()

const goToAllAccessRequests = () => {
  emit('update:quickAccessDrawerVisible', false)
  emit('navigate-query-access')
}
</script>

<style scoped>
.scope-picker-list { display: flex; flex-direction: column; gap: 10px; }
.scope-picker-item { border: 1px solid var(--c-border); border-radius: 8px; padding: 10px 12px; cursor: pointer; background: var(--c-surface); transition: border-color 0.15s ease; }
.scope-picker-item:hover { border-color: var(--c-accent); background: rgba(37, 99, 235, 0.04); }
.scope-item-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; font-size: 13px; }
.scope-item-idx { width: 20px; height: 20px; border-radius: 50%; background: var(--c-subtle); display: inline-flex; align-items: center; justify-content: center; font-size: 11px; font-weight: 700; }
.scope-item-lines { margin-left: auto; font-size: 11.5px; color: var(--c-text-3); }
.scope-item-preview { display: block; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; color: var(--c-text-2); white-space: pre-wrap; word-break: break-all; }
.history-stats { font-size: 12px; color: var(--c-text-3); }
.history-card-sql { margin: 0; padding: 10px; border-radius: 6px; background: var(--c-muted-bg); border: 1px solid var(--c-border); font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; white-space: pre-wrap; overflow: auto; }
.kbd-chip { display: inline-block; padding: 2px 6px; border-radius: 4px; border: 1px solid var(--c-border); background: var(--c-muted-bg); font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 11.5px; }
</style>
