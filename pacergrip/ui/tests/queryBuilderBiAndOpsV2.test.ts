import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  VIRTUAL_FK_STORAGE_KEY,
  allocateTableAlias,
  createEmptyVisualQueryModel,
  generateVisualQuerySql,
  loadVirtualFkRulesForQueryBuilder,
  parseSelectSqlToVisualModel,
  singularizeTableName,
  suggestJoinsForTables,
  type StorageLike,
  type VisualQueryModel,
  type VisualQueryTable,
} from '../src/utils/visualQueryBuilder.ts';

import {
  BI_DASHBOARD_STORAGE_KEY,
  computeFunnelStages,
  computeKpiSummary,
  computePieSlices,
  createBiWidget,
  createDefaultBiDashboard,
  extractBiSqlParamKeys,
  generateBiDashboardReportHtml,
  loadBiDashboards,
  renderBiWidgetSvg,
  reorderBiWidgets,
  saveBiDashboards,
  substituteBiSqlParams,
  type BiStorageLike,
  type BiWidgetDataset,
} from '../src/utils/biDashboardTools.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const UI_ROOT = path.resolve(__dirname, '..');

function createMockStorage(initial: Record<string, string> = {}): StorageLike & BiStorageLike {
  const map = new Map<string, string>(Object.entries(initial));
  return {
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null;
    },
    setItem(key: string, value: string) {
      map.set(key, value);
    },
    removeItem(key: string) {
      map.delete(key);
    },
  };
}

const SAMPLE_TABLES: VisualQueryTable[] = [
  {
    id: 't1',
    name: 'orders',
    alias: 'o',
    x: 40,
    y: 40,
    columns: [
      { name: 'id', dataType: 'bigint', isPrimaryKey: true },
      { name: 'user_id', dataType: 'bigint' },
      { name: 'category_id', dataType: 'int' },
      { name: 'tenant_code', dataType: 'varchar(32)' },
      { name: 'amount', dataType: 'decimal(12,2)' },
      { name: 'status', dataType: 'varchar(16)' },
    ],
  },
  {
    id: 't2',
    name: 'users',
    alias: 'u',
    x: 340,
    y: 40,
    columns: [
      { name: 'id', dataType: 'bigint', isPrimaryKey: true },
      { name: 'username', dataType: 'varchar(64)' },
      { name: 'tenant_code', dataType: 'varchar(32)' },
    ],
  },
  {
    id: 't3',
    name: 'categories',
    alias: 'c',
    x: 640,
    y: 40,
    columns: [
      { name: 'id', dataType: 'int', isPrimaryKey: true },
      { name: 'title', dataType: 'varchar(64)' },
    ],
  },
];

// ==================== 1. Visual Query Builder Tests ====================

test('allocateTableAlias and singularizeTableName avoid collisions and handle plural nouns', () => {
  assert.equal(singularizeTableName('orders'), 'order');
  assert.equal(singularizeTableName('categories'), 'category');
  assert.equal(singularizeTableName('statuses'), 'status');
  assert.equal(singularizeTableName('addresses'), 'address');

  const a1 = allocateTableAlias('orders', []);
  assert.equal(a1, 'o');
  const a2 = allocateTableAlias('order_items', [{ alias: 'o' }]);
  assert.equal(a2, 'oi');
  const a3 = allocateTableAlias('orders', [{ alias: 'o' }]);
  assert.equal(a3, 'o2');
  // Reserved SQL keyword "in" should not be emitted directly as alias
  const reserved = allocateTableAlias('invoice_notes', []);
  assert.notEqual(reserved.toLowerCase(), 'in');
});

test('suggestJoinsForTables discovers physical FKs, Virtual FKs from localStorage, and <singular>_id convention with deduplication', () => {
  const storage = createMockStorage({
    [VIRTUAL_FK_STORAGE_KEY]: JSON.stringify([
      {
        id: 'vfk-1',
        sourceTablePattern: '*',
        sourceColumn: 'tenant_code',
        targetTable: 'users',
        targetColumn: 'tenant_code',
        enabled: true,
        note: '多租户逻辑关联',
      },
      {
        id: 'vfk-disabled',
        sourceTablePattern: 'orders',
        sourceColumn: 'status',
        targetTable: 'users',
        targetColumn: 'username',
        enabled: false,
      },
    ]),
  });

  const loadedRules = loadVirtualFkRulesForQueryBuilder(storage);
  assert.equal(loadedRules.length, 1);

  const suggestions = suggestJoinsForTables(SAMPLE_TABLES, {
    foreignKeysByKey: {
      'prof1:shop:orders': [
        {
          name: 'fk_orders_user',
          columnName: 'user_id',
          referencedTable: 'users',
          referencedColumn: 'id',
        },
      ],
    },
    keyPrefix: 'prof1:shop',
    storage,
  });

  const phys = suggestions.find((s) => s.origin === 'physical_fk');
  assert.ok(phys, 'Physical FK orders.user_id -> users.id must be suggested');
  assert.equal(phys.leftCol, 'user_id');
  assert.equal(phys.rightCol, 'id');
  assert.equal(phys.joinType, 'INNER');

  const virt = suggestions.find((s) => s.origin === 'virtual_fk');
  assert.ok(virt, 'Virtual FK *.tenant_code -> users.tenant_code must be suggested');
  assert.equal(virt.leftCol, 'tenant_code');
  assert.equal(virt.rightCol, 'tenant_code');

  const conv = suggestions.find(
    (s) => s.origin === 'convention' && s.leftCol === 'category_id' && s.rightTableName === 'categories',
  );
  assert.ok(conv, 'Naming convention category_id -> categories.id must be suggested');

  // Ensure orders.user_id -> users.id is not duplicated as a convention suggestion
  const userIdMatches = suggestions.filter(
    (s) => s.leftTableName === 'orders' && s.leftCol === 'user_id' && s.rightTableName === 'users',
  );
  assert.equal(userIdMatches.length, 1);
});

test('generateVisualQuerySql produces cross-dialect SQL for MySQL, PostgreSQL, SQL Server, and Oracle', () => {
  const model: VisualQueryModel = {
    tables: SAMPLE_TABLES.slice(0, 2),
    joins: [
      {
        id: 'j1',
        leftTableId: 't1',
        leftCol: 'user_id',
        rightTableId: 't2',
        rightCol: 'id',
        joinType: 'LEFT',
      },
    ],
    projections: [
      { tableId: 't2', col: 'username', aggregate: '', alias: 'buyer' },
      { tableId: 't1', col: 'amount', aggregate: 'SUM', alias: 'total_amt' },
      { tableId: 't1', col: '*', aggregate: 'COUNT', alias: 'order_cnt' },
    ],
    whereConditions: [
      { id: 'w1', combinator: 'AND', tableId: 't1', col: 'status', op: 'IN', value: 'PAID, SHIPPED' },
      { id: 'w2', combinator: 'AND', tableId: 't1', col: 'amount', op: 'BETWEEN', value: '100, 5000' },
      { id: 'w3', combinator: 'OR', tableId: 't2', col: 'username', op: 'IS NOT NULL', value: '' },
    ],
    groupBy: [{ tableId: 't2', col: 'username' }],
    having: [{ id: 'h1', combinator: 'AND', aggregate: 'SUM', tableId: 't1', col: 'amount', op: '>=', value: '200' }],
    orderBy: [{ id: 'o1', tableId: 't1', col: 'amount', aggregate: 'SUM', direction: 'DESC' }],
    limit: 50,
    distinct: true,
  };

  const mysqlSql = generateVisualQuerySql(model, 'mysql');
  assert.ok(mysqlSql.startsWith('SELECT DISTINCT\n'));
  assert.ok(mysqlSql.includes('`u`.`username` AS `buyer`'));
  assert.ok(mysqlSql.includes('SUM(`o`.`amount`) AS `total_amt`'));
  assert.ok(mysqlSql.includes('COUNT(*) AS `order_cnt`'));
  assert.ok(mysqlSql.includes('LEFT JOIN `users` `u`'));
  assert.ok(mysqlSql.includes("`o`.`status` IN ('PAID', 'SHIPPED')"));
  assert.ok(mysqlSql.includes('`o`.`amount` BETWEEN 100 AND 5000'));
  assert.ok(mysqlSql.includes('GROUP BY `u`.`username`'));
  assert.ok(mysqlSql.includes('HAVING SUM(`o`.`amount`) >= 200'));
  assert.ok(mysqlSql.includes('ORDER BY SUM(`o`.`amount`) DESC'));
  assert.ok(mysqlSql.includes('LIMIT 50;'));

  const pgSql = generateVisualQuerySql(model, 'postgresql');
  assert.ok(pgSql.includes('"u"."username" AS "buyer"'));
  assert.ok(pgSql.includes('LIMIT 50;'));

  const mssqlSql = generateVisualQuerySql(model, 'sqlserver');
  assert.ok(mssqlSql.includes('SELECT DISTINCT TOP 50'));
  assert.ok(mssqlSql.includes('[u].[username] AS [buyer]'));
  assert.ok(!mssqlSql.includes('LIMIT 50'));

  const oracleSql = generateVisualQuerySql(model, 'oracle');
  assert.ok(oracleSql.includes('FETCH FIRST 50 ROWS ONLY;'));
});

test('parseSelectSqlToVisualModel performs bidirectional SQL -> Canvas sync accurately', () => {
  const inputSql = `
    -- 订单汇总查询
    SELECT DISTINCT
      u.username AS buyer,
      SUM(o.amount) AS total_amount,
      COUNT(*) AS order_cnt
    FROM orders o
    LEFT JOIN users u ON o.user_id = u.id
    INNER JOIN categories c ON o.category_id = c.id
    WHERE o.status = 'PAID'
      AND o.amount >= 50
      OR u.username IS NOT NULL
    GROUP BY u.username
    HAVING COUNT(*) > 2
    ORDER BY u.username ASC
    LIMIT 25;
  `;

  const { model, warnings } = parseSelectSqlToVisualModel(inputSql, SAMPLE_TABLES);
  assert.equal(warnings.length, 0);
  assert.equal(model.distinct, true);
  assert.equal(model.limit, 25);
  assert.equal(model.tables.length, 3);
  assert.deepEqual(
    model.tables.map((t) => t.name),
    ['orders', 'users', 'categories'],
  );
  assert.equal(model.joins.length, 2);
  assert.equal(model.joins[0].joinType, 'LEFT');
  assert.equal(model.joins[1].joinType, 'INNER');
  assert.equal(model.projections.length, 3);
  assert.equal(model.projections[0].alias, 'buyer');
  assert.equal(model.projections[1].aggregate, 'SUM');
  assert.equal(model.projections[2].aggregate, 'COUNT');
  assert.equal(model.whereConditions.length, 3);
  assert.equal(model.whereConditions[0].op, '=');
  assert.equal(model.whereConditions[0].value, 'PAID');
  assert.equal(model.whereConditions[2].combinator, 'OR');
  assert.equal(model.whereConditions[2].op, 'IS NOT NULL');
  assert.equal(model.groupBy.length, 1);
  assert.equal(model.having.length, 1);
  assert.equal(model.having[0].aggregate, 'COUNT');
  assert.equal(model.orderBy.length, 1);
  assert.equal(model.orderBy[0].direction, 'ASC');

  // Round-trip regeneration produces valid SELECT SQL
  const roundTrip = generateVisualQuerySql(model, 'mysql');
  assert.ok(roundTrip.includes('LEFT JOIN `users` `u`'));
  assert.ok(roundTrip.includes('INNER JOIN `categories` `c`'));
  assert.ok(roundTrip.includes('LIMIT 25;'));

  // Empty model produces empty string
  assert.equal(generateVisualQuerySql(createEmptyVisualQueryModel(), 'mysql'), '');
});

// ==================== 2. BI Dashboard Utilities Tests ====================

test('BI dashboard storage CRUD and widget reordering persist cleanly under pacer.biDashboards.v1', () => {
  const storage = createMockStorage();
  assert.deepEqual(loadBiDashboards(storage), []);

  const dash = createDefaultBiDashboard('prof-1', 'analytics', '销售总览看板');
  dash.widgets.push(
    createBiWidget({ id: 'w-3', title: '转化漏斗', chartType: 'funnel', span: 2 }),
  );
  saveBiDashboards([dash], storage);

  const raw = storage.getItem(BI_DASHBOARD_STORAGE_KEY);
  assert.ok(raw && raw.includes('销售总览看板'));

  const reloaded = loadBiDashboards(storage);
  assert.equal(reloaded.length, 1);
  assert.equal(reloaded[0].widgets.length, 3);
  assert.equal(reloaded[0].widgets[2].span, 2);

  const reordered = reorderBiWidgets(reloaded[0].widgets, 2, 0);
  assert.equal(reordered[0].id, 'w-3');
  assert.equal(reordered.length, 3);
});

test('extractBiSqlParamKeys and substituteBiSqlParams handle :param and {{param}} safely', () => {
  const sql = `
    -- comment :ignored_param {{ignored_tpl}}
    SELECT id::text, created_at
    FROM orders
    WHERE created_at >= :start_date
      AND region = '{{region}}'
      AND amount >= {{min_amt}}
      AND status != ':literal_colon'
    LIMIT :limit_n;
  `;

  const keys = extractBiSqlParamKeys(sql);
  assert.deepEqual(keys, ['start_date', 'region', 'min_amt', 'limit_n']);

  const res = substituteBiSqlParams(sql, [
    { id: '1', key: 'start_date', label: '开始日期', value: '2026-01-01', valueType: 'string' },
    { id: '2', key: 'region', label: '大区', value: "华东'A", valueType: 'string' },
    { id: '3', key: 'min_amt', label: '最小金额', value: '150.5', valueType: 'number' },
    { id: '4', key: 'limit_n', label: '条数', value: '100', valueType: 'number' },
  ]);

  assert.equal(res.substitutedCount, 4);
  assert.deepEqual(res.missingKeys, []);
  assert.ok(res.sql.includes('id::text'), 'PostgreSQL ::type cast must remain untouched');
  assert.ok(res.sql.includes("created_at >= '2026-01-01'"));
  assert.ok(res.sql.includes("region = '华东''A'"), 'Quotes inside {{param}} must be escaped without double quoting');
  assert.ok(res.sql.includes('amount >= 150.5'));
  assert.ok(res.sql.includes("status != ':literal_colon'"));
  assert.ok(res.sql.includes('LIMIT 100;'));
});

test('KPI, Pie, Funnel calculations and pure-SVG renderers work across all chart types', () => {
  const trendDataset: BiWidgetDataset = {
    columns: ['dt', 'gmv', 'orders'],
    rows: [
      { dt: 'D1', gmv: 1000, orders: 40 },
      { dt: 'D2', gmv: 1500, orders: 55 },
      { dt: 'D3', gmv: 1800, orders: 72 },
    ],
  };

  const kpi = computeKpiSummary(trendDataset.rows, 'gmv', 'dt', '元');
  assert.equal(kpi.primaryValue, 1800);
  assert.equal(kpi.trend, 'up');
  assert.ok(kpi.deltaPct !== null && Math.abs(kpi.deltaPct - 20) < 0.1);
  assert.equal(kpi.sparklineValues.length, 3);

  const pie = computePieSlices(trendDataset.rows, 'dt', 'gmv');
  assert.equal(pie.total, 4300);
  assert.equal(pie.slices.length, 3);
  assert.ok(Math.abs(pie.slices.reduce((acc, s) => acc + s.pct, 0) - 100) < 0.01);

  const funnelRows = [
    { stage: '曝光', users: 10000 },
    { stage: '点击', users: 3500 },
    { stage: '下单', users: 700 },
    { stage: '支付', users: 560 },
  ];
  const stages = computeFunnelStages(funnelRows, 'stage', 'users');
  assert.equal(stages.length, 4);
  assert.equal(stages[0].overallRatePct, 100);
  assert.equal(stages[2].stepRatePct, 20);
  assert.equal(stages[3].stepRatePct, 80);

  for (const chartType of ['kpi', 'line', 'bar', 'dual_axis', 'pie', 'funnel'] as const) {
    const widget = createBiWidget({
      title: `Chart ${chartType}`,
      chartType,
      xField: chartType === 'funnel' ? 'stage' : 'dt',
      yFields: chartType === 'funnel' ? ['users'] : ['gmv', 'orders'],
    });
    const ds: BiWidgetDataset =
      chartType === 'funnel'
        ? { columns: ['stage', 'users'], rows: funnelRows }
        : trendDataset;
    const svg = renderBiWidgetSvg(widget, ds);
    assert.ok(svg.startsWith('<svg '), `${chartType} must render valid <svg>`);
    assert.ok(svg.includes('</svg>'), `${chartType} must close </svg>`);
  }
});

test('generateBiDashboardReportHtml produces escaped A4 printable HTML with embedded SVG charts and tables', () => {
  const dash = createDefaultBiDashboard('p1', 'biz', '季度经营分析 <Q4 & 汇总>');
  const tableWidget = createBiWidget({
    id: 'w-table',
    title: '明细表',
    chartType: 'table',
    span: 2,
  });
  dash.widgets.push(tableWidget);

  const datasets: Record<string, BiWidgetDataset> = {
    [dash.widgets[0].id]: {
      columns: ['period', 'metric_value'],
      rows: [{ period: 'Q4', metric_value: 98500 }],
    },
    [dash.widgets[1].id]: {
      columns: ['dt', 'orders', 'paid'],
      rows: [
        { dt: 'W1', orders: 100, paid: 88 },
        { dt: 'W2', orders: 140, paid: 120 },
      ],
    },
    'w-table': {
      columns: ['name', 'amount'],
      rows: [{ name: '<script>alert(1)</script>', amount: 420 }],
    },
  };

  const html = generateBiDashboardReportHtml(dash, datasets, '2026-12-31 18:00:00');
  assert.ok(html.includes('@page { size: A4 landscape;'));
  assert.ok(html.includes('@media print'));
  assert.ok(html.includes('季度经营分析 &lt;Q4 &amp; 汇总&gt;'));
  assert.ok(html.includes('<svg '));
  assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;'), 'Table HTML must escape XSS payloads');
  assert.ok(!html.includes('<script>alert(1)</script>'));
});

// ==================== 3. Vue Component Wiring, Contracts & Copy-Policy Redline Tests ====================

test('new v0.10.23 modals implement required props, emits, IPC calls, and A/B profiler comparison', () => {
  const checks: Array<{ file: string; mustContain: string[] }> = [
    {
      file: 'src/components/VisualQueryBuilderModal.vue',
      mustContain: [
        'foreignKeysByKey',
        'send-sql-to-editor',
        'run-sql',
        'generateVisualQuerySql',
        'parseSelectSqlToVisualModel',
        'suggestJoinsForTables',
        '从 SQL 反向同步画布',
      ],
    },
    {
      file: 'src/components/BiDashboardModal.vue',
      mustContain: [
        'executeSql',
        'send-sql-to-editor',
        'loadBiDashboards',
        'saveBiDashboards',
        'substituteBiSqlParams',
        'generateBiDashboardReportHtml',
        'dual_axis',
        'funnel',
      ],
    },
    {
      file: 'src/components/RoutineDesignerProfilerModal.vue',
      mustContain: [
        'initialTab',
        'run-statements',
        'send-sql-to-editor',
        'executeSql',
        'profileSqlExecution',
        'adviseSqlIndexes',
        'inspectOlapClusterMetadata',
        'saveCurrentAsBaselineA',
        'abComparison',
        'CREATE OR REPLACE',
      ],
    },
  ];

  for (const c of checks) {
    const abs = path.join(UI_ROOT, c.file);
    assert.ok(fs.existsSync(abs), `Component must exist: ${c.file}`);
    const content = fs.readFileSync(abs, 'utf8');
    for (const token of c.mustContain) {
      assert.ok(content.includes(token), `${c.file} must include "${token}"`);
    }
  }
});

test('upgraded LocalDriversModal, AutomationTasksModal, and MongoWorkspace wire all v0.10.23 IPC APIs', () => {
  const checks: Array<{ file: string; mustContain: string[] }> = [
    {
      file: 'src/components/LocalDriversModal.vue',
      mustContain: [
        'listDownloadableJdbcDrivers',
        'downloadOfficialJdbcDriver',
        '官方驱动一键在线下载',
        '国内镜像加速',
      ],
    },
    {
      file: 'src/components/AutomationTasksModal.vue',
      mustContain: [
        'automationListLogs',
        'automationTestWebhook',
        'webhookKind',
        'webhookUrl',
        'notifyOn',
        'feishu',
        'dingtalk',
        'wecom',
        '测试推送',
        '后台定时调度运行中',
      ],
    },
    {
      file: 'src/components/MongoWorkspace.vue',
      mustContain: [
        'duckdbQueryLocalFile',
        'duckdbQueryMultiFiles',
        'mongoGridfsList',
        'mongoWatchChangesPoll',
        'GridFS 文件',
        'Change Streams 变更流',
        'insertDuckJoinSnippet',
      ],
    },
  ];

  for (const c of checks) {
    const abs = path.join(UI_ROOT, c.file);
    assert.ok(fs.existsSync(abs), `Component must exist: ${c.file}`);
    const content = fs.readFileSync(abs, 'utf8');
    for (const token of c.mustContain) {
      assert.ok(content.includes(token), `${c.file} must include "${token}"`);
    }
  }
});

test('all owned new and edited UI files contain zero forbidden tech-stack terms or GitHub URLs', () => {
  const files = [
    'src/utils/visualQueryBuilder.ts',
    'src/utils/biDashboardTools.ts',
    'src/components/VisualQueryBuilderModal.vue',
    'src/components/BiDashboardModal.vue',
    'src/components/RoutineDesignerProfilerModal.vue',
    'src/components/LocalDriversModal.vue',
    'src/components/AutomationTasksModal.vue',
    'src/components/MongoWorkspace.vue',
  ];

  const forbiddenRe =
    /\b(?:Tauri(?:\s*v?2)?|Electron|Flutter|ArkTS|ArkWeb|WebView2|WKWebView|CodeMirror|Monaco\s*Editor|ECharts|TanStack|WebCrypto|WebAssembly|SQLCipher|Spring\s*Boot|GitHub\s*Actions|GitHub\s*Releases?)\b|Rust\s*原生|Rust\s*内核|Rust\s*后端|Vue\s*3|github\.com\/wmsir/i;

  for (const rel of files) {
    const content = fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
    const lines = content
      .split(/\r?\n/)
      .filter((line) => !/^\s*(?:import |from |export |\/\/|\/\*|\*)/.test(line));
    for (const line of lines) {
      const m = forbiddenRe.exec(line);
      assert.equal(m, null, `Forbidden term "${m?.[0]}" found in ${rel}: ${line.trim()}`);
    }
  }
});
