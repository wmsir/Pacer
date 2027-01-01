// Pure TypeScript SQL Notebook engine: cell chaining, SVG charts, .pacer-nb.json I/O & HTML reports.
// Zero relative runtime imports so Node native test runner can import directly.

export type NotebookCellKind = 'markdown' | 'sql';
export type NotebookChartType = 'none' | 'bar' | 'line' | 'pie';

export interface NotebookChartConfig {
  type: NotebookChartType;
  labelColumn: string;
  valueColumn: string;
  title?: string;
}

export interface NotebookPinnedSnapshot {
  capturedAt: string;
  columns: string[];
  rows: Record<string, unknown>[];
  rowCount: number;
  durationMs: number;
  engineUsed?: string;
}

export interface SqlNotebookCell {
  id: string;
  kind: NotebookCellKind;
  alias: string;
  title: string;
  profileId: string;
  dbName: string;
  content: string;
  useAnalyticalChain: boolean;
  chart: NotebookChartConfig;
  pinnedSnapshot?: NotebookPinnedSnapshot | null;
}

export interface SqlNotebookDoc {
  schemaVersion: 'pacer-notebook/v1';
  id: string;
  title: string;
  description: string;
  updatedAt: string;
  cells: SqlNotebookCell[];
}

export interface NotebookCellRunSummary {
  cellId: string;
  alias: string;
  columns: string[];
  rows: Record<string, unknown>[];
  rowCount: number;
  durationMs: number;
  engineUsed: string;
  error?: string | null;
}

export interface NotebookPipelineSpecItem {
  cellId: string;
  alias: string;
  profileId: string;
  dbName: string;
  sql: string;
  useAnalyticalChain: boolean;
}

export interface NotebookSvgChartResult {
  hasData: boolean;
  svg: string;
  pointCount: number;
  seriesLabel: string;
}

const CHART_PALETTE = [
  '#3574f0',
  '#10b981',
  '#f59e0b',
  '#8b5cf6',
  '#ef4444',
  '#06b6d4',
  '#ec4899',
  '#84cc16',
];

export function escapeNotebookHtml(text: string): string {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

export function normalizeCellAlias(raw: string, fallbackIndex: number): string {
  const cleaned = String(raw || '')
    .trim()
    .replace(/[^A-Za-z0-9_]/g, '_')
    .replace(/^_+|_+$/g, '');
  if (!cleaned) return `cell_${fallbackIndex + 1}`;
  if (/^\d/.test(cleaned)) return `c_${cleaned}`;
  return cleaned;
}

/**
 * Detect upstream analytical cell references in a SQL cell.
 * Recognizes both `$cell_1` explicit placeholders and `FROM cell_1` / `JOIN cell_1`
 * when matched against known upstream aliases.
 */
export function extractNotebookCellReferences(
  sql: string,
  knownAliases: string[] = [],
): string[] {
  const text = String(sql ?? '');
  const found = new Set<string>();

  // Explicit $alias references (e.g., SELECT * FROM $cell_1 JOIN $orders_raw)
  const dollarRe = /\$([A-Za-z_][A-Za-z0-9_]*)/g;
  let m: RegExpExecArray | null;
  while ((m = dollarRe.exec(text)) !== null) {
    found.add(m[1]);
  }

  // Known upstream cell alias used as table identifier after FROM / JOIN
  const knownLower = new Map<string, string>();
  for (const a of knownAliases) {
    const trimmed = a.trim();
    if (trimmed) knownLower.set(trimmed.toLowerCase(), trimmed);
  }
  const tableRefRe = /\b(?:FROM|JOIN)\s+[`"\[]?([A-Za-z_][A-Za-z0-9_]*)[`"\]]?/gi;
  while ((m = tableRefRe.exec(text)) !== null) {
    const ident = m[1];
    const matched = knownLower.get(ident.toLowerCase());
    if (matched) {
      found.add(matched);
    } else if (/^cell_\d+$/i.test(ident)) {
      found.add(ident);
    }
  }

  return Array.from(found);
}

/**
 * Convert Notebook SQL cells into ordered `notebookExecutePipeline` specs.
 * Automatically marks cells that reference upstream `$cell_*` / alias tables with `useAnalyticalChain: true`.
 */
export function buildNotebookPipelineSpecs(
  cells: SqlNotebookCell[],
  defaultProfileId: string,
  defaultDbName: string,
): NotebookPipelineSpecItem[] {
  const specs: NotebookPipelineSpecItem[] = [];
  const upstreamAliases: string[] = [];

  for (let i = 0; i < cells.length; i += 1) {
    const cell = cells[i];
    if (cell.kind !== 'sql') continue;
    const sql = cell.content.trim();
    if (!sql) continue;
    const alias = normalizeCellAlias(cell.alias, specs.length);
    const refs = extractNotebookCellReferences(sql, upstreamAliases);
    specs.push({
      cellId: cell.id,
      alias,
      profileId: cell.profileId || defaultProfileId,
      dbName: cell.dbName || defaultDbName,
      sql,
      useAnalyticalChain: Boolean(cell.useAnalyticalChain || refs.length > 0),
    });
    upstreamAliases.push(alias);
  }

  return specs;
}

export function createDefaultSqlNotebook(
  profileId = '',
  dbName = '',
): SqlNotebookDoc {
  const now = new Date().toISOString();
  return {
    schemaVersion: 'pacer-notebook/v1',
    id: `nb-${Date.now().toString(36)}`,
    title: '多库联动交互式 SQL 分析笔记',
    description: '支持 Markdown 说明、跨数据源 SQL 单元、$cell_1 链式关联分析与内联图表报告导出',
    updatedAt: now,
    cells: [
      {
        id: 'cell-md-1',
        kind: 'markdown',
        alias: 'intro',
        title: '分析背景与口径说明',
        profileId: '',
        dbName: '',
        content:
          '## 业务核心指标分析\n\n本笔记本串联上游业务明细与汇总分析：\n- **cell_1**：拉取源库核心明细数据\n- **cell_2**：引用 `$cell_1` 进行二次聚合与排行分析',
        useAnalyticalChain: false,
        chart: { type: 'none', labelColumn: '', valueColumn: '' },
      },
      {
        id: 'cell-sql-1',
        kind: 'sql',
        alias: 'cell_1',
        title: '步骤 1：源库明细采样',
        profileId,
        dbName,
        content: "SELECT '华东' AS region, 1280 AS orders, 98500 AS amount\nUNION ALL SELECT '华南', 940, 74200\nUNION ALL SELECT '华北', 1120, 86400\nUNION ALL SELECT '西南', 680, 51900;",
        useAnalyticalChain: false,
        chart: { type: 'bar', labelColumn: 'region', valueColumn: 'amount', title: '区域交易额对比' },
      },
      {
        id: 'cell-sql-2',
        kind: 'sql',
        alias: 'cell_2',
        title: '步骤 2：引用 $cell_1 链式聚合',
        profileId,
        dbName,
        content:
          'SELECT region, orders, amount, ROUND(amount * 1.0 / NULLIF(orders, 0), 2) AS avg_order_value\nFROM $cell_1\nORDER BY amount DESC;',
        useAnalyticalChain: true,
        chart: { type: 'line', labelColumn: 'region', valueColumn: 'avg_order_value', title: '区域客单价趋势' },
      },
    ],
  };
}

export function serializePacerNotebook(doc: SqlNotebookDoc): string {
  const normalized: SqlNotebookDoc = {
    schemaVersion: 'pacer-notebook/v1',
    id: doc.id || `nb-${Date.now().toString(36)}`,
    title: doc.title || '未命名 SQL 笔记本',
    description: doc.description || '',
    updatedAt: new Date().toISOString(),
    cells: doc.cells.map((c, idx) => ({
      id: c.id || `cell-${idx + 1}`,
      kind: c.kind === 'markdown' ? 'markdown' : 'sql',
      alias: normalizeCellAlias(c.alias, idx),
      title: c.title || `单元 ${idx + 1}`,
      profileId: c.profileId || '',
      dbName: c.dbName || '',
      content: c.content ?? '',
      useAnalyticalChain: Boolean(c.useAnalyticalChain),
      chart: {
        type:
          c.chart?.type === 'bar' || c.chart?.type === 'line' || c.chart?.type === 'pie'
            ? c.chart.type
            : 'none',
        labelColumn: c.chart?.labelColumn ?? '',
        valueColumn: c.chart?.valueColumn ?? '',
        title: c.chart?.title ?? '',
      },
      pinnedSnapshot: c.pinnedSnapshot ?? null,
    })),
  };
  return JSON.stringify(normalized, null, 2);
}

export function parsePacerNotebook(rawText: string): SqlNotebookDoc {
  const parsed = JSON.parse(rawText) as Record<string, unknown>;
  if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.cells)) {
    throw new Error('无效的 .pacer-nb.json 笔记本文件：缺少 cells 数组');
  }
  const cells: SqlNotebookCell[] = parsed.cells.map((rawCell, idx) => {
    const obj = (rawCell && typeof rawCell === 'object' ? rawCell : {}) as Record<string, unknown>;
    const rawChart = (obj.chart && typeof obj.chart === 'object'
      ? obj.chart
      : {}) as Record<string, unknown>;
    const chartType =
      rawChart.type === 'bar' || rawChart.type === 'line' || rawChart.type === 'pie'
        ? rawChart.type
        : 'none';
    const rawSnap = obj.pinnedSnapshot;
    let pinnedSnapshot: NotebookPinnedSnapshot | null = null;
    if (rawSnap && typeof rawSnap === 'object') {
      const s = rawSnap as Record<string, unknown>;
      if (Array.isArray(s.columns) && Array.isArray(s.rows)) {
        pinnedSnapshot = {
          capturedAt: typeof s.capturedAt === 'string' ? s.capturedAt : new Date().toISOString(),
          columns: s.columns.map(String),
          rows: s.rows as Record<string, unknown>[],
          rowCount: typeof s.rowCount === 'number' ? s.rowCount : s.rows.length,
          durationMs: typeof s.durationMs === 'number' ? s.durationMs : 0,
          engineUsed: typeof s.engineUsed === 'string' ? s.engineUsed : undefined,
        };
      }
    }
    return {
      id: typeof obj.id === 'string' && obj.id.trim() ? obj.id : `cell-${idx + 1}`,
      kind: obj.kind === 'markdown' ? 'markdown' : 'sql',
      alias: normalizeCellAlias(typeof obj.alias === 'string' ? obj.alias : `cell_${idx + 1}`, idx),
      title: typeof obj.title === 'string' && obj.title.trim() ? obj.title : `单元 ${idx + 1}`,
      profileId: typeof obj.profileId === 'string' ? obj.profileId : '',
      dbName: typeof obj.dbName === 'string' ? obj.dbName : '',
      content: typeof obj.content === 'string' ? obj.content : '',
      useAnalyticalChain: Boolean(obj.useAnalyticalChain),
      chart: {
        type: chartType,
        labelColumn: typeof rawChart.labelColumn === 'string' ? rawChart.labelColumn : '',
        valueColumn: typeof rawChart.valueColumn === 'string' ? rawChart.valueColumn : '',
        title: typeof rawChart.title === 'string' ? rawChart.title : '',
      },
      pinnedSnapshot,
    };
  });

  return {
    schemaVersion: 'pacer-notebook/v1',
    id: typeof parsed.id === 'string' && parsed.id.trim() ? parsed.id : `nb-${Date.now().toString(36)}`,
    title: typeof parsed.title === 'string' && parsed.title.trim() ? parsed.title : '导入的 SQL 笔记本',
    description: typeof parsed.description === 'string' ? parsed.description : '',
    updatedAt: typeof parsed.updatedAt === 'string' ? parsed.updatedAt : new Date().toISOString(),
    cells,
  };
}

function toFiniteNumber(val: unknown): number | null {
  if (typeof val === 'number' && Number.isFinite(val)) return val;
  if (typeof val === 'string' && val.trim() !== '') {
    const n = Number(val.replace(/,/g, '').trim());
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

function inferChartColumns(
  columns: string[],
  rows: Record<string, unknown>[],
  config: NotebookChartConfig,
): { labelCol: string; valueCol: string } {
  let labelCol = config.labelColumn && columns.includes(config.labelColumn) ? config.labelColumn : '';
  let valueCol = config.valueColumn && columns.includes(config.valueColumn) ? config.valueColumn : '';

  if (!valueCol) {
    for (const c of columns) {
      if (rows.some((r) => toFiniteNumber(r[c]) !== null)) {
        valueCol = c;
        break;
      }
    }
  }
  if (!labelCol) {
    labelCol = columns.find((c) => c !== valueCol) ?? columns[0] ?? '';
  }
  return { labelCol, valueCol };
}

function formatCompactNum(n: number): string {
  const abs = Math.abs(n);
  if (abs >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`;
  if (abs >= 10_000) return `${(n / 1_000).toFixed(1)}K`;
  return Number.isInteger(n) ? String(n) : n.toFixed(2);
}

/**
 * Generates clean, self-contained inline SVG markup for Bar, Line, or Pie charts.
 */
export function buildNotebookSvgChart(
  columns: string[],
  rows: Record<string, unknown>[],
  config: NotebookChartConfig,
): NotebookSvgChartResult {
  if (config.type === 'none' || columns.length === 0 || rows.length === 0) {
    return { hasData: false, svg: '', pointCount: 0, seriesLabel: '' };
  }

  const { labelCol, valueCol } = inferChartColumns(columns, rows, config);
  if (!valueCol) {
    return { hasData: false, svg: '', pointCount: 0, seriesLabel: '' };
  }

  const points: Array<{ label: string; value: number }> = [];
  for (const row of rows.slice(0, 24)) {
    const v = toFiniteNumber(row[valueCol]);
    if (v === null) continue;
    const rawLabel = row[labelCol];
    const label = rawLabel === null || rawLabel === undefined ? 'NULL' : String(rawLabel);
    points.push({ label: label.length > 14 ? `${label.slice(0, 13)}…` : label, value: v });
  }

  if (points.length === 0) {
    return { hasData: false, svg: '', pointCount: 0, seriesLabel: valueCol };
  }

  const W = 640;
  const H = 230;
  const titleText = config.title?.trim() || `${valueCol} (${labelCol})`;

  if (config.type === 'pie') {
    const positive = points.map((p) => ({ ...p, value: Math.max(0, p.value) })).filter((p) => p.value > 0);
    const total = positive.reduce((acc, p) => acc + p.value, 0);
    if (total <= 0) {
      return { hasData: false, svg: '', pointCount: 0, seriesLabel: valueCol };
    }
    const cx = 140;
    const cy = 122;
    const r = 82;
    let angle = -Math.PI / 2;
    const slices: string[] = [];
    const legends: string[] = [];
    positive.slice(0, 10).forEach((pt, idx) => {
      const frac = pt.value / total;
      const sweep = frac * Math.PI * 2;
      const x1 = cx + r * Math.cos(angle);
      const y1 = cy + r * Math.sin(angle);
      angle += sweep;
      const x2 = cx + r * Math.cos(angle);
      const y2 = cy + r * Math.sin(angle);
      const color = CHART_PALETTE[idx % CHART_PALETTE.length];
      if (positive.length === 1 || frac >= 0.9999) {
        slices.push(`<circle cx="${cx}" cy="${cy}" r="${r}" fill="${color}" />`);
      } else {
        const largeArc = sweep > Math.PI ? 1 : 0;
        slices.push(
          `<path d="M ${cx} ${cy} L ${x1.toFixed(1)} ${y1.toFixed(1)} A ${r} ${r} 0 ${largeArc} 1 ${x2.toFixed(1)} ${y2.toFixed(1)} Z" fill="${color}" stroke="#ffffff" stroke-width="1.2"><title>${escapeNotebookHtml(pt.label)}: ${pt.value}</title></path>`,
        );
      }
      const ly = 42 + idx * 18;
      legends.push(
        `<rect x="268" y="${ly - 9}" width="10" height="10" rx="2" fill="${color}" />` +
          `<text x="284" y="${ly}" font-size="11" fill="currentColor">${escapeNotebookHtml(pt.label)} · ${formatCompactNum(pt.value)} (${(frac * 100).toFixed(1)}%)</text>`,
      );
    });
    const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="230" role="img" aria-label="${escapeNotebookHtml(titleText)}">` +
      `<text x="16" y="22" font-size="12.5" font-weight="600" fill="currentColor">${escapeNotebookHtml(titleText)}</text>` +
      slices.join('') +
      legends.join('') +
      `</svg>`;
    return { hasData: true, svg, pointCount: positive.length, seriesLabel: valueCol };
  }

  // Bar & Line charts share Cartesian axis frame
  const padL = 56;
  const padR = 20;
  const padT = 34;
  const padB = 40;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const vals = points.map((p) => p.value);
  const rawMax = Math.max(...vals, 0);
  const rawMin = Math.min(...vals, 0);
  const span = rawMax - rawMin || 1;
  const yOf = (v: number) => padT + plotH - ((v - rawMin) / span) * plotH;
  const zeroY = yOf(0);

  const gridLines: string[] = [];
  for (let t = 0; t <= 4; t += 1) {
    const gv = rawMin + (span * t) / 4;
    const gy = yOf(gv);
    gridLines.push(
      `<line x1="${padL}" y1="${gy.toFixed(1)}" x2="${W - padR}" y2="${gy.toFixed(1)}" stroke="currentColor" stroke-opacity="0.12" stroke-dasharray="3,3" />` +
        `<text x="${padL - 8}" y="${(gy + 4).toFixed(1)}" text-anchor="end" font-size="10" fill="currentColor" fill-opacity="0.7">${formatCompactNum(gv)}</text>`,
    );
  }

  const shapes: string[] = [];
  const xLabels: string[] = [];
  const stepX = plotW / Math.max(1, points.length);

  if (config.type === 'bar') {
    const barW = Math.max(10, Math.min(44, stepX * 0.62));
    points.forEach((pt, idx) => {
      const cx = padL + stepX * idx + stepX / 2;
      const yVal = yOf(pt.value);
      const topY = Math.min(yVal, zeroY);
      const bh = Math.max(2, Math.abs(zeroY - yVal));
      const color = CHART_PALETTE[idx % CHART_PALETTE.length];
      shapes.push(
        `<rect x="${(cx - barW / 2).toFixed(1)}" y="${topY.toFixed(1)}" width="${barW.toFixed(1)}" height="${bh.toFixed(1)}" rx="3" fill="${color}"><title>${escapeNotebookHtml(pt.label)}: ${pt.value}</title></rect>` +
          `<text x="${cx.toFixed(1)}" y="${(topY - 4).toFixed(1)}" text-anchor="middle" font-size="9.5" fill="currentColor" fill-opacity="0.8">${formatCompactNum(pt.value)}</text>`,
      );
      xLabels.push(
        `<text x="${cx.toFixed(1)}" y="${H - 14}" text-anchor="middle" font-size="10" fill="currentColor" fill-opacity="0.78">${escapeNotebookHtml(pt.label)}</text>`,
      );
    });
  } else {
    // Line chart
    const coords = points.map((pt, idx) => {
      const cx =
        points.length === 1
          ? padL + plotW / 2
          : padL + (plotW * idx) / (points.length - 1);
      return { cx, cy: yOf(pt.value), pt };
    });
    const pathD = coords
      .map((c, idx) => `${idx === 0 ? 'M' : 'L'} ${c.cx.toFixed(1)} ${c.cy.toFixed(1)}`)
      .join(' ');
    const areaD =
      `${pathD} L ${coords[coords.length - 1].cx.toFixed(1)} ${zeroY.toFixed(1)} L ${coords[0].cx.toFixed(1)} ${zeroY.toFixed(1)} Z`;
    shapes.push(`<path d="${areaD}" fill="#3574f0" fill-opacity="0.14" />`);
    shapes.push(`<path d="${pathD}" fill="none" stroke="#3574f0" stroke-width="2.2" stroke-linejoin="round" />`);
    coords.forEach(({ cx, cy, pt }) => {
      shapes.push(
        `<circle cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="3.8" fill="#3574f0" stroke="#ffffff" stroke-width="1.4"><title>${escapeNotebookHtml(pt.label)}: ${pt.value}</title></circle>` +
          `<text x="${cx.toFixed(1)}" y="${(cy - 8).toFixed(1)}" text-anchor="middle" font-size="9.5" fill="currentColor" fill-opacity="0.82">${formatCompactNum(pt.value)}</text>`,
      );
      xLabels.push(
        `<text x="${cx.toFixed(1)}" y="${H - 14}" text-anchor="middle" font-size="10" fill="currentColor" fill-opacity="0.78">${escapeNotebookHtml(pt.label)}</text>`,
      );
    });
  }

  const svg =
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="230" role="img" aria-label="${escapeNotebookHtml(titleText)}">` +
    `<text x="${padL}" y="20" font-size="12.5" font-weight="600" fill="currentColor">${escapeNotebookHtml(titleText)}</text>` +
    gridLines.join('') +
    `<line x1="${padL}" y1="${zeroY.toFixed(1)}" x2="${W - padR}" y2="${zeroY.toFixed(1)}" stroke="currentColor" stroke-opacity="0.32" />` +
    shapes.join('') +
    xLabels.join('') +
    `</svg>`;

  return { hasData: true, svg, pointCount: points.length, seriesLabel: valueCol };
}

/**
 * Lightweight, XSS-safe Markdown renderer for narrative cells and exported HTML reports.
 */
export function renderSimpleMarkdownToSafeHtml(markdown: string): string {
  const lines = String(markdown ?? '').replace(/\r\n/g, '\n').split('\n');
  const out: string[] = [];
  let inList = false;
  let inCode = false;
  const codeLines: string[] = [];

  const formatInline = (raw: string): string => {
    let s = escapeNotebookHtml(raw);
    s = s.replace(/`([^`]+)`/g, '<code>$1</code>');
    s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    s = s.replace(/\*([^*]+)\*/g, '<em>$1</em>');
    return s;
  };

  for (const line of lines) {
    if (line.trim().startsWith('```')) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      if (!inCode) {
        inCode = true;
        codeLines.length = 0;
      } else {
        out.push(`<pre><code>${escapeNotebookHtml(codeLines.join('\n'))}</code></pre>`);
        inCode = false;
      }
      continue;
    }
    if (inCode) {
      codeLines.push(line);
      continue;
    }
    const trimmed = line.trim();
    if (!trimmed) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      continue;
    }
    const heading = trimmed.match(/^(#{1,4})\s+(.+)$/);
    if (heading) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      const lvl = heading[1].length;
      out.push(`<h${lvl}>${formatInline(heading[2])}</h${lvl}>`);
      continue;
    }
    const listItem = trimmed.match(/^[-*]\s+(.+)$/);
    if (listItem) {
      if (!inList) {
        out.push('<ul>');
        inList = true;
      }
      out.push(`<li>${formatInline(listItem[1])}</li>`);
      continue;
    }
    if (trimmed.startsWith('> ')) {
      if (inList) {
        out.push('</ul>');
        inList = false;
      }
      out.push(`<blockquote>${formatInline(trimmed.slice(2))}</blockquote>`);
      continue;
    }
    if (inList) {
      out.push('</ul>');
      inList = false;
    }
    out.push(`<p>${formatInline(trimmed)}</p>`);
  }

  if (inList) out.push('</ul>');
  if (inCode) out.push(`<pre><code>${escapeNotebookHtml(codeLines.join('\n'))}</code></pre>`);
  return out.join('\n');
}

function renderDataTableHtml(columns: string[], rows: Record<string, unknown>[]): string {
  if (columns.length === 0) return '<p class="muted">（无列返回）</p>';
  const ths = columns.map((c) => `<th>${escapeNotebookHtml(c)}</th>`).join('');
  const trs = rows
    .slice(0, 100)
    .map((r) => {
      const tds = columns
        .map((c) => {
          const v = r[c];
          if (v === null || v === undefined) return '<td class="null">NULL</td>';
          return `<td>${escapeNotebookHtml(typeof v === 'object' ? JSON.stringify(v) : String(v))}</td>`;
        })
        .join('');
      return `<tr>${tds}</tr>`;
    })
    .join('');
  const truncNote =
    rows.length > 100 ? `<p class="muted">仅展示前 100 行（共 ${rows.length} 行）</p>` : '';
  return `<div class="tbl-wrap"><table><thead><tr>${ths}</tr></thead><tbody>${trs}</tbody></table></div>${truncNote}`;
}

/**
 * Exports the SQL Notebook (narrative cells, SQL code, charts, run results & pinned snapshots)
 * as a self-contained single-file HTML report.
 */
export function exportNotebookToStandaloneHtml(
  doc: SqlNotebookDoc,
  runResults: Record<string, NotebookCellRunSummary>,
): string {
  const sections = doc.cells
    .map((cell, idx) => {
      if (cell.kind === 'markdown') {
        return `<section class="cell md-cell"><div class="cell-head"><span class="badge">Markdown #${idx + 1}</span><strong>${escapeNotebookHtml(cell.title)}</strong></div><div class="md-body">${renderSimpleMarkdownToSafeHtml(cell.content)}</div></section>`;
      }
      const res = runResults[cell.id];
      const activeCols = res?.columns?.length ? res.columns : (cell.pinnedSnapshot?.columns ?? []);
      const activeRows = res?.rows?.length ? res.rows : (cell.pinnedSnapshot?.rows ?? []);
      const chart = buildNotebookSvgChart(activeCols, activeRows, cell.chart);
      const snapBadge = cell.pinnedSnapshot
        ? `<span class="badge pin">已钉住快照 (${cell.pinnedSnapshot.rowCount} 行 · ${escapeNotebookHtml(cell.pinnedSnapshot.capturedAt)})</span>`
        : '';
      const errHtml = res?.error
        ? `<div class="err-box">${escapeNotebookHtml(res.error)}</div>`
        : '';
      const chartHtml = chart.hasData ? `<div class="chart-box">${chart.svg}</div>` : '';
      const tableHtml = activeCols.length > 0 ? renderDataTableHtml(activeCols, activeRows) : '';
      const meta = res
        ? `${res.rowCount} 行 · ${res.durationMs} ms · ${escapeNotebookHtml(res.engineUsed || 'sql')}`
        : cell.pinnedSnapshot
          ? `来自钉住快照 (${cell.pinnedSnapshot.rowCount} 行)`
          : '未运行';

      return (
        `<section class="cell sql-cell">` +
        `<div class="cell-head"><span class="badge sql">$${escapeNotebookHtml(cell.alias)}</span><strong>${escapeNotebookHtml(cell.title)}</strong>${snapBadge}<span class="meta">${meta}</span></div>` +
        `<pre class="sql-code">${escapeNotebookHtml(cell.content)}</pre>` +
        errHtml +
        chartHtml +
        tableHtml +
        `</section>`
      );
    })
    .join('\n');

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>${escapeNotebookHtml(doc.title)} - Pacer SQL 交互式报告</title>
<style>
  body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", sans-serif; margin: 0; padding: 28px; background: #f4f6fa; color: #1c1e24; line-height: 1.6; }
  .wrap { max-width: 1080px; margin: 0 auto; }
  header { background: #ffffff; border: 1px solid #e2e6ef; border-radius: 12px; padding: 20px 24px; margin-bottom: 18px; }
  header h1 { margin: 0 0 6px; font-size: 22px; }
  header p { margin: 0; color: #5b6375; font-size: 13.5px; }
  .cell { background: #ffffff; border: 1px solid #e2e6ef; border-radius: 12px; padding: 16px 20px; margin-bottom: 14px; }
  .cell-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px; font-size: 13.5px; }
  .badge { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 600; background: #eef2ff; color: #3574f0; }
  .badge.sql { background: #e8f5ee; color: #0f7b4b; font-family: ui-monospace, monospace; }
  .badge.pin { background: #fef3c7; color: #b45309; }
  .meta { margin-left: auto; font-size: 12px; color: #64748b; }
  .sql-code { margin: 0 0 12px; padding: 12px; border-radius: 8px; background: #1e2028; color: #e2e8f0; font-family: ui-monospace, Consolas, monospace; font-size: 12.5px; overflow-x: auto; }
  .chart-box { margin: 12px 0; padding: 10px; border: 1px solid #e6eaf2; border-radius: 8px; background: #fafbfe; color: #1c1e24; }
  .tbl-wrap { overflow-x: auto; border: 1px solid #e6eaf2; border-radius: 8px; }
  table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
  th, td { padding: 7px 10px; border-bottom: 1px solid #edf0f6; text-align: left; white-space: nowrap; }
  th { background: #f7f9fc; font-weight: 600; }
  td.null { color: #94a3b8; font-style: italic; }
  .err-box { padding: 10px 12px; border-radius: 8px; background: #fef2f2; color: #b91c1c; font-size: 12.5px; margin-bottom: 10px; }
  .muted { color: #64748b; font-size: 12px; }
  .md-body code { background: #f1f5f9; padding: 1px 5px; border-radius: 4px; font-family: ui-monospace, monospace; font-size: 12px; }
  .md-body blockquote { margin: 8px 0; padding: 6px 12px; border-left: 3px solid #3574f0; background: #f8fafc; color: #475569; }
</style>
</head>
<body>
<div class="wrap">
  <header>
    <h1>${escapeNotebookHtml(doc.title)}</h1>
    <p>${escapeNotebookHtml(doc.description || 'Pacer 交互式 SQL 分析笔记导出报告')} · 导出时间 ${escapeNotebookHtml(new Date().toLocaleString())}</p>
  </header>
  ${sections}
</div>
</body>
</html>`;
}
