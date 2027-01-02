<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  isExplainResult,
  parseExplainPlanVisual,
  type VisualExplainPlan,
} from '../../utils/commercialTools';
import {
  buildChartDataFromRows,
  detectChartColumns,
  downloadTextFile,
  type QuickChartType,
} from '../../utils/sqlTools';
import {
  computePivotSummary,
  pivotSummaryToTsv,
  type PivotAggOp,
} from '../../utils/gridPivotTools';

const props = defineProps<{
  mode: 'explain' | 'chart' | 'pivot';
  tabId: string;
  title: string;
  engineKey: string;
  sql: string;
  columns: string[];
  rawRows: Record<string, unknown>[];
  displayedRows: Record<string, unknown>[];
}>();

const emit = defineEmits<{
  (e: 'close-view'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const CHART_PALETTE = [
  '#3574f0',
  '#5fad65',
  '#e0a82e',
  '#db5860',
  '#9c6ade',
  '#2aa198',
  '#f28b50',
  '#56b6c2',
];

const chartType = ref<QuickChartType>('bar');
const chartLabelCol = ref('');
const chartValueCol = ref('');
const chartSvgRef = ref<SVGSVGElement | null>(null);

const pivotGroupCol = ref('');
const pivotValueCol = ref('');
const pivotAggOp = ref<PivotAggOp>('COUNT');
const pivotSortField = ref<'key' | 'rowCount' | 'metric'>('metric');
const pivotSortDir = ref<'asc' | 'desc'>('desc');

const visualExplainPlan = computed<VisualExplainPlan | null>(() => {
  if (props.mode !== 'explain') return null;
  if (!isExplainResult(props.columns, props.sql)) return null;
  return parseExplainPlanVisual(props.columns, props.rawRows, props.engineKey);
});

const chartDetected = computed(() => {
  if (props.mode !== 'chart' || props.columns.length === 0) {
    return {
      labelCandidates: [] as string[],
      numericColumns: [] as string[],
      defaultLabelCol: '',
      defaultValueCol: '',
    };
  }
  return detectChartColumns(props.columns, props.displayedRows);
});

watch(
  () => [props.mode, props.tabId, props.columns.join('|')],
  ([activeMode]) => {
    if (activeMode === 'chart') {
      const det = chartDetected.value;
      chartLabelCol.value = det.defaultLabelCol;
      chartValueCol.value = det.defaultValueCol;
      return;
    }
    if (activeMode === 'pivot' && props.columns.length > 0) {
      if (!pivotGroupCol.value || !props.columns.includes(pivotGroupCol.value)) {
        pivotGroupCol.value = props.columns[0];
      }
      if (!pivotValueCol.value || !props.columns.includes(pivotValueCol.value)) {
        const det = detectChartColumns(props.columns, props.displayedRows);
        pivotValueCol.value =
          det.defaultValueCol || props.columns[Math.min(1, props.columns.length - 1)];
      }
    }
  },
  { immediate: true },
);

const chartDataset = computed(() => {
  if (props.mode !== 'chart') {
    return { points: [], min: 0, max: 0, sum: 0, totalRows: 0 };
  }
  return buildChartDataFromRows(
    props.displayedRows,
    chartLabelCol.value || chartDetected.value.defaultLabelCol,
    chartValueCol.value || chartDetected.value.defaultValueCol,
    24,
  );
});

const chartBars = computed(() => {
  if (props.mode !== 'chart') return [];
  const pts = chartDataset.value.points;
  if (pts.length === 0) return [];
  const W = 680;
  const H = 260;
  const padL = 48;
  const padR = 16;
  const padT = 22;
  const padB = 46;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const maxVal = Math.max(1, ...pts.map((p) => Math.abs(p.value)));
  const step = plotW / pts.length;
  const bw = Math.max(8, Math.min(44, step * 0.65));
  return pts.map((p, idx) => {
    const h = (Math.max(0, p.value) / maxVal) * plotH;
    const x = padL + idx * step + (step - bw) / 2;
    const y = padT + (plotH - h);
    return {
      ...p,
      x,
      y,
      w: bw,
      h: Math.max(2, h),
      cx: x + bw / 2,
      color: CHART_PALETTE[idx % CHART_PALETTE.length],
      shortLabel: p.label.length > 10 ? `${p.label.slice(0, 9)}…` : p.label,
    };
  });
});

const chartLinePointsAttr = computed(() => {
  if (props.mode !== 'chart') return '';
  const pts = chartDataset.value.points;
  if (pts.length === 0) return '';
  const W = 680;
  const H = 260;
  const padL = 48;
  const padR = 24;
  const padT = 22;
  const padB = 46;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const maxVal = Math.max(chartDataset.value.max, 1);
  const minVal = Math.min(chartDataset.value.min, 0);
  const span = Math.max(1e-6, maxVal - minVal);
  return pts
    .map((p, idx) => {
      const x = pts.length === 1 ? padL + plotW / 2 : padL + (idx / (pts.length - 1)) * plotW;
      const y = padT + plotH - ((p.value - minVal) / span) * plotH;
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(' ');
});

const chartLineNodes = computed(() => {
  if (props.mode !== 'chart') return [];
  const raw = chartLinePointsAttr.value;
  if (!raw) return [];
  return raw.split(' ').map((pair, idx) => {
    const [x, y] = pair.split(',').map(Number);
    const pt = chartDataset.value.points[idx];
    return {
      ...pt,
      x,
      y,
      shortLabel: pt.label.length > 10 ? `${pt.label.slice(0, 9)}…` : pt.label,
    };
  });
});

const chartPieSlices = computed(() => {
  if (props.mode !== 'chart') return [];
  const positives = chartDataset.value.points.filter((p) => p.value > 0);
  const total = positives.reduce((acc, p) => acc + p.value, 0);
  if (total <= 0) return [];
  const cx = 140;
  const cy = 140;
  const r = 108;
  let angle = -Math.PI / 2;
  return positives.map((p, idx) => {
    const frac = p.value / total;
    const sweep = frac * Math.PI * 2;
    const x1 = cx + r * Math.cos(angle);
    const y1 = cy + r * Math.sin(angle);
    const nextAngle = angle + sweep;
    const x2 = cx + r * Math.cos(nextAngle);
    const y2 = cy + r * Math.sin(nextAngle);
    const largeArc = sweep > Math.PI ? 1 : 0;
    const isFull = positives.length === 1 || frac >= 0.9999;
    const d = isFull
      ? ''
      : `M ${cx} ${cy} L ${x1.toFixed(2)} ${y1.toFixed(2)} A ${r} ${r} 0 ${largeArc} 1 ${x2.toFixed(2)} ${y2.toFixed(2)} Z`;
    angle = nextAngle;
    return {
      ...p,
      pct: (frac * 100).toFixed(1),
      color: CHART_PALETTE[idx % CHART_PALETTE.length],
      d,
      isFull,
    };
  });
});

const pivotSummary = computed(() => {
  if (props.mode !== 'pivot' || props.columns.length === 0) return null;
  const gCol = pivotGroupCol.value || props.columns[0] || '';
  const vCol = pivotValueCol.value || gCol;
  return computePivotSummary(props.displayedRows, gCol, vCol, pivotAggOp.value, {
    field: pivotSortField.value,
    dir: pivotSortDir.value,
  });
});

function setChartType(next: QuickChartType) {
  chartType.value = next;
}

function togglePivotSort(field: 'key' | 'rowCount' | 'metric') {
  if (pivotSortField.value === field) {
    pivotSortDir.value = pivotSortDir.value === 'desc' ? 'asc' : 'desc';
  } else {
    pivotSortField.value = field;
    pivotSortDir.value = field === 'key' ? 'asc' : 'desc';
  }
}

async function copyPivotSummaryTsv() {
  if (!pivotSummary.value) return;
  try {
    await navigator.clipboard.writeText(pivotSummaryToTsv(pivotSummary.value));
    emit('notify', '已复制透视汇总表 (TSV)');
  } catch {
    emit('notify', '剪贴板复制失败', 'warn');
  }
}

function exportQuickChartSvg() {
  const el = chartSvgRef.value;
  if (!el) return;
  const serialized = new XMLSerializer().serializeToString(el);
  downloadTextFile(
    `${props.title || 'chart'}-${chartType.value}.svg`,
    serialized,
    'image/svg+xml;charset=utf-8',
  );
  emit('notify', '已导出当前结果图表 (.svg)');
}
</script>

<template>
  <!-- Visual EXPLAIN Execution Plan View -->
  <div v-if="mode === 'explain' && visualExplainPlan" class="explain-visual-pane">
    <div class="explain-summary-header">
      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
        <span
          class="pill"
          :class="
            visualExplainPlan.health === 'critical'
              ? 'pill-prod'
              : visualExplainPlan.health === 'warn'
                ? 'pill-test'
                : 'pill-dev'
          "
        >
          {{
            visualExplainPlan.health === 'critical'
              ? '需要优化'
              : visualExplainPlan.health === 'warn'
                ? '存在瓶颈风险'
                : '执行计划良好'
          }}
        </span>
        <strong>{{ visualExplainPlan.headline }}</strong>
        <span style="font-size: 11px; color: var(--text-secondary)">
          引擎: {{ visualExplainPlan.engineFamily.toUpperCase() }} · 预估扫描行数:
          {{ visualExplainPlan.totalEstimatedRows.toLocaleString() }}
        </span>
      </div>
      <button type="button" class="btn btn-sm" @click="emit('close-view')">查看原始表格</button>
    </div>

    <div v-if="visualExplainPlan.summaryTips.length > 0" class="explain-tips-banner">
      <div v-for="(tip, tIdx) in visualExplainPlan.summaryTips" :key="tIdx">
        • {{ tip }}
      </div>
    </div>

    <div class="explain-node-list">
      <div
        v-for="node in visualExplainPlan.nodes"
        :key="node.id"
        class="explain-node-wrap"
        :style="{ paddingLeft: `${Math.min(node.depth, 8) * 22}px` }"
      >
        <div class="explain-node-card" :class="`sev-${node.severity}`">
          <div class="explain-node-head">
            <span class="explain-node-title">{{ node.title }}</span>
            <span v-if="node.tableName" class="explain-meta-tag">{{ node.tableName }}</span>
            <span v-if="node.accessType" class="explain-meta-tag">type: {{ node.accessType }}</span>
            <span v-if="node.indexUsed" class="explain-meta-tag tag-ok">key: {{ node.indexUsed }}</span>
            <span v-if="node.estimatedRows != null" class="explain-meta-tag">rows: {{ node.estimatedRows }}</span>
            <span v-if="node.costLabel" class="explain-meta-tag">{{ node.costLabel }}</span>
            <span v-if="node.filteredPct != null" class="explain-meta-tag">filtered: {{ node.filteredPct }}%</span>
          </div>
          <div v-if="node.subtitle" class="explain-node-sub">{{ node.subtitle }}</div>
          <div v-if="node.extra" class="explain-node-extra">Extra: {{ node.extra }}</div>
          <div v-if="node.tips.length > 0" class="explain-node-tips">
            <span v-for="(tMsg, idx) in node.tips" :key="idx">⚠ {{ tMsg }}</span>
          </div>
        </div>
      </div>
    </div>
  </div>

  <!-- Quick Visualization Chart Mode -->
  <div v-else-if="mode === 'chart'" class="chart-workspace">
    <div class="chart-toolbar">
      <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': chartType === 'bar' }"
          @click="setChartType('bar')"
        >
          柱状图
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': chartType === 'line' }"
          @click="setChartType('line')"
        >
          折线图
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': chartType === 'pie' }"
          @click="setChartType('pie')"
        >
          饼图
        </button>
        <span style="font-size: 11px; color: var(--text-secondary); margin-left: 6px">维度列:</span>
        <select v-model="chartLabelCol" class="field" style="width: 130px; padding: 2px 6px">
          <option v-for="c in columns" :key="c" :value="c">{{ c }}</option>
        </select>
        <span style="font-size: 11px; color: var(--text-secondary)">数值列:</span>
        <select v-model="chartValueCol" class="field" style="width: 130px; padding: 2px 6px">
          <option
            v-for="c in chartDetected.numericColumns.length > 0 ? chartDetected.numericColumns : columns"
            :key="c"
            :value="c"
          >
            {{ c }}
          </option>
        </select>
      </div>
      <div style="display: flex; align-items: center; gap: 8px">
        <span v-if="chartDataset.points.length > 0" style="font-size: 11px; color: var(--text-secondary)">
          样本 {{ chartDataset.points.length }} 项 · 合计 {{ chartDataset.sum }} · 峰值 {{ chartDataset.max }}
        </span>
        <button
          v-if="chartDataset.points.length > 0"
          type="button"
          class="btn btn-sm"
          @click="exportQuickChartSvg"
        >
          导出 SVG
        </button>
      </div>
    </div>

    <div
      v-if="chartDataset.points.length === 0"
      style="padding: 28px; text-align: center; color: var(--text-secondary); font-size: 12px"
    >
      当前结果集缺少可绘制的数值列（可从右上选择数值字段或切回数据表视图）。
    </div>

    <div v-else class="chart-body">
      <svg
        v-if="chartType === 'bar'"
        ref="chartSvgRef"
        class="chart-svg"
        width="680"
        height="260"
        viewBox="0 0 680 260"
        xmlns="http://www.w3.org/2000/svg"
      >
        <line x1="48" y1="214" x2="664" y2="214" stroke="var(--border, #4a4d54)" stroke-width="1" />
        <g v-for="(bar, bIdx) in chartBars" :key="bIdx">
          <rect
            :x="bar.x"
            :y="bar.y"
            :width="bar.w"
            :height="bar.h"
            :fill="bar.color"
            rx="2"
          >
            <title>{{ bar.label }}: {{ bar.value }}</title>
          </rect>
          <text
            :x="bar.cx"
            :y="bar.y - 4"
            text-anchor="middle"
            fill="var(--text-secondary, #868a91)"
            font-size="10"
          >
            {{ bar.value }}
          </text>
          <text
            :x="bar.cx"
            y="232"
            text-anchor="middle"
            fill="var(--text-secondary, #868a91)"
            font-size="10"
          >
            {{ bar.shortLabel }}
          </text>
        </g>
      </svg>

      <svg
        v-else-if="chartType === 'line'"
        ref="chartSvgRef"
        class="chart-svg"
        width="680"
        height="260"
        viewBox="0 0 680 260"
        xmlns="http://www.w3.org/2000/svg"
      >
        <line x1="48" y1="214" x2="656" y2="214" stroke="var(--border, #4a4d54)" stroke-width="1" />
        <polyline
          :points="chartLinePointsAttr"
          fill="none"
          stroke="#3574f0"
          stroke-width="2.2"
        />
        <g v-for="(pt, pIdx) in chartLineNodes" :key="pIdx">
          <circle :cx="pt.x" :cy="pt.y" r="4" fill="#5fad65" stroke="#ffffff" stroke-width="1">
            <title>{{ pt.label }}: {{ pt.value }}</title>
          </circle>
          <text
            v-if="pIdx % Math.max(1, Math.ceil(chartLineNodes.length / 8)) === 0"
            :x="pt.x"
            y="234"
            text-anchor="middle"
            fill="var(--text-secondary, #868a91)"
            font-size="10"
          >
            {{ pt.shortLabel }}
          </text>
        </g>
      </svg>

      <template v-else>
        <svg
          ref="chartSvgRef"
          class="chart-svg"
          width="280"
          height="280"
          viewBox="0 0 280 280"
          xmlns="http://www.w3.org/2000/svg"
        >
          <g v-for="(sl, sIdx) in chartPieSlices" :key="sIdx">
            <circle
              v-if="sl.isFull"
              cx="140"
              cy="140"
              r="108"
              :fill="sl.color"
            >
              <title>{{ sl.label }}: {{ sl.value }} ({{ sl.pct }}%)</title>
            </circle>
            <path v-else :d="sl.d" :fill="sl.color" stroke="var(--bg-chrome, #2b2d30)" stroke-width="1.5">
              <title>{{ sl.label }}: {{ sl.value }} ({{ sl.pct }}%)</title>
            </path>
          </g>
        </svg>
        <div class="chart-legend">
          <div
            v-for="(sl, sIdx) in chartPieSlices"
            :key="sIdx"
            style="display: flex; align-items: center; gap: 6px"
          >
            <span
              style="width: 10px; height: 10px; border-radius: 2px; flex-shrink: 0"
              :style="{ background: sl.color }"
            />
            <span style="flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              {{ sl.label }}
            </span>
            <span style="font-family: var(--font-mono); color: var(--text-secondary)">
              {{ sl.value }} ({{ sl.pct }}%)
            </span>
          </div>
        </div>
      </template>
    </div>
  </div>

  <!-- Pivot / Group-By Aggregation Workspace -->
  <div v-else-if="mode === 'pivot' && pivotSummary" class="pivot-workspace">
    <div class="pivot-toolbar">
      <div class="pivot-toolbar-group">
        <span class="pivot-label">分组列:</span>
        <select v-model="pivotGroupCol" class="field pivot-select">
          <option v-for="c in columns" :key="`pg-${c}`" :value="c">{{ c }}</option>
        </select>
        <span class="pivot-label">聚合方式:</span>
        <select v-model="pivotAggOp" class="field pivot-select" style="width: 112px">
          <option value="COUNT">COUNT (行数)</option>
          <option value="SUM">SUM (求和)</option>
          <option value="AVG">AVG (均值)</option>
          <option value="MIN">MIN (最小)</option>
          <option value="MAX">MAX (最大)</option>
          <option value="DISTINCT">DISTINCT (去重)</option>
        </select>
        <template v-if="pivotAggOp !== 'COUNT'">
          <span class="pivot-label">指标列:</span>
          <select v-model="pivotValueCol" class="field pivot-select">
            <option v-for="c in columns" :key="`pv-${c}`" :value="c">{{ c }}</option>
          </select>
        </template>
      </div>
      <div class="pivot-toolbar-group">
        <span class="pivot-meta">
          共 {{ pivotSummary.groupCount }} 组 · 样本 {{ pivotSummary.totalRows }} 行 · 总计 {{ pivotSummary.grandTotalDisplay }}
        </span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="pivotSummary.rows.length === 0"
          @click="copyPivotSummaryTsv"
        >
          复制汇总 TSV
        </button>
        <button type="button" class="btn btn-sm" @click="emit('close-view')">返回表格</button>
      </div>
    </div>

    <div v-if="pivotSummary.rows.length === 0" class="pivot-empty">
      当前结果集暂无可汇总数据行。
    </div>
    <table v-else class="dg-grid pivot-table">
      <thead>
        <tr>
          <th class="pivot-sortable" style="width: 28%" @click="togglePivotSort('key')">
            {{ pivotSummary.groupCol }}
            <span v-if="pivotSortField === 'key'" class="pivot-sort-ind">
              {{ pivotSortDir === 'asc' ? '▲' : '▼' }}
            </span>
          </th>
          <th class="pivot-sortable num-cell" style="width: 12%" @click="togglePivotSort('rowCount')">
            行数
            <span v-if="pivotSortField === 'rowCount'" class="pivot-sort-ind">
              {{ pivotSortDir === 'asc' ? '▲' : '▼' }}
            </span>
          </th>
          <th class="pivot-sortable num-cell" style="width: 18%" @click="togglePivotSort('metric')">
            {{
              pivotSummary.aggOp === 'COUNT'
                ? 'COUNT(*)'
                : `${pivotSummary.aggOp}(${pivotSummary.valueCol})`
            }}
            <span v-if="pivotSortField === 'metric'" class="pivot-sort-ind">
              {{ pivotSortDir === 'asc' ? '▲' : '▼' }}
            </span>
          </th>
          <th style="width: 42%">占比与分布</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(item, pIdx) in pivotSummary.rows" :key="`pr-${pIdx}-${item.key}`">
          <td>
            <span v-if="item.isNullKey" class="null-pill">&lt;NULL&gt;</span>
            <span v-else>{{ item.key }}</span>
          </td>
          <td class="num-cell">{{ item.rowCount }}</td>
          <td class="num-cell pivot-metric-cell">{{ item.metricDisplay }}</td>
          <td>
            <div class="pivot-bar-wrap">
              <div class="pivot-bar-track">
                <div
                  class="pivot-bar-fill"
                  :class="{ 'is-neg': item.metricValue < 0 }"
                  :style="{ width: `${item.barPct}%` }"
                />
              </div>
              <span class="pivot-share-text">{{ item.sharePct }}%</span>
            </div>
          </td>
        </tr>
        <tr class="pivot-total-row">
          <td><strong>总计 ({{ pivotSummary.groupCount }} 组)</strong></td>
          <td class="num-cell"><strong>{{ pivotSummary.totalRows }}</strong></td>
          <td class="num-cell"><strong>{{ pivotSummary.grandTotalDisplay }}</strong></td>
          <td><span class="pivot-share-text">100%</span></td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.pivot-workspace {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  min-height: 100%;
  background: var(--bg-editor);
}

.pivot-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
}

.pivot-toolbar-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.pivot-label {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.pivot-select {
  width: 145px;
  padding: 2px 6px;
  font-size: 11.5px;
}

.pivot-meta {
  font-size: 11.5px;
  color: var(--text-secondary);
  font-family: var(--font-mono);
}

.pivot-empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12.5px;
}

.pivot-table {
  width: 100%;
}

.pivot-sortable {
  cursor: pointer;
}

.pivot-sort-ind {
  margin-left: 4px;
  color: var(--accent);
}

.pivot-metric-cell {
  font-family: var(--font-mono);
  font-weight: 600;
}

.pivot-bar-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pivot-bar-track {
  flex: 1;
  height: 10px;
  border-radius: 999px;
  background: var(--bg-control);
  overflow: hidden;
}

.pivot-bar-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
  opacity: 0.72;
}

.pivot-bar-fill.is-neg {
  background: var(--prod);
}

.pivot-share-text {
  width: 48px;
  text-align: right;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
}

.pivot-total-row td {
  background: var(--bg-chrome);
  border-top: 1px solid var(--border-strong);
}
</style>
