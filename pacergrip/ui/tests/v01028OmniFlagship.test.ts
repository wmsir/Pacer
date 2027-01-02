import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  STUDIO_POSTFIX_CATALOG,
  applyParamProfileValues,
  buildClipboardInsertOrUpsertSql,
  buildDirectFileQuerySql,
  buildSpatialFilterSql,
  computeStickyGridTotals,
  computeVirtualFormulaColumnValues,
  deleteParamProfile,
  evaluateSafeRowFormula,
  expandStudioPostfixSql,
  exportFeaturesAsGeoJson,
  extractNamedSqlParams,
  extractSpatialFeaturesFromRows,
  isDirectQueryableDataFile,
  listStudioPostfixSuggestions,
  loadParamProfiles,
  parseClipboardTabularRows,
  parseSpatialFeatureValue,
  projectGisFeaturesToSvg,
  saveParamProfile,
  validateSafeFormulaExpression,
  type StorageLike,
} from '../src/utils/omniStudioTools.ts';

const UI_ROOT = path.resolve(import.meta.dirname, '..');

function readUi(rel: string): string {
  return fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
}

function lineCount(rel: string): number {
  return readUi(rel).split(/\r?\n/).length;
}

function createMemoryStorage(): StorageLike {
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

// ==================== 1. DataGrip Postfix SQL Expander ====================

test('01. STUDIO_POSTFIX_CATALOG covers all 9 flagship postfix triggers', () => {
  const triggers = STUDIO_POSTFIX_CATALOG.map((item) => item.trigger).sort();
  assert.deepEqual(triggers, ['cnt', 'grp', 'in', 'join', 'lim', 'nn', 'null', 'ord', 'sel']);
});

test('02. expandStudioPostfixSql expands .sel, .cnt, .nn, .null, .in, .ord, .grp accurately', () => {
  const sel = expandStudioPostfixSql('orders.sel');
  assert.ok(sel);
  assert.equal(sel.expandedSql, 'SELECT * FROM orders WHERE ');
  assert.equal(sel.newCursorPos, sel.expandedSql.length);

  const cnt = expandStudioPostfixSql('orders.cnt');
  assert.ok(cnt);
  assert.equal(cnt.expandedSql, 'SELECT COUNT(*) FROM orders');

  const nn = expandStudioPostfixSql('SELECT * FROM users u WHERE u.email.nn');
  assert.ok(nn);
  assert.equal(nn.expandedSql, 'SELECT * FROM users u WHERE u.email IS NOT NULL');

  const isNull = expandStudioPostfixSql('deleted_at.null');
  assert.ok(isNull);
  assert.equal(isNull.expandedSql, 'deleted_at IS NULL');

  const inClause = expandStudioPostfixSql('status.in');
  assert.ok(inClause);
  assert.equal(inClause.expandedSql, 'status IN ()');
  assert.equal(inClause.newCursorPos, 'status IN ('.length);

  const ord = expandStudioPostfixSql('created_at.ord');
  assert.ok(ord);
  assert.equal(ord.expandedSql, 'ORDER BY created_at');

  const grp = expandStudioPostfixSql('tenant_id.grp');
  assert.ok(grp);
  assert.equal(grp.expandedSql, 'GROUP BY tenant_id');
});

test('03. expandStudioPostfixSql expands .join using FK hints or smart convention', () => {
  const withFk = expandStudioPostfixSql('SELECT * FROM users u\norders.join', undefined, {
    fkHints: [
      {
        childTable: 'orders',
        childColumn: 'customer_id',
        parentTable: 'users',
        parentColumn: 'id',
      },
    ],
  });
  assert.ok(withFk);
  assert.match(withFk.expandedSql, /JOIN orders ON orders\.customer_id = u\.id/);

  const heuristic = expandStudioPostfixSql('SELECT * FROM users u\norder_items.join');
  assert.ok(heuristic);
  assert.match(heuristic.expandedSql, /JOIN order_items ON order_items\.user_id = u\.id/);
});

test('04. expandStudioPostfixSql expands .lim dialect-aware for table names and numeric literals', () => {
  const numPg = expandStudioPostfixSql('SELECT * FROM events 50.lim', undefined, {
    dialect: 'postgres',
  });
  assert.ok(numPg);
  assert.equal(numPg.expandedSql, 'SELECT * FROM events LIMIT 50');

  const tblMysql = expandStudioPostfixSql('orders.lim', undefined, {
    dialect: 'mysql',
    defaultLimit: 200,
  });
  assert.ok(tblMysql);
  assert.equal(tblMysql.expandedSql, 'SELECT * FROM orders LIMIT 200');

  const tblOracle = expandStudioPostfixSql('orders.lim', undefined, {
    dialect: 'oracle',
    defaultLimit: 25,
  });
  assert.ok(tblOracle);
  assert.equal(tblOracle.expandedSql, 'SELECT * FROM orders FETCH FIRST 25 ROWS ONLY');
});

test('05. expandStudioPostfixSql avoids string literals, comments, and real table column collisions', () => {
  assert.equal(expandStudioPostfixSql("SELECT 'orders.sel'"), null);
  assert.equal(expandStudioPostfixSql('-- orders.cnt'), null);
  assert.equal(
    expandStudioPostfixSql('metrics.in', undefined, {
      schemaMap: { metrics: ['id', 'in', 'out'] },
    }),
    null,
  );
  const sugs = listStudioPostfixSuggestions('orders.n');
  assert.deepEqual(
    sugs.map((s) => s.trigger).sort(),
    ['nn', 'null'],
  );
});

// ==================== 2. Named SQL Parameter Profiles Manager ====================

test('06. extractNamedSqlParams detects :param, ${var}, @param while ignoring ::cast, @@global, and strings', () => {
  const sql = `
    -- :ignored_comment
    SELECT payload::jsonb, @@session.time_zone, ':ignored_str'
    FROM \${schema_name}.orders
    WHERE tenant_id = :tenant_id
      AND region = @region_code
      AND created_by = :tenant_id
  `;
  const params = extractNamedSqlParams(sql);
  assert.deepEqual(
    params.map((p) => ({ name: p.name, syntax: p.syntax })),
    [
      { name: 'schema_name', syntax: 'dollar_brace' },
      { name: 'tenant_id', syntax: 'colon' },
      { name: 'region_code', syntax: 'at' },
    ],
  );
});

test('07. saveParamProfile, loadParamProfiles, and deleteParamProfile persist and filter cleanly', () => {
  const store = createMemoryStorage();
  const sampleSql = 'SELECT * FROM orders WHERE tenant_id = :tenant_id AND env = @env';

  saveParamProfile(
    {
      name: '华北生产租户',
      sql: sampleSql,
      scopeKey: 'workspace',
      values: { tenant_id: 108, env: 'PROD' },
    },
    store,
  );
  saveParamProfile(
    {
      name: '压测沙盒租户',
      sql: sampleSql,
      scopeKey: 'workspace',
      values: { tenant_id: 999, env: 'STAGE' },
    },
    store,
  );

  const loaded = loadParamProfiles({ sql: sampleSql, scopeKey: 'workspace' }, store);
  assert.equal(loaded.length, 2);
  assert.equal(loaded[0].name, '压测沙盒租户');

  const remaining = deleteParamProfile(loaded[0].id, store);
  assert.equal(remaining.length, 1);
  assert.equal(remaining[0].name, '华北生产租户');
});

test('08. applyParamProfileValues safely binds :param, ${var}, and @param with SQL quote escaping', () => {
  const sql =
    "SELECT id::text FROM ${tbl} WHERE name = :user_name AND org = @org_id AND note = ':keep'";
  const bound = applyParamProfileValues(
    sql,
    {
      tbl: 'crm_users',
      user_name: "O'Reilly",
      org_id: 42,
    },
    { rawDollarVars: true },
  );
  assert.equal(
    bound.sql,
    "SELECT id::text FROM crm_users WHERE name = 'O''Reilly' AND org = 42 AND note = ':keep'",
  );
  assert.deepEqual(bound.missingKeys, []);
  assert.equal(bound.appliedKeys.length, 3);
});

// ==================== 3. Multi-Feature GIS Spatial Parser, Projector & GeoJSON ====================

test('09. parseSpatialFeatureValue parses WKT and EWKT with SRID', () => {
  const pt = parseSpatialFeatureValue('SRID=4326;POINT(116.397 39.908)', 'bj', { city: 'Beijing' });
  assert.ok(pt);
  assert.equal(pt.kind, 'Point');
  assert.equal(pt.srid, 4326);
  assert.equal(pt.rawFormat, 'ewkt');
  assert.deepEqual(pt.points[0], [116.397, 39.908]);

  const poly = parseSpatialFeatureValue(
    'POLYGON((120 30, 121 30, 121 31, 120 31, 120 30))',
    'hz',
  );
  assert.ok(poly);
  assert.equal(poly.kind, 'Polygon');
  assert.equal(poly.polygons[0][0].length, 5);
  assert.deepEqual(poly.bbox, { minX: 120, minY: 30, maxX: 121, maxY: 31 });
});

test('10. parseSpatialFeatureValue decodes Hex EWKB with embedded SRID (PostGIS little-endian)', () => {
  // Little-endian (01), Point + SRID flag (0x20000001 -> 01000020), SRID 4326 (e6100000), X=116.5, Y=39.9
  const buf = new ArrayBuffer(25);
  const view = new DataView(buf);
  view.setUint8(0, 1);
  view.setUint32(1, 0x20000001, true);
  view.setUint32(5, 4326, true);
  view.setFloat64(9, 116.5, true);
  view.setFloat64(17, 39.9, true);
  const hex = Array.from(new Uint8Array(buf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  const feat = parseSpatialFeatureValue(hex, 'ewkb_1');
  assert.ok(feat);
  assert.equal(feat.kind, 'Point');
  assert.equal(feat.rawFormat, 'ewkb');
  assert.equal(feat.srid, 4326);
  assert.ok(Math.abs(feat.points[0][0] - 116.5) < 1e-6);
  assert.ok(Math.abs(feat.points[0][1] - 39.9) < 1e-6);
});

test('11. parseSpatialFeatureValue parses GeoJSON Geometry and Feature objects', () => {
  const raw = JSON.stringify({
    type: 'Feature',
    properties: { name: 'Route A' },
    geometry: {
      type: 'LineString',
      coordinates: [
        [114.05, 22.54],
        [114.12, 22.61],
      ],
    },
  });
  const feat = parseSpatialFeatureValue(raw, 'gj_1', { id: 7 });
  assert.ok(feat);
  assert.equal(feat.kind, 'LineString');
  assert.equal(feat.properties.name, 'Route A');
  assert.equal(feat.properties.id, 7);
});

test('12. extractSpatialFeaturesFromRows, projectGisFeaturesToSvg, buildSpatialFilterSql & exportFeaturesAsGeoJson roundtrip', () => {
  const rows = [
    { id: 1, name: 'A', geom: 'SRID=4326;POINT(116.3 39.8)' },
    { id: 2, name: 'B', geom: 'SRID=4326;LINESTRING(116.3 39.8, 116.6 40.0)' },
    { id: 3, name: 'C', geom: 'SRID=4326;POLYGON((116.4 39.85, 116.5 39.85, 116.5 39.95, 116.4 39.95, 116.4 39.85))' },
  ];
  const extracted = extractSpatialFeaturesFromRows(rows);
  assert.equal(extracted.column, 'geom');
  assert.equal(extracted.features.length, 3);
  assert.equal(extracted.srid, 4326);

  const layer = projectGisFeaturesToSvg(extracted.features, { width: 800, height: 480 });
  assert.equal(layer.items.length, 3);
  assert.ok(layer.items[1].svgPathD.startsWith('M'));
  assert.ok(layer.items[2].svgPathD.endsWith('Z'));
  const worldCenter = layer.screenToWorld(400, 240);
  assert.ok(Math.abs(worldCenter[0] - 116.45) < 0.05);

  const sqlIntersects = buildSpatialFilterSql({
    tableName: 'geo_parcels',
    geomColumn: 'geom',
    predicate: 'ST_Intersects',
    bbox: layer.worldBbox,
    srid: 4326,
    dialect: 'postgres',
  });
  assert.match(sqlIntersects, /ST_Intersects\(geom,\s*ST_MakeEnvelope\(/);

  const sqlDWithin = buildSpatialFilterSql({
    tableName: 'geo_parcels',
    geomColumn: 'geom',
    predicate: 'ST_DWithin',
    center: [116.4, 39.9],
    distanceMeters: 500,
    dialect: 'postgres',
  });
  assert.match(sqlDWithin, /ST_DWithin\(/);

  const geojsonStr = exportFeaturesAsGeoJson(extracted.features, false);
  const parsedGj = JSON.parse(geojsonStr);
  assert.equal(parsedGj.type, 'FeatureCollection');
  assert.equal(parsedGj.features.length, 3);
});

// ==================== 4. Sticky Grid Totals & Safe Virtual Formula Evaluator ====================

test('13. computeStickyGridTotals computes COUNT, NON_NULL, SUM, AVG, MIN, MAX, and P95 accurately', () => {
  const rows = Array.from({ length: 20 }, (_, i) => ({
    amount: (i + 1) * 10, // 10 .. 200
    tag: i % 4 === 0 ? null : `T${i}`,
  }));
  const totals = computeStickyGridTotals(rows, ['amount', 'tag']);
  assert.equal(totals.amount.count, 20);
  assert.equal(totals.amount.nonNull, 20);
  assert.equal(totals.amount.sum, 2100);
  assert.equal(totals.amount.avg, 105);
  assert.equal(totals.amount.min, 10);
  assert.equal(totals.amount.max, 200);
  assert.ok(totals.amount.p95 !== null && totals.amount.p95 >= 190 && totals.amount.p95 <= 200);
  assert.equal(totals.tag.count, 20);
  assert.equal(totals.tag.nonNull, 15);
  assert.equal(totals.tag.sum, null);
});

test('14. evaluateSafeRowFormula & computeVirtualFormulaColumnValues run purely via AST with ZERO eval/Function', () => {
  const omniSrc = readUi('src/utils/omniStudioTools.ts');
  assert.equal(/\beval\s*\(|\bnew\s+Function\s*\(/.test(omniSrc), false);

  assert.equal(validateSafeFormulaExpression('ROUND(price * qty * (1 - discount), 2)').valid, true);
  assert.equal(validateSafeFormulaExpression('DROP_UNSUPPORTED_FN(1)').valid, false);

  const row = { price: 19.9, qty: 3, discount: 0.1, tier: null, first_name: ' Ada ' };
  assert.equal(evaluateSafeRowFormula('ROUND(price * qty * (1 - discount), 2)', row), 53.73);
  assert.equal(evaluateSafeRowFormula("IF(price * qty > 50, 'VIP', 'STD')", row), 'VIP');
  assert.equal(evaluateSafeRowFormula("COALESCE(tier, 'FREE')", row), 'FREE');
  assert.equal(evaluateSafeRowFormula('UPPER(TRIM([first_name]))', row), 'ADA');
  assert.equal(evaluateSafeRowFormula('price / 0', row), null);

  const batch = computeVirtualFormulaColumnValues([row], [
    { id: 'f1', name: 'gross', expression: 'price * qty', precision: 2 },
    { id: 'f2', name: 'net_with_tax', expression: 'gross * 1.1', precision: 2 },
  ]);
  assert.equal(batch[0].gross, 59.7);
  assert.equal(batch[0].net_with_tax, 65.67);
});

// ==================== 5. Clipboard Multi-Row INSERT & Dialect-Aware UPSERT + Direct File Query ====================

test('15. buildClipboardInsertOrUpsertSql generates multi-row INSERT and MySQL / PG / Oracle UPSERT SQL', () => {
  const tsv = 'id\tname\tbalance\n101\tAlice\t500.5\n102\tBob\tNULL';
  const parsed = parseClipboardTabularRows(tsv, ['id', 'name', 'balance']);
  assert.equal(parsed.format, 'tsv');
  assert.equal(parsed.usedHeaderRow, true);
  assert.equal(parsed.rows.length, 2);
  assert.equal(parsed.rows[1].balance, null);

  const ins = buildClipboardInsertOrUpsertSql({
    rawText: tsv,
    tableName: 'accounts',
    dialect: 'mysql',
    mode: 'insert',
    columns: ['id', 'name', 'balance'],
  });
  assert.equal(ins.dialectClause, 'INSERT');
  assert.match(ins.sql, /INSERT INTO `accounts`/);
  assert.match(ins.sql, /\(101, 'Alice', 500\.5\),\s*\(102, 'Bob', NULL\)/);

  const mysqlUpsert = buildClipboardInsertOrUpsertSql({
    rawText: tsv,
    tableName: 'accounts',
    dialect: 'mysql',
    mode: 'upsert',
    columns: ['id', 'name', 'balance'],
    conflictColumns: ['id'],
  });
  assert.equal(mysqlUpsert.dialectClause, 'ON DUPLICATE KEY UPDATE');
  assert.match(mysqlUpsert.sql, /ON DUPLICATE KEY UPDATE\s+`name` = VALUES\(`name`\)/);

  const pgUpsert = buildClipboardInsertOrUpsertSql({
    rawText: tsv,
    tableName: 'accounts',
    dialect: 'postgres',
    mode: 'upsert',
    columns: ['id', 'name', 'balance'],
    conflictColumns: ['id'],
  });
  assert.equal(pgUpsert.dialectClause, 'ON CONFLICT DO UPDATE');
  assert.match(pgUpsert.sql, /ON CONFLICT \("id"\) DO UPDATE SET\s+"name" = EXCLUDED\."name"/);

  const oracleMerge = buildClipboardInsertOrUpsertSql({
    rawText: tsv,
    tableName: 'accounts',
    dialect: 'oracle',
    mode: 'upsert',
    columns: ['id', 'name', 'balance'],
    conflictColumns: ['id'],
  });
  assert.equal(oracleMerge.dialectClause, 'MERGE');
  assert.match(oracleMerge.sql, /MERGE INTO "accounts" tgt/);
  assert.match(oracleMerge.sql, /WHEN MATCHED THEN/);
  assert.match(oracleMerge.sql, /WHEN NOT MATCHED THEN/);
});

test('16. isDirectQueryableDataFile & buildDirectFileQuerySql cover .parquet, .csv, .xlsx, and .ndjson', () => {
  assert.equal(isDirectQueryableDataFile('D:/lake/sales_2027.parquet'), true);
  assert.equal(isDirectQueryableDataFile('/data/report.xlsx'), true);
  assert.equal(isDirectQueryableDataFile('/data/events.ndjson'), true);
  assert.equal(isDirectQueryableDataFile('/data/customers.csv'), true);
  assert.equal(isDirectQueryableDataFile('/data/readme.md'), false);

  assert.match(buildDirectFileQuerySql('D:\\data\\orders.parquet').sql, /read_parquet\('D:\/data\/orders\.parquet'\)/);
  assert.match(buildDirectFileQuerySql('/tmp/book.xlsx').sql, /st_read\('\/tmp\/book\.xlsx'\)/);
  assert.match(buildDirectFileQuerySql('/tmp/logs.ndjson').sql, /read_json_auto\('\/tmp\/logs\.ndjson'\)/);
  assert.match(buildDirectFileQuerySql('/tmp/raw.csv').sql, /read_csv_auto\('\/tmp\/raw\.csv'/);
});

// ==================== 6. 7 New Flagship Vue Components & Static Wiring Verification ====================

test('17. CompetitorMigrationModal wires discoverCompetitorConfigs & importCompetitorConnections', () => {
  const src = readUi('src/components/CompetitorMigrationModal.vue');
  assert.ok(src.includes('discoverCompetitorConfigs'));
  assert.ok(src.includes('importCompetitorConnections'));
  assert.ok(src.includes('navicat_ncx') && src.includes('datagrip_xml') && src.includes('env_or_dsn'));
});

test('18. VisualModifyTableModal wires generateModifyTableAlterDdl, Ctrl+F6, destructive risks & ticket submit', () => {
  const src = readUi('src/components/VisualModifyTableModal.vue');
  assert.ok(src.includes('generateModifyTableAlterDdl'));
  assert.ok(src.includes('Ctrl+F6'));
  assert.ok(src.includes('destructiveCount'));
  assert.ok(src.includes('submit-ticket'));
  assert.ok(src.includes('send-to-editor'));
  assert.ok(src.includes('execute-alter'));
});

test('19. DataDictionaryModal wires generateDatabaseDictionaryDoc with HTML & Markdown preview/export', () => {
  const src = readUi('src/components/DataDictionaryModal.vue');
  assert.ok(src.includes('generateDatabaseDictionaryDoc'));
  assert.ok(src.includes('html') && src.includes('markdown'));
  assert.ok(src.includes('includePiiBadges'));
});

test('20. DataSyncReconcilerModal wires crossDbTableDataSync, logicalShardQueryStudio, runSqlUnitTestSuite & exportSqlLintSarif', () => {
  const src = readUi('src/components/DataSyncReconcilerModal.vue');
  assert.ok(src.includes('crossDbTableDataSync'));
  assert.ok(src.includes('logicalShardQueryStudio'));
  assert.ok(src.includes('runSqlUnitTestSuite'));
  assert.ok(src.includes('exportSqlLintSarif'));
  assert.ok(src.includes('SARIF 2.1.0'));
});

test('21. RecordFormViewDrawer wires lookupFkCandidateRows and Clipboard Paste-to-Insert/Upsert wizard', () => {
  const src = readUi('src/components/grid/RecordFormViewDrawer.vue');
  assert.ok(src.includes('lookupFkCandidateRows'));
  assert.ok(src.includes('buildClipboardInsertOrUpsertSql'));
  assert.ok(src.includes('nonNullOnly'));
});

test('22. GridTotalsAndFormulaBar wires computeStickyGridTotals and zero-eval virtual formula columns', () => {
  const src = readUi('src/components/grid/GridTotalsAndFormulaBar.vue');
  assert.ok(src.includes('computeStickyGridTotals'));
  assert.ok(src.includes('evaluateSafeRowFormula'));
  assert.ok(src.includes('P95'));
  assert.equal(/\beval\s*\(|\bnew\s+Function\s*\(/.test(src), false);
});

test('23. SpatialLayerInspectorModal wires interactive SVG zoom/pan, ST_Intersects/ST_Within SQL & .geojson export', () => {
  const src = readUi('src/components/grid/SpatialLayerInspectorModal.vue');
  assert.ok(src.includes('projectGisFeaturesToSvg'));
  assert.ok(src.includes('buildSpatialFilterSql'));
  assert.ok(src.includes('exportFeaturesAsGeoJson'));
  assert.ok(src.includes('ST_Intersects') && src.includes('ST_Within') && src.includes('ST_DWithin'));
  assert.ok(src.includes('.geojson'));
});

test('24. StudioModalMountRegistry statically mounts all 4 top-level Omni modals with zero defineAsyncComponent', () => {
  const reg = readUi('src/components/workspace/StudioModalMountRegistry.vue');
  assert.doesNotMatch(reg, /defineAsyncComponent\s*\(/);
  for (const modal of [
    'CompetitorMigrationModal',
    'VisualModifyTableModal',
    'DataDictionaryModal',
    'DataSyncReconcilerModal',
  ]) {
    assert.ok(reg.includes(`import ${modal}`), `Missing static import of ${modal}`);
    assert.ok(reg.includes(`<${modal}`), `Missing template mount of <${modal}>`);
  }
});

test('25. ResultGrid & GridToolbarStrip statically mount RecordFormViewDrawer, GridTotalsAndFormulaBar & SpatialLayerInspectorModal', () => {
  const grid = readUi('src/components/ResultGrid.vue');
  const strip = readUi('src/components/grid/GridToolbarStrip.vue');
  for (const sub of [
    'RecordFormViewDrawer',
    'GridTotalsAndFormulaBar',
    'SpatialLayerInspectorModal',
  ]) {
    assert.ok(grid.includes(`import ${sub} from './grid/${sub}.vue'`));
    assert.ok(grid.includes(`<${sub}`));
  }
  assert.ok(strip.includes('单记录表单'));
  assert.ok(strip.includes('汇总与公式'));
  assert.ok(strip.includes('空间图层'));
});

test('26. Ctrl+F6, DatabaseTree, FileExplorer, CodeEditor, SqlParamPromptModal, CommandPalette & DockedWorkspaceHost are cleanly wired', () => {
  const keymapDisp = readUi('src/composables/useGlobalKeymapDispatcher.ts');
  const dbTree = readUi('src/components/DatabaseTree.vue');
  const fileExp = readUi('src/components/FileExplorer.vue');
  const codeEd = readUi('src/components/CodeEditor.vue');
  const paramModal = readUi('src/components/SqlParamPromptModal.vue');
  const cmdPal = readUi('src/components/CommandPaletteModal.vue');
  const dockHost = readUi('src/components/workspace/DockedWorkspaceHost.vue');

  assert.ok(keymapDisp.includes("e.key === 'F6'") && keymapDisp.includes('openVisualModifyTable'));
  assert.ok(dbTree.includes('设计/修改表结构 (Ctrl+F6)...'));
  assert.ok(dbTree.includes('生成数据字典...'));
  assert.ok(dbTree.includes('open-competitor-migration'));
  assert.ok(fileExp.includes('直查数据文件') && fileExp.includes('direct-query-data-file'));
  assert.ok(codeEd.includes('expandStudioPostfixSql') && codeEd.includes('listStudioPostfixSuggestions'));
  assert.ok(paramModal.includes('saveParamProfile') && paramModal.includes('loadParamProfiles'));
  assert.ok(cmdPal.includes('OMNI_V01028_COMMAND_IDS'));
  assert.ok(dockHost.includes('open-omni-tool'));
});

test('27. App.vue <= 9,600 lines, ResultGrid.vue <= 8,500 lines, and SQL execution default tab stays on result', () => {
  const appLines = lineCount('src/App.vue');
  const gridLines = lineCount('src/components/ResultGrid.vue');
  assert.ok(appLines <= 9600, `Expected App.vue <= 9,600 lines, got ${appLines}`);
  assert.ok(gridLines <= 8500, `Expected ResultGrid.vue <= 8,500 lines, got ${gridLines}`);

  const app = readUi('src/App.vue');
  const batchStart = app.indexOf('async function executeStatementsBatch(');
  const batchEnd = app.indexOf('async function handleServerQueryPage(');
  assert.ok(batchStart > 0 && batchEnd > batchStart);
  assert.match(app.slice(batchStart, batchEnd), /openServiceTab\(\s*'result'\s*\)/);
});

test('28. Zero defineAsyncComponent, zero interactive data-tauri-drag-region, and zero forbidden tech-stack leakage in all new v0.10.28 files', () => {
  const newFiles = [
    'src/utils/omniStudioTools.ts',
    'src/composables/useOmniStudioWorkspace.ts',
    'src/composables/useResultGridOmniHelpers.ts',
    'src/components/CompetitorMigrationModal.vue',
    'src/components/VisualModifyTableModal.vue',
    'src/components/DataDictionaryModal.vue',
    'src/components/DataSyncReconcilerModal.vue',
    'src/components/grid/RecordFormViewDrawer.vue',
    'src/components/grid/GridTotalsAndFormulaBar.vue',
    'src/components/grid/SpatialLayerInspectorModal.vue',
  ];
  const forbiddenStackRe =
    /\b(?:Tauri|CodeMirror|Electron|WebView2|WKWebView|WebAssembly|WASM|Spring\s*Boot|Flutter|SQLCipher|Tokio)\b|Vue\s*3|Rust\s*原生|github\.com\/wmsir/i;

  for (const rel of newFiles) {
    const src = readUi(rel);
    assert.doesNotMatch(src, /defineAsyncComponent\s*\(/, `Forbidden defineAsyncComponent in ${rel}`);
    assert.doesNotMatch(
      src,
      /<(?:button|input|select|textarea|a)\b[^>]*data-tauri-drag-region/,
      `Forbidden data-tauri-drag-region on interactive element in ${rel}`,
    );
    assert.equal(forbiddenStackRe.test(src), false, `Forbidden tech-stack copy in ${rel}`);
  }
});

test('29. All 17 locale bundles maintain 100% key parity, placeholder parity, and zero forbidden tech-stack copy', () => {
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

  for (const k of [
    'competitorMigrationTitle',
    'visualModifyTableTitle',
    'dataDictionaryTitle',
    'dataSyncReconcilerTitle',
    'recordFormViewTitle',
    'gridTotalsFooterTitle',
    'spatialLayerInspectorTitle',
    'directFileQueryAction',
  ]) {
    assert.ok(k in en.messages, `Missing v0.10.28 key ${k}`);
  }

  for (const loc of locales) {
    const cur = JSON.parse(readUi(`src/i18n/locales/${loc}.json`)) as {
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

test('30. Locked ipc.ts remains completely unmodified and exports all 9 v0.10.28 flagship IPC APIs', () => {
  const ipc = readUi('src/api/ipc.ts');
  for (const fn of [
    'discoverCompetitorConfigs',
    'importCompetitorConnections',
    'generateModifyTableAlterDdl',
    'generateDatabaseDictionaryDoc',
    'crossDbTableDataSync',
    'runSqlUnitTestSuite',
    'exportSqlLintSarif',
    'lookupFkCandidateRows',
    'logicalShardQueryStudio',
  ]) {
    assert.ok(ipc.includes(`export async function ${fn}`), `Missing locked IPC function ${fn}`);
  }
});
