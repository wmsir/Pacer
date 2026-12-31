import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  createSeededRng,
  generateChineseName,
  generateCnIdCard,
  generateCnPhone,
  generateEmail,
  generateMockPreviewRows,
  generateSimpleRegexValue,
  generateUuidV4,
  inferMockRulesForTable,
  validateCnIdCard,
  type MockDataColumnRule,
} from '../src/utils/mockDataGen.ts';
import {
  buildDataDictionaryFlatRows,
  buildZipArchive,
  computeCrc32,
  generateDataDictionaryDocxBytes,
  generateDataDictionaryPrintHtml,
  generateDataDictionaryXlsxBytes,
  type DocDictionaryInput,
} from '../src/utils/docExport.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const UI_ROOT = path.resolve(__dirname, '..');

/** Minimal PKZIP reader for verifying STORE entries, CRC-32, and EOCD structure in unit tests. */
function parseZipArchiveEntries(bytes: Uint8Array): Map<string, string> {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const decoder = new TextDecoder('utf-8');
  const entries = new Map<string, string>();

  // Locate EOCD signature at end of buffer
  const eocdOffset = bytes.byteLength - 22;
  assert.equal(view.getUint32(eocdOffset, true), 0x06054b50, 'Valid ZIP EOCD signature');
  const totalEntries = view.getUint16(eocdOffset + 10, true);
  const centralOffset = view.getUint32(eocdOffset + 16, true);

  let pos = centralOffset;
  for (let i = 0; i < totalEntries; i += 1) {
    assert.equal(view.getUint32(pos, true), 0x02014b50, 'Valid central directory signature');
    const crc = view.getUint32(pos + 16, true);
    const compSize = view.getUint32(pos + 20, true);
    const uncompSize = view.getUint32(pos + 24, true);
    const nameLen = view.getUint16(pos + 28, true);
    const extraLen = view.getUint16(pos + 30, true);
    const commentLen = view.getUint16(pos + 32, true);
    const localOffset = view.getUint32(pos + 42, true);
    assert.equal(compSize, uncompSize, 'STORE method keeps equal compressed/uncompressed size');

    const name = decoder.decode(bytes.subarray(pos + 46, pos + 46 + nameLen));
    assert.equal(view.getUint32(localOffset, true), 0x04034b50, 'Valid local file header signature');
    const localNameLen = view.getUint16(localOffset + 26, true);
    const localExtraLen = view.getUint16(localOffset + 28, true);
    const dataStart = localOffset + 30 + localNameLen + localExtraLen;
    const payload = bytes.subarray(dataStart, dataStart + uncompSize);
    assert.equal(computeCrc32(payload), crc, `CRC-32 mismatch for ${name}`);
    entries.set(name, decoder.decode(payload));

    pos += 46 + nameLen + extraLen + commentLen;
  }

  return entries;
}

const SAMPLE_DICTIONARY: DocDictionaryInput = {
  profileName: '核心业务主库',
  engineKey: 'mysql',
  engineDisplayName: 'MySQL',
  dbName: 'shop_core',
  generatedAt: '2026-12-31 20:00:00',
  tables: [
    {
      meta: {
        name: 'orders',
        tableType: 'BASE TABLE',
        engine: 'InnoDB',
        estimatedRows: 42000,
        comment: '订单主表 <含金额 & 状态>',
      },
      columns: [
        { name: 'id', dataType: 'bigint', nullable: false, isPrimaryKey: true, defaultValue: null, comment: '主键ID' },
        { name: 'user_id', dataType: 'bigint', nullable: false, isPrimaryKey: false, defaultValue: null, comment: '下单用户' },
        { name: 'order_no', dataType: 'varchar(32)', nullable: false, isPrimaryKey: false, defaultValue: '', comment: '订单号' },
        { name: 'amount', dataType: 'decimal(12,2)', nullable: false, isPrimaryKey: false, defaultValue: '0.00', comment: '实付金额' },
      ],
      indexes: [
        { name: 'idx_order_no', unique: true, columns: ['order_no'], indexType: 'BTREE' },
        { name: 'idx_user_id', unique: false, columns: ['user_id'], indexType: 'BTREE' },
      ],
      foreignKeys: [
        { name: 'fk_orders_user', columnName: 'user_id', referencedTable: 'users', referencedColumn: 'id', onDelete: 'RESTRICT' },
      ],
    },
  ],
  routines: [
    { name: 'calc_order_tax', kind: 'FUNCTION', returnType: 'DECIMAL(10,2)', comment: '计算订单税费' },
  ],
};

// ==================== 1. Mock Data Generator Tests ====================

test('inferMockRulesForTable automatically infers realistic rules from column names, types, and FKs', () => {
  const rules = inferMockRulesForTable(
    [
      { name: 'id', dataType: 'bigint', nullable: false, isPrimaryKey: true },
      { name: 'tenant_id', dataType: 'bigint', nullable: false, isPrimaryKey: false },
      { name: 'real_name', dataType: 'varchar(64)', nullable: false, isPrimaryKey: false },
      { name: 'mobile_phone', dataType: 'varchar(20)', nullable: true, isPrimaryKey: false },
      { name: 'email', dataType: 'varchar(128)', nullable: true, isPrimaryKey: false },
      { name: 'id_card', dataType: 'char(18)', nullable: true, isPrimaryKey: false },
      { name: 'trace_uuid', dataType: 'char(36)', nullable: false, isPrimaryKey: false },
      { name: 'pay_amount', dataType: 'decimal(10,2)', nullable: false, isPrimaryKey: false },
      { name: 'order_status', dataType: "enum('OPEN','PAID','CLOSED')", nullable: false, isPrimaryKey: false },
      { name: 'birth_date', dataType: 'date', nullable: true, isPrimaryKey: false },
      { name: 'created_at', dataType: 'datetime', nullable: false, isPrimaryKey: false },
      { name: 'order_no', dataType: 'varchar(32)', nullable: false, isPrimaryKey: false },
      { name: 'age', dataType: 'int', nullable: true, isPrimaryKey: false },
    ],
    [{ columnName: 'tenant_id', referencedTable: 'tenants', referencedColumn: 'id' }],
  );

  const byCol = new Map(rules.map((r) => [r.columnName, r]));
  assert.equal(byCol.get('id')?.generator, 'sequence');
  assert.equal(byCol.get('id')?.nullRate, 0);
  assert.equal(byCol.get('tenant_id')?.generator, 'fk_sample');
  assert.equal(byCol.get('tenant_id')?.fkTable, 'tenants');
  assert.equal(byCol.get('tenant_id')?.fkColumn, 'id');
  assert.equal(byCol.get('real_name')?.generator, 'chinese_name');
  assert.equal(byCol.get('mobile_phone')?.generator, 'phone_cn');
  assert.equal(byCol.get('email')?.generator, 'email');
  assert.equal(byCol.get('id_card')?.generator, 'id_card_cn');
  assert.equal(byCol.get('trace_uuid')?.generator, 'uuid');
  assert.equal(byCol.get('pay_amount')?.generator, 'decimal_range');
  assert.equal(byCol.get('order_status')?.generator, 'enum_list');
  assert.deepEqual(byCol.get('order_status')?.options, ['OPEN', 'PAID', 'CLOSED']);
  assert.equal(byCol.get('birth_date')?.generator, 'date_range');
  assert.equal(byCol.get('created_at')?.generator, 'datetime_range');
  assert.equal(byCol.get('order_no')?.generator, 'regex_simple');
  assert.equal(byCol.get('age')?.generator, 'int_range');
  assert.equal(byCol.get('age')?.min, 18);
  assert.equal(byCol.get('age')?.max, 65);
});

test('mock primitive generators produce valid Chinese names, phones, emails, UUIDs, regex, and GB 11643 ID cards', () => {
  const rng = createSeededRng(42);
  for (let i = 0; i < 40; i += 1) {
    const name = generateChineseName(rng);
    assert.match(name, /^[\u4e00-\u9fa5]{2,3}$/);

    const phone = generateCnPhone(rng);
    assert.match(phone, /^1[3-9]\d{9}$/);

    const email = generateEmail(rng, i);
    assert.match(email, /^[a-z0-9._-]+@[a-z0-9.-]+\.[a-z]{2,}$/);

    const idCard = generateCnIdCard(rng);
    assert.equal(idCard.length, 18);
    assert.equal(validateCnIdCard(idCard), true, `Generated ID card should pass checksum: ${idCard}`);

    const uuid = generateUuidV4(rng);
    assert.match(uuid, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);

    const code = generateSimpleRegexValue('(VIP|PRO)-[A-Z]{2}-[0-9]{4}', rng);
    assert.match(code, /^(VIP|PRO)-[A-Z]{2}-\d{4}$/);
  }

  // Tampered checksum must fail validation
  const validCard = generateCnIdCard(createSeededRng(7));
  const last = validCard[17];
  const badLast = last === 'X' ? '0' : 'X';
  assert.equal(validateCnIdCard(validCard.slice(0, 17) + badLast), false);
});

test('generateMockPreviewRows honors sequence, FK pool sampling, ranges, nullRate, and deterministic seed', () => {
  const rules: MockDataColumnRule[] = [
    { columnName: 'id', generator: 'sequence', min: 100, nullRate: 0 },
    { columnName: 'parent_id', generator: 'fk_sample', fkTable: 'parents', fkColumn: 'id', nullRate: 0 },
    { columnName: 'price', generator: 'decimal_range', min: 10, max: 50, nullRate: 0 },
    { columnName: 'tag', generator: 'fixed', pattern: 'SEED_DATA', nullRate: 0 },
    { columnName: 'always_null', generator: 'auto', nullRate: 1 },
    { columnName: 'created_at', generator: 'datetime_range', pattern: '2025-01-01..2025-12-31', nullRate: 0 },
  ];

  const fkPool = [701, 702, 703];
  const rowsA = generateMockPreviewRows(rules, 20, { seed: 999, fkSamples: { parent_id: fkPool } });
  const rowsB = generateMockPreviewRows(rules, 20, { seed: 999, fkSamples: { parent_id: fkPool } });

  assert.equal(rowsA.length, 20);
  assert.deepEqual(rowsA, rowsB);
  assert.equal(rowsA[0].id, 100);
  assert.equal(rowsA[19].id, 119);

  for (const row of rowsA) {
    assert.ok(fkPool.includes(Number(row.parent_id)), 'FK value must be sampled from parent pool');
    assert.ok(Number(row.price) >= 10 && Number(row.price) <= 50);
    assert.equal(row.tag, 'SEED_DATA');
    assert.equal(row.always_null, null);
    assert.match(String(row.created_at), /^2025-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
  }
});

// ==================== 2. OOXML .docx / .xlsx / Print PDF Export Tests ====================

test('computeCrc32 and buildZipArchive produce standard PKZIP binary layout', () => {
  const vec = new TextEncoder().encode('123456789');
  assert.equal(computeCrc32(vec), 0xcbf43926);

  const zipBytes = buildZipArchive([
    { name: 'hello.txt', data: '你好世界' },
    { name: 'sub/data.xml', data: '<root ok="1"/>' },
  ]);
  const parsed = parseZipArchiveEntries(zipBytes);
  assert.equal(parsed.get('hello.txt'), '你好世界');
  assert.equal(parsed.get('sub/data.xml'), '<root ok="1"/>');
});

test('generateDataDictionaryDocxBytes generates valid OOXML Word (.docx) archive with XML escaping', () => {
  const docxBytes = generateDataDictionaryDocxBytes(SAMPLE_DICTIONARY);
  const entries = parseZipArchiveEntries(docxBytes);

  assert.ok(entries.has('[Content_Types].xml'));
  assert.ok(entries.has('_rels/.rels'));
  assert.ok(entries.has('word/_rels/document.xml.rels'));
  assert.ok(entries.has('word/styles.xml'));
  const docXml = entries.get('word/document.xml') ?? '';
  assert.ok(docXml.includes('数据库数据字典 — shop_core'));
  assert.ok(docXml.includes('orders'));
  assert.ok(docXml.includes('order_no'));
  assert.ok(docXml.includes('idx_order_no'));
  assert.ok(docXml.includes('fk_orders_user'));
  assert.ok(docXml.includes('calc_order_tax'));
  assert.ok(docXml.includes('&lt;含金额 &amp; 状态&gt;'), 'Special XML chars must be escaped');
});

test('generateDataDictionaryXlsxBytes generates valid multi-sheet OOXML Excel (.xlsx) workbook', () => {
  const xlsxBytes = generateDataDictionaryXlsxBytes(SAMPLE_DICTIONARY);
  const entries = parseZipArchiveEntries(xlsxBytes);

  assert.ok(entries.has('[Content_Types].xml'));
  assert.ok(entries.has('_rels/.rels'));
  assert.ok(entries.has('xl/workbook.xml'));
  assert.ok(entries.has('xl/_rels/workbook.xml.rels'));
  assert.ok(entries.has('xl/styles.xml'));
  assert.ok(entries.has('xl/worksheets/sheet1.xml'));
  assert.ok(entries.has('xl/worksheets/sheet2.xml'));
  assert.ok(entries.has('xl/worksheets/sheet3.xml'));
  assert.ok(entries.has('xl/worksheets/sheet4.xml'));

  const wbXml = entries.get('xl/workbook.xml') ?? '';
  assert.ok(wbXml.includes('目录总览'));
  assert.ok(wbXml.includes('字段明细'));
  assert.ok(wbXml.includes('索引与外键'));
  assert.ok(wbXml.includes('函数与存储过程'));

  const sheet2 = entries.get('xl/worksheets/sheet2.xml') ?? '';
  assert.ok(sheet2.includes('order_no'));
  assert.ok(sheet2.includes('decimal(12,2)'));
  assert.ok(sheet2.includes('实付金额'));

  const flat = buildDataDictionaryFlatRows(SAMPLE_DICTIONARY);
  assert.equal(flat.columns.length, 8);
  assert.equal(flat.rows.length, 4);
  assert.equal(flat.rows[0]['表名'], 'orders');
  assert.equal(flat.rows[0]['主键'], 'PK');
});

test('generateDataDictionaryPrintHtml emits A4 print CSS and escaped content', () => {
  const html = generateDataDictionaryPrintHtml(SAMPLE_DICTIONARY);
  assert.ok(html.includes('@page { size: A4 portrait;'));
  assert.ok(html.includes('@media print'));
  assert.ok(html.includes('break-inside: avoid'));
  assert.ok(html.includes('&lt;含金额 &amp; 状态&gt;'));
  assert.ok(html.includes('calc_order_tax'));
});

// ==================== 3. Component IPC Wiring & Copy-Policy Redline Verification ====================

test('new and upgraded UI components wire all required IPC APIs with zero tech-stack copy exposure', () => {
  const componentChecks: Array<{ file: string; mustContain: string[] }> = [
    {
      file: 'src/components/MockDataModal.vue',
      mustContain: ['mockDataInsert', 'generateMockPreviewRows', 'inferMockRulesForTable', '100000'],
    },
    {
      file: 'src/components/BackupRestoreModal.vue',
      mustContain: ['enhancedSqlDump', 'enhancedSqlRestore', '.sql.gz', 'DROP TABLE IF EXISTS', 'continueOnError', 'useTransaction'],
    },
    {
      file: 'src/components/AutomationTasksModal.vue',
      mustContain: ['automationListTasks', 'automationSaveTask', 'automationDeleteTask', 'automationRunTask', 'query_export', 'sql_backup', 'schema_diff', 'data_transfer', 'sql_script'],
    },
    {
      file: 'src/components/ServerMonitorModal.vue',
      mustContain: ['serverMonitorSnapshot', 'blockingSessionId', 'blockedSessionId', 'MAX_TREND_SAMPLES', '60'],
    },
    {
      file: 'src/components/MongoWorkspace.vue',
      mustContain: ['mongoListCollections', 'mongoFindDocuments', 'mongoMutateDocument', 'mongoAggregate', 'mongoListIndexes', 'duckdbQueryLocalFile', 'esQueryEndpoint', '$match', '$group'],
    },
    {
      file: 'src/components/CommercialToolsModals.vue',
      mustContain: ['streamingDataDiff', 'rollbackStatements', 'generateDataDictionaryDocxBytes', 'generateDataDictionaryXlsxBytes', 'generateDataDictionaryPrintHtml'],
    },
    {
      file: 'src/components/CommandPaletteModal.vue',
      mustContain: ['scoreCommandPaletteAction', 'zh-CN-u-co-pinyin', 'pacer_command_palette_recent_v1', 'ArrowDown', 'Enter'],
    },
  ];

  const forbiddenTechRe =
    /\b(?:Tauri(?:\s*v?2)?|Electron|Flutter|ArkTS|ArkWeb|WebView2|WKWebView|CodeMirror|Monaco Editor|ECharts|WebCrypto|WebAssembly|SQLCipher|Spring Boot)\b|Rust\s*原生|Rust\s*内核|Rust\s*后端|Vue\s*3/i;

  for (const check of componentChecks) {
    const abs = path.join(UI_ROOT, check.file);
    assert.ok(fs.existsSync(abs), `File must exist: ${check.file}`);
    const content = fs.readFileSync(abs, 'utf8');
    for (const token of check.mustContain) {
      assert.ok(content.includes(token), `${check.file} must reference ${token}`);
    }
    const nonImportLines = content
      .split(/\r?\n/)
      .filter((line) => !/^\s*(?:import |from |export |\/\/|\/\*|\*)/.test(line));
    for (const line of nonImportLines) {
      const m = forbiddenTechRe.exec(line);
      assert.equal(m, null, `Tech-stack term "${m?.[0]}" must not appear in ${check.file}: ${line.trim()}`);
    }
  }
});
