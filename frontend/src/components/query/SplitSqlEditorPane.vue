<template>
  <div class="split-sql-shell" :class="`mode-${normalizedMode}`">
    <div class="split-grid" :style="gridStyle">
      <!-- 主编辑面板 -->
      <div class="split-pane primary-pane">
        <slot name="primary" />
      </div>

      <!-- 副对比 / DDL / 草稿面板 -->
      <div v-if="layout.isSplit" class="split-pane secondary-pane">
        <div class="secondary-header">
          <div class="sec-head-left">
            <el-radio-group v-model="secondarySource" size="small">
              <el-radio-button value="ddl">表结构 DDL</el-radio-button>
              <el-radio-button value="tab">其他标签页</el-radio-button>
              <el-radio-button value="scratch">副窗 SQL</el-radio-button>
            </el-radio-group>
            <el-select
              v-if="secondarySource === 'tab'"
              v-model="selectedOtherTabId"
              size="small"
              style="width: 150px;"
              placeholder="选择标签页"
            >
              <el-option
                v-for="t in otherTabOptions"
                :key="t.id"
                :label="t.name"
                :value="t.id"
              />
            </el-select>
          </div>
          <div class="sec-head-right">
            <el-button-group size="small">
              <el-button :type="ratioPct === 50 ? 'primary' : 'default'" @click="setRatio(50)">50/50</el-button>
              <el-button :type="ratioPct === 62 ? 'primary' : 'default'" @click="setRatio(62)">60/40</el-button>
              <el-button :type="ratioPct === 38 ? 'primary' : 'default'" @click="setRatio(38)">40/60</el-button>
            </el-button-group>
            <el-button
              v-if="secondarySource !== 'ddl'"
              size="small"
              type="primary"
              plain
              :disabled="!secondarySqlContent.trim()"
              @click="handleRunSecondary"
            >
              执行副窗
            </el-button>
            <el-button
              size="small"
              plain
              :disabled="!secondarySqlContent.trim()"
              @click="handleSwapOrCopy"
            >
              {{ secondarySource === 'ddl' ? '复制 DDL' : '交换内容' }}
            </el-button>
            <el-button
              size="small"
              link
              @click="emit('update:splitMode', normalizedMode === 'horizontal' ? 'vertical' : 'horizontal')"
            >
              {{ normalizedMode === 'horizontal' ? '切上下分屏' : '切左右分屏' }}
            </el-button>
            <el-button size="small" link type="danger" @click="emit('update:splitMode', 'none')">关闭分屏</el-button>
          </div>
        </div>

        <!-- 模式 A: 表结构 DDL 速查 -->
        <div v-if="secondarySource === 'ddl'" class="ddl-pane-body">
          <div class="ddl-meta-row">
            <span>当前表：<code>{{ activeTableName || '未选择表' }}</code>（{{ tableColumns.length }} 列）</span>
          </div>
          <pre class="ddl-code-view">{{ generatedDdlPreview }}</pre>
        </div>

        <!-- 模式 B / C: 标签页或独立副窗编辑器 -->
        <div v-else class="secondary-editor-wrap">
          <MonacoSqlEditor
            :model-value="secondarySqlContent"
            height="170px"
            :instance-id="instanceId"
            :db-name="dbName"
            :tables="tables"
            placeholder="在副分屏窗口中对照编写或查阅 SQL..."
            @update:model-value="handleSecondarySqlChange"
            @run-sql="handleSecondaryRunFromMonaco"
          />
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import MonacoSqlEditor from '../MonacoSqlEditor.vue'
import type { WebTableMeta } from '../../utils/monacoSqlCompletion'
import {
  computeSplitPaneSizes,
  normalizeSplitMode,
  type SplitEditorMode
} from '../../utils/nextGenGovernanceTools'

export interface SplitTabOption {
  id: string
  name: string
  sql: string
}

const props = withDefaults(
  defineProps<{
    splitMode: SplitEditorMode
    ratioPct?: number
    tabs: SplitTabOption[]
    activeTabId: string
    activeTableName?: string
    tableColumns?: any[]
    instanceId?: string | number | ''
    dbName?: string
    tables?: WebTableMeta[]
  }>(),
  {
    ratioPct: 50,
    activeTableName: '',
    tableColumns: () => [],
    instanceId: '',
    dbName: '',
    tables: () => []
  }
)

const emit = defineEmits<{
  (e: 'update:splitMode', mode: SplitEditorMode): void
  (e: 'update:ratioPct', ratio: number): void
  (e: 'update-tab-sql', payload: { tabId: string; sql: string }): void
  (e: 'run-secondary-sql', sql: string): void
  (e: 'swap-with-primary', secondarySql: string): void
}>()

const secondarySource = ref<'ddl' | 'tab' | 'scratch'>('ddl')
const selectedOtherTabId = ref('')
const scratchSql = ref('')

const normalizedMode = computed(() => normalizeSplitMode(props.splitMode))
const layout = computed(() => computeSplitPaneSizes(normalizedMode.value, props.ratioPct))

const gridStyle = computed(() => ({
  gridTemplateColumns: layout.value.gridTemplateColumns,
  gridTemplateRows: layout.value.gridTemplateRows
}))

const otherTabOptions = computed(() => {
  const others = props.tabs.filter((t) => t.id !== props.activeTabId)
  return others.length > 0 ? others : props.tabs
})

watch(
  () => [props.tabs, props.activeTabId],
  () => {
    const valid = otherTabOptions.value.some((t) => t.id === selectedOtherTabId.value)
    if (!valid && otherTabOptions.value.length > 0) {
      selectedOtherTabId.value = otherTabOptions.value[0].id
    }
  },
  { immediate: true, deep: true }
)

const generatedDdlPreview = computed(() => {
  if (!props.activeTableName) {
    return '-- 请在左侧点击任意数据表，即可在此实时对照查看表结构 DDL 与字段类型注释'
  }
  const cols = props.tableColumns || []
  if (cols.length === 0) {
    return `-- 表 ${props.dbName ? `${props.dbName}.` : ''}${props.activeTableName} 正在加载字段定义或暂无元数据`
  }
  const lines = cols.map((c: any) => {
    const name = c.columnName || c.COLUMN_NAME || c.name || 'col'
    const type = c.columnType || c.COLUMN_TYPE || c.dataType || 'VARCHAR(255)'
    const nullable = String(c.isNullable || c.IS_NULLABLE || 'YES').toUpperCase() === 'NO' ? 'NOT NULL' : 'NULL'
    const key = String(c.columnKey || c.COLUMN_KEY || '').toUpperCase() === 'PRI' ? ' /* PK */' : ''
    const comment = c.columnComment || c.COLUMN_COMMENT || c.comment
    const commentPart = comment ? ` COMMENT '${String(comment).replace(/'/g, "''")}'` : ''
    return `  \`${name}\` ${type} ${nullable}${commentPart}${key}`
  })
  return `CREATE TABLE \`${props.activeTableName}\` (\n${lines.join(',\n')}\n);`
})

const secondarySqlContent = computed(() => {
  if (secondarySource.value === 'ddl') return generatedDdlPreview.value
  if (secondarySource.value === 'tab') {
    const target = props.tabs.find((t) => t.id === selectedOtherTabId.value)
    return target?.sql || ''
  }
  return scratchSql.value
})

const setRatio = (val: number) => {
  emit('update:ratioPct', val)
}

const handleSecondarySqlChange = (val: string) => {
  if (secondarySource.value === 'tab' && selectedOtherTabId.value) {
    emit('update-tab-sql', { tabId: selectedOtherTabId.value, sql: val })
  } else if (secondarySource.value === 'scratch') {
    scratchSql.value = val
  }
}

const handleSecondaryRunFromMonaco = (payload: { sql: string }) => {
  if (payload?.sql?.trim()) {
    emit('run-secondary-sql', payload.sql)
  }
}

const handleRunSecondary = () => {
  if (secondarySqlContent.value.trim()) {
    emit('run-secondary-sql', secondarySqlContent.value)
  }
}

const handleSwapOrCopy = async () => {
  if (secondarySource.value === 'ddl') {
    try {
      await navigator.clipboard.writeText(generatedDdlPreview.value)
      ElMessage.success('已复制表结构 DDL 到剪贴板')
    } catch {
      ElMessage.warning('剪贴板受限，请手动选择复制')
    }
    return
  }
  emit('swap-with-primary', secondarySqlContent.value)
}
</script>

<style scoped>
.split-sql-shell {
  width: 100%;
  min-width: 0;
}
.split-grid {
  display: grid;
  gap: 10px;
  width: 100%;
  min-width: 0;
}
.split-pane {
  min-width: 0;
  display: flex;
  flex-direction: column;
}
.secondary-pane {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-muted-bg);
  overflow: hidden;
}
.secondary-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 6px 10px;
  background: var(--c-subtle);
  border-bottom: 1px solid var(--c-border);
}
.sec-head-left,
.sec-head-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ddl-pane-body {
  display: flex;
  flex-direction: column;
  height: 170px;
  min-width: 0;
}
.ddl-meta-row {
  padding: 4px 10px;
  font-size: 11.5px;
  color: var(--c-text-3);
  border-bottom: 1px dashed var(--c-border);
}
.ddl-code-view {
  flex: 1;
  margin: 0;
  padding: 8px 12px;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
  color: var(--c-text);
  overflow: auto;
  white-space: pre;
}
.secondary-editor-wrap {
  padding: 0;
}
</style>
