<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  isNativeRuntime,
  listDatabases,
  notebookExecutePipeline,
  type ConnectionProfile,
  type DatabaseMeta,
  type NotebookCellRunResultDto,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey } from '../utils/sqlTools';
import {
  buildNotebookPipelineSpecs,
  buildNotebookSvgChart,
  createDefaultSqlNotebook,
  exportNotebookToStandaloneHtml,
  extractNotebookCellReferences,
  normalizeCellAlias,
  parsePacerNotebook,
  renderSimpleMarkdownToSafeHtml,
  serializePacerNotebook,
  type NotebookChartType,
  type SqlNotebookCell,
  type SqlNotebookDoc,
} from '../utils/sqlNotebookTools';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialSql?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'open-sql-in-console', payload: { sql: string; profileId: string; dbName: string }): void;
  (
    e: 'open-virtual-result-tab',
    payload: { title: string; columns: string[]; rows: Record<string, unknown>[]; format: string },
  ): void;
}>();

const notebook = ref<SqlNotebookDoc>(createDefaultSqlNotebook());
const runResults = ref<Record<string, NotebookCellRunResultDto>>({});
const markdownPreviewMap = ref<Record<string, boolean>>({});
const localDbsByProfile = ref<Record<string, DatabaseMeta[]>>({});
const runningPipeline = ref(false);
const runningCellId = ref<string | null>(null);
const rowLimitPerCell = ref(500);
const lastSummary = ref('');
const errorBanner = ref('');
const importInputRef = ref<HTMLInputElement | null>(null);

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const defaultProfileId = computed(
  () => props.initialProfileId || sqlConnections.value[0]?.id || '',
);

function databasesForProfile(profileId: string): DatabaseMeta[] {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) return props.databasesByProfile[profileId];
  return localDbsByProfile.value[profileId] ?? [];
}

async function ensureDbsLoaded(profileId: string) {
  if (!profileId) return;
  if (databasesForProfile(profileId).length > 0) return;
  try {
    const dbs = await listDatabases(profileId);
    localDbsByProfile.value = { ...localDbsByProfile.value, [profileId]: dbs };
  } catch {
    // Non-fatal in preview mode
  }
}

function upstreamAliasesBefore(cellIndex: number): string[] {
  const out: string[] = [];
  for (let i = 0; i < cellIndex; i += 1) {
    const c = notebook.value.cells[i];
    if (c && c.kind === 'sql') out.push(c.alias);
  }
  return out;
}

function cellReferences(cell: SqlNotebookCell, idx: number): string[] {
  if (cell.kind !== 'sql') return [];
  return extractNotebookCellReferences(cell.content, upstreamAliasesBefore(idx));
}

function activeDataForCell(cell: SqlNotebookCell): {
  columns: string[];
  rows: Record<string, unknown>[];
  fromSnapshot: boolean;
} {
  const live = runResults.value[cell.id];
  if (live && live.columns.length > 0) {
    return { columns: live.columns, rows: live.rows, fromSnapshot: false };
  }
  if (cell.pinnedSnapshot && cell.pinnedSnapshot.columns.length > 0) {
    return {
      columns: cell.pinnedSnapshot.columns,
      rows: cell.pinnedSnapshot.rows,
      fromSnapshot: true,
    };
  }
  return { columns: [], rows: [], fromSnapshot: false };
}

function chartSvgForCell(cell: SqlNotebookCell): string {
  const data = activeDataForCell(cell);
  if (cell.chart.type === 'none' || data.columns.length === 0) return '';
  return buildNotebookSvgChart(data.columns, data.rows, cell.chart).svg;
}

function addCell(kind: 'markdown' | 'sql', insertAfterIdx?: number) {
  const sqlCount = notebook.value.cells.filter((c) => c.kind === 'sql').length;
  const newCell: SqlNotebookCell =
    kind === 'markdown'
      ? {
          id: `cell-md-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 5)}`,
          kind: 'markdown',
          alias: `note_${notebook.value.cells.length + 1}`,
          title: '分析说明段落',
          profileId: '',
          dbName: '',
          content: '### 阶段性结论\n\n在此记录本步查询的业务口径与结论。',
          useAnalyticalChain: false,
          chart: { type: 'none', labelColumn: '', valueColumn: '' },
        }
      : {
          id: `cell-sql-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 5)}`,
          kind: 'sql',
          alias: `cell_${sqlCount + 1}`,
          title: `SQL 分析单元 #${sqlCount + 1}`,
          profileId: defaultProfileId.value,
          dbName: props.initialDbName || '',
          content:
            sqlCount > 0
              ? `SELECT * FROM $cell_${sqlCount} LIMIT 100;`
              : 'SELECT 1 AS sample_metric;',
          useAnalyticalChain: sqlCount > 0,
          chart: { type: 'none', labelColumn: '', valueColumn: '' },
        };

  const next = [...notebook.value.cells];
  if (typeof insertAfterIdx === 'number' && insertAfterIdx >= 0 && insertAfterIdx < next.length) {
    next.splice(insertAfterIdx + 1, 0, newCell);
  } else {
    next.push(newCell);
  }
  notebook.value.cells = next;
}

function removeCell(idx: number) {
  if (notebook.value.cells.length <= 1) {
    emit('notify', '笔记本至少保留 1 个单元', true);
    return;
  }
  const removed = notebook.value.cells[idx];
  notebook.value.cells = notebook.value.cells.filter((_, i) => i !== idx);
  if (removed) {
    const copy = { ...runResults.value };
    delete copy[removed.id];
    runResults.value = copy;
  }
}

function moveCell(idx: number, delta: -1 | 1) {
  const target = idx + delta;
  if (target < 0 || target >= notebook.value.cells.length) return;
  const arr = [...notebook.value.cells];
  const [item] = arr.splice(idx, 1);
  arr.splice(target, 0, item);
  notebook.value.cells = arr;
}

function toggleMarkdownPreview(cellId: string) {
  markdownPreviewMap.value = {
    ...markdownPreviewMap.value,
    [cellId]: !markdownPreviewMap.value[cellId],
  };
}

function setCellChartType(cell: SqlNotebookCell, chartType: NotebookChartType) {
  cell.chart.type = chartType;
  const data = activeDataForCell(cell);
  if (chartType !== 'none' && data.columns.length > 0) {
    if (!cell.chart.labelColumn) cell.chart.labelColumn = data.columns[0] ?? '';
    if (!cell.chart.valueColumn) {
      cell.chart.valueColumn = data.columns[1] ?? data.columns[0] ?? '';
    }
  }
}

function onCellProfileChange(cell: SqlNotebookCell) {
  void ensureDbsLoaded(cell.profileId);
}

function pinCellSnapshot(cell: SqlNotebookCell) {
  const live = runResults.value[cell.id];
  if (!live || live.columns.length === 0) {
    emit('notify', '请先运行该 SQL 单元获得结果后再钉住快照', true);
    return;
  }
  cell.pinnedSnapshot = {
    capturedAt: new Date().toLocaleTimeString(),
    columns: [...live.columns],
    rows: live.rows.slice(0, 200).map((r) => ({ ...r })),
    rowCount: live.rowCount,
    durationMs: live.durationMs,
    engineUsed: live.engineUsed,
  };
  emit('notify', `已钉住 $${cell.alias} 数据快照（${cell.pinnedSnapshot.rows.length} 行）`);
}

function clearCellSnapshot(cell: SqlNotebookCell) {
  cell.pinnedSnapshot = null;
  emit('notify', `已取消 $${cell.alias} 的钉住快照`);
}

function normalizeAliasInput(cell: SqlNotebookCell, idx: number) {
  cell.alias = normalizeCellAlias(cell.alias, idx);
}

async function runPipelineCells(targetCellId?: string) {
  errorBanner.value = '';
  const allCells = notebook.value.cells;
  const endIdx = targetCellId
    ? allCells.findIndex((c) => c.id === targetCellId)
    : allCells.length - 1;
  const slice = endIdx >= 0 ? allCells.slice(0, endIdx + 1) : allCells;
  const specs = buildNotebookPipelineSpecs(
    slice,
    defaultProfileId.value,
    props.initialDbName || '',
  );
  if (specs.length === 0) {
    errorBanner.value = '没有可执行的 SQL 单元，请先添加并编写 SQL 语句。';
    return;
  }

  runningPipeline.value = true;
  runningCellId.value = targetCellId ?? null;
  try {
    if (!isNativeRuntime()) {
      errorBanner.value = '当前处于纯浏览器视图，请运行桌面端以执行跨数据源 SQL 链式管道。';
      return;
    }
    const res = await notebookExecutePipeline({
      cells: specs,
      rowLimitPerCell: Math.max(10, Math.min(10000, Math.floor(rowLimitPerCell.value || 500))),
    });
    const nextMap = { ...runResults.value };
    for (const item of res.results) {
      nextMap[item.cellId] = item;
    }
    runResults.value = nextMap;
    lastSummary.value = `${res.summary}（总耗时 ${res.totalDurationMs} ms）`;
    const errCount = res.results.filter((r) => Boolean(r.error)).length;
    emit(
      'notify',
      errCount === 0
        ? `SQL 笔记本执行完成：${res.results.length} 个单元（${res.totalDurationMs} ms）`
        : `SQL 笔记本执行完毕，其中 ${errCount} 个单元存在错误`,
      errCount > 0,
    );
  } catch (err) {
    errorBanner.value = `执行 SQL 笔记本管道失败：${String(err)}`;
  } finally {
    runningPipeline.value = false;
    runningCellId.value = null;
  }
}

function downloadFile(filename: string, content: string, mime: string) {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}

function exportPacerNotebookFile() {
  const json = serializePacerNotebook(notebook.value);
  const safeName = (notebook.value.title || 'pacer_notebook').replace(/[^\w\-\u4e00-\u9fa5]/g, '_');
  downloadFile(`${safeName}.pacer-nb.json`, json, 'application/json;charset=utf-8');
  emit('notify', `已导出笔记本文件：${safeName}.pacer-nb.json`);
}

function exportStandaloneHtmlReport() {
  const html = exportNotebookToStandaloneHtml(notebook.value, runResults.value);
  const safeName = (notebook.value.title || 'pacer_report').replace(/[^\w\-\u4e00-\u9fa5]/g, '_');
  downloadFile(`${safeName}.html`, html, 'text/html;charset=utf-8');
  emit('notify', `已导出独立 HTML 分析报告：${safeName}.html`);
}

function triggerImportNotebook() {
  importInputRef.value?.click();
}

async function handleImportNotebookSelected(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  try {
    const raw = await file.text();
    const doc = parsePacerNotebook(raw);
    notebook.value = doc;
    runResults.value = {};
    errorBanner.value = '';
    lastSummary.value = `已导入笔记本「${doc.title}」（${doc.cells.length} 个单元）`;
    emit('notify', lastSummary.value);
  } catch (err) {
    errorBanner.value = `导入 .pacer-nb.json 失败：${String(err)}`;
  }
}

function resetStarterNotebook() {
  notebook.value = createDefaultSqlNotebook(defaultProfileId.value, props.initialDbName || '');
  runResults.value = {};
  errorBanner.value = '';
  lastSummary.value = '已重置为示例交互式多库分析笔记本';
}

function sendCellToConsole(cell: SqlNotebookCell) {
  emit('open-sql-in-console', {
    sql: cell.content,
    profileId: cell.profileId || defaultProfileId.value,
    dbName: cell.dbName || props.initialDbName || '',
  });
}

function openCellResultInGrid(cell: SqlNotebookCell) {
  const data = activeDataForCell(cell);
  if (data.columns.length === 0) return;
  emit('open-virtual-result-tab', {
    title: `Notebook · $${cell.alias}`,
    columns: data.columns,
    rows: data.rows,
    format: 'notebook',
  });
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    errorBanner.value = '';
    if (defaultProfileId.value) {
      void ensureDbsLoaded(defaultProfileId.value);
      for (const c of notebook.value.cells) {
        if (c.kind === 'sql' && !c.profileId) {
          c.profileId = defaultProfileId.value;
          c.dbName = props.initialDbName || c.dbName;
        }
      }
    }
    if (props.initialSql && props.initialSql.trim()) {
      const firstSql = notebook.value.cells.find((c) => c.kind === 'sql');
      if (firstSql && firstSql.content.includes("UNION ALL SELECT '华南'")) {
        firstSql.content = props.initialSql.trim();
      }
    }
  },
  { immediate: true },
);
</script>

<template>
  <div
    v-if="visible"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop nb-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div
      :class="docked ? 'studio-docked-card nb-modal' : 'modal-card nb-modal'"
      :role="docked ? 'region' : 'dialog'"
      :aria-modal="docked ? undefined : 'true'"
      aria-label="交互式 SQL 笔记本"
    >
      <!-- Header -->
      <div class="modal-header nb-header">
        <div class="nb-header-left">
          <span class="pill pill-accent">SQL Notebook</span>
          <input
            v-model="notebook.title"
            class="field nb-title-input"
            placeholder="笔记本标题..."
            aria-label="笔记本标题"
          />
          <span class="nb-muted">{{ notebook.cells.length }} 个单元</span>
        </div>

        <div class="nb-header-actions">
          <input
            ref="importInputRef"
            type="file"
            accept=".json,.pacer-nb.json"
            style="display: none"
            @change="handleImportNotebookSelected"
          />
          <label class="nb-limit-box" title="每个 SQL 单元最大拉取行数">
            <span>上限</span>
            <input
              v-model.number="rowLimitPerCell"
              type="number"
              min="10"
              max="10000"
              class="field nb-xs"
              style="width: 68px"
            />
          </label>
          <button type="button" class="btn btn-sm" @click="addCell('markdown')">+ Markdown</button>
          <button type="button" class="btn btn-sm" @click="addCell('sql')">+ SQL 单元</button>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="runningPipeline"
            @click="runPipelineCells()"
          >
            {{ runningPipeline ? '管道执行中...' : '▶ 全部顺序运行' }}
          </button>
          <button type="button" class="btn btn-sm" @click="triggerImportNotebook">导入 .pacer-nb.json</button>
          <button type="button" class="btn btn-sm" @click="exportPacerNotebookFile">导出 .pacer-nb.json</button>
          <button type="button" class="btn btn-sm" @click="exportStandaloneHtmlReport">导出 HTML 报告</button>
          <button type="button" class="btn btn-sm" @click="resetStarterNotebook">示例模板</button>
          <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <!-- Description & Summary Strip -->
      <div class="nb-subbar">
        <input
          v-model="notebook.description"
          class="field nb-desc-input"
          placeholder="填写分析背景说明（将写入导出的 HTML 报告顶部）..."
        />
        <span v-if="lastSummary" class="pill pill-dev">{{ lastSummary }}</span>
      </div>

      <div v-if="errorBanner" class="status-banner-error" style="margin: 8px 14px 0">
        {{ errorBanner }}
      </div>

      <!-- Notebook Cells Canvas -->
      <div class="nb-body">
        <article
          v-for="(cell, idx) in notebook.cells"
          :key="cell.id"
          class="nb-cell-card"
          :class="[`kind-${cell.kind}`]"
        >
          <div class="nb-cell-header">
            <div class="nb-cell-head-left">
              <span class="nb-cell-index">#{{ idx + 1 }}</span>
              <span class="nb-kind-tag" :class="cell.kind">
                {{ cell.kind === 'markdown' ? 'Markdown' : 'SQL' }}
              </span>
              <template v-if="cell.kind === 'sql'">
                <span class="nb-alias-wrap" title="下游单元可通过 $别名 或表名引用本单元结果集">
                  <span>$</span>
                  <input
                    v-model="cell.alias"
                    class="nb-alias-input mono"
                    @blur="normalizeAliasInput(cell, idx)"
                  />
                </span>
              </template>
              <input v-model="cell.title" class="nb-cell-title-input" placeholder="单元标题" />
              <span
                v-for="refName in cellReferences(cell, idx)"
                :key="refName"
                class="pill pill-accent"
                title="自动检测到上游结果集链式引用，将启用跨源分析管道"
              >
                链接 ← ${{ refName }}
              </span>
              <span v-if="cell.pinnedSnapshot" class="pill pill-test">
                已钉住快照 · {{ cell.pinnedSnapshot.rowCount }} 行
              </span>
            </div>

            <div class="nb-cell-head-right">
              <template v-if="cell.kind === 'sql'">
                <select
                  v-model="cell.profileId"
                  class="field nb-xs"
                  style="max-width: 170px"
                  @change="onCellProfileChange(cell)"
                >
                  <option value="">默认数据源</option>
                  <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                    {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
                  </option>
                </select>
                <select v-model="cell.dbName" class="field nb-xs" style="max-width: 130px">
                  <option value="">默认库</option>
                  <option v-for="d in databasesForProfile(cell.profileId)" :key="d.name" :value="d.name">
                    {{ d.name }}
                  </option>
                </select>
                <label class="nb-chain-check" title="启用本地分析引擎支持 $cell_1 / cell_1 跨库结果集关联查询">
                  <input v-model="cell.useAnalyticalChain" type="checkbox" />
                  <span>链式引擎</span>
                </label>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="runningPipeline"
                  @click="runPipelineCells(cell.id)"
                >
                  {{ runningCellId === cell.id ? '运行中...' : '▶ 运行至此' }}
                </button>
              </template>
              <button
                v-else
                type="button"
                class="btn btn-sm"
                @click="toggleMarkdownPreview(cell.id)"
              >
                {{ markdownPreviewMap[cell.id] ? '编辑源码' : '预览渲染' }}
              </button>
              <button type="button" class="btn btn-sm" :disabled="idx === 0" title="上移" @click="moveCell(idx, -1)">
                ↑
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="idx === notebook.cells.length - 1"
                title="下移"
                @click="moveCell(idx, 1)"
              >
                ↓
              </button>
              <button type="button" class="btn btn-sm" title="在下方插入 SQL 单元" @click="addCell('sql', idx)">
                +SQL
              </button>
              <button type="button" class="btn btn-sm" title="删除单元" @click="removeCell(idx)">×</button>
            </div>
          </div>

          <!-- Markdown Cell Body -->
          <div v-if="cell.kind === 'markdown'" class="nb-cell-body">
            <div
              v-if="markdownPreviewMap[cell.id]"
              class="nb-md-preview"
              v-html="renderSimpleMarkdownToSafeHtml(cell.content)"
            />
            <textarea
              v-else
              v-model="cell.content"
              class="field nb-textarea"
              rows="4"
              placeholder="输入 Markdown 叙述、指标口径或分析结论..."
            />
          </div>

          <!-- SQL Cell Body + Output + Inline Chart -->
          <div v-else class="nb-cell-body">
            <textarea
              v-model="cell.content"
              class="field nb-textarea mono"
              rows="4"
              placeholder="编写 SQL，支持直接 SELECT ... FROM $cell_1 串联上游单元结果集..."
            />

            <div class="nb-cell-toolbar">
              <div class="nb-cell-tool-left">
                <span class="nb-muted">图表:</span>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: cell.chart.type === 'none' }"
                  @click="setCellChartType(cell, 'none')"
                >
                  表格
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: cell.chart.type === 'bar' }"
                  @click="setCellChartType(cell, 'bar')"
                >
                  柱状图
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: cell.chart.type === 'line' }"
                  @click="setCellChartType(cell, 'line')"
                >
                  折线图
                </button>
                <button
                  type="button"
                  class="commercial-chip"
                  :class="{ active: cell.chart.type === 'pie' }"
                  @click="setCellChartType(cell, 'pie')"
                >
                  饼图
                </button>

                <template v-if="cell.chart.type !== 'none' && activeDataForCell(cell).columns.length > 0">
                  <select v-model="cell.chart.labelColumn" class="field nb-xs">
                    <option v-for="col in activeDataForCell(cell).columns" :key="`lbl-${col}`" :value="col">
                      维度: {{ col }}
                    </option>
                  </select>
                  <select v-model="cell.chart.valueColumn" class="field nb-xs">
                    <option v-for="col in activeDataForCell(cell).columns" :key="`val-${col}`" :value="col">
                      指标: {{ col }}
                    </option>
                  </select>
                </template>
              </div>

              <div class="nb-cell-tool-right">
                <span v-if="runResults[cell.id]" class="nb-muted mono">
                  {{ runResults[cell.id].rowCount }} 行 · {{ runResults[cell.id].durationMs }} ms ·
                  {{ runResults[cell.id].engineUsed }}
                </span>
                <button type="button" class="btn btn-sm" @click="sendCellToConsole(cell)">发往编辑器</button>
                <button
                  v-if="activeDataForCell(cell).columns.length > 0"
                  type="button"
                  class="btn btn-sm"
                  @click="openCellResultInGrid(cell)"
                >
                  在网格打开
                </button>
                <button
                  v-if="runResults[cell.id] && !runResults[cell.id].error"
                  type="button"
                  class="btn btn-sm"
                  @click="pinCellSnapshot(cell)"
                >
                  钉住数据快照
                </button>
                <button
                  v-if="cell.pinnedSnapshot"
                  type="button"
                  class="btn btn-sm"
                  @click="clearCellSnapshot(cell)"
                >
                  清除快照
                </button>
              </div>
            </div>

            <div v-if="runResults[cell.id]?.error" class="status-banner-error" style="margin-top: 6px">
              {{ runResults[cell.id].error }}
            </div>

            <!-- Inline SVG Chart -->
            <div v-if="chartSvgForCell(cell)" class="nb-chart-stage" v-html="chartSvgForCell(cell)" />

            <!-- Output Data Table (Live or Pinned Snapshot) -->
            <div v-if="activeDataForCell(cell).columns.length > 0" class="nb-result-table-wrap">
              <div v-if="activeDataForCell(cell).fromSnapshot" class="nb-snap-banner">
                当前展示已钉住的数据快照（捕获于 {{ cell.pinnedSnapshot?.capturedAt }}）
              </div>
              <table class="designer-table nb-table">
                <thead>
                  <tr>
                    <th style="width: 42px">#</th>
                    <th v-for="col in activeDataForCell(cell).columns" :key="`th-${cell.id}-${col}`">
                      {{ col }}
                    </th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="(row, rIdx) in activeDataForCell(cell).rows.slice(0, 50)"
                    :key="`tr-${cell.id}-${rIdx}`"
                  >
                    <td class="mono nb-muted">{{ rIdx + 1 }}</td>
                    <td
                      v-for="col in activeDataForCell(cell).columns"
                      :key="`td-${cell.id}-${rIdx}-${col}`"
                      class="mono"
                    >
                      <span v-if="row[col] === null || row[col] === undefined" class="nb-null">NULL</span>
                      <span v-else>{{ typeof row[col] === 'object' ? JSON.stringify(row[col]) : String(row[col]) }}</span>
                    </td>
                  </tr>
                </tbody>
              </table>
              <div v-if="activeDataForCell(cell).rows.length > 50" class="nb-trunc-note">
                仅预览前 50 行（共 {{ activeDataForCell(cell).rows.length }} 行，可点击「在网格打开」浏览全量）
              </div>
            </div>
          </div>
        </article>
      </div>
    </div>
  </div>
</template>

<style scoped>
.nb-backdrop {
  z-index: 112;
}

.nb-modal {
  width: min(1240px, 96vw);
  height: min(880px, 93dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.nb-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 10px;
  flex-wrap: wrap;
}

.nb-header-left,
.nb-header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.nb-title-input {
  width: 240px;
  height: 28px;
  padding: 2px 8px;
  font-weight: 600;
}

.nb-limit-box {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.nb-xs {
  height: 25px;
  padding: 2px 6px;
  font-size: 11.5px;
}

.nb-subbar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
}

.nb-desc-input {
  flex: 1;
  height: 27px;
  padding: 2px 9px;
  font-size: 12px;
}

.nb-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  background: var(--bg-editor);
}

.nb-cell-card {
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-island);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.nb-cell-card.kind-markdown {
  border-left: 3px solid var(--accent);
}

.nb-cell-card.kind-sql {
  border-left: 3px solid var(--dev);
}

.nb-cell-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.nb-cell-head-left,
.nb-cell-head-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.nb-cell-index {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-muted);
}

.nb-kind-tag {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
}

.nb-kind-tag.markdown {
  background: var(--accent-soft);
  color: var(--accent);
}

.nb-kind-tag.sql {
  background: var(--dev-bg);
  color: var(--dev);
}

.nb-alias-wrap {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 1px 6px;
  border-radius: 6px;
  border: 1px solid var(--border-control);
  background: var(--bg-editor);
  font-size: 11.5px;
  color: var(--accent);
}

.nb-alias-input {
  border: none;
  background: transparent;
  color: var(--text-primary);
  width: 78px;
  font-size: 11.5px;
  outline: none;
}

.nb-cell-title-input {
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-primary);
  font-weight: 600;
  font-size: 12.5px;
  padding: 2px 6px;
  border-radius: 5px;
  min-width: 150px;
}

.nb-cell-title-input:focus {
  border-color: var(--accent);
  background: var(--bg-editor);
  outline: none;
}

.nb-chain-check {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.nb-textarea {
  width: 100%;
  resize: vertical;
  font-size: 12.5px;
  line-height: 1.5;
}

.nb-md-preview {
  padding: 8px 12px;
  border-radius: 7px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  font-size: 13px;
  line-height: 1.65;
}

.nb-cell-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}

.nb-cell-tool-left,
.nb-cell-tool-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.nb-chart-stage {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  color: var(--text-primary);
}

.nb-result-table-wrap {
  margin-top: 8px;
  border: 1px solid var(--border-subtle);
  border-radius: 7px;
  overflow: auto;
  max-height: 240px;
}

.nb-snap-banner {
  padding: 4px 10px;
  font-size: 11px;
  background: var(--accent-soft);
  color: var(--accent);
  border-bottom: 1px solid var(--border-subtle);
}

.nb-table {
  width: 100%;
  font-size: 11.5px;
}

.nb-null {
  color: var(--text-muted);
  font-style: italic;
}

.nb-trunc-note {
  padding: 5px 10px;
  font-size: 11px;
  color: var(--text-muted);
  background: var(--bg-raised);
  border-top: 1px solid var(--border-subtle);
}

.nb-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}
</style>
