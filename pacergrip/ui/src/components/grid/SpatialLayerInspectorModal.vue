<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { useI18n } from '../../i18n';
import {
  buildSpatialFilterSql,
  exportFeaturesAsGeoJson,
  extractSpatialFeaturesFromRows,
  projectGisFeaturesToSvg,
  type GisBoundingBox,
  type ProjectedSvgFeatureItem,
} from '../../utils/omniStudioTools';

const props = defineProps<{
  visible: boolean;
  rows: Record<string, unknown>[];
  preferredColumn?: string;
  tableName?: string;
  dialect?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const { t } = useI18n();

const zoom = ref(1);
const panX = ref(0);
const panY = ref(0);
const interactionMode = ref<'pan' | 'bbox'>('pan');
const hoveredFeature = ref<ProjectedSvgFeatureItem | null>(null);

const predicate = ref<'ST_Intersects' | 'ST_Within' | 'ST_DWithin'>('ST_Intersects');
const sridInput = ref(4326);
const distanceMeters = ref(1000);
const drawnWorldBbox = ref<GisBoundingBox | null>(null);

const dragState = reactive({
  active: false,
  startX: 0,
  startY: 0,
  curX: 0,
  curY: 0,
  origPanX: 0,
  origPanY: 0,
});

const extracted = computed(() =>
  props.visible
    ? extractSpatialFeaturesFromRows(props.rows, props.preferredColumn)
    : { column: '', features: [], bbox: null, srid: null },
);

watch(
  () => [props.visible, extracted.value.srid] as const,
  ([vis, srid]) => {
    if (!vis) return;
    zoom.value = 1;
    panX.value = 0;
    panY.value = 0;
    drawnWorldBbox.value = null;
    hoveredFeature.value = null;
    if (srid) sridInput.value = srid;
  },
);

const projected = computed(() =>
  projectGisFeaturesToSvg(extracted.value.features, {
    width: 760,
    height: 410,
    padding: 34,
    zoom: zoom.value,
    panX: panX.value,
    panY: panY.value,
  }),
);

const effectiveQueryBbox = computed<GisBoundingBox>(
  () => drawnWorldBbox.value ?? projected.value.worldBbox,
);

const generatedSpatialSql = computed(() =>
  buildSpatialFilterSql({
    tableName: props.tableName || 'spatial_table',
    geomColumn: extracted.value.column || props.preferredColumn || 'geom',
    predicate: predicate.value,
    bbox: effectiveQueryBbox.value,
    distanceMeters: distanceMeters.value,
    srid: sridInput.value,
    dialect: props.dialect || 'postgres',
    limit: 200,
  }),
);

function resetViewport() {
  zoom.value = 1;
  panX.value = 0;
  panY.value = 0;
  drawnWorldBbox.value = null;
}

function stepZoom(factor: number) {
  zoom.value = Math.max(0.35, Math.min(24, Number((zoom.value * factor).toFixed(2))));
}

function onSvgWheel(ev: WheelEvent) {
  ev.preventDefault();
  stepZoom(ev.deltaY < 0 ? 1.2 : 0.84);
}

function toSvgLocalCoords(ev: MouseEvent): { x: number; y: number } {
  const svg = ev.currentTarget as SVGSVGElement;
  const rect = svg.getBoundingClientRect();
  const scaleX = projected.value.width / Math.max(1, rect.width);
  const scaleY = projected.value.height / Math.max(1, rect.height);
  return {
    x: (ev.clientX - rect.left) * scaleX,
    y: (ev.clientY - rect.top) * scaleY,
  };
}

function onSvgMouseDown(ev: MouseEvent) {
  const pt = toSvgLocalCoords(ev);
  dragState.active = true;
  dragState.startX = pt.x;
  dragState.startY = pt.y;
  dragState.curX = pt.x;
  dragState.curY = pt.y;
  dragState.origPanX = panX.value;
  dragState.origPanY = panY.value;
}

function onSvgMouseMove(ev: MouseEvent) {
  if (!dragState.active) return;
  const pt = toSvgLocalCoords(ev);
  dragState.curX = pt.x;
  dragState.curY = pt.y;
  if (interactionMode.value === 'pan') {
    panX.value = dragState.origPanX + (pt.x - dragState.startX);
    panY.value = dragState.origPanY + (pt.y - dragState.startY);
  }
}

function onSvgMouseUp() {
  if (!dragState.active) return;
  if (
    interactionMode.value === 'bbox' &&
    Math.abs(dragState.curX - dragState.startX) > 6 &&
    Math.abs(dragState.curY - dragState.startY) > 6
  ) {
    const [wx1, wy1] = projected.value.screenToWorld(dragState.startX, dragState.startY);
    const [wx2, wy2] = projected.value.screenToWorld(dragState.curX, dragState.curY);
    drawnWorldBbox.value = {
      minX: Math.min(wx1, wx2),
      minY: Math.min(wy1, wy2),
      maxX: Math.max(wx1, wx2),
      maxY: Math.max(wy1, wy2),
    };
  }
  dragState.active = false;
}

const selectionRect = computed(() => {
  if (!dragState.active || interactionMode.value !== 'bbox') return null;
  return {
    x: Math.min(dragState.startX, dragState.curX),
    y: Math.min(dragState.startY, dragState.curY),
    width: Math.abs(dragState.curX - dragState.startX),
    height: Math.abs(dragState.curY - dragState.startY),
  };
});

async function copySpatialSql() {
  try {
    await navigator.clipboard?.writeText(generatedSpatialSql.value);
    emit('notify', '已复制空间范围过滤 SQL', 'info');
  } catch {
    emit('notify', '复制失败', 'error');
  }
}

function downloadGeoJson() {
  if (extracted.value.features.length === 0) return;
  const content = exportFeaturesAsGeoJson(extracted.value.features, true);
  const blob = new Blob([content], { type: 'application/geo+json;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${props.tableName || 'spatial_layer'}.geojson`;
  a.click();
  URL.revokeObjectURL(url);
  emit('notify', `已导出 ${extracted.value.features.length} 个空间要素为 ${a.download}`, 'info');
}
</script>

<template>
  <div
    v-if="visible"
    class="dg-modal-overlay"
    role="dialog"
    aria-modal="true"
    :aria-label="t('spatialLayerInspectorTitle')"
    @click.self="emit('close')"
  >
    <div class="dg-modal-card gis-modal-card" @click.stop>
      <div class="dg-modal-head">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <strong>{{ t('spatialLayerInspectorTitle') }}</strong>
          <span class="pill pill-dev">
            列: {{ extracted.column || preferredColumn || '自动探测' }} · {{ extracted.features.length }} 个空间要素
          </span>
          <span class="pill pill-neutral">SRID: {{ sridInput }}</span>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="gis-toolbar">
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': interactionMode === 'pan' }"
          @click="interactionMode = 'pan'"
        >
          拖拽平移图层
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': interactionMode === 'bbox' }"
          @click="interactionMode = 'bbox'"
        >
          框选空间查询矩形
        </button>
        <button type="button" class="btn btn-sm" @click="stepZoom(1.25)">放大 +</button>
        <button type="button" class="btn btn-sm" @click="stepZoom(0.8)">缩小 −</button>
        <button type="button" class="btn btn-sm" @click="resetViewport">自适应复位 ({{ Math.round(zoom * 100) }}%)</button>

        <button
          type="button"
          class="btn btn-sm btn-primary"
          style="margin-left: auto"
          :disabled="extracted.features.length === 0"
          @click="downloadGeoJson"
        >
          导出 .geojson 图层
        </button>
      </div>

      <div class="gis-canvas-wrap">
        <svg
          class="gis-svg"
          :viewBox="`0 0 ${projected.width} ${projected.height}`"
          @wheel="onSvgWheel"
          @mousedown="onSvgMouseDown"
          @mousemove="onSvgMouseMove"
          @mouseup="onSvgMouseUp"
          @mouseleave="onSvgMouseUp"
        >
          <!-- Graticule Grid Lines -->
          <g class="gis-graticule">
            <line
              v-for="(gl, idx) in projected.graticuleLines"
              :key="`gl-${idx}`"
              :x1="gl.x1"
              :y1="gl.y1"
              :x2="gl.x2"
              :y2="gl.y2"
              stroke="currentColor"
              stroke-opacity="0.14"
              stroke-dasharray="3 3"
            />
          </g>

          <!-- Polygon & LineString Paths -->
          <g>
            <path
              v-for="item in projected.items.filter((i) => i.svgPathD)"
              :key="`path-${item.id}`"
              :d="item.svgPathD"
              :fill="item.kind.includes('Polygon') ? 'rgba(56, 113, 225, 0.22)' : 'none'"
              stroke="#3871e1"
              stroke-width="2"
              class="gis-shape"
              @mouseenter="hoveredFeature = item"
              @mouseleave="hoveredFeature = null"
            />
          </g>

          <!-- Point & MultiPoint Markers -->
          <g>
            <template v-for="item in projected.items" :key="`pts-${item.id}`">
              <circle
                v-for="(pt, pIdx) in item.svgPoints"
                :key="`pt-${item.id}-${pIdx}`"
                :cx="pt.x"
                :cy="pt.y"
                r="5.5"
                fill="#10b981"
                stroke="#ffffff"
                stroke-width="1.5"
                class="gis-shape"
                @mouseenter="hoveredFeature = item"
                @mouseleave="hoveredFeature = null"
              />
            </template>
          </g>

          <!-- Interactive Bounding Box Selection Overlay -->
          <rect
            v-if="selectionRect"
            :x="selectionRect.x"
            :y="selectionRect.y"
            :width="selectionRect.width"
            :height="selectionRect.height"
            fill="rgba(245, 158, 11, 0.16)"
            stroke="#f59e0b"
            stroke-width="1.5"
            stroke-dasharray="4 3"
          />
        </svg>

        <!-- Hover Feature Properties Tooltip -->
        <div v-if="hoveredFeature" class="gis-tooltip">
          <div class="gis-tooltip-head">
            <strong>{{ hoveredFeature.id }}</strong>
            <span class="pill pill-accent">{{ hoveredFeature.kind }}</span>
            <span v-if="hoveredFeature.srid" class="pill pill-neutral">EPSG:{{ hoveredFeature.srid }}</span>
          </div>
          <div class="gis-tooltip-props">
            <div
              v-for="[k, v] in Object.entries(hoveredFeature.properties).slice(0, 6)"
              :key="k"
              class="gis-prop-row"
            >
              <span>{{ k }}:</span>
              <strong>{{ v === null ? 'NULL' : String(v) }}</strong>
            </div>
          </div>
        </div>
      </div>

      <!-- Spatial Predicate SQL Builder -->
      <div class="gis-sql-bar">
        <div class="gis-sql-controls">
          <span style="font-size: 11.5px; font-weight: 600">空间范围 SQL 生成器：</span>
          <select v-model="predicate" class="field" style="width: 155px">
            <option value="ST_Intersects">ST_Intersects (相交)</option>
            <option value="ST_Within">ST_Within (包含于框内)</option>
            <option value="ST_DWithin">ST_DWithin (中心半径内)</option>
          </select>
          <label style="font-size: 11.5px">
            SRID
            <input v-model.number="sridInput" type="number" class="field" style="width: 78px; display: inline-block" />
          </label>
          <label v-if="predicate === 'ST_DWithin'" style="font-size: 11.5px">
            半径(米)
            <input v-model.number="distanceMeters" type="number" min="1" class="field" style="width: 90px; display: inline-block" />
          </label>
          <span style="font-family: var(--font-mono); font-size: 11px; color: var(--text-secondary)">
            BBOX [{{ effectiveQueryBbox.minX.toFixed(4) }}, {{ effectiveQueryBbox.minY.toFixed(4) }} ~ {{ effectiveQueryBbox.maxX.toFixed(4) }}, {{ effectiveQueryBbox.maxY.toFixed(4) }}]
          </span>
          <div style="margin-left: auto; display: flex; gap: 6px">
            <button type="button" class="btn btn-sm" @click="copySpatialSql">复制 SQL</button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              @click="emit('send-sql-to-editor', generatedSpatialSql)"
            >
              推送至 SQL 编辑器
            </button>
          </div>
        </div>
        <pre class="gis-sql-preview">{{ generatedSpatialSql }}</pre>
      </div>
    </div>
  </div>
</template>

<style scoped>
.gis-modal-card {
  width: min(880px, 95vw);
  max-height: 90vh;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.gis-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 0 12px;
  flex-wrap: wrap;
}
.gis-canvas-wrap {
  position: relative;
  margin: 0 12px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  overflow: hidden;
}
.gis-svg {
  display: block;
  width: 100%;
  height: 350px;
  cursor: grab;
  user-select: none;
}
.gis-svg:active {
  cursor: grabbing;
}
.gis-shape {
  cursor: pointer;
  transition: stroke-width 120ms ease;
}
.gis-shape:hover {
  stroke-width: 3.2;
}
.gis-tooltip {
  position: absolute;
  top: 10px;
  right: 10px;
  max-width: 260px;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-island, var(--bg-surface));
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.22);
  font-size: 11.5px;
  pointer-events: none;
}
.gis-tooltip-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
}
.gis-prop-row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-family: var(--font-mono);
  font-size: 11px;
}
.gis-sql-bar {
  margin: 0 12px 12px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.gis-sql-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.gis-sql-preview {
  margin: 0;
  padding: 6px 8px;
  border-radius: 4px;
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
}
</style>
