import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  TREE_OBJECT_COLOR_PRESETS,
  addAttachedExternalDir,
  buildEnhancedAlterTableDdl,
  clearClipboardHistory,
  compareResultSetsWithTolerance,
  computeExplainFlameBars,
  computeExplainTreeLayout,
  computeLineDiffForClipboard,
  generateMultiObjectSqlScript,
  groupTablesByPrefix,
  loadAttachedExternalDirs,
  loadClipboardHistory,
  loadLocalScratches,
  loadTreeObjectColors,
  parseTextTableToVirtualGrid,
  pushClipboardHistoryEntry,
  removeAttachedExternalDir,
  saveLocalScratches,
  saveTreeObjectColor,
  scoreCamelSnakeFuzzy,
  suggestNextScratchName,
  type WorkbenchStorageLike,
} from '../src/utils/datagripWorkbenchTools.ts';

import {
  applySqlParameters,
  computeSqlParamFingerprint,
  deleteParamProfileForSql,
  formatSqlParamValue,
  loadParamProfilesForSql,
  parseOrmSqlLog,
  parseSqlParameters,
  saveParamProfileForSql,
  type StorageLike,
} from '../src/utils/sqlParams.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const uiRoot = path.resolve(__dirname, '..');

function createMemStorage(): StorageLike & WorkbenchStorageLike {
  const map = new Map<string, string>();
  return {
    getItem: (k) => (map.has(k) ? map.get(k)! : null),
    setItem: (k, v) => {
      map.set(k, v);
    },
    removeItem: (k) => {
      map.delete(k);
    },
  };
}

// ==================== 1. Search Everywhere Camel/Snake Fuzzy Scorer ====================

test('scoreCamelSnakeFuzzy matches snake_case and camelCase initials accurately (oi -> order_items, pno -> policy_no)', () => {
  const oiHit = scoreCamelSnakeFuzzy('oi', 'order_items');
  assert.ok(oiHit.score > 200, `Expected high score for oi -> order_items, got ${oiHit.score}`);
  assert.deepEqual(oiHit.matchedIndices, [0, 6]);

  const pnoHit = scoreCamelSnakeFuzzy('pno', 'policy_no');
  assert.ok(pnoHit.score > 50, `Expected positive score for pno -> policy_no, got ${pnoHit.score}`);
  assert.deepEqual(pnoHit.matchedIndices, [0, 7, 8]);

  const camelHit = scoreCamelSnakeFuzzy('uoi', 'userOrderInfo');
  assert.ok(camelHit.score > 200);
  assert.deepEqual(camelHit.matchedIndices, [0, 4, 9]);

  // Exact match ranks above prefix match which ranks above subsequence
  const exact = scoreCamelSnakeFuzzy('orders', 'orders').score;
  const prefix = scoreCamelSnakeFuzzy('orders', 'orders_archive').score;
  const sub = scoreCamelSnakeFuzzy('orders', 'sys_orders_log').score;
  assert.ok(exact > prefix && prefix > sub);

  // Multi-token query matches candidate + extra metadata
  const multi = scoreCamelSnakeFuzzy('ord amt', 'amount', 'shop orders');
  assert.ok(multi.score > 0);

  // Non-matching returns 0
  assert.equal(scoreCamelSnakeFuzzy('xyz', 'order_items').score, 0);
});

// ==================== 2. Database Tree Prefix Grouping & 6-Color Tagging ====================

test('groupTablesByPrefix folds 2+ shared prefix_ tables into virtual folders while keeping singletons flat', () => {
  const tables = [
    { name: 'sys_users' },
    { name: 'sys_roles' },
    { name: 'sys_menus' },
    { name: 'ord_header' },
    { name: 'ord_items' },
    { name: 'audit_log' },
    { name: 'customers' },
  ];

  const nodes = groupTablesByPrefix(tables, 2);
  assert.equal(nodes.length, 4);
  assert.equal(nodes[0].kind, 'group');
  assert.equal(nodes[0].label, 'sys_*');
  assert.equal(nodes[0].tables?.length, 3);

  assert.equal(nodes[1].kind, 'group');
  assert.equal(nodes[1].label, 'ord_*');
  assert.equal(nodes[1].tables?.length, 2);

  assert.equal(nodes[2].kind, 'table');
  assert.equal(nodes[2].label, 'audit_log');

  assert.equal(nodes[3].kind, 'table');
  assert.equal(nodes[3].label, 'customers');
});

test('6-color object tagging persists and clears cleanly in storage', () => {
  assert.equal(TREE_OBJECT_COLOR_PRESETS.length, 6);
  const storage = createMemStorage();

  saveTreeObjectColor('db:p1:prod_db', 'rose', storage);
  saveTreeObjectColor('tbl:p1:prod_db:orders', 'emerald', storage);
  const loaded = loadTreeObjectColors(storage);
  assert.equal(loaded['db:p1:prod_db'], 'rose');
  assert.equal(loaded['tbl:p1:prod_db:orders'], 'emerald');

  saveTreeObjectColor('db:p1:prod_db', null, storage);
  const afterClear = loadTreeObjectColors(storage);
  assert.equal(afterClear['db:p1:prod_db'], undefined);
  assert.equal(afterClear['tbl:p1:prod_db:orders'], 'emerald');
});

// ==================== 3. Multi-Object SQL Generator with FK Topological Sort ====================

test('generateMultiObjectSqlScript orders parent tables before child tables, drops in reverse order, and honors all toggles', () => {
  const res = generateMultiObjectSqlScript(
    [
      {
        kind: 'table',
        name: 'order_items',
        comment: '订单明细',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'order_id', dataType: 'BIGINT', nullable: false },
        ],
        indexes: [{ name: 'idx_item_order', unique: false, columns: ['order_id'] }],
        foreignKeys: [
          {
            name: 'fk_items_order',
            columnName: 'order_id',
            referencedTable: 'orders',
            referencedColumn: 'id',
            onDelete: 'CASCADE',
            onUpdate: 'CASCADE',
          },
        ],
      },
      {
        kind: 'table',
        name: 'orders',
        comment: '订单主表',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'customer_id', dataType: 'BIGINT', nullable: false },
        ],
        foreignKeys: [
          {
            name: 'fk_orders_cust',
            columnName: 'customer_id',
            referencedTable: 'customers',
            referencedColumn: 'id',
            onDelete: 'RESTRICT',
          },
        ],
      },
      {
        kind: 'table',
        name: 'customers',
        comment: '客户主表',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'name', dataType: 'VARCHAR(128)', nullable: false, comment: '姓名' },
        ],
      },
      {
        kind: 'view',
        name: 'v_recent_orders',
        rawDdl: 'CREATE VIEW `shop`.`v_recent_orders` AS SELECT * FROM `orders`',
      },
    ],
    {
      engineKey: 'mysql',
      dbName: 'shop',
      includeDropIfExists: true,
      includePrimaryAndForeignKeys: true,
      includeIndexes: true,
      includeComments: true,
      includeGrants: true,
      topologicalSortByFk: true,
      grantTargetUser: "'bi_reader'@'%'",
    },
  );

  assert.equal(res.hasCycle, false);
  assert.deepEqual(res.orderedNames, ['customers', 'orders', 'order_items', 'v_recent_orders']);

  // Reverse DROP order: view -> order_items -> orders -> customers
  const dropViewIdx = res.sql.indexOf('DROP VIEW IF EXISTS `shop`.`v_recent_orders`;');
  const dropItemsIdx = res.sql.indexOf('DROP TABLE IF EXISTS `shop`.`order_items`;');
  const dropCustIdx = res.sql.indexOf('DROP TABLE IF EXISTS `shop`.`customers`;');
  assert.ok(dropViewIdx >= 0 && dropItemsIdx > dropViewIdx && dropCustIdx > dropItemsIdx);

  // Parent-first CREATE order
  const createCustIdx = res.sql.indexOf('CREATE TABLE `shop`.`customers`');
  const createOrdIdx = res.sql.indexOf('CREATE TABLE `shop`.`orders`');
  const createItemsIdx = res.sql.indexOf('CREATE TABLE `shop`.`order_items`');
  assert.ok(createCustIdx < createOrdIdx && createOrdIdx < createItemsIdx);

  assert.ok(res.sql.includes('KEY `idx_item_order` (`order_id`)'));
  assert.ok(res.sql.includes("COMMENT='客户主表'"));
  assert.ok(res.sql.includes("GRANT SELECT, INSERT, UPDATE, DELETE ON `shop`.`orders` TO 'bi_reader'@'%';"));
  assert.ok(res.sql.includes("GRANT SELECT ON `shop`.`v_recent_orders` TO 'bi_reader'@'%';"));
});

test('generateMultiObjectSqlScript detects cyclic FKs and defers constraints safely', () => {
  const res = generateMultiObjectSqlScript(
    [
      {
        kind: 'table',
        name: 'dept',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'mgr_id', dataType: 'BIGINT', nullable: true },
        ],
        foreignKeys: [
          { name: 'fk_dept_mgr', columnName: 'mgr_id', referencedTable: 'emp', referencedColumn: 'id' },
        ],
      },
      {
        kind: 'table',
        name: 'emp',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'dept_id', dataType: 'BIGINT', nullable: true },
        ],
        foreignKeys: [
          { name: 'fk_emp_dept', columnName: 'dept_id', referencedTable: 'dept', referencedColumn: 'id' },
        ],
      },
    ],
    {
      engineKey: 'postgresql',
      dbName: 'public',
      includeDropIfExists: false,
      includePrimaryAndForeignKeys: true,
      includeIndexes: false,
      includeComments: false,
      includeGrants: false,
      topologicalSortByFk: true,
    },
  );

  assert.equal(res.hasCycle, true);
  assert.equal(res.cycleTables.length, 2);
  assert.ok(res.warnings.length > 0);
  assert.ok(res.sql.includes('ALTER TABLE "public"."dept" ADD CONSTRAINT "fk_dept_mgr"'));
});

// ==================== 4. Terminal ASCII / psql / Markdown / CSV / JSON -> Virtual Grid ====================

test('parseTextTableToVirtualGrid parses mysql> +----+----+ ASCII box tables with NULL and trailer', () => {
  const raw = `
+----+--------+--------+
| id | name   | amount |
+----+--------+--------+
|  1 | Alice  |  99.50 |
|  2 | NULL   | 120.00 |
+----+--------+--------+
2 rows in set (0.00 sec)
  `;
  const parsed = parseTextTableToVirtualGrid(raw);
  assert.equal(parsed.format, 'mysql-ascii');
  assert.deepEqual(parsed.columns, ['id', 'name', 'amount']);
  assert.equal(parsed.rows.length, 2);
  assert.deepEqual(parsed.rows[0], { id: '1', name: 'Alice', amount: '99.50' });
  assert.deepEqual(parsed.rows[1], { id: '2', name: null, amount: '120.00' });
});

test('parseTextTableToVirtualGrid parses psql tables with ----+---- separators', () => {
  const raw = `
 id |   status   | total
----+------------+-------
 10 | PAID       | 350.5
 11 | CANCELLED  | 0
(2 rows)
  `;
  const parsed = parseTextTableToVirtualGrid(raw);
  assert.equal(parsed.format, 'psql');
  assert.deepEqual(parsed.columns, ['id', 'status', 'total']);
  assert.equal(parsed.rows.length, 2);
  assert.equal(parsed.rows[0].status, 'PAID');
  assert.equal(parsed.rows[1].total, '0');
});

test('parseTextTableToVirtualGrid parses Markdown pipe tables', () => {
  const raw = `
| sku | title | qty |
| :--- | --- | ---: |
| SKU-1 | Coffee | 5 |
| SKU-2 | Tea \\| Green | 12 |
  `;
  const parsed = parseTextTableToVirtualGrid(raw);
  assert.equal(parsed.format, 'markdown');
  assert.deepEqual(parsed.columns, ['sku', 'title', 'qty']);
  assert.equal(parsed.rows.length, 2);
  assert.equal(parsed.rows[1].title, 'Tea | Green');
});

test('parseTextTableToVirtualGrid parses quoted CSV, TSV, and JSON arrays', () => {
  const csv = `id,name,note\n1,"Smith, John","Says ""hi"""\n2,Alice,NULL`;
  const csvRes = parseTextTableToVirtualGrid(csv);
  assert.equal(csvRes.format, 'csv');
  assert.equal(csvRes.rows[0].name, 'Smith, John');
  assert.equal(csvRes.rows[0].note, 'Says "hi"');
  assert.equal(csvRes.rows[1].note, null);

  const tsv = `code\tlabel\nA1\tAlpha\nB2\tBeta`;
  const tsvRes = parseTextTableToVirtualGrid(tsv);
  assert.equal(tsvRes.format, 'tsv');
  assert.deepEqual(tsvRes.rows, [
    { code: 'A1', label: 'Alpha' },
    { code: 'B2', label: 'Beta' },
  ]);

  const json = JSON.stringify([
    { id: 1, name: 'Neo' },
    { id: 2, name: 'Trinity', role: 'Admin' },
  ]);
  const jsonRes = parseTextTableToVirtualGrid(json);
  assert.equal(jsonRes.format, 'json');
  assert.deepEqual(jsonRes.columns, ['id', 'name', 'role']);
  assert.equal(jsonRes.rows[0].role, null);
  assert.equal(jsonRes.rows[1].role, 'Admin');
});

// ==================== 5. Clipboard Line Diff & History Store ====================

test('computeLineDiffForClipboard computes accurate side-by-side line diff stats and rows', () => {
  const left = 'SELECT id, name\nFROM users\nWHERE status = 1\nORDER BY id;';
  const right = 'SELECT id, name, email\nFROM users\nWHERE status = 1\nAND active = true\nORDER BY id;';

  const diff = computeLineDiffForClipboard(left, right);
  assert.equal(diff.sameCount, 3);
  assert.equal(diff.changedCount, 1);
  assert.equal(diff.addedCount, 1);
  assert.equal(diff.removedCount, 0);
  assert.equal(diff.rows[0].kind, 'changed');
  assert.equal(diff.rows[0].leftText, 'SELECT id, name');
  assert.equal(diff.rows[0].rightText, 'SELECT id, name, email');
  assert.ok(diff.rows.some((r) => r.kind === 'added' && r.rightText === 'AND active = true'));
});

test('clipboard history deduplicates and caps at 20 entries', () => {
  const storage = createMemStorage();
  for (let i = 1; i <= 25; i += 1) {
    pushClipboardHistoryEntry(`SELECT ${i};`, 'editor', storage);
  }
  pushClipboardHistoryEntry('SELECT 10;', 'editor', storage);
  const list = loadClipboardHistory(storage);
  assert.equal(list.length, 20);
  assert.equal(list[0].text, 'SELECT 10;');

  clearClipboardHistory(storage);
  assert.equal(loadClipboardHistory(storage).length, 0);
});

// ==================== 6. Visual Explain Plan Layout & Flamegraph ====================

test('computeExplainTreeLayout and computeExplainFlameBars detect full scan, sort, and row skew bottlenecks', () => {
  const nodes = [
    {
      id: 'n1',
      parentId: null,
      operation: 'Sort (Filesort)',
      objectName: null,
      indexName: null,
      totalCost: 1200,
      selfCost: 300,
      costPct: 25,
      actualTimeMs: 42.5,
      estRows: 5000,
      actualRows: 5200,
      rowSkewRatio: 1.04,
      warnings: ['临时排序'],
    },
    {
      id: 'n2',
      parentId: 'n1',
      operation: 'Seq Scan',
      objectName: 'orders',
      indexName: null,
      totalCost: 900,
      selfCost: 900,
      costPct: 75,
      actualTimeMs: 128.0,
      estRows: 100,
      actualRows: 50000,
      rowSkewRatio: 500,
      warnings: ['全表扫描'],
    },
  ];

  const layout = computeExplainTreeLayout(nodes, 'n2');
  assert.equal(layout.nodes.length, 2);
  assert.equal(layout.edges.length, 1);
  const scanNode = layout.nodes.find((n) => n.node.id === 'n2');
  assert.ok(scanNode);
  assert.equal(scanNode.severity, 'critical');
  assert.ok(scanNode.badges.includes('全表扫描'));
  assert.ok(scanNode.badges.includes('预估行数偏差'));

  const bars = computeExplainFlameBars(nodes, 1200, 170.5, 'n2');
  assert.equal(bars[0].id, 'n2');
  assert.equal(bars[0].severity, 'critical');
});

// ==================== 7. Result Set Compare with Ignored Columns & Numeric Tolerance ====================

test('compareResultSetsWithTolerance ignores selected columns and respects numeric ± tolerance', () => {
  const left = {
    columns: ['id', 'amount', 'updated_at'],
    rows: [
      { id: 1, amount: 100.004, updated_at: '2026-01-01 00:00:01' },
      { id: 2, amount: 50.0, updated_at: '2026-01-01 00:00:02' },
    ],
  };
  const right = {
    columns: ['id', 'amount', 'updated_at'],
    rows: [
      { id: 1, amount: 100.0, updated_at: '2026-02-02 12:00:00' },
      { id: 2, amount: 50.5, updated_at: '2026-02-02 12:00:00' },
    ],
  };

  const res = compareResultSetsWithTolerance(left, right, {
    mode: 'key',
    keyColumns: ['id'],
    looseCompare: true,
    ignoredColumns: ['updated_at'],
    numericTolerance: 0.01,
  });

  // Row 1 differs only in ignored updated_at and amount within ±0.01 -> same!
  assert.equal(res.sameCount, 1);
  // Row 2 differs in amount by 0.5 > 0.01 -> modified (only 'amount')
  assert.equal(res.modifiedCount, 1);
  assert.deepEqual(res.rows[1].diffColumns, ['amount']);
});

// ==================== 8. Lossless Incremental ALTER TABLE (Modify Table Ctrl+F6) ====================

test('buildEnhancedAlterTableDdl generates AFTER reorder, generated columns, CHECK, FK cascade update, and Charset/Collation diff', () => {
  const result = buildEnhancedAlterTableDdl(
    {
      dbName: 'shop',
      tableName: 'order_items',
      originalColumns: [
        { name: 'id', dataType: 'BIGINT', nullable: false },
        { name: 'price', dataType: 'DECIMAL(12,2)', nullable: false },
        { name: 'qty', dataType: 'INT', nullable: false },
      ],
      // Reordered: qty moved before price + new virtual generated column subtotal
      draftColumns: [
        { originalName: 'id', name: 'id', dataType: 'BIGINT', nullable: false, defaultValue: '', comment: '' },
        { originalName: 'qty', name: 'qty', dataType: 'INT', nullable: false, defaultValue: '', comment: '' },
        { originalName: 'price', name: 'price', dataType: 'DECIMAL(12,2)', nullable: false, defaultValue: '', comment: '' },
        {
          name: 'subtotal',
          dataType: 'DECIMAL(14,2)',
          nullable: true,
          defaultValue: '',
          comment: '小计',
          generatedExpr: 'price * qty',
          generatedKind: 'VIRTUAL',
          isNew: true,
        },
      ],
      originalIndexes: [],
      draftIndexes: [],
      originalForeignKeys: [
        {
          name: 'fk_oi_order',
          columnName: 'order_id',
          referencedTable: 'orders',
          referencedColumn: 'id',
          onDelete: 'RESTRICT',
          onUpdate: 'RESTRICT',
        },
      ],
      draftForeignKeys: [
        {
          originalName: 'fk_oi_order',
          name: 'fk_oi_order',
          columns: 'order_id',
          refTable: 'orders',
          refColumns: 'id',
          onDelete: 'CASCADE',
          onUpdate: 'CASCADE',
          isNew: false,
        },
      ],
      draftChecks: [
        { name: 'chk_qty_pos', expression: 'qty > 0', enforced: true, isNew: true },
      ],
      draftTriggers: [],
      originalOptions: { engine: 'InnoDB', charset: 'utf8', collation: 'utf8_general_ci', comment: '' },
      draftOptions: { engine: 'InnoDB', charset: 'utf8mb4', collation: 'utf8mb4_0900_ai_ci', comment: '订单项' },
    },
    'mysql',
  );

  const sql = result.statements.join('\n');
  assert.ok(sql.includes('MODIFY COLUMN `price` DECIMAL(12,2) NOT NULL AFTER `qty`;') || sql.includes('MODIFY COLUMN `qty` INT NOT NULL AFTER `id`;'));
  assert.ok(sql.includes('ADD COLUMN `subtotal` DECIMAL(14,2) GENERATED ALWAYS AS (price * qty) VIRTUAL'));
  assert.ok(sql.includes('DROP FOREIGN KEY `fk_oi_order`;'));
  assert.ok(sql.includes('ADD CONSTRAINT `fk_oi_order` FOREIGN KEY (`order_id`) REFERENCES `shop`.`orders` (`id`) ON DELETE CASCADE ON UPDATE CASCADE;'));
  assert.ok(sql.includes('ADD CONSTRAINT `chk_qty_pos` CHECK (qty > 0);'));
  assert.ok(sql.includes('CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci'));
  assert.equal(result.summary.reorderedColumns, 1);
  assert.equal(result.summary.fkChanges, 1);
  assert.equal(result.summary.checkChanges, 1);
});

// ==================== 9. Scratches & Attached External Dirs ====================

test('suggestNextScratchName and attached external dir storage helpers persist reliably', () => {
  assert.equal(suggestNextScratchName([]), 'scratch_1.sql');
  assert.equal(suggestNextScratchName(['scratch_1.sql', 'SCRATCH_2.SQL']), 'scratch_3.sql');

  const storage = createMemStorage();
  saveLocalScratches([{ id: 's1', name: 'scratch_1.sql', updatedAt: '2026-01-01 10:00' }], storage);
  assert.equal(loadLocalScratches(storage).length, 1);

  addAttachedExternalDir('/opt/sql/reports', storage);
  addAttachedExternalDir('D:\\work\\migrations\\', storage);
  addAttachedExternalDir('/opt/sql/reports/', storage); // deduped
  const dirs = loadAttachedExternalDirs(storage);
  assert.equal(dirs.length, 2);
  assert.equal(dirs[0].name, 'migrations');
  assert.equal(dirs[1].name, 'reports');

  const afterDel = removeAttachedExternalDir('/opt/sql/reports', storage);
  assert.equal(afterDel.length, 1);
});

// ==================== 10. SQL Parameters ($1, #{jdbcType}, @p1, IN (:ids)) ====================

test('parseSqlParameters recognizes PG $1/$2, MyBatis jdbcType, MSSQL @p1, and IN (:ids) while ignoring @x := 1 and @@version', () => {
  const sql = `
    SELECT @@version, @localVar := 1
    FROM orders
    WHERE tenant_id = $1
      AND backup_tenant = $1
      AND owner_id = $2
      AND code = #{orderCode, jdbcType=BIGINT}
      AND region = @p1
      AND status IN (:statusIds)
  `;
  const params = parseSqlParameters(sql, { engineKey: 'postgresql' });
  assert.deepEqual(
    params.map((p) => p.key),
    ['$1', '$2', 'orderCode', '@p1', 'statusIds'],
  );

  assert.equal(params[0].syntax, 'pg_positional');
  assert.equal(params[0].occurrences.length, 2);
  assert.equal(params[2].syntax, 'mybatis');
  assert.equal(params[2].jdbcType, 'BIGINT');
  assert.equal(params[2].defaultType, 'number');
  assert.equal(params[3].syntax, 'mssql_at');
  assert.equal(params[4].isInClause, true);
  assert.equal(params[4].defaultType, 'list');
});

test('applySqlParameters expands IN (:ids) array list for both numeric and string items safely', () => {
  const sqlNum = 'SELECT * FROM orders WHERE id IN (:ids) AND status IN (#{statuses}) AND tenant = @p1;';
  const res = applySqlParameters(
    sqlNum,
    {
      ids: { value: '101, 102, 103', type: 'list' },
      statuses: { value: "PAID, SHIPPED, O'Neil", type: 'list' },
      '@p1': { value: 'cn-east', type: 'string' },
    },
    { engineKey: 'postgresql' },
  );

  assert.equal(res.missingKeys.length, 0);
  assert.deepEqual(res.errors, {});
  assert.equal(
    res.sql,
    "SELECT * FROM orders WHERE id IN (101, 102, 103) AND status IN ('PAID', 'SHIPPED', 'O''Neil') AND tenant = 'cn-east';",
  );

  assert.ok(formatSqlParamValue('   ', 'list').error);
});

// ==================== 11. MyBatis & Hibernate ORM Log Restore ====================

test('parseOrmSqlLog restores MyBatis Preparing + Parameters logs including commas inside strings and NULL', () => {
  const log = `
2026-06-01 10:12:00 DEBUG c.e.OrderMapper.findOrders - ==>  Preparing: SELECT * FROM orders WHERE user_id = ? AND note = ? AND active = ? AND deleted_at IS ?
2026-06-01 10:12:00 DEBUG c.e.OrderMapper.findOrders - ==> Parameters: 10086(Long), hello, world(String), true(Boolean), null
  `;
  const res = parseOrmSqlLog(log, { engineKey: 'mysql' });
  assert.equal(res.matched, true);
  assert.equal(res.framework, 'mybatis');
  assert.equal(res.parameters.length, 4);
  assert.equal(
    res.restoredSql,
    "SELECT * FROM orders WHERE user_id = 10086 AND note = 'hello, world' AND active = TRUE AND deleted_at IS NULL",
  );
});

test('parseOrmSqlLog restores Hibernate 5 and Hibernate 6 binding parameter logs', () => {
  const h5 = `
Hibernate: select o1_0.id from orders o1_0 where o1_0.user_id=? and o1_0.status=?
TRACE o.h.type.descriptor.sql.BasicBinder - binding parameter [1] as [BIGINT] - [8801]
TRACE o.h.type.descriptor.sql.BasicBinder - binding parameter [2] as [VARCHAR] - [PAID]
  `;
  const r5 = parseOrmSqlLog(h5, { engineKey: 'postgresql' });
  assert.equal(r5.matched, true);
  assert.equal(r5.framework, 'hibernate');
  assert.equal(r5.restoredSql, "select o1_0.id from orders o1_0 where o1_0.user_id=8801 and o1_0.status='PAID'");

  const h6 = `
Hibernate: select * from users where id = ? and nick = ?
binding parameter (1:INTEGER) <- [42]
binding parameter (2:VARCHAR) <- [null]
  `;
  const r6 = parseOrmSqlLog(h6, { engineKey: 'postgresql' });
  assert.equal(r6.matched, true);
  assert.equal(r6.restoredSql, 'select * from users where id = 42 and nick = NULL');
});

// ==================== 12. SQL Fingerprint Parameter Profile Snapshots ====================

test('SQL parameter profile snapshots persist per normalized SQL fingerprint', () => {
  const storage = createMemStorage();
  const sqlA = 'SELECT * FROM orders WHERE user_id = :uid AND status = :st';
  const sqlASame = '  -- comment\nSELECT *   FROM orders\nWHERE user_id = :uid AND status = :st ';
  const sqlB = 'SELECT * FROM users WHERE id = :uid';

  assert.equal(computeSqlParamFingerprint(sqlA), computeSqlParamFingerprint(sqlASame));
  assert.notEqual(computeSqlParamFingerprint(sqlA), computeSqlParamFingerprint(sqlB));

  saveParamProfileForSql(
    sqlA,
    'VIP测试集',
    { uid: { value: '1001', type: 'number' }, st: { value: 'PAID', type: 'string' } },
    storage,
  );
  saveParamProfileForSql(
    sqlA,
    '退款样本',
    { uid: { value: '2002', type: 'number' }, st: { value: 'REFUND', type: 'string' } },
    storage,
  );

  const loaded = loadParamProfilesForSql(sqlASame, storage);
  assert.equal(loaded.length, 2);
  assert.equal(loaded[0].name, '退款样本');
  assert.equal(loaded[1].bindings.uid.value, '1001');
  assert.equal(loadParamProfilesForSql(sqlB, storage).length, 0);

  const afterDel = deleteParamProfileForSql(sqlA, loaded[0].id, storage);
  assert.equal(afterDel.length, 1);
  assert.equal(afterDel[0].name, 'VIP测试集');
});

// ==================== 13. Component Wiring, Backwards Compatibility & Copy Policy Smoke ====================

test('all upgraded and new DataGrip workbench Vue components wire expected props/emits without tech-stack leaks or inline template if statements', () => {
  const files = [
    'src/components/DataGripPowerModals.vue',
    'src/components/DatabaseTree.vue',
    'src/components/FileExplorer.vue',
    'src/components/CommandPaletteModal.vue',
    'src/components/AdvancedToolsModals.vue',
    'src/components/ResultCompareModal.vue',
    'src/components/SqlParamPromptModal.vue',
  ];

  const forbiddenCopy = /\b(?:Tauri|Vue\s*3|CodeMirror|WebView2|WKWebView|Electron|Monaco\s*Editor|ECharts|SQLCipher|WebGL2)\b/i;

  for (const rel of files) {
    const content = fs.readFileSync(path.join(uiRoot, rel), 'utf8');
    // Check template section has zero forbidden tech-stack copy and zero inline `@click="... if ("`
    const tmplMatch = content.match(/<template>([\s\S]*?)<\/template>/);
    assert.ok(tmplMatch, `${rel} must contain a <template> block`);
    const tmpl = tmplMatch[1];
    assert.doesNotMatch(tmpl, forbiddenCopy, `${rel} template must not expose tech-stack terms`);
    assert.doesNotMatch(
      tmpl,
      /@(?:click|dblclick|keydown|change|input)="[^"]*\bif\s*\(/,
      `${rel} template inline event handlers must not contain if (...) statements`,
    );
  }

  const powerModals = fs.readFileSync(path.join(uiRoot, 'src/components/DataGripPowerModals.vue'), 'utf8');
  for (const sym of [
    'explainVisualPlan',
    'findDatabaseObjectUsages',
    'previewSafeRenameRefactor',
    'listConsoleSessions',
    'closeConsoleSession',
    'runLargeSqlScriptStream',
    'parseTextTableToVirtualGrid',
    'jump-to-usage',
    'execute-refactor-sql',
    'open-virtual-result-tab',
  ]) {
    assert.ok(powerModals.includes(sym), `DataGripPowerModals.vue must wire ${sym}`);
  }

  const cmdPalette = fs.readFileSync(path.join(uiRoot, 'src/components/CommandPaletteModal.vue'), 'utf8');
  for (const sym of ['select-symbol', 'select-file', 'scoreCamelSnakeFuzzy', 'Ctrl+B']) {
    assert.ok(cmdPalette.includes(sym), `CommandPaletteModal.vue must wire ${sym}`);
  }

  const dbTree = fs.readFileSync(path.join(uiRoot, 'src/components/DatabaseTree.vue'), 'utf8');
  for (const sym of [
    'Speed Search',
    '前缀分组',
    'refresh-materialized-view',
    'open-sql-generator',
    'find-object-usages',
    'TREE_OBJECT_COLOR_PRESETS',
    '同义词',
  ]) {
    assert.ok(dbTree.includes(sym), `DatabaseTree.vue must wire ${sym}`);
  }

  const fe = fs.readFileSync(path.join(uiRoot, 'src/components/FileExplorer.vue'), 'utf8');
  for (const sym of [
    'create-scratch',
    'attach-external-dir',
    'detach-external-dir',
    'run-sql-script-stream',
    '临时草稿 (Scratches)',
    '已挂载外部目录 (Attached Dirs)',
  ]) {
    assert.ok(fe.includes(sym), `FileExplorer.vue must wire ${sym}`);
  }

  const rcm = fs.readFileSync(path.join(uiRoot, 'src/components/ResultCompareModal.vue'), 'utf8');
  for (const sym of ['initialLeftTabId', 'initialRightTabId', 'ignoredColumns', 'numericTolerance']) {
    assert.ok(rcm.includes(sym), `ResultCompareModal.vue must wire ${sym}`);
  }
});
