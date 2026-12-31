<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';
import {
  executeSql,
  listDatabases,
  type ConnectionProfile,
  type DatabaseMeta,
  type QueryChunk,
} from '../api/ipc';
import { downloadTextFile, getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';
import {
  BI_CHART_PALETTE,
  BI_CHART_TYPE_META,
  computeFunnelStages,
  computeKpiSummary,
  computePieSlices,
  createBiWidget,
  createDefaultBiDashboard,
  extractBiSqlParamKeys,
  formatCompactNumber,
  generateBiDashboardReportHtml,
  loadBiDashboards,
  reorderBiWidgets,
  resolveWidgetAxes,
  saveBiDashboards,
  substituteBiSqlParams,
  toFiniteNumber,
  type BiAutoRefreshSec,
  type BiChartType,
  type BiDashboardConfig,
  type BiWidgetConfig,
  type BiWidgetDataset,
} from '../utils/biDashboardTools';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const dashboards = ref<BiDashboardConfig[]>([]);
const activeDashboardId = ref('');
const datasetsByWidgetId = reactive<Record<string, BiWidgetDataset>>({});
const loadingWidgetIds = reactive<Record<string, boolean>>({});
const refreshingAll = ref(false);

// Rename dashboard inline state
const renamingDashboard = ref(false);
const renameInput = ref('');
const confirmDeleteDash = ref(false);

// Widget editor modal state
const editorOpen = ref(false);
const editingWidgetId = ref<string | null>(null);
const editorDraft = reactive<BiWidgetConfig>(createBiWidget());
const editorTestBusy = ref(false);
const editorColumns = ref<string[]>([]);
const editorError = ref('');

// Auto-refresh timer
let refreshTimer: ReturnType<typeof setInterval> | null = null;

const activeDashboard = computed<BiDashboardConfig | null>(
  () => dashboards.value.find((d) => d.id === activeDashboardId.value) ?? dashboards.value[0] ?? null,
);

const discoveredParamKeys = computed(() => {
  const dash = activeDashboard.value;
  if (!dash) return [];
  const set = new Set<string>();
  for (const w of dash.widgets) {
    for (const k of extractBiSqlParamKeys(w.sql)) set.add(k);
  }
  return Array.from(set);
});

function persistDashboards() {
  if (activeDashboard.value) {
    activeDashboard.value.updatedAt = Date.now();
  }
  saveBiDashboards(dashboards.value);
}

async function fetchDbsForProfile(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile[profileId]?.length) return props.databasesByProfile[profileId];
  if (localDbs[profileId]?.length) return localDbs[profileId];
  try {
    const list = await listDatabases(profileId);
    localDbs[profileId] = list;
    return list;
  } catch {
    localDbs[profileId] = [];
    return [];
  }
}

function getDbsForProfile(profileId: string): DatabaseMeta[] {
  return props.databasesByProfile[profileId]?.length
    ? props.databasesByProfile[profileId]
    : (localDbs[profileId] ?? []);
}

function ensureAtLeastOneDashboard() {
  const loaded = loadBiDashboards();
  if (loaded.length > 0) {
    dashboards.value = loaded;
  } else {
    const defPid = props.initialProfileId || sqlConnections.value[0]?.id || '';
    const defDb = props.initialDbName || getDbsForProfile(defPid)[0]?.name || '';
    dashboards.value = [createDefaultBiDashboard(defPid, defDb)];
    saveBiDashboards(dashboards.value);
  }
  if (!dashboards.value.some((d) => d.id === activeDashboardId.value)) {
    activeDashboardId.value = dashboards.value[0]?.id ?? '';
  }
}

function createNewDashboard() {
  const defPid = props.initialProfileId || sqlConnections.value[0]?.id || '';
  const defDb = props.initialDbName || getDbsForProfile(defPid)[0]?.name || '';
  const created = createDefaultBiDashboard(
    defPid,
    defDb,
    `数据分析看板 #${dashboards.value.length + 1}`,
  );
  dashboards.value = [...dashboards.value, created];
  activeDashboardId.value = created.id;
  persistDashboards();
  emit('notify', `已新建看板「${created.name}」`);
}

function startRenameDashboard() {
  if (!activeDashboard.value) return;
  renameInput.value = activeDashboard.value.name;
  renamingDashboard.value = true;
}

function commitRenameDashboard() {
  if (!activeDashboard.value) return;
  const trimmed = renameInput.value.trim();
  if (trimmed) {
    activeDashboard.value.name = trimmed;
    persistDashboards();
  }
  renamingDashboard.value = false;
}

function deleteCurrentDashboard() {
  if (!activeDashboard.value) return;
  if (dashboards.value.length <= 1) {
    emit('notify', '至少需保留一个分析看板', true);
    confirmDeleteDash.value = false;
    return;
  }
  const removedName = activeDashboard.value.name;
  dashboards.value = dashboards.value.filter((d) => d.id !== activeDashboard.value?.id);
  activeDashboardId.value = dashboards.value[0]?.id ?? '';
  confirmDeleteDash.value = false;
  persistDashboards();
  emit('notify', `已删除看板「${removedName}」`);
}

function syncDiscoveredFilters() {
  const dash = activeDashboard.value;
  if (!dash) return;
  let added = 0;
  for (const key of discoveredParamKeys.value) {
    if (!dash.globalFilters.some((f) => f.key === key)) {
      dash.globalFilters.push({
        id: `gf-${Date.now().toString(36)}-${dash.globalFilters.length}`,
        key,
        label: key,
        value: '',
        valueType: 'string',
      });
      added += 1;
    }
  }
  if (added > 0) persistDashboards();
}

function addGlobalFilter() {
  const dash = activeDashboard.value;
  if (!dash) return;
  dash.globalFilters.push({
    id: `gf-${Date.now().toString(36)}-${dash.globalFilters.length}`,
    key: `param_${dash.globalFilters.length + 1}`,
    label: `参数 ${dash.globalFilters.length + 1}`,
    value: '',
    valueType: 'string',
  });
  persistDashboards();
}

function removeGlobalFilter(idx: number) {
  const dash = activeDashboard.value;
  if (!dash) return;
  dash.globalFilters.splice(idx, 1);
  persistDashboards();
}

function resolveWidgetSql(widget: BiWidgetConfig): string {
  const filters = activeDashboard.value?.globalFilters ?? [];
  return substituteBiSqlParams(widget.sql, filters).sql;
}

async function runSingleQuery(
  profileId: string,
  dbName: string,
  sql: string,
): Promise<BiWidgetDataset> {
  const cols: string[] = [];
  const rows: Record<string, unknown>[] = [];
  const summary = await executeSql(
    profileId,
    dbName || null,
    sql,
    500,
    (chunk: QueryChunk) => {
      if (cols.length === 0 && chunk.columns.length > 0) {
        cols.push(...chunk.columns);
      }
      if (rows.length < 500 && chunk.rows.length > 0) {
        rows.push(...chunk.rows.slice(0, 500 - rows.length));
      }
    },
    undefined,
    30,
    true,
  );
  return {
    columns: cols,
    rows,
    durationMs: summary.durationMs,
    refreshedAt: new Date().toLocaleTimeString(),
  };
}

async function refreshWidget(widget: BiWidgetConfig) {
  const pid = widget.profileId || props.initialProfileId || sqlConnections.value[0]?.id || '';
  if (!pid) {
    datasetsByWidgetId[widget.id] = {
      columns: [],
      rows: [],
      error: '请为该组件选择有效的数据库连接',
    };
    return;
  }
  const resolvedSql = resolveWidgetSql(widget).trim();
  if (!resolvedSql) {
    datasetsByWidgetId[widget.id] = {
      columns: [],
      rows: [],
      error: '查询 SQL 为空',
    };
    return;
  }
  loadingWidgetIds[widget.id] = true;
  try {
    datasetsByWidgetId[widget.id] = await runSingleQuery(pid, widget.dbName, resolvedSql);
  } catch (err) {
    datasetsByWidgetId[widget.id] = {
      columns: [],
      rows: [],
      error: err instanceof Error ? err.message : String(err),
    };
  } finally {
    loadingWidgetIds[widget.id] = false;
  }
}

async function refreshAllWidgets() {
  const dash = activeDashboard.value;
  if (!dash || refreshingAll.value) return;
  refreshingAll.value = true;
  try {
    await Promise.all(dash.widgets.map((w) => refreshWidget(w)));
  } finally {
    refreshingAll.value = false;
  }
}

function moveWidget(idx: number, delta: number) {
  const dash = activeDashboard.value;
  if (!dash) return;
  dash.widgets = reorderBiWidgets(dash.widgets, idx, idx + delta);
  persistDashboards();
}

function deleteWidget(widgetId: string) {
  const dash = activeDashboard.value;
  if (!dash) return;
  dash.widgets = dash.widgets.filter((w) => w.id !== widgetId);
  delete datasetsByWidgetId[widgetId];
  persistDashboards();
}

async function openAddWidgetModal() {
  editingWidgetId.value = null;
  const defPid = props.initialProfileId || sqlConnections.value[0]?.id || '';
  await fetchDbsForProfile(defPid);
  const defDb = props.initialDbName || getDbsForProfile(defPid)[0]?.name || '';
  Object.assign(
    editorDraft,
    createBiWidget({
      title: '新业务指标图表',
      chartType: 'bar',
      profileId: defPid,
      dbName: defDb,
      sql: 'SELECT category, SUM(amount) AS total_amount FROM orders WHERE created_at >= :start_date GROUP BY category LIMIT 20;',
      span: 1,
    }),
  );
  editorColumns.value = [];
  editorError.value = '';
  editorOpen.value = true;
}

async function openEditWidgetModal(widget: BiWidgetConfig) {
  editingWidgetId.value = widget.id;
  await fetchDbsForProfile(widget.profileId);
  Object.assign(editorDraft, {
    ...widget,
    yFields: [...widget.yFields],
  });
  editorColumns.value = datasetsByWidgetId[widget.id]?.columns ?? [];
  editorError.value = '';
  editorOpen.value = true;
}

async function onEditorProfileChange() {
  const dbs = await fetchDbsForProfile(editorDraft.profileId);
  if (!dbs.some((d) => d.name === editorDraft.dbName)) {
    editorDraft.dbName = dbs[0]?.name ?? '';
  }
}

async function testEditorQuery() {
  if (!editorDraft.profileId) {
    editorError.value = '请选择数据库连接';
    return;
  }
  editorTestBusy.value = true;
  editorError.value = '';
  try {
    const resolved = resolveWidgetSql(editorDraft).trim();
    const ds = await runSingleQuery(editorDraft.profileId, editorDraft.dbName, resolved);
    editorColumns.value = ds.columns;
    if (ds.columns.length > 0) {
      if (!editorDraft.xField || !ds.columns.includes(editorDraft.xField)) {
        editorDraft.xField = ds.columns[0];
      }
      if (editorDraft.yFields.length === 0) {
        const autoAxes = resolveWidgetAxes(editorDraft, ds);
        editorDraft.yFields = autoAxes.yFields;
      }
    }
    emit('notify', `试运行成功：返回 ${ds.rows.length} 行，${ds.columns.length} 列`);
  } catch (err) {
    editorError.value = err instanceof Error ? err.message : String(err);
  } finally {
    editorTestBusy.value = false;
  }
}

function toggleEditorYField(col: string) {
  const idx = editorDraft.yFields.indexOf(col);
  if (idx >= 0) {
    editorDraft.yFields.splice(idx, 1);
  } else {
    editorDraft.yFields.push(col);
  }
}

async function saveWidgetDraft() {
  const dash = activeDashboard.value;
  if (!dash) return;
  if (!editorDraft.title.trim()) {
    editorError.value = '请输入组件标题';
    return;
  }
  if (!editorDraft.sql.trim()) {
    editorError.value = '请输入组件查询 SQL';
    return;
  }
  const cloned: BiWidgetConfig = {
    ...editorDraft,
    title: editorDraft.title.trim(),
    yFields: [...editorDraft.yFields],
  };
  if (editingWidgetId.value) {
    const idx = dash.widgets.findIndex((w) => w.id === editingWidgetId.value);
    if (idx >= 0) dash.widgets.splice(idx, 1, cloned);
  } else {
    dash.widgets.push(cloned);
  }
  syncDiscoveredFilters();
  persistDashboards();
  editorOpen.value = false;
  await refreshWidget(cloned);
}

function exportA4HtmlReport(openPrintWindow = false) {
  const dash = activeDashboard.value;
  if (!dash) return;
  const html = generateBiDashboardReportHtml(dash, datasetsByWidgetId);
  if (openPrintWindow) {
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const win = window.open(url, '_blank');
    if (win) {
      win.addEventListener('load', () => {
        win.print();
        setTimeout(() => URL.revokeObjectURL(url), 4000);
      });
    } else {
      URL.revokeObjectURL(url);
      downloadTextFile(`${dash.name}-A4报告.html`, html, 'text/html;charset=utf-8');
    }
    emit('notify', '已生成 A4 打印报告');
    return;
  }
  downloadTextFile(`${dash.name}-A4报告.html`, html, 'text/html;charset=utf-8');
  emit('notify', `已导出 A4 HTML 报告：${dash.name}-A4报告.html`);
}

function chartTypeLabel(t: BiChartType): string {
  return BI_CHART_TYPE_META.find((m) => m.type === t)?.label ?? t;
}

// Native SVG chart geometry helpers for zero-v-html Vue rendering
function getCartesianGeometry(widget: BiWidgetConfig) {
  const ds = datasetsByWidgetId[widget.id];
  const rows = (ds?.rows ?? []).slice(0, 60);
  const { xField, yFields } = resolveWidgetAxes(widget, ds);
  const W = 520;
  const H = 210;
  const padL = 48;
  const padR = widget.chartType === 'dual_axis' ? 48 : 16;
  const padT = 24;
  const padB = 30;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const xLabels = rows.map((r) => String(r[xField] ?? ''));
  const series = yFields.slice(0, 6).map((field, idx) => ({
    field,
    color: BI_CHART_PALETTE[idx % BI_CHART_PALETTE.length],
    values: rows.map((r) => toFiniteNumber(r[field]) ?? 0),
  }));

  const maxLeft =
    series.length === 0
      ? 1
      : widget.chartType === 'bar' && widget.stacked
        ? Math.max(
            1,
            ...rows.map((_, rIdx) => series.reduce((acc, s) => acc + Math.max(0, s.values[rIdx]), 0)),
          )
        : widget.chartType === 'dual_axis'
          ? Math.max(1, ...series[0].values.map((v) => Math.abs(v)))
          : Math.max(1, ...series.flatMap((s) => s.values.map((v) => Math.abs(v))));

  const rightSeries = widget.chartType === 'dual_axis' && series.length >= 2 ? series[1] : null;
  const maxRight = rightSeries ? Math.max(1, ...rightSeries.values.map((v) => Math.abs(v))) : 1;

  const yTicks = [0, 1, 2, 3, 4].map((t) => ({
    y: padT + (plotH * t) / 4,
    leftLabel: formatCompactNumber(maxLeft * (1 - t / 4)),
    rightLabel: rightSeries ? formatCompactNumber(maxRight * (1 - t / 4)) : '',
  }));

  const stepX = rows.length > 0 ? plotW / rows.length : plotW;
  const lineStep = rows.length > 1 ? plotW / (rows.length - 1) : 0;

  const linePaths = series.map((s) => {
    const pts = s.values.map((v, idx) => ({
      x: rows.length === 1 ? padL + plotW / 2 : padL + idx * lineStep,
      y: padT + plotH - (v / maxLeft) * plotH,
      v,
      label: xLabels[idx],
    }));
    return {
      field: s.field,
      color: s.color,
      pointsAttr: pts.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' '),
      pts,
    };
  });

  const barRects: Array<{ x: number; y: number; w: number; h: number; color: string; title: string }> = [];
  if (widget.chartType === 'bar' && series.length > 0) {
    const groupW = Math.max(8, stepX * 0.72);
    if (widget.stacked) {
      for (let rIdx = 0; rIdx < rows.length; rIdx += 1) {
        let accY = padT + plotH;
        const bx = padL + rIdx * stepX + (stepX - groupW) / 2;
        for (const s of series) {
          const v = Math.max(0, s.values[rIdx]);
          const bh = (v / maxLeft) * plotH;
          accY -= bh;
          barRects.push({
            x: bx,
            y: accY,
            w: groupW,
            h: Math.max(1, bh),
            color: s.color,
            title: `${s.field} (${xLabels[rIdx]}): ${v}`,
          });
        }
      }
    } else {
      const barW = Math.max(4, groupW / series.length - 2);
      for (let rIdx = 0; rIdx < rows.length; rIdx += 1) {
        const gx = padL + rIdx * stepX + (stepX - groupW) / 2;
        series.forEach((s, sIdx) => {
          const v = Math.max(0, s.values[rIdx]);
          const bh = (v / maxLeft) * plotH;
          barRects.push({
            x: gx + sIdx * (barW + 2),
            y: padT + plotH - bh,
            w: barW,
            h: Math.max(1, bh),
            color: s.color,
            title: `${s.field} (${xLabels[rIdx]}): ${v}`,
          });
        });
      }
    }
  } else if (widget.chartType === 'dual_axis' && series.length > 0) {
    const barW = Math.max(8, stepX * 0.56);
    series[0].values.forEach((v, rIdx) => {
      const bh = (Math.max(0, v) / maxLeft) * plotH;
      barRects.push({
        x: padL + rIdx * stepX + (stepX - barW) / 2,
        y: padT + plotH - bh,
        w: barW,
        h: Math.max(1, bh),
        color: series[0].color,
        title: `${series[0].field} (${xLabels[rIdx]}): ${v}`,
      });
    });
  }

  const dualLinePts = rightSeries
    ? rightSeries.values.map((v, rIdx) => ({
        x: padL + rIdx * stepX + stepX / 2,
        y: padT + plotH - (v / maxRight) * plotH,
        v,
        label: xLabels[rIdx],
      }))
    : [];

  const labelStep = Math.max(1, Math.ceil(xLabels.length / 7));
  const xTickMarks = xLabels
    .map((lbl, idx) => ({
      show: idx % labelStep === 0 || idx === xLabels.length - 1,
      label: lbl.slice(0, 12),
      x:
        widget.chartType === 'line'
          ? rows.length === 1
            ? padL + plotW / 2
            : padL + idx * lineStep
          : padL + idx * stepX + stepX / 2,
    }))
    .filter((t) => t.show);

  return {
    W,
    H,
    padL,
    padR,
    yTicks,
    series,
    linePaths,
    barRects,
    rightSeries,
    dualLinePts,
    dualLineAttr: dualLinePts.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' '),
    xTickMarks,
    hasData: rows.length > 0 && series.length > 0,
  };
}

function getKpiView(widget: BiWidgetConfig) {
  const ds = datasetsByWidgetId[widget.id];
  const { xField, yFields } = resolveWidgetAxes(widget, ds);
  const kpi = computeKpiSummary(ds?.rows ?? [], yFields[0] ?? '', xField, widget.unit);
  let sparkPoints = '';
  if (kpi.sparklineValues.length >= 2) {
    const minV = Math.min(...kpi.sparklineValues);
    const maxV = Math.max(...kpi.sparklineValues);
    const span = Math.max(1e-6, maxV - minV);
    sparkPoints = kpi.sparklineValues
      .map((v, idx) => {
        const sx = 6 + (idx / (kpi.sparklineValues.length - 1)) * 228;
        const sy = 44 - ((v - minV) / span) * 36;
        return `${sx.toFixed(1)},${sy.toFixed(1)}`;
      })
      .join(' ');
  }
  return { ...kpi, sparkPoints };
}

function getPieView(widget: BiWidgetConfig) {
  const ds = datasetsByWidgetId[widget.id];
  const { xField, yFields } = resolveWidgetAxes(widget, ds);
  return computePieSlices(ds?.rows ?? [], xField, yFields[0] ?? '', 105, 102, 82, 46);
}

function getFunnelView(widget: BiWidgetConfig) {
  const ds = datasetsByWidgetId[widget.id];
  const { xField, yFields } = resolveWidgetAxes(widget, ds);
  return computeFunnelStages(ds?.rows ?? [], xField, yFields[0] ?? '');
}

function setupAutoRefreshTimer() {
  if (refreshTimer) {
    clearInterval(refreshTimer);
    refreshTimer = null;
  }
  const sec = activeDashboard.value?.autoRefreshSec ?? 0;
  if (props.visible && sec > 0) {
    refreshTimer = setInterval(() => {
      void refreshAllWidgets();
    }, sec * 1000);
  }
}

function onAutoRefreshChange(val: number) {
  if (!activeDashboard.value) return;
  activeDashboard.value.autoRefreshSec = (
    val === 30 || val === 60 || val === 300 ? val : 0
  ) as BiAutoRefreshSec;
  persistDashboards();
  setupAutoRefreshTimer();
}

watch(
  () => [props.visible, activeDashboardId.value] as const,
  ([vis]) => {
    if (vis) {
      ensureAtLeastOneDashboard();
      setupAutoRefreshTimer();
    } else if (refreshTimer) {
      clearInterval(refreshTimer);
      refreshTimer = null;
    }
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  if (refreshTimer) {
    clearInterval(refreshTimer);
    refreshTimer = null;
  }
});
</script>

<template>
  <div v-if="visible" class="modal-backdrop bi-backdrop" @click.self="emit('close')">
    <div class="modal-card bi-modal">
      <!-- Top Bar -->
      <div class="modal-header bi-header">
        <div class="bi-header-left">
          <span>可视化 BI 多图表看板</span>
          <template v-if="renamingDashboard">
            <input
              v-model="renameInput"
              class="field bi-sm"
              style="width: 190px"
              @keyup.enter="commitRenameDashboard"
            />
            <button type="button" class="btn btn-sm btn-primary" @click="commitRenameDashboard">
              保存名称
            </button>
            <button type="button" class="btn btn-sm" @click="renamingDashboard = false">取消</button>
          </template>
          <template v-else>
            <select
              v-model="activeDashboardId"
              class="field bi-sm"
              style="width: 200px"
              @change="setupAutoRefreshTimer"
            >
              <option v-for="d in dashboards" :key="d.id" :value="d.id">
                {{ d.name }} ({{ d.widgets.length }})
              </option>
            </select>
            <button type="button" class="btn btn-sm" @click="createNewDashboard">+ 新建看板</button>
            <button type="button" class="btn btn-sm" @click="startRenameDashboard">重命名</button>
            <template v-if="confirmDeleteDash">
              <button type="button" class="btn btn-sm bi-danger-btn" @click="deleteCurrentDashboard">
                确认删除
              </button>
              <button type="button" class="btn btn-sm" @click="confirmDeleteDash = false">取消</button>
            </template>
            <button
              v-else
              type="button"
              class="btn btn-sm"
              :disabled="dashboards.length <= 1"
              @click="confirmDeleteDash = true"
            >
              删除看板
            </button>
          </template>
        </div>

        <div class="bi-header-right">
          <select
            :value="activeDashboard?.autoRefreshSec ?? 0"
            class="field bi-sm"
            style="width: 118px"
            title="自动定时刷新周期"
            @change="onAutoRefreshChange(Number(($event.target as HTMLSelectElement).value))"
          >
            <option :value="0">自动刷新：关</option>
            <option :value="30">每 30 秒</option>
            <option :value="60">每 60 秒</option>
            <option :value="300">每 300 秒</option>
          </select>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="refreshingAll"
            @click="refreshAllWidgets"
          >
            {{ refreshingAll ? '刷新中...' : '全部刷新' }}
          </button>
          <button type="button" class="btn btn-sm" @click="openAddWidgetModal">+ 添加图表</button>
          <button type="button" class="btn btn-sm" @click="exportA4HtmlReport(false)">
            导出 A4 HTML
          </button>
          <button type="button" class="btn btn-sm" @click="exportA4HtmlReport(true)">
            A4 打印报告
          </button>
          <button type="button" class="icon-btn compact" title="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Global Filter Bar (:param / {{param}}) -->
      <div v-if="activeDashboard" class="bi-filter-bar">
        <span class="bi-filter-title">全局参数筛选 (支持 <code>:param</code> 与 <code>&#123;&#123;param&#125;&#125;</code>)：</span>
        <div
          v-for="(flt, idx) in activeDashboard.globalFilters"
          :key="flt.id"
          class="bi-filter-item"
        >
          <input
            v-model="flt.key"
            class="field bi-xs mono"
            style="width: 92px"
            placeholder="参数名"
            @change="persistDashboards"
          />
          <select
            v-model="flt.valueType"
            class="field bi-xs"
            style="width: 66px"
            @change="persistDashboards"
          >
            <option value="string">文本</option>
            <option value="number">数值</option>
            <option value="raw">原样</option>
          </select>
          <input
            v-model="flt.value"
            class="field bi-xs mono"
            style="width: 118px"
            placeholder="参数值"
            @change="persistDashboards"
            @keyup.enter="refreshAllWidgets"
          />
          <button type="button" class="bi-x-btn" title="移除参数" @click="removeGlobalFilter(idx)">
            ×
          </button>
        </div>
        <button type="button" class="btn btn-sm" @click="addGlobalFilter">+ 参数</button>
        <button
          v-if="discoveredParamKeys.length > 0"
          type="button"
          class="btn btn-sm"
          title="从所有图表 SQL 自动扫描参数占位符"
          @click="syncDiscoveredFilters"
        >
          同步 SQL 参数
        </button>
        <button type="button" class="btn btn-sm btn-primary" @click="refreshAllWidgets">
          应用并刷新
        </button>
      </div>

      <!-- Widget Cards Grid -->
      <div v-if="activeDashboard" class="bi-grid-scroll">
        <div v-if="activeDashboard.widgets.length === 0" class="bi-empty-board">
          当前看板暂无图表组件，点击右上角「+ 添加图表」创建 KPI、折线图、柱状图、双轴图、环形图、漏斗图或明细表。
        </div>

        <div v-else class="bi-grid">
          <article
            v-for="(w, idx) in activeDashboard.widgets"
            :key="w.id"
            class="bi-widget-card"
            :class="{ 'span-2': w.span === 2 }"
          >
            <div class="bi-widget-head">
              <div class="bi-widget-title-wrap">
                <strong class="bi-widget-title">{{ w.title }}</strong>
                <span class="bi-type-pill">{{ chartTypeLabel(w.chartType) }}</span>
                <span v-if="datasetsByWidgetId[w.id]?.refreshedAt" class="bi-muted">
                  {{ datasetsByWidgetId[w.id].refreshedAt }} · {{ datasetsByWidgetId[w.id].durationMs ?? 0 }}ms
                </span>
              </div>
              <div class="bi-widget-ops">
                <button
                  type="button"
                  class="bi-op-btn"
                  :disabled="idx === 0"
                  title="前移"
                  @click="moveWidget(idx, -1)"
                >
                  ←
                </button>
                <button
                  type="button"
                  class="bi-op-btn"
                  :disabled="idx === activeDashboard.widgets.length - 1"
                  title="后移"
                  @click="moveWidget(idx, 1)"
                >
                  →
                </button>
                <button
                  type="button"
                  class="bi-op-btn"
                  title="发送 SQL 到编辑器"
                  @click="emit('send-sql-to-editor', resolveWidgetSql(w), w.profileId, w.dbName)"
                >
                  SQL
                </button>
                <button
                  type="button"
                  class="bi-op-btn"
                  :disabled="loadingWidgetIds[w.id]"
                  @click="refreshWidget(w)"
                >
                  {{ loadingWidgetIds[w.id] ? '...' : '刷新' }}
                </button>
                <button type="button" class="bi-op-btn" @click="openEditWidgetModal(w)">编辑</button>
                <button type="button" class="bi-op-btn danger" @click="deleteWidget(w.id)">删除</button>
              </div>
            </div>

            <div class="bi-widget-body">
              <div v-if="loadingWidgetIds[w.id]" class="bi-state-msg">正在执行 SQL 并渲染图表...</div>
              <div v-else-if="datasetsByWidgetId[w.id]?.error" class="bi-err-msg">
                {{ datasetsByWidgetId[w.id].error }}
              </div>
              <div v-else-if="!datasetsByWidgetId[w.id]" class="bi-state-msg">
                点击「刷新」或右上角「全部刷新」加载实时数据
              </div>

              <!-- KPI Card -->
              <div v-else-if="w.chartType === 'kpi'" class="bi-kpi-box">
                <div class="bi-kpi-sub">{{ getKpiView(w).secondaryLabel }}</div>
                <div class="bi-kpi-value">{{ getKpiView(w).formattedValue }}</div>
                <div
                  v-if="getKpiView(w).deltaPct !== null"
                  class="bi-kpi-delta"
                  :class="`trend-${getKpiView(w).trend}`"
                >
                  {{ getKpiView(w).deltaPct! >= 0 ? '▲ +' : '▼ ' }}{{ getKpiView(w).deltaPct!.toFixed(1) }}% 较上一节点
                </div>
                <svg v-if="getKpiView(w).sparkPoints" viewBox="0 0 240 50" class="bi-spark-svg">
                  <polyline
                    fill="none"
                    stroke="var(--accent)"
                    stroke-width="2.2"
                    :points="getKpiView(w).sparkPoints"
                  />
                </svg>
              </div>

              <!-- Pie / Donut -->
              <div v-else-if="w.chartType === 'pie'" class="bi-pie-wrap">
                <svg viewBox="0 0 210 204" class="bi-pie-svg">
                  <path
                    v-for="(s, sIdx) in getPieView(w).slices"
                    :key="sIdx"
                    :d="s.pathD"
                    :fill="s.color"
                    stroke="var(--bg-elevated)"
                    stroke-width="1.5"
                  >
                    <title>{{ s.label }}: {{ s.value }} ({{ s.pct.toFixed(1) }}%)</title>
                  </path>
                  <text x="105" y="96" text-anchor="middle" fill="var(--text-muted)" font-size="10.5">
                    总计
                  </text>
                  <text x="105" y="114" text-anchor="middle" fill="var(--text-primary)" font-size="13.5" font-weight="700">
                    {{ formatCompactNumber(getPieView(w).total) }}
                  </text>
                </svg>
                <div class="bi-pie-legend">
                  <div v-for="(s, sIdx) in getPieView(w).slices" :key="sIdx" class="bi-legend-row">
                    <span class="bi-dot" :style="{ background: s.color }" />
                    <span class="bi-legend-lbl">{{ s.label }}</span>
                    <span class="mono bi-muted">{{ s.pct.toFixed(1) }}%</span>
                  </div>
                </div>
              </div>

              <!-- Funnel -->
              <div v-else-if="w.chartType === 'funnel'" class="bi-funnel-box">
                <div
                  v-for="(st, sIdx) in getFunnelView(w)"
                  :key="sIdx"
                  class="bi-funnel-row"
                >
                  <div
                    class="bi-funnel-bar"
                    :style="{ width: `${Math.round(st.widthRatio * 100)}%`, background: st.color }"
                  >
                    <span>{{ st.label }}</span>
                    <strong class="mono">{{ formatCompactNumber(st.value) }}</strong>
                  </div>
                  <span class="bi-funnel-meta mono">
                    总 {{ st.overallRatePct.toFixed(1) }}% / 步 {{ st.stepRatePct.toFixed(1) }}%
                  </span>
                </div>
              </div>

              <!-- Table -->
              <div v-else-if="w.chartType === 'table'" class="bi-table-scroll">
                <table class="designer-table">
                  <thead>
                    <tr>
                      <th v-for="c in datasetsByWidgetId[w.id].columns.slice(0, 10)" :key="c">
                        {{ c }}
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, rIdx) in datasetsByWidgetId[w.id].rows.slice(0, 40)" :key="rIdx">
                      <td
                        v-for="c in datasetsByWidgetId[w.id].columns.slice(0, 10)"
                        :key="c"
                        class="mono"
                      >
                        {{ r[c] === null || r[c] === undefined ? 'NULL' : String(r[c]) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <!-- Line / Bar / Dual Axis SVG -->
              <div v-else class="bi-svg-wrap">
                <template v-if="getCartesianGeometry(w).hasData">
                  <div class="bi-series-legend">
                    <span
                      v-for="s in getCartesianGeometry(w).series"
                      :key="s.field"
                      class="bi-legend-chip"
                    >
                      <span class="bi-dot" :style="{ background: s.color }" />
                      {{ s.field }}
                    </span>
                  </div>
                  <svg
                    :viewBox="`0 0 ${getCartesianGeometry(w).W} ${getCartesianGeometry(w).H}`"
                    class="bi-cartesian-svg"
                  >
                    <!-- Gridlines & Y Labels -->
                    <g v-for="(tick, tIdx) in getCartesianGeometry(w).yTicks" :key="tIdx">
                      <line
                        :x1="getCartesianGeometry(w).padL"
                        :y1="tick.y"
                        :x2="getCartesianGeometry(w).W - getCartesianGeometry(w).padR"
                        :y2="tick.y"
                        stroke="var(--border-subtle)"
                        stroke-dasharray="3,3"
                      />
                      <text
                        :x="getCartesianGeometry(w).padL - 5"
                        :y="tick.y + 3.5"
                        text-anchor="end"
                        fill="var(--text-muted)"
                        font-size="9.5"
                      >
                        {{ tick.leftLabel }}
                      </text>
                      <text
                        v-if="tick.rightLabel"
                        :x="getCartesianGeometry(w).W - getCartesianGeometry(w).padR + 5"
                        :y="tick.y + 3.5"
                        text-anchor="start"
                        :fill="getCartesianGeometry(w).rightSeries?.color || 'var(--text-muted)'"
                        font-size="9.5"
                      >
                        {{ tick.rightLabel }}
                      </text>
                    </g>

                    <!-- Bars (bar & dual_axis) -->
                    <rect
                      v-for="(b, bIdx) in getCartesianGeometry(w).barRects"
                      :key="`b-${bIdx}`"
                      :x="b.x"
                      :y="b.y"
                      :width="b.w"
                      :height="b.h"
                      :fill="b.color"
                      rx="2"
                      opacity="0.86"
                    >
                      <title>{{ b.title }}</title>
                    </rect>

                    <!-- Multi-series Lines -->
                    <template v-if="w.chartType === 'line'">
                      <g v-for="lp in getCartesianGeometry(w).linePaths" :key="lp.field">
                        <polyline
                          fill="none"
                          :stroke="lp.color"
                          stroke-width="2.2"
                          :points="lp.pointsAttr"
                        />
                        <circle
                          v-for="(pt, pIdx) in lp.pts"
                          :key="pIdx"
                          :cx="pt.x"
                          :cy="pt.y"
                          r="3.2"
                          :fill="lp.color"
                        >
                          <title>{{ lp.field }} ({{ pt.label }}): {{ pt.v }}</title>
                        </circle>
                      </g>
                    </template>

                    <!-- Dual-axis Right Line -->
                    <template v-if="w.chartType === 'dual_axis' && getCartesianGeometry(w).rightSeries">
                      <polyline
                        fill="none"
                        :stroke="getCartesianGeometry(w).rightSeries!.color"
                        stroke-width="2.3"
                        :points="getCartesianGeometry(w).dualLineAttr"
                      />
                      <circle
                        v-for="(pt, pIdx) in getCartesianGeometry(w).dualLinePts"
                        :key="`dl-${pIdx}`"
                        :cx="pt.x"
                        :cy="pt.y"
                        r="3.5"
                        :fill="getCartesianGeometry(w).rightSeries!.color"
                      >
                        <title>{{ getCartesianGeometry(w).rightSeries!.field }} ({{ pt.label }}): {{ pt.v }}</title>
                      </circle>
                    </template>

                    <!-- X Axis Labels -->
                    <text
                      v-for="(xt, xIdx) in getCartesianGeometry(w).xTickMarks"
                      :key="`x-${xIdx}`"
                      :x="xt.x"
                      :y="getCartesianGeometry(w).H - 8"
                      text-anchor="middle"
                      fill="var(--text-muted)"
                      font-size="9.5"
                    >
                      {{ xt.label }}
                    </text>
                  </svg>
                </template>
                <div v-else class="bi-state-msg">暂无可绘制的数值列数据</div>
              </div>
            </div>
          </article>
        </div>
      </div>

      <!-- Widget Editor Sub-Modal -->
      <div v-if="editorOpen" class="modal-backdrop bi-sub-backdrop" @click.self="editorOpen = false">
        <div class="modal-card bi-editor-card">
          <div class="modal-header">
            <span>{{ editingWidgetId ? '编辑看板图表组件' : '新增看板图表组件' }}</span>
            <button type="button" class="icon-btn compact" @click="editorOpen = false">×</button>
          </div>

          <div v-if="editorError" class="status-banner-error" style="margin-bottom: 8px">
            {{ editorError }}
          </div>

          <div class="bi-form-grid">
            <div class="form-field">
              <label>图表标题</label>
              <input v-model="editorDraft.title" class="field" placeholder="例如：每日销售额趋势" />
            </div>
            <div class="form-field">
              <label>图表类型</label>
              <select v-model="editorDraft.chartType" class="field">
                <option v-for="m in BI_CHART_TYPE_META" :key="m.type" :value="m.type">
                  {{ m.label }} — {{ m.desc }}
                </option>
              </select>
            </div>
            <div class="form-field">
              <label>数据源连接</label>
              <select v-model="editorDraft.profileId" class="field" @change="onEditorProfileChange">
                <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                  {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
                </option>
              </select>
            </div>
            <div class="form-field">
              <label>数据库 / Schema</label>
              <select v-model="editorDraft.dbName" class="field">
                <option value="">(默认库)</option>
                <option v-for="d in getDbsForProfile(editorDraft.profileId)" :key="d.name" :value="d.name">
                  {{ d.name }}
                </option>
              </select>
            </div>
          </div>

          <div class="bi-inline-opts">
            <label class="bi-opt-lbl">
              卡片宽度：
              <select v-model.number="editorDraft.span" class="field bi-sm" style="width: 110px">
                <option :value="1">半宽 (1/2)</option>
                <option :value="2">通栏 (2/2)</option>
              </select>
            </label>
            <label v-if="editorDraft.chartType === 'kpi'" class="bi-opt-lbl">
              单位后缀：
              <input v-model="editorDraft.unit" class="field bi-sm" style="width: 85px" placeholder="元 / 单" />
            </label>
            <label v-if="editorDraft.chartType === 'bar'" class="commercial-check">
              <input v-model="editorDraft.stacked" type="checkbox" />
              <span>堆叠模式</span>
            </label>
          </div>

          <div class="form-field" style="margin-top: 8px">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px">
              <label>指标查询 SQL（支持 <code>:param</code> 或 <code>&#123;&#123;param&#125;&#125;</code> 全局参数）</label>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="editorTestBusy"
                @click="testEditorQuery"
              >
                {{ editorTestBusy ? '试运行中...' : '试运行并识别字段' }}
              </button>
            </div>
            <textarea v-model="editorDraft.sql" class="field mono" rows="5" />
          </div>

          <div class="bi-form-grid" style="margin-top: 8px">
            <div class="form-field">
              <label>维度列 / X 轴字段</label>
              <input
                v-model="editorDraft.xField"
                list="bi-editor-cols"
                class="field mono"
                placeholder="留空自动取第 1 列"
              />
              <datalist id="bi-editor-cols">
                <option v-for="c in editorColumns" :key="c" :value="c" />
              </datalist>
            </div>
            <div class="form-field">
              <label>指标列 / Y 轴字段（可多选）</label>
              <div v-if="editorColumns.length > 0" class="bi-y-chips">
                <button
                  v-for="c in editorColumns"
                  :key="c"
                  type="button"
                  class="commercial-chip mono"
                  :class="{ active: editorDraft.yFields.includes(c) }"
                  @click="toggleEditorYField(c)"
                >
                  {{ c }}
                </button>
              </div>
              <input
                v-else
                :value="editorDraft.yFields.join(', ')"
                class="field mono"
                placeholder="逗号分隔，留空自动识别数值列"
                @input="
                  editorDraft.yFields = ($event.target as HTMLInputElement).value
                    .split(/[,，]/)
                    .map((s) => s.trim())
                    .filter(Boolean)
                "
              />
            </div>
          </div>

          <div class="modal-footer" style="margin-top: 12px">
            <button type="button" class="btn btn-sm" @click="editorOpen = false">取消</button>
            <button type="button" class="btn btn-sm btn-primary" @click="saveWidgetDraft">
              保存组件并刷新
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.bi-backdrop {
  z-index: 109;
}

.bi-sub-backdrop {
  z-index: 112;
}

.bi-modal {
  width: min(1240px, 96vw);
  height: min(860px, 92dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.bi-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 10px;
  flex-wrap: wrap;
}

.bi-header-left,
.bi-header-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.bi-header-left > span:first-child {
  font-weight: 600;
  margin-right: 4px;
}

.bi-sm {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
}

.bi-xs {
  height: 24px;
  padding: 1px 6px;
  font-size: 11.5px;
}

.bi-filter-bar {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 8px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
}

.bi-filter-title {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.bi-filter-item {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 6px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.bi-x-btn {
  border: none;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  padding: 0 3px;
}

.bi-x-btn:hover {
  color: var(--prod);
}

.bi-grid-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 14px;
  background: var(--bg-editor);
}

.bi-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.bi-widget-card {
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-elevated);
  display: flex;
  flex-direction: column;
  min-height: 280px;
  overflow: hidden;
}

.bi-widget-card.span-2 {
  grid-column: span 2;
}

.bi-widget-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 11px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.bi-widget-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex-wrap: wrap;
}

.bi-widget-title {
  font-size: 13px;
}

.bi-type-pill {
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 10px;
  background: var(--accent-soft);
  color: var(--accent);
}

.bi-widget-ops {
  display: flex;
  align-items: center;
  gap: 4px;
}

.bi-op-btn {
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  color: var(--text-secondary);
  border-radius: 5px;
  padding: 2px 6px;
  font-size: 11px;
  cursor: pointer;
}

.bi-op-btn:hover:not(:disabled) {
  border-color: var(--accent);
  color: var(--accent);
}

.bi-op-btn.danger:hover {
  border-color: var(--prod);
  color: var(--prod);
}

.bi-widget-body {
  flex: 1;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-height: 220px;
}

.bi-kpi-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 6px 10px;
}

.bi-kpi-sub {
  font-size: 12px;
  color: var(--text-muted);
}

.bi-kpi-value {
  font-size: 36px;
  font-weight: 700;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

.bi-kpi-delta {
  font-size: 12.5px;
  font-weight: 600;
}

.bi-kpi-delta.trend-up {
  color: var(--dev);
}

.bi-kpi-delta.trend-down {
  color: var(--prod);
}

.bi-spark-svg {
  width: 100%;
  max-width: 280px;
  height: 52px;
}

.bi-pie-wrap {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

.bi-pie-svg {
  width: 200px;
  height: 194px;
  flex-shrink: 0;
}

.bi-pie-legend {
  flex: 1;
  min-width: 140px;
  display: flex;
  flex-direction: column;
  gap: 5px;
  max-height: 190px;
  overflow-y: auto;
}

.bi-legend-row {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
}

.bi-legend-lbl {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.bi-dot {
  width: 9px;
  height: 9px;
  border-radius: 2px;
  display: inline-block;
  flex-shrink: 0;
}

.bi-funnel-box {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.bi-funnel-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.bi-funnel-bar {
  height: 28px;
  border-radius: 6px;
  color: #ffffff;
  padding: 0 10px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
  min-width: 120px;
}

.bi-funnel-meta {
  font-size: 11px;
  color: var(--text-muted);
  white-space: nowrap;
}

.bi-table-scroll {
  max-height: 225px;
  overflow: auto;
}

.bi-svg-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.bi-series-legend {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 11px;
}

.bi-legend-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.bi-cartesian-svg {
  width: 100%;
  height: 210px;
}

.bi-editor-card {
  width: min(760px, 94vw);
  max-height: 90dvh;
  overflow-y: auto;
}

.bi-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.bi-inline-opts {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-top: 8px;
  flex-wrap: wrap;
}

.bi-opt-lbl {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}

.bi-y-chips {
  display: flex;
  gap: 5px;
  flex-wrap: wrap;
}

.bi-state-msg,
.bi-empty-board {
  text-align: center;
  padding: 24px;
  font-size: 12px;
  color: var(--text-muted);
}

.bi-err-msg {
  padding: 10px;
  border-radius: 7px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
  line-height: 1.5;
}

.bi-danger-btn {
  color: var(--prod);
  border-color: var(--prod);
}

.bi-muted {
  font-size: 11px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 860px) {
  .bi-grid {
    grid-template-columns: 1fr;
  }
  .bi-widget-card.span-2 {
    grid-column: span 1;
  }
  .bi-form-grid {
    grid-template-columns: 1fr;
  }
}
</style>
