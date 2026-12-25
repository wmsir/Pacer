<template>
  <section class="vrg-root" aria-label="虚拟高性能结果数据表格">
    <!-- 顶部工具栏：搜索过滤、固定列、水印复制 -->
    <div class="vrg-toolbar">
      <div class="vrg-toolbar-left">
        <el-input
          v-model="filterQuery"
          size="small"
          clearable
          placeholder="快速检索结果集任意列..."
          :prefix-icon="Search"
          style="width: 230px;"
        />
        <el-select
          v-model="pinnedColumnCount"
          size="small"
          style="width: 130px;"
          aria-label="左侧固定列数量"
        >
          <el-option :value="0" label="不固定数据列" />
          <el-option :value="1" label="固定前 1 列" />
          <el-option :value="2" label="固定前 2 列" />
        </el-select>
        <span class="vrg-stat-text">
          显示 <b>{{ filteredEntries.length }}</b> / 共 <b>{{ rows.length }}</b> 行 · {{ columns.length }} 列
        </span>
      </div>

      <div class="vrg-toolbar-right">
        <span v-if="selectedRowKeys.size > 0" class="vrg-selected-pill">
          已选 {{ selectedRowKeys.size }} 行
          <button type="button" class="vrg-clear-sel" @click="clearSelection">清空</button>
        </span>

        <el-button-group size="small">
          <el-button :icon="CopyDocument" :disabled="filteredEntries.length === 0" @click="handleCopy('json')">
            复制 JSON
          </el-button>
          <el-button :disabled="filteredEntries.length === 0" @click="handleCopy('markdown')">
            复制 Markdown
          </el-button>
          <el-button :disabled="filteredEntries.length === 0" @click="handleCopy('csv')">
            复制 CSV
          </el-button>
        </el-button-group>

        <el-tooltip
          content="通过剪贴板复制的结果文本会自动嵌入不可见溯源盲水印，不影响可见排版与常规解析"
          placement="top"
        >
          <el-tag size="small" type="info" effect="plain" class="vrg-wm-badge">
            溯源水印保护
          </el-tag>
        </el-tooltip>

        <span class="vrg-copy-live" role="status" aria-live="polite">{{ copyStatusAnnouncement }}</span>
      </div>
    </div>

    <!-- 虚拟滚动数据表区域 -->
    <div
      ref="scrollContainerRef"
      class="vrg-scroll-container"
      :style="{ maxHeight: `${maxHeight}px` }"
      tabindex="0"
      role="region"
      aria-label="查询结果数据区域"
      @scroll.passive="handleScroll"
    >
      <div v-if="columns.length === 0" class="vrg-empty">暂无结果列</div>
      <div v-else-if="filteredEntries.length === 0" class="vrg-empty">当前过滤条件下无匹配数据</div>
      <table v-else class="vrg-table">
        <thead>
          <tr>
            <th class="vrg-th vrg-col-check vrg-sticky-col" :style="{ left: '0px', zIndex: 4 }">
              <input
                type="checkbox"
                class="vrg-checkbox"
                aria-label="全选或取消全选当前筛选结果"
                :checked="isAllFilteredSelected"
                :indeterminate.prop="isPartialFilteredSelected"
                @change="toggleSelectAll"
              />
            </th>
            <th class="vrg-th vrg-col-idx vrg-sticky-col" :style="{ left: `${CHECK_COL_WIDTH}px`, zIndex: 4 }">
              #
            </th>
            <th
              v-for="(col, colIdx) in columns"
              :key="`hdr-${colIdx}-${col}`"
              class="vrg-th vrg-col-data"
              :class="{
                'vrg-sticky-col': colIdx < pinnedColumnCount,
                'vrg-pinned-edge': colIdx === pinnedColumnCount - 1 && pinnedColumnCount > 0
              }"
              :style="getStickyColStyle(colIdx, true)"
              :title="col"
            >
              <button
                type="button"
                class="vrg-sort-btn"
                @click="toggleSort(colIdx)"
              >
                <span class="vrg-col-title">{{ col }}</span>
                <span class="vrg-sort-indicator" aria-hidden="true">
                  {{ sortColIdx === colIdx ? (sortDir === 'asc' ? '▲' : '▼') : '' }}
                </span>
              </button>
            </th>
          </tr>
        </thead>

        <tbody>
          <!-- 顶部占位行 -->
          <tr v-if="topSpacerHeight > 0" class="vrg-spacer-row" aria-hidden="true">
            <td :colspan="columns.length + 2" :style="{ height: `${topSpacerHeight}px`, padding: 0, border: 'none' }" />
          </tr>

          <!-- 仅渲染可视窗口内的行 -->
          <tr
            v-for="entry in visibleEntries"
            :key="`row-${entry.origIndex}`"
            class="vrg-tr"
            :class="{
              'is-striped': entry.displayIndex % 2 === 1,
              'is-selected': selectedRowKeys.has(entry.origIndex)
            }"
            :style="{ height: `${ROW_HEIGHT}px` }"
          >
            <td class="vrg-td vrg-col-check vrg-sticky-col" :style="{ left: '0px', zIndex: 2 }">
              <input
                type="checkbox"
                class="vrg-checkbox"
                :aria-label="`选择第 ${entry.origIndex + 1} 行`"
                :checked="selectedRowKeys.has(entry.origIndex)"
                @change="toggleRowSelect(entry.origIndex)"
              />
            </td>
            <td class="vrg-td vrg-col-idx vrg-sticky-col" :style="{ left: `${CHECK_COL_WIDTH}px`, zIndex: 2 }">
              {{ entry.origIndex + 1 }}
            </td>
            <td
              v-for="(col, colIdx) in columns"
              :key="`cell-${entry.origIndex}-${colIdx}`"
              class="vrg-td vrg-col-data"
              :class="{
                'vrg-sticky-col': colIdx < pinnedColumnCount,
                'vrg-pinned-edge': colIdx === pinnedColumnCount - 1 && pinnedColumnCount > 0
              }"
              :style="getStickyColStyle(colIdx, false)"
              @click="openCellInspector(entry.origIndex, col, getCellValue(entry.row, col, colIdx))"
            >
              <span v-if="isNullish(getCellValue(entry.row, col, colIdx))" class="vrg-null-pill">NULL</span>
              <span v-else class="vrg-cell-text">{{ formatCellPreview(getCellValue(entry.row, col, colIdx)) }}</span>
            </td>
          </tr>

          <!-- 底部占位行 -->
          <tr v-if="bottomSpacerHeight > 0" class="vrg-spacer-row" aria-hidden="true">
            <td :colspan="columns.length + 2" :style="{ height: `${bottomSpacerHeight}px`, padding: 0, border: 'none' }" />
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 右侧单元格详情与 JSON 格式化预览抽屉 -->
    <el-drawer
      v-model="inspectorVisible"
      title="单元格详情预览"
      size="min(520px, 90vw)"
      destroy-on-close
    >
      <div v-if="inspectedCell" class="vrg-inspector">
        <div class="vrg-inspector-meta">
          <div class="meta-pair">
            <span class="meta-key">字段名</span>
            <code class="meta-val">{{ inspectedCell.column }}</code>
          </div>
          <div class="meta-pair">
            <span class="meta-key">行号</span>
            <code class="meta-val">#{{ inspectedCell.rowNo }}</code>
          </div>
          <div class="meta-pair">
            <span class="meta-key">类型 / 长度</span>
            <el-tag size="small" :type="inspectedCell.isJson ? 'success' : 'info'">
              {{ inspectedCell.valueType }}
            </el-tag>
            <span class="meta-len">{{ inspectedCell.charLength }} 字符</span>
          </div>
        </div>

        <div class="vrg-inspector-actions">
          <el-radio-group v-if="inspectedCell.isJson" v-model="inspectorViewMode" size="small">
            <el-radio-button value="pretty">JSON 格式化</el-radio-button>
            <el-radio-button value="raw">原始文本</el-radio-button>
          </el-radio-group>
          <el-button size="small" type="primary" plain :icon="CopyDocument" @click="copyInspectedCell">
            复制单元格内容
          </el-button>
        </div>

        <div v-if="inspectedCell.isNull" class="vrg-inspector-null">
          该字段值为数据库 <code>NULL</code>
        </div>
        <pre v-else class="vrg-inspector-pre">{{
          inspectedCell.isJson && inspectorViewMode === 'pretty'
            ? inspectedCell.prettyText
            : inspectedCell.rawText
        }}</pre>
      </div>
    </el-drawer>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument, Search } from '@element-plus/icons-vue'
import { embedBlindWatermark } from '../utils/blindWatermark'

type ResultRow = Record<string, any> | any[]

const ROW_HEIGHT = 34
const OVERSCAN = 10
const CHECK_COL_WIDTH = 40
const IDX_COL_WIDTH = 54
const DATA_COL_WIDTH = 176

const props = withDefaults(
  defineProps<{
    columns: string[]
    rows: ResultRow[]
    watermarkUser?: string
    watermarkTenant?: string
    maxHeight?: number
  }>(),
  {
    watermarkUser: '',
    watermarkTenant: '1',
    maxHeight: 460
  }
)

const scrollContainerRef = ref<HTMLElement | null>(null)
const scrollTop = ref(0)
const viewportHeight = ref(props.maxHeight)
const filterQuery = ref('')
const pinnedColumnCount = ref<0 | 1 | 2>(1)
const sortColIdx = ref<number | null>(null)
const sortDir = ref<'asc' | 'desc'>('asc')
const selectedRowKeys = ref<Set<number>>(new Set())
const copyStatusAnnouncement = ref('')
let lastAnnouncedCopy = ''
let announcementTimer: ReturnType<typeof setTimeout> | null = null
let rafId: number | null = null

// 单元格预览抽屉
const inspectorVisible = ref(false)
const inspectorViewMode = ref<'pretty' | 'raw'>('pretty')
const inspectedCell = ref<{
  rowNo: number
  column: string
  isNull: boolean
  isJson: boolean
  valueType: string
  charLength: number
  rawText: string
  prettyText: string
} | null>(null)

const getCellValue = (row: ResultRow, col: string, colIdx: number): any => {
  if (Array.isArray(row)) {
    return row[colIdx]
  }
  if (row && typeof row === 'object') {
    return row[col]
  }
  return undefined
}

const isNullish = (val: any): boolean => val === null || val === undefined

const stringifyCellValue = (val: any): string => {
  if (val === null || val === undefined) return ''
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val)
}

const formatCellPreview = (val: any): string => {
  const str = stringifyCellValue(val).replace(/\r?\n/g, ' ↵ ')
  return str.length > 160 ? `${str.slice(0, 160)}…` : str
}

interface IndexedEntry {
  origIndex: number
  displayIndex: number
  row: ResultRow
}

const filteredEntries = computed<IndexedEntry[]>(() => {
  const kw = filterQuery.value.trim().toLowerCase()
  const base: Array<{ origIndex: number; row: ResultRow }> = []

  for (let i = 0; i < props.rows.length; i += 1) {
    const row = props.rows[i]
    if (!kw) {
      base.push({ origIndex: i, row })
      continue
    }
    let matched = false
    for (let c = 0; c < props.columns.length; c += 1) {
      const val = getCellValue(row, props.columns[c], c)
      if (!isNullish(val) && stringifyCellValue(val).toLowerCase().includes(kw)) {
        matched = true
        break
      }
    }
    if (matched) {
      base.push({ origIndex: i, row })
    }
  }

  if (sortColIdx.value !== null && sortColIdx.value < props.columns.length) {
    const idx = sortColIdx.value
    const colName = props.columns[idx]
    const factor = sortDir.value === 'asc' ? 1 : -1
    base.sort((a, b) => {
      const va = getCellValue(a.row, colName, idx)
      const vb = getCellValue(b.row, colName, idx)
      if (isNullish(va) && isNullish(vb)) return 0
      if (isNullish(va)) return 1
      if (isNullish(vb)) return -1
      const na = Number(va)
      const nb = Number(vb)
      if (!Number.isNaN(na) && !Number.isNaN(nb) && String(va).trim() !== '' && String(vb).trim() !== '') {
        return (na - nb) * factor
      }
      return stringifyCellValue(va).localeCompare(stringifyCellValue(vb)) * factor
    })
  }

  return base.map((item, displayIndex) => ({
    origIndex: item.origIndex,
    displayIndex,
    row: item.row
  }))
})

const startIndex = computed(() =>
  Math.max(0, Math.floor(scrollTop.value / ROW_HEIGHT) - OVERSCAN)
)

const endIndex = computed(() => {
  const visibleCount = Math.ceil((viewportHeight.value || props.maxHeight) / ROW_HEIGHT)
  return Math.min(filteredEntries.value.length, startIndex.value + visibleCount + OVERSCAN * 2)
})

const visibleEntries = computed(() =>
  filteredEntries.value.slice(startIndex.value, endIndex.value)
)

const topSpacerHeight = computed(() => startIndex.value * ROW_HEIGHT)
const bottomSpacerHeight = computed(() =>
  Math.max(0, (filteredEntries.value.length - endIndex.value) * ROW_HEIGHT)
)

const isAllFilteredSelected = computed(() => {
  if (filteredEntries.value.length === 0) return false
  return filteredEntries.value.every(e => selectedRowKeys.value.has(e.origIndex))
})

const isPartialFilteredSelected = computed(() => {
  if (filteredEntries.value.length === 0) return false
  let count = 0
  for (const e of filteredEntries.value) {
    if (selectedRowKeys.value.has(e.origIndex)) count += 1
  }
  return count > 0 && count < filteredEntries.value.length
})

const getStickyColStyle = (colIdx: number, isHeader: boolean): Record<string, string | number> => {
  const style: Record<string, string | number> = {
    minWidth: `${DATA_COL_WIDTH}px`,
    maxWidth: '320px'
  }
  if (colIdx < pinnedColumnCount.value) {
    style.left = `${CHECK_COL_WIDTH + IDX_COL_WIDTH + colIdx * DATA_COL_WIDTH}px`
    style.width = `${DATA_COL_WIDTH}px`
    style.zIndex = isHeader ? 4 : 2
  }
  return style
}

const handleScroll = () => {
  const el = scrollContainerRef.value
  if (!el) return
  if (rafId !== null) return
  rafId = requestAnimationFrame(() => {
    rafId = null
    if (scrollContainerRef.value) {
      scrollTop.value = scrollContainerRef.value.scrollTop
      if (scrollContainerRef.value.clientHeight > 0) {
        viewportHeight.value = scrollContainerRef.value.clientHeight
      }
    }
  })
}

const toggleSort = (colIdx: number) => {
  if (sortColIdx.value === colIdx) {
    if (sortDir.value === 'asc') {
      sortDir.value = 'desc'
    } else {
      sortColIdx.value = null
      sortDir.value = 'asc'
    }
  } else {
    sortColIdx.value = colIdx
    sortDir.value = 'asc'
  }
}

const toggleRowSelect = (origIndex: number) => {
  const next = new Set(selectedRowKeys.value)
  if (next.has(origIndex)) {
    next.delete(origIndex)
  } else {
    next.add(origIndex)
  }
  selectedRowKeys.value = next
}

const toggleSelectAll = () => {
  const next = new Set(selectedRowKeys.value)
  if (isAllFilteredSelected.value) {
    for (const e of filteredEntries.value) {
      next.delete(e.origIndex)
    }
  } else {
    for (const e of filteredEntries.value) {
      next.add(e.origIndex)
    }
  }
  selectedRowKeys.value = next
}

const clearSelection = () => {
  selectedRowKeys.value = new Set()
}

const announceCopyFeedback = (msg: string) => {
  if (announcementTimer) clearTimeout(announcementTimer)
  let nextMsg = msg
  if (nextMsg === lastAnnouncedCopy) {
    nextMsg += '\u00A0'
  }
  lastAnnouncedCopy = nextMsg
  copyStatusAnnouncement.value = nextMsg
  announcementTimer = setTimeout(() => {
    copyStatusAnnouncement.value = ''
  }, 2500)
}

async function writeToClipboard(text: string): Promise<boolean> {
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // Fallback below
  }
  if (typeof document === 'undefined') return false
  const prevFocus = document.activeElement as HTMLElement | null
  const area = document.createElement('textarea')
  area.value = text
  area.setAttribute('readonly', '')
  area.style.cssText = 'position:fixed;inset-block-start:0;opacity:0'
  document.body.appendChild(area)
  area.select()
  try {
    return document.execCommand('copy')
  } finally {
    area.remove()
    prevFocus?.focus?.({ preventScroll: true })
  }
}

const buildExportRows = (): ResultRow[] => {
  if (selectedRowKeys.value.size > 0) {
    return filteredEntries.value
      .filter(e => selectedRowKeys.value.has(e.origIndex))
      .map(e => e.row)
  }
  return filteredEntries.value.map(e => e.row)
}

const escapeCsvField = (val: any): string => {
  if (isNullish(val)) return ''
  const str = stringifyCellValue(val)
  if (/[",\r\n]/.test(str)) {
    return `"${str.replace(/"/g, '""')}"`
  }
  return str
}

const escapeMarkdownCell = (val: any): string => {
  if (isNullish(val)) return 'NULL'
  return stringifyCellValue(val).replace(/\|/g, '\\|').replace(/\r?\n/g, '<br>')
}

const handleCopy = async (format: 'json' | 'markdown' | 'csv') => {
  const targetRows = buildExportRows()
  if (targetRows.length === 0) return

  let plainOutput = ''
  if (format === 'json') {
    const objs = targetRows.map(row => {
      const rec: Record<string, any> = {}
      props.columns.forEach((col, cIdx) => {
        rec[col] = getCellValue(row, col, cIdx) ?? null
      })
      return rec
    })
    plainOutput = JSON.stringify(objs, null, 2)
  } else if (format === 'markdown') {
    const header = `| ${props.columns.map(c => escapeMarkdownCell(c)).join(' | ')} |`
    const sep = `| ${props.columns.map(() => '---').join(' | ')} |`
    const body = targetRows.map(
      row => `| ${props.columns.map((c, idx) => escapeMarkdownCell(getCellValue(row, c, idx))).join(' | ')} |`
    )
    plainOutput = [header, sep, ...body].join('\n')
  } else {
    const header = props.columns.map(escapeCsvField).join(',')
    const body = targetRows.map(row =>
      props.columns.map((c, idx) => escapeCsvField(getCellValue(row, c, idx))).join(',')
    )
    plainOutput = [header, ...body].join('\n')
  }

  const watermarked = embedBlindWatermark(plainOutput, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: `grid_copy_${format}`
  })

  const ok = await writeToClipboard(watermarked)
  if (ok) {
    const fmtLabel = format.toUpperCase()
    const msg = `已复制 ${targetRows.length} 行 ${fmtLabel}（含不可见溯源水印）`
    announceCopyFeedback(msg)
    ElMessage.success(msg)
  } else {
    announceCopyFeedback('复制失败')
    ElMessage.error('写入剪贴板失败，请检查浏览器权限')
  }
}

const openCellInspector = (origIndex: number, column: string, val: any) => {
  if (isNullish(val)) {
    inspectedCell.value = {
      rowNo: origIndex + 1,
      column,
      isNull: true,
      isJson: false,
      valueType: 'NULL',
      charLength: 0,
      rawText: '',
      prettyText: ''
    }
    inspectorViewMode.value = 'raw'
    inspectorVisible.value = true
    return
  }

  const rawText = stringifyCellValue(val)
  let isJson = false
  let prettyText = rawText
  if (typeof val === 'object') {
    isJson = true
    prettyText = JSON.stringify(val, null, 2)
  } else if (typeof val === 'string') {
    const trimmed = val.trim()
    if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
      try {
        const parsed = JSON.parse(trimmed)
        if (parsed && typeof parsed === 'object') {
          isJson = true
          prettyText = JSON.stringify(parsed, null, 2)
        }
      } catch {
        // Keep plain string
      }
    }
  }

  inspectedCell.value = {
    rowNo: origIndex + 1,
    column,
    isNull: false,
    isJson,
    valueType: isJson ? 'JSON' : typeof val === 'number' ? 'NUMBER' : typeof val === 'boolean' ? 'BOOLEAN' : 'TEXT',
    charLength: rawText.length,
    rawText,
    prettyText
  }
  inspectorViewMode.value = isJson ? 'pretty' : 'raw'
  inspectorVisible.value = true
}

const copyInspectedCell = async () => {
  if (!inspectedCell.value) return
  const baseText = inspectedCell.value.isNull
    ? 'NULL'
    : inspectedCell.value.isJson && inspectorViewMode.value === 'pretty'
      ? inspectedCell.value.prettyText
      : inspectedCell.value.rawText
  const watermarked = embedBlindWatermark(baseText, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: 'grid_cell_copy'
  })
  const ok = await writeToClipboard(watermarked)
  if (ok) {
    ElMessage.success('已复制单元格内容（含溯源水印）')
  } else {
    ElMessage.error('复制失败')
  }
}

watch(
  () => [props.rows, props.columns],
  () => {
    selectedRowKeys.value = new Set()
    scrollTop.value = 0
    if (scrollContainerRef.value) {
      scrollContainerRef.value.scrollTop = 0
    }
  }
)

watch(
  () => props.maxHeight,
  val => {
    viewportHeight.value = val
  }
)

onMounted(() => {
  if (scrollContainerRef.value?.clientHeight) {
    viewportHeight.value = scrollContainerRef.value.clientHeight
  }
})

onBeforeUnmount(() => {
  if (rafId !== null) cancelAnimationFrame(rafId)
  if (announcementTimer) clearTimeout(announcementTimer)
})
</script>

<style scoped>
.vrg-root {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
  background: var(--c-surface);
  overflow: hidden;
  contain: layout style;
}

.vrg-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.vrg-toolbar-left,
.vrg-toolbar-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.vrg-stat-text {
  font-size: 12px;
  color: var(--c-text-3);
}

.vrg-selected-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.vrg-clear-sel {
  border: none;
  background: transparent;
  color: inherit;
  text-decoration: underline;
  cursor: pointer;
  font-size: 11.5px;
  padding: 0;
}

.vrg-wm-badge {
  cursor: help;
}

.vrg-copy-live {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}

.vrg-scroll-container {
  position: relative;
  overflow: auto;
  width: 100%;
  background: var(--c-surface);
  will-change: scroll-position;
}

.vrg-empty {
  padding: 36px 16px;
  text-align: center;
  font-size: 13px;
  color: var(--c-text-3);
}

.vrg-table {
  width: max-content;
  min-width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 12.5px;
  table-layout: fixed;
}

.vrg-table thead {
  position: sticky;
  inset-block-start: 0;
  z-index: 3;
}

.vrg-th {
  height: 36px;
  padding: 0 10px;
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-weight: 600;
  text-align: left;
  border-bottom: 1px solid var(--c-border);
  border-right: 1px solid var(--c-border);
  white-space: nowrap;
  user-select: none;
}

.vrg-td {
  height: 34px;
  padding: 0 10px;
  border-bottom: 1px solid var(--c-subtle);
  border-right: 1px solid var(--c-subtle);
  background: var(--c-surface);
  color: var(--c-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  cursor: pointer;
  vertical-align: middle;
}

.vrg-tr.is-striped .vrg-td {
  background: var(--c-muted-bg);
}

.vrg-tr:hover .vrg-td {
  background: var(--c-accent-soft);
}

.vrg-tr.is-selected .vrg-td {
  background: color-mix(in srgb, var(--c-accent-soft) 92%, var(--c-accent) 8%);
}

.vrg-col-check {
  width: 40px;
  min-width: 40px;
  max-width: 40px;
  text-align: center;
  padding: 0 4px;
}

.vrg-col-idx {
  width: 54px;
  min-width: 54px;
  max-width: 54px;
  text-align: right;
  font-family: var(--fwpt-font-mono);
  font-size: 11.5px;
  color: var(--c-text-3);
}

.vrg-sticky-col {
  position: sticky;
}

.vrg-pinned-edge {
  box-shadow: 2px 0 6px -2px rgba(25, 27, 36, 0.14);
}

.vrg-checkbox {
  cursor: pointer;
  inline-size: 15px;
  block-size: 15px;
  accent-color: var(--c-accent);
}

.vrg-sort-btn {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  width: 100%;
  border: none;
  background: transparent;
  color: inherit;
  font: inherit;
  padding: 0;
  cursor: pointer;
  text-align: left;
}

.vrg-col-title {
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--fwpt-font-mono);
}

.vrg-sort-indicator {
  font-size: 10px;
  color: var(--c-accent);
  flex-shrink: 0;
}

.vrg-cell-text {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
}

.vrg-null-pill {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  font-family: var(--fwpt-font-mono);
  font-size: 11px;
  font-weight: 600;
  font-style: italic;
  background: var(--c-subtle);
  color: var(--c-text-3);
}

.vrg-inspector {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.vrg-inspector-meta {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.meta-pair {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
}

.meta-key {
  min-width: 72px;
  color: var(--c-text-3);
}

.meta-val {
  font-family: var(--fwpt-font-mono);
  font-weight: 600;
  color: var(--c-text);
}

.meta-len {
  font-size: 12px;
  color: var(--c-text-3);
}

.vrg-inspector-actions {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.vrg-inspector-null {
  padding: 20px;
  text-align: center;
  border-radius: var(--radius-sm);
  border: 1px dashed var(--c-border);
  color: var(--c-text-3);
}

.vrg-inspector-pre {
  margin: 0;
  padding: 14px;
  border-radius: var(--radius-sm);
  background: var(--c-ink-bg);
  color: var(--c-ink-text);
  font-family: var(--fwpt-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
  max-height: 60vh;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
