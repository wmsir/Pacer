<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { GeoPoint2D, ParsedGeoGeometry } from '../utils/gridPivotTools';

const props = defineProps<{
  geometry: ParsedGeoGeometry;
}>();

const emit = defineEmits<{
  (e: 'notify', message: string): void;
}>();

const VIEW_W = 320;
const VIEW_H = 260;
const PAD = 34;

const zoom = ref(1);
const panX = ref(0);
const panY = ref(0);
const isPanning = ref(false);
const panOrigin = ref<{ x: number; y: number; startPanX: number; startPanY: number } | null>(null);
const svgRef = ref<SVGSVGElement | null>(null);

watch(
  () => props.geometry,
  () => {
    resetView();
  },
);

function resetView() {
  zoom.value = 1;
  panX.value = 0;
  panY.value = 0;
}

function adjustZoom(factor: number) {
  zoom.value = Math.max(0.5, Math.min(20, Number((zoom.value * factor).toFixed(2))));
}

function onWheel(ev: WheelEvent) {
  const factor = ev.deltaY < 0 ? 1.2 : 1 / 1.2;
  adjustZoom(factor);
}

function onMouseDown(ev: MouseEvent) {
  if (ev.button !== 0) return;
  isPanning.value = true;
  panOrigin.value = {
    x: ev.clientX,
    y: ev.clientY,
    startPanX: panX.value,
    startPanY: panY.value,
  };
}

function onMouseMove(ev: MouseEvent) {
  if (!isPanning.value || !panOrigin.value) return;
  panX.value = panOrigin.value.startPanX + (ev.clientX - panOrigin.value.x);
  panY.value = panOrigin.value.startPanY + (ev.clientY - panOrigin.value.y);
}

function onMouseUp() {
  isPanning.value = false;
  panOrigin.value = null;
}

const projection = computed(() => {
  const { minX, minY, maxX, maxY } = props.geometry.bbox;
  const rawSpanX = maxX - minX;
  const rawSpanY = maxY - minY;
  // Single-point or degenerate geometry gets a symmetric local coordinate window
  const spanX = rawSpanX > 1e-9 ? rawSpanX : 0.02;
  const spanY = rawSpanY > 1e-9 ? rawSpanY : 0.02;
  const cx = (minX + maxX) / 2;
  const cy = (minY + maxY) / 2;

  const plotW = VIEW_W - PAD * 2;
  const plotH = VIEW_H - PAD * 2;
  const scale = Math.min(plotW / spanX, plotH / spanY) * 0.88;

  const project = ([x, y]: GeoPoint2D): [number, number] => {
    const sx = VIEW_W / 2 + (x - cx) * scale;
    const sy = VIEW_H / 2 - (y - cy) * scale;
    return [sx, sy];
  };

  return { cx, cy, spanX, spanY, scale, project };
});

function formatCoord(n: number): string {
  if (!Number.isFinite(n)) return '0';
  if (Math.abs(n) >= 1000) return n.toFixed(1);
  if (Math.abs(n) >= 10) return n.toFixed(3);
  return n.toFixed(5);
}

const graticule = computed(() => {
  const { cx, cy, scale } = projection.value;
  const steps = 4;
  const halfWorldW = (VIEW_W / 2 - PAD) / Math.max(1e-9, scale);
  const halfWorldH = (VIEW_H / 2 - PAD) / Math.max(1e-9, scale);
  const xMin = cx - halfWorldW;
  const xMax = cx + halfWorldW;
  const yMin = cy - halfWorldH;
  const yMax = cy + halfWorldH;

  const vLines: Array<{ x: number; label: string }> = [];
  const hLines: Array<{ y: number; label: string }> = [];

  for (let i = 0; i <= steps; i += 1) {
    const t = i / steps;
    const wx = xMin + (xMax - xMin) * t;
    const wy = yMin + (yMax - yMin) * t;
    const [sx] = projection.value.project([wx, cy]);
    const [, sy] = projection.value.project([cx, wy]);
    vLines.push({ x: Number(sx.toFixed(1)), label: formatCoord(wx) });
    hLines.push({ y: Number(sy.toFixed(1)), label: formatCoord(wy) });
  }
  return { vLines, hLines };
});

const polygonPaths = computed(() => {
  const { project } = projection.value;
  return props.geometry.polygons.map((poly) =>
    poly
      .map((ring) => {
        if (ring.length === 0) return '';
        const cmds = ring.map((pt, idx) => {
          const [sx, sy] = project(pt);
          return `${idx === 0 ? 'M' : 'L'} ${sx.toFixed(2)} ${sy.toFixed(2)}`;
        });
        return `${cmds.join(' ')} Z`;
      })
      .filter(Boolean)
      .join(' '),
  );
});

const linePaths = computed(() => {
  const { project } = projection.value;
  return props.geometry.lines.map((line) =>
    line
      .map((pt, idx) => {
        const [sx, sy] = project(pt);
        return `${idx === 0 ? 'M' : 'L'} ${sx.toFixed(2)} ${sy.toFixed(2)}`;
      })
      .join(' '),
  );
});

const projectedPoints = computed(() => {
  const { project } = projection.value;
  return props.geometry.points.map((pt) => {
    const [sx, sy] = project(pt);
    return { sx: Number(sx.toFixed(2)), sy: Number(sy.toFixed(2)), raw: pt };
  });
});

const centroidScreen = computed(() => {
  const [sx, sy] = projection.value.project(props.geometry.centroid);
  return { sx: Number(sx.toFixed(2)), sy: Number(sy.toFixed(2)) };
});

const transformAttr = computed(() => {
  const tx = VIEW_W / 2 + panX.value;
  const ty = VIEW_H / 2 + panY.value;
  return `translate(${tx.toFixed(2)}, ${ty.toFixed(2)}) scale(${zoom.value}) translate(${(-VIEW_W / 2).toFixed(2)}, ${(-VIEW_H / 2).toFixed(2)})`;
});

const strokeScale = computed(() => Math.max(0.15, 1 / zoom.value));

async function copyGeoMeta() {
  const g = props.geometry;
  const summary = [
    `格式: ${g.format} (${g.geometryType})${g.srid ? ` SRID=${g.srid}` : ''}`,
    `质心: (${g.centroid[0]}, ${g.centroid[1]})`,
    `边界框: [${g.bbox.minX}, ${g.bbox.minY}] ~ [${g.bbox.maxX}, ${g.bbox.maxY}]`,
    `顶点数: ${g.vertexCount}`,
  ].join('\n');
  try {
    await navigator.clipboard.writeText(summary);
    emit('notify', '已复制空间几何坐标与边界框信息');
  } catch {
    emit('notify', '复制几何信息失败');
  }
}
</script>

<template>
  <div class="geo-preview-wrap">
    <div class="geo-toolbar">
      <div class="geo-badges">
        <span class="geo-pill accent">{{ geometry.format }}</span>
        <span class="geo-pill">{{ geometry.geometryType }}</span>
        <span v-if="geometry.srid" class="geo-pill">SRID {{ geometry.srid }}</span>
        <span class="geo-pill">{{ geometry.vertexCount }} 顶点</span>
      </div>
      <div class="geo-controls">
        <button type="button" class="geo-btn" title="放大" @click="adjustZoom(1.3)">+</button>
        <button type="button" class="geo-btn" title="缩小" @click="adjustZoom(1 / 1.3)">−</button>
        <button type="button" class="geo-btn" title="重置缩放与平移" @click="resetView">重置</button>
        <button type="button" class="geo-btn" title="复制质心与边界框" @click="copyGeoMeta">复制坐标</button>
      </div>
    </div>

    <div
      class="geo-canvas-box"
      :class="{ panning: isPanning }"
      title="滚轮缩放，按住左键拖拽平移（纯离线矢量渲染）"
      @wheel.prevent="onWheel"
      @mousedown="onMouseDown"
      @mousemove="onMouseMove"
      @mouseup="onMouseUp"
      @mouseleave="onMouseUp"
    >
      <svg
        ref="svgRef"
        class="geo-svg"
        :viewBox="`0 0 ${VIEW_W} ${VIEW_H}`"
        xmlns="http://www.w3.org/2000/svg"
      >
        <g :transform="transformAttr">
          <!-- Coordinate Graticule Grid -->
          <g class="geo-graticule">
            <line
              v-for="(vl, idx) in graticule.vLines"
              :key="`gv-${idx}`"
              :x1="vl.x"
              :y1="PAD - 8"
              :x2="vl.x"
              :y2="VIEW_H - PAD + 8"
              :stroke-width="0.7 * strokeScale"
            />
            <line
              v-for="(hl, idx) in graticule.hLines"
              :key="`gh-${idx}`"
              :x1="PAD - 8"
              :y1="hl.y"
              :x2="VIEW_W - PAD + 8"
              :y2="hl.y"
              :stroke-width="0.7 * strokeScale"
            />
          </g>

          <!-- Polygons (with evenodd hole rendering) -->
          <g class="geo-polygons">
            <path
              v-for="(d, idx) in polygonPaths"
              :key="`poly-${idx}`"
              :d="d"
              fill-rule="evenodd"
              :stroke-width="1.6 * strokeScale"
            />
          </g>

          <!-- LineStrings -->
          <g class="geo-lines">
            <path
              v-for="(d, idx) in linePaths"
              :key="`line-${idx}`"
              :d="d"
              fill="none"
              stroke-linecap="round"
              stroke-linejoin="round"
              :stroke-width="2.1 * strokeScale"
            />
          </g>

          <!-- Points -->
          <g class="geo-points">
            <g v-for="(pt, idx) in projectedPoints" :key="`pt-${idx}`">
              <circle
                :cx="pt.sx"
                :cy="pt.sy"
                :r="6.5 * strokeScale"
                class="geo-point-halo"
              />
              <circle
                :cx="pt.sx"
                :cy="pt.sy"
                :r="3.2 * strokeScale"
                class="geo-point-core"
                :stroke-width="1.2 * strokeScale"
              >
                <title>({{ pt.raw[0] }}, {{ pt.raw[1] }})</title>
              </circle>
            </g>
          </g>

          <!-- Centroid Crosshair -->
          <g class="geo-centroid">
            <line
              :x1="centroidScreen.sx - 6 * strokeScale"
              :y1="centroidScreen.sy"
              :x2="centroidScreen.sx + 6 * strokeScale"
              :y2="centroidScreen.sy"
              :stroke-width="1.2 * strokeScale"
            />
            <line
              :x1="centroidScreen.sx"
              :y1="centroidScreen.sy - 6 * strokeScale"
              :x2="centroidScreen.sx"
              :y2="centroidScreen.sy + 6 * strokeScale"
              :stroke-width="1.2 * strokeScale"
            />
            <circle
              :cx="centroidScreen.sx"
              :cy="centroidScreen.sy"
              :r="2.2 * strokeScale"
            >
              <title>质心: ({{ geometry.centroid[0] }}, {{ geometry.centroid[1] }})</title>
            </circle>
          </g>
        </g>

        <!-- Static Edge Coordinate Labels -->
        <g class="geo-axis-labels" pointer-events="none">
          <text
            v-for="(vl, idx) in graticule.vLines"
            v-show="idx === 0 || idx === graticule.vLines.length - 1 || idx === 2"
            :key="`gvx-${idx}`"
            :x="vl.x"
            :y="VIEW_H - 8"
            text-anchor="middle"
          >
            {{ vl.label }}
          </text>
          <text
            v-for="(hl, idx) in graticule.hLines"
            v-show="idx === 0 || idx === graticule.hLines.length - 1"
            :key="`ghy-${idx}`"
            x="4"
            :y="hl.y + 3"
            text-anchor="start"
          >
            {{ hl.label }}
          </text>
        </g>
      </svg>
      <div class="geo-zoom-tag">{{ Math.round(zoom * 100) }}%</div>
    </div>

    <div class="geo-metrics-card">
      <div class="geo-metric-row">
        <span class="geo-metric-label">质心坐标 (X, Y)</span>
        <code class="geo-metric-val">{{ geometry.centroid[0] }}, {{ geometry.centroid[1] }}</code>
      </div>
      <div class="geo-metric-row">
        <span class="geo-metric-label">边界框 Min (X, Y)</span>
        <code class="geo-metric-val">{{ formatCoord(geometry.bbox.minX) }}, {{ formatCoord(geometry.bbox.minY) }}</code>
      </div>
      <div class="geo-metric-row">
        <span class="geo-metric-label">边界框 Max (X, Y)</span>
        <code class="geo-metric-val">{{ formatCoord(geometry.bbox.maxX) }}, {{ formatCoord(geometry.bbox.maxY) }}</code>
      </div>
      <div class="geo-metric-row">
        <span class="geo-metric-label">离线预览模式</span>
        <span class="geo-metric-note">纯本地矢量坐标网格，零外网依赖</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.geo-preview-wrap {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 100%;
}

.geo-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  flex-wrap: wrap;
}

.geo-badges {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.geo-pill {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-family: var(--font-mono);
}

.geo-pill.accent {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.geo-controls {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.geo-btn {
  border: 1px solid var(--border-control, var(--border));
  border-radius: 5px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 11px;
  padding: 2px 7px;
  cursor: pointer;
}

.geo-btn:hover {
  background: var(--bg-hover);
}

.geo-canvas-box {
  position: relative;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-raised, var(--bg-chrome));
  overflow: hidden;
  cursor: grab;
  user-select: none;
}

.geo-canvas-box.panning {
  cursor: grabbing;
}

.geo-svg {
  display: block;
  width: 100%;
  height: 240px;
}

.geo-graticule line {
  stroke: var(--border-strong, var(--border));
  stroke-dasharray: 2 3;
  opacity: 0.55;
}

.geo-polygons path {
  fill: color-mix(in srgb, var(--accent) 24%, transparent);
  stroke: var(--accent);
}

.geo-lines path {
  stroke: var(--dev, #338555);
}

.geo-point-halo {
  fill: color-mix(in srgb, var(--accent) 25%, transparent);
}

.geo-point-core {
  fill: var(--accent);
  stroke: var(--bg-elevated);
}

.geo-centroid line {
  stroke: var(--prod, #c54e58);
}

.geo-centroid circle {
  fill: var(--prod, #c54e58);
}

.geo-axis-labels text {
  fill: var(--text-muted);
  font-size: 9px;
  font-family: var(--font-mono);
}

.geo-zoom-tag {
  position: absolute;
  right: 8px;
  bottom: 6px;
  font-size: 10px;
  font-family: var(--font-mono);
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
  color: var(--text-secondary);
  pointer-events: none;
}

.geo-metrics-card {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-elevated);
}

.geo-metric-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 11.5px;
}

.geo-metric-label {
  color: var(--text-secondary);
  flex-shrink: 0;
}

.geo-metric-val {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.geo-metric-note {
  font-size: 11px;
  color: var(--dev, #338555);
}
</style>
