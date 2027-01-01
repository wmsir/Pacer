/**
 * 企业级 Web P7 旗舰能力纯工具库
 * 涵盖：SQL Notebook $cell_N 引用链解析与离线 HTML 导出、内联 SVG 柱状/折线/饼图几何计算、
 * 钉住结果集左右并排差异比对、存储空间热力图 Squarified Treemap 布局以及后台标签页结果惰性冻结。
 */

import { markRaw } from 'vue'
import { getGridCellValue, stringifyGridCell, type GridRow } from './webGridTools'

// ==================== 1. SQL Notebook $cell_N 模板引用与离线 HTML 报告 ====================

export interface NotebookCellData {
  id: string
  alias: string
  type: 'MARKDOWN' | 'SQL'
  title: string
  content: string
  instanceId?: number | string | ''
  dbName?: string
  chartType?: 'table' | 'bar' | 'line' | 'pie'
  chartLabelCol?: string
  chartValueCol?: string
  pinnedSnapshot?: boolean
  result?: {
    columns: string[]
    rows: Array<Record<string, unknown>>
    durationMs?: number
    totalRows?: number
    errorMessage?: string
  } | null
}

/**
 * 从 SQL 文本中提取所有 $cell_N 上游结果引用，自动忽略单引号/双引号字符串与 SQL 注释
 */
export function extractCellReferences(sql: string): string[] {
  if (!sql) return []
  const refs: string[] = []
  const seen = new Set<string>()
  let i = 0
  const n = sql.length

  while (i < n) {
    const ch = sql[i]
    const next = sql[i + 1]
    // 单行注释 --
    if (ch === '-' && next === '-') {
      i += 2
      while (i < n && sql[i] !== '\n') i += 1
      continue
    }
    // 块注释 /* ... */
    if (ch === '/' && next === '*') {
      i += 2
      while (i < n - 1 && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1
      i += 2
      continue
    }
    // 字符串字面量 '...' 或 "..."
    if (ch === '\'' || ch === '"') {
      const quote = ch
      i += 1
      while (i < n) {
        if (sql[i] === '\\') {
          i += 2
          continue
        }
        if (sql[i] === quote) {
          if (sql[i + 1] === quote) {
            i += 2
            continue
          }
          i += 1
          break
        }
        i += 1
      }
      continue
    }
    if (ch === '$') {
      const m = /^\$(cell_[A-Za-z0-9_]+)/i.exec(sql.slice(i))
      if (m) {
        const alias = m[1].toLowerCase()
        if (!seen.has(alias)) {
          seen.add(alias)
          refs.push(alias)
        }
        i += m[0].length
        continue
      }
    }
    i += 1
  }
  return refs
}

export function resolveCellTemplatePreview(
  sql: string,
  upstreamResults: Record<string, { columns: string[]; rows: Array<Record<string, unknown>> }>
): { resolvedSql: string; refs: string[]; missingRefs: string[] } {
  const refs = extractCellReferences(sql)
  const missingRefs = refs.filter((alias) => !upstreamResults[alias])
  const resolvedSql = sql.replace(/\$(cell_[A-Za-z0-9_]+)/gi, (full, name: string) => {
    const key = name.toLowerCase()
    const hit = upstreamResults[key]
    if (!hit) return full
    return `/* ${key}: ${hit.rows.length} rows */ ${key}`
  })
  return { resolvedSql, refs, missingRefs }
}

export function escapeHtmlText(val: unknown): string {
  return String(val ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

// ==================== 2. 内联 SVG 柱状 / 折线 / 饼图几何计算 ====================

export interface SvgChartSeriesPoint {
  label: string
  value: number
  color: string
  x: number
  y: number
  width: number
  height: number
  pct: number
  arcPath?: string
}

export interface SvgChartGeometry {
  chartType: 'bar' | 'line' | 'pie'
  width: number
  height: number
  maxValue: number
  minValue: number
  points: SvgChartSeriesPoint[]
  linePath: string
  areaPath: string
}

const CHART_PALETTE = [
  '#2563eb', '#0891b2', '#10b981', '#f59e0b', '#8b5cf6',
  '#ec4899', '#14b8a6', '#f97316', '#6366f1', '#06b6d4'
]

export function buildInlineSvgChartData(
  columns: string[],
  rows: Array<Record<string, unknown>>,
  labelCol: string,
  valueCol: string,
  chartType: 'bar' | 'line' | 'pie',
  width = 580,
  height = 240
): SvgChartGeometry {
  const safeLabelCol = labelCol || columns[0] || ''
  const safeValueCol = valueCol || columns[1] || columns[0] || ''
  const sliced = rows.slice(0, 24)

  const rawItems = sliced.map((r, idx) => {
    const label = stringifyGridCell(r[safeLabelCol]) || `#${idx + 1}`
    const rawNum = Number(r[safeValueCol])
    const value = Number.isFinite(rawNum) ? rawNum : 0
    return { label, value, color: CHART_PALETTE[idx % CHART_PALETTE.length] }
  })

  if (rawItems.length === 0) {
    return {
      chartType,
      width,
      height,
      maxValue: 0,
      minValue: 0,
      points: [],
      linePath: '',
      areaPath: ''
    }
  }

  const maxVal = Math.max(...rawItems.map((d) => d.value), 1)
  const minVal = Math.min(...rawItems.map((d) => d.value), 0)
  const sumAbs = rawItems.reduce((acc, d) => acc + Math.max(0, d.value), 0) || 1

  const padLeft = 44
  const padRight = 18
  const padTop = 22
  const padBottom = 34
  const plotW = Math.max(80, width - padLeft - padRight)
  const plotH = Math.max(60, height - padTop - padBottom)
  const baselineY = padTop + plotH

  if (chartType === 'pie') {
    const cx = Math.round(width * 0.34)
    const cy = Math.round(height * 0.5)
    const radius = Math.max(40, Math.min(cx - 18, cy - 18))
    let startAngle = -Math.PI / 2
    const points: SvgChartSeriesPoint[] = rawItems.map((item) => {
      const val = Math.max(0, item.value)
      const pct = (val / sumAbs) * 100
      const sweep = (val / sumAbs) * Math.PI * 2
      const endAngle = startAngle + Math.max(0.001, sweep)
      const x1 = cx + radius * Math.cos(startAngle)
      const y1 = cy + radius * Math.sin(startAngle)
      const x2 = cx + radius * Math.cos(endAngle)
      const y2 = cy + radius * Math.sin(endAngle)
      const largeArc = sweep > Math.PI ? 1 : 0
      const arcPath =
        sweep >= Math.PI * 1.999
          ? `M ${cx} ${cy - radius} A ${radius} ${radius} 0 1 1 ${cx - 0.01} ${cy - radius} Z`
          : `M ${cx} ${cy} L ${x1.toFixed(2)} ${y1.toFixed(2)} A ${radius} ${radius} 0 ${largeArc} 1 ${x2.toFixed(2)} ${y2.toFixed(2)} Z`
      startAngle = endAngle
      return {
        label: item.label,
        value: item.value,
        color: item.color,
        x: cx,
        y: cy,
        width: radius * 2,
        height: radius * 2,
        pct: Math.round(pct * 10) / 10,
        arcPath
      }
    })
    return {
      chartType,
      width,
      height,
      maxValue: maxVal,
      minValue: minVal,
      points,
      linePath: '',
      areaPath: ''
    }
  }

  const slotW = plotW / rawItems.length
  const barW = Math.max(10, Math.min(44, slotW * 0.62))
  const span = Math.max(1e-9, maxVal - Math.min(0, minVal))

  const points: SvgChartSeriesPoint[] = rawItems.map((item, idx) => {
    const ratio = (item.value - Math.min(0, minVal)) / span
    const barH = Math.max(2, ratio * plotH)
    const cx = padLeft + slotW * idx + slotW / 2
    const y = baselineY - barH
    return {
      label: item.label,
      value: item.value,
      color: item.color,
      x: chartType === 'bar' ? cx - barW / 2 : cx,
      y,
      width: barW,
      height: barH,
      pct: Math.round((Math.max(0, item.value) / sumAbs) * 1000) / 10
    }
  })

  const linePath =
    chartType === 'line' && points.length > 0
      ? points.map((p, idx) => `${idx === 0 ? 'M' : 'L'} ${p.x.toFixed(1)} ${p.y.toFixed(1)}`).join(' ')
      : ''
  const areaPath =
    chartType === 'line' && points.length > 1
      ? `${linePath} L ${points[points.length - 1].x.toFixed(1)} ${baselineY} L ${points[0].x.toFixed(1)} ${baselineY} Z`
      : ''

  return {
    chartType,
    width,
    height,
    maxValue: maxVal,
    minValue: minVal,
    points,
    linePath,
    areaPath
  }
}

export function renderInlineSvgChartMarkup(geom: SvgChartGeometry): string {
  if (geom.points.length === 0) return ''
  if (geom.chartType === 'pie') {
    const slices = geom.points
      .map((p) => `<path d="${p.arcPath || ''}" fill="${p.color}" stroke="#ffffff" stroke-width="1.5"><title>${escapeHtmlText(p.label)}: ${p.value} (${p.pct}%)</title></path>`)
      .join('')
    const legends = geom.points
      .slice(0, 10)
      .map(
        (p, idx) =>
          `<g transform="translate(${Math.round(geom.width * 0.62)}, ${24 + idx * 20})"><rect width="10" height="10" rx="2" fill="${p.color}"/><text x="16" y="9" font-size="11" fill="#334155">${escapeHtmlText(p.label.slice(0, 16))} (${p.pct}%)</text></g>`
      )
      .join('')
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${geom.width} ${geom.height}" width="100%" height="${geom.height}">${slices}${legends}</svg>`
  }
  const axisY = geom.height - 34
  const body =
    geom.chartType === 'bar'
      ? geom.points
          .map(
            (p) =>
              `<rect x="${p.x.toFixed(1)}" y="${p.y.toFixed(1)}" width="${p.width.toFixed(1)}" height="${p.height.toFixed(1)}" rx="3" fill="${p.color}"><title>${escapeHtmlText(p.label)}: ${p.value}</title></rect>`
          )
          .join('')
      : `<path d="${geom.areaPath}" fill="rgba(37,99,235,0.12)"/><path d="${geom.linePath}" fill="none" stroke="#2563eb" stroke-width="2.2"/>` +
        geom.points
          .map(
            (p) =>
              `<circle cx="${p.x.toFixed(1)}" cy="${p.y.toFixed(1)}" r="3.6" fill="#2563eb"><title>${escapeHtmlText(p.label)}: ${p.value}</title></circle>`
          )
          .join('')
  const labels = geom.points
    .map((p) => {
      const lx = geom.chartType === 'bar' ? p.x + p.width / 2 : p.x
      return `<text x="${lx.toFixed(1)}" y="${geom.height - 14}" text-anchor="middle" font-size="10" fill="#64748b">${escapeHtmlText(p.label.slice(0, 10))}</text>`
    })
    .join('')
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${geom.width} ${geom.height}" width="100%" height="${geom.height}"><line x1="40" y1="${axisY}" x2="${geom.width - 14}" y2="${axisY}" stroke="#cbd5e1"/>${body}${labels}</svg>`
}

export function buildNotebookStandaloneHtml(notebook: {
  title: string
  description?: string
  exportedAt?: string
  cells: NotebookCellData[]
}): string {
  const title = escapeHtmlText(notebook.title || 'SQL 交互分析报告')
  const desc = escapeHtmlText(notebook.description || '')
  const ts = escapeHtmlText(notebook.exportedAt || new Date().toLocaleString())

  const cellHtml = notebook.cells
    .map((cell, idx) => {
      const badge = cell.type === 'MARKDOWN' ? '叙事文档块' : `SQL 分析块 · $${escapeHtmlText(cell.alias || `cell_${idx + 1}`)}`
      const snapTag = cell.pinnedSnapshot ? '<span class="pill pill-snap">已固化快照</span>' : ''
      if (cell.type === 'MARKDOWN') {
        const lines = escapeHtmlText(cell.content || '').replace(/\r?\n/g, '<br/>')
        return `<section class="cell"><div class="cell-head"><span class="pill">${badge}</span><strong>${escapeHtmlText(cell.title || `段落 ${idx + 1}`)}</strong>${snapTag}</div><div class="md-body">${lines}</div></section>`
      }

      let resultBlock = '<p class="muted">尚未执行或无返回数据</p>'
      if (cell.result?.errorMessage) {
        resultBlock = `<div class="err-box">${escapeHtmlText(cell.result.errorMessage)}</div>`
      } else if (cell.result && cell.result.columns.length > 0) {
        let chartMarkup = ''
        if (cell.chartType && cell.chartType !== 'table') {
          const geom = buildInlineSvgChartData(
            cell.result.columns,
            cell.result.rows,
            cell.chartLabelCol || cell.result.columns[0],
            cell.chartValueCol || cell.result.columns[1] || cell.result.columns[0],
            cell.chartType
          )
          chartMarkup = `<div class="chart-wrap">${renderInlineSvgChartMarkup(geom)}</div>`
        }
        const ths = cell.result.columns.map((c) => `<th>${escapeHtmlText(c)}</th>`).join('')
        const trs = cell.result.rows
          .slice(0, 200)
          .map(
            (r) =>
              `<tr>${cell.result!.columns.map((c) => `<td>${escapeHtmlText(r[c] ?? 'NULL')}</td>`).join('')}</tr>`
          )
          .join('')
        resultBlock = `${chartMarkup}<div class="tbl-wrap"><table><thead><tr>${ths}</tr></thead><tbody>${trs}</tbody></table></div>`
      }
      return `<section class="cell"><div class="cell-head"><span class="pill pill-sql">${badge}</span><strong>${escapeHtmlText(cell.title || `查询 ${idx + 1}`)}</strong>${snapTag}<span class="muted">${escapeHtmlText(cell.dbName || '')}</span></div><pre class="sql-box">${escapeHtmlText(cell.content || '')}</pre>${resultBlock}</section>`
    })
    .join('\n')

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>${title}</title>
<style>
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:#f8fafc;color:#0f172a;margin:0;padding:24px;}
.wrap{max-width:1040px;margin:0 auto;}
header{background:#ffffff;border:1px solid #e2e8f0;border-radius:12px;padding:18px 22px;margin-bottom:16px;}
h1{margin:0 0 6px;font-size:20px;}
.muted{color:#64748b;font-size:12.5px;}
.cell{background:#ffffff;border:1px solid #e2e8f0;border-radius:10px;padding:14px 18px;margin-bottom:14px;}
.cell-head{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-bottom:10px;}
.pill{display:inline-block;padding:2px 8px;border-radius:999px;font-size:11.5px;background:#e2e8f0;color:#334155;}
.pill-sql{background:#dbeafe;color:#1d4ed8;}
.pill-snap{background:#fef3c7;color:#b45309;}
.sql-box{background:#0f172a;color:#e2e8f0;padding:10px 12px;border-radius:8px;overflow:auto;font-size:12px;margin:0 0 10px;}
.md-body{line-height:1.7;font-size:13.5px;color:#334155;}
.chart-wrap{border:1px solid #e2e8f0;border-radius:8px;padding:8px;margin-bottom:10px;background:#fcfdff;}
.tbl-wrap{overflow:auto;max-height:360px;border:1px solid #e2e8f0;border-radius:8px;}
table{width:100%;border-collapse:collapse;font-size:12px;}
th,td{padding:6px 10px;border-bottom:1px solid #e2e8f0;text-align:left;white-space:nowrap;}
th{background:#f1f5f9;position:sticky;top:0;}
.err-box{background:#fef2f2;border:1px solid #fecaca;color:#b91c1c;padding:8px 10px;border-radius:6px;font-size:12.5px;}
</style>
</head>
<body>
<div class="wrap">
<header>
<h1>${title}</h1>
${desc ? `<p class="muted">${desc}</p>` : ''}
<div class="muted">离线交互分析报告 · 导出时间：${ts} · 共 ${notebook.cells.length} 个分析块</div>
</header>
${cellHtml}
</div>
</body>
</html>`
}

// ==================== 3. 结果集钉住 (Pin) 与左右并排差异比对 ====================

export interface PinnedResultSnapshot {
  id: string
  label: string
  tableName: string
  pinnedAt: string
  columns: string[]
  rows: Array<Record<string, unknown>>
}

export type DiffRowKind = 'SAME' | 'MODIFIED' | 'ADDED' | 'REMOVED'

export interface PinnedDiffCell {
  column: string
  leftValue: string
  rightValue: string
  changed: boolean
}

export interface PinnedDiffRow {
  rowKey: string
  kind: DiffRowKind
  leftIndex: number | null
  rightIndex: number | null
  cells: PinnedDiffCell[]
}

export interface PinnedResultDiffReport {
  columns: string[]
  keyColumn: string | null
  summary: {
    same: number
    modified: number
    added: number
    removed: number
    total: number
  }
  rows: PinnedDiffRow[]
}

function normalizeRowToRecord(row: GridRow, columns: string[]): Record<string, unknown> {
  if (row && !Array.isArray(row) && typeof row === 'object') {
    return row as Record<string, unknown>
  }
  const rec: Record<string, unknown> = {}
  columns.forEach((c, i) => {
    rec[c] = getGridCellValue(row, c, i)
  })
  return rec
}

function cellDisplayForDiff(val: unknown): string {
  if (val === null || val === undefined || val === 'NULL') return '<NULL>'
  return stringifyGridCell(val)
}

export function diffPinnedResultSets(
  pinned: { columns: string[]; rows: GridRow[] },
  current: { columns: string[]; rows: GridRow[] },
  keyColumn?: string | null
): PinnedResultDiffReport {
  const colSet = new Set<string>([...pinned.columns, ...current.columns])
  const columns = Array.from(colSet)
  const useKey = Boolean(keyColumn && pinned.columns.includes(keyColumn) && current.columns.includes(keyColumn))
  const leftRecs = pinned.rows.map((r) => normalizeRowToRecord(r, pinned.columns))
  const rightRecs = current.rows.map((r) => normalizeRowToRecord(r, current.columns))

  const rows: PinnedDiffRow[] = []
  let same = 0
  let modified = 0
  let added = 0
  let removed = 0

  if (useKey && keyColumn) {
    const rightByKey = new Map<string, { idx: number; rec: Record<string, unknown> }[]>()
    rightRecs.forEach((rec, idx) => {
      const k = cellDisplayForDiff(rec[keyColumn])
      const list = rightByKey.get(k) || []
      list.push({ idx, rec })
      rightByKey.set(k, list)
    })

    const matchedRightIndices = new Set<number>()

    leftRecs.forEach((lRec, lIdx) => {
      const k = cellDisplayForDiff(lRec[keyColumn])
      const bucket = rightByKey.get(k)
      const hit = bucket && bucket.length > 0 ? bucket.shift()! : null
      if (!hit) {
        removed += 1
        rows.push({
          rowKey: k,
          kind: 'REMOVED',
          leftIndex: lIdx + 1,
          rightIndex: null,
          cells: columns.map((col) => ({
            column: col,
            leftValue: cellDisplayForDiff(lRec[col]),
            rightValue: '—',
            changed: true
          }))
        })
        return
      }
      matchedRightIndices.add(hit.idx)
      let anyChanged = false
      const cells = columns.map((col) => {
        const lv = cellDisplayForDiff(lRec[col])
        const rv = cellDisplayForDiff(hit.rec[col])
        const changed = lv !== rv
        if (changed) anyChanged = true
        return { column: col, leftValue: lv, rightValue: rv, changed }
      })
      if (anyChanged) modified += 1
      else same += 1
      rows.push({
        rowKey: k,
        kind: anyChanged ? 'MODIFIED' : 'SAME',
        leftIndex: lIdx + 1,
        rightIndex: hit.idx + 1,
        cells
      })
    })

    rightRecs.forEach((rRec, rIdx) => {
      if (matchedRightIndices.has(rIdx)) return
      added += 1
      const k = cellDisplayForDiff(rRec[keyColumn])
      rows.push({
        rowKey: k,
        kind: 'ADDED',
        leftIndex: null,
        rightIndex: rIdx + 1,
        cells: columns.map((col) => ({
          column: col,
          leftValue: '—',
          rightValue: cellDisplayForDiff(rRec[col]),
          changed: true
        }))
      })
    })
  } else {
    const maxLen = Math.max(leftRecs.length, rightRecs.length)
    for (let i = 0; i < maxLen; i += 1) {
      const lRec = leftRecs[i]
      const rRec = rightRecs[i]
      if (lRec && !rRec) {
        removed += 1
        rows.push({
          rowKey: `#${i + 1}`,
          kind: 'REMOVED',
          leftIndex: i + 1,
          rightIndex: null,
          cells: columns.map((col) => ({
            column: col,
            leftValue: cellDisplayForDiff(lRec[col]),
            rightValue: '—',
            changed: true
          }))
        })
      } else if (!lRec && rRec) {
        added += 1
        rows.push({
          rowKey: `#${i + 1}`,
          kind: 'ADDED',
          leftIndex: null,
          rightIndex: i + 1,
          cells: columns.map((col) => ({
            column: col,
            leftValue: '—',
            rightValue: cellDisplayForDiff(rRec[col]),
            changed: true
          }))
        })
      } else if (lRec && rRec) {
        let anyChanged = false
        const cells = columns.map((col) => {
          const lv = cellDisplayForDiff(lRec[col])
          const rv = cellDisplayForDiff(rRec[col])
          const changed = lv !== rv
          if (changed) anyChanged = true
          return { column: col, leftValue: lv, rightValue: rv, changed }
        })
        if (anyChanged) modified += 1
        else same += 1
        rows.push({
          rowKey: `#${i + 1}`,
          kind: anyChanged ? 'MODIFIED' : 'SAME',
          leftIndex: i + 1,
          rightIndex: i + 1,
          cells
        })
      }
    }
  }

  return {
    columns,
    keyColumn: useKey ? keyColumn! : null,
    summary: { same, modified, added, removed, total: rows.length },
    rows
  }
}

// ==================== 4. 表空间存储热力图 Squarified Treemap 布局 ====================

export interface TreemapInputItem {
  id: string
  label: string
  dbName?: string
  sizeMb: number
  bloatPct: number
  rowsCount?: number
  meta?: Record<string, unknown>
}

export interface TreemapRect extends TreemapInputItem {
  x: number
  y: number
  w: number
  h: number
  fillColor: string
}

export function resolveBloatHeatColor(bloatPct: number): string {
  if (bloatPct >= 35) return '#dc2626'
  if (bloatPct >= 20) return '#ea580c'
  if (bloatPct >= 10) return '#d97706'
  if (bloatPct >= 4) return '#0284c7'
  return '#059669'
}

export function computeSquarifiedTreemap(
  items: TreemapInputItem[],
  width = 800,
  height = 340
): TreemapRect[] {
  const valid = items
    .filter((i) => Number.isFinite(i.sizeMb) && i.sizeMb > 0)
    .sort((a, b) => b.sizeMb - a.sizeMb)
  if (valid.length === 0 || width <= 0 || height <= 0) return []

  const totalSize = valid.reduce((acc, it) => acc + it.sizeMb, 0)
  const totalArea = width * height
  const normalized = valid.map((it) => ({
    item: it,
    area: (it.sizeMb / totalSize) * totalArea
  }))

  const rects: TreemapRect[] = []
  let x = 0
  let y = 0
  let remW = width
  let remH = height

  const worstAspect = (row: typeof normalized, sideLen: number): number => {
    if (row.length === 0 || sideLen <= 0) return Number.POSITIVE_INFINITY
    const sum = row.reduce((a, b) => a + b.area, 0)
    const maxA = Math.max(...row.map((r) => r.area))
    const minA = Math.min(...row.map((r) => r.area))
    if (minA <= 0 || sum <= 0) return Number.POSITIVE_INFINITY
    const s2 = sideLen * sideLen
    return Math.max((s2 * maxA) / (sum * sum), (sum * sum) / (s2 * minA))
  }

  const layoutRow = (row: typeof normalized) => {
    const sum = row.reduce((a, b) => a + b.area, 0)
    if (sum <= 0) return
    if (remW >= remH) {
      const stripW = remH > 0 ? sum / remH : 0
      let curY = y
      for (const entry of row) {
        const cellH = stripW > 0 ? entry.area / stripW : 0
        rects.push({
          ...entry.item,
          x: Math.round(x * 100) / 100,
          y: Math.round(curY * 100) / 100,
          w: Math.max(0, Math.round(stripW * 100) / 100),
          h: Math.max(0, Math.round(cellH * 100) / 100),
          fillColor: resolveBloatHeatColor(entry.item.bloatPct)
        })
        curY += cellH
      }
      x += stripW
      remW = Math.max(0, remW - stripW)
    } else {
      const stripH = remW > 0 ? sum / remW : 0
      let curX = x
      for (const entry of row) {
        const cellW = stripH > 0 ? entry.area / stripH : 0
        rects.push({
          ...entry.item,
          x: Math.round(curX * 100) / 100,
          y: Math.round(y * 100) / 100,
          w: Math.max(0, Math.round(cellW * 100) / 100),
          h: Math.max(0, Math.round(stripH * 100) / 100),
          fillColor: resolveBloatHeatColor(entry.item.bloatPct)
        })
        curX += cellW
      }
      y += stripH
      remH = Math.max(0, remH - stripH)
    }
  }

  let currentRow: typeof normalized = []
  for (const entry of normalized) {
    const shortSide = Math.min(remW, remH)
    if (currentRow.length === 0) {
      currentRow.push(entry)
      continue
    }
    const curWorst = worstAspect(currentRow, shortSide)
    const nextWorst = worstAspect([...currentRow, entry], shortSide)
    if (nextWorst <= curWorst) {
      currentRow.push(entry)
    } else {
      layoutRow(currentRow)
      currentRow = [entry]
    }
  }
  if (currentRow.length > 0) {
    layoutRow(currentRow)
  }

  return rects
}

// ==================== 5. 后台标签页结果集惰性冻结 ====================

export function freezeTabResultSnapshot<T>(result: T): T {
  if (!result || typeof result !== 'object') return result
  const rec = result as Record<string, unknown>
  if (Array.isArray(rec.rows)) {
    for (let i = 0; i < rec.rows.length; i += 1) {
      const r = rec.rows[i]
      if (r && typeof r === 'object' && !Object.isFrozen(r)) {
        Object.freeze(r)
      }
    }
    if (!Object.isFrozen(rec.rows)) {
      Object.freeze(rec.rows)
    }
  }
  if (Array.isArray(rec.columns) && !Object.isFrozen(rec.columns)) {
    Object.freeze(rec.columns)
  }
  if (!Object.isFrozen(rec)) {
    Object.freeze(rec)
  }
  return markRaw(result as object) as T
}
