import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  cloneDraftSnapshot,
  createGridUndoStack,
  draftSnapshotsEqual,
  type GridDraftSnapshot,
} from '../src/utils/gridUndoStack.ts';
import {
  applyColumnOrder,
  bytesToBase64String,
  bytesToHexString,
  compareResultSets,
  computeDataBarMetric,
  computeNumericColumnBounds,
  computePivotSummary,
  computeRangeSelectionMetrics,
  decodeCellToBinaryDownload,
  detectColumnEditorSpec,
  formatLocalDateTime,
  formatResultCompareMarkdown,
  formatResultCompareTsv,
  fromDateTimeInputValue,
  isColumnOrderCustomized,
  moveColumnInOrder,
  parseEnumSetValues,
  parseGeoGeometry,
  pivotSummaryToTsv,
  toDateTimeInputValue,
} from '../src/utils/gridPivotTools.ts';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, '..');

function emptyDraft(): GridDraftSnapshot {
  return { modified: {}, deleted: [], inserted: [] };
}

test('GridUndoStack records multi-step cell/range/row edits, isolates tabs, and enforces 100-step cap', () => {
  const stack = createGridUndoStack(100);
  const d0 = emptyDraft();
  const d1: GridDraftSnapshot = {
    modified: { 0: { status: 'ACTIVE' } },
    deleted: [],
    inserted: [],
  };
  const d2: GridDraftSnapshot = {
    modified: { 0: { status: 'ACTIVE' }, 1: { status: 'ACTIVE', note: null } },
    deleted: [2],
    inserted: [{ id: 99, status: 'NEW' }],
  };

  // No-op mutation should not be recorded
  assert.equal(stack.record('tab-a', '无变化', d0, cloneDraftSnapshot(d0)), false);
  assert.equal(stack.canUndo('tab-a'), false);

  assert.equal(stack.record('tab-a', '单格编辑', d0, d1), true);
  assert.equal(stack.record('tab-a', '批量修改与增删行', d1, d2), true);
  assert.equal(stack.getStatus('tab-a').undoCount, 2);
  assert.equal(stack.getStatus('tab-a').lastUndoLabel, '批量修改与增删行');

  // Mutating original objects externally must not corrupt stored snapshots
  d2.deleted.push(999);
  d2.inserted[0].status = 'MUTATED';

  // Tab B is isolated
  assert.equal(stack.canUndo('tab-b'), false);

  // Undo step 2 -> back to d1
  const u1 = stack.undo('tab-a');
  assert.ok(u1);
  assert.equal(u1.label, '批量修改与增删行');
  assert.equal(draftSnapshotsEqual(u1.snapshot, d1), true);
  assert.equal(stack.canRedo('tab-a'), true);

  // Undo step 1 -> back to d0
  const u2 = stack.undo('tab-a');
  assert.ok(u2);
  assert.equal(draftSnapshotsEqual(u2.snapshot, d0), true);
  assert.equal(stack.canUndo('tab-a'), false);

  // Redo step 1 -> d1, redo step 2 -> clean d2 (without external mutation)
  const r1 = stack.redo('tab-a');
  assert.ok(r1 && draftSnapshotsEqual(r1.snapshot, d1));
  const r2 = stack.redo('tab-a');
  assert.ok(r2);
  assert.deepEqual(r2.snapshot.deleted, [2]);
  assert.equal(r2.snapshot.inserted[0].status, 'NEW');

  // Undo then record a new branch clears redo stack
  stack.undo('tab-a');
  assert.equal(stack.canRedo('tab-a'), true);
  stack.record('tab-a', '新分支', d1, { modified: { 0: { status: 'CLOSED' } }, deleted: [], inserted: [] });
  assert.equal(stack.canRedo('tab-a'), false);

  // Enforce 100-step cap
  const capped = createGridUndoStack(100);
  let prev = emptyDraft();
  for (let i = 1; i <= 125; i += 1) {
    const next: GridDraftSnapshot = { modified: { 0: { seq: i } }, deleted: [], inserted: [] };
    capped.record('tab-cap', `step-${i}`, prev, next);
    prev = next;
  }
  assert.equal(capped.getStatus('tab-cap').undoCount, 100);
  assert.equal(capped.getStatus('tab-cap').lastUndoLabel, 'step-125');

  // Prune removes closed tabs and preserves active ones
  capped.record('tab-keep', 'keep', emptyDraft(), { modified: { 0: { a: 1 } }, deleted: [], inserted: [] });
  capped.prune(['tab-keep']);
  assert.equal(capped.canUndo('tab-cap'), false);
  assert.equal(capped.canUndo('tab-keep'), true);
  capped.clear('tab-keep');
  assert.equal(capped.canUndo('tab-keep'), false);
});

test('Type-aware column editor parses DATE/DATETIME, ENUM/SET, BOOL/TINYINT(1), and BLOB binary formats', () => {
  assert.equal(detectColumnEditorSpec('DATE').kind, 'date');
  assert.equal(detectColumnEditorSpec('DATETIME(3)').kind, 'datetime');
  assert.equal(detectColumnEditorSpec('TIMESTAMP WITH TIME ZONE').kind, 'datetime');

  const dt = new Date(2026, 4, 15, 9, 5, 3);
  assert.equal(formatLocalDateTime(dt, true), '2026-05-15');
  assert.equal(formatLocalDateTime(dt, false), '2026-05-15 09:05:03');
  assert.equal(toDateTimeInputValue('2026-05-15 09:05:03', false), '2026-05-15T09:05:03');
  assert.equal(fromDateTimeInputValue('2026-05-15T09:05', false), '2026-05-15 09:05:00');
  assert.equal(fromDateTimeInputValue('2026-05-15', true), '2026-05-15');

  const enumSpec = detectColumnEditorSpec("ENUM('draft','it''s_live','a,b','archived')");
  assert.equal(enumSpec.kind, 'enum');
  assert.deepEqual(enumSpec.enumValues, ['draft', "it's_live", 'a,b', 'archived']);
  assert.deepEqual(parseEnumSetValues("SET('read','write','admin')"), ['read', 'write', 'admin']);
  assert.equal(detectColumnEditorSpec("SET('x','y')").kind, 'set');

  const boolSpec = detectColumnEditorSpec('BOOLEAN');
  assert.equal(boolSpec.kind, 'boolean');
  assert.equal(boolSpec.boolStyle, 'boolean');
  const tinyBool = detectColumnEditorSpec('TINYINT(1)');
  assert.equal(tinyBool.kind, 'boolean');
  assert.equal(tinyBool.boolStyle, 'numeric');

  assert.equal(detectColumnEditorSpec('LONGBLOB').kind, 'binary');
  assert.equal(detectColumnEditorSpec('bytea').kind, 'binary');

  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const hex = bytesToHexString(pngBytes, true);
  assert.equal(hex, '0x89504e470d0a1a0a');
  const b64 = bytesToBase64String(pngBytes);
  assert.equal(b64, 'iVBORw0KGgo=');

  const decodedHex = decodeCellToBinaryDownload(hex, true, 'avatar_blob');
  assert.equal(decodedHex.filename, 'avatar_blob.png');
  assert.equal(decodedHex.mime, 'image/png');
  assert.deepEqual(Array.from(decodedHex.bytes), Array.from(pngBytes));

  const decodedJson = decodeCellToBinaryDownload('{"ok":true}', false, 'payload');
  assert.equal(decodedJson.filename, 'payload.json');
  assert.ok(decodedJson.mime.includes('application/json'));
});

test('compareResultSets matches by primary key or row index and exports Markdown/TSV reports', () => {
  const left = {
    columns: ['id', 'name', 'amount', 'legacy_col'],
    rows: [
      { id: 1, name: 'Alice', amount: 100, legacy_col: 'L1' },
      { id: 2, name: 'Bob', amount: 200, legacy_col: 'L2' },
      { id: 3, name: 'Charlie', amount: 300, legacy_col: 'L3' },
    ],
  };
  const right = {
    columns: ['id', 'name', 'amount', 'extra_col'],
    rows: [
      { id: 2, name: 'Bob', amount: '200', extra_col: null },
      { id: 1, name: 'Alice', amount: 150, extra_col: 'E1' },
      { id: 4, name: 'Diana', amount: 400, extra_col: 'E4' },
    ],
  };

  // Key match (id) with loose compare
  const byKey = compareResultSets(left, right, { mode: 'key', keyColumns: ['id'], looseCompare: true });
  assert.equal(byKey.mode, 'key');
  assert.deepEqual(byKey.leftOnlyColumns, ['legacy_col']);
  assert.deepEqual(byKey.rightOnlyColumns, ['extra_col']);
  assert.equal(byKey.modifiedCount, 2); // id=1 (amount+legacy+extra), id=2 (legacy_col)
  assert.equal(byKey.leftOnlyCount, 1); // id=3
  assert.equal(byKey.rightOnlyCount, 1); // id=4

  // Same schema key match with strict vs loose compare
  const sLeft = { columns: ['id', 'amt'], rows: [{ id: 1, amt: 100 }, { id: 2, amt: 200 }] };
  const sRight = { columns: ['id', 'amt'], rows: [{ id: 2, amt: '200' }, { id: 1, amt: 100 }] };
  const looseRes = compareResultSets(sLeft, sRight, { mode: 'key', keyColumns: ['id'], looseCompare: true });
  assert.equal(looseRes.sameCount, 2);
  assert.equal(looseRes.modifiedCount, 0);

  const strictRes = compareResultSets(sLeft, sRight, { mode: 'key', keyColumns: ['id'], looseCompare: false });
  assert.equal(strictRes.sameCount, 1);
  assert.equal(strictRes.modifiedCount, 1);
  assert.deepEqual(strictRes.rows[1].diffColumns, ['amt']);

  // Index comparison
  const byIndex = compareResultSets(
    { columns: ['k', 'v'], rows: [{ k: 'a', v: 1 }] },
    { columns: ['k', 'v'], rows: [{ k: 'a', v: 2 }, { k: 'b', v: 3 }] },
    { mode: 'index' },
  );
  assert.equal(byIndex.modifiedCount, 1);
  assert.equal(byIndex.rightOnlyCount, 1);

  const md = formatResultCompareMarkdown(byIndex, '查询A', '查询B', true);
  assert.ok(md.includes('1 → 2'));
  assert.ok(md.includes('仅右侧'));
  const tsv = formatResultCompareTsv(byIndex, true);
  assert.ok(tsv.includes('1 -> 2'));
  assert.ok(tsv.includes('仅右侧\t#2'));
});

test('Column drag-to-reorder helpers preserve order, handle new/removed columns, and detect customization', () => {
  const base = ['id', 'name', 'status', 'amount'];
  assert.equal(isColumnOrderCustomized(base, []), false);

  const moved = moveColumnInOrder(base, 'amount', 'name', 'before');
  assert.deepEqual(moved, ['id', 'amount', 'name', 'status']);
  assert.equal(isColumnOrderCustomized(base, moved), true);

  const movedAfter = moveColumnInOrder(moved, 'id', 'status', 'after');
  assert.deepEqual(movedAfter, ['amount', 'name', 'status', 'id']);

  // Schema evolves (dropped 'status', added 'created_at')
  const applied = applyColumnOrder(['id', 'name', 'amount', 'created_at'], movedAfter);
  assert.deepEqual(applied, ['amount', 'name', 'id', 'created_at']);
});

test('Pivot summary computes COUNT/SUM/AVG/MIN/MAX/DISTINCT with TSV export and heatmap data bars', () => {
  const rows = [
    { dept: '研发', member: 'A', score: 80, code: '01' },
    { dept: '研发', member: 'B', score: 100, code: '02' },
    { dept: '研发', member: 'A', score: 60, code: '03' },
    { dept: '市场', member: 'C', score: 90, code: '04' },
    { dept: null, member: 'D', score: -20, code: '05' },
  ];

  const sumPivot = computePivotSummary(rows, 'dept', 'score', 'SUM');
  assert.equal(sumPivot.groupCount, 3);
  assert.equal(sumPivot.grandTotalMetric, 310);
  assert.equal(sumPivot.rows[0].key, '研发');
  assert.equal(sumPivot.rows[0].metricValue, 240);
  assert.equal(sumPivot.rows[0].rowCount, 3);

  const avgPivot = computePivotSummary(rows, 'dept', 'score', 'AVG');
  const rdAvg = avgPivot.rows.find((r) => r.key === '研发');
  assert.equal(rdAvg?.metricValue, 80);

  const distinctPivot = computePivotSummary(rows, 'dept', 'member', 'DISTINCT');
  const rdDistinct = distinctPivot.rows.find((r) => r.key === '研发');
  assert.equal(rdDistinct?.metricValue, 2);

  const minPivot = computePivotSummary(rows, 'dept', 'score', 'MIN');
  assert.equal(minPivot.grandTotalMetric, -20);
  const maxPivot = computePivotSummary(rows, 'dept', 'score', 'MAX');
  assert.equal(maxPivot.grandTotalMetric, 100);

  const tsv = pivotSummaryToTsv(sumPivot);
  assert.ok(tsv.includes('dept\t行数\tSUM(score)\t占比(%)'));
  assert.ok(tsv.includes('总计\t5\t310\t100%'));

  // Heatmap data bars detect numeric 'score' and skip leading-zero business code 'code'
  const bounds = computeNumericColumnBounds(['dept', 'score', 'code'], rows);
  assert.equal(bounds.dept.isNumeric, false);
  assert.equal(bounds.code.isNumeric, false);
  assert.equal(bounds.score.isNumeric, true);
  assert.equal(bounds.score.min, -20);
  assert.equal(bounds.score.max, 100);

  const posBar = computeDataBarMetric(100, bounds.score);
  assert.ok(posBar && posBar.widthPct === 100 && !posBar.isNegative);
  const negBar = computeDataBarMetric(-20, bounds.score);
  assert.ok(negBar && negBar.widthPct === 20 && negBar.isNegative);
});

test('Offline GIS parser parses WKT/EWKT & GeoJSON geometries with accurate bbox and centroid', () => {
  const pt = parseGeoGeometry('SRID=4326;POINT (116.3974 39.9093)');
  assert.ok(pt);
  assert.equal(pt.format, 'WKT');
  assert.equal(pt.geometryType, 'POINT');
  assert.equal(pt.srid, 4326);
  assert.deepEqual(pt.centroid, [116.3974, 39.9093]);

  const line = parseGeoGeometry('LINESTRING (0 0, 10 10, 20 0)');
  assert.ok(line && line.lines.length === 1 && line.vertexCount === 3);
  assert.deepEqual(line.bbox, { minX: 0, minY: 0, maxX: 20, maxY: 10 });

  const poly = parseGeoGeometry('POLYGON ((0 0, 10 0, 10 10, 0 10, 0 0), (2 2, 4 2, 4 4, 2 4, 2 2))');
  assert.ok(poly && poly.polygons.length === 1 && poly.polygons[0].length === 2);
  assert.deepEqual(poly.centroid, [5, 5]);

  const mpt = parseGeoGeometry('MULTIPOINT ((1 2), (3 4))');
  assert.ok(mpt && mpt.points.length === 2);
  const mptFlat = parseGeoGeometry('MULTIPOINT (1 2, 3 4)');
  assert.ok(mptFlat && mptFlat.points.length === 2);

  const mline = parseGeoGeometry('MULTILINESTRING ((0 0, 1 1), (2 2, 3 3))');
  assert.ok(mline && mline.lines.length === 2);

  const mpoly = parseGeoGeometry('MULTIPOLYGON (((0 0, 2 0, 2 2, 0 2, 0 0)), ((10 10, 12 10, 12 12, 10 12, 10 10)))');
  assert.ok(mpoly && mpoly.polygons.length === 2);

  const geoJsonFc = parseGeoGeometry(
    JSON.stringify({
      type: 'FeatureCollection',
      features: [
        { type: 'Feature', geometry: { type: 'Point', coordinates: [121.47, 31.23] } },
        {
          type: 'Feature',
          geometry: {
            type: 'Polygon',
            coordinates: [
              [
                [121.4, 31.2],
                [121.5, 31.2],
                [121.5, 31.3],
                [121.4, 31.3],
                [121.4, 31.2],
              ],
            ],
          },
        },
      ],
    }),
  );
  assert.ok(geoJsonFc);
  assert.equal(geoJsonFc.format, 'GeoJSON');
  assert.equal(geoJsonFc.geometryType, 'FeatureCollection');
  assert.equal(geoJsonFc.points.length, 1);
  assert.equal(geoJsonFc.polygons.length, 1);

  assert.equal(parseGeoGeometry('{"hello":"world"}'), null);
  assert.equal(parseGeoGeometry('not a geometry'), null);
});

test('computeRangeSelectionMetrics calculates nonNull, distinct, sum, avg, median (odd/even), min, max', () => {
  const cols = ['a', 'b'];
  const rows = [
    { row: { a: 10, b: 'x' } },
    { row: { a: 40, b: 'x' } },
    { row: { a: null, b: 'y' } },
    { row: { a: 20, b: null } },
  ];

  // Odd numeric count: [10, 20, 40] -> median = 20
  const odd = computeRangeSelectionMetrics(rows, cols, { r1: 0, r2: 3, c1: 0, c2: 1 });
  assert.equal(odd.totalCells, 8);
  assert.equal(odd.nonNullCount, 6);
  assert.equal(odd.distinctCount, 5); // 10, 40, 20, 'x', 'y'
  assert.equal(odd.numCount, 3);
  assert.equal(odd.sum, 70);
  assert.equal(odd.median, 20);
  assert.equal(odd.min, 10);
  assert.equal(odd.max, 40);

  // Even numeric count: [10, 20, 30, 40] -> median = 25
  const evenRows = [
    { row: { a: 40 } },
    { row: { a: 10 } },
    { row: { a: '30' } },
    { row: { a: 20 } },
  ];
  const even = computeRangeSelectionMetrics(evenRows, ['a'], { r1: 0, r2: 3, c1: 0, c2: 0 });
  assert.equal(even.numCount, 4);
  assert.equal(even.median, 25);
  assert.equal(even.avg, 25);
});

test('Pro grid components wire undo/redo, type-aware editors, FK lookup, compare modal, reorder, pivot, data bars, and offline GIS', () => {
  const gridSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultGrid.vue'), 'utf8');
  const drawerSrc = fs.readFileSync(path.join(uiRoot, 'src/components/CellPreviewDrawer.vue'), 'utf8');
  const compareSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultCompareModal.vue'), 'utf8');
  const geoSrc = fs.readFileSync(path.join(uiRoot, 'src/components/GeoPreviewSvg.vue'), 'utf8');

  // ResultGrid wiring
  assert.ok(gridSrc.includes('createGridUndoStack'));
  assert.ok(gridSrc.includes('performGridUndo'));
  assert.ok(gridSrc.includes('performGridRedo'));
  assert.ok(gridSrc.includes('当前时间 NOW()'));
  assert.ok(gridSrc.includes('今日零点'));
  assert.ok(gridSrc.includes('拉取关联表可选值'));
  assert.ok(gridSrc.includes('从本地文件写入...'));
  assert.ok(gridSrc.includes('ResultCompareModal'));
  assert.ok(gridSrc.includes('col-drag-handle'));
  assert.ok(gridSrc.includes('恢复默认列序'));
  assert.ok(gridSrc.includes('透视汇总'));
  assert.ok(gridSrc.includes('cell-databar-fill'));
  assert.ok(gridSrc.includes('MEDIAN:'));

  // CellPreviewDrawer & GeoPreviewSvg wiring
  assert.ok(drawerSrc.includes('GeoPreviewSvg'));
  assert.ok(drawerSrc.includes('空间地图'));
  assert.ok(drawerSrc.includes('另存为文件'));
  assert.ok(geoSrc.includes('geo-graticule'));
  assert.ok(geoSrc.includes('质心坐标'));

  // ResultCompareModal wiring
  assert.ok(compareSrc.includes('结果集并排对比'));
  assert.ok(compareSrc.includes('仅看差异行'));
  assert.ok(compareSrc.includes('导出 Markdown'));
  assert.ok(compareSrc.includes('导出 TSV'));

  // Ensure new components never leak implementation stack names in user copy
  const forbidden = /\b(?:Tauri|TanStack|CodeMirror|Electron|WebView2|WebAssembly|SQLCipher)\b|Vue\s*3|Rust\s*原生/i;
  assert.equal(forbidden.test(compareSrc), false);
  assert.equal(forbidden.test(geoSrc), false);
  assert.equal(forbidden.test(drawerSrc), false);
});
