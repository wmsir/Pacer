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

  <!-- 5. 当前 SQL 字段级血缘实时预览弹窗 -->
  <el-dialog
    :model-value="quickLineageVisible"
    title="当前 SQL 字段级数据血缘预览"
    width="860px"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:quickLineageVisible', v)"
  >
    <div class="lineage-dialog-top">
      <span class="history-stats">
        已提取 <b>{{ quickLineageEdges.length }}</b> 条字段级映射边（含敏感脱敏级别继承标记）
      </span>
      <el-button size="small" type="primary" plain @click="emit('go-full-lineage')">
        前往完整血缘与爆炸半径中心 →
      </el-button>
    </div>
    <div v-if="quickLineageSvg && quickLineageSvg.edges.length > 0" class="lineage-svg-box">
      <svg :viewBox="`0 0 ${quickLineageSvg.width} ${quickLineageSvg.height}`" width="100%" :height="quickLineageSvg.height" role="img" aria-label="当前 SQL 字段血缘图">
        <g v-for="edge in quickLineageSvg.edges" :key="edge.id">
          <path :d="edge.pathD" fill="none" :stroke="edge.maskMeta.stroke" stroke-width="2" />
        </g>
        <g v-for="node in quickLineageSvg.sourceNodes" :key="node.id">
          <rect :x="node.x" :y="node.y" :width="node.width" :height="node.height" rx="8" fill="var(--c-surface)" :stroke="node.maskMeta.stroke" stroke-width="1.5" />
          <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">{{ node.tableOrObject }}</text>
          <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-accent)">.{{ node.columnName }} ({{ node.maskMeta.level }})</text>
        </g>
        <g v-for="node in quickLineageSvg.targetNodes" :key="node.id">
          <rect :x="node.x" :y="node.y" :width="node.width" :height="node.height" rx="8" fill="var(--c-surface)" :stroke="node.maskMeta.stroke" stroke-width="1.5" />
          <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">{{ node.tableOrObject }}</text>
          <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-success)">.{{ node.columnName }}</text>
        </g>
      </svg>
    </div>
    <el-table v-if="quickLineageEdges.length > 0" :data="quickLineageEdges" size="small" border stripe max-height="220">
      <el-table-column label="源表字段" min-width="180">
        <template #default="{ row }"><code>{{ row.sourceTable }}.{{ row.sourceColumn }}</code></template>
      </el-table-column>
      <el-table-column label="输出列" min-width="160">
        <template #default="{ row }"><code>{{ row.targetName }}.{{ row.targetColumn }}</code></template>
      </el-table-column>
      <el-table-column prop="transformExpr" label="投影 / 转换表达式" min-width="190" show-overflow-tooltip />
      <el-table-column label="继承敏感级别" width="110" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.inheritedMaskLevel === 'L4' ? 'danger' : (row.inheritedMaskLevel === 'L3' ? 'warning' : 'info')">
            {{ row.inheritedMaskLevel || 'NONE' }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else description="未能从当前 SQL 中提取出表列投影血缘，请检查 SELECT 字段与 FROM 表名" :image-size="52" />
  </el-dialog>
</template>

<script setup lang="ts">
import type { WebExecutableRange } from '../../utils/webSqlIntel'

const EXPIRE_OPTS = [
  { label: '2 小时', hours: 2 },
  { label: '1 天 (24h)', hours: 24 },
  { label: '7 天 (168h)', hours: 168 }
]

withDefaults(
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
    quickLineageVisible?: boolean
    quickLineageEdges?: any[]
    quickLineageSvg?: any
  }>(),
  {
    quickLineageVisible: false,
    quickLineageEdges: () => [],
    quickLineageSvg: null
  }
)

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
  (e: 'update:quickLineageVisible', v: boolean): void
  (e: 'go-full-lineage'): void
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
.lineage-dialog-top { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 10px; }
.lineage-svg-box { overflow-x: auto; border: 1px solid var(--c-border); border-radius: 8px; padding: 8px; background: var(--c-muted-bg); margin-bottom: 10px; }
</style>
