import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  MONGO_AGG_STAGE_LIBRARY,
  analyzeMongoCollectionSchema,
  buildMongoStagePreviewPipeline,
  buildMultiFeatureGeoLayer,
  computeHaversineDistanceKm,
  computeLineLengthKm,
  computeLocalGridDataProfile,
  computePolygonAreaSqKm,
  computeRedisHashSlot,
  exportErToDbml,
  getCrowsFootMarkerDefs,
  inferEdgeCardinality,
  parseDbmlToErModel,
  parseSlotRangeString,
  resolveCrowsFootEdgeMarkers,
  type DbmlRefSpec,
  type DbmlTableSpec,
} from '../src/utils/competitorStudioTools.ts';

const UI_ROOT = path.resolve(import.meta.dirname, '..');

function readUi(rel: string): string {
  return fs.readFileSync(path.join(UI_ROOT, rel), 'utf8');
}

// ==================== 1. Local Grid Data Quality Profiler Tests ====================

test('1. computeLocalGridDataProfile calculates numeric quantiles (min/p50/p95/avg/max) and null/distinct ratios', () => {
  const rows = [
    { id: 1, amount: 10 },
    { id: 2, amount: 20 },
    { id: 3, amount: 30 },
    { id: 4, amount: 40 },
    { id: 5, amount: 50 },
    { id: 6, amount: 60 },
    { id: 7, amount: 70 },
    { id: 8, amount: 80 },
    { id: 9, amount: 90 },
    { id: 10, amount: null },
  ];
  const profile = computeLocalGridDataProfile(['id', 'amount'], rows, 'orders_sample');
  assert.equal(profile.targetLabel, 'orders_sample');
  assert.equal(profile.sampledRows, 10);
  assert.equal(profile.columns.length, 2);

  const amountCol = profile.columns[1];
  assert.equal(amountCol.inferredType, 'integer');
  assert.equal(amountCol.nullCount, 1);
  assert.equal(amountCol.nullPct, 10);
  assert.equal(amountCol.distinctCount, 9);
  assert.equal(amountCol.distinctPct, 100);
  assert.equal(amountCol.minValue, '10');
  assert.equal(amountCol.maxValue, '90');
  assert.equal(amountCol.avgValue, 50);
  assert.equal(amountCol.p50Value, 50);
  assert.ok((amountCol.p95Value ?? 0) >= 85 && (amountCol.p95Value ?? 0) <= 90);
});

test('2. computeLocalGridDataProfile detects semantic patterns (Email, UUID, Phone-CN, Date) and string lengths', () => {
  const rows = [
    {
      email: 'alice@example.com',
      phone: '13800138000',
      uid: '550e8400-e29b-41d4-a716-446655440000',
      dt: '2026-04-01',
    },
    {
      email: 'bob@example.com',
      phone: '13912345678',
      uid: '6ba7b810-9dad-11d1-80b4-00c04fd430c8',
      dt: '2026-04-02',
    },
  ];
  const res = computeLocalGridDataProfile(['email', 'phone', 'uid', 'dt'], rows);
  const byName = new Map(res.columns.map((c) => [c.columnName, c]));
  assert.equal(byName.get('email')?.topPattern, 'Email');
  assert.equal(byName.get('phone')?.topPattern, 'Phone-CN');
  assert.equal(byName.get('uid')?.topPattern, 'UUID');
  assert.equal(byName.get('dt')?.inferredType, 'date');
  assert.equal(byName.get('email')?.minLen, 15);
  assert.equal(byName.get('email')?.maxLen, 17);
});

test('3. computeLocalGridDataProfile produces Top-10 frequency histogram sorted descending', () => {
  const rows: Array<Record<string, unknown>> = [];
  for (let i = 0; i < 15; i += 1) {
    const repeat = i === 0 ? 8 : i === 1 ? 5 : 1;
    for (let r = 0; r < repeat; r += 1) {
      rows.push({ status: `ST_${i}` });
    }
  }
  const res = computeLocalGridDataProfile(['status'], rows);
  const top = res.columns[0].topValues;
  assert.equal(top.length, 10);
  assert.equal(top[0].label, 'ST_0');
  assert.equal(top[0].count, 8);
  assert.equal(top[1].label, 'ST_1');
  assert.equal(top[1].count, 5);
});

test('4. computeLocalGridDataProfile handles empty dataset and all-null columns gracefully', () => {
  const emptyRes = computeLocalGridDataProfile(['a', 'b'], []);
  assert.equal(emptyRes.sampledRows, 0);
  assert.equal(emptyRes.columns.length, 2);
  assert.equal(emptyRes.columns[0].inferredType, 'null');

  const nullRes = computeLocalGridDataProfile(['x'], [{ x: null }, { x: '' }, { x: undefined }]);
  assert.equal(nullRes.columns[0].nullCount, 3);
  assert.equal(nullRes.columns[0].nullPct, 100);
  assert.equal(nullRes.columns[0].topValues.length, 0);
});

// ==================== 2. DBML Bidirectional Parser/Exporter & Crow's Foot Tests ====================

test('5. exportErToDbml & parseDbmlToErModel round-trip tables, columns, FKs, TableGroups, and Notes', () => {
  const tables: DbmlTableSpec[] = [
    {
      tableName: 'users',
      comment: '用户主表',
      columns: [
        { name: 'id', dataType: 'bigint', nullable: false, isPrimaryKey: true, autoIncrement: true, comment: '主键' },
        { name: 'email', dataType: 'varchar(128)', nullable: false, isPrimaryKey: false, unique: true },
      ],
    },
    {
      tableName: 'orders',
      comment: '订单表',
      columns: [
        { name: 'id', dataType: 'bigint', nullable: false, isPrimaryKey: true, autoIncrement: true },
        { name: 'user_id', dataType: 'bigint', nullable: true, isPrimaryKey: false, comment: '下单用户' },
        { name: 'total_amt', dataType: 'decimal(18,2)', nullable: false, isPrimaryKey: false, defaultValue: '0' },
      ],
    },
  ];
  const refs: DbmlRefSpec[] = [
    {
      id: 'fk1',
      name: 'fk_orders_user',
      fromTable: 'orders',
      fromColumn: 'user_id',
      toTable: 'users',
      toColumn: 'id',
      cardinality: '0..N',
      onDelete: 'CASCADE',
      onUpdate: 'RESTRICT',
    },
  ];

  const dbml = exportErToDbml(tables, refs, {
    subjectAreas: [{ name: '交易域', tables: ['users', 'orders'] }],
    stickyNotes: [{ title: '分片说明', content: '按 user_id 哈希分片' }],
  });

  assert.ok(dbml.includes('Table users {'));
  assert.ok(dbml.includes('Table orders {'));
  assert.ok(dbml.includes('Ref fk_orders_user: orders.user_id > users.id'));
  assert.ok(dbml.includes('TableGroup "交易域"'));
  assert.ok(dbml.includes('Note "分片说明"'));

  const parsed = parseDbmlToErModel(dbml);
  assert.equal(parsed.tables.length, 2);
  assert.equal(parsed.tables[0].tableName, 'users');
  assert.equal(parsed.tables[0].comment, '用户主表');
  assert.equal(parsed.tables[0].columns[0].isPrimaryKey, true);
  assert.equal(parsed.tables[0].columns[0].autoIncrement, true);
  assert.equal(parsed.tables[1].columns[2].defaultValue, '0');

  assert.equal(parsed.refs.length, 1);
  assert.equal(parsed.refs[0].fromTable, 'orders');
  assert.equal(parsed.refs[0].toTable, 'users');
  assert.equal(parsed.refs[0].cardinality, '0..N');
  assert.equal(parsed.refs[0].onDelete, 'CASCADE');

  assert.equal(parsed.subjectAreas.length, 1);
  assert.deepEqual(parsed.subjectAreas[0].tables, ['users', 'orders']);
  assert.equal(parsed.notes.length, 1);
  assert.equal(parsed.notes[0].content, '按 user_id 哈希分片');
});

test('6. parseDbmlToErModel supports inline [ref: > parent.col] and 1:1 Ref syntax', () => {
  const dbml = `
    Table accounts {
      id bigint [pk]
    }
    Table profiles {
      account_id bigint [pk, ref: - accounts.id]
      bio text [note: '个人简介']
    }
    Table logs {
      id bigint [pk]
      account_id bigint [not null, ref: > accounts.id]
    }
  `;
  const parsed = parseDbmlToErModel(dbml);
  assert.equal(parsed.tables.length, 3);
  assert.equal(parsed.refs.length, 2);
  assert.equal(parsed.refs[0].cardinality, '1:1');
  assert.equal(parsed.refs[1].cardinality, '1:N');
  assert.equal(parsed.refs[1].fromTable, 'logs');
  assert.equal(parsed.refs[1].toTable, 'accounts');
});

test('7. getCrowsFootMarkerDefs & resolveCrowsFootEdgeMarkers generate standard 1:1, 1:N, 0..N SVG markers', () => {
  const defs = getCrowsFootMarkerDefs();
  // 4 marker kinds x 3 tones = 12 marker definitions
  assert.equal(defs.length, 12);
  const ids = new Set(defs.map((d) => d.id));
  assert.ok(ids.has('pacer-cf-one-normal'));
  assert.ok(ids.has('pacer-cf-zero-one-highlight'));
  assert.ok(ids.has('pacer-cf-many-draft'));
  assert.ok(ids.has('pacer-cf-zero-many-normal'));

  const m11 = resolveCrowsFootEdgeMarkers('1:1', 'highlight');
  assert.equal(m11.markerStart, 'url(#pacer-cf-one-highlight)');
  assert.equal(m11.markerEnd, 'url(#pacer-cf-one-highlight)');

  const m1n = resolveCrowsFootEdgeMarkers('1:N', 'normal');
  assert.equal(m1n.markerStart, 'url(#pacer-cf-many-normal)');
  assert.equal(m1n.markerEnd, 'url(#pacer-cf-one-normal)');

  const m0n = resolveCrowsFootEdgeMarkers('0..N', 'draft');
  assert.equal(m0n.markerStart, 'url(#pacer-cf-zero-many-draft)');
  assert.equal(m0n.markerEnd, 'url(#pacer-cf-zero-one-draft)');
});

test('8. inferEdgeCardinality distinguishes 1:1 PK-FK, 0..N nullable FK, and 1:N non-null FK', () => {
  const tables = [
    { tableName: 'profile', columns: [{ name: 'user_id', nullable: false, isPrimaryKey: true }] },
    { tableName: 'order_opt', columns: [{ name: 'id', nullable: false, isPrimaryKey: true }, { name: 'user_id', nullable: true, isPrimaryKey: false }] },
    { tableName: 'order_req', columns: [{ name: 'id', nullable: false, isPrimaryKey: true }, { name: 'user_id', nullable: false, isPrimaryKey: false }] },
  ];
  assert.equal(inferEdgeCardinality({ fromTable: 'profile', fromColumn: 'user_id', toTable: 'users', toColumn: 'id' }, tables), '1:1');
  assert.equal(inferEdgeCardinality({ fromTable: 'order_opt', fromColumn: 'user_id', toTable: 'users', toColumn: 'id' }, tables), '0..N');
  assert.equal(inferEdgeCardinality({ fromTable: 'order_req', fromColumn: 'user_id', toTable: 'users', toColumn: 'id' }, tables), '1:N');
});

// ==================== 3. Multi-Feature GIS Spatial Overlay Calculator Tests ====================

test('9. computeHaversineDistanceKm accurately computes Beijing to Shanghai great-circle distance', () => {
  const beijing: [number, number] = [116.4074, 39.9042];
  const shanghai: [number, number] = [121.4737, 31.2304];
  const km = computeHaversineDistanceKm(beijing, shanghai);
  assert.ok(km > 1055 && km < 1080, `Expected ~1068 km, got ${km}`);
  assert.equal(computeHaversineDistanceKm(beijing, beijing), 0);
});

test('10. computePolygonAreaSqKm handles outer rings and subtracts interior holes', () => {
  // Planar 10x10 square with 4x4 hole -> 100 - 16 = 84
  const outer: Array<[number, number]> = [[0, 0], [10, 0], [10, 10], [0, 10], [0, 0]];
  const hole: Array<[number, number]> = [[3, 3], [7, 3], [7, 7], [3, 7], [3, 3]];
  assert.equal(computePolygonAreaSqKm([outer], false), 100);
  assert.equal(computePolygonAreaSqKm([outer, hole], false), 84);

  // WGS84 ~1x1 deg near equator is ~12300 km²
  const eqSq: Array<[number, number]> = [[0, 0], [1, 0], [1, 1], [0, 1], [0, 0]];
  const wgsArea = computePolygonAreaSqKm([eqSq], true);
  assert.ok(wgsArea > 12000 && wgsArea < 12600, `Expected ~12364 km², got ${wgsArea}`);
});

test('11. buildMultiFeatureGeoLayer overlays mixed WKT + GeoJSON rows with combined bbox and WGS84 graticule', () => {
  const layer = buildMultiFeatureGeoLayer([
    { label: '北京仓', wktOrGeoJson: 'SRID=4326;POINT(116.4074 39.9042)', row: { city: 'Beijing', capacity: 500 } },
    { label: '上海仓', wktOrGeoJson: JSON.stringify({ type: 'Point', coordinates: [121.4737, 31.2304] }), row: { city: 'Shanghai', capacity: 800 } },
    { label: '京沪干线', wktOrGeoJson: 'LINESTRING(116.4074 39.9042, 118.7969 32.0603, 121.4737 31.2304)' },
    { label: '华东配送圈', wktOrGeoJson: 'POLYGON((120.0 30.0, 122.0 30.0, 122.0 32.0, 120.0 32.0, 120.0 30.0))' },
    { label: '无效文本', wktOrGeoJson: 'NOT_A_GEOMETRY' },
  ]);

  assert.equal(layer.totalFeatures, 4);
  assert.equal(layer.isWgs84, true);
  assert.equal(layer.bbox.minX, 116.4074);
  assert.equal(layer.bbox.maxX, 122);
  assert.equal(layer.bbox.minY, 30);
  assert.equal(layer.bbox.maxY, 39.9042);
  assert.equal(layer.graticule.vLines.length, 5);
  assert.ok(layer.graticule.vLines[0].label.endsWith('°E'));
  assert.ok(layer.graticule.hLines[0].label.endsWith('°N'));
  assert.ok((layer.pairDistanceKm ?? 0) > 1055 && (layer.pairDistanceKm ?? 0) < 1080);
  assert.ok(layer.totalLineLengthKm > 1050);
  assert.ok(layer.totalAreaSqKm > 35000);
});

test('12. computeLineLengthKm computes planar and WGS84 polyline lengths', () => {
  assert.equal(computeLineLengthKm([[0, 0], [3, 4], [3, 10]], false), 11);
  assert.equal(computeLineLengthKm([[0, 0]], true), 0);
});

// ==================== 4. MongoDB Visual Pipeline & Schema Sampler Tests ====================

test('13. MONGO_AGG_STAGE_LIBRARY covers all 7 Compass aggregation operators with valid JSON templates', () => {
  const ops = MONGO_AGG_STAGE_LIBRARY.map((t) => t.operator);
  for (const required of ['$match', '$lookup', '$unwind', '$group', '$project', '$sort', '$limit']) {
    assert.ok(ops.includes(required as typeof ops[number]), `Missing operator ${required}`);
  }
  for (const tpl of MONGO_AGG_STAGE_LIBRARY) {
    assert.doesNotThrow(() => JSON.parse(tpl.defaultBody), `Invalid defaultBody for ${tpl.operator}`);
    for (const pr of tpl.presets) {
      assert.doesNotThrow(() => JSON.parse(pr.body), `Invalid preset ${pr.name} for ${tpl.operator}`);
    }
  }
});

test('14. buildMongoStagePreviewPipeline slices prefix stages, skips disabled stages, injects $limit 10, and catches bad JSON', () => {
  const stages = [
    { operator: '$match', enabled: true, bodyJson: '{"status":"PAID"}' },
    { operator: '$unwind', enabled: false, bodyJson: '"$items"' },
    { operator: '$group', enabled: true, bodyJson: '{"_id":"$region","total":{"$sum":"$amount"}}' },
    { operator: '$sort', enabled: true, bodyJson: '{"total":-1}' },
  ];

  const previewAt2 = buildMongoStagePreviewPipeline(stages, 2, 10);
  assert.equal(previewAt2.ok, true);
  assert.equal(previewAt2.stageCount, 3);
  const parsed = JSON.parse(previewAt2.pipelineJson) as Array<Record<string, unknown>>;
  assert.equal(parsed.length, 3);
  assert.deepEqual(parsed[0], { $match: { status: 'PAID' } });
  assert.deepEqual(parsed[1], { $group: { _id: '$region', total: { $sum: '$amount' } } });
  assert.deepEqual(parsed[2], { $limit: 10 });

  const broken = buildMongoStagePreviewPipeline([{ operator: '$match', enabled: true, bodyJson: '{bad json' }], 0, 10);
  assert.equal(broken.ok, false);
  assert.ok(broken.error?.includes('第 1 阶段'));
});

test('15. analyzeMongoCollectionSchema detects nested paths, arrays, BSON types, and polymorphic fields', () => {
  const docs = [
    {
      _id: '507f1f77bcf86cd799439011',
      name: 'Alpha',
      price: 199,
      createdAt: '2026-04-01T10:00:00Z',
      profile: { city: 'Shenzhen', vip: true },
      tags: ['hot', 'sale'],
    },
    {
      _id: '507f1f77bcf86cd799439012',
      name: 'Beta',
      price: '299.50', // polymorphic!
      profile: { city: 'Shanghai' },
      tags: ['new'],
    },
  ];
  const analysis = analyzeMongoCollectionSchema(docs);
  assert.equal(analysis.sampledDocs, 2);
  assert.equal(analysis.polymorphicFieldCount, 1);

  const byPath = new Map(analysis.fields.map((f) => [f.path, f]));
  assert.equal(byPath.get('_id')?.types[0].bsonType, 'ObjectId');
  assert.equal(byPath.get('price')?.isPolymorphic, true);
  assert.equal(byPath.get('price')?.types.length, 2);
  assert.equal(byPath.get('createdAt')?.presencePct, 50);
  assert.equal(byPath.get('createdAt')?.types[0].bsonType, 'ISODate');
  assert.equal(byPath.get('profile.city')?.depth, 1);
  assert.equal(byPath.get('profile.city')?.presencePct, 100);
  assert.equal(byPath.get('tags[]')?.types[0].bsonType, 'String');
});

// ==================== 5. Redis Cluster Hash Slot Helpers Tests ====================

test('16. computeRedisHashSlot implements standard CRC16-XMODEM % 16384 and hash-tag extraction', () => {
  // Known Redis reference test vector: "123456789" -> CRC16-XMODEM 0x31C3 -> 0x31C3 % 16384 = 12739
  assert.equal(computeRedisHashSlot('123456789'), 12739);
  // Hash tag equivalence: "{user1000}.following" and "{user1000}.followers" map to identical slot
  assert.equal(
    computeRedisHashSlot('{user1000}.following'),
    computeRedisHashSlot('{user1000}.followers'),
  );
  const ranges = parseSlotRangeString('0-5460 5461 10923-16383');
  assert.deepEqual(ranges, [
    { start: 0, end: 5460 },
    { start: 5461, end: 5461 },
    { start: 10923, end: 16383 },
  ]);
});

// ==================== 6. Static Component & IPC Integration Contract Tests ====================

test('17. CompetitorOmniModal.vue wires all 4 v0.10.25 IPC APIs and required props/emits', () => {
  const src = readUi('src/components/CompetitorOmniModal.vue');
  for (const sym of [
    'profileTableOrQueryData',
    'executeCrossInstanceFederatedSql',
    'assessSqlMigrationCompatibility',
    'queryServerlessOrRemoteLakehouse',
    'computeLocalGridDataProfile',
    'open-sql-in-console',
    'open-virtual-result-tab',
    'localGridColumns',
    'localGridRows',
    'turso_libsql',
    'cloudflare_d1',
    'remote_parquet_http',
  ]) {
    assert.ok(src.includes(sym), `CompetitorOmniModal.vue missing ${sym}`);
  }
});

test('18. ErDiagramModal.vue integrates Crow\'s Foot, Logical/Physical toggle, Subject Areas, Sticky Notes, and DBML bidirectional sync', () => {
  const src = readUi('src/components/ErDiagramModal.vue');
  for (const sym of [
    'exportErToDbml',
    'parseDbmlToErModel',
    'getCrowsFootMarkerDefs',
    'resolveCrowsFootEdgeMarkers',
    'edgeStyle',
    'modelViewMode',
    'subjectAreas',
    'stickyNotes',
    'exportErPng',
    'exportErPrintPdf',
  ]) {
    assert.ok(src.includes(sym), `ErDiagramModal.vue missing ${sym}`);
  }
});

test('19. RedisWorkspace.vue adds Pub/Sub, Cluster 0~16383 Hash Slots, and SCAN Prefix Memory / Top Big Keys panels', () => {
  const src = readUi('src/components/RedisWorkspace.vue');
  for (const sym of [
    'redisInspectClusterAndMemory',
    'computeRedisHashSlot',
    "activeSubTab === 'pubsub'",
    "activeSubTab === 'cluster'",
    "activeSubTab === 'memory'",
    'publishedReceivers',
    'totalSlotsCovered',
    'prefixStats',
    'bigKeys',
  ]) {
    assert.ok(src.includes(sym), `RedisWorkspace.vue missing ${sym}`);
  }
});

test('20. MongoWorkspace.vue upgrades stage-by-stage preview builder and Collection Schema field distribution tab', () => {
  const src = readUi('src/components/MongoWorkspace.vue');
  for (const sym of [
    'MONGO_AGG_STAGE_LIBRARY',
    'buildMongoStagePreviewPipeline',
    'analyzeMongoCollectionSchema',
    'previewUpToAggStage',
    "mongoSubTab === 'schema'",
    'mongoAggregate',
    'isPolymorphic',
  ]) {
    assert.ok(src.includes(sym), `MongoWorkspace.vue missing ${sym}`);
  }
});

test('21. MockDataModal.vue adds Multi-Table FK Coordinated Seeding with Pareto/Uniform distribution & Dry-Run preview', () => {
  const src = readUi('src/components/MockDataModal.vue');
  for (const sym of [
    'seedMultiTableFkCoordinatedData',
    'multi_fk',
    'pareto',
    'uniform',
    'runMultiTableSeed(true)',
    'runMultiTableSeed(false)',
    'orderedTables',
  ]) {
    assert.ok(src.includes(sym), `MockDataModal.vue missing ${sym}`);
  }
});

test('22. ServerMonitorModal.vue adds Lock Blocking Tree & Deadlock Replay tab invoking analyzeLockBlockingTree', () => {
  const src = readUi('src/components/ServerMonitorModal.vue');
  for (const sym of [
    'analyzeLockBlockingTree',
    "activeTab === 'blocking-tree'",
    'Root Blocker',
    'downstreamBlockedCount',
    'blockingAnalysis.deadlocks',
    'isVictim',
  ]) {
    assert.ok(src.includes(sym), `ServerMonitorModal.vue missing ${sym}`);
  }
});

test('23. GeoPreviewSvg.vue supports optional multiFeatures overlay with WGS84 axes, hover tooltip, and distance/area measurements', () => {
  const src = readUi('src/components/GeoPreviewSvg.vue');
  for (const sym of [
    'multiFeatures?: MultiGeoFeatureProp[]',
    'buildMultiFeatureGeoLayer',
    'computeHaversineDistanceKm',
    'hoveredFeature',
    'geo-hover-card',
    'geo-measure-strip',
    'toggleMeasureMode',
  ]) {
    assert.ok(src.includes(sym), `GeoPreviewSvg.vue missing ${sym}`);
  }
});

test('24. PacerWorkflowCenter.vue & PacerTicketSubmitModal.vue deliver PR line comments, in-place resubmit, async encrypted export, and favorite SQL sync', () => {
  const wfSrc = readUi('src/components/PacerWorkflowCenter.vue');
  const subSrc = readUi('src/components/PacerTicketSubmitModal.vue');

  for (const sym of [
    'prReviewComments',
    'submitInplacePrRevision',
    'submitEncryptedAsyncExport',
    'syncFavoritesBidirectional',
    "detailTab === 'reviews'",
    'pacergrip.snippets',
    'DATA_EXPORT',
  ]) {
    assert.ok(wfSrc.includes(sym), `PacerWorkflowCenter.vue missing ${sym}`);
  }
  for (const sym of [
    'resubmitTicketId',
    'reviewComments',
    'DATA_EXPORT',
    'syncToFavoriteSql',
    'pacerTicketAction',
  ]) {
    assert.ok(subSrc.includes(sym), `PacerTicketSubmitModal.vue missing ${sym}`);
  }
});

test('25. Zero Vue template @click inline `if (...)` statements and zero forbidden tech-stack copy across all v0.10.25 files', () => {
  const vueFiles = [
    'src/components/CompetitorOmniModal.vue',
    'src/components/ErDiagramModal.vue',
    'src/components/RedisWorkspace.vue',
    'src/components/MongoWorkspace.vue',
    'src/components/MockDataModal.vue',
    'src/components/ServerMonitorModal.vue',
    'src/components/GeoPreviewSvg.vue',
    'src/components/PacerWorkflowCenter.vue',
    'src/components/PacerTicketSubmitModal.vue',
  ];

  const forbiddenCopyRe =
    /\b(?:Vue\s*3|Tauri|WebView2|CodeMirror|Rust\s*原生|Rust\s*内核|SQLite\s*内核|Apache\s*Arrow)\b/i;

  for (const rel of vueFiles) {
    const content = readUi(rel);
    const tplMatch = content.match(/<template>([\s\S]*)<\/template>/);
    assert.ok(tplMatch, `${rel} missing <template>`);
    const templateBody = tplMatch[1];

    // Check @click attributes for illegal inline `if (` statements
    const clickAttrRe = /@click(?:\.[a-z]+)*="([^"]*)"/g;
    let m: RegExpExecArray | null;
    while ((m = clickAttrRe.exec(templateBody)) !== null) {
      assert.ok(
        !/\bif\s*\(/.test(m[1]),
        `${rel} contains forbidden inline if(...) inside @click: ${m[1]}`,
      );
    }

    assert.equal(
      forbiddenCopyRe.test(templateBody),
      false,
      `${rel} template contains forbidden tech-stack copy`,
    );
  }
});


test('v0.10.25 Tauri, HarmonyOS bridge, App.vue and ResultGrid wire all 7 new commands, Omni modal, and multi-row GIS layer', () => {
  const uiRoot = path.resolve(import.meta.dirname, '..');
  const pgRoot = path.resolve(uiRoot, '..');
  const tauriMod = fs.readFileSync(path.join(pgRoot, 'src-tauri/src/commands/mod.rs'), 'utf8');
  const tauriLib = fs.readFileSync(path.join(pgRoot, 'src-tauri/src/lib.rs'), 'utf8');
  const ohosBridge = fs.readFileSync(path.join(pgRoot, 'crates/pacer-runtime/src/bridge.rs'), 'utf8');
  const appSrc = fs.readFileSync(path.join(uiRoot, 'src/App.vue'), 'utf8');
  const gridSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultGrid.vue'), 'utf8');

  for (const cmd of [
    'profile_table_data_cmd',
    'analyze_lock_blocking_tree_cmd',
    'execute_cross_instance_federated_sql_cmd',
    'assess_sql_migration_compatibility_cmd',
    'seed_multi_table_fk_data_cmd',
    'query_serverless_or_remote_lakehouse_cmd',
    'redis_inspect_cluster_and_memory_cmd',
  ]) {
    assert.ok(tauriMod.includes(`pub async fn ${cmd}`), `mod.rs missing pub async fn ${cmd}`);
    assert.ok(tauriLib.includes(`commands::${cmd}`), `lib.rs missing commands::${cmd}`);
    assert.ok(ohosBridge.includes(`"${cmd}"`), `bridge.rs missing "${cmd}"`);
  }

  assert.ok(appSrc.includes('import CompetitorOmniModal'), 'App.vue must statically import CompetitorOmniModal');
  assert.ok(appSrc.includes('<CompetitorOmniModal'), 'App.vue must mount <CompetitorOmniModal>');
  assert.ok(gridSrc.includes('openMultiGeoLayerModal'), 'ResultGrid must expose multi-row GIS layer overlay');
  assert.ok(gridSrc.includes('open-data-profiling'), 'ResultGrid must expose data profiling trigger');
});
