import type { ComputedRef, Ref } from 'vue'
import { ElMessage } from 'element-plus'
import { embedBlindWatermark } from '../utils/blindWatermark'
import { isHarmonyRuntime, saveFileViaHarmony } from '../utils/harmony'

const PURE_FINITE_NUMBER_RE = /^[+-]?\d+(?:\.\d+)?$/
const CSV_FORMULA_PREFIX_RE = /^[\t\r ]*[=+\-@]/

export function escapeQueryCsvCell(value: unknown): string {
  if (value === null || value === undefined) return ''
  if (typeof value === 'number') {
    return Number.isFinite(value) ? String(value) : ''
  }
  let s = typeof value === 'object' ? JSON.stringify(value) : String(value)
  if (!PURE_FINITE_NUMBER_RE.test(s.trim()) && CSV_FORMULA_PREFIX_RE.test(s)) {
    s = `'${s}`
  }
  return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

export async function copyTextToClipboardSafe(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // fallback below
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.top = '-9999px'
    ta.style.left = '-9999px'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

export function useDataQueryExports(deps: {
  userStore: any
  isQueryExportSupported: ComputedRef<boolean>
  selectedDbName: Ref<string>
  currentTab: ComputedRef<any>
  displayColumns: ComputedRef<string[]>
  displayAllRows: ComputedRef<any[]>
  pagedQueryResultRows: ComputedRef<any[]>
}) {
  const applyCopyBlindWatermark = (plainText: string, sourceTag: string): string => {
    const username = deps.userStore.userInfo?.username || 'anonymous'
    const tenantId = String(deps.userStore.userInfo?.tenantId || '1')
    return embedBlindWatermark(plainText, {
      username,
      tenantId,
      epochSec: Math.floor(Date.now() / 1000),
      sourceTag
    })
  }

  const handleCopyCellValue = async (val: any) => {
    if (!deps.isQueryExportSupported.value) {
      ElMessage.warning('当前实例未开放数据导出/复制权限')
      return
    }
    const text = val === null || val === undefined ? '' : String(val)
    const ok = await copyTextToClipboardSafe(applyCopyBlindWatermark(text, 'web_cell_copy'))
    if (ok) ElMessage.success('已复制单元格内容（已嵌入防泄密溯源盲水印）')
    else ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }

  const handleCopyCurrentPageTsv = async () => {
    if (!deps.isQueryExportSupported.value) {
      ElMessage.warning('当前实例未开放数据导出/复制权限')
      return
    }
    const cols = deps.displayColumns.value
    const rows = deps.pagedQueryResultRows.value
    if (cols.length === 0 || rows.length === 0) {
      ElMessage.warning('当前页暂无可复制的数据')
      return
    }
    const sanitize = (v: any) => (v === null || v === undefined ? '' : String(v).replace(/[\t\r\n]+/g, ' '))
    const headerLine = cols.map(sanitize).join('\t')
    const dataLines = rows.map((row: any) => cols.map((c) => sanitize(row?.[c])).join('\t'))
    const ok = await copyTextToClipboardSafe(
      applyCopyBlindWatermark([headerLine, ...dataLines].join('\n'), 'web_tsv_copy')
    )
    if (ok) ElMessage.success(`已复制当前页 ${rows.length} 行数据 (TSV · 已嵌入溯源盲水印)`)
    else ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }

  const handleCopyRowJson = async (row: any) => {
    if (!deps.isQueryExportSupported.value) {
      ElMessage.warning('当前实例未开放数据导出/复制权限')
      return
    }
    const cols = deps.displayColumns.value.length > 0 ? deps.displayColumns.value : Object.keys(row || {})
    const obj: Record<string, any> = {}
    for (const col of cols) obj[col] = row?.[col]
    const ok = await copyTextToClipboardSafe(applyCopyBlindWatermark(JSON.stringify(obj, null, 2), 'web_json_copy'))
    if (ok) ElMessage.success('已复制当前行 JSON（已嵌入防泄密溯源盲水印）')
    else ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }

  const handleExportCsv = async () => {
    if (!deps.isQueryExportSupported.value) {
      ElMessage.error('当前数据库实例未开启【支持数据导出】权限，严禁导出脱库！')
      return
    }
    const rows = deps.displayAllRows.value
    const cols = deps.displayColumns.value
    if (cols.length === 0 || rows.length === 0) {
      ElMessage.warning('当前窗口暂无查询结果可供导出')
      return
    }
    const headerLine = cols.map((c) => escapeQueryCsvCell(c)).join(',')
    const dataLines = rows.map((r: any) => cols.map((c) => escapeQueryCsvCell(r?.[c])).join(','))
    const csvContent = '\uFEFF' + [headerLine, ...dataLines].join('\n') + '\n'
    const filename = `${deps.selectedDbName.value}_${deps.currentTab.value?.name || 'query'}_${Date.now()}.csv`

    if (isHarmonyRuntime()) {
      try {
        const saved = await saveFileViaHarmony(filename, csvContent, 'text/csv;charset=utf-8;')
        if (saved) ElMessage.success('CSV 数据已保存到本地')
      } catch (err: any) {
        ElMessage.error(err?.message || 'CSV 导出保存失败')
      }
      return
    }

    const blob = new Blob([csvContent], { type: 'text/csv;charset=utf-8;' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    link.click()
    URL.revokeObjectURL(url)
    ElMessage.success('CSV 数据导出成功')
  }

  const handleExportJson = async () => {
    if (!deps.isQueryExportSupported.value) {
      ElMessage.error('当前数据库实例未开启【支持数据导出】权限，严禁导出脱库！')
      return
    }
    const rows = deps.displayAllRows.value
    if (rows.length === 0) {
      ElMessage.warning('当前窗口暂无查询结果可供导出')
      return
    }
    const jsonStr = JSON.stringify(rows, null, 2)
    const filename = `${deps.selectedDbName.value}_${deps.currentTab.value?.name || 'query'}_${Date.now()}.json`

    if (isHarmonyRuntime()) {
      try {
        const saved = await saveFileViaHarmony(filename, jsonStr, 'application/json;charset=utf-8;')
        if (saved) ElMessage.success('JSON 数据已保存到本地')
      } catch (err: any) {
        ElMessage.error(err?.message || 'JSON 导出保存失败')
      }
      return
    }

    const blob = new Blob([jsonStr], { type: 'application/json;charset=utf-8;' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    link.click()
    URL.revokeObjectURL(url)
    ElMessage.success('JSON 数据导出成功')
  }

  return {
    handleCopyCellValue,
    handleCopyCurrentPageTsv,
    handleCopyRowJson,
    handleExportCsv,
    handleExportJson
  }
}
