/**
 * Persistent Multi-Chart BI Dashboard Utilities — Storage, Global Parameter Substitution,
 * Pure-SVG Chart Geometry & Printable A4 HTML Report Export.
 *
 * Zero runtime imports so it runs directly under both Vite and Node native test runner.
 */

export type BiChartType = 'kpi' | 'line' | 'bar' | 'dual_axis' | 'pie' | 'funnel' | 'table';

export type BiAutoRefreshSec = 0 | 30 | 60 | 300;

export interface BiGlobalFilter {
  id: string;
  key: string;
  label: string;
  value: string;
  valueType: 'string' | 'number' | 'raw';
}

export interface BiWidgetConfig {
  id: string;
  title: string;
  chartType: BiChartType;
  profileId: string;
  dbName: string;
  sql: string;
  xField: string;
  yFields: string[];
  span: 1 | 2;
  unit?: string;
  stacked?: boolean;
}

export interface BiDashboardConfig {
  id: string;
  name: string;
  description?: string;
  autoRefreshSec: BiAutoRefreshSec;
  globalFilters: BiGlobalFilter[];
  widgets: BiWidgetConfig[];
  updatedAt: number;
}

export interface BiWidgetDataset {
  columns: string[];
  rows: Record<string, unknown>[];
  durationMs?: number;
  refreshedAt?: string;
  error?: string;
}

export interface BiStorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem?(key: string): void;
}

export interface BiParamSubstitutionResult {
  sql: string;
  substitutedCount: number;
  missingKeys: string[];
}

export interface BiKpiSummary {
  primaryValue: number | null;
  formattedValue: string;
  secondaryLabel: string;
  deltaPct: number | null;
  trend: 'up' | 'down' | 'flat';
  sparklineValues: number[];
}

export interface BiChartSeriesPoint {
  xLabel: string;
  value: number;
}

export interface BiPieSlice {
  label: string;
  value: number;
  pct: number;
  color: string;
  startAngle: number;
  endAngle: number;
  pathD: string;
}

export interface BiFunnelStage {
  label: string;
  value: number;
  stepRatePct: number;
  overallRatePct: number;
  color: string;
  widthRatio: number;
}

export const BI_DASHBOARD_STORAGE_KEY = 'pacer.biDashboards.v1';

export const BI_CHART_PALETTE = [
  '#2563eb',
  '#10b981',
  '#f59e0b',
  '#8b5cf6',
  '#ef4444',
  '#06b6d4',
  '#ec4899',
  '#84cc16',
];

export const BI_CHART_TYPE_META: Array<{ type: BiChartType; label: string; desc: string }> = [
  { type: 'kpi', label: 'KPI 指标卡', desc: '核心大数字、环比涨跌与迷你趋势线' },
  { type: 'line', label: '折线趋势图', desc: '支持多指标系列的时间/分类折线对比' },
  { type: 'bar', label: '分组/堆叠柱图', desc: '多系列分组或堆叠柱状对比' },
  { type: 'dual_axis', label: '双轴柱线组合', desc: '左轴柱状指标 + 右轴折线趋势指标' },
  { type: 'pie', label: '环形占比图', desc: '维度占比环形饼图与总计中心' },
  { type: 'funnel', label: '转化漏斗图', desc: '多阶段转化人数与逐级转化率' },
  { type: 'table', label: '明细数据表', desc: '结构化表格展示前 N 行明细数据' },
];

function resolveStorage(explicit?: BiStorageLike | null): BiStorageLike | null {
  if (explicit !== undefined) return explicit;
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch {
    // Ignore restricted storage access
  }
  return null;
}

export function createBiWidget(
  partial: Partial<BiWidgetConfig> = {},
): BiWidgetConfig {
  return {
    id: partial.id || `bi-w-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    title: partial.title || '新建分析图表',
    chartType: partial.chartType || 'bar',
    profileId: partial.profileId || '',
    dbName: partial.dbName || '',
    sql: partial.sql || 'SELECT 1 AS category, 100 AS total_value;',
    xField: partial.xField || '',
    yFields: Array.isArray(partial.yFields) ? [...partial.yFields] : [],
    span: partial.span === 2 ? 2 : 1,
    unit: partial.unit || '',
    stacked: Boolean(partial.stacked),
  };
}

export function createDefaultBiDashboard(
  profileId = '',
  dbName = '',
  name = '核心业务指标看板',
): BiDashboardConfig {
  return {
    id: `bi-dash-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    name,
    description: '支持多图表联动、全局参数筛选与 A4 汇报导出',
    autoRefreshSec: 0,
    globalFilters: [
      { id: 'gf-1', key: 'start_date', label: '开始日期', value: '2026-01-01', valueType: 'string' },
      { id: 'gf-2', key: 'limit_n', label: '采样条数', value: '20', valueType: 'number' },
    ],
    widgets: [
      createBiWidget({
        id: 'bi-w-demo-kpi',
        title: '查询总记录概览',
        chartType: 'kpi',
        profileId,
        dbName,
        sql: "SELECT '当前周期' AS period, 1280 AS metric_value;",
        xField: 'period',
        yFields: ['metric_value'],
        span: 1,
      }),
      createBiWidget({
        id: 'bi-w-demo-trend',
        title: '近 7 日核心指标趋势',
        chartType: 'line',
        profileId,
        dbName,
        sql: [
          "SELECT 'D1' AS dt, 120 AS orders, 98 AS paid",
          "UNION ALL SELECT 'D2', 148, 121",
          "UNION ALL SELECT 'D3', 165, 140",
          "UNION ALL SELECT 'D4', 152, 134",
          "UNION ALL SELECT 'D5', 196, 172",
          "UNION ALL SELECT 'D6', 218, 195",
          "UNION ALL SELECT 'D7', 244, 219;",
        ].join('\n'),
        xField: 'dt',
        yFields: ['orders', 'paid'],
        span: 1,
      }),
    ],
    updatedAt: Date.now(),
  };
}

export function loadBiDashboards(storage?: BiStorageLike | null): BiDashboardConfig[] {
  const store = resolveStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(BI_DASHBOARD_STORAGE_KEY);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    const result: BiDashboardConfig[] = [];
    for (const item of parsed) {
      if (!item || typeof item !== 'object') continue;
      const d = item as Partial<BiDashboardConfig>;
      if (!d.id || !d.name) continue;
      const refresh =
        d.autoRefreshSec === 30 || d.autoRefreshSec === 60 || d.autoRefreshSec === 300
          ? d.autoRefreshSec
          : 0;
      const widgets = Array.isArray(d.widgets)
        ? d.widgets
            .filter((w): w is BiWidgetConfig => Boolean(w && typeof w === 'object' && (w as BiWidgetConfig).id))
            .map((w) =>
              createBiWidget({
                ...w,
                span: w.span === 2 ? 2 : 1,
                yFields: Array.isArray(w.yFields) ? w.yFields.map(String) : [],
              }),
            )
        : [];
      const globalFilters: BiGlobalFilter[] = Array.isArray(d.globalFilters)
        ? d.globalFilters
            .filter((f): f is BiGlobalFilter => Boolean(f && typeof f === 'object' && (f as BiGlobalFilter).key))
            .map((f, idx): BiGlobalFilter => ({
              id: f.id || `gf-${idx + 1}`,
              key: String(f.key).trim(),
              label: String(f.label || f.key),
              value: String(f.value ?? ''),
              valueType:
                f.valueType === 'number'
                  ? 'number'
                  : f.valueType === 'raw'
                    ? 'raw'
                    : 'string',
            }))
        : [];
      result.push({
        id: String(d.id),
        name: String(d.name),
        description: typeof d.description === 'string' ? d.description : '',
        autoRefreshSec: refresh,
        globalFilters,
        widgets,
        updatedAt: typeof d.updatedAt === 'number' ? d.updatedAt : Date.now(),
      });
    }
    return result;
  } catch {
    return [];
  }
}

export function saveBiDashboards(
  dashboards: BiDashboardConfig[],
  storage?: BiStorageLike | null,
): void {
  const store = resolveStorage(storage);
  if (!store) return;
  try {
    store.setItem(BI_DASHBOARD_STORAGE_KEY, JSON.stringify(dashboards));
  } catch {
    // Ignore storage quota errors
  }
}

export function reorderBiWidgets(
  widgets: BiWidgetConfig[],
  fromIndex: number,
  toIndex: number,
): BiWidgetConfig[] {
  if (
    fromIndex < 0 ||
    toIndex < 0 ||
    fromIndex >= widgets.length ||
    toIndex >= widgets.length ||
    fromIndex === toIndex
  ) {
    return [...widgets];
  }
  const next = [...widgets];
  const [moved] = next.splice(fromIndex, 1);
  next.splice(toIndex, 0, moved);
  return next;
}

// ============================================================================
// Global Filter Parameter Extraction & Safe Substitution (:param & {{param}})
// ============================================================================

function isIdentStart(ch: string): boolean {
  return /[A-Za-z_]/.test(ch);
}

function isIdentPart(ch: string): boolean {
  return /[A-Za-z0-9_]/.test(ch);
}

const PURE_NUMBER_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/;

function formatParamSqlValue(
  rawValue: string,
  valueType: 'string' | 'number' | 'raw' | 'auto',
  insideQuotes: boolean,
): string {
  if (insideQuotes) {
    return rawValue.replace(/'/g, "''");
  }
  if (valueType === 'raw') return rawValue;
  if (valueType === 'number') {
    const trimmed = rawValue.trim();
    return PURE_NUMBER_RE.test(trimmed) ? trimmed : '0';
  }
  if (valueType === 'auto' && PURE_NUMBER_RE.test(rawValue.trim())) {
    return rawValue.trim();
  }
  return `'${rawValue.replace(/'/g, "''")}'`;
}

/**
 * Extracts unique `:param` and `{{param}}` placeholder keys from a SQL query,
 * skipping SQL comments, `::type` casts, and `:=` assignments.
 */
export function extractBiSqlParamKeys(sql: string): string[] {
  if (!sql) return [];
  const keys: string[] = [];
  const seen = new Set<string>();
  const addKey = (k: string) => {
    const trimmed = k.trim();
    if (trimmed && !seen.has(trimmed)) {
      seen.add(trimmed);
      keys.push(trimmed);
    }
  };

  let i = 0;
  const n = sql.length;
  let inSingleQuote = false;
  while (i < n) {
    const ch = sql[i];
    const next = sql[i + 1] ?? '';

    if (!inSingleQuote && ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }
    if (!inSingleQuote && ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      continue;
    }
    if (ch === "'") {
      if (inSingleQuote && next === "'") {
        i += 2;
        continue;
      }
      inSingleQuote = !inSingleQuote;
      i += 1;
      continue;
    }
    if (ch === '{' && next === '{') {
      const endIdx = sql.indexOf('}}', i + 2);
      if (endIdx > i + 2) {
        const inner = sql.slice(i + 2, endIdx).trim();
        if (/^[A-Za-z_][A-Za-z0-9_.-]*$/.test(inner)) {
          addKey(inner);
          i = endIdx + 2;
          continue;
        }
      }
    }
    if (!inSingleQuote && ch === ':') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (prev !== ':' && next !== ':' && next !== '=' && isIdentStart(next)) {
        let j = i + 2;
        while (j < n && isIdentPart(sql[j])) j += 1;
        addKey(sql.slice(i + 1, j));
        i = j;
        continue;
      }
      if (next === ':') {
        i += 2;
        continue;
      }
    }
    i += 1;
  }
  return keys;
}

/**
 * Substitutes `:param` and `{{param}}` placeholders across a widget SQL statement.
 * Supports `{{param}}` both bare and inside single quotes, while skipping `::cast`,
 * `:=`, and comments.
 */
export function substituteBiSqlParams(
  sql: string,
  filters:
    | BiGlobalFilter[]
    | Record<string, string | { value: string; valueType?: 'string' | 'number' | 'raw' }>,
): BiParamSubstitutionResult {
  if (!sql) return { sql: '', substitutedCount: 0, missingKeys: [] };

  const map = new Map<string, { value: string; valueType: 'string' | 'number' | 'raw' | 'auto' }>();
  if (Array.isArray(filters)) {
    for (const f of filters) {
      if (f.key.trim()) {
        map.set(f.key.trim(), { value: f.value, valueType: f.valueType });
      }
    }
  } else {
    for (const [k, v] of Object.entries(filters)) {
      if (typeof v === 'string') {
        map.set(k.trim(), { value: v, valueType: 'auto' });
      } else if (v && typeof v === 'object') {
        map.set(k.trim(), { value: v.value, valueType: v.valueType ?? 'auto' });
      }
    }
  }

  let out = '';
  let i = 0;
  const n = sql.length;
  let inSingleQuote = false;
  let substitutedCount = 0;
  const missingSet = new Set<string>();

  while (i < n) {
    const ch = sql[i];
    const next = sql[i + 1] ?? '';

    if (!inSingleQuote && ch === '-' && next === '-') {
      const start = i;
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      out += sql.slice(start, i);
      continue;
    }
    if (!inSingleQuote && ch === '/' && next === '*') {
      const start = i;
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      out += sql.slice(start, i);
      continue;
    }
    if (ch === "'") {
      if (inSingleQuote && next === "'") {
        out += "''";
        i += 2;
        continue;
      }
      inSingleQuote = !inSingleQuote;
      out += ch;
      i += 1;
      continue;
    }
    if (ch === '{' && next === '{') {
      const endIdx = sql.indexOf('}}', i + 2);
      if (endIdx > i + 2) {
        const key = sql.slice(i + 2, endIdx).trim();
        if (/^[A-Za-z_][A-Za-z0-9_.-]*$/.test(key)) {
          const entry = map.get(key);
          if (entry && entry.value !== '') {
            out += formatParamSqlValue(entry.value, entry.valueType, inSingleQuote);
            substitutedCount += 1;
          } else {
            missingSet.add(key);
            out += sql.slice(i, endIdx + 2);
          }
          i = endIdx + 2;
          continue;
        }
      }
    }
    if (!inSingleQuote && ch === ':') {
      const prev = i > 0 ? sql[i - 1] : '';
      if (prev !== ':' && next !== ':' && next !== '=' && isIdentStart(next)) {
        let j = i + 2;
        while (j < n && isIdentPart(sql[j])) j += 1;
        const key = sql.slice(i + 1, j);
        const entry = map.get(key);
        if (entry && entry.value !== '') {
          out += formatParamSqlValue(entry.value, entry.valueType, false);
          substitutedCount += 1;
        } else {
          missingSet.add(key);
          out += sql.slice(i, j);
        }
        i = j;
        continue;
      }
      if (next === ':') {
        out += '::';
        i += 2;
        continue;
      }
    }
    out += ch;
    i += 1;
  }

  return {
    sql: out,
    substitutedCount,
    missingKeys: Array.from(missingSet),
  };
}

// ============================================================================
// Numeric Helpers, Chart Data Builders & Pure-SVG Renderer
// ============================================================================

export function toFiniteNumber(val: unknown): number | null {
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  if (typeof val === 'bigint') return Number(val);
  if (typeof val === 'string') {
    const cleaned = val.trim().replace(/,/g, '');
    if (!cleaned) return null;
    const n = Number(cleaned);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

export function formatCompactNumber(val: number): string {
  const abs = Math.abs(val);
  if (abs >= 1e8) return `${(val / 1e8).toFixed(2)}亿`;
  if (abs >= 1e4) return `${(val / 1e4).toFixed(2)}万`;
  if (Number.isInteger(val)) return val.toLocaleString('en-US');
  return val.toLocaleString('en-US', { maximumFractionDigits: 2 });
}

export function escapeXml(text: string): string {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

export function resolveWidgetAxes(
  widget: BiWidgetConfig,
  dataset?: BiWidgetDataset | null,
): { xField: string; yFields: string[] } {
  const cols = dataset?.columns ?? [];
  const rows = dataset?.rows ?? [];
  let xField = widget.xField && cols.includes(widget.xField) ? widget.xField : cols[0] ?? widget.xField ?? '';
  let yFields = widget.yFields.filter((f) => cols.includes(f));

  if (yFields.length === 0 && cols.length > 0) {
    const numericCols = cols.filter((c) => {
      if (c === xField && cols.length > 1) return false;
      return rows.slice(0, 20).some((r) => toFiniteNumber(r[c]) !== null);
    });
    if (numericCols.length > 0) {
      yFields = widget.chartType === 'dual_axis' ? numericCols.slice(0, 2) : numericCols.slice(0, 4);
    } else {
      yFields = [cols[cols.length - 1]];
    }
  }
  if (!xField && cols.length > 0) xField = cols[0];
  return { xField, yFields };
}

export function computeKpiSummary(
  rows: Record<string, unknown>[],
  yField: string,
  xField?: string,
  unit = '',
): BiKpiSummary {
  const values = rows
    .map((r) => toFiniteNumber(r[yField]))
    .filter((v): v is number => v !== null);
  if (values.length === 0) {
    return {
      primaryValue: null,
      formattedValue: '—',
      secondaryLabel: '暂无数值数据',
      deltaPct: null,
      trend: 'flat',
      sparklineValues: [],
    };
  }
  const latest = values[values.length - 1];
  const prev = values.length >= 2 ? values[values.length - 2] : null;
  let deltaPct: number | null = null;
  let trend: 'up' | 'down' | 'flat' = 'flat';
  if (prev !== null && prev !== 0) {
    deltaPct = ((latest - prev) / Math.abs(prev)) * 100;
    trend = deltaPct > 0.05 ? 'up' : deltaPct < -0.05 ? 'down' : 'flat';
  }
  const lastRow = rows[rows.length - 1];
  const secondaryLabel =
    xField && lastRow && lastRow[xField] !== undefined && lastRow[xField] !== null
      ? `${String(lastRow[xField])} · ${yField}`
      : yField;
  return {
    primaryValue: latest,
    formattedValue: `${formatCompactNumber(latest)}${unit ? ` ${unit}` : ''}`,
    secondaryLabel,
    deltaPct,
    trend,
    sparklineValues: values.slice(-24),
  };
}

export function computePieSlices(
  rows: Record<string, unknown>[],
  xField: string,
  yField: string,
  cx = 110,
  cy = 110,
  outerR = 86,
  innerR = 46,
): { total: number; slices: BiPieSlice[] } {
  const items = rows
    .map((r) => ({
      label: String(r[xField] ?? '未命名'),
      value: Math.max(0, toFiniteNumber(r[yField]) ?? 0),
    }))
    .filter((item) => item.value > 0)
    .slice(0, 12);

  const total = items.reduce((acc, it) => acc + it.value, 0);
  if (total <= 0) return { total: 0, slices: [] };

  const polar = (r: number, angleRad: number) => ({
    x: cx + r * Math.cos(angleRad),
    y: cy + r * Math.sin(angleRad),
  });

  let angle = -Math.PI / 2;
  const slices: BiPieSlice[] = items.map((it, idx) => {
    const frac = it.value / total;
    const sweep = Math.min(Math.PI * 1.9999, frac * Math.PI * 2);
    const startAngle = angle;
    const endAngle = angle + sweep;
    angle = endAngle;

    const p1 = polar(outerR, startAngle);
    const p2 = polar(outerR, endAngle);
    const p3 = polar(innerR, endAngle);
    const p4 = polar(innerR, startAngle);
    const largeArc = sweep > Math.PI ? 1 : 0;

    const pathD = [
      `M ${p1.x.toFixed(2)} ${p1.y.toFixed(2)}`,
      `A ${outerR} ${outerR} 0 ${largeArc} 1 ${p2.x.toFixed(2)} ${p2.y.toFixed(2)}`,
      `L ${p3.x.toFixed(2)} ${p3.y.toFixed(2)}`,
      `A ${innerR} ${innerR} 0 ${largeArc} 0 ${p4.x.toFixed(2)} ${p4.y.toFixed(2)}`,
      'Z',
    ].join(' ');

    return {
      label: it.label,
      value: it.value,
      pct: frac * 100,
      color: BI_CHART_PALETTE[idx % BI_CHART_PALETTE.length],
      startAngle,
      endAngle,
      pathD,
    };
  });

  return { total, slices };
}

export function computeFunnelStages(
  rows: Record<string, unknown>[],
  xField: string,
  yField: string,
): BiFunnelStage[] {
  const items = rows
    .map((r) => ({
      label: String(r[xField] ?? '阶段'),
      value: Math.max(0, toFiniteNumber(r[yField]) ?? 0),
    }))
    .slice(0, 8);
  if (items.length === 0) return [];
  const maxVal = Math.max(1, ...items.map((it) => it.value));
  const firstVal = Math.max(1, items[0].value || maxVal);

  return items.map((it, idx) => {
    const prevVal = idx === 0 ? it.value : items[idx - 1].value;
    const stepRatePct = idx === 0 ? 100 : prevVal > 0 ? (it.value / prevVal) * 100 : 0;
    const overallRatePct = (it.value / firstVal) * 100;
    return {
      label: it.label,
      value: it.value,
      stepRatePct,
      overallRatePct,
      color: BI_CHART_PALETTE[idx % BI_CHART_PALETTE.length],
      widthRatio: Math.max(0.22, it.value / maxVal),
    };
  });
}

/**
 * Generates a self-contained pure-SVG string for any visual BI chart type.
 * Used for standalone A4 printable HTML reports and deterministic unit testing.
 */
export function renderBiWidgetSvg(
  widget: BiWidgetConfig,
  dataset: BiWidgetDataset,
  opts: { width?: number; height?: number } = {},
): string {
  const W = opts.width ?? 560;
  const H = opts.height ?? 240;
  const { xField, yFields } = resolveWidgetAxes(widget, dataset);
  const rows = (dataset.rows ?? []).slice(0, 60);

  if (rows.length === 0 || yFields.length === 0) {
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="${H}">
      <rect x="0" y="0" width="${W}" height="${H}" fill="#f8fafc" rx="8"/>
      <text x="${W / 2}" y="${H / 2}" text-anchor="middle" fill="#64748b" font-size="13">暂无可视化数据</text>
    </svg>`;
  }

  if (widget.chartType === 'kpi') {
    const kpi = computeKpiSummary(rows, yFields[0], xField, widget.unit);
    const deltaColor = kpi.trend === 'up' ? '#10b981' : kpi.trend === 'down' ? '#ef4444' : '#64748b';
    const deltaText =
      kpi.deltaPct === null
        ? ''
        : `${kpi.deltaPct >= 0 ? '▲ +' : '▼ '}${kpi.deltaPct.toFixed(1)}%`;
    let sparkSvg = '';
    if (kpi.sparklineValues.length >= 2) {
      const minV = Math.min(...kpi.sparklineValues);
      const maxV = Math.max(...kpi.sparklineValues);
      const span = Math.max(1e-6, maxV - minV);
      const pts = kpi.sparklineValues
        .map((v, idx) => {
          const sx = 32 + (idx / (kpi.sparklineValues.length - 1)) * (W - 64);
          const sy = H - 30 - ((v - minV) / span) * 56;
          return `${sx.toFixed(1)},${sy.toFixed(1)}`;
        })
        .join(' ');
      sparkSvg = `<polyline fill="none" stroke="#2563eb" stroke-width="2.2" points="${pts}"/>`;
    }
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="${H}">
      <rect x="0" y="0" width="${W}" height="${H}" fill="#ffffff" rx="8"/>
      <text x="28" y="42" fill="#64748b" font-size="13">${escapeXml(kpi.secondaryLabel)}</text>
      <text x="28" y="102" fill="#0f172a" font-size="42" font-weight="700">${escapeXml(kpi.formattedValue)}</text>
      ${deltaText ? `<text x="28" y="132" fill="${deltaColor}" font-size="14" font-weight="600">${escapeXml(deltaText)}</text>` : ''}
      ${sparkSvg}
    </svg>`;
  }

  if (widget.chartType === 'pie') {
    const { total, slices } = computePieSlices(rows, xField, yFields[0], 130, H / 2, 86, 48);
    const paths = slices
      .map((s) => `<path d="${s.pathD}" fill="${s.color}" stroke="#ffffff" stroke-width="1.5"><title>${escapeXml(s.label)}: ${s.value} (${s.pct.toFixed(1)}%)</title></path>`)
      .join('');
    const legends = slices
      .slice(0, 8)
      .map(
        (s, i) => `<g transform="translate(260, ${30 + i * 24})">
          <rect width="10" height="10" rx="2" fill="${s.color}"/>
          <text x="16" y="9" fill="#334155" font-size="12">${escapeXml(s.label.slice(0, 18))} · ${formatCompactNumber(s.value)} (${s.pct.toFixed(1)}%)</text>
        </g>`,
      )
      .join('');
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="${H}">
      ${paths}
      <text x="130" y="${H / 2 - 4}" text-anchor="middle" fill="#64748b" font-size="11">总计</text>
      <text x="130" y="${H / 2 + 16}" text-anchor="middle" fill="#0f172a" font-size="15" font-weight="700">${escapeXml(formatCompactNumber(total))}</text>
      ${legends}
    </svg>`;
  }

  if (widget.chartType === 'funnel') {
    const stages = computeFunnelStages(rows, xField, yFields[0]);
    const rowH = Math.min(34, Math.floor((H - 28) / Math.max(1, stages.length)));
    const centerX = W * 0.42;
    const maxW = W * 0.64;
    const body = stages
      .map((st, idx) => {
        const nextRatio = stages[idx + 1]?.widthRatio ?? Math.max(0.16, st.widthRatio * 0.78);
        const topW = maxW * st.widthRatio;
        const botW = maxW * nextRatio;
        const y1 = 14 + idx * rowH;
        const y2 = y1 + rowH - 3;
        const pts = [
          `${(centerX - topW / 2).toFixed(1)},${y1}`,
          `${(centerX + topW / 2).toFixed(1)},${y1}`,
          `${(centerX + botW / 2).toFixed(1)},${y2}`,
          `${(centerX - botW / 2).toFixed(1)},${y2}`,
        ].join(' ');
        return `<polygon points="${pts}" fill="${st.color}" opacity="0.9"/>
          <text x="${centerX}" y="${(y1 + y2) / 2 + 4}" text-anchor="middle" fill="#ffffff" font-size="11.5" font-weight="600">${escapeXml(st.label)} (${formatCompactNumber(st.value)})</text>
          <text x="${(centerX + maxW / 2 + 14).toFixed(1)}" y="${(y1 + y2) / 2 + 4}" fill="#475569" font-size="11">总 ${st.overallRatePct.toFixed(1)}% · 步 ${st.stepRatePct.toFixed(1)}%</text>`;
      })
      .join('');
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="${H}">${body}</svg>`;
  }

  // Cartesian charts: line / bar / dual_axis
  const padL = 54;
  const padR = widget.chartType === 'dual_axis' ? 54 : 20;
  const padT = 28;
  const padB = 34;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const xLabels = rows.map((r) => String(r[xField] ?? ''));
  const series = yFields.slice(0, 6).map((field, idx) => ({
    field,
    color: BI_CHART_PALETTE[idx % BI_CHART_PALETTE.length],
    values: rows.map((r) => toFiniteNumber(r[field]) ?? 0),
  }));

  const maxLeft =
    widget.chartType === 'bar' && widget.stacked
      ? Math.max(
          1,
          ...rows.map((_, rIdx) => series.reduce((sum, s) => sum + Math.max(0, s.values[rIdx]), 0)),
        )
      : widget.chartType === 'dual_axis'
        ? Math.max(1, ...series[0].values.map((v) => Math.abs(v)))
        : Math.max(1, ...series.flatMap((s) => s.values.map((v) => Math.abs(v))));

  const rightSeries = widget.chartType === 'dual_axis' && series.length >= 2 ? series[1] : null;
  const maxRight = rightSeries ? Math.max(1, ...rightSeries.values.map((v) => Math.abs(v))) : 1;

  const gridLines: string[] = [];
  for (let t = 0; t <= 4; t += 1) {
    const gy = padT + (plotH * t) / 4;
    const val = maxLeft * (1 - t / 4);
    gridLines.push(
      `<line x1="${padL}" y1="${gy.toFixed(1)}" x2="${W - padR}" y2="${gy.toFixed(1)}" stroke="#e2e8f0" stroke-dasharray="3,3"/>`,
    );
    gridLines.push(
      `<text x="${padL - 6}" y="${(gy + 4).toFixed(1)}" text-anchor="end" fill="#64748b" font-size="10">${escapeXml(formatCompactNumber(val))}</text>`,
    );
    if (rightSeries) {
      const rVal = maxRight * (1 - t / 4);
      gridLines.push(
        `<text x="${W - padR + 6}" y="${(gy + 4).toFixed(1)}" text-anchor="start" fill="${rightSeries.color}" font-size="10">${escapeXml(formatCompactNumber(rVal))}</text>`,
      );
    }
  }

  const shapes: string[] = [];
  const stepX = rows.length > 1 ? plotW / rows.length : plotW;

  if (widget.chartType === 'line') {
    const lineStep = rows.length > 1 ? plotW / (rows.length - 1) : 0;
    for (const s of series) {
      const pts = s.values.map((v, idx) => {
        const px = rows.length === 1 ? padL + plotW / 2 : padL + idx * lineStep;
        const py = padT + plotH - (v / maxLeft) * plotH;
        return { px, py, v, lbl: xLabels[idx] };
      });
      shapes.push(
        `<polyline fill="none" stroke="${s.color}" stroke-width="2.2" points="${pts.map((p) => `${p.px.toFixed(1)},${p.py.toFixed(1)}`).join(' ')}"/>`,
      );
      for (const p of pts) {
        shapes.push(
          `<circle cx="${p.px.toFixed(1)}" cy="${p.py.toFixed(1)}" r="3.2" fill="${s.color}"><title>${escapeXml(s.field)} (${escapeXml(p.lbl)}): ${p.v}</title></circle>`,
        );
      }
    }
  } else if (widget.chartType === 'bar') {
    const groupW = Math.max(8, stepX * 0.72);
    if (widget.stacked) {
      for (let rIdx = 0; rIdx < rows.length; rIdx += 1) {
        let accY = padT + plotH;
        const bx = padL + rIdx * stepX + (stepX - groupW) / 2;
        for (const s of series) {
          const v = Math.max(0, s.values[rIdx]);
          const bh = (v / maxLeft) * plotH;
          accY -= bh;
          shapes.push(
            `<rect x="${bx.toFixed(1)}" y="${accY.toFixed(1)}" width="${groupW.toFixed(1)}" height="${Math.max(1, bh).toFixed(1)}" fill="${s.color}" rx="2"><title>${escapeXml(s.field)} (${escapeXml(xLabels[rIdx])}): ${v}</title></rect>`,
          );
        }
      }
    } else {
      const barW = Math.max(4, groupW / Math.max(1, series.length) - 2);
      for (let rIdx = 0; rIdx < rows.length; rIdx += 1) {
        const gx = padL + rIdx * stepX + (stepX - groupW) / 2;
        series.forEach((s, sIdx) => {
          const v = Math.max(0, s.values[rIdx]);
          const bh = (v / maxLeft) * plotH;
          const bx = gx + sIdx * (barW + 2);
          const by = padT + plotH - bh;
          shapes.push(
            `<rect x="${bx.toFixed(1)}" y="${by.toFixed(1)}" width="${barW.toFixed(1)}" height="${Math.max(1, bh).toFixed(1)}" fill="${s.color}" rx="2"><title>${escapeXml(s.field)} (${escapeXml(xLabels[rIdx])}): ${v}</title></rect>`,
          );
        });
      }
    }
  } else if (widget.chartType === 'dual_axis') {
    const barS = series[0];
    const barW = Math.max(8, stepX * 0.56);
    barS.values.forEach((v, rIdx) => {
      const bh = (Math.max(0, v) / maxLeft) * plotH;
      const bx = padL + rIdx * stepX + (stepX - barW) / 2;
      const by = padT + plotH - bh;
      shapes.push(
        `<rect x="${bx.toFixed(1)}" y="${by.toFixed(1)}" width="${barW.toFixed(1)}" height="${Math.max(1, bh).toFixed(1)}" fill="${barS.color}" opacity="0.82" rx="2"><title>${escapeXml(barS.field)} (${escapeXml(xLabels[rIdx])}): ${v}</title></rect>`,
      );
    });
    if (rightSeries) {
      const pts = rightSeries.values.map((v, rIdx) => {
        const px = padL + rIdx * stepX + stepX / 2;
        const py = padT + plotH - (v / maxRight) * plotH;
        return { px, py, v, lbl: xLabels[rIdx] };
      });
      shapes.push(
        `<polyline fill="none" stroke="${rightSeries.color}" stroke-width="2.4" points="${pts.map((p) => `${p.px.toFixed(1)},${p.py.toFixed(1)}`).join(' ')}"/>`,
      );
      for (const p of pts) {
        shapes.push(
          `<circle cx="${p.px.toFixed(1)}" cy="${p.py.toFixed(1)}" r="3.5" fill="${rightSeries.color}"><title>${escapeXml(rightSeries.field)} (${escapeXml(p.lbl)}): ${p.v}</title></circle>`,
        );
      }
    }
  }

  const labelStep = Math.max(1, Math.ceil(xLabels.length / 8));
  const xTexts = xLabels
    .map((lbl, idx) => {
      if (idx % labelStep !== 0 && idx !== xLabels.length - 1) return '';
      const tx =
        widget.chartType === 'line'
          ? rows.length === 1
            ? padL + plotW / 2
            : padL + (idx * plotW) / (rows.length - 1)
          : padL + idx * stepX + stepX / 2;
      return `<text x="${tx.toFixed(1)}" y="${H - 10}" text-anchor="middle" fill="#64748b" font-size="10">${escapeXml(lbl.slice(0, 12))}</text>`;
    })
    .join('');

  const legend = series
    .map(
      (s, idx) => `<g transform="translate(${padL + idx * 110}, 10)">
        <rect width="10" height="10" rx="2" fill="${s.color}"/>
        <text x="14" y="9" fill="#334155" font-size="10.5">${escapeXml(s.field.slice(0, 14))}</text>
      </g>`,
    )
    .join('');

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" height="${H}">
    ${legend}
    ${gridLines.join('')}
    ${shapes.join('')}
    ${xTexts}
  </svg>`;
}

/**
 * Exports an entire BI dashboard + live query datasets into a self-contained A4 printable HTML report.
 */
export function generateBiDashboardReportHtml(
  dashboard: BiDashboardConfig,
  datasetsByWidgetId: Record<string, BiWidgetDataset | undefined>,
  generatedAt = new Date().toLocaleString(),
): string {
  const filterBadges =
    dashboard.globalFilters.length > 0
      ? dashboard.globalFilters
          .map(
            (f) =>
              `<span class="filter-chip">${escapeXml(f.label || f.key)}: <b>${escapeXml(f.value || '未填')}</b></span>`,
          )
          .join('')
      : '<span class="muted">无全局参数</span>';

  const cardsHtml = dashboard.widgets
    .map((w) => {
      const ds = datasetsByWidgetId[w.id];
      const spanCls = w.span === 2 ? 'card span-2' : 'card';
      let bodyHtml = '<div class="empty">尚未拉取数据</div>';
      if (ds?.error) {
        bodyHtml = `<div class="err">${escapeXml(ds.error)}</div>`;
      } else if (ds && w.chartType === 'table') {
        const cols = ds.columns.slice(0, 12);
        const thead = `<tr>${cols.map((c) => `<th>${escapeXml(c)}</th>`).join('')}</tr>`;
        const tbody = ds.rows
          .slice(0, 40)
          .map(
            (r) =>
              `<tr>${cols.map((c) => `<td>${escapeXml(r[c] === null || r[c] === undefined ? '' : String(r[c]))}</td>`).join('')}</tr>`,
          )
          .join('');
        bodyHtml = `<table class="data-table"><thead>${thead}</thead><tbody>${tbody}</tbody></table>`;
      } else if (ds) {
        bodyHtml = renderBiWidgetSvg(w, ds, { width: w.span === 2 ? 920 : 480, height: 230 });
      }
      return `<section class="${spanCls}">
        <div class="card-head">
          <h3>${escapeXml(w.title)}</h3>
          <span class="meta">${escapeXml(w.dbName || '')} · ${ds?.rows?.length ?? 0} 行</span>
        </div>
        <div class="card-body">${bodyHtml}</div>
      </section>`;
    })
    .join('\n');

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<title>${escapeXml(dashboard.name)} — 数据分析看板报告</title>
<style>
  @page { size: A4 landscape; margin: 12mm; }
  * { box-sizing: border-box; }
  body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif; color: #0f172a; background: #f8fafc; margin: 0; padding: 20px; }
  .report-header { display: flex; justify-content: space-between; align-items: flex-end; border-bottom: 2px solid #2563eb; padding-bottom: 10px; margin-bottom: 14px; }
  .report-header h1 { margin: 0; font-size: 20px; }
  .report-header .sub { font-size: 12px; color: #64748b; margin-top: 4px; }
  .filter-bar { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 14px; font-size: 12px; }
  .filter-chip { background: #eff6ff; color: #1d4ed8; padding: 3px 9px; border-radius: 999px; border: 1px solid #bfdbfe; }
  .grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
  .card { background: #ffffff; border: 1px solid #e2e8f0; border-radius: 10px; padding: 12px; break-inside: avoid; page-break-inside: avoid; }
  .card.span-2 { grid-column: span 2; }
  .card-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
  .card-head h3 { margin: 0; font-size: 14px; }
  .meta, .muted { font-size: 11px; color: #64748b; }
  .data-table { width: 100%; border-collapse: collapse; font-size: 11px; }
  .data-table th, .data-table td { border: 1px solid #e2e8f0; padding: 4px 6px; text-align: left; }
  .data-table th { background: #f1f5f9; }
  .err { color: #dc2626; font-size: 12px; padding: 10px; background: #fef2f2; border-radius: 6px; }
  .empty { color: #94a3b8; font-size: 12px; text-align: center; padding: 24px; }
  @media print { body { background: #ffffff; padding: 0; } }
</style>
</head>
<body>
  <header class="report-header">
    <div>
      <h1>${escapeXml(dashboard.name)}</h1>
      <div class="sub">${escapeXml(dashboard.description || '多图表可视化数据分析报告')}</div>
    </div>
    <div class="meta">导出时间：${escapeXml(generatedAt)}</div>
  </header>
  <div class="filter-bar">${filterBadges}</div>
  <main class="grid">${cardsHtml}</main>
</body>
</html>`;
}
