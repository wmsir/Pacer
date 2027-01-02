<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { tailTableLiveChanges } from '../../api/ipc';
import { buildInlineSvgSparkline } from '../../utils/zenithStudioTools';

const props = defineProps<{
  visible: boolean;
  profileId: string;
  database: string;
  tableName: string;
  availableColumns: string[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

interface TailFeedRow {
  seq: number;
  receivedAt: string;
  values: (string | number | boolean | null)[];
  matchedKeyword: boolean;
}

const cursorColumn = ref('');
const lastCursorValue = ref('');
const filterKeyword = ref('');
const intervalMs = ref(2000);
const batchLimit = ref(50);

const running = ref(false);
const polling = ref(false);
const lastError = ref('');
const lastSummary = ref('就绪：点击「开始实时追踪」按游标增量拉取最新写入记录');
const feedColumns = ref<string[]>([]);
const feedRows = ref<TailFeedRow[]>([]);
const rateHistory = ref<number[]>([0, 0, 0, 0, 0, 0]);
const totalCaptured = ref(0);
let seqCounter = 0;
let pollTimer: number | null = null;

watch(
  () => [props.availableColumns, props.tableName] as const,
  ([cols]) => {
    if (!cursorColumn.value || (cols.length > 0 && !cols.includes(cursorColumn.value))) {
      const preferred =
        cols.find((c) => /^(?:id|seq|event_id|updated_at|created_at|ts)$/i.test(c)) ??
        cols[0] ??
        'id';
      cursorColumn.value = preferred;
    }
  },
  { immediate: true },
);

watch(
  () => props.visible,
  (vis) => {
    if (!vis) stopPolling();
  },
);

const rateSparkline = computed(() => buildInlineSvgSparkline(rateHistory.value, 110, 24));

const latestRatePerSec = computed(() => {
  const last = rateHistory.value[rateHistory.value.length - 1] ?? 0;
  return last.toFixed(1);
});

function stopPolling() {
  running.value = false;
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

function startPolling() {
  if (!props.profileId || !props.tableName) {
    emit('notify', '请先打开具体数据表后再启动 Live Table Tail', 'warn');
    return;
  }
  stopPolling();
  running.value = true;
  void pollOnce();
  pollTimer = window.setInterval(() => {
    if (running.value && !polling.value) {
      void pollOnce();
    }
  }, Math.max(1000, intervalMs.value));
}

function toggleRun() {
  if (running.value) stopPolling();
  else startPolling();
}

function restartTimerIfRunning() {
  if (!running.value) return;
  startPolling();
}

function clearFeed() {
  feedRows.value = [];
  totalCaptured.value = 0;
  rateHistory.value = [0, 0, 0, 0, 0, 0];
}

async function pollOnce() {
  if (!props.profileId || !props.tableName || polling.value) return;
  polling.value = true;
  lastError.value = '';
  try {
    const res = await tailTableLiveChanges({
      profileId: props.profileId,
      database: props.database,
      tableName: props.tableName,
      cursorColumn: cursorColumn.value.trim() || null,
      lastCursorValue: lastCursorValue.value.trim() || null,
      filterKeyword: filterKeyword.value.trim() || null,
      limit: batchLimit.value,
    });
    if (res.columns.length > 0) {
      feedColumns.value = res.columns;
    }
    if (res.cursorColumn && !cursorColumn.value) {
      cursorColumn.value = res.cursorColumn;
    }
    if (res.nextCursorValue !== undefined && res.nextCursorValue !== null) {
      lastCursorValue.value = res.nextCursorValue;
    }
    const kw = filterKeyword.value.trim().toLowerCase();
    const nowTime = new Date().toLocaleTimeString('zh-CN', { hour12: false });
    if (res.rows.length > 0) {
      const additions: TailFeedRow[] = res.rows.map((vals) => {
        seqCounter += 1;
        const matched =
          Boolean(kw) && vals.some((v) => v !== null && String(v).toLowerCase().includes(kw));
        return {
          seq: seqCounter,
          receivedAt: nowTime,
          values: vals,
          matchedKeyword: matched,
        };
      });
      feedRows.value = [...additions.reverse(), ...feedRows.value].slice(0, 300);
      totalCaptured.value += res.newRowCount || res.rows.length;
    }
    const rate = ((res.newRowCount || res.rows.length) * 1000) / Math.max(1000, intervalMs.value);
    rateHistory.value = [...rateHistory.value.slice(-19), Number(rate.toFixed(2))];
    lastSummary.value = res.summary || `本轮增量 ${res.newRowCount} 行（${res.durationMs}ms）`;
  } catch (err) {
    lastError.value = err instanceof Error ? err.message : String(err);
    stopPolling();
  } finally {
    polling.value = false;
  }
}

onBeforeUnmount(() => {
  stopPolling();
});
</script>

<template>
  <div v-if="visible" class="ltt-panel">
    <div class="ltt-header">
      <div class="ltt-left">
        <span class="ltt-live-dot" :class="{ active: running }" />
        <strong>实时表变更流 (Live Table Tail)</strong>
        <code class="ltt-target">{{ database ? `${database}.` : '' }}{{ tableName || '未选表' }}</code>
        <span class="pill pill-neutral">已捕获 {{ totalCaptured }} 行</span>
      </div>

      <div class="ltt-right">
        <div class="ltt-spark-box" title="实时写入速率曲线（行/秒）">
          <span class="ltt-rate">{{ latestRatePerSec }} 行/s</span>
          <svg width="110" height="24" viewBox="0 0 110 24" aria-label="写入速率曲线">
            <path
              v-if="rateSparkline.areaPath"
              :d="rateSparkline.areaPath"
              fill="rgba(46, 160, 67, 0.16)"
            />
            <polyline
              v-if="rateSparkline.polylinePoints"
              :points="rateSparkline.polylinePoints"
              fill="none"
              stroke="#2ea043"
              stroke-width="1.6"
            />
          </svg>
        </div>

        <button
          type="button"
          class="btn btn-sm"
          :class="running ? '' : 'btn-primary'"
          @click="toggleRun"
        >
          {{ running ? '⏸ 暂停追踪' : '▶ 开始实时追踪' }}
        </button>
        <button type="button" class="btn btn-sm" :disabled="polling" @click="pollOnce">
          立即拉取
        </button>
        <button type="button" class="btn btn-sm" @click="clearFeed">清空</button>
        <button type="button" class="icon-btn compact" aria-label="关闭实时追踪" @click="emit('close')">
          ×
        </button>
      </div>
    </div>

    <div class="ltt-controls">
      <label class="ltt-ctrl">
        <span>游标列</span>
        <select
          v-if="availableColumns.length > 0"
          v-model="cursorColumn"
          class="field ltt-sel"
        >
          <option v-for="c in availableColumns" :key="c" :value="c">{{ c }}</option>
        </select>
        <input v-else v-model="cursorColumn" class="field ltt-inp" placeholder="id / updated_at" />
      </label>

      <label class="ltt-ctrl">
        <span>当前游标值</span>
        <input v-model="lastCursorValue" class="field ltt-inp" placeholder="自动推进（留空取最新）" />
      </label>

      <label class="ltt-ctrl">
        <span>关键词高亮</span>
        <input v-model="filterKeyword" class="field ltt-inp" placeholder="过滤并高亮关键字..." />
      </label>

      <label class="ltt-ctrl">
        <span>轮询周期</span>
        <select v-model.number="intervalMs" class="field ltt-sel" @change="restartTimerIfRunning">
          <option :value="1000">1 秒</option>
          <option :value="2000">2 秒</option>
          <option :value="5000">5 秒</option>
          <option :value="10000">10 秒</option>
        </select>
      </label>

      <span class="ltt-status">{{ lastSummary }}</span>
    </div>

    <div v-if="lastError" class="ltt-error">{{ lastError }}</div>

    <div class="ltt-feed-wrap">
      <div v-if="feedRows.length === 0" class="ltt-empty">
        暂无新写入记录。启动追踪后，新增或更新的游标行将自动流式展示在此处。
      </div>
      <table v-else class="dg-grid ltt-table">
        <thead>
          <tr>
            <th style="width: 78px">时间</th>
            <th v-for="col in feedColumns" :key="col">{{ col }}</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="item in feedRows"
            :key="item.seq"
            :class="{ 'ltt-row-highlight': item.matchedKeyword }"
          >
            <td class="mono muted">{{ item.receivedAt }}</td>
            <td v-for="(val, idx) in item.values" :key="idx" class="mono">
              <span v-if="val === null" class="null-pill">&lt;NULL&gt;</span>
              <span v-else>{{ String(val) }}</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.ltt-panel {
  border-top: 1px solid var(--border);
  background: var(--bg-elevated);
  display: flex;
  flex-direction: column;
  max-height: 290px;
  min-height: 170px;
}

.ltt-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 10px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border);
}

.ltt-left,
.ltt-right {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  font-size: 12px;
}

.ltt-live-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: var(--text-muted);
}

.ltt-live-dot.active {
  background: #2ea043;
  box-shadow: 0 0 0 3px rgba(46, 160, 67, 0.25);
}

.ltt-target {
  font-family: var(--font-mono);
  font-size: 11.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
}

.ltt-spark-box {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 6px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
}

.ltt-rate {
  font-family: var(--font-mono);
  font-size: 11px;
  color: #2ea043;
  font-weight: 600;
}

.ltt-controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 5px 10px;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 11.5px;
}

.ltt-ctrl {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--text-secondary);
}

.ltt-sel,
.ltt-inp {
  width: auto;
  min-width: 110px;
  padding: 2px 6px;
  font-size: 11.5px;
  font-family: var(--font-mono);
}

.ltt-status {
  margin-left: auto;
  font-size: 11px;
  color: var(--text-secondary);
}

.ltt-error {
  padding: 5px 10px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 11.5px;
}

.ltt-feed-wrap {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.ltt-empty {
  padding: 20px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.ltt-table {
  width: 100%;
  font-size: 11.5px;
}

.ltt-row-highlight {
  background: color-mix(in srgb, var(--test, #e0a82e) 18%, transparent);
}

.mono {
  font-family: var(--font-mono);
}

.muted {
  color: var(--text-secondary);
}
</style>
