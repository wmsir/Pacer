<script setup lang="ts">
import { useI18n } from '../../i18n';
import { IS_MAC } from '../../utils/keymap';
import type { ColumnFilterOp } from '../../utils/commercialTools';
import type { CodeExportKind } from '../../utils/virtualFkAndDict';
import type { CustomExtractorTemplate } from '../../utils/datagripGridTools';
import { STUDIO_DATA_EXTRACTORS, type StudioExtractorFormat } from '../../utils/zenithStudioTools';
import type { ResultTabItem } from '../ResultGrid.vue';

export interface ToolbarColumnFilterRule {
  id: string;
  col: string;
  op: ColumnFilterOp;
  value: string;
}

export interface ToolbarUndoStatus {
  canUndo: boolean;
  canRedo: boolean;
  undoCount: number;
  redoCount: number;
  lastUndoLabel: string;
  lastRedoLabel: string;
}

export interface ToolbarPendingStats {
  modifiedRows: number;
  insertedRows: number;
  deletedRows: number;
  total: number;
}

const props = defineProps<{
  activeServiceTab: 'result' | 'output' | 'ddl' | 'history' | 'problems';
  minimized?: boolean;
  maximized?: boolean;
  executing?: boolean;
  toggleShortcutHint?: string;
  resultTabs: ResultTabItem[];
  activeResultTabId: string;
  currentResult: ResultTabItem | null;
  displayedRowCount: number;
  pendingStats: ToolbarPendingStats;
  errorLogCount: number;
  consoleLogsCount: number;
  historyEntriesCount: number;
  astWarningsCount: number;
  isTargetView: boolean;
  effectiveTargetTable: string;
  overrideTable: string;
  hasActiveDraft: boolean;
  undoStatus: ToolbarUndoStatus;
  filterText: string;
  hasEditablePageRows: boolean;
  instantEditExecute: boolean;
  transposeMode: boolean;
  showDataBars: boolean;
  showHeatmap?: boolean;
  showSparklines?: boolean;
  showLiveTableTail?: boolean;
  showResultCompare: boolean;
  showColumnFilterBar: boolean;
  columnFilters: ToolbarColumnFilterRule[];
  newFilterCol: string;
  newFilterOp: ColumnFilterOp;
  newFilterVal: string;
  watchIntervalSec: number;
  watchDiffAdded: number;
  watchDiffChanged: number;
  isCurrentExplain: boolean;
  visualExplainMode: boolean;
  chartMode: boolean;
  showValueViewer: boolean;
  showCellPreviewDrawer: boolean;
  showRecordFormDrawer?: boolean;
  showTotalsFooter?: boolean;
  showGisLayerModal?: boolean;
  sortSpecsCount: number;
  totalPinnedColCount: number;
  isWideColumnVirtualActive: boolean;
  renderedColumnsCount: number;
  scrollableColumnsCount: number;
  visibleColumnsCount: number;
  totalColumnCount: number;
  hiddenColsSet: Set<string>;
  filteredPickerColumns: string[];
  hasCustomColumnOrder: boolean;
  showColPicker: boolean;
  colPickerSearch: string;
  showExportMenu: boolean;
  codeExportOptions: ReadonlyArray<{ kind: CodeExportKind; label: string }>;
  customExtractors: CustomExtractorTemplate[];
  selectedRowCount: number;
}>();

const emit = defineEmits<{
  (e: 'select-service-tab', tab: 'result' | 'output' | 'ddl' | 'history' | 'problems'): void;
  (e: 'toggle-minimize'): void;
  (e: 'toggle-maximize'): void;
  (e: 'update:activeResultTabId', id: string): void;
  (e: 'toggle-pin-result-tab', id: string): void;
  (e: 'close-result-tab', id: string): void;
  (e: 'close-other-result-tabs', id: string): void;
  (e: 'update:overrideTable', val: string): void;
  (e: 'update:filterText', val: string): void;
  (e: 'update:watchIntervalSec', val: number): void;
  (e: 'update:showColumnFilterBar', val: boolean): void;
  (e: 'update:newFilterCol', val: string): void;
  (e: 'update:newFilterOp', val: ColumnFilterOp): void;
  (e: 'update:newFilterVal', val: string): void;
  (e: 'update:showColPicker', val: boolean): void;
  (e: 'update:colPickerSearch', val: string): void;
  (e: 'update:showExportMenu', val: boolean): void;
  (e: 'add-column-filter-rule'): void;
  (e: 'remove-column-filter-rule', id: string): void;
  (e: 'clear-column-filter-rules'): void;
  (e: 'undo'): void;
  (e: 'redo'): void;
  (e: 'copy-mutations-sql'): void;
  (e: 'revert-draft'): void;
  (e: 'preview-mutations'): void;
  (e: 'direct-batch-mutations'): void;
  (e: 'rerun-result'): void;
  (e: 'add-new-row'): void;
  (e: 'toggle-delete-row'): void;
  (e: 'paste-insert-rows'): void;
  (e: 'open-batch-col-edit', scope: 'page' | 'selected'): void;
  (e: 'toggle-instant-edit'): void;
  (e: 'toggle-transpose'): void;
  (e: 'toggle-data-bars'): void;
  (e: 'toggle-heatmap'): void;
  (e: 'toggle-sparklines'): void;
  (e: 'toggle-live-tail'): void;
  (e: 'open-result-compare'): void;
  (e: 'toggle-visual-explain'): void;
  (e: 'toggle-chart'): void;
  (e: 'toggle-value-viewer'): void;
  (e: 'toggle-preview-drawer'): void;
  (e: 'toggle-record-form-drawer'): void;
  (e: 'toggle-totals-footer'): void;
  (e: 'open-gis-layer'): void;
  (e: 'open-virtual-fk'): void;
  (e: 'clear-all-sorts'): void;
  (e: 'clear-pinned-columns'): void;
  (e: 'reset-visible-columns'): void;
  (e: 'auto-fit-all-columns'): void;
  (e: 'reset-column-order'): void;
  (e: 'show-only-first-10'): void;
  (e: 'toggle-col-visible', col: string): void;
  (e: 'copy-col-in-sql'): void;
  (e: 'copy-selected-row-json'): void;
  (e: 'export-xlsx'): void;
  (e: 'copy-tsv'): void;
  (e: 'export-csv'): void;
  (e: 'export-json'): void;
  (e: 'export-full', format: 'xlsx' | 'csv' | 'json'): void;
  (e: 'copy-markdown'): void;
  (e: 'copy-insert-sql'): void;
  (e: 'copy-update-sql'): void;
  (e: 'copy-as-code', kind: CodeExportKind): void;
  (e: 'run-custom-extractor', ext: CustomExtractorTemplate): void;
  (e: 'run-zenith-extractor', format: StudioExtractorFormat): void;
  (e: 'open-custom-extractor-modal'): void;
  (e: 'copy-selected-rows-tsv'): void;
  (e: 'copy-selected-rows-insert'): void;
  (e: 'clone-selected-rows'): void;
  (e: 'mark-selected-deleted'): void;
  (e: 'clear-selected-rows'): void;
  (e: 'close-other-popovers'): void;
}>();

const { t } = useI18n();

function handleTabsDblClick() {
  if (props.minimized) emit('toggle-minimize');
  else emit('toggle-maximize');
}

function onHorizontalWheelScroll(e: WheelEvent) {
  const el = e.currentTarget as HTMLElement | null;
  if (!el || el.scrollWidth <= el.clientWidth) return;
  if (Math.abs(e.deltaY) > Math.abs(e.deltaX) && e.deltaY !== 0) {
    e.preventDefault();
    el.scrollLeft += e.deltaY;
  }
}

function toggleColPickerMenu() {
  emit('update:showExportMenu', false);
  emit('close-other-popovers');
  emit('update:showColPicker', !props.showColPicker);
}

function toggleExportDropdown() {
  emit('update:showColPicker', false);
  emit('close-other-popovers');
  emit('update:showExportMenu', !props.showExportMenu);
}

function toggleColumnFilterVisibility() {
  emit('update:showColumnFilterBar', !props.showColumnFilterBar);
}

function onFilterValEnter(ev: KeyboardEvent) {
  if (!ev.isComposing) emit('add-column-filter-rule');
}

function onOverrideSelectChange(ev: Event) {
  emit('update:overrideTable', (ev.target as HTMLSelectElement).value);
}

function onOverrideInput(ev: Event) {
  emit('update:overrideTable', (ev.target as HTMLInputElement).value);
}

function onFilterTextInput(ev: Event) {
  emit('update:filterText', (ev.target as HTMLInputElement).value);
}

function onWatchIntervalChange(ev: Event) {
  emit('update:watchIntervalSec', Number((ev.target as HTMLSelectElement).value) || 0);
}

function onColPickerSearchInput(ev: Event) {
  emit('update:colPickerSearch', (ev.target as HTMLInputElement).value);
}

function onNewFilterColChange(ev: Event) {
  emit('update:newFilterCol', (ev.target as HTMLSelectElement).value);
}

function onNewFilterOpChange(ev: Event) {
  emit('update:newFilterOp', (ev.target as HTMLSelectElement).value as ColumnFilterOp);
}

function onNewFilterValInput(ev: Event) {
  emit('update:newFilterVal', (ev.target as HTMLInputElement).value);
}

function triggerExportAction(
  action:
    | 'export-xlsx'
    | 'copy-tsv'
    | 'export-csv'
    | 'export-json'
    | 'copy-markdown'
    | 'copy-insert-sql'
    | 'copy-update-sql',
) {
  emit('update:showExportMenu', false);
  switch (action) {
    case 'export-xlsx':
      emit('export-xlsx');
      break;
    case 'copy-tsv':
      emit('copy-tsv');
      break;
    case 'export-csv':
      emit('export-csv');
      break;
    case 'export-json':
      emit('export-json');
      break;
    case 'copy-markdown':
      emit('copy-markdown');
      break;
    case 'copy-insert-sql':
      emit('copy-insert-sql');
      break;
    case 'copy-update-sql':
      emit('copy-update-sql');
      break;
  }
}

function triggerFullExport(fmt: 'xlsx' | 'csv' | 'json') {
  emit('update:showExportMenu', false);
  emit('export-full', fmt);
}

function triggerCodeExport(kind: CodeExportKind) {
  emit('update:showExportMenu', false);
  emit('copy-as-code', kind);
}

function triggerCustomExtractor(ext: CustomExtractorTemplate) {
  emit('update:showExportMenu', false);
  emit('run-custom-extractor', ext);
}

function triggerZenithExtractor(format: StudioExtractorFormat) {
  emit('update:showExportMenu', false);
  emit('run-zenith-extractor', format);
}
</script>

<template>
  <div class="services-tabs" @dblclick.self="handleTabsDblClick">
    <div class="services-tab-list">
      <button
        type="button"
        class="services-tab"
        :class="{ active: !minimized && activeServiceTab === 'result', 'dock-active': minimized && activeServiceTab === 'result' }"
        :title="!minimized && activeServiceTab === 'result' ? '当前已展开，再次点击可最小化结果集面板' : '展开并切换到结果集'"
        @click="emit('select-service-tab', 'result')"
      >
        {{ t('tabResult') }}
        <span
          v-if="currentResult && currentResult.summary && !currentResult.summary.success"
          class="pill pill-prod"
          style="margin-left: 4px"
        >
          ✕
        </span>
        <span
          v-else-if="currentResult && currentResult.summary?.isDmlOrDdl && currentResult.columns.length === 0"
          style="opacity: 0.75"
        >
          (影响 {{ currentResult.summary.affectedRows ?? 0 }} 行)
        </span>
        <span v-else-if="currentResult" style="opacity: 0.7">({{ displayedRowCount }})</span>
        <span v-if="pendingStats.total > 0" class="pill pill-test" style="margin-left: 4px">
          {{ pendingStats.total }} 待提交
        </span>
      </button>

      <button
        type="button"
        class="services-tab"
        :class="{ active: !minimized && activeServiceTab === 'output', 'dock-active': minimized && activeServiceTab === 'output' }"
        :title="!minimized && activeServiceTab === 'output' ? '当前已展开，再次点击可最小化控制台输出' : '展开并切换到控制台输出'"
        @click="emit('select-service-tab', 'output')"
      >
        {{ t('tabOutput') }} ({{ consoleLogsCount }})
        <span v-if="errorLogCount > 0" class="pill pill-prod" style="margin-left: 4px">
          ✕ {{ errorLogCount }}
        </span>
      </button>

      <button
        type="button"
        class="services-tab"
        :class="{ active: !minimized && activeServiceTab === 'ddl', 'dock-active': minimized && activeServiceTab === 'ddl' }"
        :title="!minimized && activeServiceTab === 'ddl' ? '当前已展开，再次点击可最小化建表 DDL' : '展开并切换到建表 DDL'"
        @click="emit('select-service-tab', 'ddl')"
      >
        {{ t('tabDdl') }}
      </button>

      <button
        type="button"
        class="services-tab"
        :class="{ active: !minimized && activeServiceTab === 'history', 'dock-active': minimized && activeServiceTab === 'history' }"
        :title="!minimized && activeServiceTab === 'history' ? '当前已展开，再次点击可最小化执行历史' : '展开并切换到执行历史'"
        @click="emit('select-service-tab', 'history')"
      >
        {{ t('tabHistory') }} ({{ historyEntriesCount }})
      </button>

      <button
        type="button"
        class="services-tab"
        :class="{ active: !minimized && activeServiceTab === 'problems', 'dock-active': minimized && activeServiceTab === 'problems' }"
        :title="!minimized && activeServiceTab === 'problems' ? '当前已展开，再次点击可最小化 SQL 检查' : '展开并切换到 SQL 检查'"
        @click="emit('select-service-tab', 'problems')"
      >
        {{ t('tabProblems') }}
        <span v-if="astWarningsCount > 0" class="pill pill-test" style="margin-left: 4px">
          {{ astWarningsCount }}
        </span>
      </button>
    </div>

    <div class="services-tabs-meta">
      <span
        v-if="!minimized && activeServiceTab === 'result' && resultTabs.length > 0"
        style="font-size: 11px; color: var(--text-muted)"
      >
        {{ resultTabs.length }} 个结果页
      </span>
      <button
        v-if="!minimized && activeServiceTab === 'result' && resultTabs.length > 1 && currentResult"
        type="button"
        class="icon-btn compact"
        title="关闭其他未固定的结果页"
        @click="emit('close-other-result-tabs', currentResult.id)"
      >
        清其他
      </button>
      <span class="panel-win-controls">
        <button
          v-if="!minimized"
          type="button"
          class="icon-btn compact"
          :class="{ active: maximized }"
          :title="maximized ? '还原分栏布局（同时显示控制台编辑器与结果集）' : '全屏查看底部面板（收起上方 SQL 控制台）'"
          @click="emit('toggle-maximize')"
        >
          {{ maximized ? '还原' : '全屏' }}
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :title="minimized ? `展开底部面板${toggleShortcutHint ? ` (${toggleShortcutHint})` : ''}` : `收起底部面板${toggleShortcutHint ? ` (${toggleShortcutHint})` : ''}`"
          @click="emit('toggle-minimize')"
        >
          {{ minimized ? '展开' : '收起' }}
        </button>
      </span>
    </div>
  </div>

  <div v-show="!minimized" class="services-body-wrap">
    <div
      v-if="activeServiceTab === 'result' && resultTabs.length >= 1"
      class="result-tabs-strip"
    >
      <div class="result-tabs-scroll" @wheel="onHorizontalWheelScroll">
        <button
          v-for="rt in resultTabs"
          :key="rt.id"
          type="button"
          class="result-tab-pill"
          :class="{
            active: rt.id === activeResultTabId,
            'is-error': Boolean(rt.summary && !rt.summary.success),
          }"
          :title="
            rt.summary && !rt.summary.success
              ? `${rt.title} · 执行失败`
              : rt.summary?.isDmlOrDdl && rt.columns.length === 0
                ? `${rt.title} · 影响 ${rt.summary.affectedRows ?? 0} 行`
                : `${rt.title} · ${rt.rows.length} 行`
          "
          @click="emit('update:activeResultTabId', rt.id)"
        >
          <span
            class="pin-badge"
            :class="{ pinned: rt.pinned }"
            :title="rt.pinned ? '取消固定结果页' : '固定结果页（不被后续查询覆盖）'"
            @click.stop="emit('toggle-pin-result-tab', rt.id)"
          >
            {{ rt.pinned ? '已固' : '固' }}
          </span>
          <span class="result-tab-title">{{ rt.title }}</span>
          <span v-if="rt.summary && !rt.summary.success" class="result-tab-count is-error">✕</span>
          <span v-else-if="rt.summary?.isDmlOrDdl && rt.columns.length === 0" class="result-tab-count">
            {{ rt.summary.affectedRows ?? 0 }}
          </span>
          <span v-else class="result-tab-count">{{ rt.rows.length }}</span>
          <span
            class="result-tab-close"
            title="关闭该结果页"
            @click.stop="emit('close-result-tab', rt.id)"
          >
            ×
          </span>
        </button>
      </div>
    </div>

    <div v-if="executing" class="grid-loading-bar" />

    <div class="services-body">
      <template v-if="activeServiceTab === 'result'">
        <slot v-if="!currentResult || currentResult.columns.length === 0" name="result-empty-state" />

        <template v-else>
          <!-- Pending Changes Action Bar -->
          <div v-if="pendingStats.total > 0" class="grid-changes-bar">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <span class="pill pill-test">待提交变更</span>
              <span>
                <template v-if="pendingStats.modifiedRows > 0">更新 {{ pendingStats.modifiedRows }} 行 </template>
                <template v-if="pendingStats.insertedRows > 0">新增 {{ pendingStats.insertedRows }} 行 </template>
                <template v-if="pendingStats.deletedRows > 0">删除 {{ pendingStats.deletedRows }} 行 </template>
              </span>

              <span style="display: inline-flex; align-items: center; gap: 4px">
                <span style="color: var(--text-secondary)">目标表:</span>
                <select
                  v-if="!currentResult.sourceTable && currentResult.availableTables.length > 0 && hasActiveDraft"
                  :value="overrideTable"
                  class="field"
                  style="width: auto; padding: 2px 6px; font-size: 11px"
                  @change="onOverrideSelectChange"
                >
                  <option value="">请选择目标表...</option>
                  <option v-for="tb in currentResult.availableTables" :key="tb" :value="tb">
                    {{ tb }}
                  </option>
                </select>
                <input
                  v-else-if="!currentResult.sourceTable && hasActiveDraft"
                  :value="overrideTable"
                  class="field"
                  style="width: 140px; padding: 2px 6px; font-size: 11px"
                  placeholder="输入目标表名"
                  @input="onOverrideInput"
                />
                <strong v-else style="font-family: var(--font-mono)">{{ effectiveTargetTable }}</strong>
              </span>

              <span v-if="currentResult.primaryKeys.length > 0" class="pill pill-dev">
                主键: {{ currentResult.primaryKeys.join(', ') }}
              </span>
              <span
                v-else-if="currentResult.uniqueKeys && currentResult.uniqueKeys.length > 0"
                class="pill pill-dev"
              >
                唯一索引: {{ currentResult.uniqueKeys[0].join(', ') }}
              </span>
              <span v-else class="pill pill-neutral">全字段匹配 WHERE</span>
            </div>

            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!undoStatus.canUndo"
                :title="undoStatus.canUndo ? `撤销：${undoStatus.lastUndoLabel} (${IS_MAC ? '⌘+Z' : 'Ctrl+Z'})` : `暂无可撤销步骤 (${IS_MAC ? '⌘+Z' : 'Ctrl+Z'})`"
                @click="emit('undo')"
              >
                撤销 ({{ IS_MAC ? '⌘Z' : 'Ctrl+Z' }})
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!undoStatus.canRedo"
                :title="undoStatus.canRedo ? `重做：${undoStatus.lastRedoLabel} (${IS_MAC ? '⌘+Shift+Z' : 'Ctrl+Y'})` : `暂无可重做步骤 (${IS_MAC ? '⌘+Shift+Z' : 'Ctrl+Y'})`"
                @click="emit('redo')"
              >
                重做 ({{ IS_MAC ? '⌘⇧Z' : 'Ctrl+Y' }})
              </button>
              <button type="button" class="btn btn-sm" @click="emit('copy-mutations-sql')">
                {{ t('copyChangesSql') }}
              </button>
              <button type="button" class="btn btn-sm" @click="emit('revert-draft')">
                {{ t('revertChanges') }}
              </button>
              <button type="button" class="btn btn-sm" @click="emit('preview-mutations')">
                预览 / 编辑 SQL
              </button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :title="currentResult.profileEnv === 'PROD' ? '生产环境提交前将弹出 SQL 确认窗' : '直接生成并执行全部待提交 SQL'"
                @click="emit('direct-batch-mutations')"
              >
                直接执行 ({{ pendingStats.total }})
              </button>
            </div>
          </div>

          <div v-if="isTargetView" class="grid-view-banner">
            <span>
              当前对象「<strong>{{ effectiveTargetTable || currentResult.sourceTable }}</strong>」是数据库视图（{{ currentResult.sourceTableType || 'VIEW' }}），视图不能修改数据，仅支持查询、筛选与导出。
            </span>
          </div>

          <div class="grid-toolbar">
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <button
                type="button"
                class="icon-btn compact"
                title="重新执行当前 SQL 刷新结果集"
                @click="emit('rerun-result')"
              >
                刷新
              </button>
              <input
                :value="filterText"
                class="field"
                style="width: 175px; padding: 3px 9px; height: 26px"
                :placeholder="t('filterPlaceholder')"
                @input="onFilterTextInput"
              />
              <button
                type="button"
                class="icon-btn compact"
                :class="{ 'is-view-blocked': isTargetView }"
                :disabled="currentResult.readOnly"
                :title="isTargetView ? '当前为数据库视图，不能新增数据行' : '在结果集底部新增一行（生成 INSERT SQL）'"
                @click="emit('add-new-row')"
              >
                + {{ t('addRow') }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ 'is-view-blocked': isTargetView }"
                :disabled="currentResult.readOnly"
                :title="isTargetView ? '当前为数据库视图，不能删除数据行' : '标记/取消标记选中行删除（生成 DELETE SQL）'"
                @click="emit('toggle-delete-row')"
              >
                {{ t('deleteRow') }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ 'is-view-blocked': isTargetView }"
                :disabled="currentResult.readOnly"
                :title="isTargetView ? '当前为数据库视图，不能新增数据行' : '将剪贴板中的 Excel/CSV/Markdown/JSON 多行数据直接解析为新增 INSERT 行'"
                @click="emit('paste-insert-rows')"
              >
                粘贴新增行
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ 'is-view-blocked': isTargetView }"
                :disabled="currentResult.readOnly || !hasEditablePageRows"
                :title="
                  isTargetView
                    ? '当前为数据库视图，不能修改数据'
                    : '将当前页（或已选行）的指定列统一批量改为同一个值，并按主键预览 UPDATE SQL'
                "
                @click="emit('open-batch-col-edit', 'page')"
              >
                整页批量改列
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: instantEditExecute }"
                :title="
                  instantEditExecute
                    ? '当前模式：双击或按 F2 编辑单元格并确认后立即生成并执行 UPDATE SQL（点击可切换为批量暂存模式）'
                    : '当前模式：修改先暂存，手动点执行提交（点击切换为确认即执行）'
                "
                @click="emit('toggle-instant-edit')"
              >
                {{ instantEditExecute ? '确认即执行' : '批量暂存' }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :disabled="!undoStatus.canUndo"
                :title="undoStatus.canUndo ? `撤销：${undoStatus.lastUndoLabel} (${IS_MAC ? '⌘+Z' : 'Ctrl+Z'})` : `撤销 (${IS_MAC ? '⌘+Z' : 'Ctrl+Z'})`"
                @click="emit('undo')"
              >
                撤销{{ undoStatus.undoCount > 0 ? ` (${undoStatus.undoCount})` : '' }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :disabled="!undoStatus.canRedo"
                :title="undoStatus.canRedo ? `重做：${undoStatus.lastRedoLabel} (${IS_MAC ? '⌘+Shift+Z' : 'Ctrl+Y'})` : `重做 (${IS_MAC ? '⌘+Shift+Z' : 'Ctrl+Y'})`"
                @click="emit('redo')"
              >
                重做{{ undoStatus.redoCount > 0 ? ` (${undoStatus.redoCount})` : '' }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: transposeMode }"
                @click="emit('toggle-transpose')"
              >
                表单/转置
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showDataBars }"
                title="为数值列开启热力数据条与条件进度背景高亮"
                @click="emit('toggle-data-bars')"
              >
                数据条
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showResultCompare }"
                :title="resultTabs.length >= 2 ? '任选两个已打开的结果页进行并排差异对比' : '打开至少 2 个结果页即可并排对比'"
                @click="emit('open-result-compare')"
              >
                结果对比
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showColumnFilterBar || columnFilters.length > 0 }"
                title="按列精准条件筛选结果行"
                @click="toggleColumnFilterVisibility"
              >
                列筛选{{ columnFilters.length > 0 ? ` (${columnFilters.length})` : '' }}
              </button>
              <select
                :value="watchIntervalSec"
                class="subbar-select"
                title="Watch Query 自动定时刷新与变更对比"
                @change="onWatchIntervalChange"
              >
                <option :value="0">自动刷新: 关</option>
                <option :value="3">每 3 秒</option>
                <option :value="5">每 5 秒</option>
                <option :value="10">每 10 秒</option>
                <option :value="30">每 30 秒</option>
              </select>
              <span
                v-if="watchIntervalSec > 0 && (watchDiffAdded > 0 || watchDiffChanged > 0)"
                class="pill pill-test"
                title="相比上次刷新的新增行 / 变化单元格数"
              >
                +{{ watchDiffAdded }} 行 / Δ{{ watchDiffChanged }} 格
              </span>
              <button
                v-if="isCurrentExplain"
                type="button"
                class="icon-btn compact"
                :class="{ active: visualExplainMode }"
                title="切换可视化 EXPLAIN 执行计划树与瓶颈诊断"
                @click="emit('toggle-visual-explain')"
              >
                执行计划图
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: chartMode }"
                title="切换可视化统计图表（柱状 / 折线 / 饼图）"
                @click="emit('toggle-chart')"
              >
                图表
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showValueViewer }"
                @click="emit('toggle-value-viewer')"
              >
                {{ t('valueViewer') }}
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showCellPreviewDrawer }"
                title="打开右侧单元格 JSON/文本/HEX 预览与多格式复制抽屉"
                @click="emit('toggle-preview-drawer')"
              >
                预览抽屉
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showRecordFormDrawer }"
                title="打开单记录纵向表单编辑器与剪贴板粘贴转 INSERT/UPSERT 向导"
                @click="emit('toggle-record-form-drawer')"
              >
                单记录表单
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showTotalsFooter }"
                title="显示底部实时 COUNT/SUM/AVG/MIN/MAX/P95 汇总栏与安全虚拟计算列"
                @click="emit('toggle-totals-footer')"
              >
                汇总与公式
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showGisLayerModal }"
                title="打开多行交互式 GIS 空间图层画布与空间 SQL 生成器"
                @click="emit('open-gis-layer')"
              >
                空间图层
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showHeatmap }"
                title="切换数值列条件色阶热力图"
                @click="emit('toggle-heatmap')"
              >
                热力色阶
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showSparklines }"
                title="在数值列表头内联渲染 SVG 趋势迷你图"
                @click="emit('toggle-sparklines')"
              >
                趋势迷你图
              </button>
              <button
                type="button"
                class="icon-btn compact"
                :class="{ active: showLiveTableTail }"
                title="开启表实时变更流追踪 (Live Table Tail)"
                @click="emit('toggle-live-tail')"
              >
                实时流 Tail
              </button>

              <!-- Slotted Pro actions kept directly in ResultGrid.vue -->
              <slot name="toolbar-pro-actions" />

              <button
                type="button"
                class="icon-btn compact"
                title="管理虚拟外键关联与字段枚举字典覆写"
                @click="emit('open-virtual-fk')"
              >
                虚拟外键/字典
              </button>
              <button
                v-if="sortSpecsCount > 1"
                type="button"
                class="icon-btn compact active"
                title="点击清除多列优先排序"
                @click="emit('clear-all-sorts')"
              >
                清除多列排序 ({{ sortSpecsCount }})
              </button>
              <button
                v-if="totalPinnedColCount > 0"
                type="button"
                class="icon-btn compact active"
                title="取消全部左右冻结列"
                @click="emit('clear-pinned-columns')"
              >
                取消固定 ({{ totalPinnedColCount }})
              </button>
              <span
                v-if="isWideColumnVirtualActive"
                class="pill pill-neutral"
                style="font-size: 10px; padding: 0 6px"
                title="宽表列虚拟化已自动启用，仅挂载视口附近列"
              >
                宽表虚拟列 {{ renderedColumnsCount }}/{{ scrollableColumnsCount }}
              </span>
              <span v-if="executing" class="pill pill-test">正在执行新查询...</span>
              <span
                v-else-if="currentResult.summary"
                style="display: inline-flex; align-items: center; gap: 5px; flex-wrap: wrap; font-size: 11.5px; color: var(--text-muted)"
              >
                <span>
                  {{ currentResult.profileName }} · {{ currentResult.summary.durationMs }} ms ·
                  {{ t('rowsCount', { count: displayedRowCount }) }}
                  <template v-if="visibleColumnsCount > 0"> · {{ visibleColumnsCount }}/{{ totalColumnCount }} 列</template>
                  <template v-if="isTargetView"> · 视图只读</template>
                  <template v-else-if="!currentResult.readOnly"> · 双击可改</template>
                  <template v-else> · 只读</template>
                </span>
                <span
                  v-if="currentResult.summary.routeNode"
                  class="pill"
                  :class="currentResult.summary.routeNode.toUpperCase().includes('SLAVE') ? 'pill-dev' : 'pill-test'"
                  style="font-size: 10px; padding: 0 6px"
                  :title="currentResult.summary.routeDescription || `执行路由节点: ${currentResult.summary.routeNode}`"
                >
                  {{
                    currentResult.summary.routeNode.toUpperCase().includes('SLAVE')
                      ? '只读从库'
                      : currentResult.summary.routeNode.toUpperCase().includes('MASTER')
                        ? '主库'
                        : currentResult.summary.routeNode
                  }}
                </span>
                <span
                  v-if="Object.keys(currentResult.summary.maskedColumns ?? {}).length > 0"
                  class="pill pill-test"
                  style="font-size: 10px; padding: 0 6px"
                  :title="`已按 Pacer 安全策略自动脱敏以下字段: ${Object.entries(currentResult.summary.maskedColumns).map(([k, v]) => `${k}(${v})`).join(', ')}`"
                >
                  已脱敏 {{ Object.keys(currentResult.summary.maskedColumns).length }} 列
                </span>
              </span>
            </div>

            <div style="display: flex; align-items: center; gap: 4px">
              <slot name="toolbar-right-prefix" />

              <div class="grid-popover-wrap" @click.stop>
                <button
                  type="button"
                  class="btn btn-sm"
                  :class="{ 'btn-primary': hiddenColsSet.size > 0 }"
                  title="显示 / 隐藏结果列（支持宽表快速筛选）"
                  @click="toggleColPickerMenu"
                >
                  列 ({{ visibleColumnsCount }}/{{ currentResult.columns.length }}) ▾
                </button>
                <div v-if="showColPicker" class="dropdown-menu align-right grid-col-popover">
                  <div style="padding: 4px 6px 6px; border-bottom: 1px solid var(--border-subtle)">
                    <input
                      :value="colPickerSearch"
                      class="field"
                      style="padding: 3px 6px; font-size: 11px; margin-bottom: 5px"
                      placeholder="搜索列名..."
                      @input="onColPickerSearchInput"
                    />
                    <div style="display: flex; gap: 4px; flex-wrap: wrap">
                      <button type="button" class="icon-btn compact" @click="emit('reset-visible-columns')">全显</button>
                      <button type="button" class="icon-btn compact" @click="emit('auto-fit-all-columns')">自适应全部列宽</button>
                      <button
                        v-if="hasCustomColumnOrder"
                        type="button"
                        class="icon-btn compact"
                        title="恢复查询原始列顺序"
                        @click="emit('reset-column-order')"
                      >
                        恢复默认列序
                      </button>
                      <button
                        v-if="currentResult.columns.length > 10"
                        type="button"
                        class="icon-btn compact"
                        @click="emit('show-only-first-10')"
                      >
                        仅前10列
                      </button>
                    </div>
                  </div>
                  <div style="max-height: 220px; overflow-y: auto; padding: 4px 0">
                    <label
                      v-for="c in filteredPickerColumns"
                      :key="c"
                      class="schema-check-row"
                      style="font-family: var(--font-mono); font-size: 11.5px"
                    >
                      <input
                        type="checkbox"
                        :checked="!hiddenColsSet.has(c)"
                        @change="emit('toggle-col-visible', c)"
                      />
                      <span style="overflow: hidden; text-overflow: ellipsis">{{ c }}</span>
                    </label>
                  </div>
                </div>
              </div>

              <button
                type="button"
                class="btn btn-sm"
                title="复制当前列为 SQL IN (...) 条件列表"
                @click="emit('copy-col-in-sql')"
              >
                列 IN (...)
              </button>
              <button
                type="button"
                class="btn btn-sm"
                title="复制选中行为 JSON 对象"
                @click="emit('copy-selected-row-json')"
              >
                行 JSON
              </button>

              <div class="grid-popover-wrap" @click.stop>
                <button type="button" class="btn btn-sm" @click="toggleExportDropdown">
                  导出 / 复制 ▾
                </button>
                <div v-if="showExportMenu" class="dropdown-menu align-right" style="min-width: 225px">
                  <button
                    type="button"
                    class="dropdown-item"
                    title="原生生成 .xlsx 工作簿；11位及以上长整数（如雪花ID/手机号）自动按文本写入，彻底避免科学计数法"
                    @click="triggerExportAction('export-xlsx')"
                  >
                    <span>导出为 Excel (.xlsx)</span>
                  </button>
                  <button type="button" class="dropdown-item" @click="triggerExportAction('copy-tsv')">
                    <span>复制为 Excel (TSV)</span>
                  </button>
                  <button type="button" class="dropdown-item" @click="triggerExportAction('export-csv')">
                    <span>{{ t('exportCsv') }} (UTF-8)</span>
                  </button>
                  <button type="button" class="dropdown-item" @click="triggerExportAction('export-json')">
                    <span>{{ t('exportJson') }}</span>
                  </button>
                  <div class="dropdown-sep" />
                  <button
                    type="button"
                    class="dropdown-item"
                    title="服务端流式执行并导出完整未截断结果至 Excel (.xlsx)"
                    @click="triggerFullExport('xlsx')"
                  >
                    <span>流式导出完整结果 (.xlsx)</span>
                  </button>
                  <button
                    type="button"
                    class="dropdown-item"
                    title="服务端流式执行并导出完整未截断结果至 CSV"
                    @click="triggerFullExport('csv')"
                  >
                    <span>流式导出完整结果 (.csv)</span>
                  </button>
                  <button
                    type="button"
                    class="dropdown-item"
                    title="服务端流式执行并导出完整未截断结果至 JSON"
                    @click="triggerFullExport('json')"
                  >
                    <span>流式导出完整结果 (.json)</span>
                  </button>
                  <div class="dropdown-sep" />
                  <button type="button" class="dropdown-item" @click="triggerExportAction('copy-markdown')">
                    <span>{{ t('copyMarkdown') }}</span>
                  </button>
                  <button type="button" class="dropdown-item" @click="triggerExportAction('copy-insert-sql')">
                    <span>{{ t('copyInsertSql') }}</span>
                  </button>
                  <button type="button" class="dropdown-item" @click="triggerExportAction('copy-update-sql')">
                    <span>复制为 UPDATE SQL</span>
                  </button>
                  <div class="dropdown-sep" />
                  <div class="dropdown-group-label">复制为代码 / ORM</div>
                  <button
                    v-for="opt in codeExportOptions"
                    :key="`exp-code-${opt.kind}`"
                    type="button"
                    class="dropdown-item"
                    @click="triggerCodeExport(opt.kind)"
                  >
                    <span>{{ opt.label }}</span>
                  </button>
                  <div class="dropdown-sep" />
                  <div class="dropdown-group-label">12 种高级数据提取器</div>
                  <button
                    v-for="zext in STUDIO_DATA_EXTRACTORS"
                    :key="`zext-${zext.format}`"
                    type="button"
                    class="dropdown-item"
                    @click="triggerZenithExtractor(zext.format)"
                  >
                    <span>{{ zext.label }}</span>
                  </button>
                  <div class="dropdown-sep" />
                  <div class="dropdown-group-label">自定义模板提取器</div>
                  <button
                    v-for="ext in customExtractors"
                    :key="`exp-tpl-${ext.id}`"
                    type="button"
                    class="dropdown-item"
                    :title="ext.description || ext.name"
                    @click="triggerCustomExtractor(ext)"
                  >
                    <span>{{ ext.name }}</span>
                  </button>
                  <button
                    type="button"
                    class="dropdown-item"
                    style="color: var(--accent); font-weight: 600"
                    @click="emit('open-custom-extractor-modal')"
                  >
                    <span>管理自定义提取器...</span>
                  </button>
                </div>
              </div>
            </div>
          </div>

          <!-- Per-Column Local Filter Builder -->
          <div v-if="showColumnFilterBar" class="grid-col-filter-bar">
            <select
              :value="newFilterCol"
              class="field"
              style="width: auto; max-width: 160px; padding: 2px 6px; font-size: 11px"
              @change="onNewFilterColChange"
            >
              <option v-for="col in currentResult.columns" :key="col" :value="col">{{ col }}</option>
            </select>
            <select
              :value="newFilterOp"
              class="field"
              style="width: auto; padding: 2px 6px; font-size: 11px"
              @change="onNewFilterOpChange"
            >
              <option value="contains">包含</option>
              <option value="not_contains">不包含</option>
              <option value="=">等于 (=)</option>
              <option value="!=">不等于 (!=)</option>
              <option value=">">大于 (&gt;)</option>
              <option value="<">小于 (&lt;)</option>
              <option value="is_null">为 NULL</option>
              <option value="not_null">非 NULL</option>
            </select>
            <input
              v-if="newFilterOp !== 'is_null' && newFilterOp !== 'not_null'"
              :value="newFilterVal"
              class="field"
              style="width: 150px; padding: 2px 6px; font-size: 11px"
              placeholder="匹配值..."
              @input="onNewFilterValInput"
              @keydown.enter.prevent="onFilterValEnter"
            />
            <button type="button" class="btn btn-sm btn-primary" @click="emit('add-column-filter-rule')">
              + 添加筛选
            </button>
            <button
              v-if="columnFilters.length > 0"
              type="button"
              class="btn btn-sm"
              @click="emit('clear-column-filter-rules')"
            >
              清空
            </button>
            <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap">
              <span v-for="rule in columnFilters" :key="rule.id" class="col-filter-chip">
                <span>{{ rule.col }} {{ rule.op }} {{ rule.op === 'is_null' || rule.op === 'not_null' ? '' : rule.value }}</span>
                <button
                  type="button"
                  class="col-filter-chip-close"
                  title="移除规则"
                  @click="emit('remove-column-filter-rule', rule.id)"
                >
                  ✕
                </button>
              </span>
            </div>
          </div>

          <slot name="result-after-toolbar" />

          <!-- Multi-Row Selection Bulk Actions Bar -->
          <div v-if="selectedRowCount > 0" class="grid-bulk-bar">
            <span class="pill pill-accent">已选中 {{ selectedRowCount }} 行</span>
            <button type="button" class="btn btn-sm" @click="emit('copy-selected-rows-tsv')">复制选中 (TSV)</button>
            <button type="button" class="btn btn-sm" @click="emit('copy-selected-rows-insert')">生成 INSERT SQL</button>
            <button
              v-if="!currentResult.readOnly"
              type="button"
              class="btn btn-sm"
              @click="emit('open-batch-col-edit', 'selected')"
            >
              批量修改列值
            </button>
            <button
              v-if="!currentResult.readOnly"
              type="button"
              class="btn btn-sm"
              @click="emit('clone-selected-rows')"
            >
              克隆为新增行
            </button>
            <button
              v-if="!currentResult.readOnly"
              type="button"
              class="btn btn-sm"
              style="color: var(--prod)"
              @click="emit('mark-selected-deleted')"
            >
              标记删除
            </button>
            <button type="button" class="btn btn-sm" @click="emit('clear-selected-rows')">清空选择</button>
          </div>

          <slot name="result-main-content" />
        </template>
      </template>

      <slot name="aux-tabs" />
    </div>
  </div>
</template>
