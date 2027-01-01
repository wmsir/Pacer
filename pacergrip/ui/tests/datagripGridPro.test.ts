import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import zlib from 'node:zlib';
import {
  BUILTIN_CUSTOM_EXTRACTORS,
  CUSTOM_EXTRACTORS_STORAGE_KEY,
  SQL_DEFAULT_SENTINEL,
  WHERE_ORDER_HISTORY_STORAGE_KEY,
  applyClauseSuggestion,
  buildBidirectionalRelations,
  clearTableFilterHistory,
  cloneRowForInsert,
  decompressGzipBytesToUtf8,
  deleteCustomExtractor,
  encodeBytesToCellPayload,
  extractFkCandidatesFromRows,
  filterAndRankColumns,
  filterFkCandidateRecords,
  formatNowSqlTimestamp,
  fuzzyMatchColumnName,
  generateUuidV4,
  generateUuidV7,
  getOrderBySuggestions,
  getWhereSuggestions,
  inspectBinaryCellPayload,
  isAutoIncrementPkColumn,
  loadCustomExtractors,
  loadTableFilterHistory,
  parseClipboardToInsertRows,
  recordTableFilterHistory,
  renderCustomExtractor,
  replaceDefaultSentinelsInSql,
  splitHighlightSegments,
  upsertCustomExtractor,
  type ColumnJumpDescriptor,
} from '../src/utils/datagripGridTools.ts';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, '..');

function createMemoryStorage() {
  const map = new Map<string, string>();
  return {
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null;
    },
    setItem(key: string, value: string) {
      map.set(key, value);
    },
    map,
  };
}

// ==================== 1. Wide-Table Ctrl+F12 Column Fuzzy Matching ====================

test('01. fuzzyMatchColumnName matches camelCase & snake_case initials (pno -> policy_no, oi -> order_items, uId -> userId)', () => {
  const m1 = fuzzyMatchColumnName('pno', 'policy_no');
  assert.equal(m1.matched, true);
  assert.ok(m1.score > 100);
  assert.deepEqual(m1.matchIndices, [0, 7, 8]);

  const m2 = fuzzyMatchColumnName('oi', 'order_items');
  assert.equal(m2.matched, true);
  assert.deepEqual(m2.matchIndices, [0, 6]);

  const m3 = fuzzyMatchColumnName('uId', 'userId');
  assert.equal(m3.matched, true);
  assert.deepEqual(m3.matchIndices, [0, 4, 5]);

  const m4 = fuzzyMatchColumnName('xyz', 'policy_no');
  assert.equal(m4.matched, false);
});

test('02. filterAndRankColumns prioritizes exact > prefix > word-initial > substring > comment and produces highlight segments', () => {
  const cols: ColumnJumpDescriptor[] = [
    { index: 0, name: 'id', dataType: 'bigint', isPk: true, visible: true },
    { index: 1, name: 'raw_policy_no_bak', dataType: 'varchar(64)', visible: true },
    { index: 2, name: 'policy_no', dataType: 'varchar(32)', comment: '保单编号', visible: true },
    { index: 3, name: 'pno', dataType: 'varchar(16)', visible: true },
    { index: 4, name: 'remark', dataType: 'text', comment: '关联保单编号备注', visible: false },
  ];

  const ranked = filterAndRankColumns(cols, 'pno');
  assert.equal(ranked[0].name, 'pno');
  assert.equal(ranked[1].name, 'policy_no');
  assert.ok(ranked.some((c) => c.name === 'raw_policy_no_bak'));

  // Chinese comment matching
  const byComment = filterAndRankColumns(cols, '保单编号');
  assert.equal(byComment.length, 2);
  assert.equal(byComment[0].name, 'policy_no');

  // Highlight segments preserve full original text without data loss
  const segs = splitHighlightSegments('policy_no', [0, 7, 8]);
  assert.equal(segs.map((s) => s.text).join(''), 'policy_no');
  assert.deepEqual(
    segs.filter((s) => s.highlight).map((s) => s.text),
    ['p', 'no'],
  );
});

// ==================== 2. WHERE & ORDER BY Smart Autocomplete & Per-Table History ====================

test('03. getWhereSuggestions offers columns, SQL operators (IS NULL/IN/LIKE/BETWEEN) and comment enum values', () => {
  const columns = ['id', 'policy_no', 'status', 'amount'];
  const columnMeta = [
    { name: 'id', dataType: 'bigint' },
    { name: 'policy_no', dataType: 'varchar(32)', comment: '保单号' },
    { name: 'status', dataType: 'varchar(4)', comment: '02-待核保, 04-已生效' },
    { name: 'amount', dataType: 'decimal(10,2)' },
  ];
  const enumDictMap = {
    status: [
      { code: '02', label: '待核保' },
      { code: '04', label: '已生效' },
    ],
  };

  // Partial column fuzzy completion
  const colSugs = getWhereSuggestions('pno', 3, columns, { columnMeta, enumDictMap });
  assert.ok(colSugs.some((s) => s.kind === 'column' && s.label === 'policy_no'));

  // After column name -> offers operators IS NULL, IS NOT NULL, IN (), LIKE '%%', BETWEEN + quick enum shortcuts
  const opSugs = getWhereSuggestions('status ', 7, columns, { columnMeta, enumDictMap });
  const labels = opSugs.map((s) => s.label);
  assert.ok(labels.includes('IS NULL'));
  assert.ok(labels.includes('IS NOT NULL'));
  assert.ok(labels.includes('IN ()'));
  assert.ok(labels.includes("LIKE '%%'"));
  assert.ok(labels.includes('BETWEEN'));
  assert.ok(opSugs.some((s) => s.kind === 'enum' && s.insertText === "= '04'"));

  // After `status = ` -> prioritizes enum options
  const valSugs = getWhereSuggestions('status = ', 9, columns, { columnMeta, enumDictMap });
  assert.equal(valSugs[0].kind, 'enum');
  assert.equal(valSugs[0].insertText, "'02'");
  assert.equal(valSugs[1].insertText, "'04'");
});

test('04. getOrderBySuggestions and applyClauseSuggestion insert tokens cleanly with inner cursor placement', () => {
  const columns = ['id', 'created_at', 'amount'];
  const initialSugs = getOrderBySuggestions('cre', 3, columns);
  assert.ok(initialSugs.some((s) => s.insertText === 'created_at DESC'));
  assert.ok(initialSugs.some((s) => s.insertText === 'created_at ASC'));

  const dirSugs = getOrderBySuggestions('created_at ', 11, columns);
  assert.ok(dirSugs.some((s) => s.kind === 'direction' && s.label === 'DESC'));
  assert.ok(dirSugs.some((s) => s.kind === 'direction' && s.label === 'ASC'));

  // Applying LIKE '%%' places cursor inside the two percent signs
  const opSugs = getWhereSuggestions('name ', 5, ['name']);
  const likeSug = opSugs.find((s) => s.label === "LIKE '%%'");
  assert.ok(likeSug);
  const appliedLike = applyClauseSuggestion('name ', likeSug);
  assert.equal(appliedLike.text, "name LIKE '%%'");
  assert.equal(appliedLike.cursorPos, "name LIKE '%".length);

  // Applying IN () places cursor inside parens
  const inSug = opSugs.find((s) => s.label === 'IN ()');
  assert.ok(inSug);
  const appliedIn = applyClauseSuggestion('name ', inSug);
  assert.equal(appliedIn.text, 'name IN ()');
  assert.equal(appliedIn.cursorPos, 'name IN ('.length);
});

test('05. Per-table WHERE/ORDER BY history persists up to 20 deduplicated entries and isolates tables', () => {
  assert.equal(WHERE_ORDER_HISTORY_STORAGE_KEY, 'pacer.gridWhereOrderHistory.v1');
  const store = createMemoryStorage();

  for (let i = 1; i <= 25; i += 1) {
    recordTableFilterHistory('p1:shop:orders', `id > ${i}`, 'id DESC', 20, store);
  }
  const hist = loadTableFilterHistory('p1:shop:orders', store);
  assert.equal(hist.length, 20);
  assert.equal(hist[0].where, 'id > 25');
  assert.equal(hist[19].where, 'id > 6');

  // Re-running an older filter promotes it to top without creating a duplicate
  recordTableFilterHistory('p1:shop:orders', 'id > 10', 'id DESC', 20, store);
  const promoted = loadTableFilterHistory('p1:shop:orders', store);
  assert.equal(promoted.length, 20);
  assert.equal(promoted[0].where, 'id > 10');

  // Different table has isolated history
  recordTableFilterHistory('p1:shop:users', "status = 'ACTIVE'", '', 20, store);
  assert.equal(loadTableFilterHistory('p1:shop:users', store).length, 1);

  clearTableFilterHistory('p1:shop:orders', store);
  assert.equal(loadTableFilterHistory('p1:shop:orders', store).length, 0);
  assert.equal(loadTableFilterHistory('p1:shop:users', store).length, 1);
});

// ==================== 3. Bidirectional F4 Navigation & FK Candidate Lookup ====================

test('06. buildBidirectionalRelations resolves parent FKs (physical + virtual) and downstream child tables cleanly', () => {
  const rels = buildBidirectionalRelations({
    currentTable: 'orders',
    activeColumn: 'customer_id',
    row: { id: 500, customer_id: 42, merchant_id: 7 },
    physicalFks: [
      { name: 'fk_orders_customer', columnName: 'customer_id', referencedTable: 'customers', referencedColumn: 'id' },
    ],
    virtualFkRules: [
      {
        id: 'v1',
        sourceTablePattern: 'orders',
        sourceColumn: 'merchant_id',
        targetTable: 'merchants',
        targetColumn: 'id',
        enabled: true,
      },
    ],
    childRelations: [
      { childTable: 'order_items', childColumn: 'order_id', masterColumn: 'id', origin: 'physical' },
      { childTable: 'order_logs', childColumn: 'order_id', masterColumn: 'id', origin: 'virtual' },
    ],
  });

  assert.equal(rels.parents.length, 2);
  assert.equal(rels.parents[0].targetTable, 'customers');
  assert.equal(rels.parents[0].isActiveColumn, true);
  assert.equal(rels.parents[0].value, 42);
  assert.equal(rels.parents[1].targetTable, 'merchants');
  assert.equal(rels.parents[1].origin, 'virtual');
  assert.equal(rels.parents[1].value, 7);

  assert.equal(rels.children.length, 2);
  assert.equal(rels.children[0].targetTable, 'order_items');
  assert.equal(rels.children[0].value, 500);
  assert.equal(rels.children[1].targetTable, 'order_logs');
  assert.equal(rels.children[1].value, 500);
});

test('07. extractFkCandidatesFromRows & filterFkCandidateRecords extract ID + descriptive title and search by keyword', () => {
  const parentRows = [
    { id: 101, name: '北京分公司', code: 'BJ01', region: '华北' },
    { id: 102, name: '上海分公司', code: 'SH02', region: '华东' },
    { id: 103, name: '深圳研发中心', code: 'SZ03', region: '华南' },
  ];
  const candidates = extractFkCandidatesFromRows(parentRows, ['id', 'name', 'code', 'region'], 'id');
  assert.equal(candidates.length, 3);
  assert.equal(candidates[0].valueText, '101');
  assert.equal(candidates[0].titleText, '北京分公司');
  assert.ok(candidates[0].previewText.includes('name=北京分公司'));

  const byTitle = filterFkCandidateRecords(candidates, '上海');
  assert.equal(byTitle.length, 1);
  assert.equal(byTitle[0].valueText, '102');

  const byId = filterFkCandidateRecords(candidates, '103');
  assert.equal(byId.length, 1);
  assert.equal(byId[0].titleText, '深圳研发中心');
});

// ==================== 4. Multi-Row Paste -> INSERT, Clone Row & Value Generators ====================

test('08. parseClipboardToInsertRows parses Excel TSV with header mapping and NULL/<NULL> sentinels', () => {
  const tsv = 'name\tstatus\tnote\nAlice\tACTIVE\t<NULL>\nBob\tPENDING\tNULL';
  const parsed = parseClipboardToInsertRows(tsv, ['id', 'name', 'status', 'note'], ['id']);

  assert.equal(parsed.format, 'tsv');
  assert.equal(parsed.usedHeaderMapping, true);
  assert.deepEqual(parsed.matchedColumns, ['name', 'status', 'note']);
  assert.equal(parsed.rows.length, 2);
  assert.equal(parsed.rows[0].id, '');
  assert.equal(parsed.rows[0].name, 'Alice');
  assert.equal(parsed.rows[0].note, null);
  assert.equal(parsed.rows[1].note, null);
});

test('09. parseClipboardToInsertRows parses RFC-4180 CSV without headers (auto-skipping leading auto-inc PK)', () => {
  const csv = '"Alice, Jr.",ACTIVE,"hello ""world"""\nBob,INACTIVE,NULL';
  const parsed = parseClipboardToInsertRows(csv, ['id', 'name', 'status', 'remark'], ['id']);

  assert.equal(parsed.format, 'csv');
  assert.equal(parsed.usedHeaderMapping, false);
  assert.equal(parsed.rows.length, 2);
  assert.equal(parsed.rows[0].id, '');
  assert.equal(parsed.rows[0].name, 'Alice, Jr.');
  assert.equal(parsed.rows[0].remark, 'hello "world"');
  assert.equal(parsed.rows[1].remark, null);
});

test('10. parseClipboardToInsertRows parses Markdown tables and JSON arrays', () => {
  const md = [
    '| name | amount | note |',
    '| --- | ---: | --- |',
    '| Order A | 199.5 | *NULL* |',
    '| Order B | 88 | VIP |',
  ].join('\n');
  const parsedMd = parseClipboardToInsertRows(md, ['id', 'name', 'amount', 'note'], ['id']);
  assert.equal(parsedMd.format, 'markdown');
  assert.equal(parsedMd.usedHeaderMapping, true);
  assert.equal(parsedMd.rows.length, 2);
  assert.equal(parsedMd.rows[0].name, 'Order A');
  assert.equal(parsedMd.rows[0].note, null);
  assert.equal(parsedMd.rows[1].note, 'VIP');

  const jsonText = JSON.stringify([
    { NAME: 'JsonRow1', amount: 42, note: null },
    { NAME: 'JsonRow2', amount: 99, note: '<NULL>' },
  ]);
  const parsedJson = parseClipboardToInsertRows(jsonText, ['id', 'name', 'amount', 'note'], ['id']);
  assert.equal(parsedJson.format, 'json');
  assert.equal(parsedJson.rows.length, 2);
  assert.equal(parsedJson.rows[0].name, 'JsonRow1');
  assert.equal(parsedJson.rows[0].amount, 42);
  assert.equal(parsedJson.rows[1].note, null);
});

test('11. cloneRowForInsert auto-clears auto-increment primary key while keeping composite/business PKs intact', () => {
  const { clonedRow, clearedPkColumns } = cloneRowForInsert(
    { id: 1001, name: 'Alice', status: 'ACTIVE' },
    ['id', 'name', 'status'],
    ['id'],
    [{ name: 'id', dataType: 'bigint', defaultValue: 'auto_increment', isPrimaryKey: true }],
  );
  assert.deepEqual(clearedPkColumns, ['id']);
  assert.equal(clonedRow.id, '');
  assert.equal(clonedRow.name, 'Alice');
  assert.equal(clonedRow.status, 'ACTIVE');

  // Composite PK should not be cleared automatically
  assert.equal(
    isAutoIncrementPkColumn('tenant_id', ['tenant_id', 'user_id'], [
      { name: 'tenant_id', dataType: 'bigint', isPrimaryKey: true },
      { name: 'user_id', dataType: 'bigint', isPrimaryKey: true },
    ]),
    false,
  );
});

test('12. generateUuidV4, generateUuidV7, formatNowSqlTimestamp & replaceDefaultSentinelsInSql produce valid outputs', () => {
  const v4 = generateUuidV4();
  assert.match(v4, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);

  const t1 = 1735689600000; // 2025-01-01T00:00:00.000Z
  const t2 = t1 + 5000;
  const v7a = generateUuidV7(t1);
  const v7b = generateUuidV7(t2);
  assert.match(v7a, /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  assert.match(v7b, /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  assert.ok(v7a < v7b, 'UUIDv7 must be monotonically ordered by timestamp');

  const ts = formatNowSqlTimestamp(new Date(2026, 8, 5, 7, 4, 9));
  assert.equal(ts, '2026-09-05 07:04:09');

  const rewritten = replaceDefaultSentinelsInSql(
    `UPDATE \`users\` SET \`role\` = '${SQL_DEFAULT_SENTINEL}' WHERE \`id\` = 1;`,
  );
  assert.equal(rewritten, 'UPDATE `users` SET `role` = DEFAULT WHERE `id` = 1;');
});

// ==================== 5. BLOB / BYTEA Magic-Number Sniffer & Gzip Decompression ====================

test('13. inspectBinaryCellPayload sniffs PNG (0x hex), JPEG (PG \\x bytea), GIF (base64), and WebP (byte array)', () => {
  const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00]);
  const pngHex = encodeBytesToCellPayload(pngBytes, 'hex');
  const pngInfo = inspectBinaryCellPayload(pngHex);
  assert.ok(pngInfo);
  assert.equal(pngInfo.kind, 'png');
  assert.equal(pngInfo.mime, 'image/png');
  assert.equal(pngInfo.isImage, true);
  assert.equal(pngInfo.sourceEncoding, 'hex');
  assert.ok(pngInfo.dataUrl?.startsWith('data:image/png;base64,'));

  // PostgreSQL bytea \x... JPEG
  const jpegInfo = inspectBinaryCellPayload('\\xffd8ffe000104a464946');
  assert.ok(jpegInfo);
  assert.equal(jpegInfo.kind, 'jpeg');
  assert.equal(jpegInfo.mime, 'image/jpeg');
  assert.equal(jpegInfo.sourceEncoding, 'pg_bytea');
  assert.equal(jpegInfo.isImage, true);

  // Base64 GIF89a
  const gifB64 = Buffer.from('GIF89a\x01\x00\x01\x00', 'binary').toString('base64');
  const gifInfo = inspectBinaryCellPayload(gifB64);
  assert.ok(gifInfo);
  assert.equal(gifInfo.kind, 'gif');
  assert.equal(gifInfo.mime, 'image/gif');

  // Byte array WebP: RIFF....WEBP
  const webpArr = [0x52, 0x49, 0x46, 0x46, 0x24, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50];
  const webpInfo = inspectBinaryCellPayload(webpArr);
  assert.ok(webpInfo);
  assert.equal(webpInfo.kind, 'webp');
  assert.equal(webpInfo.mime, 'image/webp');
  assert.equal(webpInfo.sourceEncoding, 'bytes');
});

test('14. inspectBinaryCellPayload sniffs SVG XML, PDF header version, generic binary, and ignores plain text', () => {
  const svg = '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><circle cx="8" cy="8" r="6"/></svg>';
  const svgInfo = inspectBinaryCellPayload(svg);
  assert.ok(svgInfo);
  assert.equal(svgInfo.kind, 'svg');
  assert.equal(svgInfo.mime, 'image/svg+xml');
  assert.equal(svgInfo.isImage, true);
  assert.ok(svgInfo.dataUrl?.startsWith('data:image/svg+xml;base64,'));

  const pdfHex = encodeBytesToCellPayload(new TextEncoder().encode('%PDF-1.7\n%binary'), 'hex');
  const pdfInfo = inspectBinaryCellPayload(pdfHex);
  assert.ok(pdfInfo);
  assert.equal(pdfInfo.kind, 'pdf');
  assert.equal(pdfInfo.mime, 'application/pdf');
  assert.equal(pdfInfo.isPdf, true);
  assert.equal(pdfInfo.pdfVersion, '1.7');

  const binInfo = inspectBinaryCellPayload('0x01020304deadbeef');
  assert.ok(binInfo);
  assert.equal(binInfo.kind, 'binary');
  assert.equal(binInfo.ext, 'bin');

  // Ordinary strings should return null
  assert.equal(inspectBinaryCellPayload('hello world'), null);
  assert.equal(inspectBinaryCellPayload('2026-01-01 12:00:00'), null);
});

test('15. inspectBinaryCellPayload sniffs Gzip and decompressGzipBytesToUtf8 inflates real Gzip UTF-8 payload', async () => {
  const original = JSON.stringify({ event: 'policy_issued', amount: 1280.5, note: '中文载荷测试' });
  const gzBuf = zlib.gzipSync(Buffer.from(original, 'utf8'));
  const gzHex = encodeBytesToCellPayload(new Uint8Array(gzBuf), 'hex');

  const info = inspectBinaryCellPayload(gzHex);
  assert.ok(info);
  assert.equal(info.kind, 'gzip');
  assert.equal(info.mime, 'application/gzip');
  assert.equal(info.isGzip, true);

  const inflated = await decompressGzipBytesToUtf8(info.bytes);
  assert.equal(inflated.ok, true);
  assert.equal(inflated.text, original);
  assert.ok(inflated.byteLength > 0);
});

// ==================== 6. Safe Zero-Eval Custom Scripted Template Extractors ====================

test('16. renderCustomExtractor renders all 4 built-in presets accurately without eval', () => {
  assert.equal(BUILTIN_CUSTOM_EXTRACTORS.length, 4);
  const cols = ['id', 'name', 'status'];
  const rows = [
    { id: 1, name: "O'Reilly", status: 'ACTIVE' },
    { id: 2, name: 'Bob', status: null },
  ];

  // Preset 1: MySQL ON DUPLICATE KEY UPDATE
  const mysqlOut = renderCustomExtractor(BUILTIN_CUSTOM_EXTRACTORS[0].template, cols, rows, 'users', {
    engineKey: 'mysql',
    primaryKeys: ['id'],
  });
  assert.ok(
    mysqlOut.includes(
      "INSERT INTO `users` (`id`, `name`, `status`) VALUES (1, 'O''Reilly', 'ACTIVE') ON DUPLICATE KEY UPDATE `name` = VALUES(`name`), `status` = VALUES(`status`);",
    ),
  );
  assert.ok(mysqlOut.includes("VALUES (2, 'Bob', NULL)"));

  // Preset 2: PostgreSQL ON CONFLICT DO UPDATE
  const pgOut = renderCustomExtractor(BUILTIN_CUSTOM_EXTRACTORS[1].template, cols, rows, 'users', {
    engineKey: 'postgres',
    primaryKeys: ['id'],
  });
  assert.ok(
    pgOut.includes(
      'INSERT INTO "users" ("id", "name", "status") VALUES (1, \'O\'\'Reilly\', \'ACTIVE\') ON CONFLICT ("id") DO UPDATE SET "name" = EXCLUDED."name", "status" = EXCLUDED."status";',
    ),
  );

  // Preset 3: Batch cURL JSON
  const curlOut = renderCustomExtractor(BUILTIN_CUSTOM_EXTRACTORS[2].template, cols, rows, 'users');
  assert.ok(curlOut.includes('curl -X POST "https://api.example.com/users"'));
  assert.ok(curlOut.includes('{"id":2,"name":"Bob","status":null}'));

  // Preset 4: Feishu / Markdown Card
  const cardOut = renderCustomExtractor(BUILTIN_CUSTOM_EXTRACTORS[3].template, cols, rows, 'users', {
    now: new Date(2026, 0, 2, 3, 4, 5),
  });
  assert.ok(cardOut.includes('### 数据播报：users（共 2 条）'));
  assert.ok(cardOut.includes('2026-01-02 03:04:05'));
  assert.ok(cardOut.includes('| 1 | 1 | O\'Reilly | ACTIVE |'));
  assert.ok(cardOut.includes('| 2 | 2 | Bob | NULL |'));
});

test('17. renderCustomExtractor supports explicit {{colName}}, {{sqlVal colName}}, {{jsonRow}}, and {{^last}} + storage CRUD', () => {
  assert.equal(CUSTOM_EXTRACTORS_STORAGE_KEY, 'pacer.customExtractors.v1');
  const tpl = '[\n{{#rows}}  {"t": "{{table}}", "k": "{{name}}", "sql": "{{sqlVal note}}"} {{^last}},{{/last}}\n{{/rows}}\n]';
  const rendered = renderCustomExtractor(
    tpl,
    ['name', 'note'],
    [
      { name: 'A', note: 'ok' },
      { name: 'B', note: null },
    ],
    'items',
  );
  assert.ok(rendered.includes('"t": "items", "k": "A", "sql": "\'ok\'"} ,'));
  assert.ok(rendered.includes('"t": "items", "k": "B", "sql": "NULL"}'));

  const store = createMemoryStorage();
  const initial = loadCustomExtractors(store);
  assert.equal(initial.length, 4);

  const afterAdd = upsertCustomExtractor(
    { name: 'Redis HSET', description: '生成 Redis 命令', template: '{{#rows}}HSET {{table}}:{{id}} name {{sqlVal name}}\n{{/rows}}', extension: 'txt' },
    store,
  );
  assert.equal(afterAdd.length, 5);
  const customItem = afterAdd.find((e) => !e.builtIn);
  assert.ok(customItem);

  const afterDel = deleteCustomExtractor(customItem.id, store);
  assert.equal(afterDel.length, 4);
});

// ==================== 7. Component Integration & Red-Line Copy Policy Verification ====================

test('18. ResultGrid.vue and CellPreviewDrawer.vue wire all 7 DataGrip Pro features with zero tech-stack leakage or eval', () => {
  const gridSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultGrid.vue'), 'utf8');
  const drawerSrc = fs.readFileSync(path.join(uiRoot, 'src/components/CellPreviewDrawer.vue'), 'utf8');
  const toolsSrc = fs.readFileSync(path.join(uiRoot, 'src/utils/datagripGridTools.ts'), 'utf8');

  // 1. WHERE / ORDER BY smart autocomplete & per-table history
  assert.ok(gridSrc.includes('getWhereSuggestions'));
  assert.ok(gridSrc.includes('getOrderBySuggestions'));
  assert.ok(gridSrc.includes('recordTableFilterHistory'));
  assert.ok(gridSrc.includes('WHERE 智能补全建议'));

  // 2. Ctrl+F12 column fuzzy jump
  assert.ok(gridSrc.includes("ev.key === 'F12'"));
  assert.ok(gridSrc.includes('列定位 (Ctrl+F12)'));
  assert.ok(gridSrc.includes('jumpToColumnInGrid'));

  // 3. Bidirectional F4 related rows jump + FK side lookup floating popover
  assert.ok(gridSrc.includes("ev.key === 'F4'"));
  assert.ok(gridSrc.includes("e: 'navigate-related-rows'"));
  assert.ok(gridSrc.includes('↑ 跳转父表记录'));
  assert.ok(gridSrc.includes('↓ 查看引用子表'));
  assert.ok(gridSrc.includes('外键检索快捷浮窗'));

  // 4. Editable Single-Record Form View in CellPreviewDrawer
  assert.ok(drawerSrc.includes('单元格预览'));
  assert.ok(drawerSrc.includes('单行表单编辑'));
  assert.ok(drawerSrc.includes('rowValues?:'));
  assert.ok(drawerSrc.includes('columnsMeta?:'));
  assert.ok(drawerSrc.includes('dirtyColumns?:'));
  assert.ok(drawerSrc.includes("'edit-record-cell'"));
  assert.ok(drawerSrc.includes("'step-record-row'"));
  assert.ok(drawerSrc.includes("'upload-cell-binary'"));
  assert.ok(gridSrc.includes('@edit-record-cell="handleDrawerEditRecordCell"'));
  assert.ok(gridSrc.includes('@step-record-row="stepTransposeRow"'));
  assert.ok(gridSrc.includes('@upload-cell-binary="handleDrawerUploadCellBinary"'));

  // 5. Multi-row paste INSERT + Ctrl+D clone + quick value submenu
  assert.ok(gridSrc.includes('粘贴为新增行 (INSERT)'));
  assert.ok(gridSrc.includes('cloneCurrentRowForInsert'));
  assert.ok(gridSrc.includes('填入 UUID v4'));
  assert.ok(gridSrc.includes('填入 UUID v7'));
  assert.ok(gridSrc.includes('填入当前时间 NOW()'));
  assert.ok(gridSrc.includes('设为 DEFAULT'));

  // 6. BLOB / BYTEA magic preview + upload/download
  assert.ok(drawerSrc.includes('inspectBinaryCellPayload'));
  assert.ok(drawerSrc.includes('decompressGzipBytesToUtf8'));
  assert.ok(drawerSrc.includes('从本地文件写入二进制'));
  assert.ok(drawerSrc.includes('下载原始二进制文件'));

  // 7. Custom template extractors UI & zero-eval guarantee
  assert.ok(gridSrc.includes('自定义数据提取器管理'));
  assert.ok(gridSrc.includes('renderCustomExtractor'));
  assert.equal(/\beval\s*\(|\bnew\s+Function\s*\(/.test(toolsSrc), false, 'datagripGridTools must never use eval or new Function');

  // Strict copy policy check (no tech-stack leakage in CellPreviewDrawer or datagripGridTools)
  const forbidden =
    /\b(?:Tauri|TanStack|CodeMirror|Electron|WebView2|WebAssembly|SQLCipher)\b|Vue\s*3|Rust\s*原生|github\.com\/wmsir/i;
  assert.equal(forbidden.test(drawerSrc), false);
  assert.equal(forbidden.test(toolsSrc), false);
});
