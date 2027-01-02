<template>
  <div class="wsq-host">
    <!-- 紧凑视效与结构快捷控制条 -->
    <div class="wsq-toggle-strip" aria-label="SQL 结构大纲、对象速查与条件视效控制">
      <div class="wsq-strip-group">
        <el-button size="small" plain @click="openOutlineDrawer">
          SQL 结构大纲 (Alt+7)
          <el-tag v-if="outline.allCtes.length > 0" size="small" type="primary" effect="plain" style="margin-left: 4px;">
            {{ outline.allCtes.length }} CTE
          </el-tag>
        </el-button>
        <el-button size="small" plain @click="openQuickDocModal">
          对象速查文档 (Ctrl+Q)
        </el-button>
      </div>

      <div class="wsq-strip-group">
        <el-button
          size="small"
          :type="heatmapEnabled ? 'warning' : 'default'"
          :plain="!heatmapEnabled"
          @click="toggleHeatmap"
        >
          热力图着色
        </el-button>
        <el-button
          size="small"
          :type="dataBarEnabled ? 'primary' : 'default'"
          :plain="!dataBarEnabled"
          @click="toggleDataBar"
        >
          数据条 (Data Bar)
        </el-button>
        <el-button
          size="small"
          :type="sparklineEnabled ? 'success' : 'default'"
          :plain="!sparklineEnabled"
          @click="toggleSparkline"
        >
          列趋势迷你图
        </el-button>
      </div>
    </div>

    <!-- Alt+7 SQL AST 结构大纲与单 CTE 独立运行抽屉 -->
    <el-drawer
      :model-value="outlineVisible"
      title="SQL 结构大纲与 CTE 依赖隔离运行 (Alt+7)"
      size="min(560px, 92vw)"
      append-to-body
      @update:model-value="handleOutlineVisibleChange"
    >
      <div class="wsq-outline-body">
        <div class="wsq-summary-pills">
          <el-tag size="small" type="info">语句块 {{ outline.statements.length }}</el-tag>
          <el-tag size="small" type="primary">CTE 节点 {{ outline.allCtes.length }}</el-tag>
          <el-tag size="small" type="success">引用物理表 {{ outline.allReferencedTables.length }}</el-tag>
          <el-tag size="small" :type="outline.maxSubqueryDepth >= 3 ? 'warning' : 'info'">
            最大子查询深度 {{ outline.maxSubqueryDepth }}
          </el-tag>
        </div>

        <el-empty
          v-if="outline.statements.length === 0"
          description="当前 SQL 编辑器内容为空，输入多语句或 WITH CTE 后自动解析结构树"
          :image-size="52"
        />

        <div v-else class="wsq-stmt-list">
          <div v-for="stmt in outline.statements" :key="`st-${stmt.index}`" class="wsq-stmt-card">
            <div class="wsq-stmt-head">
              <div class="wsq-stmt-head-left">
                <el-tag size="small" type="primary" effect="dark">#{{ stmt.index }} {{ stmt.kind }}</el-tag>
                <span class="wsq-line-badge">L{{ stmt.startLine }}–L{{ stmt.endLine }}</span>
                <el-tag v-if="stmt.subqueryDepth > 0" size="small" type="warning" effect="plain">
                  子查询深度 {{ stmt.subqueryDepth }}
                </el-tag>
              </div>
              <el-button size="small" link type="primary" @click="jumpToLine(stmt.startLine)">
                定位行号
              </el-button>
            </div>
            <div class="wsq-stmt-summary">{{ stmt.summary }}</div>

            <!-- CTE 依赖图与单独运行 -->
            <div v-if="stmt.ctes.length > 0" class="wsq-cte-section">
              <div class="wsq-sub-heading">CTE 依赖链路（自动携带全部上游传递依赖）</div>
              <div v-for="cte in stmt.ctes" :key="`cte-${stmt.index}-${cte.name}`" class="wsq-cte-item">
                <div class="wsq-cte-info">
                  <div class="wsq-cte-title-row">
                    <code class="wsq-cte-name">{{ cte.name }}</code>
                    <el-tag v-if="cte.recursive" size="small" type="danger" effect="plain">RECURSIVE</el-tag>
                    <span class="wsq-line-badge">L{{ cte.startLine }}–L{{ cte.endLine }}</span>
                  </div>
                  <div class="wsq-cte-deps">
                    <span v-if="cte.dependencies.length > 0">
                      依赖上游 CTE：<b>{{ cte.dependencies.join(' → ') }}</b>
                    </span>
                    <span v-else>顶层独立 CTE</span>
                    <span v-if="cte.referencedTables.length > 0">
                      · 物理表：<code>{{ cte.referencedTables.join(', ') }}</code>
                    </span>
                  </div>
                </div>
                <div class="wsq-cte-actions">
                  <el-button size="small" link @click="jumpToLine(cte.startLine)">定位</el-button>
                  <el-button size="small" type="primary" plain @click="runIsolatedCte(stmt.index, cte.name)">
                    单跑此 CTE
                  </el-button>
                </div>
              </div>
            </div>

            <!-- 引用物理表快捷速查 -->
            <div v-if="stmt.referencedTables.length > 0" class="wsq-table-chips">
              <span class="wsq-sub-heading">引用表：</span>
              <button
                v-for="tbl in stmt.referencedTables"
                :key="`rt-${stmt.index}-${tbl}`"
                type="button"
                class="wsq-tbl-chip"
                @click="inspectTableQuickDoc(tbl)"
              >
                {{ tbl }}
              </button>
            </div>
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- Ctrl+Q 对象速查文档弹窗 -->
    <el-dialog
      :model-value="quickDocVisible"
      title="对象速查文档 (Quick Object Doc · Ctrl+Q)"
      width="min(700px, 94vw)"
      append-to-body
      @update:model-value="handleQuickDocVisibleChange"
    >
      <div class="wsq-doc-body">
        <div class="wsq-doc-picker">
          <el-select
            v-model="activeDocTable"
            filterable
            placeholder="选择或输入数据表名查看元数据文档"
            style="flex: 1;"
            @change="loadQuickDocColumns"
          >
            <el-option
              v-for="tbl in docTableCandidates"
              :key="tbl.tableName"
              :label="tbl.tableComment ? `${tbl.tableName} — ${tbl.tableComment}` : tbl.tableName"
              :value="tbl.tableName"
            />
          </el-select>
          <el-button size="small" type="primary" plain :disabled="!activeDocTable" @click="applyQuickSelectSql">
            生成 SELECT
          </el-button>
          <el-button size="small" plain :disabled="!activeDocTable" @click="applyQuickCountSql">
            生成 COUNT
          </el-button>
        </div>

        <div v-if="activeDocTableMeta" class="wsq-doc-meta-card">
          <div class="wsq-doc-meta-title">
            <code>{{ dbName ? `${dbName}.${activeDocTableMeta.tableName}` : activeDocTableMeta.tableName }}</code>
            <el-tag v-if="activeDocTableMeta.tableRows !== undefined" size="small" type="info" effect="plain">
              约 {{ activeDocTableMeta.tableRows }} 行
            </el-tag>
          </div>
          <div class="wsq-doc-meta-comment">
            {{ activeDocTableMeta.tableComment || '暂无表注释说明' }}
          </div>
        </div>

        <el-table
          v-loading="docColumnsLoading"
          :data="docColumns"
          size="small"
          border
          stripe
          max-height="320"
        >
          <el-table-column prop="columnName" label="字段名" min-width="140">
            <template #default="{ row }">
              <code>{{ row.columnName }}</code>
              <el-tag v-if="row.columnKey === 'PRI'" size="small" type="danger" effect="plain" style="margin-left: 4px;">
                PK
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="columnType" label="数据类型" min-width="130" />
          <el-table-column prop="isNullable" label="可空" width="70" align="center" />
          <el-table-column prop="columnComment" label="字段说明" min-width="180" show-overflow-tooltip />
        </el-table>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  buildSqlStructureOutline,
  extractIsolatedCteExecutionSql
} from '../../utils/zenithWorkbenchTools'
import { fetchWebColumnsCached, type WebColumnMeta } from '../../utils/monacoSqlCompletion'

interface BriefTableInfo {
  tableName: string
  tableComment?: string
  tableRows?: number
}

const props = withDefaults(
  defineProps<{
    sql: string
    dbType?: string
    instanceId: number | string
    dbName: string
    tables: BriefTableInfo[]
    outlineVisible: boolean
    quickDocVisible: boolean
    quickDocSymbol?: string
    heatmapEnabled: boolean
    dataBarEnabled: boolean
    sparklineEnabled: boolean
  }>(),
  {
    dbType: 'mysql',
    quickDocSymbol: ''
  }
)

const emit = defineEmits<{
  (e: 'update:outlineVisible', val: boolean): void
  (e: 'update:quickDocVisible', val: boolean): void
  (e: 'update:heatmapEnabled', val: boolean): void
  (e: 'update:dataBarEnabled', val: boolean): void
  (e: 'update:sparklineEnabled', val: boolean): void
  (e: 'jump-to-line', lineNumber: number): void
  (e: 'run-cte-sql', payload: { cteName: string; sql: string; includedCtes: string[] }): void
  (e: 'apply-sql', sql: string): void
}>()

const activeDocTable = ref('')
const docColumns = ref<WebColumnMeta[]>([])
const docColumnsLoading = ref(false)

const outline = computed(() => buildSqlStructureOutline(props.sql || ''))

const docTableCandidates = computed<BriefTableInfo[]>(() => {
  const seen = new Set<string>()
  const out: BriefTableInfo[] = []
  for (const t of props.tables) {
    const low = t.tableName.toLowerCase()
    if (!seen.has(low)) {
      seen.add(low)
      out.push(t)
    }
  }
  for (const refTbl of outline.value.allReferencedTables) {
    const bare = refTbl.includes('.') ? refTbl.split('.').pop() || refTbl : refTbl
    const low = bare.toLowerCase()
    if (!seen.has(low)) {
      seen.add(low)
      out.push({ tableName: bare })
    }
  }
  return out
})

const activeDocTableMeta = computed(() =>
  docTableCandidates.value.find((t) => t.tableName.toLowerCase() === activeDocTable.value.toLowerCase()) || null
)

const openOutlineDrawer = () => emit('update:outlineVisible', true)
const openQuickDocModal = () => emit('update:quickDocVisible', true)
const handleOutlineVisibleChange = (val: boolean) => emit('update:outlineVisible', val)
const handleQuickDocVisibleChange = (val: boolean) => emit('update:quickDocVisible', val)

const toggleHeatmap = () => emit('update:heatmapEnabled', !props.heatmapEnabled)
const toggleDataBar = () => emit('update:dataBarEnabled', !props.dataBarEnabled)
const toggleSparkline = () => emit('update:sparklineEnabled', !props.sparklineEnabled)

const jumpToLine = (lineNumber: number) => {
  emit('jump-to-line', lineNumber)
  emit('update:outlineVisible', false)
}

const runIsolatedCte = (statementIndex: number, cteName: string) => {
  const isolated = extractIsolatedCteExecutionSql(props.sql || '', cteName, {
    statementIndex,
    limit: 100,
    dialect: props.dbType
  })
  if (!isolated) {
    ElMessage.warning(`未能提取 CTE [${cteName}] 的独立执行 SQL`)
    return
  }
  emit('run-cte-sql', {
    cteName: isolated.cteName,
    sql: isolated.sql,
    includedCtes: isolated.includedCtes
  })
  emit('update:outlineVisible', false)
}

const loadQuickDocColumns = async () => {
  if (!activeDocTable.value || !props.instanceId || !props.dbName) {
    docColumns.value = []
    return
  }
  docColumnsLoading.value = true
  try {
    docColumns.value = await fetchWebColumnsCached(props.instanceId, props.dbName, activeDocTable.value)
  } catch {
    docColumns.value = []
  } finally {
    docColumnsLoading.value = false
  }
}

const inspectTableQuickDoc = (tbl: string) => {
  const bare = tbl.includes('.') ? tbl.split('.').pop() || tbl : tbl
  activeDocTable.value = bare
  emit('update:outlineVisible', false)
  emit('update:quickDocVisible', true)
  void loadQuickDocColumns()
}

const applyQuickSelectSql = () => {
  if (!activeDocTable.value) return
  const d = (props.dbType || 'mysql').toLowerCase()
  const sql =
    d.includes('oracle') || d.includes('dameng') || d === 'dm'
      ? `SELECT * FROM ${activeDocTable.value} WHERE ROWNUM <= 50;`
      : `SELECT * FROM ${activeDocTable.value} LIMIT 50;`
  emit('apply-sql', sql)
  emit('update:quickDocVisible', false)
}

const applyQuickCountSql = () => {
  if (!activeDocTable.value) return
  emit('apply-sql', `SELECT COUNT(*) AS total_rows FROM ${activeDocTable.value};`)
  emit('update:quickDocVisible', false)
}

watch(
  () => [props.quickDocVisible, props.quickDocSymbol],
  ([visible, sym]) => {
    if (!visible) return
    const cleanSym = String(sym || '').trim()
    if (cleanSym) {
      const matched = docTableCandidates.value.find(
        (t) => t.tableName.toLowerCase() === cleanSym.toLowerCase()
      )
      activeDocTable.value = matched ? matched.tableName : cleanSym
    } else if (!activeDocTable.value && docTableCandidates.value.length > 0) {
      activeDocTable.value = docTableCandidates.value[0].tableName
    }
    void loadQuickDocColumns()
  }
)
</script>

<style scoped>
.wsq-toggle-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 12px;
  background: var(--c-muted-bg);
  border-top: 1px solid var(--c-border);
}

.wsq-strip-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wsq-outline-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.wsq-summary-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.wsq-stmt-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.wsq-stmt-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wsq-stmt-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.wsq-stmt-head-left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.wsq-line-badge {
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  color: var(--c-text-3);
}

.wsq-stmt-summary {
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  color: var(--c-text-2);
  word-break: break-all;
}

.wsq-cte-section {
  border-top: 1px dashed var(--c-border);
  padding-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.wsq-sub-heading {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--c-text-3);
}

.wsq-cte-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 6px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.wsq-cte-info {
  min-width: 0;
  flex: 1;
}

.wsq-cte-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.wsq-cte-name {
  font-weight: 700;
  color: var(--c-accent);
}

.wsq-cte-deps {
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--c-text-2);
}

.wsq-cte-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.wsq-table-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wsq-tbl-chip {
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-size: 11.5px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  cursor: pointer;
}

.wsq-tbl-chip:hover {
  border-color: var(--c-accent);
  color: var(--c-accent);
}

.wsq-doc-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.wsq-doc-picker {
  display: flex;
  align-items: center;
  gap: 8px;
}

.wsq-doc-meta-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.wsq-doc-meta-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 700;
}

.wsq-doc-meta-comment {
  margin-top: 4px;
  font-size: 12.5px;
  color: var(--c-text-2);
}
</style>
