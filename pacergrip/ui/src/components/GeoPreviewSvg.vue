<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import type { GeoPoint2D, ParsedGeoGeometry } from '../utils/gridPivotTools';
import {
  buildMultiFeatureGeoLayer,
  computeHaversineDistanceKm,
  computeLineLengthKm,
  computePolygonAreaSqKm,
  type GeoProjectedFeature,
} from '../utils/competitorStudioTools';

export interface MultiGeoFeatureProp {
  label: string;
  wktOrGeoJson: string;
  row?: Record<string, unknown>;
}

const props = defineProps<{
  geometry?: ParsedGeoGeometry | null;
  multiFeatures?: MultiGeoFeatureProp[];
}>();

const emit = defineEmits<{
  (e: 'notify', message: string): void;
}>();

const VIEW_W = 360;
const VIEW_H = 260;
const PAD = 38;

const zoom = ref(1);
const panX = ref(0);
const panY = ref(0);
const isPanning = ref(false);
const panOrigin = ref<{ x: number; y: number; startPanX: number; startPanY: number } | null>(null);
const svgRef = ref<SVGSVGElement | null>(null);

// Multi-feature overlay interactive state (hover card, layer visibility, 2-point distance measurement)
const hoveredFeatureIdx = ref<number | null>(null);
const hiddenFeatureIndexes = reactive<Record<number, boolean>>({});
const measureMode = ref(false);
const measurePickIndices = ref<number[]>([]);

const multiLayer = computed(() => {
  if (!props.multiFeatures || props.multiFeatures.length === 0) return null;
  const built = buildMultiFeatureGeoLayer(props.multiFeatures, VIEW_W, VIEW_H, PAD);
  return built.totalFeatures > 0 ? built : null;
});

const isMultiOverlay = computed(() => multiLayer.value !== null);

const visibleMultiFeatures = computed<GeoProjectedFeature[]>(() => {
  if (!multiLayer.value) return [];
  return multiLayer.value.features.filter((f) => !hiddenFeatureIndexes[f.index]);
});

const hoveredFeature = computed<GeoProjectedFeature | null>(() => {
  if (hoveredFeatureIdx.value === null || !multiLayer.value) return null;
  return multiLayer.value.features.find((f) => f.index === hoveredFeatureIdx.value) ?? null;
});

const hoveredRowEntries = computed<Array<[string, string]>>(() => {
  const row = hoveredFeature.value?.row;
  if (!row) return [];
  return Object.entries(row)
    .slice(0, 6)
    .map(([k, v]) => {
      const text =
        v === null || v === undefined
          ? 'NULL'
          : typeof v === 'object'
            ? JSON.stringify(v)
            : String(v);
      return [k, text.length > 42 ? `${text.slice(0, 39)}...` : text];
    });
});

const customMeasuredDistance = computed<{
  fromLabel: string;
  toLabel: string;
  fromScreen: { sx: number; sy: number };
  toScreen: { sx: number; sy: number };
  distanceKm: number;
} | null>(() => {
  if (!multiLayer.value || measurePickIndices.value.length < 2) return null;
  const [i1, i2] = measurePickIndices.value;
  const f1 = multiLayer.value.features.find((f) => f.index === i1);
  const f2 = multiLayer.value.features.find((f) => f.index === i2);
  if (!f1 || !f2) return null;
  const dist = multiLayer.value.isWgs84
    ? computeHaversineDistanceKm(f1.centroid, f2.centroid)
    : Number(
        Math.hypot(f2.centroid[0] - f1.centroid[0], f2.centroid[1] - f1.centroid[1]).toFixed(4),
      );
  return {
    fromLabel: f1.label,
    toLabel: f2.label,
    fromScreen: f1.centroidScreen,
    toScreen: f2.centroidScreen,
    distanceKm: dist,
  };
});

watch(
  () => [props.geometry, props.multiFeatures],
  () => {
    resetView();
    hoveredFeatureIdx.value = null;
    measurePickIndices.value = [];
    for (const k of Object.keys(hiddenFeatureIndexes)) delete hiddenFeatureIndexes[Number(k)];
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

function toggleFeatureVisibility(idx: number) {
  hiddenFeatureIndexes[idx] = !hiddenFeatureIndexes[idx];
}

function toggleMeasureMode() {
  measureMode.value = !measureMode.value;
  measurePickIndices.value = [];
}

function onFeatureClick(idx: number) {
  if (!measureMode.value) return;
  if (measurePickIndices.value.length >= 2) {
    measurePickIndices.value = [idx];
  } else if (!measurePickIndices.value.includes(idx)) {
    measurePickIndices.value = [...measurePickIndices.value, idx];
  }
}

// ==================== Single-Geometry Fallback Projection ====================

const singleIsWgs84 = computed(() => {
  const g = props.geometry;
  if (!g) return true;
  return (
    g.bbox.minX >= -180 &&
    g.bbox.maxX <= 180 &&
    g.bbox.minY >= -90 &&
    g.bbox.maxY <= 90
  );
});

const singleMetrics = computed(() => {
  const g = props.geometry;
  if (!g) return { lengthKm: 0, areaSqKm: 0 };
  const wgs = singleIsWgs84.value;
  let lengthKm = 0;
  for (const line of g.lines) lengthKm += computeLineLengthKm(line, wgs);
  let areaSqKm = 0;
  for (const poly of g.polygons) areaSqKm += computePolygonAreaSqKm(poly, wgs);
  return {
    lengthKm: Number(lengthKm.toFixed(4)),
    areaSqKm: Number(areaSqKm.toFixed(4)),
  };
});

const projection = computed(() => {
  const g = props.geometry;
  const minX = g?.bbox.minX ?? 0;
  const minY = g?.bbox.minY ?? 0;
  const maxX = g?.bbox.maxX ?? 0;
  const maxY = g?.bbox.maxY ?? 0;
  const rawSpanX = maxX - minX;
  const rawSpanY = maxY - minY;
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

function formatAxisTick(n: number, axis: 'lon' | 'lat', isWgs84: boolean): string {
  if (!isWgs84) return formatCoord(n);
  const absVal = Math.abs(n);
  const suffix = axis === 'lon' ? (n >= 0 ? '°E' : '°W') : n >= 0 ? '°N' : '°S';
  return `${absVal.toFixed(absVal >= 10 ? 2 : 3)}${suffix}`;
}

const singleGraticule = computed(() => {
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
    vLines.push({ x: Number(sx.toFixed(1)), label: formatAxisTick(wx, 'lon', singleIsWgs84.value) });
    hLines.push({ y: Number(sy.toFixed(1)), label: formatAxisTick(wy, 'lat', singleIsWgs84.value) });
  }
  return { vLines, hLines };
});

const activeGraticule = computed(() =>
  multiLayer.value ? multiLayer.value.graticule : singleGraticule.value,
);

const activeIsWgs84 = computed(() =>
  multiLayer.value ? multiLayer.value.isWgs84 : singleIsWgs84.value,
);

const activeBbox = computed(() =>
  multiLayer.value
    ? multiLayer.value.bbox
    : (props.geometry?.bbox ?? { minX: 0, minY: 0, maxX: 0, maxY: 0 }),
);

const polygonPaths = computed(() => {
  const g = props.geometry;
  if (!g) return [];
  const { project } = projection.value;
  return g.polygons.map((poly) =>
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
  const g = props.geometry;
  if (!g) return [];
  const { project } = projection.value;
  return g.lines.map((line) =>
    line
      .map((pt, idx) => {
        const [sx, sy] = project(pt);
        return `${idx === 0 ? 'M' : 'L'} ${sx.toFixed(2)} ${sy.toFixed(2)}`;
      })
      .join(' '),
  );
});

const projectedPoints = computed(() => {
  const g = props.geometry;
  if (!g) return [];
  const { project } = projection.value;
  return g.points.map((pt) => {
    const [sx, sy] = project(pt);
    return { sx: Number(sx.toFixed(2)), sy: Number(sy.toFixed(2)), raw: pt };
  });
});

const centroidScreen = computed(() => {
  const c = props.geometry?.centroid ?? [0, 0];
  const [sx, sy] = projection.value.project(c);
  return { sx: Number(sx.toFixed(2)), sy: Number(sy.toFixed(2)) };
});

const transformAttr = computed(() => {
  const tx = VIEW_W / 2 + panX.value;
  const ty = VIEW_H / 2 + panY.value;
  return `translate(${tx.toFixed(2)}, ${ty.toFixed(2)}) scale(${zoom.value}) translate(${(-VIEW_W / 2).toFixed(2)}, ${(-VIEW_H / 2).toFixed(2)})`;
});

const strokeScale = computed(() => Math.max(0.15, 1 / zoom.value));

async function copyGeoMeta() {
  let summary = '';
  if (multiLayer.value) {
    const ml = multiLayer.value;
    summary = [
      `多行空间叠加图层 (${ml.totalFeatures} 要素 / ${ml.totalVertices} 顶点)`,
      `坐标系: ${ml.isWgs84 ? 'WGS84 经纬度' : '平面笛卡尔坐标'}`,
      `联合边界框: [${ml.bbox.minX}, ${ml.bbox.minY}] ~ [${ml.bbox.maxX}, ${ml.bbox.maxY}]`,
      `跨度: ${ml.bboxWidthKm} × ${ml.bboxHeightKm} ${ml.isWgs84 ? 'km' : '单位'}`,
      ml.totalAreaSqKm > 0 ? `总面积: ${ml.totalAreaSqKm} ${ml.isWgs84 ? 'km²' : '单位²'}` : '',
      ml.totalLineLengthKm > 0 ? `总线长: ${ml.totalLineLengthKm} ${ml.isWgs84 ? 'km' : '单位'}` : '',
    ]
      .filter(Boolean)
      .join('\n');
  } else if (props.geometry) {
    const g = props.geometry;
    summary = [
      `格式: ${g.format} (${g.geometryType})${g.srid ? ` SRID=${g.srid}` : ''}`,
      `质心: (${g.centroid[0]}, ${g.centroid[1]})`,
      `边界框: [${g.bbox.minX}, ${g.bbox.minY}] ~ [${g.bbox.maxX}, ${g.bbox.maxY}]`,
      `顶点数: ${g.vertexCount}`,
    ].join('\n');
  }
  if (!summary) return;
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
        <template v-if="isMultiOverlay && multiLayer">
          <span class="geo-pill accent">多行叠加图层 ({{ multiLayer.totalFeatures }} 要素)</span>
          <span class="geo-pill">{{ multiLayer.isWgs84 ? 'WGS84 经纬度' : '平面坐标' }}</span>
          <span class="geo-pill">{{ multiLayer.totalVertices }} 顶点</span>
        </template>
        <template v-else-if="geometry">
          <span class="geo-pill accent">{{ geometry.format }}</span>
          <span class="geo-pill">{{ geometry.geometryType }}</span>
          <span v-if="geometry.srid" class="geo-pill">SRID {{ geometry.srid }}</span>
          <span class="geo-pill">{{ geometry.vertexCount }} 顶点</span>
        </template>
      </div>
      <div class="geo-controls">
        <button
          v-if="isMultiOverlay && (multiLayer?.totalFeatures ?? 0) >= 2"
          type="button"
          class="geo-btn"
          :class="{ active: measureMode }"
          title="开启后依次点击图层中任意两个要素以测算 Haversine 球面距离"
          @click="toggleMeasureMode"
        >
          {{ measureMode ? '测距中(点2要素)' : '两点测距' }}
        </button>
        <button type="button" class="geo-btn" title="放大" @click="adjustZoom(1.3)">+</button>
        <button type="button" class="geo-btn" title="缩小" @click="adjustZoom(1 / 1.3)">−</button>
        <button type="button" class="geo-btn" title="重置缩放与平移" @click="resetView">重置</button>
        <button type="button" class="geo-btn" title="复制坐标与边界框" @click="copyGeoMeta">复制坐标</button>
      </div>
    </div>

    <!-- Feature Layer Legend Chips (Multi-Feature Mode) -->
    <div v-if="isMultiOverlay && multiLayer" class="geo-legend-strip">
      <button
        v-for="feat in multiLayer.features.slice(0, 16)"
        :key="feat.index"
        type="button"
        class="geo-legend-chip"
        :class="{ hidden: hiddenFeatureIndexes[feat.index], active: hoveredFeatureIdx === feat.index }"
        @mouseenter="hoveredFeatureIdx = feat.index"
        @mouseleave="hoveredFeatureIdx = null"
        @click="measureMode ? onFeatureClick(feat.index) : toggleFeatureVisibility(feat.index)"
      >
        <span class="geo-legend-dot" :style="{ background: feat.color }" />
        <span>{{ feat.label }}</span>
      </button>
    </div>

    <div
      class="geo-canvas-box"
      :class="{ panning: isPanning }"
      title="滚轮缩放，按住左键拖拽平移（纯离线矢量渲染）"
      @wheel.prevent="onWheel"
      @mousedown="onMouseDown"
      @mousemove="onMouseMove"
      @mouseup="onMouseUp"
      @mouseleave="onMouseUp; hoveredFeatureIdx = null"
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
              v-for="(vl, idx) in activeGraticule.vLines"
              :key="`gv-${idx}`"
              :x1="vl.x"
              :y1="PAD - 8"
              :x2="vl.x"
              :y2="VIEW_H - PAD + 8"
              :stroke-width="0.7 * strokeScale"
            />
            <line
              v-for="(hl, idx) in activeGraticule.hLines"
              :key="`gh-${idx}`"
              :x1="PAD - 8"
              :y1="hl.y"
              :x2="VIEW_W - PAD + 8"
              :y2="hl.y"
              :stroke-width="0.7 * strokeScale"
            />
          </g>

          <!-- MULTI-FEATURE OVERLAY RENDERING -->
          <template v-if="isMultiOverlay">
            <g
              v-for="feat in visibleMultiFeatures"
              :key="`mf-${feat.index}`"
              class="geo-feature-group"
              :class="{ hovered: hoveredFeatureIdx === feat.index }"
              @mouseenter="hoveredFeatureIdx = feat.index"
              @click.stop="onFeatureClick(feat.index)"
            >
              <path
                v-for="(d, pIdx) in feat.polygonPaths"
                :key="`mp-${feat.index}-${pIdx}`"
                :d="d"
                fill-rule="evenodd"
                :fill="feat.color"
                :fill-opacity="hoveredFeatureIdx === feat.index ? 0.36 : 0.2"
                :stroke="feat.color"
                :stroke-width="(hoveredFeatureIdx === feat.index ? 2.4 : 1.6) * strokeScale"
              />
              <path
                v-for="(d, lIdx) in feat.linePaths"
                :key="`ml-${feat.index}-${lIdx}`"
                :d="d"
                fill="none"
                stroke-linecap="round"
                stroke-linejoin="round"
                :stroke="feat.color"
                :stroke-width="(hoveredFeatureIdx === feat.index ? 3.1 : 2.1) * strokeScale"
              />
              <g v-for="(pt, ptIdx) in feat.points" :key="`mpt-${feat.index}-${ptIdx}`">
                <circle
                  :cx="pt.sx"
                  :cy="pt.sy"
                  :r="(hoveredFeatureIdx === feat.index ? 8 : 6) * strokeScale"
                  :fill="feat.color"
                  fill-opacity="0.22"
                />
                <circle
                  :cx="pt.sx"
                  :cy="pt.sy"
                  :r="(hoveredFeatureIdx === feat.index ? 4.2 : 3.2) * strokeScale"
                  :fill="feat.color"
                  stroke="var(--bg-elevated)"
                  :stroke-width="1.1 * strokeScale"
                />
              </g>
            </g>

            <!-- Custom 2-point Measure Line -->
            <g v-if="customMeasuredDistance" class="geo-measure-line">
              <line
                :x1="customMeasuredDistance.fromScreen.sx"
                :y1="customMeasuredDistance.fromScreen.sy"
                :x2="customMeasuredDistance.toScreen.sx"
                :y2="customMeasuredDistance.toScreen.sy"
                stroke="#ef4444"
                :stroke-width="1.8 * strokeScale"
                :stroke-dasharray="`${4 * strokeScale} ${3 * strokeScale}`"
              />
              <circle
                :cx="customMeasuredDistance.fromScreen.sx"
                :cy="customMeasuredDistance.fromScreen.sy"
                :r="4 * strokeScale"
                fill="#ef4444"
              />
              <circle
                :cx="customMeasuredDistance.toScreen.sx"
                :cy="customMeasuredDistance.toScreen.sy"
                :r="4 * strokeScale"
                fill="#ef4444"
              />
            </g>
          </template>

          <!-- SINGLE GEOMETRY RENDERING (100% Backward Compatible) -->
          <template v-else-if="geometry">
            <g class="geo-polygons">
              <path
                v-for="(d, idx) in polygonPaths"
                :key="`poly-${idx}`"
                :d="d"
                fill-rule="evenodd"
                :stroke-width="1.6 * strokeScale"
              />
            </g>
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
            <g class="geo-points">
              <g v-for="(pt, idx) in projectedPoints" :key="`pt-${idx}`">
                <circle :cx="pt.sx" :cy="pt.sy" :r="6.5 * strokeScale" class="geo-point-halo" />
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
              <circle :cx="centroidScreen.sx" :cy="centroidScreen.sy" :r="2.2 * strokeScale">
                <title>质心: ({{ geometry.centroid[0] }}, {{ geometry.centroid[1] }})</title>
              </circle>
            </g>
          </template>
        </g>

        <!-- Static WGS84 / Planar Edge Coordinate Axis Labels -->
        <g class="geo-axis-labels" pointer-events="none">
          <text
            v-for="(vl, idx) in activeGraticule.vLines"
            v-show="idx === 0 || idx === activeGraticule.vLines.length - 1 || idx === 2"
            :key="`gvx-${idx}`"
            :x="vl.x"
            :y="VIEW_H - 8"
            text-anchor="middle"
          >
            {{ vl.label }}
          </text>
          <text
            v-for="(hl, idx) in activeGraticule.hLines"
            v-show="idx === 0 || idx === activeGraticule.hLines.length - 1"
            :key="`ghy-${idx}`"
            x="4"
            :y="hl.y + 3"
            text-anchor="start"
          >
            {{ hl.label }}
          </text>
        </g>
      </svg>

      <!-- Floating Hover Feature Row Attribute Tooltip -->
      <div v-if="hoveredFeature" class="geo-hover-card">
        <div class="geo-hover-head">
          <span class="geo-legend-dot" :style="{ background: hoveredFeature.color }" />
          <strong>{{ hoveredFeature.label }}</strong>
          <span class="geo-pill">{{ hoveredFeature.geometryType }}</span>
        </div>
        <div class="geo-hover-meta mono">
          质心: {{ hoveredFeature.centroid[0] }}, {{ hoveredFeature.centroid[1] }}
          <template v-if="hoveredFeature.areaSqKm > 0"> · 面积 {{ hoveredFeature.areaSqKm }} km²</template>
          <template v-if="hoveredFeature.lengthKm > 0"> · 长度 {{ hoveredFeature.lengthKm }} km</template>
        </div>
        <div v-if="hoveredRowEntries.length > 0" class="geo-hover-rows">
          <div v-for="([k, v]) in hoveredRowEntries" :key="k" class="geo-hover-row">
            <span class="geo-hover-k">{{ k }}</span>
            <span class="geo-hover-v mono">{{ v }}</span>
          </div>
        </div>
      </div>

      <div class="geo-zoom-tag">{{ Math.round(zoom * 100) }}%</div>
    </div>

    <!-- Distance / Area Measurement Strip -->
    <div class="geo-measure-strip">
      <template v-if="customMeasuredDistance">
        <span class="geo-measure-accent">
          测距：{{ customMeasuredDistance.fromLabel }} ↔ {{ customMeasuredDistance.toLabel }} =
          <b>{{ customMeasuredDistance.distanceKm }} {{ activeIsWgs84 ? 'km' : '单位' }}</b>
        </span>
      </template>
      <template v-else-if="isMultiOverlay && multiLayer">
        <span>视野跨度: <b>{{ multiLayer.bboxWidthKm }} × {{ multiLayer.bboxHeightKm }} {{ multiLayer.isWgs84 ? 'km' : 'u' }}</b></span>
        <span v-if="multiLayer.pairDistanceKm !== null">
          首两要素间距: <b>{{ multiLayer.pairDistanceKm }} {{ multiLayer.isWgs84 ? 'km' : 'u' }}</b>
        </span>
        <span v-if="multiLayer.totalAreaSqKm > 0">
          总面积: <b>{{ multiLayer.totalAreaSqKm }} {{ multiLayer.isWgs84 ? 'km²' : 'u²' }}</b>
        </span>
        <span v-if="multiLayer.totalLineLengthKm > 0">
          总线长: <b>{{ multiLayer.totalLineLengthKm }} {{ multiLayer.isWgs84 ? 'km' : 'u' }}</b>
        </span>
      </template>
      <template v-else>
        <span v-if="singleMetrics.areaSqKm > 0">
          多边形面积估算: <b>{{ singleMetrics.areaSqKm }} {{ activeIsWgs84 ? 'km²' : 'u²' }}</b>
        </span>
        <span v-if="singleMetrics.lengthKm > 0">
          折线总长: <b>{{ singleMetrics.lengthKm }} {{ activeIsWgs84 ? 'km' : 'u' }}</b>
        </span>
        <span v-if="singleMetrics.areaSqKm === 0 && singleMetrics.lengthKm === 0">
          {{ activeIsWgs84 ? 'WGS84 经纬度坐标标尺已启用' : '平面矢量坐标标尺已启用' }}
        </span>
      </template>
    </div>

    <div class="geo-metrics-card">
      <div v-if="!isMultiOverlay && geometry" class="geo-metric-row">
        <span class="geo-metric-label">质心坐标 (X, Y)</span>
        <code class="geo-metric-val">{{ geometry.centroid[0] }}, {{ geometry.centroid[1] }}</code>
      </div>
      <div class="geo-metric-row">
        <span class="geo-metric-label">边界框 Min (Lon/X, Lat/Y)</span>
        <code class="geo-metric-val">{{ formatCoord(activeBbox.minX) }}, {{ formatCoord(activeBbox.minY) }}</code>
      </div>
      <div class="geo-metric-row">
        <span class="geo-metric-label">边界框 Max (Lon/X, Lat/Y)</span>
        <code class="geo-metric-val">{{ formatCoord(activeBbox.maxX) }}, {{ formatCoord(activeBbox.maxY) }}</code>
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
  flex-wrap: wrap;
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

.geo-btn.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}

.geo-legend-strip {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  max-height: 54px;
  overflow-y: auto;
}

.geo-legend-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 7px;
  border-radius: 99px;
  border: 1px solid var(--border);
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 10.5px;
  cursor: pointer;
}

.geo-legend-chip.hidden {
  opacity: 0.4;
  text-decoration: line-through;
}

.geo-legend-chip.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.geo-legend-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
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
  height: 245px;
}

.geo-feature-group {
  cursor: pointer;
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
  font-size: 8.5px;
  font-family: var(--font-mono);
}

.geo-hover-card {
  position: absolute;
  left: 8px;
  top: 8px;
  max-width: 240px;
  padding: 7px 9px;
  border-radius: 7px;
  background: color-mix(in srgb, var(--bg-elevated) 95%, transparent);
  border: 1px solid var(--border-strong, var(--border));
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.24);
  font-size: 11px;
  pointer-events: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.geo-hover-head {
  display: flex;
  align-items: center;
  gap: 5px;
}

.geo-hover-meta {
  font-size: 10px;
  color: var(--text-secondary);
}

.geo-hover-rows {
  display: flex;
  flex-direction: column;
  gap: 2px;
  border-top: 1px solid var(--border-subtle);
  padding-top: 4px;
}

.geo-hover-row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 10.5px;
}

.geo-hover-k {
  color: var(--text-muted);
}

.geo-hover-v {
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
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

.geo-measure-strip {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 5px 9px;
  border-radius: 6px;
  background: var(--bg-control);
  font-size: 11px;
  color: var(--text-secondary);
}

.geo-measure-accent {
  color: var(--prod);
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

.mono {
  font-family: var(--font-mono);
}
</style>
