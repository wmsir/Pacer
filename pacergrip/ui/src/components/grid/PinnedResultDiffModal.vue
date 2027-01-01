<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  computePinnedResultDiff,
  formatPinnedDiffAsMarkdown,
  type PinnedResultDiffReport,
  type PinnedResultSnapshot,
} from '../../utils/pinnedResultDiffTools';

const props = defineProps<{
  visible: boolean;
  snapshots: PinnedResultSnapshot[];
  initialSnapshotId?: string | null;
  currentLabel: string;
  currentColumns: string[];
  currentRows: Record<string, unknown>[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'delete-snapshot', snapshotId: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const selectedSnapshotId = ref('');
const customKeyCol = ref('');
const filterMode = ref<'all' | 'modified' | 'added' | 'removed'>('all');

const activeSnapshot = computed<PinnedResultSnapshot | null>(() => {
  if (props.snapshots.length === 0) return null;
  return (
    props.snapshots.find((s) => s.id === selectedSnapshotId.value) ??
    props.snapshots[0]
  );
});

const sharedColumns = computed<string[]>(() => {
  const snap = activeSnapshot.value;
  if (!snap) return [];
  const curSet = new Set(props.currentColumns);
  return snap.columns.filter((c) => curSet.has(c));
});

const diffReport = computed<PinnedResultDiffReport | null>(() => {
  const snap = activeSnapshot.value;
  if (!snap) return null;
  const keyCols = customKeyCol.value ? [customKeyCol.value] : undefined;
  return computePinnedResultDiff(
    snap,
    props.currentColumns,
    props.currentRows,
    keyCols,
  );
});

function formatVal(v: unknown): string {
  if (v === null || v === undefined) return 'NULL';
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v);
    } catch {
      return String(v);
    }
  }
  return String(v);
}

async function copyMarkdownDiff() {
  if (!diffReport.value) return;
  try {
    await navigator.clipboard.writeText(formatPinnedDiffAsMarkdown(diffReport.value));
    emit('notify', '已复制快照差异报告 (Markdown)', 'info');
  } catch {
    emit('notify', '复制差异报告失败', 'warn');
  }
}

function removeActiveSnapshot() {
  if (!activeSnapshot.value) return;
  emit('delete-snapshot', activeSnapshot.value.id);
}

function setFilter(mode: 'all' | 'modified' | 'added' | 'removed') {
  filterMode.value = mode;
}

watch(
  () => [props.visible, props.initialSnapshotId, props.snapshots.length],
  ([vis]) => {
    if (!vis) return;
    if (props.initialSnapshotId && props.snapshots.some((s) => s.id === props.initialSnapshotId)) {
      selectedSnapshotId.value = props.initialSnapshotId;
    } else if (!props.snapshots.some((s) => s.id === selectedSnapshotId.value)) {
      selectedSnapshotId.value = props.snapshots[0]?.id ?? '';
    }
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop prd-backdrop" @click.self="emit('close')">
    <div class="modal-card prd-modal" role="dialog" aria-modal="true" aria-label="钉住结果快照并排差异对比">
      <div class="modal-header prd-header">
        <div class="prd-head-left">
          <span class="pill pill-accent">快照对比</span>
          <strong>钉住结果 vs 当前结果集</strong>
          <span class="prd-muted">当前：{{ currentLabel }} ({{ currentRows.length }} 行)</span>
        </div>
        <div class="prd-head-right">
          <button
            v-if="diffReport"
            type="button"
            class="btn btn-sm"
            @click="copyMarkdownDiff"
          >
            复制 Markdown 差异
          </button>
          <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <div v-if="!activeSnapshot" class="prd-empty">
        暂无已钉住的结果快照。请在结果集工具栏点击「钉住结果」捕获基线快照后再执行对比。
      </div>

      <template v-else-if="diffReport">
        <!-- Controls Bar -->
        <div class="prd-controls">
          <div class="prd-ctrl-group">
            <label class="prd-lbl">基线快照</label>
            <select v-model="selectedSnapshotId" class="field prd-sm">
              <option v-for="s in snapshots" :key="s.id" :value="s.id">
                {{ s.label }} ({{ s.rowCount }} 行 · {{ s.capturedAt }})
              </option>
            </select>
            <button
              type="button"
              class="btn btn-sm"
              title="移除当前选中的钉住快照"
              @click="removeActiveSnapshot"
            >
              删除快照
            </button>
          </div>

          <div class="prd-ctrl-group">
            <label class="prd-lbl">行匹配键</label>
            <select v-model="customKeyCol" class="field prd-sm">
              <option value="">
                {{
                  activeSnapshot.primaryKeys.length > 0
                    ? `自动主键 (${activeSnapshot.primaryKeys.join(', ')})`
                    : '按行号顺序对齐'
                }}
              </option>
              <option v-for="col in sharedColumns" :key="`k-${col}`" :value="col">
                按列匹配: {{ col }}
              </option>
            </select>
          </div>

          <div class="prd-ctrl-group">
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: filterMode === 'all' }"
              @click="setFilter('all')"
            >
              全部差异
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: filterMode === 'modified' }"
              @click="setFilter('modified')"
            >
              修改 ({{ diffReport.modifiedRows.length }})
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: filterMode === 'added' }"
              @click="setFilter('added')"
            >
              新增 ({{ diffReport.addedRows.length }})
            </button>
            <button
              type="button"
              class="commercial-chip"
              :class="{ active: filterMode === 'removed' }"
              @click="setFilter('removed')"
            >
              删除 ({{ diffReport.removedRows.length }})
            </button>
          </div>
        </div>

        <!-- KPI Summary Strip -->
        <div class="prd-kpi-strip">
          <span class="pill pill-dev">新增 {{ diffReport.addedRows.length }} 行</span>
          <span class="pill pill-prod">删除 {{ diffReport.removedRows.length }} 行</span>
          <span class="pill pill-test">
            修改 {{ diffReport.modifiedRows.length }} 行 ({{ diffReport.changedCellCount }} 格)
          </span>
          <span class="pill pill-neutral">未变 {{ diffReport.unchangedCount }} 行</span>
          <span v-if="diffReport.addedColumns.length > 0" class="pill pill-dev">
            +列: {{ diffReport.addedColumns.join(', ') }}
          </span>
          <span v-if="diffReport.removedColumns.length > 0" class="pill pill-prod">
            -列: {{ diffReport.removedColumns.join(', ') }}
          </span>
        </div>

        <!-- Side-by-Side Diff Content -->
        <div class="prd-body">
          <div
            v-if="
              diffReport.modifiedRows.length === 0 &&
              diffReport.addedRows.length === 0 &&
              diffReport.removedRows.length === 0
            "
            class="prd-empty"
          >
            当前结果集与钉住快照「{{ activeSnapshot.label }}」完全一致（0 项数据差异）
          </div>

          <!-- Modified Cells Side-by-Side Table -->
          <section
            v-if="(filterMode === 'all' || filterMode === 'modified') && diffReport.modifiedRows.length > 0"
            class="prd-section"
          >
            <div class="prd-sec-title">单元格级并排变更 ({{ diffReport.modifiedRows.length }} 行)</div>
            <div class="prd-table-wrap">
              <table class="designer-table mono">
                <thead>
                  <tr>
                    <th style="width: 170px">行标识</th>
                    <th style="width: 150px">列名</th>
                    <th>钉住快照值 (Before)</th>
                    <th>当前结果值 (After)</th>
                  </tr>
                </thead>
                <tbody>
                  <template v-for="mr in diffReport.modifiedRows" :key="`mr-${mr.rowKey}`">
                    <tr v-for="(ch, cIdx) in mr.changes" :key="`mc-${mr.rowKey}-${ch.column}-${cIdx}`">
                      <td class="prd-key-cell">{{ mr.rowKey }}</td>
                      <td class="prd-col-cell">{{ ch.column }}</td>
                      <td class="prd-before-cell">{{ formatVal(ch.before) }}</td>
                      <td class="prd-after-cell">{{ formatVal(ch.after) }}</td>
                    </tr>
                  </template>
                </tbody>
              </table>
            </div>
          </section>

          <!-- Added Rows -->
          <section
            v-if="(filterMode === 'all' || filterMode === 'added') && diffReport.addedRows.length > 0"
            class="prd-section"
          >
            <div class="prd-sec-title is-add">新增行 (+{{ diffReport.addedRows.length }})</div>
            <div class="prd-table-wrap">
              <table class="designer-table mono">
                <thead>
                  <tr>
                    <th style="width: 140px">行标识</th>
                    <th v-for="c in diffReport.allColumns" :key="`ah-${c}`">{{ c }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="ar in diffReport.addedRows.slice(0, 120)" :key="`ar-${ar.rowKey}`" class="prd-row-add">
                    <td>{{ ar.rowKey }}</td>
                    <td v-for="c in diffReport.allColumns" :key="`ac-${ar.rowKey}-${c}`">
                      {{ formatVal(ar.row[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <!-- Removed Rows -->
          <section
            v-if="(filterMode === 'all' || filterMode === 'removed') && diffReport.removedRows.length > 0"
            class="prd-section"
          >
            <div class="prd-sec-title is-del">删除行 (-{{ diffReport.removedRows.length }})</div>
            <div class="prd-table-wrap">
              <table class="designer-table mono">
                <thead>
                  <tr>
                    <th style="width: 140px">行标识</th>
                    <th v-for="c in diffReport.allColumns" :key="`rh-${c}`">{{ c }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="rr in diffReport.removedRows.slice(0, 120)" :key="`rr-${rr.rowKey}`" class="prd-row-del">
                    <td>{{ rr.rowKey }}</td>
                    <td v-for="c in diffReport.allColumns" :key="`rc-${rr.rowKey}-${c}`">
                      {{ formatVal(rr.row[c]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.prd-backdrop {
  z-index: 114;
}

.prd-modal {
  width: min(1140px, 95vw);
  height: min(820px, 90dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.prd-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 8px;
}

.prd-head-left,
.prd-head-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.prd-controls {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 14px;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.prd-ctrl-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.prd-lbl {
  font-size: 11.5px;
  color: var(--text-secondary);
  font-weight: 600;
}

.prd-sm {
  height: 27px;
  padding: 2px 8px;
  font-size: 12px;
}

.prd-kpi-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-island);
  flex-wrap: wrap;
}

.prd-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  background: var(--bg-editor);
}

.prd-section {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-island);
  overflow: hidden;
}

.prd-sec-title {
  padding: 7px 10px;
  font-size: 12px;
  font-weight: 600;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border-subtle);
}

.prd-sec-title.is-add {
  color: var(--dev);
}

.prd-sec-title.is-del {
  color: var(--prod);
}

.prd-table-wrap {
  overflow: auto;
  max-height: 280px;
}

.prd-key-cell {
  color: var(--accent);
  font-weight: 600;
}

.prd-col-cell {
  font-weight: 600;
}

.prd-before-cell {
  background: rgba(239, 68, 68, 0.11);
  color: var(--prod);
}

.prd-after-cell {
  background: rgba(16, 185, 129, 0.13);
  color: var(--dev);
}

.prd-row-add td {
  background: rgba(16, 185, 129, 0.08);
}

.prd-row-del td {
  background: rgba(239, 68, 68, 0.08);
}

.prd-empty {
  padding: 36px 20px;
  text-align: center;
  color: var(--text-muted);
  font-size: 13px;
}

.prd-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
  font-size: 11.5px;
}
</style>
