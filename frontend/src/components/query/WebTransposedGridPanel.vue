<template>
  <section class="wtp-root" aria-label="行列转置对比矩阵与多格式数据提取器">
    <div class="wtp-toolbar">
      <div class="wtp-toolbar-left">
        <span class="wtp-title">行列转置对比视图 (Transpose Matrix)</span>
        <el-tag size="small" type="info" effect="plain">
          字段 {{ matrix.rows.length }} / {{ matrix.totalFieldCount }}
        </el-tag>
        <el-tag size="small" :type="matrix.diffFieldCount > 0 ? 'warning' : 'success'" effect="plain">
          差异字段 {{ matrix.diffFieldCount }}
        </el-tag>
        <el-switch
          v-model="diffOnly"
          size="small"
          inline-prompt
          active-text="仅看差异字段"
          inactive-text="全部字段"
          aria-label="仅看差异字段"
        />
        <el-select v-model="maxRecords" size="small" style="width: 118px;" aria-label="转置对比记录上限">
          <el-option :value="10" label="前 10 条记录" />
          <el-option :value="25" label="前 25 条记录" />
          <el-option :value="50" label="前 50 条记录" />
          <el-option :value="100" label="前 100 条记录" />
        </el-select>
      </div>

      <div class="wtp-toolbar-right">
        <el-select
          v-model="selectedExtractor"
          size="small"
          style="width: 195px;"
          aria-label="选择 12 种自定义数据提取格式"
        >
          <el-option-group label="文档标记格式">
            <el-option
              v-for="spec in markupExtractors"
              :key="spec.format"
              :label="spec.label"
              :value="spec.format"
            />
          </el-option-group>
          <el-option-group label="结构化交换格式">
            <el-option
              v-for="spec in structuredExtractors"
              :key="spec.format"
              :label="spec.label"
              :value="spec.format"
            />
          </el-option-group>
          <el-option-group label="强类型代码模型">
            <el-option
              v-for="spec in codeExtractors"
              :key="spec.format"
              :label="spec.label"
              :value="spec.format"
            />
          </el-option-group>
        </el-select>

        <el-tooltip
          :disabled="exportAllowed"
          content="当前实例未开放数据导出或复制权限"
          placement="top"
        >
          <span>
            <el-button
              size="small"
              type="primary"
              plain
              :disabled="!exportAllowed || rows.length === 0"
              @click="handleCopyExtracted"
            >
              复制提取结果
            </el-button>
          </span>
        </el-tooltip>

        <el-tooltip
          :disabled="exportAllowed"
          content="当前实例未开放数据导出权限"
          placement="top"
        >
          <span>
            <el-button
              size="small"
              plain
              :disabled="!exportAllowed || rows.length === 0"
              @click="handleDownloadExtracted"
            >
              下载文件
            </el-button>
          </span>
        </el-tooltip>

        <el-button size="small" link @click="showPreviewDrawer = true">
          预览提取文本
        </el-button>

        <el-button v-if="showCloseButton" size="small" plain @click="emit('close')">
          返回标准网格
        </el-button>
      </div>
    </div>

    <div v-if="activeOriginInfo" class="wtp-origin-strip">
      <span>
        已定位反向坐标：转置格子 <code>(字段行 #{{ activeOriginInfo.fieldRowIdx + 1 }}, 记录列 #{{ activeOriginInfo.recordColIdx + 1 }})</code>
        → 原始结果集 <b>第 {{ activeOriginInfo.originalRowIdx + 1 }} 行</b> · 字段 <code>{{ activeOriginInfo.colName }}</code>
      </span>
      <el-button size="small" link type="primary" @click="handleEmitInspectOrigin">
        打开单元格详情 / JSON 树 →
      </el-button>
    </div>

    <div
      v-if="matrix.recordColumns.length === 0 || matrix.rows.length === 0"
      class="wtp-empty"
    >
      <el-empty
        :description="diffOnly && matrix.totalFieldCount > 0 ? '当前对比记录在所有字段上值完全一致（无差异字段）' : '暂无可转置的结果数据'"
        :image-size="52"
      />
    </div>

    <div
      v-else
      class="wtp-table-wrapper"
      tabindex="0"
      role="region"
      aria-label="行列转置对比表格区域"
    >
      <table class="wtp-table">
        <thead>
          <tr>
            <th scope="col" class="wtp-th wtp-field-col wtp-sticky-corner">
              字段名 (Field)
            </th>
            <th scope="col" class="wtp-th wtp-diff-col wtp-sticky-diff">
              差异状态
            </th>
            <th
              v-for="rec in matrix.recordColumns"
              :key="`rc-${rec.recordColIdx}`"
              scope="col"
              class="wtp-th wtp-rec-col"
            >
              {{ rec.label }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="fieldRow in matrix.rows"
            :key="`fr-${fieldRow.fieldName}`"
            class="wtp-tr"
            :class="{ 'is-diff-row': fieldRow.hasDiff }"
          >
            <th scope="row" class="wtp-row-head wtp-field-col">
              <span class="wtp-field-name" :title="fieldRow.fieldName">{{ fieldRow.fieldName }}</span>
            </th>
            <td class="wtp-td wtp-diff-col wtp-sticky-diff-cell">
              <el-tag
                size="small"
                :type="fieldRow.hasDiff ? 'warning' : 'info'"
                :effect="fieldRow.hasDiff ? 'dark' : 'plain'"
              >
                {{ fieldRow.hasDiff ? `差异 (${fieldRow.distinctCount})` : '一致' }}
              </el-tag>
            </td>
            <td
              v-for="(val, recIdx) in fieldRow.values"
              :key="`cell-${fieldRow.fieldName}-${recIdx}`"
              class="wtp-td wtp-val-cell"
              :class="{
                'is-selected':
                  activeOriginInfo?.fieldRowIdx === fieldRow.fieldRowIdx &&
                  activeOriginInfo?.recordColIdx === recIdx,
                'is-null': isValNull(val)
              }"
              @click="handleSelectTransposedCell(fieldRow.fieldRowIdx, recIdx, val)"
            >
              <span v-if="isValNull(val)" class="wtp-null-badge">&lt;NULL&gt;</span>
              <span v-else class="wtp-cell-text" :title="formatCell(val)">{{ formatCell(val) }}</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <el-drawer
      v-model="showPreviewDrawer"
      :title="`自定义数据提取预览 · ${activeExtractorSpec.label}`"
      size="min(640px, 92vw)"
      append-to-body
    >
      <div class="wtp-drawer-head">
        <span class="wtp-drawer-desc">{{ activeExtractorSpec.description }}</span>
        <div class="wtp-drawer-btns">
          <el-button size="small" type="primary" :disabled="!exportAllowed" @click="handleCopyExtracted">
            复制全部
          </el-button>
          <el-button size="small" plain :disabled="!exportAllowed" @click="handleDownloadExtracted">
            下载 .{{ activeExtractorSpec.fileExt }}
          </el-button>
        </div>
      </div>
      <pre class="wtp-extract-pre">{{ extractedPreviewText }}</pre>
    </el-drawer>
  </section>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { embedBlindWatermark } from '../../utils/blindWatermark'
import {
  CUSTOM_DATA_EXTRACTOR_SPECS,
  extractDataWithFormat,
  transposeResultGrid,
  type CustomDataExtractorFormat,
  type ZenithGridRow
} from '../../utils/zenithWorkbenchTools'

const props = withDefaults(
  defineProps<{
    columns: string[]
    rows: ZenithGridRow[]
    tableNameHint?: string
    exportAllowed?: boolean
    watermarkUser?: string
    watermarkTenant?: string
    showCloseButton?: boolean
  }>(),
  {
    tableNameHint: 'QueryResult',
    exportAllowed: true,
    watermarkUser: '',
    watermarkTenant: '1',
    showCloseButton: true
  }
)

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'inspect-origin', payload: { originalRowIdx: number; colName: string; rawValue: unknown }): void
}>()

const diffOnly = ref(false)
const maxRecords = ref(25)
const selectedExtractor = ref<CustomDataExtractorFormat>('confluence_wiki')
const showPreviewDrawer = ref(false)
const activeOriginInfo = ref<{
  fieldRowIdx: number
  recordColIdx: number
  originalRowIdx: number
  colName: string
  rawValue: unknown
} | null>(null)

const markupExtractors = computed(() =>
  CUSTOM_DATA_EXTRACTOR_SPECS.filter((s) => s.category === 'markup')
)
const structuredExtractors = computed(() =>
  CUSTOM_DATA_EXTRACTOR_SPECS.filter((s) => s.category === 'structured')
)
const codeExtractors = computed(() =>
  CUSTOM_DATA_EXTRACTOR_SPECS.filter((s) => s.category === 'code')
)

const activeExtractorSpec = computed(
  () =>
    CUSTOM_DATA_EXTRACTOR_SPECS.find((s) => s.format === selectedExtractor.value) ||
    CUSTOM_DATA_EXTRACTOR_SPECS[0]
)

const matrix = computed(() =>
  transposeResultGrid(props.columns, props.rows, {
    diffOnly: diffOnly.value,
    maxRecords: maxRecords.value,
    treatStringNull: true
  })
)

const extractedPreviewText = computed(() =>
  extractDataWithFormat(selectedExtractor.value, props.columns, props.rows, {
    tableName: props.tableNameHint || 'QueryResult',
    treatStringNull: true,
    rowLimit: 200
  })
)

const isValNull = (val: unknown): boolean => val === null || val === undefined || val === 'NULL'

const formatCell = (val: unknown): string => {
  if (isValNull(val)) return 'NULL'
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val).replace(/\r?\n/g, ' ↵ ')
}

const handleSelectTransposedCell = (fieldRowIdx: number, recordColIdx: number, rawValue: unknown) => {
  const origin = matrix.value.mapCellToOriginal(fieldRowIdx, recordColIdx)
  if (!origin) return
  activeOriginInfo.value = {
    fieldRowIdx,
    recordColIdx,
    originalRowIdx: origin.originalRowIdx,
    colName: origin.colName,
    rawValue
  }
}

const handleEmitInspectOrigin = () => {
  if (!activeOriginInfo.value) return
  emit('inspect-origin', {
    originalRowIdx: activeOriginInfo.value.originalRowIdx,
    colName: activeOriginInfo.value.colName,
    rawValue: activeOriginInfo.value.rawValue
  })
}

const writeTextClipboard = async (text: string): Promise<boolean> => {
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // fallback
  }
  if (typeof document === 'undefined') return false
  const ta = document.createElement('textarea')
  ta.value = text
  ta.setAttribute('readonly', '')
  ta.style.cssText = 'position:fixed;inset-block-start:-9999px;opacity:0'
  document.body.appendChild(ta)
  ta.select()
  try {
    return document.execCommand('copy')
  } finally {
    ta.remove()
  }
}

const handleCopyExtracted = async () => {
  if (!props.exportAllowed) {
    ElMessage.warning('当前实例未开放数据导出或复制权限')
    return
  }
  const content = extractDataWithFormat(selectedExtractor.value, props.columns, props.rows, {
    tableName: props.tableNameHint || 'QueryResult',
    treatStringNull: true
  })
  const watermarked = embedBlindWatermark(content, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: `web_extract_${selectedExtractor.value}`
  })
  const ok = await writeTextClipboard(watermarked)
  if (ok) {
    ElMessage.success(`已复制为 ${activeExtractorSpec.value.label}（含溯源盲水印）`)
  } else {
    ElMessage.error('写入剪贴板失败')
  }
}

const handleDownloadExtracted = () => {
  if (!props.exportAllowed) {
    ElMessage.warning('当前实例未开放数据导出权限')
    return
  }
  const spec = activeExtractorSpec.value
  const content = extractDataWithFormat(selectedExtractor.value, props.columns, props.rows, {
    tableName: props.tableNameHint || 'QueryResult',
    treatStringNull: true
  })
  const blob = new Blob([content], { type: spec.mimeType })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `${(props.tableNameHint || 'query_result').replace(/[^A-Za-z0-9_-]+/g, '_')}.${spec.fileExt}`
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
  ElMessage.success(`已下载 ${spec.label} 文件`)
}
</script>

<style scoped>
.wtp-root {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-surface);
  overflow: hidden;
}

.wtp-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.wtp-toolbar-left,
.wtp-toolbar-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wtp-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
}

.wtp-origin-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 12px;
  font-size: 12px;
  color: var(--c-text-2);
  background: var(--c-accent-soft);
  border-bottom: 1px solid var(--c-border);
}

.wtp-empty {
  padding: 20px 12px;
}

.wtp-table-wrapper {
  overflow: auto;
  max-inline-size: 100%;
  max-block-size: min(440px, 65vh);
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  outline: none;
}

.wtp-table-wrapper:focus-visible {
  box-shadow: inset 0 0 0 2px var(--c-accent);
}

.wtp-table {
  width: max-content;
  min-width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 12.5px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wtp-table thead {
  position: sticky;
  inset-block-start: 0;
  z-index: 4;
}

.wtp-th {
  padding: 7px 10px;
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-weight: 600;
  text-align: left;
  border-bottom: 1px solid var(--c-border);
  border-right: 1px solid var(--c-border);
  white-space: nowrap;
}

.wtp-field-col {
  width: 170px;
  min-width: 170px;
  max-width: 200px;
}

.wtp-diff-col {
  width: 96px;
  min-width: 96px;
  text-align: center;
}

.wtp-rec-col {
  min-width: 155px;
  max-width: 260px;
}

.wtp-sticky-corner {
  position: sticky;
  inset-inline-start: 0;
  z-index: 6;
}

.wtp-sticky-diff {
  position: sticky;
  inset-inline-start: 170px;
  z-index: 5;
}

.wtp-row-head {
  position: sticky;
  inset-inline-start: 0;
  z-index: 3;
  padding: 6px 10px;
  background: var(--c-surface);
  color: var(--c-text);
  font-weight: 600;
  text-align: left;
  border-bottom: 1px solid var(--c-subtle);
  border-right: 1px solid var(--c-border);
}

.wtp-sticky-diff-cell {
  position: sticky;
  inset-inline-start: 170px;
  z-index: 2;
  background: var(--c-surface);
  border-right: 1px solid var(--c-border);
}

.wtp-tr.is-diff-row .wtp-row-head,
.wtp-tr.is-diff-row .wtp-sticky-diff-cell,
.wtp-tr.is-diff-row .wtp-val-cell {
  background: color-mix(in srgb, var(--c-warning-soft) 60%, var(--c-surface));
}

.wtp-td {
  padding: 6px 10px;
  border-bottom: 1px solid var(--c-subtle);
  border-right: 1px solid var(--c-subtle);
  vertical-align: middle;
}

.wtp-val-cell {
  cursor: pointer;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wtp-val-cell.is-selected {
  box-shadow: inset 0 0 0 2px var(--c-accent);
  background: var(--c-accent-soft) !important;
}

.wtp-field-name {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wtp-null-badge {
  font-style: italic;
  color: var(--c-text-4);
  font-size: 11px;
}

.wtp-drawer-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.wtp-drawer-desc {
  font-size: 12.5px;
  color: var(--c-text-3);
}

.wtp-drawer-btns {
  display: flex;
  gap: 8px;
}

.wtp-extract-pre {
  margin: 0;
  padding: 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  max-block-size: 72vh;
  overflow: auto;
}
</style>
