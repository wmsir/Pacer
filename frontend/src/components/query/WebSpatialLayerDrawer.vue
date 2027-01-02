<template>
  <el-drawer
    :model-value="modelValue"
    title="多行 GIS 空间图层画布与空间范围过滤向导"
    size="760px"
    append-to-body
    @update:model-value="handleVisibleChange"
  >
    <div class="spatial-toolbar">
      <div class="panel-btn-group">
        <span class="lbl">空间几何列：</span>
        <el-select v-model="selectedSpatialCol" size="small" style="width: 170px;" placeholder="自动识别空间列">
          <el-option
            v-for="col in candidateColumns"
            :key="col"
            :label="spatialColCounts[col] ? `${col} (${spatialColCounts[col]} 要素)` : col"
            :value="col"
          />
        </el-select>
        <el-tag v-if="projected.srid" size="small" type="primary" effect="plain">SRID: {{ projected.srid }}</el-tag>
        <el-tag size="small" type="success" effect="plain">
          共 {{ activeFeatures.length }} 个要素 · {{ projected.totalVertices }} 顶点
        </el-tag>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" @click="zoomBy(1.25)">放大 +</el-button>
        <el-button size="small" @click="zoomBy(0.8)">缩小 -</el-button>
        <el-button size="small" @click="resetViewport">重置视口</el-button>
        <el-button
          size="small"
          type="success"
          plain
          :disabled="!exportAllowed || activeFeatures.length === 0"
          @click="handleDownloadGeoJson"
        >
          导出 .geojson
        </el-button>
      </div>
    </div>

    <!-- 无空间列时的即时粘贴体验区 -->
    <div v-if="activeFeatures.length === 0" class="manual-spatial-fallback">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="当前结果列未检测到 WKT / Hex WKB / EWKB / GeoJSON 空间几何数据，可在下方粘贴多行空间文本即时渲染图层："
        style="margin-bottom: 8px;"
      />
      <div style="display: flex; gap: 8px; margin-bottom: 8px;">
        <el-button size="small" plain @click="loadDemoSpatialRows">载入多要素 GIS 示例图层</el-button>
      </div>
      <el-input
        v-model="manualWktLines"
        type="textarea"
        :rows="3"
        class="mono-textarea"
        placeholder="每行一条 WKT / EWKT / Hex EWKB / GeoJSON，例如：SRID=4326;POLYGON((116.3 39.8, 116.5 39.8, 116.5 40.0, 116.3 40.0, 116.3 39.8))"
      />
    </div>

    <!-- 交互式 SVG 空间图层画布 -->
    <div
      v-if="activeFeatures.length > 0"
      class="spatial-canvas-stage"
      role="region"
      aria-label="交互式 GIS 空间矢量图层画布"
      tabindex="0"
      @wheel.prevent="handleWheelZoom"
      @mousedown="startPan"
      @mousemove="movePan"
      @mouseup="endPan"
      @mouseleave="endPan"
    >
      <svg
        :viewBox="`0 0 ${CANVAS_W} ${CANVAS_H}`"
        class="spatial-svg"
        role="img"
        aria-label="GIS 空间要素投影视图"
      >
        <!-- 经纬度坐标网格 -->
        <g class="grid-layer">
          <template v-for="(gl, idx) in projected.gridLines" :key="`gl-${idx}`">
            <line
              v-if="gl.axis === 'x'"
              :x1="gl.svgPos"
              :y1="projected.padding"
              :x2="gl.svgPos"
              :y2="CANVAS_H - projected.padding"
              stroke="var(--c-border)"
              stroke-dasharray="3 3"
            />
            <text
              v-if="gl.axis === 'x'"
              :x="gl.svgPos"
              :y="CANVAS_H - 10"
              text-anchor="middle"
              font-size="10"
              fill="var(--c-text-3)"
            >
              {{ gl.label }}
            </text>
            <line
              v-if="gl.axis === 'y'"
              :x1="projected.padding"
              :y1="gl.svgPos"
              :x2="CANVAS_W - projected.padding"
              :y2="gl.svgPos"
              stroke="var(--c-border)"
              stroke-dasharray="3 3"
            />
            <text
              v-if="gl.axis === 'y'"
              :x="6"
              :y="gl.svgPos + 3"
              font-size="10"
              fill="var(--c-text-3)"
            >
              {{ gl.label }}
            </text>
          </template>
        </g>

        <!-- 可缩放平移的矢量要素图层 -->
        <g :transform="`translate(${panX}, ${panY}) scale(${zoomLevel})`" style="transform-origin: 50% 50%;">
          <g
            v-for="item in projected.items"
            :key="item.id"
            class="spatial-feature-group"
            @mouseenter="inspectedItem = item"
            @click.stop="selectFeatureForFilter(item)"
          >
            <path
              v-for="(d, pIdx) in item.svgPaths"
              :key="`${item.id}-p-${pIdx}`"
              :d="d"
              :fill="isPolygonType(item.geometryType) ? item.color : 'none'"
              :fill-opacity="inspectedItem?.id === item.id ? 0.36 : 0.18"
              fill-rule="evenodd"
              :stroke="item.color"
              :stroke-width="inspectedItem?.id === item.id ? 2.8 : 1.8"
            />
            <circle
              v-for="(pt, cIdx) in item.svgPoints"
              :key="`${item.id}-c-${cIdx}`"
              :cx="pt.cx"
              :cy="pt.cy"
              :r="inspectedItem?.id === item.id ? 6.5 : 4.5"
              :fill="item.color"
              stroke="#ffffff"
              stroke-width="1.5"
            />
          </g>
        </g>
      </svg>

      <!-- 悬浮要素属性卡片 -->
      <div v-if="inspectedItem" class="feature-props-card">
        <div class="fp-head">
          <strong>{{ inspectedItem.feature.geometryType }}</strong>
          <el-tag size="small" effect="plain">{{ inspectedItem.feature.format }}</el-tag>
          <span v-if="inspectedItem.feature.srid" class="muted-sub">SRID={{ inspectedItem.feature.srid }}</span>
        </div>
        <div class="fp-bbox">
          边界: [{{ inspectedItem.feature.bbox.minX.toFixed(4) }}, {{ inspectedItem.feature.bbox.minY.toFixed(4) }}] →
          [{{ inspectedItem.feature.bbox.maxX.toFixed(4) }}, {{ inspectedItem.feature.bbox.maxY.toFixed(4) }}]
        </div>
        <div class="fp-kv-list">
          <div v-for="(val, key) in previewFeatureProps(inspectedItem.feature.properties)" :key="String(key)" class="fp-kv">
            <span class="fp-k">{{ key }}:</span>
            <span class="fp-v">{{ val }}</span>
          </div>
        </div>
      </div>
    </div>

    <!-- 边界框空间过滤 SQL 生成器 -->
    <el-card shadow="never" class="spatial-sql-card">
      <template #header>
        <div class="card-head-flex">
          <strong>空间边界框 / 半径过滤 SQL 生成器</strong>
          <div class="panel-btn-group">
            <el-button size="small" plain @click="syncBboxFromViewport">取当前图层全幅边界</el-button>
            <el-button size="small" type="primary" @click="applySpatialFilterToQuery">
              带入查询编辑器执行 →
            </el-button>
          </div>
        </div>
      </template>

      <el-row :gutter="8">
        <el-col :span="8">
          <span class="mini-lbl">空间算子</span>
          <el-select v-model="filterForm.operator" size="small" style="width: 100%;">
            <el-option value="ST_Intersects" label="相交检索 (ST_Intersects)" />
            <el-option value="ST_Within" label="完全包含 (ST_Within)" />
            <el-option value="ST_DWithin" label="球面半径距离 (ST_DWithin)" />
          </el-select>
        </el-col>
        <el-col :span="8">
          <span class="mini-lbl">数据库空间方言</span>
          <el-select v-model="filterForm.dialect" size="small" style="width: 100%;">
            <el-option value="postgres" label="PostGIS / PostgreSQL" />
            <el-option value="mysql" label="MySQL 空间函数" />
          </el-select>
        </el-col>
        <el-col :span="8">
          <span class="mini-lbl">{{ filterForm.operator === 'ST_DWithin' ? '检索半径 (米)' : '坐标系 SRID' }}</span>
          <el-input-number
            v-if="filterForm.operator === 'ST_DWithin'"
            v-model="filterForm.distanceMeters"
            size="small"
            :min="10"
            :max="500000"
            :step="500"
            style="width: 100%;"
          />
          <el-input-number v-else v-model="filterForm.srid" size="small" :min="0" :max="999999" style="width: 100%;" />
        </el-col>
      </el-row>

      <el-row :gutter="8" style="margin-top: 8px;">
        <el-col :span="6">
          <span class="mini-lbl">最小经度 minX</span>
          <el-input-number v-model="filterForm.minX" size="small" :precision="4" :step="0.05" style="width: 100%;" />
        </el-col>
        <el-col :span="6">
          <span class="mini-lbl">最小纬度 minY</span>
          <el-input-number v-model="filterForm.minY" size="small" :precision="4" :step="0.05" style="width: 100%;" />
        </el-col>
        <el-col :span="6">
          <span class="mini-lbl">最大经度 maxX</span>
          <el-input-number v-model="filterForm.maxX" size="small" :precision="4" :step="0.05" style="width: 100%;" />
        </el-col>
        <el-col :span="6">
          <span class="mini-lbl">最大纬度 maxY</span>
          <el-input-number v-model="filterForm.maxY" size="small" :precision="4" :step="0.05" style="width: 100%;" />
        </el-col>
      </el-row>

      <pre class="spatial-sql-preview">{{ generatedSpatialSql }}</pre>
    </el-card>
  </el-drawer>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  buildSpatialFilterSql,
  exportFeaturesToGeoJson,
  parseSpatialFeature,
  projectSpatialLayers,
  type ParsedSpatialFeature,
  type ProjectedSpatialItem,
  type SpatialGeometryType
} from '../../utils/omniFlagshipTools'
import { isHarmonyRuntime, saveFileViaHarmony } from '../../utils/harmony'

const CANVAS_W = 680
const CANVAS_H = 360

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    columns: string[]
    rows: Array<Record<string, any>>
    tableName?: string
    dbType?: string
    exportAllowed?: boolean
  }>(),
  {
    tableName: 'spatial_table',
    dbType: 'postgres',
    exportAllowed: true
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
  (e: 'apply-sql', sql: string): void
}>()

const selectedSpatialCol = ref('')
const manualWktLines = ref('')
const zoomLevel = ref(1)
const panX = ref(0)
const panY = ref(0)
const isDragging = ref(false)
const dragStart = reactive({ x: 0, y: 0, origPanX: 0, origPanY: 0 })
const inspectedItem = ref<ProjectedSpatialItem | null>(null)

const filterForm = reactive({
  operator: 'ST_Intersects' as 'ST_Intersects' | 'ST_Within' | 'ST_DWithin',
  dialect: 'postgres' as 'postgres' | 'mysql',
  srid: 4326,
  distanceMeters: 2000,
  minX: 116.3,
  minY: 39.85,
  maxX: 116.5,
  maxY: 40.0
})

const handleVisibleChange = (v: boolean) => {
  emit('update:modelValue', v)
}

const isPolygonType = (t: SpatialGeometryType) => t === 'Polygon' || t === 'MultiPolygon'

const candidateColumns = computed(() => (props.columns.length > 0 ? props.columns : ['geom']))

const spatialColCounts = computed<Record<string, number>>(() => {
  const counts: Record<string, number> = {}
  const sampleLimit = Math.min(props.rows.length, 200)
  for (const col of props.columns) {
    let hits = 0
    for (let i = 0; i < sampleLimit; i += 1) {
      if (parseSpatialFeature(props.rows[i]?.[col])) hits += 1
    }
    if (hits > 0) counts[col] = hits
  }
  return counts
})

watch(
  () => [props.modelValue, props.columns, props.rows.length, props.dbType],
  () => {
    if (!props.modelValue) return
    filterForm.dialect = String(props.dbType || '').toLowerCase().includes('mysql') ? 'mysql' : 'postgres'
    const hitCols = Object.keys(spatialColCounts.value)
    if (hitCols.length > 0 && (!selectedSpatialCol.value || !spatialColCounts.value[selectedSpatialCol.value])) {
      selectedSpatialCol.value = hitCols[0]
    } else if (!selectedSpatialCol.value && props.columns.length > 0) {
      selectedSpatialCol.value = props.columns[0]
    }
  },
  { immediate: true }
)

const activeFeatures = computed<ParsedSpatialFeature[]>(() => {
  const out: ParsedSpatialFeature[] = []
  const col = selectedSpatialCol.value
  if (col && props.rows.length > 0) {
    const cap = Math.min(props.rows.length, 500)
    for (let i = 0; i < cap; i += 1) {
      const row = props.rows[i]
      if (!row) continue
      const propsCopy: Record<string, unknown> = {}
      for (const k of props.columns) {
        if (k !== col) propsCopy[k] = row[k]
      }
      const parsed = parseSpatialFeature(row[col], { rowIndex: i, properties: propsCopy })
      if (parsed) out.push(parsed)
    }
  }
  if (out.length === 0 && manualWktLines.value.trim()) {
    const lines = manualWktLines.value.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)
    lines.forEach((line, idx) => {
      const parsed = parseSpatialFeature(line, { rowIndex: idx, properties: { row_no: idx + 1 } })
      if (parsed) out.push(parsed)
    })
  }
  return out
})

const projected = computed(() =>
  projectSpatialLayers(activeFeatures.value, { width: CANVAS_W, height: CANVAS_H, padding: 38, gridDivisions: 4 })
)

const syncBboxFromViewport = () => {
  if (projected.value.featureCount === 0) return
  filterForm.minX = Number(projected.value.bbox.minX.toFixed(5))
  filterForm.minY = Number(projected.value.bbox.minY.toFixed(5))
  filterForm.maxX = Number(projected.value.bbox.maxX.toFixed(5))
  filterForm.maxY = Number(projected.value.bbox.maxY.toFixed(5))
  if (projected.value.srid) filterForm.srid = projected.value.srid
}

watch(
  () => projected.value.featureCount,
  (cnt) => {
    if (cnt > 0) {
      inspectedItem.value = projected.value.items[0] || null
      syncBboxFromViewport()
    }
  },
  { immediate: true }
)

const selectFeatureForFilter = (item: ProjectedSpatialItem) => {
  inspectedItem.value = item
  filterForm.minX = Number(item.feature.bbox.minX.toFixed(5))
  filterForm.minY = Number(item.feature.bbox.minY.toFixed(5))
  filterForm.maxX = Number(item.feature.bbox.maxX.toFixed(5))
  filterForm.maxY = Number(item.feature.bbox.maxY.toFixed(5))
}

const previewFeatureProps = (raw: Record<string, unknown>) => {
  const entries = Object.entries(raw || {}).slice(0, 6)
  const out: Record<string, string> = {}
  for (const [k, v] of entries) {
    const s = v === null || v === undefined ? 'NULL' : String(v)
    out[k] = s.length > 36 ? `${s.slice(0, 35)}…` : s
  }
  return out
}

const zoomBy = (factor: number) => {
  zoomLevel.value = Number(Math.max(0.4, Math.min(8, zoomLevel.value * factor)).toFixed(2))
}

const resetViewport = () => {
  zoomLevel.value = 1
  panX.value = 0
  panY.value = 0
}

const handleWheelZoom = (e: WheelEvent) => {
  zoomBy(e.deltaY < 0 ? 1.15 : 0.87)
}

const startPan = (e: MouseEvent) => {
  isDragging.value = true
  dragStart.x = e.clientX
  dragStart.y = e.clientY
  dragStart.origPanX = panX.value
  dragStart.origPanY = panY.value
}

const movePan = (e: MouseEvent) => {
  if (!isDragging.value) return
  panX.value = dragStart.origPanX + (e.clientX - dragStart.x)
  panY.value = dragStart.origPanY + (e.clientY - dragStart.y)
}

const endPan = () => {
  isDragging.value = false
}

const loadDemoSpatialRows = () => {
  manualWktLines.value = [
    'SRID=4326;POLYGON((116.32 39.88, 116.46 39.88, 116.46 39.98, 116.32 39.98, 116.32 39.88))',
    'SRID=4326;LINESTRING(116.30 39.86, 116.39 39.93, 116.49 39.99)',
    'SRID=4326;POINT(116.397 39.908)',
    '{"type":"Feature","properties":{"zone":"核心配送圈"},"geometry":{"type":"Point","coordinates":[116.435,39.942]}}'
  ].join('\n')
}

const generatedSpatialSql = computed(() =>
  buildSpatialFilterSql({
    column: selectedSpatialCol.value || 'geom',
    tableName: props.tableName || 'spatial_table',
    operator: filterForm.operator,
    bbox: {
      minX: filterForm.minX,
      minY: filterForm.minY,
      maxX: filterForm.maxX,
      maxY: filterForm.maxY
    },
    distanceMeters: filterForm.distanceMeters,
    srid: filterForm.srid,
    dialect: filterForm.dialect,
    limit: 100
  })
)

const applySpatialFilterToQuery = () => {
  emit('apply-sql', generatedSpatialSql.value)
  emit('update:modelValue', false)
}

const handleDownloadGeoJson = async () => {
  if (!props.exportAllowed || activeFeatures.value.length === 0) return
  const geojson = exportFeaturesToGeoJson(activeFeatures.value, true)
  const filename = `${props.tableName || 'spatial_layer'}_${Date.now()}.geojson`
  if (isHarmonyRuntime()) {
    await saveFileViaHarmony(filename, geojson, 'application/geo+json;charset=utf-8;')
    ElMessage.success('GeoJSON 图层已保存')
    return
  }
  const blob = new Blob([geojson], { type: 'application/geo+json;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success('已导出标准 .geojson 空间图层文件')
}
</script>

<style scoped>
.spatial-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.lbl {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-text-2);
}

.manual-spatial-fallback {
  margin-bottom: 12px;
}

.spatial-canvas-stage {
  position: relative;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
  overflow: clip;
  cursor: grab;
  margin-bottom: 12px;
}

.spatial-canvas-stage:active {
  cursor: grabbing;
}

.spatial-svg {
  display: block;
  width: 100%;
  height: 360px;
  user-select: none;
}

.spatial-feature-group {
  cursor: pointer;
}

.feature-props-card {
  position: absolute;
  top: 10px;
  right: 10px;
  width: 245px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  box-shadow: var(--shadow-sm);
  font-size: 11.5px;
  pointer-events: none;
}

.fp-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
}

.fp-bbox {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 10.5px;
  color: var(--c-text-3);
  margin-bottom: 6px;
}

.fp-kv {
  display: flex;
  justify-content: space-between;
  gap: 6px;
  line-height: 1.45;
}

.fp-k {
  color: var(--c-text-3);
}

.fp-v {
  font-weight: 600;
  color: var(--c-text);
}

.spatial-sql-card {
  border-radius: 8px;
}

.card-head-flex {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.mini-lbl {
  display: block;
  font-size: 11.5px;
  color: var(--c-text-3);
  margin-bottom: 3px;
}

.spatial-sql-preview {
  margin: 10px 0 0;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
}

.mono-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.muted-sub {
  color: var(--c-text-3);
}
</style>
