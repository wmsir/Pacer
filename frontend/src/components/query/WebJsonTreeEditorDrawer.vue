<template>
  <el-drawer
    :model-value="modelValue"
    title="JSON 树形浏览与精准局部更新 SQL 生成器"
    size="min(760px, 95vw)"
    append-to-body
    destroy-on-close
    @update:model-value="handleDrawerVisibility"
  >
    <div class="wjtd-root">
      <!-- 顶部上下文信息 -->
      <div class="wjtd-context-strip">
        <div class="wjtd-meta-group">
          <el-tag size="small" type="primary" effect="plain">表：{{ tableName || 'target_table' }}</el-tag>
          <el-tag size="small" type="success" effect="plain">JSON 列：{{ columnName || 'payload' }}</el-tag>
          <el-tag v-if="parsedTree.valid" size="small" type="info" effect="plain">
            节点数 {{ parsedTree.totalNodes }}{{ parsedTree.truncated ? '+' : '' }}
          </el-tag>
        </div>
        <div class="wjtd-tree-actions">
          <el-input
            v-model="searchKeyword"
            size="small"
            clearable
            placeholder="过滤路径或键名 (如 $.user)"
            style="width: 190px;"
          />
          <el-button size="small" plain @click="expandAllNodes">全部展开</el-button>
          <el-button size="small" plain @click="collapseAllNodes">折叠深层</el-button>
        </div>
      </div>

      <el-alert
        v-if="!parsedTree.valid"
        type="warning"
        show-icon
        :closable="false"
        :title="`当前单元格不是标准 JSON 结构：${parsedTree.error || '无法解析'}`"
      />

      <template v-else>
        <!-- 可折叠 JSON 路径树 -->
        <div class="wjtd-tree-box" role="tree" aria-label="JSON 节点树">
          <div
            v-for="node in visibleTreeNodes"
            :key="node.id"
            role="treeitem"
            :aria-expanded="node.isExpandable ? !collapsedPaths.has(node.path) : undefined"
            class="wjtd-tree-row"
            :class="{ 'is-selected': selectedNodePath === node.path }"
            :style="{ paddingInlineStart: `${10 + node.depth * 18}px` }"
            @click="selectTreeNode(node)"
          >
            <button
              v-if="node.isExpandable"
              type="button"
              class="wjtd-toggle-btn"
              :aria-label="collapsedPaths.has(node.path) ? '展开子节点' : '折叠子节点'"
              @click.stop="toggleNodeCollapse(node.path)"
            >
              {{ collapsedPaths.has(node.path) ? '▸' : '▾' }}
            </button>
            <span v-else class="wjtd-toggle-spacer" />

            <span class="wjtd-node-key">{{ node.key }}</span>
            <span class="wjtd-node-colon">:</span>
            <span class="wjtd-node-val" :class="`type-${node.valueType}`">{{ node.preview }}</span>
            <code class="wjtd-node-path">{{ node.path }}</code>
          </div>
        </div>

        <!-- 精准局部更新编辑器 -->
        <div class="wjtd-editor-card">
          <div class="wjtd-editor-head">
            <strong>局部精准更新配置 (Surgical Partial JSON Patch)</strong>
            <el-radio-group v-model="patchOperation" size="small">
              <el-radio-button value="SET">更新路径值 (SET)</el-radio-button>
              <el-radio-button value="REMOVE">移除路径键 (REMOVE)</el-radio-button>
            </el-radio-group>
          </div>

          <el-form label-position="top" size="small">
            <el-row :gutter="10">
              <el-col :xs="24" :sm="10">
                <el-form-item label="目标 JSON Path">
                  <el-input v-model="editablePath" placeholder="例如 $.profile.tier 或 $.items[0].price" />
                </el-form-item>
              </el-col>
              <el-col :xs="12" :sm="7">
                <el-form-item label="SQL 方言">
                  <el-select v-model="targetDialect" style="width: 100%;">
                    <el-option value="mysql" label="MySQL (JSON_SET / JSON_REMOVE)" />
                    <el-option value="postgres" label="PostgreSQL (jsonb_set / #-)" />
                    <el-option value="sqlite" label="SQLite (json_set / json_remove)" />
                    <el-option value="mssql" label="SQL Server (JSON_MODIFY)" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :xs="12" :sm="7">
                <el-form-item label="主键定位字段">
                  <el-select
                    v-model="selectedPkCols"
                    multiple
                    collapse-tags
                    style="width: 100%;"
                    placeholder="选择主键列"
                  >
                    <el-option v-for="col in rowColumnOptions" :key="col" :label="col" :value="col" />
                  </el-select>
                </el-form-item>
              </el-col>
            </el-row>

            <el-row v-if="patchOperation === 'SET'" :gutter="10">
              <el-col :xs="24" :sm="8">
                <el-form-item label="新值类型">
                  <el-select v-model="newValueKind" style="width: 100%;">
                    <el-option value="string" label="字符串 (String)" />
                    <el-option value="number" label="数值 (Number)" />
                    <el-option value="boolean" label="布尔 (Boolean)" />
                    <el-option value="null" label="空值 (NULL)" />
                    <el-option value="json" label="嵌套对象 / 数组 (JSON)" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :xs="24" :sm="16">
                <el-form-item label="新路径值">
                  <el-input
                    v-model="newValueText"
                    :disabled="newValueKind === 'null'"
                    placeholder="输入更新后的值（JSON 类型请填写合法对象或数组）"
                  />
                </el-form-item>
              </el-col>
            </el-row>

            <div class="wjtd-opt-row">
              <el-checkbox v-model="includeOptimisticCheck">
                附带当前路径旧值乐观锁校验（防并发覆盖）
              </el-checkbox>
              <span v-if="newValueParseError" class="wjtd-err-text">{{ newValueParseError }}</span>
            </div>
          </el-form>

          <!-- 生成的精准局部更新 SQL 预览 -->
          <div class="wjtd-sql-box">
            <div class="wjtd-sql-head">
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap;">
                <strong>精准更新 SQL 预览</strong>
                <el-tag size="small" :type="surgicalSqlResult.hasPrimaryKey ? 'success' : 'danger'" effect="plain">
                  {{ surgicalSqlResult.hasPrimaryKey ? '已绑定主键 WHERE' : '缺少主键（安全熔断保护）' }}
                </el-tag>
                <el-tag v-if="surgicalSqlResult.hasOptimisticGuard" size="small" type="warning" effect="plain">
                  乐观锁校验
                </el-tag>
              </div>
              <div class="wjtd-sql-btns">
                <el-button size="small" plain :disabled="!exportAllowed" @click="copySurgicalSql">
                  复制 SQL
                </el-button>
                <el-button size="small" type="primary" plain @click="applySurgicalSqlToEditor">
                  载入编辑器
                </el-button>
                <el-button size="small" type="warning" @click="createPatchTicket">
                  生成变更工单 →
                </el-button>
              </div>
            </div>
            <pre class="wjtd-sql-pre">{{ surgicalSqlResult.sql }}</pre>
          </div>

          <!-- 变更后 JSON 预览 -->
          <details class="wjtd-mutated-details">
            <summary>展开查看变更后 JSON 内存预演快照</summary>
            <pre class="wjtd-sql-pre compact">{{ mutatedJsonPreview }}</pre>
          </details>
        </div>
      </template>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  buildSurgicalJsonUpdateSql,
  mutateJsonAtPath,
  parseJsonPathSegments,
  parseJsonToTreeNodes,
  type JsonTreeNode
} from '../../utils/zenithWorkbenchTools'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    rawValue: unknown
    columnName: string
    tableName?: string
    dbType?: string
    rowData?: Record<string, unknown> | null
    primaryKeyColumns?: string[]
    exportAllowed?: boolean
  }>(),
  {
    tableName: 'target_table',
    dbType: 'mysql',
    rowData: null,
    primaryKeyColumns: () => [],
    exportAllowed: true
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', val: boolean): void
  (e: 'apply-sql', sql: string): void
  (e: 'create-ticket', payload: { sqlText: string; reason: string }): void
}>()

const searchKeyword = ref('')
const collapsedPaths = ref<Set<string>>(new Set())
const selectedNodePath = ref('$')
const editablePath = ref('$')
const patchOperation = ref<'SET' | 'REMOVE'>('SET')
const targetDialect = ref<'mysql' | 'postgres' | 'sqlite' | 'mssql'>('mysql')
const selectedPkCols = ref<string[]>([])
const includeOptimisticCheck = ref(true)
const newValueKind = ref<'string' | 'number' | 'boolean' | 'null' | 'json'>('string')
const newValueText = ref('')

const parsedTree = computed(() => parseJsonToTreeNodes(props.rawValue, { maxNodes: 1500 }))

const rowColumnOptions = computed(() => {
  if (!props.rowData || typeof props.rowData !== 'object') return []
  return Object.keys(props.rowData).filter((k) => k !== props.columnName)
})

const selectedNode = computed<JsonTreeNode | null>(
  () => parsedTree.value.nodes.find((n) => n.path === selectedNodePath.value) || null
)

const visibleTreeNodes = computed(() => {
  const kw = searchKeyword.value.trim().toLowerCase()
  const all = parsedTree.value.nodes
  if (kw) {
    return all.filter(
      (n) =>
        n.path.toLowerCase().includes(kw) ||
        n.key.toLowerCase().includes(kw) ||
        n.preview.toLowerCase().includes(kw)
    )
  }
  const hiddenByParent = collapsedPaths.value
  if (hiddenByParent.size === 0) return all
  return all.filter((node) => {
    let curParent = node.parentPath
    while (curParent) {
      if (hiddenByParent.has(curParent)) return false
      const pNode = all.find((x) => x.path === curParent)
      curParent = pNode ? pNode.parentPath : null
    }
    return true
  })
})

const parsedNewValueState = computed<{ value: unknown; error: string }>(() => {
  if (patchOperation.value === 'REMOVE') return { value: undefined, error: '' }
  if (newValueKind.value === 'null') return { value: null, error: '' }
  if (newValueKind.value === 'boolean') {
    const low = newValueText.value.trim().toLowerCase()
    return { value: low === 'true' || low === '1', error: '' }
  }
  if (newValueKind.value === 'number') {
    const n = Number(newValueText.value.trim())
    if (!Number.isFinite(n)) return { value: 0, error: '请输入合法数字' }
    return { value: n, error: '' }
  }
  if (newValueKind.value === 'json') {
    try {
      return { value: JSON.parse(newValueText.value || '{}'), error: '' }
    } catch {
      return { value: {}, error: '嵌套 JSON 格式无效，请检查引号与括号' }
    }
  }
  return { value: newValueText.value, error: '' }
})

const newValueParseError = computed(() => parsedNewValueState.value.error)

const primaryKeyRecord = computed<Record<string, unknown>>(() => {
  const out: Record<string, unknown> = {}
  if (!props.rowData) return out
  for (const col of selectedPkCols.value) {
    if (col in props.rowData) {
      out[col] = props.rowData[col]
    }
  }
  return out
})

const surgicalSqlResult = computed(() =>
  buildSurgicalJsonUpdateSql({
    dialect: targetDialect.value,
    tableName: props.tableName || 'target_table',
    jsonColumn: props.columnName || 'payload',
    jsonPath: editablePath.value || '$',
    operation: patchOperation.value,
    newValue: parsedNewValueState.value.value,
    oldValue: selectedNode.value ? selectedNode.value.value : undefined,
    primaryKeys: primaryKeyRecord.value,
    includeOptimisticCheck: includeOptimisticCheck.value
  })
)

const mutatedJsonPreview = computed(() => {
  if (!parsedTree.value.valid) return ''
  try {
    const segs = parseJsonPathSegments(editablePath.value || '$')
    const nextObj = mutateJsonAtPath(
      parsedTree.value.rootValue,
      segs,
      patchOperation.value,
      parsedNewValueState.value.value
    )
    return JSON.stringify(nextObj, null, 2)
  } catch {
    return ''
  }
})

const syncDialectFromProp = () => {
  const raw = (props.dbType || 'mysql').toLowerCase()
  if (raw.includes('postgres') || raw === 'pg' || raw.includes('kingbase') || raw.includes('opengauss')) {
    targetDialect.value = 'postgres'
  } else if (raw.includes('sqlite')) {
    targetDialect.value = 'sqlite'
  } else if (raw.includes('mssql') || raw.includes('sqlserver')) {
    targetDialect.value = 'mssql'
  } else {
    targetDialect.value = 'mysql'
  }
}

const syncDefaultPkCols = () => {
  if (props.primaryKeyColumns && props.primaryKeyColumns.length > 0) {
    selectedPkCols.value = props.primaryKeyColumns.filter((c) => rowColumnOptions.value.includes(c))
    if (selectedPkCols.value.length > 0) return
  }
  const idMatch = rowColumnOptions.value.find((k) => k.toLowerCase() === 'id' || k.toLowerCase().endsWith('_id'))
  selectedPkCols.value = idMatch ? [idMatch] : rowColumnOptions.value.slice(0, 1)
}

const selectTreeNode = (node: JsonTreeNode) => {
  selectedNodePath.value = node.path
  editablePath.value = node.path
  if (node.valueType === 'null') {
    newValueKind.value = 'null'
    newValueText.value = ''
  } else if (node.valueType === 'number') {
    newValueKind.value = 'number'
    newValueText.value = String(node.value)
  } else if (node.valueType === 'boolean') {
    newValueKind.value = 'boolean'
    newValueText.value = String(node.value)
  } else if (node.valueType === 'object' || node.valueType === 'array') {
    newValueKind.value = 'json'
    newValueText.value = JSON.stringify(node.value)
  } else {
    newValueKind.value = 'string'
    newValueText.value = String(node.value ?? '')
  }
}

const toggleNodeCollapse = (path: string) => {
  const next = new Set(collapsedPaths.value)
  if (next.has(path)) next.delete(path)
  else next.add(path)
  collapsedPaths.value = next
}

const expandAllNodes = () => {
  collapsedPaths.value = new Set()
}

const collapseAllNodes = () => {
  const next = new Set<string>()
  for (const n of parsedTree.value.nodes) {
    if (n.isExpandable && n.depth >= 1) next.add(n.path)
  }
  collapsedPaths.value = next
}

const handleDrawerVisibility = (val: boolean) => {
  emit('update:modelValue', val)
}

const copySurgicalSql = async () => {
  if (!props.exportAllowed) return
  try {
    await navigator.clipboard.writeText(surgicalSqlResult.value.sql)
    ElMessage.success('已复制精准局部 JSON 更新 SQL')
  } catch {
    ElMessage.error('复制失败，请手动选中复制')
  }
}

const applySurgicalSqlToEditor = () => {
  emit('apply-sql', surgicalSqlResult.value.sql)
  emit('update:modelValue', false)
}

const createPatchTicket = () => {
  emit('create-ticket', {
    sqlText: surgicalSqlResult.value.sql,
    reason: `JSON 局部字段精准更新：${props.tableName}.${props.columnName} (${surgicalSqlResult.value.normalizedPath})`
  })
  emit('update:modelValue', false)
}

watch(
  () => [props.modelValue, props.rawValue, props.dbType],
  ([visible]) => {
    if (!visible) return
    syncDialectFromProp()
    syncDefaultPkCols()
    collapsedPaths.value = new Set()
    const firstLeaf =
      parsedTree.value.nodes.find((n) => !n.isExpandable && n.depth > 0) || parsedTree.value.nodes[0]
    if (firstLeaf) selectTreeNode(firstLeaf)
  },
  { immediate: true }
)
</script>

<style scoped>
.wjtd-root {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.wjtd-context-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wjtd-meta-group,
.wjtd-tree-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wjtd-tree-box {
  max-block-size: 250px;
  overflow: auto;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-surface);
  padding: 6px 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12.5px;
  overscroll-behavior: contain;
}

.wjtd-tree-row {
  display: flex;
  align-items: center;
  gap: 5px;
  padding-block: 4px;
  padding-inline-end: 10px;
  cursor: pointer;
}

.wjtd-tree-row:hover {
  background: var(--c-muted-bg);
}

.wjtd-tree-row.is-selected {
  background: var(--c-accent-soft);
}

.wjtd-toggle-btn {
  width: 16px;
  height: 16px;
  border: none;
  background: transparent;
  color: var(--c-text-3);
  cursor: pointer;
  padding: 0;
  font-size: 11px;
}

.wjtd-toggle-spacer {
  display: inline-block;
  width: 16px;
}

.wjtd-node-key {
  font-weight: 600;
  color: var(--c-accent);
}

.wjtd-node-colon {
  color: var(--c-text-4);
}

.wjtd-node-val {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wjtd-node-val.type-string { color: var(--c-success); }
.wjtd-node-val.type-number { color: #d97706; }
.wjtd-node-val.type-boolean { color: #7c3aed; }
.wjtd-node-val.type-null { color: var(--c-text-4); font-style: italic; }
.wjtd-node-val.type-object,
.wjtd-node-val.type-array { color: var(--c-text-3); }

.wjtd-node-path {
  font-size: 11px;
  color: var(--c-text-4);
  flex-shrink: 0;
}

.wjtd-editor-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 12px;
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.wjtd-editor-head,
.wjtd-sql-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wjtd-opt-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wjtd-err-text {
  font-size: 12px;
  color: var(--c-danger);
}

.wjtd-sql-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.wjtd-sql-btns {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.wjtd-sql-pre {
  margin: 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  max-block-size: 200px;
  overflow: auto;
}

.wjtd-sql-pre.compact {
  max-block-size: 150px;
  margin-top: 6px;
}

.wjtd-mutated-details {
  font-size: 12px;
  color: var(--c-text-2);
  cursor: pointer;
}
</style>
