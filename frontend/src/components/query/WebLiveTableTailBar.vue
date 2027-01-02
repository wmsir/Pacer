<template>
  <section v-if="visible" class="wlt-bar" aria-label="实时表尾流监听控制条">
    <div class="wlt-top-row">
      <div class="wlt-left">
        <span class="wlt-live-dot" :class="{ active: isStreaming && !isPaused }" aria-hidden="true" />
        <strong class="wlt-title">Live Table Tail · 实时增量行监听</strong>
        <el-tag size="small" type="primary" effect="plain">{{ tableName || '未选表' }}</el-tag>

        <el-select v-model="cursorColumn" size="small" style="width: 145px;" placeholder="选择游标列">
          <el-option v-for="col in cursorCandidates" :key="col" :label="`游标: ${col}`" :value="col" />
        </el-select>

        <el-select v-model="intervalSec" size="small" style="width: 96px;" @change="handleIntervalChange">
          <el-option :value="2" label="每 2 秒" />
          <el-option :value="5" label="每 5 秒" />
          <el-option :value="10" label="每 10 秒" />
        </el-select>

        <el-input
          v-model="highlightKeyword"
          size="small"
          clearable
          placeholder="关键词高亮过滤..."
          style="width: 165px;"
        />
      </div>

      <div class="wlt-right">
        <!-- 实时吞吐率内联 SVG 迷你图 -->
        <div class="wlt-spark-card" title="最近轮询周期新增行速率迷你图">
          <svg
            :viewBox="`0 0 ${rateSparkline.width} ${rateSparkline.height}`"
            :width="rateSparkline.width"
            :height="rateSparkline.height"
            class="wlt-spark-svg"
            role="img"
            aria-label="实时行增长速率趋势图"
          >
            <path v-if="rateSparkline.areaPath" :d="rateSparkline.areaPath" class="wlt-spark-area" />
            <polyline
              v-if="rateSparkline.points"
              :points="rateSparkline.points"
              fill="none"
              class="wlt-spark-line"
            />
          </svg>
          <span class="wlt-spark-metric">
            <b>+{{ latestDeltaRows }}</b> 行/次 · 累计 <b>{{ capturedRows.length }}</b>
          </span>
        </div>

        <el-button
          v-if="!isStreaming"
          size="small"
          type="success"
          :disabled="!canStartTail"
          @click="startTailStream"
        >
          开始监听
        </el-button>
        <el-button
          v-else
          size="small"
          :type="isPaused ? 'success' : 'warning'"
          plain
          @click="togglePauseStream"
        >
          {{ isPaused ? '继续流' : '暂停流' }}
        </el-button>

        <el-button size="small" plain :loading="pollingNow" :disabled="!canStartTail" @click="pollOnceNow">
          立即拉取
        </el-button>
        <el-button size="small" plain @click="applyTailQueryToEditor">
          SQL 填入编辑器
        </el-button>
        <el-button size="small" link @click="clearCapturedFeed">清空</el-button>
        <el-button size="small" link type="danger" @click="stopAndClose">关闭</el-button>
      </div>
    </div>

    <div class="wlt-meta-strip">
      <span>当前游标值：<code>{{ lastCursorValue !== null && lastCursorValue !== undefined ? String(lastCursorValue) : '初始起点' }}</code></span>
      <span v-if="lastPolledAt">最近采样：{{ lastPolledAt }}</span>
      <span v-if="highlightKeyword.trim()">
        关键词命中：<b>{{ matchedHighlightCount }}</b> 行
      </span>
      <span v-if="lastError" class="wlt-err">{{ lastError }}</span>
    </div>

    <div v-if="capturedRows.length > 0" class="wlt-feed-wrap" tabindex="0" role="region" aria-label="实时增量行数据流">
      <table class="wlt-feed-table">
        <thead>
          <tr>
            <th scope="col" class="wlt-th">#</th>
            <th v-for="col in feedColumns.slice(0, 8)" :key="`tc-${col}`" scope="col" class="wlt-th">
              {{ col }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="(row, rIdx) in displayedFeedRows"
            :key="`tr-${rIdx}`"
            class="wlt-tr"
            :class="{ 'is-kw-hit': isRowKeywordHit(row) }"
          >
            <td class="wlt-td wlt-idx">{{ capturedRows.length - rIdx }}</td>
            <td
              v-for="col in feedColumns.slice(0, 8)"
              :key="`td-${rIdx}-${col}`"
              class="wlt-td"
              :title="formatCellVal(row[col])"
            >
              {{ formatCellVal(row[col]) }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import { buildInlineSparklineSvgPoints, type ZenithGridRow } from '../../utils/zenithWorkbenchTools'

const props = withDefaults(
  defineProps<{
    visible: boolean
    instanceId: number | string
    dbName: string
    tableName: string
    dbType?: string
    availableColumns: string[]
    rows: ZenithGridRow[]
  }>(),
  {
    dbType: 'mysql'
  }
)

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'apply-sql', sql: string): void
}>()

const cursorColumn = ref('')
const intervalSec = ref(5)
const highlightKeyword = ref('')
const isStreaming = ref(false)
const isPaused = ref(false)
const pollingNow = ref(false)
const lastCursorValue = ref<unknown>(null)
const lastPolledAt = ref('')
const lastError = ref('')
const capturedRows = ref<Array<Record<string, unknown>>>([])
const rateHistory = ref<number[]>([0])
const latestDeltaRows = ref(0)

let pollTimer: ReturnType<typeof setInterval> | null = null

const cursorCandidates = computed(() => {
  if (props.availableColumns.length > 0) return props.availableColumns
  return ['id', 'updated_at', 'created_at']
})

const canStartTail = computed(() =>
  Boolean(props.instanceId && props.dbName && props.tableName && cursorColumn.value)
)

const feedColumns = computed(() => {
  if (capturedRows.value.length > 0) return Object.keys(capturedRows.value[0])
  return props.availableColumns
})

const displayedFeedRows = computed(() => [...capturedRows.value].reverse().slice(0, 40))

const rateSparkline = computed(() =>
  buildInlineSparklineSvgPoints(rateHistory.value, { width: 92, height: 22, padding: 2 })
)

const formatCellVal = (val: unknown): string => {
  if (val === null || val === undefined) return 'NULL'
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val)
}

const isRowKeywordHit = (row: Record<string, unknown>): boolean => {
  const kw = highlightKeyword.value.trim().toLowerCase()
  if (!kw) return false
  return Object.values(row).some((v) => formatCellVal(v).toLowerCase().includes(kw))
}

const matchedHighlightCount = computed(() => {
  if (!highlightKeyword.value.trim()) return 0
  return capturedRows.value.filter((r) => isRowKeywordHit(r)).length
})

const quoteSqlIdent = (name: string): string => {
  const clean = name.replace(/^[`"\[]|[`"\]]$/g, '')
  const d = (props.dbType || 'mysql').toLowerCase()
  if (d.includes('postgres') || d === 'pg' || d.includes('oracle') || d.includes('kingbase') || d.includes('opengauss')) {
    return `"${clean.replace(/"/g, '""')}"`
  }
  if (d.includes('mssql') || d.includes('sqlserver')) {
    return `[${clean.replace(/\]/g, ']]')}]`
  }
  return `\`${clean.replace(/`/g, '``')}\``
}

const formatCursorLiteral = (val: unknown): string => {
  if (typeof val === 'number' && Number.isFinite(val)) return String(val)
  const s = String(val ?? '').trim()
  if (/^-?\d+$/.test(s) && s.length <= 15 && !(s.length > 1 && s.startsWith('0'))) return s
  return `'${s.replace(/'/g, "''")}'`
}

const buildTailSql = (): string => {
  const tbl = quoteSqlIdent(props.tableName || 'target_table')
  const col = quoteSqlIdent(cursorColumn.value || 'id')
  const d = (props.dbType || 'mysql').toLowerCase()
  const whereClause =
    lastCursorValue.value !== null && lastCursorValue.value !== undefined && String(lastCursorValue.value) !== ''
      ? ` WHERE ${col} > ${formatCursorLiteral(lastCursorValue.value)}`
      : ''
  if (d.includes('oracle') || d.includes('dameng') || d === 'dm') {
    return `SELECT * FROM (SELECT * FROM ${tbl}${whereClause} ORDER BY ${col} DESC) WHERE ROWNUM <= 50;`
  }
  if (d.includes('mssql') || d.includes('sqlserver')) {
    return `SELECT TOP 50 * FROM ${tbl}${whereClause} ORDER BY ${col} ${whereClause ? 'ASC' : 'DESC'};`
  }
  return `SELECT * FROM ${tbl}${whereClause} ORDER BY ${col} ${whereClause ? 'ASC' : 'DESC'} LIMIT 50;`
}

const seedInitialCursorFromRows = () => {
  if (!cursorColumn.value || props.rows.length === 0) return
  const colIdx = props.availableColumns.indexOf(cursorColumn.value)
  let latest: unknown = null
  for (const r of props.rows) {
    const v = Array.isArray(r) ? r[colIdx] : (r as Record<string, unknown>)?.[cursorColumn.value]
    if (v !== null && v !== undefined && v !== 'NULL') {
      if (latest === null || String(v).localeCompare(String(latest), undefined, { numeric: true }) > 0) {
        latest = v
      }
    }
  }
  if (latest !== null) {
    lastCursorValue.value = latest
  }
}

const pollOnceNow = async () => {
  if (!canStartTail.value || pollingNow.value) return
  pollingNow.value = true
  lastError.value = ''
  try {
    const sql = buildTailSql()
    const res: any = await request.post(
      '/v1/ticket/query',
      {
        instanceId: props.instanceId,
        dbName: props.dbName,
        sql,
        limit: 50
      },
      { silentError: true } as any
    )
    const data = res?.data
    const incoming: Array<Record<string, unknown>> = Array.isArray(data?.rows) ? data.rows : []
    const now = new Date()
    lastPolledAt.value = `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(now.getSeconds()).padStart(2, '0')}`

    if (incoming.length > 0) {
      let maxCur = lastCursorValue.value
      for (const row of incoming) {
        const cv = row[cursorColumn.value]
        if (cv !== null && cv !== undefined) {
          if (maxCur === null || maxCur === undefined || String(cv).localeCompare(String(maxCur), undefined, { numeric: true }) > 0) {
            maxCur = cv
          }
        }
      }
      lastCursorValue.value = maxCur
      capturedRows.value = [...capturedRows.value, ...incoming].slice(-200)
    }

    latestDeltaRows.value = incoming.length
    rateHistory.value = [...rateHistory.value, incoming.length].slice(-20)
  } catch (err: any) {
    lastError.value = err?.message || '轮询表尾失败'
  } finally {
    pollingNow.value = false
  }
}

const clearPollTimer = () => {
  if (pollTimer !== null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

const schedulePollTimer = () => {
  clearPollTimer()
  if (!isStreaming.value || isPaused.value) return
  pollTimer = setInterval(() => {
    void pollOnceNow()
  }, intervalSec.value * 1000)
}

const startTailStream = () => {
  if (!canStartTail.value) {
    ElMessage.warning('请先选择目标实例、数据库与表')
    return
  }
  if (lastCursorValue.value === null) {
    seedInitialCursorFromRows()
  }
  isStreaming.value = true
  isPaused.value = false
  void pollOnceNow()
  schedulePollTimer()
}

const togglePauseStream = () => {
  isPaused.value = !isPaused.value
  if (isPaused.value) {
    clearPollTimer()
  } else {
    void pollOnceNow()
    schedulePollTimer()
  }
}

const handleIntervalChange = () => {
  if (isStreaming.value && !isPaused.value) {
    schedulePollTimer()
  }
}

const clearCapturedFeed = () => {
  capturedRows.value = []
  rateHistory.value = [0]
  latestDeltaRows.value = 0
  lastCursorValue.value = null
}

const applyTailQueryToEditor = () => {
  emit('apply-sql', buildTailSql())
}

const stopAndClose = () => {
  clearPollTimer()
  isStreaming.value = false
  isPaused.value = false
  emit('close')
}

watch(
  () => [props.availableColumns, props.tableName],
  () => {
    const cols = cursorCandidates.value
    if (!cols.includes(cursorColumn.value)) {
      const preferred =
        cols.find((c) => c.toLowerCase() === 'id') ||
        cols.find((c) => /updated_at|created_at|timestamp|seq/i.test(c)) ||
        cols[0] ||
        ''
      cursorColumn.value = preferred
    }
    lastCursorValue.value = null
    seedInitialCursorFromRows()
  },
  { immediate: true }
)

watch(
  () => props.visible,
  (vis) => {
    if (!vis) {
      clearPollTimer()
      isStreaming.value = false
      isPaused.value = false
    }
  }
)

onBeforeUnmount(() => {
  clearPollTimer()
})
</script>

<style scoped>
.wlt-bar {
  margin-bottom: 10px;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-surface);
  overflow: hidden;
}

.wlt-top-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.wlt-left,
.wlt-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wlt-live-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--c-text-4);
}

.wlt-live-dot.active {
  background: var(--c-success);
  box-shadow: 0 0 0 3px var(--c-success-soft);
}

.wlt-title {
  font-size: 12.5px;
  color: var(--c-text);
}

.wlt-spark-card {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
}

.wlt-spark-svg {
  display: block;
}

.wlt-spark-area {
  fill: color-mix(in srgb, var(--c-accent) 18%, transparent);
}

.wlt-spark-line {
  stroke: var(--c-accent);
  stroke-width: 1.6;
  stroke-linejoin: round;
  stroke-linecap: round;
}

.wlt-spark-metric {
  font-size: 11.5px;
  color: var(--c-text-2);
  font-variant-numeric: tabular-nums;
}

.wlt-meta-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 5px 12px;
  font-size: 11.5px;
  color: var(--c-text-3);
  border-bottom: 1px solid var(--c-subtle);
}

.wlt-err {
  color: var(--c-danger);
}

.wlt-feed-wrap {
  max-block-size: 190px;
  overflow: auto;
  overscroll-behavior: contain;
}

.wlt-feed-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wlt-th {
  position: sticky;
  inset-block-start: 0;
  padding: 5px 8px;
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  text-align: left;
  border-bottom: 1px solid var(--c-border);
  white-space: nowrap;
}

.wlt-td {
  padding: 4px 8px;
  border-bottom: 1px solid var(--c-subtle);
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wlt-idx {
  width: 44px;
  color: var(--c-text-4);
}

.wlt-tr.is-kw-hit {
  background: var(--c-warning-soft);
}
</style>
