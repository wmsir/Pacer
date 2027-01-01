<template>
  <el-dialog
    title="SQL 执行计划可视化深度分析 (Visual EXPLAIN)"
    :model-value="modelValue"
    width="1020px"
    append-to-body
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-if="explainResult" class="explain-container">
      <!-- 待测 SQL 预览 + 总体健康分 -->
      <div class="explain-top-strip">
        <div class="explain-sql-preview">
          <div class="explain-sql-label">待分析 SQL 语句：</div>
          <code class="explain-sql-code">{{ explainResult.sql }}</code>
        </div>
        <div class="explain-score-card" :class="scoreBadgeClass">
          <div class="score-num">{{ visualPlan.healthScore }}</div>
          <div class="score-lbl">计划评分</div>
        </div>
      </div>

      <!-- 瓶颈与全表扫描 / 偏差预警横幅 -->
      <div v-if="combinedWarnings.length > 0" class="explain-warn-card">
        <div class="explain-warn-title">全表扫描 / 排序临时表 / 行数偏差预警 ({{ combinedWarnings.length }})</div>
        <div v-for="(warn, idx) in combinedWarnings" :key="`w-${idx}`" class="explain-warn-item">
          • {{ warn }}
        </div>
      </div>

      <!-- 智能诊断建议卡片 -->
      <div v-else class="explain-diag-card">
        <div class="explain-diag-title">性能与索引命中智能诊断建议：</div>
        <div class="explain-diag-list">
          <div v-for="(tip, idx) in diagnostics" :key="idx" class="explain-diag-item">
            • {{ tip }}
          </div>
        </div>
      </div>

      <!-- 视图模式切换 -->
      <div class="explain-mode-bar">
        <el-radio-group v-model="viewMode" size="small">
          <el-radio-button value="tree">图形化算子拓扑树</el-radio-button>
          <el-radio-button value="flame">代价 / 耗时火焰图</el-radio-button>
          <el-radio-button value="table">原始结构化表格</el-radio-button>
        </el-radio-group>
        <div class="explain-meta-tags">
          <el-tag size="small" type="info" effect="plain">算子节点：{{ visualPlan.nodes.length }}</el-tag>
          <el-tag size="small" type="primary" effect="plain">预估扫描行数：{{ visualPlan.totalEstimatedRows }}</el-tag>
          <el-tag v-if="bottleneckNode" size="small" type="danger" effect="plain">
            核心瓶颈：{{ bottleneckNode.relation }} ({{ bottleneckNode.costPct }}%)
          </el-tag>
        </div>
      </div>

      <!-- 模式 1: 图形化算子拓扑树 (SVG) -->
      <div v-if="viewMode === 'tree'" class="visual-tree-stage">
        <div v-if="treeLayout.nodes.length > 0" class="tree-svg-scroll">
          <svg
            :width="treeLayout.width"
            :height="treeLayout.height"
            :viewBox="`0 0 ${treeLayout.width} ${treeLayout.height}`"
          >
            <defs>
              <marker id="explain-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="#94a3b8" />
              </marker>
            </defs>
            <g v-for="(edge, idx) in treeLayout.edges" :key="`ee-${idx}`">
              <path
                :d="edge.path"
                fill="none"
                stroke="#94a3b8"
                stroke-width="1.8"
                marker-end="url(#explain-arrow)"
              />
              <text
                v-if="edge.label"
                :x="edge.labelX"
                :y="edge.labelY"
                text-anchor="middle"
                font-size="10.5"
                fill="#64748b"
              >
                {{ edge.label }}
              </text>
            </g>
            <g
              v-for="n in treeLayout.nodes"
              :key="n.node.id"
              class="explain-svg-node"
              @click="selectExplainNode(n.node)"
            >
              <rect
                :x="n.x"
                :y="n.y"
                :width="n.w"
                :height="n.h"
                rx="8"
                :fill="nodeFillColor(n.node)"
                :stroke="selectedNodeId === n.node.id ? '#2563eb' : nodeStrokeColor(n.node)"
                :stroke-width="selectedNodeId === n.node.id || n.node.isBottleneck ? 2.4 : 1.4"
              />
              <text :x="n.x + 12" :y="n.y + 20" font-size="12" font-weight="700" fill="var(--c-text)">
                {{ truncate(n.node.relation, 18) }}
              </text>
              <text :x="n.x + n.w - 10" :y="n.y + 20" text-anchor="end" font-size="11" font-weight="700" :fill="nodeStrokeColor(n.node)">
                {{ n.node.costPct }}%
              </text>
              <text :x="n.x + 12" :y="n.y + 39" font-size="11" fill="var(--c-text-2)">
                {{ truncate(`${n.node.accessType}${n.node.indexName ? ' · ' + n.node.indexName : ' · 无索引'}`, 26) }}
              </text>
              <text :x="n.x + 12" :y="n.y + 56" font-size="10.5" fill="var(--c-text-3)">
                预估 {{ n.node.estimatedRows }} 行{{ n.node.skewRatio ? ` · 偏差 ${n.node.skewRatio}x` : '' }}
              </text>
            </g>
          </svg>
        </div>
        <el-empty v-else description="当前执行计划暂无可拓扑渲染的算子节点" :image-size="54" />

        <!-- 算子节点详情检验卡 -->
        <div v-if="activeNode" class="node-inspector-card">
          <div class="inspector-head">
            <strong>算子节点详情：{{ activeNode.relation }} ({{ activeNode.operator }})</strong>
            <div style="display: flex; gap: 6px;">
              <el-tag v-if="activeNode.isBottleneck" size="small" type="danger" effect="dark">核心瓶颈</el-tag>
              <el-tag size="small" :type="getScanTypeTag(activeNode.accessType)">{{ activeNode.accessType }}</el-tag>
            </div>
          </div>
          <div class="inspector-grid">
            <span>命中索引：<b>{{ activeNode.indexName || '未使用索引' }}</b></span>
            <span>代价占比：<b>{{ activeNode.costPct }}%</b></span>
            <span>预估扫描行：<b>{{ activeNode.estimatedRows }}</b></span>
            <span>过滤率：<b>{{ activeNode.filteredPct }}%</b></span>
            <span v-if="activeNode.actualRows !== null">实际行数：<b>{{ activeNode.actualRows }}</b></span>
            <span v-if="activeNode.skewRatio !== null">估计偏差：<b>{{ activeNode.skewRatio }}x</b></span>
          </div>
          <div v-if="activeNode.extra" class="inspector-extra">附加执行信息：<code>{{ activeNode.extra }}</code></div>
          <div v-if="activeNode.warnings.length > 0" class="inspector-warns">
            <el-tag v-for="(w, i) in activeNode.warnings" :key="i" size="small" type="danger" effect="plain">{{ w }}</el-tag>
          </div>
        </div>
      </div>

      <!-- 模式 2: 耗时 / 代价火焰图 -->
      <div v-else-if="viewMode === 'flame'" class="flame-graph-box">
        <div v-if="visualPlan.flameBars.length === 0" class="muted">暂无可绘制的火焰图数据</div>
        <div
          v-for="bar in visualPlan.flameBars"
          :key="bar.nodeId"
          class="flame-row"
          @click="selectFlameNode(bar.nodeId)"
        >
          <div class="flame-label-row">
            <span class="flame-name">{{ bar.label }}</span>
            <span class="flame-cost">{{ bar.costLabel }}</span>
          </div>
          <div class="flame-track">
            <div
              class="flame-fill"
              :class="`flame-${bar.severity}`"
              :style="{ width: `${bar.pct}%` }"
            >
              <span v-if="bar.pct >= 14">{{ bar.pct }}%</span>
            </div>
          </div>
        </div>
      </div>

      <!-- 模式 3: 原始结构化表格 -->
      <el-table
        v-else
        :data="explainResult.rows || []"
        size="small"
        border
        stripe
        class="explain-table"
      >
        <el-table-column
          v-for="col in explainResult.columns || []"
          :key="col"
          :prop="col"
          :label="col"
          min-width="110"
          show-overflow-tooltip
        >
          <template #default="{ row }">
            <span v-if="col.toLowerCase() === 'type'">
              <el-tag
                size="small"
                :type="getScanTypeTag(row[col])"
                effect="dark"
              >
                {{ row[col] }}
              </el-tag>
            </span>
            <span v-else-if="col.toLowerCase() === 'key'">
              <el-tag
                size="small"
                :type="row[col] && row[col] !== 'NULL' ? 'success' : 'info'"
                effect="plain"
              >
                {{ row[col] }}
              </el-tag>
            </span>
            <span v-else :class="{ 'null-val': row[col] === 'NULL' }">
              {{ row[col] }}
            </span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">关闭分析</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { parseWebExplainVisualPlan, type WebExplainNode } from '../utils/webSqlIntel'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    explainResult: any | null
    diagnostics?: string[]
  }>(),
  {
    diagnostics: () => []
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const viewMode = ref<'tree' | 'flame' | 'table'>('tree')
const selectedNodeId = ref<string | null>(null)

const visualPlan = computed(() => parseWebExplainVisualPlan(props.explainResult))

const bottleneckNode = computed(() =>
  visualPlan.value.nodes.find((n) => n.id === visualPlan.value.bottleneckNodeId) || null
)

const activeNode = computed(() => {
  if (selectedNodeId.value) {
    const hit = visualPlan.value.nodes.find((n) => n.id === selectedNodeId.value)
    if (hit) return hit
  }
  return bottleneckNode.value || visualPlan.value.nodes[0] || null
})

watch(
  () => props.explainResult,
  () => {
    selectedNodeId.value = visualPlan.value.bottleneckNodeId
  }
)

const combinedWarnings = computed(() => {
  const fromPlan = visualPlan.value.warnings
  const fromDiag = (props.diagnostics || []).filter((d) => /全表|filesort|temporary|⚠️|偏差/i.test(d))
  return Array.from(new Set([...fromPlan, ...fromDiag]))
})

const scoreBadgeClass = computed(() => {
  const s = visualPlan.value.healthScore
  if (s >= 80) return 'score-good'
  if (s >= 55) return 'score-warn'
  return 'score-danger'
})

const treeLayout = computed(() => {
  const nodes = visualPlan.value.nodes
  if (nodes.length === 0) return { width: 640, height: 180, nodes: [], edges: [] }

  const byDepth = new Map<number, WebExplainNode[]>()
  for (const n of nodes) {
    const arr = byDepth.get(n.depth) || []
    arr.push(n)
    byDepth.set(n.depth, arr)
  }

  const nodeW = 228
  const nodeH = 68
  const gapX = 56
  const gapY = 26
  const padX = 24
  const padY = 20

  const sortedDepths = Array.from(byDepth.keys()).sort((a, b) => a - b)
  const positioned: Array<{ node: WebExplainNode; x: number; y: number; w: number; h: number }> = []
  const posById = new Map<string, { x: number; y: number; w: number; h: number }>()
  let maxRows = 1

  sortedDepths.forEach((d, colIdx) => {
    const bucket = byDepth.get(d) || []
    if (bucket.length > maxRows) maxRows = bucket.length
    bucket.forEach((node, rowIdx) => {
      const x = padX + colIdx * (nodeW + gapX)
      const y = padY + rowIdx * (nodeH + gapY)
      positioned.push({ node, x, y, w: nodeW, h: nodeH })
      posById.set(node.id, { x, y, w: nodeW, h: nodeH })
    })
  })

  const edges = visualPlan.value.edges
    .map((e) => {
      const p1 = posById.get(e.fromId)
      const p2 = posById.get(e.toId)
      if (!p1 || !p2) return null
      const sameCol = p1.x === p2.x
      const x1 = sameCol ? p1.x + p1.w / 2 : p1.x + p1.w
      const y1 = sameCol ? p1.y + p1.h : p1.y + p1.h / 2
      const x2 = sameCol ? p2.x + p2.w / 2 : p2.x
      const y2 = sameCol ? p2.y : p2.y + p2.h / 2
      const cx = (x1 + x2) / 2
      const path = sameCol
        ? `M ${x1} ${y1} L ${x2} ${y2}`
        : `M ${x1} ${y1} C ${cx} ${y1}, ${cx} ${y2}, ${x2} ${y2}`
      return {
        path,
        label: e.label,
        labelX: sameCol ? x1 + 36 : cx,
        labelY: (y1 + y2) / 2 - 4
      }
    })
    .filter((x): x is NonNullable<typeof x> => Boolean(x))

  const width = Math.max(700, padX * 2 + sortedDepths.length * nodeW + Math.max(0, sortedDepths.length - 1) * gapX)
  const height = Math.max(160, padY * 2 + maxRows * nodeH + Math.max(0, maxRows - 1) * gapY)
  return { width, height, nodes: positioned, edges }
})

const selectExplainNode = (node: WebExplainNode) => {
  selectedNodeId.value = node.id
}

const selectFlameNode = (nodeId: string) => {
  selectedNodeId.value = nodeId
  viewMode.value = 'tree'
}

const nodeStrokeColor = (node: WebExplainNode) => {
  if (node.severity === 'danger') return '#ef4444'
  if (node.severity === 'warning') return '#f59e0b'
  if (node.severity === 'success') return '#10b981'
  return '#64748b'
}

const nodeFillColor = (node: WebExplainNode) => {
  if (node.severity === 'danger') return 'rgba(239, 68, 68, 0.08)'
  if (node.severity === 'warning') return 'rgba(245, 158, 11, 0.08)'
  if (node.severity === 'success') return 'rgba(16, 185, 129, 0.07)'
  return 'var(--c-surface)'
}

const truncate = (s: string, max: number) => (s.length <= max ? s : `${s.slice(0, max - 1)}…`)

const getScanTypeTag = (val: unknown): 'danger' | 'success' | 'warning' => {
  const s = String(val || '').trim()
  if (s.toUpperCase() === 'ALL') return 'danger'
  if (['eq_ref', 'const', 'ref', 'range'].includes(s.toLowerCase())) return 'success'
  return 'warning'
}
</script>

<style scoped>
.explain-top-strip {
  display: flex;
  gap: 12px;
  align-items: stretch;
  margin-bottom: 12px;
}

.explain-sql-preview {
  flex: 1;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 10px 14px;
}

.explain-sql-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-text-3);
  margin-bottom: 4px;
}

.explain-sql-code {
  font-size: 12.5px;
  color: var(--c-text);
  word-break: break-all;
}

.explain-score-card {
  width: 96px;
  flex-shrink: 0;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 8px;
}

.explain-score-card.score-good { background: rgba(16, 185, 129, 0.1); border-color: #10b981; color: #047857; }
.explain-score-card.score-warn { background: rgba(245, 158, 11, 0.1); border-color: #f59e0b; color: #b45309; }
.explain-score-card.score-danger { background: rgba(239, 68, 68, 0.1); border-color: #ef4444; color: #b91c1c; }

.score-num { font-size: 24px; font-weight: 800; line-height: 1.1; }
.score-lbl { font-size: 11px; margin-top: 2px; }

.explain-warn-card {
  margin-bottom: 12px;
  background: rgba(239, 68, 68, 0.08);
  border: 1px solid rgba(239, 68, 68, 0.35);
  border-radius: 6px;
  padding: 10px 14px;
  color: #b91c1c;
  font-size: 12.5px;
  line-height: 1.6;
}

.explain-warn-title {
  font-weight: 700;
  margin-bottom: 4px;
}

.explain-diag-card {
  margin-bottom: 12px;
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
  border-radius: 6px;
  padding: 10px 14px;
}

.explain-diag-title {
  font-weight: 700;
  color: var(--c-success-strong);
  font-size: 13px;
  margin-bottom: 4px;
}

.explain-diag-list {
  font-size: 12px;
  color: var(--c-success);
  line-height: 1.6;
}

.explain-mode-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.explain-meta-tags {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.visual-tree-stage {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.tree-svg-scroll {
  overflow-x: auto;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
}

.explain-svg-node {
  cursor: pointer;
}

.node-inspector-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 14px;
  background: var(--c-surface);
}

.inspector-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.inspector-grid {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--c-text-2);
}

.inspector-extra {
  margin-top: 8px;
  font-size: 12px;
  color: var(--c-text-3);
}

.inspector-warns {
  margin-top: 8px;
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.flame-graph-box {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
}

.flame-row {
  cursor: pointer;
}

.flame-label-row {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  margin-bottom: 4px;
}

.flame-name { font-weight: 600; color: var(--c-text); }
.flame-cost { color: var(--c-text-3); font-family: monospace; }

.flame-track {
  height: 22px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  overflow: hidden;
}

.flame-fill {
  height: 100%;
  display: flex;
  align-items: center;
  padding-left: 8px;
  font-size: 11px;
  font-weight: 700;
  color: #fff;
  transition: width 0.25s ease;
}

.flame-danger { background: linear-gradient(90deg, #ef4444, #f97316); }
.flame-warning { background: linear-gradient(90deg, #f59e0b, #eab308); }
.flame-success { background: linear-gradient(90deg, #10b981, #14b8a6); }
.flame-info { background: linear-gradient(90deg, #3b82f6, #6366f1); }

.explain-table {
  width: 100%;
  font-family: var(--fwpt-font-mono, monospace);
}

.null-val {
  color: var(--c-text-4);
  font-style: italic;
}

.muted {
  color: var(--c-text-3);
  font-size: 12.5px;
}
</style>
