<script setup lang="ts">
import { computed, ref } from 'vue';
import CodeEditor, { type EditorCursorTelemetry } from '../CodeEditor.vue';
import type { ColumnMeta } from '../../api/ipc';
import type { SqlErrorDiagnostic } from '../../utils/sqlIntel';
import { computeInlineSqlLineDiff } from '../../utils/inlineSqlDiffTools';

export interface SplitEditorTabItem {
  id: string;
  title: string;
  path: string | null;
  fileKind: string;
  content: string;
  readOnly: boolean;
  profileId: string;
  dbName: string;
}

const props = defineProps<{
  tabs: SplitEditorTabItem[];
  splitTabId: string;
  direction: 'right' | 'down';
  engineKey: string;
  theme: 'dark' | 'light' | 'eyecare';
  fontSize: number;
  wordWrap: boolean;
  insertHints: boolean;
  showInlayHints: boolean;
  vimMode: boolean;
  schemaMap?: Record<string, string[]>;
  columnMetaMap?: Record<string, ColumnMeta[]>;
  tableCommentMap?: Record<string, string>;
  errorDiagnostic?: SqlErrorDiagnostic | null;
  maxRowsLimit?: number | null;
  busy?: boolean;
  activeTabContent?: string;
  activeTabTitle?: string;
}>();

const emit = defineEmits<{
  (e: 'update:splitTabId', id: string): void;
  (e: 'update:content', payload: { tabId: string; content: string }): void;
  (e: 'cursor-change', telemetry: EditorCursorTelemetry): void;
  (e: 'toggle-direction'): void;
  (e: 'run-split', runAll: boolean): void;
  (e: 'run-statement', payload: { tabId: string; sql: string; from?: number; to?: number }): void;
  (e: 'goto-table', tableName: string): void;
  (e: 'close'): void;
}>();

const splitEditorRef = ref<InstanceType<typeof CodeEditor> | null>(null);
const showDiffCompare = ref(false);

const currentTab = computed<SplitEditorTabItem | null>(
  () => props.tabs.find((t) => t.id === props.splitTabId) ?? props.tabs[0] ?? null,
);

const directionLabel = computed(() => (props.direction === 'right' ? '左右分屏' : '上下分屏'));

const diffSummary = computed(() => {
  if (!showDiffCompare.value) return null;
  return computeInlineSqlLineDiff(props.activeTabContent ?? '', currentTab.value?.content ?? '');
});

function handleSplitTabSelect(event: Event) {
  const target = event.target as HTMLSelectElement | null;
  if (!target) return;
  emit('update:splitTabId', target.value);
}

function handleToggleDiffCompare() {
  showDiffCompare.value = !showDiffCompare.value;
}

function handleEditorContentUpdate(nextContent: string) {
  if (!currentTab.value) return;
  emit('update:content', { tabId: currentTab.value.id, content: nextContent });
}

function handleEditorRunStatement(payload: { sql: string; from: number; to: number }) {
  if (!currentTab.value) return;
  emit('run-statement', {
    tabId: currentTab.value.id,
    sql: payload.sql,
    from: payload.from,
    to: payload.to,
  });
}

function handleRunCurrent() {
  emit('run-split', false);
}

function handleRunAll() {
  emit('run-split', true);
}

function getSplitEditorRef() {
  return splitEditorRef.value;
}

defineExpose({
  getSplitEditorRef,
});
</script>

<template>
  <section class="split-pane" :class="[`is-${direction}`]" aria-label="分屏编辑器">
    <header class="split-pane-header">
      <div class="split-pane-left">
        <button
          type="button"
          class="btn btn-sm split-dir-btn"
          :title="direction === 'right' ? '切换为上下分屏' : '切换为左右分屏'"
          @click="emit('toggle-direction')"
        >
          {{ directionLabel }}
        </button>

        <select
          class="field split-tab-select"
          :value="currentTab?.id ?? splitTabId"
          aria-label="选择分屏标签页"
          @change="handleSplitTabSelect"
        >
          <option v-for="tab in tabs" :key="tab.id" :value="tab.id">
            {{ tab.title }}{{ tab.dbName ? ` (${tab.dbName})` : '' }}
          </option>
        </select>

        <span v-if="currentTab?.readOnly" class="split-ro-badge">只读</span>
      </div>

      <div class="split-pane-actions">
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'split-diff-active': showDiffCompare }"
          title="对比主编辑器与当前分屏标签的内容差异"
          @click="handleToggleDiffCompare"
        >
          差异对照 (Diff)
        </button>
        <button
          type="button"
          class="btn btn-sm btn-primary"
          :disabled="busy || !currentTab"
          title="执行当前分屏语句"
          @click="handleRunCurrent"
        >
          运行
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="busy || !currentTab"
          title="执行分屏全部 SQL"
          @click="handleRunAll"
        >
          全跑
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="关闭分屏"
          aria-label="关闭分屏"
          @click="emit('close')"
        >
          ×
        </button>
      </div>
    </header>

    <div v-if="showDiffCompare && diffSummary" class="split-diff-view">
      <div class="split-diff-bar">
        <div class="split-diff-meta">
          <strong>{{ activeTabTitle || '主编辑器' }}</strong>
          <span class="split-diff-arrow">↔</span>
          <strong>{{ currentTab?.title || '分屏标签' }}</strong>
        </div>
        <div class="split-diff-stats mono">
          <span class="diff-stat-add">+{{ diffSummary.addedCount }}</span>
          <span class="diff-stat-del">-{{ diffSummary.removedCount }}</span>
          <span class="diff-stat-same">={{ diffSummary.unchangedCount }}</span>
        </div>
      </div>

      <div v-if="!diffSummary.hasChanges" class="split-diff-empty">
        主编辑器与当前分屏标签页内容完全一致，无文本差异。
      </div>
      <div v-else class="split-diff-lines mono">
        <div
          v-for="(line, idx) in diffSummary.lines"
          :key="`sd-${idx}`"
          class="split-diff-line"
          :class="`is-${line.kind}`"
        >
          <span class="sd-ln">{{ line.oldLineNumber ?? '' }}</span>
          <span class="sd-ln">{{ line.newLineNumber ?? '' }}</span>
          <span class="sd-sign">{{
            line.kind === 'added' ? '+' : line.kind === 'removed' ? '-' : ' '
          }}</span>
          <span class="sd-text">{{ line.text || ' ' }}</span>
        </div>
      </div>
    </div>

    <div v-else-if="currentTab" class="split-editor-host">
      <CodeEditor
        ref="splitEditorRef"
        :model-value="currentTab.content"
        :file-kind="currentTab.fileKind"
        :engine-key="engineKey"
        :theme="theme"
        :read-only="currentTab.readOnly"
        :font-size="fontSize"
        :word-wrap="wordWrap"
        :insert-hints="insertHints"
        :show-inlay-hints="showInlayHints"
        :vim-mode="vimMode"
        :schema-map="schemaMap"
        :column-meta-map="columnMetaMap"
        :table-comment-map="tableCommentMap"
        :error-diagnostic="errorDiagnostic"
        :max-rows-limit="maxRowsLimit"
        :file-path="currentTab.path"
        @update:model-value="handleEditorContentUpdate"
        @cursor-change="emit('cursor-change', $event)"
        @run-shortcut="emit('run-split', $event)"
        @run-statement="handleEditorRunStatement"
        @goto-table="emit('goto-table', $event)"
      />
    </div>

    <div v-else class="split-diff-empty">暂无可分屏显示的编辑器标签页</div>
  </section>
</template>

<style scoped>
.split-pane {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  flex: 1;
  background: var(--bg-editor);
  border-color: var(--border);
}

.split-pane.is-right {
  border-left: 1px solid var(--border);
}

.split-pane.is-down {
  border-top: 1px solid var(--border);
}

.split-pane-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 8px;
  background: var(--bg-elevated);
  border-bottom: 1px solid var(--border);
  flex-shrink: 0;
  flex-wrap: wrap;
}

.split-pane-left,
.split-pane-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex-wrap: wrap;
}

.split-dir-btn {
  font-weight: 600;
}

.split-tab-select {
  height: 26px;
  padding: 2px 8px;
  font-size: 12px;
  max-width: 240px;
}

.split-ro-badge {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-muted);
}

.split-diff-active {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
}

.split-editor-host {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.split-diff-view {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.split-diff-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  background: var(--bg-control);
  border-bottom: 1px solid var(--border-subtle, var(--border));
  font-size: 12px;
}

.split-diff-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  overflow: hidden;
}

.split-diff-arrow {
  color: var(--text-muted);
}

.split-diff-stats {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  font-weight: 600;
}

.diff-stat-add {
  color: #16a34a;
}

.diff-stat-del {
  color: #dc2626;
}

.diff-stat-same {
  color: var(--text-muted);
}

.split-diff-lines {
  flex: 1;
  overflow: auto;
  padding: 4px 0;
  font-size: 12px;
  line-height: 1.5;
}

.split-diff-line {
  display: grid;
  grid-template-columns: 38px 38px 18px minmax(0, 1fr);
  align-items: baseline;
  padding: 0 8px;
}

.split-diff-line.is-added {
  background: rgba(22, 163, 74, 0.14);
}

.split-diff-line.is-removed {
  background: rgba(220, 38, 38, 0.14);
}

.sd-ln {
  text-align: right;
  padding-right: 6px;
  color: var(--text-muted);
  font-size: 11px;
  user-select: none;
}

.sd-sign {
  font-weight: 700;
  text-align: center;
  user-select: none;
}

.split-diff-line.is-added .sd-sign {
  color: #16a34a;
}

.split-diff-line.is-removed .sd-sign {
  color: #dc2626;
}

.sd-text {
  white-space: pre-wrap;
  word-break: break-word;
}

.split-diff-empty {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}
</style>
