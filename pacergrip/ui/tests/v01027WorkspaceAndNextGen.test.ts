import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  STUDIO_TAB_CATALOG,
  buildDetachedToolQuery,
  buildStudioTabTitle,
  createDockedTabState,
  parseDetachedToolQuery,
  reduceDockedTabsOnClose,
  reduceDockedTabsOnOpen,
  type DockedStudioKind,
} from '../src/utils/workspaceTabRouterTools.ts';
import {
  buildLocalHeuristicSqlRewrite,
  computeInlineSqlLineDiff,
} from '../src/utils/inlineSqlDiffTools.ts';
import {
  buildLineageDagFromEdges,
  buildVectorIndexDdl,
  computeForceGraphLayout,
  computePca2DProjection,
  computeVectorMetrics,
  parseSqlColumnLineageClient,
  parseVectorLiteral,
} from '../src/utils/vectorAndLineageTools.ts';

const UI_ROOT = path.resolve(import.meta.dirname, '..');

function readUi(rel: string): string {
  return fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
}

function lineCount(rel: string): number {
  return readUi(rel).split(/\r?\n/).length;
}

// ==================== 1. Docked Multi-Tab Workspace Router & Secondary-Monitor Tear-Off ====================

test('01. STUDIO_TAB_CATALOG covers all 6 non-blocking docked studio kinds', () => {
  const expected: DockedStudioKind[] = [
    'er-diagram',
    'sql-notebook',
    'vector-graph-studio',
    'mpp-lake-stream',
    'schema-diff',
    'workspace-git',
  ];
  assert.deepEqual(Object.keys(STUDIO_TAB_CATALOG).sort(), expected.sort());
  for (const k of expected) {
    assert.ok(STUDIO_TAB_CATALOG[k].defaultTitle.length > 0);
    assert.ok(STUDIO_TAB_CATALOG[k].badge.length > 0);
  }
});

test('02. buildStudioTabTitle reflects database names and specialized sub-tabs', () => {
  assert.equal(
    buildStudioTabTitle({ kind: 'er-diagram', dbName: 'orders_prod' }),
    'ER 图 · orders_prod',
  );
  assert.equal(
    buildStudioTabTitle({ kind: 'schema-diff', dbName: 'billing' }),
    '结构对比 · billing',
  );
  assert.equal(
    buildStudioTabTitle({ kind: 'vector-graph-studio', vectorTab: 'lineage' }),
    '字段血缘影响',
  );
  assert.equal(
    buildStudioTabTitle({ kind: 'mpp-lake-stream', mppTab: 'stream' }),
    '湖仓 · Kafka / 时序',
  );
  assert.equal(
    buildStudioTabTitle({ kind: 'sql-notebook', title: '自定义财务分析本' }),
    '自定义财务分析本',
  );
});

test('03. reduceDockedTabsOnOpen reuses matching studio tabs and updates sub-tab payload', () => {
  const r1 = reduceDockedTabsOnOpen(
    [],
    { kind: 'vector-graph-studio', profileId: 'p1', dbName: 'ai_db', vectorTab: 'vector' },
    1000,
    1,
  );
  assert.equal(r1.reused, false);
  assert.equal(r1.tabs.length, 1);
  assert.equal(r1.activeTab.vectorTab, 'vector');

  const r2 = reduceDockedTabsOnOpen(
    r1.tabs,
    {
      kind: 'vector-graph-studio',
      profileId: 'p1',
      dbName: 'ai_db',
      vectorTab: 'lineage',
      sql: 'SELECT a.id FROM orders a',
    },
    2000,
    2,
  );
  assert.equal(r2.reused, true);
  assert.equal(r2.tabs.length, 1);
  assert.equal(r2.activeTab.vectorTab, 'lineage');
  assert.equal(r2.activeTab.sql, 'SELECT a.id FROM orders a');
});

test('04. reduceDockedTabsOnOpen with forceNew creates an independent tab instance', () => {
  const first = createDockedTabState({ kind: 'sql-notebook', profileId: 'p1', dbName: 'db1' }, 100, 1);
  const next = reduceDockedTabsOnOpen(
    [first],
    { kind: 'sql-notebook', profileId: 'p1', dbName: 'db1', forceNew: true },
    200,
    2,
  );
  assert.equal(next.reused, false);
  assert.equal(next.tabs.length, 2);
  assert.notEqual(next.tabs[0].id, next.tabs[1].id);
});

test('05. reduceDockedTabsOnClose selects adjacent fallback tab or returns to SQL console (null)', () => {
  const t1 = createDockedTabState({ kind: 'er-diagram', dbName: 'db1' }, 100, 1);
  const t2 = createDockedTabState({ kind: 'workspace-git' }, 200, 2);
  const t3 = createDockedTabState({ kind: 'schema-diff', dbName: 'db2' }, 300, 3);

  const c1 = reduceDockedTabsOnClose([t1, t2, t3], t2.id, t2.id);
  assert.equal(c1.tabs.length, 2);
  assert.equal(c1.nextActiveTabId, t3.id);

  const c2 = reduceDockedTabsOnClose([t1], t1.id, t1.id);
  assert.equal(c2.tabs.length, 0);
  assert.equal(c2.nextActiveTabId, null);
});

test('06. buildDetachedToolQuery & parseDetachedToolQuery roundtrip secondary-monitor handoff', () => {
  const q = buildDetachedToolQuery(
    {
      kind: 'vector-graph-studio',
      title: '向量检索与 PCA',
      profileId: 'p-vec',
      dbName: 'rag',
      vectorTab: 'vector',
      createdAt: 1700000000,
    },
    'vector-graph-studio-abc123',
  );
  const parsed = parseDetachedToolQuery(`?${q}`);
  assert.ok(parsed);
  assert.equal(parsed.storageKey, 'vector-graph-studio-abc123');
  assert.equal(parsed.kind, 'vector-graph-studio');
  assert.equal(parseDetachedToolQuery('?foo=bar'), null);
});

// ==================== 2. Split SQL Editor & Ctrl+I Inline AI Diff Rewrite ====================

test('07. computeInlineSqlLineDiff accurately tracks unchanged, removed, and added lines', () => {
  const orig = 'SELECT *\nFROM orders\nWHERE status = 1;';
  const next = 'SELECT id, amount\nFROM orders\nWHERE status = 1\nLIMIT 200;';
  const diff = computeInlineSqlLineDiff(orig, next);
  assert.equal(diff.hasChanges, true);
  assert.equal(diff.unchangedCount, 1);
  assert.equal(diff.removedCount, 2);
  assert.equal(diff.addedCount, 3);
  assert.ok(diff.lines.some((l) => l.kind === 'removed' && l.text.includes('SELECT *')));
  assert.ok(diff.lines.some((l) => l.kind === 'added' && l.text.includes('LIMIT 200;')));
});

test('08. computeInlineSqlLineDiff reports hasChanges=false for identical or CRLF-only equivalents', () => {
  const a = 'SELECT id FROM users;\r\nSELECT id FROM orders;';
  const b = 'SELECT id FROM users;\nSELECT id FROM orders;';
  const diff = computeInlineSqlLineDiff(a, b);
  assert.equal(diff.hasChanges, false);
  assert.equal(diff.addedCount, 0);
  assert.equal(diff.removedCount, 0);
  assert.equal(diff.unchangedCount, 2);
});

test('09. computeInlineSqlLineDiff handles empty inputs cleanly without throwing', () => {
  const bothEmpty = computeInlineSqlLineDiff('', '');
  assert.equal(bothEmpty.hasChanges, false);
  assert.equal(bothEmpty.lines.length, 0);

  const insertOnly = computeInlineSqlLineDiff('', 'SELECT 1;\nSELECT 2;');
  assert.equal(insertOnly.hasChanges, true);
  assert.equal(insertOnly.addedCount, 2);
  assert.equal(insertOnly.removedCount, 0);
});

test('10. buildLocalHeuristicSqlRewrite injects LIMIT guard & formats keywords deterministically', () => {
  const res = buildLocalHeuristicSqlRewrite(
    'select * from orders where tenant_id = 7',
    '补充 LIMIT 100 保护并格式化',
    'mysql',
  );
  assert.match(res.rewrittenSql, /SELECT/i);
  assert.match(res.rewrittenSql, /LIMIT\s+100/i);
  assert.ok(res.rationale.length > 0);
});

test('11. buildLocalHeuristicSqlRewrite generates a safe starter query when editor is empty', () => {
  const res = buildLocalHeuristicSqlRewrite('', '查询表 user_events 前 50 条', 'postgres');
  assert.match(res.rewrittenSql, /user_events/);
  assert.match(res.rewrittenSql, /LIMIT\s+50/i);
});

// ==================== 3. Vector Semantics, PCA 2D Scatter & Vector Index DDL ====================

test('12. parseVectorLiteral parses JSON arrays, pgvector casts, and whitespace vectors', () => {
  assert.deepEqual(parseVectorLiteral('[0.1, -0.25, 0.75]'), [0.1, -0.25, 0.75]);
  assert.deepEqual(parseVectorLiteral("'[1, 2, 3]'::vector(3)"), [1, 2, 3]);
  assert.deepEqual(parseVectorLiteral('(4.5 5.5 6.5)'), [4.5, 5.5, 6.5]);
  assert.deepEqual(parseVectorLiteral(''), []);
});

test('13. computeVectorMetrics calculates cosine similarity/distance, L2, and inner product accurately', () => {
  const same = computeVectorMetrics([1, 0, 0], [1, 0, 0]);
  assert.ok(Math.abs(same.cosineSimilarity - 1) < 1e-6);
  assert.ok(Math.abs(same.cosineDistance) < 1e-6);
  assert.ok(Math.abs(same.l2Distance) < 1e-6);
  assert.ok(Math.abs(same.innerProduct - 1) < 1e-6);

  const orth = computeVectorMetrics([1, 0], [0, 1]);
  assert.ok(Math.abs(orth.cosineSimilarity) < 1e-6);
  assert.ok(Math.abs(orth.l2Distance - Math.SQRT2) < 1e-6);
});

test('14. computePca2DProjection projects high-dimensional embeddings into bounded finite 2D coordinates', () => {
  const projected = computePca2DProjection([
    { id: 'doc1', label: 'A', values: [1, 0.2, 0.1, 0.9, -0.4] },
    { id: 'doc2', label: 'B', values: [-0.8, 0.9, 0.4, -0.2, 0.6] },
    { id: 'doc3', label: 'C', values: [0.3, -0.7, 0.8, 0.1, 0.2] },
    { id: 'doc4', label: 'D', values: [-0.2, -0.1, -0.9, 0.5, -0.8] },
  ]);
  assert.equal(projected.length, 4);
  for (const pt of projected) {
    assert.ok(Number.isFinite(pt.x) && Number.isFinite(pt.y));
    assert.equal(pt.dimension, 5);
    assert.ok(pt.norm > 0);
  }
  const single = computePca2DProjection([{ id: 'only', values: [1, 2, 3] }]);
  assert.equal(single.length, 1);
  assert.ok(Number.isFinite(single[0].x) && Number.isFinite(single[0].y));
});

test('15. buildVectorIndexDdl supports pgvector, OceanBase, TiDB, Milvus, and Qdrant', () => {
  const pg = buildVectorIndexDdl({
    vendor: 'pgvector',
    tableName: 'doc_chunks',
    vectorColumn: 'embedding',
    indexType: 'hnsw',
    metric: 'cosine',
    hnswM: 16,
    hnswEfConstruction: 128,
  });
  assert.match(pg, /CREATE INDEX/i);
  assert.match(pg, /USING hnsw/i);
  assert.match(pg, /vector_cosine_ops/i);

  const ob = buildVectorIndexDdl({
    vendor: 'oceanbase',
    tableName: 'doc_chunks',
    vectorColumn: 'embedding',
    indexType: 'hnsw',
    metric: 'l2',
  });
  assert.match(ob, /VECTOR INDEX/i);

  const milvus = buildVectorIndexDdl({
    vendor: 'milvus',
    tableName: 'doc_chunks',
    vectorColumn: 'embedding',
    indexType: 'ivfflat',
    metric: 'ip',
    ivfLists: 1024,
  });
  assert.match(milvus, /IVF_FLAT|create_index/i);

  const qdrant = buildVectorIndexDdl({
    vendor: 'qdrant',
    tableName: 'doc_chunks',
    vectorColumn: 'embedding',
    indexType: 'hnsw',
    metric: 'cosine',
    dimension: 1536,
  });
  assert.match(qdrant, /hnsw_config|Cosine/i);
});

// ==================== 4. Force-Directed Graph Layout & SQL Column Lineage DAG ====================

test('16. computeForceGraphLayout keeps all nodes within canvas padding and builds valid edge midpoints', () => {
  const layout = computeForceGraphLayout(
    [
      { id: 'u1', labels: ['User'], displayLabel: 'Alice' },
      { id: 'u2', labels: ['User'], displayLabel: 'Bob' },
      { id: 'o1', labels: ['Order'], displayLabel: 'ORD-99' },
      { id: 'p1', labels: ['Product'], displayLabel: 'GPU' },
    ],
    [
      { id: 'e1', source: 'u1', target: 'o1', relationType: 'PLACED' },
      { id: 'e2', source: 'o1', target: 'p1', relationType: 'CONTAINS' },
      { id: 'e3', source: 'u1', target: 'u2', relationType: 'KNOWS' },
    ],
    800,
    500,
    60,
  );
  assert.equal(layout.nodes.length, 4);
  assert.equal(layout.edges.length, 3);
  for (const n of layout.nodes) {
    assert.ok(n.x >= 40 && n.x <= 760, `x out of bounds: ${n.x}`);
    assert.ok(n.y >= 40 && n.y <= 460, `y out of bounds: ${n.y}`);
  }
  for (const e of layout.edges) {
    assert.ok(Number.isFinite(e.mx) && Number.isFinite(e.my));
  }
});

test('17. parseSqlColumnLineageClient traces CTE + JOIN columns and flags DROP COLUMN impact radius', () => {
  const sql = `
    WITH paid_orders AS (
      SELECT o.user_id, o.total_amount AS net_amount
      FROM orders o
      WHERE o.status = 'PAID'
    )
    SELECT u.email AS customer_email, SUM(p.net_amount) AS lifetime_spend
    FROM users u
    JOIN paid_orders p ON p.user_id = u.id
    GROUP BY u.email
  `;
  const res = parseSqlColumnLineageClient(sql, 'vw_customer_ltv', 'orders.total_amount');
  assert.ok(res.edges.length >= 2, `Expected >=2 lineage edges, got ${res.edges.length}`);
  assert.ok(res.referencedTables.includes('orders'));
  assert.ok(res.referencedTables.includes('users'));
  assert.ok(
    res.impactedOutputs.some((out) => /lifetime_spend/i.test(out)),
    `Expected lifetime_spend impacted, got: ${res.impactedOutputs.join(', ')}`,
  );
  assert.notEqual(res.impactSeverity, 'none');
  assert.ok(res.dagNodes.length >= 2);
  assert.ok(res.dagEdges.length >= 1);
});

test('18. parseSqlColumnLineageClient handles CREATE VIEW and INSERT INTO SELECT statements', () => {
  const viewRes = parseSqlColumnLineageClient(
    'CREATE VIEW v_active_accounts AS SELECT a.id, a.balance FROM accounts a WHERE a.active = 1',
    null,
    'balance',
  );
  assert.ok(viewRes.edges.some((e) => e.targetName === 'v_active_accounts' && e.targetColumn === 'balance'));
  assert.ok(viewRes.impactedOutputs.some((o) => o.includes('balance')));

  const insertRes = parseSqlColumnLineageClient(
    'INSERT INTO revenue_daily (day_key, gross_amt) SELECT r.biz_date, SUM(r.amt) FROM raw_sales r GROUP BY r.biz_date',
    null,
    'amt',
  );
  assert.ok(insertRes.edges.some((e) => e.targetName === 'revenue_daily'));
  assert.ok(insertRes.impactedOutputs.some((o) => /gross_amt/i.test(o)));
});

test('19. buildLineageDagFromEdges positions 3-tier DAG coordinates cleanly', () => {
  const dag = buildLineageDagFromEdges(
    [
      {
        sourceTable: 'orders',
        sourceColumn: 'amount',
        targetName: 'mv_sales',
        targetColumn: 'total_amt',
        transformExpr: 'SUM(orders.amount)',
        relationKind: 'aggregate',
      },
    ],
    'orders.amount',
  );
  assert.ok(dag.dagNodes.length >= 2);
  assert.ok(dag.dagEdges.length >= 1);
  assert.ok(dag.dagNodes.some((n) => n.impacted));
});

// ==================== 5. Docked Workspace & Next-Gen Component Wiring Assertions ====================

test('20. DockedWorkspaceHost statically mounts all 6 studios and provides secondary-monitor tear-off', () => {
  const host = readUi('src/components/workspace/DockedWorkspaceHost.vue');
  assert.doesNotMatch(host, /defineAsyncComponent\s*\(/);
  for (const comp of [
    'ErDiagramModal',
    'SqlNotebookModal',
    'VectorAndGraphStudio',
    'MppLakeStreamModal',
    'WholeDbSchemaDiffModal',
    'WorkspaceGitModal',
  ]) {
    assert.ok(host.includes(`import ${comp}`), `Missing static import of ${comp}`);
  }
  assert.ok(host.includes('openDetachedToolWindow'), 'Must support 1-click secondary-monitor tear-off');
  assert.ok(host.includes('独立副屏窗口'), 'Must display secondary-monitor tear-off button label');
  assert.ok(host.includes('popout-floating'), 'Must support float/dock switching');
});

test('21. BottomDockedToolStrip unites Results / Output / Git / Monitor / Column Lineage without modal blocking', () => {
  const strip = readUi('src/components/workspace/BottomDockedToolStrip.vue');
  assert.doesNotMatch(strip, /defineAsyncComponent\s*\(/);
  assert.ok(strip.includes('WorkspaceGitModal'));
  assert.ok(strip.includes('ServerMonitorModal'));
  assert.ok(strip.includes('VectorAndGraphStudio'));
  assert.ok(strip.includes("role=\"tablist\""));
  assert.ok(strip.includes('lineage'));
  assert.ok(strip.includes('monitor'));
  assert.ok(strip.includes('git'));
});

test('22. SplitEditorPane & InlineAiSqlDiffBar are statically wired into App.vue and CodeEditor.vue', () => {
  const app = readUi('src/App.vue');
  const editor = readUi('src/components/CodeEditor.vue');
  const split = readUi('src/components/editor/SplitEditorPane.vue');
  const aiDiff = readUi('src/components/editor/InlineAiSqlDiffBar.vue');

  assert.doesNotMatch(split, /defineAsyncComponent\s*\(/);
  assert.doesNotMatch(aiDiff, /defineAsyncComponent\s*\(/);
  assert.ok(app.includes("import SplitEditorPane from './components/editor/SplitEditorPane.vue'"));
  assert.ok(app.includes("import InlineAiSqlDiffBar from './components/editor/InlineAiSqlDiffBar.vue'"));
  assert.ok(app.includes('<SplitEditorPane'));
  assert.ok(app.includes('<InlineAiSqlDiffBar'));
  assert.ok(editor.includes('Mod-i') && editor.includes('inline-ai-rewrite'));
  assert.ok(aiDiff.includes('Tab') && aiDiff.includes('Escape'));
});

test('23. VectorAndGraphStudio wires all 3 next-gen IPC APIs across its 4 dedicated tabs', () => {
  const studio = readUi('src/components/VectorAndGraphStudio.vue');
  assert.doesNotMatch(studio, /defineAsyncComponent\s*\(/);
  assert.ok(studio.includes('vectorSemanticExplore'));
  assert.ok(studio.includes('graphAndClickhouseOps'));
  assert.ok(studio.includes('analyzeColumnLineageLocal'));
  assert.ok(studio.includes('computePca2DProjection'));
  assert.ok(studio.includes('computeForceGraphLayout'));
  assert.ok(studio.includes('system.parts'));
  assert.ok(studio.includes('system.replication_queue'));
});

test('24. CloudTunnelModal wires cloudTunnelManage for K8s port-forward, SSH ProxyJump, and 1-click connection copy', () => {
  const modal = readUi('src/components/CloudTunnelModal.vue');
  assert.doesNotMatch(modal, /defineAsyncComponent\s*\(/);
  assert.ok(modal.includes('cloudTunnelManage'));
  assert.ok(modal.includes('list_kube_contexts'));
  assert.ok(modal.includes('start_k8s_forward'));
  assert.ok(modal.includes('start_ssh_jump_chain'));
  assert.ok(modal.includes('127.0.0.1'));
  assert.ok(modal.includes('apply-tunnel-to-connection'));
});

test('25. RoutineDesignerProfilerModal drives stateful PL debugger with inline Set Value variable editor', () => {
  const modal = readUi('src/components/RoutineDesignerProfilerModal.vue');
  assert.ok(modal.includes('routineDebugSessionAction'));
  assert.ok(modal.includes('set_variable'));
  assert.ok(modal.includes('step_over'));
  assert.ok(modal.includes('step_into'));
  assert.ok(modal.includes('Set Value'));
});

test('26. BackupRestoreModal supports constant-memory rolling-volume streaming backup & restore', () => {
  const modal = readUi('src/components/BackupRestoreModal.vue');
  assert.ok(modal.includes('streamingVolumeBackup'));
  assert.ok(modal.includes('streamingVolumeRestore'));
  assert.ok(modal.includes('streaming_backup'));
  assert.ok(modal.includes('streaming_restore'));
});

test('27. AutomationTasksModal binds real OS system tray residency IPCs', () => {
  const modal = readUi('src/components/AutomationTasksModal.vue');
  assert.ok(modal.includes('getTrayResidentStatus'));
  assert.ok(modal.includes('setTrayResidentPolicy'));
});

// ==================== 6. Deep Slimming Targets & Gate Hygiene ====================

test('28. App.vue is deeply slimmed well below 10,500 lines (>4,400 lines slimmed from 14,952L)', () => {
  const count = lineCount('src/App.vue');
  assert.ok(count < 10500, `Expected App.vue < 10,500 lines, got ${count}`);
});

test('29. ResultGrid.vue is deeply slimmed well below 9,800 lines (>2,600 lines slimmed from 12,405L)', () => {
  const count = lineCount('src/components/ResultGrid.vue');
  assert.ok(count < 9800, `Expected ResultGrid.vue < 9,800 lines, got ${count}`);
  const grid = readUi('src/components/ResultGrid.vue');
  assert.ok(grid.includes("import GridToolbarStrip from './grid/GridToolbarStrip.vue'"));
  assert.ok(grid.includes("import GridChartAndPivotPanel from './grid/GridChartAndPivotPanel.vue'"));
  assert.ok(grid.includes("import GridServiceAuxTabs from './grid/GridServiceAuxTabs.vue'"));
});

test('30. Zero defineAsyncComponent and zero data-tauri-drag-region on buttons across all new & slimmed Vue files', () => {
  const checkedFiles = [
    'src/App.vue',
    'src/components/ResultGrid.vue',
    'src/components/workspace/DockedWorkspaceHost.vue',
    'src/components/workspace/BottomDockedToolStrip.vue',
    'src/components/workspace/StudioModalMountRegistry.vue',
    'src/components/workspace/RightInspectorPanel.vue',
    'src/components/workspace/SqlSnippetsPanel.vue',
    'src/components/editor/SplitEditorPane.vue',
    'src/components/editor/InlineAiSqlDiffBar.vue',
    'src/components/grid/GridToolbarStrip.vue',
    'src/components/grid/GridChartAndPivotPanel.vue',
    'src/components/grid/GridServiceAuxTabs.vue',
    'src/components/VectorAndGraphStudio.vue',
    'src/components/CloudTunnelModal.vue',
    'src/components/RoutineDesignerProfilerModal.vue',
    'src/components/BackupRestoreModal.vue',
    'src/components/AutomationTasksModal.vue',
  ];
  for (const rel of checkedFiles) {
    const src = readUi(rel);
    assert.doesNotMatch(src, /defineAsyncComponent\s*\(/, `Forbidden defineAsyncComponent in ${rel}`);
    assert.doesNotMatch(
      src,
      /<button\b[^>]*data-tauri-drag-region/,
      `Forbidden data-tauri-drag-region on <button> in ${rel}`,
    );
  }
});

test('31. All 17 locale JSON files have 100% identical keys and v0.10.27 workspace/next-gen translations', () => {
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

  for (const requiredKey of [
    'dockedWorkspaceTitle',
    'tearOffSecondaryWindow',
    'bottomDockedToolStrip',
    'splitEditorRight',
    'inlineAiRewriteTitle',
    'vectorGraphStudioTitle',
    'columnLineageTitle',
    'cloudTunnelManagerTitle',
    'plDebuggerSetValue',
    'streamingRollingBackupTitle',
    'systemTrayResidencyTitle',
  ]) {
    assert.ok(requiredKey in en.messages, `Missing v0.10.27 locale key: ${requiredKey}`);
  }

  for (const loc of locales) {
    const cur = JSON.parse(readUi(`src/i18n/locales/${loc}.json`)) as {
      messages: Record<string, string>;
      phrases: Record<string, string>;
    };
    assert.deepEqual(
      Object.keys(cur.messages).sort(),
      enMsgKeys,
      `messages keys mismatch in ${loc}.json`,
    );
    assert.deepEqual(
      Object.keys(cur.phrases).sort(),
      enPhraseKeys,
      `phrases keys mismatch in ${loc}.json`,
    );
  }
});

test('32. Zero ipc.ts contract regressions — all v0.10.27 Rust-backed IPC exports remain intact', () => {
  const ipc = readUi('src/api/ipc.ts');
  for (const fn of [
    'openDetachedEditorWindow',
    'vectorSemanticExplore',
    'graphAndClickhouseOps',
    'analyzeColumnLineageLocal',
    'cloudTunnelManage',
    'routineDebugSessionAction',
    'streamingVolumeBackup',
    'streamingVolumeRestore',
    'setTrayResidentPolicy',
    'getTrayResidentStatus',
  ]) {
    assert.ok(ipc.includes(`export async function ${fn}`), `Missing IPC export: ${fn}`);
  }
});
