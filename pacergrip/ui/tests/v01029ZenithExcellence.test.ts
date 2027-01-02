import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  ENV_RIBBON_COLORS,
  STUDIO_DATA_EXTRACTORS,
  buildInlineSvgSparkline,
  buildSurgicalJsonUpdateFallback,
  computeCellDataBarPercent,
  computeHeatmapCellStyle,
  computeNumericColumnDistribution,
  computeTxGuardCountdown,
  deleteErModelSnapshot,
  diffErModelWithSchema,
  evaluateProdSafeModeCommit,
  extractStudioData,
  flattenJsonToTreeNodes,
  groupProfilesByFolderPath,
  loadConnectionFolderMap,
  loadErModelSnapshots,
  loadTxAutoRollbackSeconds,
  mapTransposedCellToOriginal,
  mutateJsonAtPath,
  parseErModelSnapshot,
  resolveEnvRibbonColor,
  saveConnectionColorRibbon,
  saveConnectionFolderAssignment,
  saveErModelSnapshot,
  saveTxAutoRollbackSeconds,
  serializeErModelSnapshot,
  transposeStudioGrid,
  type StudioExtractorFormat,
  type ZenithStorageLike,
} from '../src/utils/zenithStudioTools.ts';
import type { ConnectionProfile } from '../src/api/ipc.ts';
import type { ErdTableModel } from '../src/utils/erdForwardDdl.ts';

const UI_ROOT = path.resolve(import.meta.dirname, '..');

function readUi(rel: string): string {
  return fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
}

function lineCount(rel: string): number {
  return readUi(rel).split(/\r?\n/).length;
}

function createMemoryStorage(): ZenithStorageLike {
  const map = new Map<string, string>();
  return {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => {
      map.set(k, v);
    },
    removeItem: (k) => {
      map.delete(k);
    },
  };
}

function makeProfile(overrides: Partial<ConnectionProfile> & { id: string; name: string }): ConnectionProfile {
  return {
    id: overrides.id,
    name: overrides.name,
    projectId: overrides.projectId ?? 'proj-1',
    dbType: overrides.dbType ?? 'mysql',
    env: overrides.env ?? 'DEV',
    color: overrides.color ?? null,
    comment: overrides.comment ?? null,
    tags: overrides.tags ?? [],
    resourceGroups: overrides.resourceGroups ?? [],
    capabilities: {
      supportsExplain: true,
      supportsTransactions: true,
      supportsSchemaBrowser: true,
    } as ConnectionProfile['capabilities'],
    mode: { kind: 'direct', config: {} },
    fingerprint: { host: '127.0.0.1', port: 3306, database: 'app' },
  };
}

// ==================== 1. Transpose Grid Matrix & Diff Highlighter ====================

test('01. transposeStudioGrid transposes rows<->columns and flags multi-record diffs accurately', () => {
  const cols = ['id', 'status', 'region', 'amount'];
  const rows = [
    { id: 1, status: 'PAID', region: 'cn-north', amount: 120 },
    { id: 2, status: 'PENDING', region: 'cn-north', amount: 120 },
    { id: 3, status: 'PAID', region: 'cn-north', amount: 350 },
  ];
  const full = transposeStudioGrid(cols, rows, { primaryKeys: ['id'] });
  assert.equal(full.records.length, 3);
  assert.equal(full.totalFieldCount, 4);
  assert.equal(full.diffFieldCount, 3);
  assert.equal(full.fields.find((f) => f.column === 'region')?.hasDiff, false);
  assert.equal(full.fields.find((f) => f.column === 'status')?.cells[1].differsFromBaseline, true);

  const diffOnly = transposeStudioGrid(cols, rows, { onlyDiffFields: true, primaryKeys: ['id'] });
  assert.deepEqual(
    diffOnly.fields.map((f) => f.column),
    ['id', 'status', 'amount'],
  );
});

test('02. mapTransposedCellToOriginal maps reverse inline edits with type preservation & NULL support', () => {
  const numEdit = mapTransposedCellToOriginal(4, 'amount', '299.5', false, 100);
  assert.deepEqual(numEdit, { origIdx: 4, column: 'amount', newValue: 299.5, isNull: false });

  const boolEdit = mapTransposedCellToOriginal(2, 'active', 'false', false, true);
  assert.deepEqual(boolEdit, { origIdx: 2, column: 'active', newValue: false, isNull: false });

  const nullEdit = mapTransposedCellToOriginal(1, 'memo', 'ignored', true, 'hello');
  assert.deepEqual(nullEdit, { origIdx: 1, column: 'memo', newValue: null, isNull: true });
});

// ==================== 2. All 12 Custom Data Extractors ====================

test('03. STUDIO_DATA_EXTRACTORS exposes all 12 required formats', () => {
  const expected: StudioExtractorFormat[] = [
    'asciidoc',
    'confluence_wiki',
    'go_struct',
    'html_table',
    'java_record',
    'jira_table',
    'latex',
    'python_dataclass',
    'ts_interface',
    'urlencoded',
    'xml',
    'yaml',
  ];
  assert.deepEqual(
    STUDIO_DATA_EXTRACTORS.map((e) => e.format).sort(),
    expected,
  );
});

test('04. extractStudioData generates valid Confluence, Jira, LaTeX, AsciiDoc & HTML markup tables', () => {
  const cols = ['id', 'user_name', 'note'];
  const rows = [
    { id: 1, user_name: 'Alice', note: 'A & B_1 | 100%' },
    { id: 2, user_name: 'Bob', note: null },
  ];

  const conf = extractStudioData('confluence_wiki', cols, rows);
  assert.ok(conf.startsWith('|| id || user_name || note ||'));
  assert.ok(conf.includes('A & B_1 \\| 100%'));

  const jira = extractStudioData('jira_table', cols, rows);
  assert.ok(jira.startsWith('||id||user_name||note||'));

  const latex = extractStudioData('latex', cols, rows);
  assert.ok(latex.includes('\\begin{tabular}{|l|l|l|}'));
  assert.ok(latex.includes('user\\_name'));
  assert.ok(latex.includes('100\\%'));

  const adoc = extractStudioData('asciidoc', cols, rows);
  assert.ok(adoc.includes('[options="header"]'));
  assert.ok(adoc.includes('|==='));

  const html = extractStudioData('html_table', cols, rows, { tableName: 'users' });
  assert.ok(html.includes('<table data-table="users">'));
  assert.ok(html.includes('A &amp; B_1 | 100%'));
});

test('05. extractStudioData generates valid XML, YAML, and URL-Encoded outputs', () => {
  const cols = ['id', 'label', 'flag'];
  const rows = [
    { id: 10, label: 'a: b', flag: true },
    { id: 11, label: null, flag: false },
  ];

  const xml = extractStudioData('xml', cols, rows, { tableName: 'items' });
  assert.ok(xml.startsWith('<?xml version="1.0" encoding="UTF-8"?>'));
  assert.ok(xml.includes('<label nil="true" />'));

  const yaml = extractStudioData('yaml', cols, rows);
  assert.ok(yaml.includes('- id: 10'));
  assert.ok(yaml.includes('label: "a: b"'));
  assert.ok(yaml.includes('label: null'));

  const enc = extractStudioData('urlencoded', cols, rows);
  assert.ok(enc.includes('id=10&label=a%3A%20b&flag=true'));
});

test('06. extractStudioData generates Go struct, Python dataclass, TS interface & Java record models', () => {
  const cols = ['order_id', 'total_amount', 'is_vip', 'remark'];
  const rows = [
    { order_id: 1001, total_amount: 99.5, is_vip: true, remark: 'ok' },
    { order_id: 1002, total_amount: 42.0, is_vip: false, remark: null },
  ];

  const goCode = extractStudioData('go_struct', cols, rows, { tableName: 'order_summary' });
  assert.ok(goCode.includes('type OrderSummary struct {'));
  assert.ok(goCode.includes('OrderId int64 `json:"order_id" db:"order_id"`'));
  assert.ok(goCode.includes('Remark *string'));

  const pyCode = extractStudioData('python_dataclass', cols, rows, { tableName: 'order_summary' });
  assert.ok(pyCode.includes('@dataclass'));
  assert.ok(pyCode.includes('class OrderSummary:'));
  assert.ok(pyCode.includes('remark: Optional[str] = None'));

  const tsCode = extractStudioData('ts_interface', cols, rows, { tableName: 'order_summary' });
  assert.ok(tsCode.includes('export interface OrderSummary {'));
  assert.ok(tsCode.includes('remark: string | null;'));

  const javaCode = extractStudioData('java_record', cols, rows, { tableName: 'order_summary' });
  assert.ok(javaCode.includes('public record OrderSummary('));
  assert.ok(javaCode.includes('Long orderId'));
  assert.ok(javaCode.includes('Double totalAmount'));
});

// ==================== 3. JSON Tree Flattener/Mutator & Surgical JSON Patch ====================

test('07. flattenJsonToTreeNodes & mutateJsonAtPath flatten, set, and remove nested JSON paths immutably', () => {
  const doc = { user: { name: 'Alice', roles: ['admin', 'dba'] }, active: true };
  const expanded = new Set(['$', '$.user', '$.user.roles']);
  const nodes = flattenJsonToTreeNodes(doc, { expandedPaths: expanded });
  const role0 = nodes.find((n) => n.jsonPath === '$.user.roles[0]');
  assert.ok(role0);
  assert.equal(role0.pgPath, '{user,roles,0}');
  assert.equal(role0.value, 'admin');

  const updated = mutateJsonAtPath(doc, '$.user.roles[1]', 'set', 'auditor') as typeof doc;
  assert.equal(updated.user.roles[1], 'auditor');
  assert.equal(doc.user.roles[1], 'dba'); // immutable

  const removed = mutateJsonAtPath(updated, '$.active', 'remove') as Record<string, unknown>;
  assert.equal('active' in removed, false);
});

test('08. buildSurgicalJsonUpdateFallback generates dialect-specific JSON_SET/jsonb_set with optimistic lock', () => {
  const mysql = buildSurgicalJsonUpdateFallback({
    dialect: 'mysql',
    database: 'shop',
    tableName: 'orders',
    jsonColumn: 'meta',
    jsonPath: '$.shipping.carrier',
    operation: 'set',
    newValueJson: '"SF"',
    expectedOldValueJson: '"EMS"',
    pkColumns: ['id'],
    pkValues: [101],
  });
  assert.equal(mysql.optimisticWhereApplied, true);
  assert.match(mysql.sql, /JSON_SET\(/);
  assert.match(mysql.sql, /JSON_EXTRACT\(/);

  const pg = buildSurgicalJsonUpdateFallback({
    dialect: 'postgres',
    database: 'public',
    tableName: 'orders',
    jsonColumn: 'meta',
    jsonPath: '$.shipping.carrier',
    operation: 'set',
    newValueJson: '"SF"',
    expectedOldValueJson: '"EMS"',
    pkColumns: ['id'],
    pkValues: [101],
  });
  assert.match(pg.sql, /jsonb_set\(/);
  assert.match(pg.sql, /\{shipping,carrier\}/);

  const pgRemove = buildSurgicalJsonUpdateFallback({
    dialect: 'postgres',
    tableName: 'orders',
    jsonColumn: 'meta',
    jsonPath: '$.legacy',
    operation: 'remove',
    pkColumns: ['id'],
    pkValues: [101],
  });
  assert.match(pgRemove.sql, /#- '\{legacy\}'/);
});

// ==================== 4. Heatmap, Data Bar % & Inline SVG Sparkline ====================

test('09. computeNumericColumnDistribution, computeHeatmapCellStyle, computeCellDataBarPercent & buildInlineSvgSparkline', () => {
  const rows = [{ score: 10 }, { score: 50 }, { score: 90 }, { score: 110 }];
  const dist = computeNumericColumnDistribution(['score'], rows);
  assert.ok(dist.score);
  assert.equal(dist.score.min, 10);
  assert.equal(dist.score.max, 110);
  assert.equal(dist.score.trend, 'up');
  assert.ok(dist.score.sparklinePoints.length > 0);

  const hmLow = computeHeatmapCellStyle(10, dist.score, 'blue');
  const hmHigh = computeHeatmapCellStyle(110, dist.score, 'blue');
  assert.ok(hmLow && hmHigh && hmHigh.ratio > hmLow.ratio);

  const hmDiv = computeHeatmapCellStyle(95, dist.score, 'diverging');
  assert.ok(hmDiv && hmDiv.background.includes('rgba(229, 72, 77'));

  const bar = computeCellDataBarPercent(60, { min: 10, max: 110 });
  assert.equal(bar?.percent, 50);
  assert.equal(bar?.isNegative, false);

  const negBar = computeCellDataBarPercent(-50, { min: -100, max: 100 });
  assert.equal(negBar?.isNegative, true);
  assert.equal(negBar?.zeroOffsetPercent, 50);

  const spark = buildInlineSvgSparkline([5, 10, 8, 20], 80, 20);
  assert.ok(spark.areaPath.startsWith('M '));
  assert.equal(spark.trend, 'up');
});

// ==================== 5. Multi-Level Connection Folder Tree & Color Ribbons ====================

test('10. groupProfilesByFolderPath builds nested / folders with persisted assignments & env ribbons', () => {
  const store = createMemoryStorage();
  const p1 = makeProfile({ id: 'p1', name: 'Order Primary', env: 'PROD' });
  const p2 = makeProfile({ id: 'p2', name: 'Order Replica', env: 'PROD' });
  const p3 = makeProfile({ id: 'p3', name: 'Staging BI', env: 'UAT', resourceGroups: ['分析集群/BI'] });
  const p4 = makeProfile({ id: 'p4', name: 'Local Dev', env: 'DEV' });

  saveConnectionFolderAssignment('p1', '生产核心/交易库', store);
  saveConnectionFolderAssignment('p2', '生产核心/交易库/只读节点', store);
  saveConnectionColorRibbon('p4', '#8b5cf6', store);

  const fMap = loadConnectionFolderMap(store);
  assert.equal(fMap.p1, '生产核心/交易库');

  const tree = groupProfilesByFolderPath([p1, p2, p3, p4], fMap, { p4: '#8b5cf6' });
  assert.equal(tree.rootProfiles.length, 1);
  assert.equal(tree.rootProfiles[0].id, 'p4');
  assert.equal(tree.ribbonByProfileId.p1, ENV_RIBBON_COLORS.PROD);
  assert.equal(tree.ribbonByProfileId.p4, '#8b5cf6');
  assert.equal(resolveEnvRibbonColor('DEV'), ENV_RIBBON_COLORS.DEV);

  const prodRoot = tree.folders.find((f) => f.name === '生产核心');
  assert.ok(prodRoot);
  assert.equal(prodRoot.totalCount, 2);
  assert.equal(prodRoot.children[0].name, '交易库');
  assert.equal(prodRoot.children[0].children[0].name, '只读节点');
});

// ==================== 6. Uncommitted Tx Countdown & PROD Safe-Mode ====================

test('11. computeTxGuardCountdown tracks duration, severity, idle auto-rollback & storage prefs', () => {
  const store = createMemoryStorage();
  assert.equal(loadTxAutoRollbackSeconds(store), 300);
  assert.equal(saveTxAutoRollbackSeconds(120, store), 120);
  assert.equal(loadTxAutoRollbackSeconds(store), 120);

  const warn = computeTxGuardCountdown({
    inTransaction: true,
    startedAtMs: 0,
    lastActivityMs: 0,
    nowMs: 65_000,
    autoRollbackIdleSec: 120,
  });
  assert.equal(warn.severity, 'warn');
  assert.equal(warn.remainingAutoRollbackSec, 55);
  assert.equal(warn.shouldAutoRollback, false);

  const expired = computeTxGuardCountdown({
    inTransaction: true,
    startedAtMs: 0,
    lastActivityMs: 0,
    nowMs: 125_000,
    autoRollbackIdleSec: 120,
  });
  assert.equal(expired.severity, 'critical');
  assert.equal(expired.shouldAutoRollback, true);
  assert.equal(expired.formattedRemaining, '00:00');
});

test('12. evaluateProdSafeModeCommit requires exact confirmation token on PROD and allows non-PROD', () => {
  const devRes = evaluateProdSafeModeCommit({ env: 'DEV', database: 'dev_db', typedConfirmation: '' });
  assert.equal(devRes.required, false);
  assert.equal(devRes.matched, true);

  const prodFail = evaluateProdSafeModeCommit({ env: 'PROD', database: 'trade_core', typedConfirmation: 'yes' });
  assert.equal(prodFail.required, true);
  assert.equal(prodFail.expectedToken, 'trade_core');
  assert.equal(prodFail.matched, false);

  const prodPass = evaluateProdSafeModeCommit({ env: 'PROD', database: 'trade_core', typedConfirmation: 'trade_core' });
  assert.equal(prodPass.matched, true);
});

// ==================== 7. Model-First ER Snapshots & Two-Way ALTER Diff ====================

test('13. ER .pacer-model.json snapshot serializer, parser, and persistence roundtrip cleanly', () => {
  const store = createMemoryStorage();
  const tbl: ErdTableModel = {
    tableName: 'orders',
    comment: '订单主表',
    columns: [
      { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
      { name: 'amount', dataType: 'DECIMAL(18,2)', nullable: false, isPrimaryKey: false },
    ],
  };
  const snap = serializeErModelSnapshot({
    versionTag: 'v1.0-init',
    dbName: 'shop',
    dialect: 'mysql',
    notes: 'Initial model',
    tables: [tbl],
    foreignKeys: [],
  });
  saveErModelSnapshot('p1:shop', snap, store);
  const loaded = loadErModelSnapshots('p1:shop', store);
  assert.equal(loaded.length, 1);
  assert.equal(loaded[0].versionTag, 'v1.0-init');

  const parsed = parseErModelSnapshot(JSON.stringify(snap));
  assert.ok(parsed && parsed.tables[0].tableName === 'orders');

  const afterDel = deleteErModelSnapshot('p1:shop', snap.id, store);
  assert.equal(afterDel.length, 0);
});

test('14. diffErModelWithSchema computes two-way Model <-> Live ALTER statements accurately', () => {
  const modelTables: ErdTableModel[] = [
    {
      tableName: 'orders',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'status', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
        { name: 'tenant_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
      ],
    },
    {
      tableName: 'audit_logs',
      columns: [{ name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true }],
    },
  ];
  const liveTables: ErdTableModel[] = [
    {
      tableName: 'orders',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'status', dataType: 'VARCHAR(32)', nullable: true, isPrimaryKey: false },
        { name: 'legacy_col', dataType: 'TEXT', nullable: true, isPrimaryKey: false },
      ],
    },
  ];

  const forward = diffErModelWithSchema(modelTables, liveTables, {
    direction: 'model_to_live',
    dialect: 'mysql',
  });
  assert.equal(forward.items.some((i) => i.kind === 'add_column' && i.columnName === 'tenant_id'), true);
  assert.equal(forward.items.some((i) => i.kind === 'modify_column' && i.columnName === 'status'), true);
  assert.equal(forward.items.some((i) => i.kind === 'drop_column' && i.columnName === 'legacy_col'), true);
  assert.equal(forward.items.some((i) => i.kind === 'create_table' && i.tableName === 'audit_logs'), true);
  assert.equal(forward.destructiveCount, 1);

  const reversePg = diffErModelWithSchema(modelTables, liveTables, {
    direction: 'live_to_model',
    dialect: 'postgres',
  });
  assert.match(reversePg.fullSql, /ALTER TABLE "orders" ALTER COLUMN "status" TYPE VARCHAR\(32\)/);
  assert.match(reversePg.fullSql, /DROP TABLE "audit_logs"/);
});

// ==================== 8. 7 New Cohesive Vue 3 Components Verification ====================

test('15. TransposedMatrixView wires transposeStudioGrid, 仅看差异字段, inline edit & 12 extractors', () => {
  const src = readUi('src/components/grid/TransposedMatrixView.vue');
  assert.ok(src.includes('transposeStudioGrid'));
  assert.ok(src.includes('mapTransposedCellToOriginal'));
  assert.ok(src.includes('STUDIO_DATA_EXTRACTORS'));
  assert.ok(src.includes('extractStudioData'));
  assert.ok(src.includes('仅看差异字段'));
});

test('16. JsonTreeSurgicalEditor wires buildSurgicalJsonPathUpdate, flattenJsonToTreeNodes & fallback builder', () => {
  const src = readUi('src/components/grid/JsonTreeSurgicalEditor.vue');
  assert.ok(src.includes('buildSurgicalJsonPathUpdate'));
  assert.ok(src.includes('flattenJsonToTreeNodes'));
  assert.ok(src.includes('mutateJsonAtPath'));
  assert.ok(src.includes('buildSurgicalJsonUpdateFallback'));
  assert.ok(src.includes('JSON_SET / jsonb_set'));
});

test('17. LiveTableTailPanel wires tailTableLiveChanges, cursor selector, pause/resume & rate sparkline', () => {
  const src = readUi('src/components/grid/LiveTableTailPanel.vue');
  assert.ok(src.includes('tailTableLiveChanges'));
  assert.ok(src.includes('buildInlineSvgSparkline'));
  assert.ok(src.includes('Live Table Tail'));
  assert.ok(src.includes('暂停追踪'));
  assert.ok(src.includes('游标列'));
});

test('18. SqlOutlineAndQuickDocDrawer wires parseSqlStructureOutline (Alt+7) & inspectObjectQuickDoc (Ctrl+Q)', () => {
  const src = readUi('src/components/editor/SqlOutlineAndQuickDocDrawer.vue');
  assert.ok(src.includes('parseSqlStructureOutline'));
  assert.ok(src.includes('inspectObjectQuickDoc'));
  assert.ok(src.includes('Alt+7'));
  assert.ok(src.includes('Ctrl+Q'));
  assert.ok(src.includes('单独运行此 CTE'));
});

test('19. UncommittedTxGuardBanner wires countdown, idle auto-rollback & PROD Safe-Mode confirmation', () => {
  const src = readUi('src/components/editor/UncommittedTxGuardBanner.vue');
  assert.ok(src.includes('computeTxGuardCountdown'));
  assert.ok(src.includes('evaluateProdSafeModeCommit'));
  assert.ok(src.includes('PROD Safe-Mode'));
  assert.ok(src.includes('ROLLBACK'));
  assert.ok(src.includes('COMMIT'));
});

test('20. ZenithPolicyAndRlsModal wires all 3 tabs: Plan Regression, Policy DSL & PG RLS Simulator', () => {
  const src = readUi('src/components/ZenithPolicyAndRlsModal.vue');
  assert.ok(src.includes('detectPlanRegressionStudio'));
  assert.ok(src.includes('evaluateCustomPolicyDslStudio'));
  assert.ok(src.includes('simulatePgRlsPolicy'));
  assert.ok(src.includes('plan-regression') && src.includes('policy-dsl') && src.includes('pg-rls'));
});

test('21. ConnectionFolderAndDiagModal wires multi-level folder organizer & exportRedactedDiagnosticBundle', () => {
  const src = readUi('src/components/ConnectionFolderAndDiagModal.vue');
  assert.ok(src.includes('groupProfilesByFolderPath'));
  assert.ok(src.includes('exportRedactedDiagnosticBundle'));
  assert.ok(src.includes('.pacer-diag'));
  assert.ok(src.includes('生产核心/交易库'));
});

// ==================== 9. Upgraded Components & Static Wiring Verification ====================

test('22. ImportWizard integrates Dirty-Data Wrangler step with cleanAndPreviewImportData', () => {
  const src = readUi('src/components/ImportWizard.vue');
  assert.ok(src.includes('cleanAndPreviewImportData'));
  assert.ok(src.includes('Dirty-Data Wrangler'));
  assert.ok(src.includes('stripCurrencyThousands'));
  assert.ok(src.includes('normalizeIsoDates'));
  assert.ok(src.includes('deduplicateColumns'));
});

test('23. ErDiagramModal integrates Model-First .pacer-model.json snapshots & Model<->Live two-way ALTER sync', () => {
  const src = readUi('src/components/ErDiagramModal.vue');
  assert.ok(src.includes('serializeErModelSnapshot'));
  assert.ok(src.includes('diffErModelWithSchema'));
  assert.ok(src.includes('.pacer-model.json'));
  assert.ok(src.includes('model_to_live') && src.includes('live_to_model'));
});

test('24. AutomationTasksModal supports scheduled data_sync & data_dictionary job types', () => {
  const src = readUi('src/components/AutomationTasksModal.vue');
  assert.ok(src.includes("kind: 'data_sync'"));
  assert.ok(src.includes("kind: 'data_dictionary'"));
  assert.ok(src.includes('定时数据同步对账'));
  assert.ok(src.includes('定时数据字典归档'));
});

test('25. DatabaseTree renders collapsible multi-level Connection Folder Groups & Ctrl+Q Quick Doc action', () => {
  const src = readUi('src/components/DatabaseTree.vue');
  assert.ok(src.includes('groupProfilesByFolderPath'));
  assert.ok(src.includes('projectTreeEntries'));
  assert.ok(src.includes('快速对象文档 (Ctrl+Q)...'));
  assert.ok(src.includes("'open-quick-doc'"));
  assert.ok(src.includes("'open-folder-organizer'"));
});

test('26. CellPreviewDrawer, ResultGrid & GridToolbarStrip wire TransposedMatrixView, JsonTreeSurgicalEditor, LiveTableTailPanel, Heatmap/Sparklines & 12 Extractors', () => {
  const drawer = readUi('src/components/CellPreviewDrawer.vue');
  const grid = readUi('src/components/ResultGrid.vue');
  const strip = readUi('src/components/grid/GridToolbarStrip.vue');

  assert.ok(drawer.includes('JsonTreeSurgicalEditor'));
  assert.ok(drawer.includes('JSON 树修补'));
  assert.ok(grid.includes('TransposedMatrixView'));
  assert.ok(grid.includes('LiveTableTailPanel'));
  assert.ok(grid.includes('useResultGridZenithHelpers'));
  assert.ok(strip.includes('STUDIO_DATA_EXTRACTORS'));
  assert.ok(strip.includes('热力色阶'));
  assert.ok(strip.includes('趋势迷你图'));
  assert.ok(strip.includes('实时流 Tail'));
});

test('27. StudioModalMountRegistry, useGlobalKeymapDispatcher (Alt+7 & Ctrl+Q), CommandPaletteModal & App.vue are cleanly wired', () => {
  const reg = readUi('src/components/workspace/StudioModalMountRegistry.vue');
  const keymapDisp = readUi('src/composables/useGlobalKeymapDispatcher.ts');
  const cmdPal = readUi('src/components/CommandPaletteModal.vue');
  const app = readUi('src/App.vue');

  assert.ok(reg.includes('import ZenithPolicyAndRlsModal'));
  assert.ok(reg.includes('import ConnectionFolderAndDiagModal'));
  assert.ok(reg.includes('<ZenithPolicyAndRlsModal'));
  assert.ok(reg.includes('<ConnectionFolderAndDiagModal'));

  assert.ok(keymapDisp.includes("e.code === 'Digit7'") && keymapDisp.includes('toggleSqlOutline'));
  assert.ok(keymapDisp.includes("keyLow === 'q'") && keymapDisp.includes('openQuickObjectDoc'));

  assert.ok(cmdPal.includes('ZENITH_V01029_COMMAND_IDS'));
  assert.ok(app.includes('<SqlOutlineAndQuickDocDrawer'));
  assert.ok(app.includes('<UncommittedTxGuardBanner'));
  assert.ok(app.includes(':zenith-modals="zenithModalRegistryProps"'));
});

// ==================== 10. Monolith Slimming Budgets & Execution Default Tab ====================

test('28. ALL 4 monolith slimming budgets are strictly satisfied (Modals <4800, CodeEditor <4800, App <9100, ResultGrid <8000)', () => {
  const modalsLines = lineCount('src/components/Modals.vue');
  const editorLines = lineCount('src/components/CodeEditor.vue');
  const appLines = lineCount('src/App.vue');
  const gridLines = lineCount('src/components/ResultGrid.vue');

  assert.ok(modalsLines < 4800, `Expected Modals.vue < 4,800 lines, got ${modalsLines}`);
  assert.ok(editorLines < 4800, `Expected CodeEditor.vue < 4,800 lines, got ${editorLines}`);
  assert.ok(appLines < 9100, `Expected App.vue < 9,100 lines, got ${appLines}`);
  assert.ok(gridLines < 8000, `Expected ResultGrid.vue < 8,000 lines, got ${gridLines}`);
});

test('29. SQL execution default service tab remains strictly on Results (result)', () => {
  const app = readUi('src/App.vue');
  const batchStart = app.indexOf('async function executeStatementsBatch(');
  const batchEnd = app.indexOf('async function handleServerQueryPage(');
  assert.ok(batchStart > 0 && batchEnd > batchStart);
  assert.match(app.slice(batchStart, batchEnd), /openServiceTab\(\s*'result'\s*\)/);
});

// ==================== 11. Security, Copy Policy, Static Imports, 17 Locales & Locked IPC ====================

test('30. Zero eval/new Function, zero defineAsyncComponent, zero interactive data-tauri-drag-region, and zero tech-stack leakage across all new v0.10.29 files', () => {
  const files = [
    'src/utils/zenithStudioTools.ts',
    'src/composables/useZenithStudioWorkspace.ts',
    'src/composables/useResultGridZenithHelpers.ts',
    'src/components/grid/TransposedMatrixView.vue',
    'src/components/grid/JsonTreeSurgicalEditor.vue',
    'src/components/grid/LiveTableTailPanel.vue',
    'src/components/editor/SqlOutlineAndQuickDocDrawer.vue',
    'src/components/editor/UncommittedTxGuardBanner.vue',
    'src/components/ZenithPolicyAndRlsModal.vue',
    'src/components/ConnectionFolderAndDiagModal.vue',
    'src/components/modals/KeymapAndTemplatesModal.vue',
    'src/components/workspace/EditorTabContextMenu.vue',
    'src/components/workspace/MarkdownPreviewPane.vue',
    'src/components/workspace/StudioEmptyEditorState.vue',
    'src/components/workspace/StudioStatusBar.vue',
  ];
  const forbiddenStackRe =
    /\b(?:Tauri|CodeMirror|Electron|WebView2|WKWebView|WebAssembly|WASM|Spring\s*Boot|Flutter|SQLCipher|Tokio)\b|Vue\s*3|Rust\s*原生|github\.com\/wmsir/i;

  for (const rel of files) {
    const src = readUi(rel);
    assert.equal(/\beval\s*\(|\bnew\s+Function\s*\(/.test(src), false, `Forbidden eval/Function in ${rel}`);
    assert.doesNotMatch(src, /defineAsyncComponent\s*\(/, `Forbidden defineAsyncComponent in ${rel}`);
    assert.doesNotMatch(
      src,
      /<(?:button|input|select|textarea|a)\b[^>]*data-tauri-drag-region/,
      `Forbidden data-tauri-drag-region on interactive element in ${rel}`,
    );
    assert.equal(forbiddenStackRe.test(src), false, `Forbidden tech-stack copy in ${rel}`);
  }
});

test('31. All 17 locale bundles maintain 100% key parity, placeholder parity & zero forbidden copy', () => {
  const locales = [
    'en', 'zh-CN', 'zh-TW', 'de', 'ja', 'hi', 'fr', 'ru',
    'it', 'pt', 'ko', 'es', 'tr', 'id', 'nl', 'ar', 'vi',
  ];
  const en = JSON.parse(readUi('src/i18n/locales/en.json')) as {
    messages: Record<string, string>;
    phrases: Record<string, string>;
  };
  const enMsgKeys = Object.keys(en.messages).sort();
  const enPhraseKeys = Object.keys(en.phrases).sort();
  const phRe = /\{[a-zA-Z0-9_]+\}/g;
  const forbiddenRe = /\b(?:Tauri|CodeMirror|Electron|WebView2|WebAssembly|Spring\s*Boot|Flutter|SQLCipher)\b|Vue\s*3|Rust\s*原生|github\.com\/wmsir/i;

  const expectedV01029Keys = [
    'transposedMatrixTitle',
    'customDataExtractorsTitle',
    'jsonTreeSurgicalEditorTitle',
    'liveTableTailTitle',
    'sqlOutlineTitle',
    'quickObjectDocTitle',
    'uncommittedTxGuardTitle',
    'planRegressionHintTitle',
    'policyAsCodeDslTitle',
    'pgRlsSimulatorTitle',
    'connectionFolderOrganizerTitle',
    'redactedDiagBundleTitle',
    'dirtyDataWranglerTitle',
    'erModelSnapshotsTitle',
  ];
  for (const k of expectedV01029Keys) {
    assert.ok(k in en.messages, `Missing v0.10.29 i18n key ${k}`);
  }

  for (const loc of locales) {
    const raw = readUi(`src/i18n/locales/${loc}.json`);
    assert.equal(forbiddenRe.test(raw), false, `Forbidden tech-stack copy in locale ${loc}`);
    const cur = JSON.parse(raw) as {
      messages: Record<string, string>;
      phrases: Record<string, string>;
    };
    assert.deepEqual(Object.keys(cur.messages).sort(), enMsgKeys, `messages mismatch in ${loc}`);
    assert.deepEqual(Object.keys(cur.phrases).sort(), enPhraseKeys, `phrases mismatch in ${loc}`);
    for (const k of enMsgKeys) {
      const a = (en.messages[k].match(phRe) ?? []).sort();
      const b = (cur.messages[k].match(phRe) ?? []).sort();
      assert.deepEqual(b, a, `placeholder mismatch in ${loc}.messages.${k}`);
    }
  }
});

test('32. Locked ipc.ts exports all 9 v0.10.29 Zenith IPC APIs intact', () => {
  const ipc = readUi('src/api/ipc.ts');
  for (const fn of [
    'inspectObjectQuickDoc',
    'parseSqlStructureOutline',
    'buildSurgicalJsonPathUpdate',
    'tailTableLiveChanges',
    'cleanAndPreviewImportData',
    'simulatePgRlsPolicy',
    'detectPlanRegressionStudio',
    'evaluateCustomPolicyDslStudio',
    'exportRedactedDiagnosticBundle',
  ]) {
    assert.ok(ipc.includes(`export async function ${fn}`), `Missing locked IPC function ${fn}`);
  }
});
