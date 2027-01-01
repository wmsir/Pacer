import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  buildNotebookPipelineSpecs,
  buildNotebookSvgChart,
  createDefaultSqlNotebook,
  exportNotebookToStandaloneHtml,
  extractNotebookCellReferences,
  parsePacerNotebook,
  renderSimpleMarkdownToSafeHtml,
  serializePacerNotebook,
} from '../src/utils/sqlNotebookTools.ts';
import {
  decodeJwtInstant,
  decodeMessagePackInstant,
  decodeProtobufWireInstant,
  detectCompressionMagic,
  inspectEncodedPayloadInstant,
  parseProtoFieldMap,
} from '../src/utils/binaryPayloadTools.ts';
import {
  buildGitCommitDagLayout,
  parseUnifiedDiffSideBySide,
} from '../src/utils/gitDagTools.ts';
import {
  computePinnedResultDiff,
  createPinnedResultSnapshot,
  formatPinnedDiffAsMarkdown,
  freezeInactiveResultTabPool,
} from '../src/utils/pinnedResultDiffTools.ts';

const UI_ROOT = path.resolve(import.meta.dirname, '..');

function readUi(rel: string): string {
  return fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
}

// ==================== 1. SQL Notebook Tools ====================

test('01. extractNotebookCellReferences detects $cell_1 placeholders and upstream alias table refs', () => {
  const refs = extractNotebookCellReferences(
    'SELECT a.region, b.cnt FROM $cell_1 a JOIN summary_cell b ON a.id = b.id LEFT JOIN cell_2 c ON c.id = a.id',
    ['cell_1', 'summary_cell'],
  );
  assert.deepEqual(refs.sort(), ['cell_1', 'cell_2', 'summary_cell']);
});

test('02. buildNotebookPipelineSpecs skips markdown cells and auto-enables analytical chain on $cell refs', () => {
  const doc = createDefaultSqlNotebook('prof-a', 'analytics');
  const specs = buildNotebookPipelineSpecs(doc.cells, 'prof-a', 'analytics');
  assert.equal(specs.length, 2);
  assert.equal(specs[0].alias, 'cell_1');
  assert.equal(specs[0].useAnalyticalChain, false);
  assert.equal(specs[1].alias, 'cell_2');
  assert.equal(specs[1].useAnalyticalChain, true);
});

test('03. buildNotebookSvgChart generates valid inline SVG for bar, line, and pie charts', () => {
  const cols = ['region', 'amount'];
  const rows = [
    { region: '华东', amount: 1200 },
    { region: '华南', amount: 900 },
    { region: '华北', amount: 1500 },
  ];

  const bar = buildNotebookSvgChart(cols, rows, { type: 'bar', labelColumn: 'region', valueColumn: 'amount', title: '柱状' });
  assert.equal(bar.hasData, true);
  assert.equal(bar.pointCount, 3);
  assert.ok(bar.svg.includes('<svg') && bar.svg.includes('<rect'));

  const line = buildNotebookSvgChart(cols, rows, { type: 'line', labelColumn: 'region', valueColumn: 'amount', title: '折线' });
  assert.equal(line.hasData, true);
  assert.ok(line.svg.includes('<path') && line.svg.includes('<circle'));

  const pie = buildNotebookSvgChart(cols, rows, { type: 'pie', labelColumn: 'region', valueColumn: 'amount', title: '饼图' });
  assert.equal(pie.hasData, true);
  assert.ok(pie.svg.includes('<path') && pie.svg.includes('华东'));
});

test('04. serializePacerNotebook & parsePacerNotebook round-trip cells, charts, and pinned snapshots', () => {
  const doc = createDefaultSqlNotebook('p1', 'db1');
  doc.cells[1].pinnedSnapshot = {
    capturedAt: '12:00:00',
    columns: ['region', 'amount'],
    rows: [{ region: '华东', amount: 500 }],
    rowCount: 1,
    durationMs: 12,
    engineUsed: 'mysql',
  };
  const json = serializePacerNotebook(doc);
  const restored = parsePacerNotebook(json);
  assert.equal(restored.schemaVersion, 'pacer-notebook/v1');
  assert.equal(restored.cells.length, 3);
  assert.equal(restored.cells[1].pinnedSnapshot?.rowCount, 1);
  assert.equal(restored.cells[1].chart.type, 'bar');
});

test('05. renderSimpleMarkdownToSafeHtml escapes raw script tags and renders headings/lists', () => {
  const html = renderSimpleMarkdownToSafeHtml('## Title\n- **ok** <script>alert(1)</script>\n`SELECT 1`');
  assert.ok(html.includes('<h2>Title</h2>'));
  assert.ok(html.includes('<strong>ok</strong>'));
  assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;'));
  assert.equal(html.includes('<script>'), false);
});

test('06. exportNotebookToStandaloneHtml embeds escaped title, SQL, SVG chart, and table data', () => {
  const doc = createDefaultSqlNotebook('p1', 'db1');
  const html = exportNotebookToStandaloneHtml(doc, {
    [doc.cells[1].id]: {
      cellId: doc.cells[1].id,
      alias: 'cell_1',
      columns: ['region', 'amount'],
      rows: [{ region: '华东', amount: 888 }],
      rowCount: 1,
      durationMs: 9,
      engineUsed: 'sqlite',
      error: null,
    },
  });
  assert.ok(html.startsWith('<!DOCTYPE html>'));
  assert.ok(html.includes('<svg'));
  assert.ok(html.includes('888'));
  assert.ok(html.includes('$cell_1'));
});

// ==================== 2. Binary / Compressed / Serialized Payload Auto-Inspector ====================

function b64url(obj: unknown): string {
  return Buffer.from(JSON.stringify(obj), 'utf8')
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
}

test('07. decodeJwtInstant decodes header/payload and computes active vs expired status accurately', () => {
  const activeToken = `${b64url({ alg: 'HS256', typ: 'JWT' })}.${b64url({ sub: 'u_1001', role: 'dba', exp: 2000000000 })}.sig_abc`;
  const active = decodeJwtInstant(activeToken, 1999990000);
  assert.ok(active);
  assert.equal(active.algorithm, 'HS256');
  assert.equal(active.expired, false);
  assert.equal(active.payload.sub, 'u_1001');

  const expired = decodeJwtInstant(activeToken, 2000005000);
  assert.ok(expired);
  assert.equal(expired.expired, true);
  assert.ok(expired.expirySummary.includes('已过期'));
});

test('08. detectCompressionMagic identifies Gzip, Zlib, Zstd, and Snappy frame headers', () => {
  assert.equal(detectCompressionMagic(new Uint8Array([0x1f, 0x8b, 0x08, 0x00]))?.codec, 'gzip');
  assert.equal(detectCompressionMagic(new Uint8Array([0x78, 0x9c, 0x01, 0x02]))?.codec, 'zlib');
  assert.equal(detectCompressionMagic(new Uint8Array([0x28, 0xb5, 0x2f, 0xfd, 0x00]))?.codec, 'zstd');
  assert.equal(
    detectCompressionMagic(
      new Uint8Array([0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59]),
    )?.codec,
    'snappy',
  );
  assert.equal(detectCompressionMagic(new Uint8Array([0x41, 0x42, 0x43])), null);
});

test('09. decodeMessagePackInstant decodes MessagePack fixmap with string, int, bool, and array', () => {
  // { "id": 42, "ok": true, "tags": [1, 2] }
  // 0x83 (fixmap 3), 0xa2 'i' 'd', 0x2a (42), 0xa2 'o' 'k', 0xc3 (true), 0xa4 't' 'a' 'g' 's', 0x92 (fixarray 2), 0x01, 0x02
  const mpBytes = new Uint8Array([
    0x83,
    0xa2, 0x69, 0x64, 0x2a,
    0xa2, 0x6f, 0x6b, 0xc3,
    0xa4, 0x74, 0x61, 0x67, 0x73, 0x92, 0x01, 0x02,
  ]);
  const res = decodeMessagePackInstant(mpBytes);
  assert.equal(res.ok, true);
  assert.deepEqual(res.value, { id: 42, ok: true, tags: [1, 2] });
});

test('10. parseProtoFieldMap parses JSON, key=value lines, and .proto declarations', () => {
  const fromJson = parseProtoFieldMap('{"1":"user_id","2":"email"}');
  assert.deepEqual(fromJson, { '1': 'user_id', '2': 'email' });

  const fromProto = parseProtoFieldMap(`
    // Order message
    int64 order_id = 1;
    optional string status = 2;
    3 = total_amount
  `);
  assert.deepEqual(fromProto, { '1': 'order_id', '2': 'status', '3': 'total_amount' });
});

test('11. decodeProtobufWireInstant decodes varint + length-delimited UTF-8 with custom field map', () => {
  // field 1 (varint = 150 -> 0x08 0x96 0x01), field 2 (string "alice" -> 0x12 0x05 'a' 'l' 'i' 'c' 'e')
  const pbBytes = new Uint8Array([0x08, 0x96, 0x01, 0x12, 0x05, 0x61, 0x6c, 0x69, 0x63, 0x65]);
  const decoded = decodeProtobufWireInstant(pbBytes, { '1': 'user_id', '2': 'username' });
  assert.equal(decoded.ok, true);
  assert.equal(decoded.fields.length, 2);
  assert.deepEqual(decoded.namedObject, { user_id: 150, username: 'alice' });
});

test('12. inspectEncodedPayloadInstant auto-chains Base64->JSON, Hex->MessagePack, and Hex->Protobuf', () => {
  const b64Json = Buffer.from(JSON.stringify({ service: 'pacer', ok: true }), 'utf8').toString('base64');
  const r1 = inspectEncodedPayloadInstant(b64Json);
  assert.deepEqual(r1.detectedChain, ['base64', 'json']);
  assert.ok(r1.copyableJson?.includes('"service": "pacer"'));

  const pbHex = '0x0896011205616c696365';
  const r2 = inspectEncodedPayloadInstant(pbHex, { '1': 'uid', '2': 'name' });
  assert.deepEqual(r2.detectedChain, ['hex', 'protobuf']);
  assert.ok(r2.copyableJson?.includes('"uid": 150'));
  assert.ok(r2.copyableJson?.includes('"name": "alice"'));

  const zstdHex = '0x28b52ffd04581100';
  const r3 = inspectEncodedPayloadInstant(zstdHex);
  assert.equal(r3.compression?.codec, 'zstd');
});

// ==================== 3. Pinned Result Diff & Inactive Tab Memory Freeze ====================

test('13. createPinnedResultSnapshot creates deeply frozen immutable snapshots unaffected by later mutations', () => {
  const mutableRows = [{ id: 1, status: 'NEW' }];
  const snap = createPinnedResultSnapshot({
    label: 'orders基线',
    sourceTabId: 'tab-1',
    sourceTable: 'orders',
    columns: ['id', 'status'],
    rows: mutableRows,
    primaryKeys: ['id'],
  });
  mutableRows[0].status = 'PAID';
  assert.equal(snap.rows[0].status, 'NEW');
  assert.equal(Object.isFrozen(snap.rows), true);
  assert.equal(Object.isFrozen(snap.rows[0]), true);
});

test('14. computePinnedResultDiff aligns rows by PK and identifies added, removed, modified cells & schema changes', () => {
  const snap = createPinnedResultSnapshot({
    label: 'v1',
    sourceTabId: 't1',
    sourceTable: 'orders',
    columns: ['id', 'status', 'amount'],
    rows: [
      { id: 1, status: 'NEW', amount: 100 },
      { id: 2, status: 'PAID', amount: 200 },
      { id: 3, status: 'CANCEL', amount: 50 },
    ],
    primaryKeys: ['id'],
  });

  const currentRows = [
    { id: 1, status: 'PAID', amount: 120, note: 'vip' },
    { id: 2, status: 'PAID', amount: 200, note: null },
    { id: 4, status: 'NEW', amount: 300, note: 'fresh' },
  ];

  const diff = computePinnedResultDiff(snap, ['id', 'status', 'amount', 'note'], currentRows);
  assert.equal(diff.keyStrategy, 'primary_key');
  assert.deepEqual(diff.addedColumns, ['note']);
  assert.equal(diff.addedRows.length, 1);
  assert.equal(diff.removedRows.length, 1);
  assert.equal(diff.modifiedRows.length, 2); // id=1 changed status/amount/note; id=2 gained note=null vs undefined
  assert.ok(diff.changedCellCount >= 3);

  const md = formatPinnedDiffAsMarkdown(diff);
  assert.ok(md.includes('结果快照差异报告'));
  assert.ok(md.includes('NEW'));
  assert.ok(md.includes('PAID'));
});

test('15. computePinnedResultDiff supports positional row-index alignment when no PK exists', () => {
  const snap = createPinnedResultSnapshot({
    label: 'agg',
    sourceTabId: 't2',
    sourceTable: null,
    columns: ['k', 'v'],
    rows: [{ k: 'a', v: 1 }, { k: 'b', v: 2 }],
  });
  const diff = computePinnedResultDiff(snap, ['k', 'v'], [{ k: 'a', v: 1 }, { k: 'b', v: 9 }]);
  assert.equal(diff.keyStrategy, 'row_index');
  assert.equal(diff.unchangedCount, 1);
  assert.equal(diff.modifiedRows.length, 1);
  assert.equal(diff.modifiedRows[0].changes[0].after, 9);
});

test('16. freezeInactiveResultTabPool freezes inactive tabs, sheds excess unpinned cold rows, and protects active/pinned tabs', () => {
  const makeRows = (n: number) => Array.from({ length: n }, (_, i) => ({ id: i + 1 }));
  const tabs = [
    { id: 'active', pinned: false, rows: makeRows(500) },
    { id: 'cold-small', pinned: false, rows: makeRows(20) },
    { id: 'cold-huge', pinned: false, rows: makeRows(250) },
    { id: 'cold-pinned', pinned: true, rows: makeRows(250) },
  ];

  const out = freezeInactiveResultTabPool(tabs, 'active', 100);
  assert.equal(Object.isFrozen(tabs[0].rows), false, 'active tab must remain mutable');
  assert.equal(Object.isFrozen(tabs[1].rows), true, 'cold-small must be frozen');
  assert.equal(tabs[2].rows.length, 100, 'unpinned cold-huge must shed offscreen tail rows');
  assert.equal(Object.isFrozen(tabs[2].rows), true);
  assert.equal(tabs[3].rows.length, 250, 'pinned tab must keep full rows even when frozen');
  assert.equal(Object.isFrozen(tabs[3].rows), true);
  assert.equal(out.totalRowsShed, 150);
  assert.deepEqual(out.shedTabIds, ['cold-huge']);
});

// ==================== 4. Git DAG & Side-by-Side Diff Helpers ====================

test('17. buildGitCommitDagLayout assigns multi-lane coordinates and curved merge edges', () => {
  const layout = buildGitCommitDagLayout([
    { hash: 'c4', shortHash: 'c4', parents: ['c3', 'c2'], author: 'alice', date: '2026-04-10', subject: 'merge feat', refs: ['HEAD -> main'] },
    { hash: 'c3', shortHash: 'c3', parents: ['c1'], author: 'bob', date: '2026-04-09', subject: 'main fix', refs: [] },
    { hash: 'c2', shortHash: 'c2', parents: ['c1'], author: 'alice', date: '2026-04-09', subject: 'feat sql', refs: ['feat/nb'] },
    { hash: 'c1', shortHash: 'c1', parents: [], author: 'alice', date: '2026-04-08', subject: 'init', refs: [] },
  ]);
  assert.equal(layout.nodes.length, 4);
  assert.ok(layout.laneCount >= 2, 'merge commit must expand to >= 2 lanes');
  const mergeEdge = layout.edges.find((e) => e.isMergeEdge);
  assert.ok(mergeEdge, 'merge edge must be flagged');
  assert.ok(mergeEdge.pathD.includes('C '), 'cross-lane merge edge uses cubic bezier curve');
});

test('18. parseUnifiedDiffSideBySide aligns hunks, modifications, additions, deletions, and context rows', () => {
  const diff = [
    'diff --git a/q.sql b/q.sql',
    '@@ -1,3 +1,4 @@',
    ' SELECT id,',
    '-  old_col',
    '+  new_col,',
    '+  extra_col',
    ' FROM orders;',
  ].join('\n');
  const rows = parseUnifiedDiffSideBySide(diff);
  assert.equal(rows[0].kind, 'hunk');
  assert.equal(rows[1].kind, 'hunk');
  assert.equal(rows[2].kind, 'ctx');
  assert.equal(rows[3].kind, 'mod');
  assert.equal(rows[3].leftText, '  old_col');
  assert.equal(rows[3].rightText, '  new_col,');
  assert.equal(rows[4].kind, 'add');
  assert.equal(rows[4].rightText, '  extra_col');
  assert.equal(rows[5].kind, 'ctx');
});

// ==================== 5. Component Wiring, Static Import Hygiene & 17-Locale Parity ====================

test('19. SqlNotebookModal.vue wires notebookExecutePipeline, SVG charts, snapshots, .pacer-nb.json & HTML export', () => {
  const src = readUi('src/components/SqlNotebookModal.vue');
  assert.ok(src.includes('notebookExecutePipeline'));
  assert.ok(src.includes('buildNotebookSvgChart'));
  assert.ok(src.includes('serializePacerNotebook'));
  assert.ok(src.includes('parsePacerNotebook'));
  assert.ok(src.includes('exportNotebookToStandaloneHtml'));
  assert.ok(src.includes('.pacer-nb.json'));
});

test('20. WorkspaceGitModal.vue wires workspaceGitExec for status/branches/checkout/log_graph/blame/diff/stage/commit/pull/push', () => {
  const src = readUi('src/components/WorkspaceGitModal.vue');
  assert.ok(src.includes('workspaceGitExec'));
  assert.ok(src.includes('buildGitCommitDagLayout'));
  assert.ok(src.includes('parseUnifiedDiffSideBySide'));
  for (const act of ['status', 'branches', 'checkout', 'log_graph', 'blame', 'diff', 'stage', 'unstage', 'commit', 'pull', 'push']) {
    assert.ok(src.includes(`'${act}'`), `WorkspaceGitModal must wire git action ${act}`);
  }
});

test('21. MppLakeStreamModal.vue wires all 5 mppLakeStreamInspect modes across its 4 studio tabs', () => {
  const src = readUi('src/components/MppLakeStreamModal.vue');
  assert.ok(src.includes('mppLakeStreamInspect'));
  for (const mode of [
    'doris_starrocks_ops',
    'cloud_warehouse_sql',
    'elasticsearch_deep',
    'kafka_topic_browse',
    'timeseries_downsample',
  ]) {
    assert.ok(src.includes(`'${mode}'`), `MppLakeStreamModal must wire mode ${mode}`);
  }
  assert.ok(src.includes('Snowflake') && src.includes('Databricks') && src.includes('BigQuery') && src.includes('Trino'));
  assert.ok(src.includes('mappingFields') && src.includes('TDengine') && src.includes('InfluxDB'));
});

test('22. ResultGrid.vue statically mounts RelatedRowsMasterDetailPane & PinnedResultDiffModal with F4 and Pin Snapshot', () => {
  const grid = readUi('src/components/ResultGrid.vue');
  const pane = readUi('src/components/grid/RelatedRowsMasterDetailPane.vue');
  const diffModal = readUi('src/components/grid/PinnedResultDiffModal.vue');

  assert.ok(grid.includes("import RelatedRowsMasterDetailPane from './grid/RelatedRowsMasterDetailPane.vue'"));
  assert.ok(grid.includes("import PinnedResultDiffModal from './grid/PinnedResultDiffModal.vue'"));
  assert.ok(grid.includes('<RelatedRowsMasterDetailPane'));
  assert.ok(grid.includes('<PinnedResultDiffModal'));
  assert.ok(grid.includes('pinCurrentResultSnapshot'));
  assert.ok(grid.includes('钉住结果'));
  assert.ok(pane.includes('relatedRowsDrillDown'));
  assert.ok(diffModal.includes('computePinnedResultDiff'));
});

test('23. CellPreviewDrawer.vue & RedisWorkspace.vue wire decodeBinaryPayload & instant JWT/Protobuf/MessagePack inspector', () => {
  const drawer = readUi('src/components/CellPreviewDrawer.vue');
  const redis = readUi('src/components/RedisWorkspace.vue');
  assert.ok(drawer.includes('decodeBinaryPayload'));
  assert.ok(drawer.includes('inspectEncodedPayloadInstant'));
  assert.ok(drawer.includes('parseProtoFieldMap'));
  assert.ok(redis.includes('decodeBinaryPayload'));
  assert.ok(redis.includes('inspectEncodedPayloadInstant'));
  assert.ok(redis.includes('parseProtoFieldMap'));
});

test('24. RoutineDesignerProfilerModal.vue wires PL Step Debugger tab with routineDebugStepRun, breakpoints, Call Stack & Watch', () => {
  const src = readUi('src/components/RoutineDesignerProfilerModal.vue');
  assert.ok(src.includes('routineDebugStepRun'));
  assert.ok(src.includes('断点单步调试'));
  assert.ok(src.includes('Step Over'));
  assert.ok(src.includes('Step Into'));
  assert.ok(src.includes('Continue'));
  assert.ok(src.includes('dryRunRollback'));
  assert.ok(src.includes('Call Stack'));
  assert.ok(src.includes('Live Variable Watch'));
});

test('25. BackupRestoreModal.vue & AutomationTasksModal.vue wire parallelChunkedBackup, selectiveTableRestore & automationCatchUpMissedRuns', () => {
  const br = readUi('src/components/BackupRestoreModal.vue');
  const auto = readUi('src/components/AutomationTasksModal.vue');
  assert.ok(br.includes('parallelChunkedBackup'));
  assert.ok(br.includes('selectiveTableRestore'));
  assert.ok(br.includes('.pacer-bk'));
  assert.ok(br.includes('presignedUploadUrl'));
  assert.ok(auto.includes('automationCatchUpMissedRuns'));
  assert.ok(auto.includes('托盘静默常驻'));
});

test('26. App.vue uses 100% static synchronous imports for all modals and wires inactive tab memory freezing', () => {
  const app = readUi('src/App.vue');
  const grid = readUi('src/components/ResultGrid.vue');

  assert.equal(/defineAsyncComponent\s*\(/.test(app), false, 'App.vue must NEVER use defineAsyncComponent');
  assert.equal(/defineAsyncComponent\s*\(/.test(grid), false, 'ResultGrid.vue must NEVER use defineAsyncComponent');

  assert.ok(app.includes("import SqlNotebookModal from './components/SqlNotebookModal.vue'"));
  assert.ok(app.includes("import WorkspaceGitModal from './components/WorkspaceGitModal.vue'"));
  assert.ok(app.includes("import MppLakeStreamModal"));
  assert.ok(app.includes('<SqlNotebookModal'));
  assert.ok(app.includes('<WorkspaceGitModal'));
  assert.ok(app.includes('<MppLakeStreamModal'));
  assert.ok(app.includes('useUltimateParityWorkspace'));
  assert.ok(app.includes('freezeInactiveResultTabs'));
});

test('27. Zero forbidden tech-stack copy & zero interactive data-tauri-drag-region across all v0.10.26 files', () => {
  const targets = [
    'src/utils/sqlNotebookTools.ts',
    'src/utils/binaryPayloadTools.ts',
    'src/utils/gitDagTools.ts',
    'src/utils/pinnedResultDiffTools.ts',
    'src/composables/useUltimateParityWorkspace.ts',
    'src/components/SqlNotebookModal.vue',
    'src/components/WorkspaceGitModal.vue',
    'src/components/MppLakeStreamModal.vue',
    'src/components/grid/RelatedRowsMasterDetailPane.vue',
    'src/components/grid/PinnedResultDiffModal.vue',
  ];
  const forbidden =
    /\b(?:Tauri|CodeMirror|Electron|WebView2|WebAssembly|SQLCipher|Spring\s*Boot|Tokio|sqlx)\b|Vue\s*3|Rust\s*(?:原生|内核|后端|引擎)|github\.com\/wmsir/i;

  for (const rel of targets) {
    const content = readUi(rel);
    assert.equal(forbidden.test(content), false, `Forbidden tech-stack term leaked in ${rel}`);
    assert.equal(
      /<(?:button|a|input|select|textarea)\b[^>]*data-tauri-drag-region/i.test(content),
      false,
      `Interactive control must never carry data-tauri-drag-region in ${rel}`,
    );
  }
});

test('28. All 17 locale JSON files in src/i18n/locales/*.json maintain 100% identical messages & phrases key sets', () => {
  const locDir = path.join(UI_ROOT, 'src', 'i18n', 'locales');
  const files = fs.readdirSync(locDir).filter((f) => f.endsWith('.json')).sort();
  assert.equal(files.length, 17, 'Must have exactly 17 locale JSON files');

  let baseMsgKeys: string[] | null = null;
  let basePhraseKeys: string[] | null = null;

  for (const file of files) {
    const parsed = JSON.parse(fs.readFileSync(path.join(locDir, file), 'utf8')) as {
      messages: Record<string, string>;
      phrases: Record<string, string>;
    };
    const mKeys = Object.keys(parsed.messages).sort();
    const pKeys = Object.keys(parsed.phrases).sort();
    if (!baseMsgKeys || !basePhraseKeys) {
      baseMsgKeys = mKeys;
      basePhraseKeys = pKeys;
    } else {
      assert.deepEqual(mKeys, baseMsgKeys, `messages key mismatch in ${file}`);
      assert.deepEqual(pKeys, basePhraseKeys, `phrases key mismatch in ${file}`);
    }
    assert.ok(parsed.messages.sqlNotebookTitle, `missing sqlNotebookTitle in ${file}`);
    assert.ok(parsed.messages.workspaceGitTitle, `missing workspaceGitTitle in ${file}`);
    assert.ok(parsed.messages.trayDaemonCatchUp, `missing trayDaemonCatchUp in ${file}`);
  }
});
